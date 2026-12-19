package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.world.BlockSide;
import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Own-home storage after essential village work. Core alone places chests and moves the real goods.
 *
 * <p>{@link #testWish} is an operator's test lever (through the Minds session: "Ask Villagers for an
 * operator test lever"): it makes this pass alone see one extra wish of one resident, so the ordinary withdrawal from
 * that resident's own chest can be shown. It gives no goods, moves nothing itself, is not part of the resident's
 * wishlist that consumers and trades read, is kept in memory only and ends once the resident carries the count.</p>
 */
final class VillagerPersonalStorage implements AutoCloseable {
    private final VillagerPersonalStorageClaims claims;
    private final VillagerPersonalStorageMoves journal;
    private final VillagerStoreSaleTransfers transfers;
    private final InventoryService inventory;
    private final WorldActionService actions;
    private final VillagerGatherBuildings buildings;
    private final VillagerPersonalStorageSites sites;
    private final VillagerHomeStorageObservations observations;
    private final Function<ActorId, Set<ai.epic.core.api.inventory.ItemKey>> reserved;
    private final Function<ActorId, ApiResult<List<VillagerWish>>> wishes;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<UUID, VillagerResidentView> residents = new HashMap<>();
    private final Map<UUID, VillagerPersonalStorageMoves.Move> moves = new HashMap<>();
    private final Set<UUID> fresh = new HashSet<>();
    private final Map<UUID, Long> retry = new HashMap<>();
    private boolean readable;
    private long nextCheck;
    private int cursor;

    VillagerPersonalStorage(VillagerPersonalStorageClaims claims, VillagerDatabase database, InventoryService inventory,
            WorldActionService actions, VillagerGatherBuildings buildings, VillagerPersonalStorageSites sites,
            Function<ActorId, Set<ai.epic.core.api.inventory.ItemKey>> reserved, Function<ActorId, ApiResult<List<VillagerWish>>> wishes,
            Consumer<ActorId> release, Supplier<Instant> clock, Logger logger) {
        this.claims = claims; this.journal = new VillagerPersonalStorageMoves(database);
        this.inventory = inventory; this.actions = actions; this.buildings = buildings; this.sites = sites;
        this.observations = new VillagerHomeStorageObservations(claims, database, inventory, logger);
        this.reserved = reserved; this.wishes = wishes; this.release = release; this.clock = clock; this.logger = logger;
        this.transfers = new VillagerStoreSaleTransfers(inventory);
        try {
            for (var move : journal.pending()) moves.put(move.identity(), move);
            readable = claims.readable();
        } catch (IOException | IllegalArgumentException failure) {
            logger.warning("Personal storage movements await readable originals: " + failure.getMessage());
        }
    }

    void observe(VillagerResidentCapture capture) {
        if (!capture.complete()) return;
        residents.clear();
        capture.residents().forEach(view -> residents.put(view.resident().identityId(), view));
        for (var claim : claims.all()) {
            if (claim.state() != VillagerPersonalStorageClaims.State.PLACING) continue;
            var receipt = actions.receipt(new WorldActionRequestId(claim.placement()));
            if (receipt.value().isPresent()) {
                if (claims.confirm(claim, receipt.value().orElseThrow())) logger.info("Personal home chest placed for character " + claim.identity()
                    + " at " + claim.position() + " original=" + claim.placement());
                else claims.review(claim);
                continue;
            }
            var status = actions.status(new WorldActionRequestId(claim.placement()));
            if (status.value().filter(value -> value.state() == WorldActionState.FAILED).isPresent()) claims.retire(claim);
            else if (status.outcome() == ApiOutcome.NOT_FOUND && receipt.outcome() == ApiOutcome.NOT_FOUND) claims.review(claim);
            // Not-found, unloaded or uncertain placement never certifies a chest or authorizes replay.
        }
    }

    List<VillagerWish> wishes(ActorId actor) {
        if (!readable) return List.of();
        var view = residents.values().stream().filter(resident -> resident.actorId().equals(actor)).findFirst();
        if (view.isEmpty() || claims.forResident(view.get()).isPresent() || house(view.get()).isEmpty()) return List.of();
        var held = inventory.snapshot(actor).value();
        if (held.isEmpty() || held.get().aggregateCounts().getOrDefault(VillagerPersonalStorageClaims.CHEST, 0) > 0) return List.of();
        return List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(VillagerPersonalStorageClaims.CHEST), 1, 0, "a resident needs its own chest in its home"));
    }

    void tick(long tick, VillagerResidentCapture capture, Set<String> alarmed, Set<ActorId> busy) {
        if (!capture.complete() || !readable) return;
        observe(capture);
        observations.capture(tick, capture);
        serviceMoves(tick, alarmed, busy);
        for (var view : capture.residents()) {
            if (busy.contains(view.actorId()) || alarmed.contains(view.villageKey()) || view.phase() == VillagerDailyPhase.SLEEPING || view.onDuty()) preempt(view.actorId(), tick);
        }
        if (tick < nextCheck || capture.residents().isEmpty()) return;
        nextCheck = tick + 100;
        // One loaded home search or inventory plan each pass, rotating even when a resident cannot proceed.
        var view = capture.residents().get(Math.floorMod(cursor++, capture.residents().size()));
        UUID identity = view.resident().identityId();
        if (!eligible(view, alarmed, busy) || moves.containsKey(identity) || tick < retry.getOrDefault(identity, Long.MIN_VALUE)) return;
        var claim = claims.forResident(view);
        if (claim.isEmpty()) {
            var house = house(view);
            if (house.isEmpty() || !VillagerDoorBarricade.inside(house.get(), view)) return;
            var carried = inventory.snapshot(view.actorId()).value();
            if (carried.isEmpty() || carried.get().aggregateCounts().getOrDefault(VillagerPersonalStorageClaims.CHEST, 0) < 1) return;
            var owner = view.resident().owner();
            Set<VillagerPersonalStorageSites.Cell> reserved = new HashSet<>();
            claims.all().stream().filter(value -> value.world().equals(owner.worldUuid()))
                .forEach(value -> reserved.add(new VillagerPersonalStorageSites.Cell(value.x(), value.y(), value.z())));
            Set<VillagerPersonalStorageSites.Cell> beds = new HashSet<>();
            capture.residents().stream().filter(other -> other.world().getUID().equals(owner.worldUuid()))
                .filter(other -> other.resident().owner().bedY() == owner.bedY())
                .filter(other -> VillagerDoorBarricade.holds(house.get(), other.resident().owner().bedX(), other.resident().owner().bedY(), other.resident().owner().bedZ()))
                .forEach(other -> beds.add(new VillagerPersonalStorageSites.Cell(other.resident().owner().bedX(), other.resident().owner().bedY(), other.resident().owner().bedZ())));
            sites.choose(view.world(), house.get(), new VillagerPersonalStorageSites.Cell(owner.bedX(), owner.bedY(), owner.bedZ()), reserved, beds)
                .ifPresent(cell -> place(view, cell, tick));
            return;
        }
        var own = claim.get();
        if (own.state() != VillagerPersonalStorageClaims.State.OWNED) return;
        var guard = inventory.placedStorage(VillagerOwnership.PLUGIN_KEY, view.actorId(), own.position(), new WorldActionRequestId(own.placement()));
        if (!guard.value().orElse(false)) {
            if (guard.succeeded() && guard.value().filter(value -> !value).isPresent()) claims.retire(own);
            return;
        }
        var available = inventory.snapshot(view.actorId()).value();
        var wanted = wishes.apply(view.actorId()).value().map(listed -> this.withTestWish(identity, listed, available.map(stock -> stock.aggregateCounts()).orElse(Map.of())));
        if (available.isEmpty() || wanted.isEmpty()) return;
        boolean foodNeed = capture.residents().stream().filter(other -> other.villageKey().equals(view.villageKey()))
            .anyMatch(other -> wishes.apply(other.actorId()).value().map(VillagerWishlists::hasFoodNeed).orElse(true));
        var known = observations.lastObserved(view.resident()).value().map(value -> value.itemCounts().entrySet().stream()
            .collect(java.util.stream.Collectors.toMap(entry -> new ai.epic.core.api.inventory.ItemKey(entry.getKey()), Map.Entry::getValue))).orElse(Map.of());
        VillagerPersonalStorageGoods.choose(view.professionId(), available.get().aggregateCounts(), known, wanted.get(), foodNeed, reserved.apply(view.actorId()))
            .ifPresent(choice -> start(view, own, choice, tick));
    }

    private static boolean eligible(VillagerResidentView view, Set<String> alarmed, Set<ActorId> busy) {
        return view.position() != null && !busy.contains(view.actorId()) && !alarmed.contains(view.villageKey())
            && !view.onDuty() && view.phase() != VillagerDailyPhase.SLEEPING;
    }

    private Optional<SurveyedBuilding> house(VillagerResidentView view) {
        var owner = view.resident().owner();
        return buildings.surveyed(view.villageKey()).stream()
            .filter(house -> VillagerDoorBarricade.holds(house, owner.bedX(), owner.bedY(), owner.bedZ())).findFirst();
    }

    private void place(VillagerResidentView view, VillagerPersonalStorageSites.Cell cell, long tick) {
        UUID request = UUID.randomUUID();
        if (!claims.reserve(view, cell.x(), cell.y(), cell.z(), request)) return;
        var claim = claims.forResident(view).orElseThrow();
        release.accept(view.actorId());
        retry.put(claim.identity(), tick + 1200);
        if (!inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, view.actorId(), Optional.of(VillagerPersonalStorageClaims.CHEST)).succeeded()) {
            claims.abandonUnsubmitted(claim); return;
        }
        var submitted = actions.submit(new WorldActionRequest(new WorldActionRequestId(request), view.actorId(), WorldActionKind.PLACE_BLOCK,
            claim.position(), Optional.of(VillagerPersonalStorageClaims.CHEST), "minecraft:air",
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(), Set.of(WorldActionKind.PLACE_BLOCK),
                "villagers_personal_storage", clock.get().plusSeconds(90)), MutationConstraints.strictSingleBlock(), true,
            Optional.empty(), Optional.empty(), Optional.of(BlockSide.DOWN), Optional.empty()).withBoundStorage());
        if (submitted.value().isEmpty()) {
            // Six placements were refused on the test server on 2026-11-22 with nothing to say why.
            logger.info("Personal home chest placement refused for character " + claim.identity() + " at " + claim.position()
                + ": " + submitted.outcome() + "/" + submitted.code());
            if (submitted.outcome() == ApiOutcome.UNAVAILABLE) claims.review(claim);
            else claims.retire(claim);
        }
    }

    private void start(VillagerResidentView view, VillagerPersonalStorageClaims.Claim claim,
                       VillagerPersonalStorageGoods.Choice choice, long tick) {
        var move = new VillagerPersonalStorageMoves.Move(UUID.randomUUID(), claim.placement(), claim.identity(),
            UUID.fromString(view.snapshot().providerKey().value()), choice.direction(), choice.item(), choice.amount(),
            VillagerPersonalStorageMoves.State.OPEN, 0);
        try {
            journal.prepare(move, claim.world());
            moves.put(move.identity(), move); fresh.add(move.id());
            release.accept(view.actorId());
            retry.put(move.identity(), tick + 1200);
        } catch (IOException failure) { logger.warning("Personal storage transfer was not submitted: " + failure.getMessage()); }
    }

    private void serviceMoves(long tick, Set<String> alarmed, Set<ActorId> busy) {
        for (var move : List.copyOf(moves.values())) {
            if (move.state() != VillagerPersonalStorageMoves.State.OPEN) continue;
            var claim = claims.all().stream().filter(value -> value.placement().equals(move.placement())).findFirst();
            if (claim.isEmpty()) continue;
            var view = residents.get(move.identity());
            if (view == null || !claim.get().belongsTo(view) || !view.snapshot().providerKey().value().equals(move.body().toString())) {
                // An absent original may not attach to a rebound body. An admitted original is still read by its own key.
                fresh.remove(move.id());
            }
            var read = transfers.read(move.request(claim.get()), move.body(), tick, () -> fresh.contains(move.id()) && view != null
                && claim.get().belongsTo(view) && eligible(view, alarmed, busy)
                && view.snapshot().providerKey().value().equals(move.body().toString())
                && claim.get().state() == VillagerPersonalStorageClaims.State.OWNED);
            var terminal = switch (read.state()) {
                case COMPLETE -> VillagerPersonalStorageMoves.State.COMPLETED;
                case REFUSED -> VillagerPersonalStorageMoves.State.REFUSED;
                case REVIEW -> VillagerPersonalStorageMoves.State.REVIEW;
                case ABSENT -> fresh.contains(move.id()) ? null : VillagerPersonalStorageMoves.State.REFUSED;
                default -> null;
            };
            if (terminal == null) continue;
            try {
                journal.settle(move, terminal, read.confirmed(), claim.get());
                fresh.remove(move.id()); transfers.release(move.key());
                if (terminal == VillagerPersonalStorageMoves.State.REVIEW) {
                    moves.put(move.identity(), new VillagerPersonalStorageMoves.Move(move.id(), move.placement(), move.identity(), move.body(),
                        move.direction(), move.item(), move.amount(), terminal, 0));
                    logger.warning("Personal storage original requires review, with no credited goods or replay: " + move.id());
                } else {
                    moves.remove(move.identity()); retry.put(move.identity(), tick + 1200);
                    if (view != null) observations.look(view);
                    logger.info("Personal storage " + move.direction() + " for character " + move.identity() + " original=" + move.id()
                        + " state=" + terminal + " actual=" + read.confirmed().map(receipt -> receipt.sources().stream().mapToInt(part -> part.moved()).sum()).orElse(0)
                        + " item=" + move.item().value());
                }
            } catch (IOException failure) { logger.warning("Personal storage original remains unsettled: " + failure.getMessage()); }
        }
    }

    Set<ActorId> activeActorIds() {
        Set<ActorId> active = new HashSet<>();
        claims.all().stream().filter(claim -> claim.state() == VillagerPersonalStorageClaims.State.PLACING)
            .filter(claim -> residents.containsKey(claim.identity())).forEach(claim -> active.add(claim.actor()));
        moves.values().stream().filter(move -> move.state() == VillagerPersonalStorageMoves.State.OPEN)
            .map(move -> residents.get(move.identity())).filter(java.util.Objects::nonNull).forEach(view -> active.add(view.actorId()));
        return Set.copyOf(active);
    }

    boolean preempt(ActorId actor, long tick) {
        boolean held = activeActorIds().contains(actor);
        claims.all().stream().filter(claim -> claim.actor().equals(actor) && claim.state() == VillagerPersonalStorageClaims.State.PLACING)
            .forEach(claim -> actions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(claim.placement())));
        moves.values().stream().filter(move -> residents.containsKey(move.identity()) && residents.get(move.identity()).actorId().equals(actor))
            .forEach(move -> { fresh.remove(move.id()); transfers.original(move.key()).ifPresent(original ->
                inventory.cancelContainerTransfer(VillagerOwnership.PLUGIN_KEY, original.operation())); });
        return held;
    }

    private record TestWish(ai.epic.core.api.inventory.ItemKey item, int target) { }
    private final Map<UUID, TestWish> testWishes = new java.util.HashMap<>();

    /**
     * Sets or clears an operator's test wish for one resident; see the class header.
     *
     * @param view the resident
     * @param item the item it is to want from its own chest, empty to clear
     * @param count how many more than it carries now
     * @return operator lines
     */
    List<String> testWish(VillagerResidentView view, Optional<ai.epic.core.api.inventory.ItemKey> item, int count) {
        UUID identity = view.resident().identityId();
        if (item.isEmpty()) {
            return List.of(testWishes.remove(identity) == null ? "No storage test wish was set for " + view.resident().identityName() + "."
                : "The storage test wish of " + view.resident().identityName() + " is cleared.");
        }
        var carried = inventory.snapshot(view.actorId()).value();
        if (carried.isEmpty() || count < 1 || count > 64) return List.of("Storage test wish refused: the count must be 1 to 64 and the resident's inventory readable.");
        int target = carried.get().aggregateCounts().getOrDefault(item.get(), 0) + count;
        testWishes.put(identity, new TestWish(item.get(), target));
        return List.of("Storage test wish set: " + view.resident().identityName() + " wants to carry " + target + " " + item.get().value()
            + ". Nothing was given or moved; the ordinary storage pass may now withdraw from its own chest. It ends when met, on clear or at a stop.");
    }

    private List<VillagerWish> withTestWish(UUID identity, List<VillagerWish> listed, Map<ai.epic.core.api.inventory.ItemKey, Integer> carried) {
        TestWish test = testWishes.get(identity);
        if (test == null) return listed;
        int held = carried.getOrDefault(test.item(), 0);
        if (held >= test.target()) { testWishes.remove(identity); return listed; }
        var wanted = new java.util.ArrayList<VillagerWish>();
        wanted.add(new VillagerWish(ai.epic.villagers.api.VillagerWishKind.WANT, ai.epic.villagers.api.VillagerWishPurpose.BUILDING,
            List.of(test.item()), test.target(), held, "an operator's storage test"));
        wanted.addAll(listed);
        return wanted;
    }

    List<String> report(VillagerResidentView view) {
        return List.of("Personal storage character=" + view.resident().identityId() + " readable=" + readable
            + " claim=" + claims.forResident(view).map(Object::toString).orElse("none")
            + " movement=" + Optional.ofNullable(moves.get(view.resident().identityId())).map(Object::toString).orElse("none"),
            "Last firsthand home contents=" + observations.lastObserved(view.resident()).value().map(Object::toString).orElse("unknown"));
    }

    VillagerHomeStorageObservations observations() { return observations; }

    Set<ai.epic.core.api.inventory.ItemKey> reserved(ActorId actor) {
        var view = residents.values().stream().filter(value -> value.actorId().equals(actor)).findFirst();
        return view.isPresent() && claims.forResident(view.get()).isEmpty() && house(view.get()).isPresent()
            ? Set.of(VillagerPersonalStorageClaims.CHEST) : Set.of();
    }

    void suspend() { activeActorIds().forEach(actor -> preempt(actor, 0)); }
    @Override public void close() { suspend(); transfers.close(); }
}
