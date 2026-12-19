package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.ContainerTransferState;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Has a village fish, for food and other things ("We need to teach villagers to fish as well for food
 * and other things"; "Fishermen, and one stand-in"), through Core's FISH world action (Core API 3.2): one request, one
 * cast, one catch from the server's own loot tables into the fisher's pockets, the rod's wear Core's.
 *
 * <p>Who: a village's fisherman fishes as its work ({@link #fisherman}); a village with none gives it to one stand-in,
 * a civilian with no work of its own ({@link #standIn}). Among eligible residents of the selected group,
 * a rod holder ranks first and actor ID breaks ties. When neither group has a free resident, one who likes fishing (Villagers
 * API 3.3 pastimes, {@link #pastimeFishers}) and carries its own rod may fish in its free time, asking for no rod. When: awake and off duty (by day), driven by no other owner,
 * not at the edge of starving (one that only starves may: fishing is food work), within
 * {@link VillagerFarmSites#MAX_CLIMB} of its village's height, never in a thunderstorm, with Core's {@code FISHING}
 * capability available, while the village is not alarmed and its chests take fish ({@link VillagerStorehouseStock}, the
 * food cap; raw cod and salmon are food). Where: {@link VillagerFishingWaters} within the village's radius, a bank at its
 * level ({@link VillagerFishingWaters#LEVEL_BLOCKS}); a spot Core
 * refuses as no longer water is read again. Leisure uses the separately surveyed dry bank.</p>
 *
 * <p>The rod: a fisher with none needs one ({@link #wishes}: a {@code NEED}, which a crafter makes from three sticks and
 * two string, or a neighbour or trader hands over); nothing is given. Each catch is kept whole, junk and treasure
 * included (Minds, as director, 2026-11-14). A caught spare rod counts as stock while one
 * usable rod stays with the fisher. Once the fisher carries {@link #DEPOSIT_AT} items of its catch, or the day's
 * fishing ends, it stores them in the village's nearest available chest. A full refusal on an original deposit
 * temporarily excludes that chest for the same fisher and item. Its next ordinary check reads the real carried
 * quantity and can try another village chest or another catch item. A village's state is said once while it stays the same,
 * naming the village and what it lacks (no fishable water, no rod, no fisher), so a watch can read each village. The
 * host {@link #preempt}s a fisher another owner takes. A hunger edge, alarm or thunderstorm stops an executing cast.
 * A fisher keeps its carried catch during an alarm or thunderstorm and may start a chest deposit once both clear.
 * Fresh water is surveyed in bounded pages between host duties. Only a new eligible duty may adopt
 * a result, after it reads the chosen water and its bank again. A request whose cancellation Core has not confirmed stays attached to its original fisher until it ends. Memory only, but for
 * what Core keeps. {@code fishing.enabled: false} stops it. Server-thread only.</p>
 */
final class VillagerFishing {
    static final long CHECK_PERIOD_TICKS = 40L;
    /** A cast waits up to 600 ticks and reels in 20 to 80 more; this leaves room for the walk. */
    static final long STEP_TIMEOUT_TICKS = 2_400L;
    static final long AFTER_FAILURE_TICKS = 600L;
    /** How long a village with no fishable water is not read again. */
    static final long NO_WATER_RETRY_TICKS = 24_000L;
    /** Items of its catch a fisher carries before it stores them. */
    static final int DEPOSIT_AT = 16;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(5);
    static final String PURPOSE = "villagers_fishing";
    static final ItemKey ROD = new ItemKey("minecraft:fishing_rod");
    /** Native catch materials. One rod is reserved for the fisher to work with. */
    static final Set<ItemKey> CATCH = Set.of(new ItemKey("minecraft:cod"), new ItemKey("minecraft:salmon"),
        new ItemKey("minecraft:tropical_fish"), new ItemKey("minecraft:pufferfish"), new ItemKey("minecraft:string"),
        new ItemKey("minecraft:stick"), new ItemKey("minecraft:leather"), new ItemKey("minecraft:leather_boots"),
        new ItemKey("minecraft:bone"), new ItemKey("minecraft:bowl"), new ItemKey("minecraft:ink_sac"),
        new ItemKey("minecraft:lily_pad"), new ItemKey("minecraft:rotten_flesh"), new ItemKey("minecraft:tripwire_hook"),
        new ItemKey("minecraft:potion"), new ItemKey("minecraft:bamboo"), new ItemKey("minecraft:name_tag"),
        new ItemKey("minecraft:saddle"), new ItemKey("minecraft:nautilus_shell"), new ItemKey("minecraft:bow"),
        new ItemKey("minecraft:enchanted_book"), ROD);
    private static final Set<String> OWN_WORK = Set.of("miner", "merchant", "trader");

    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final CapabilityService capabilities;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerFishingWaters waters;
    private final Predicate<VillagerResidentView> chestsTakeFish;
    private final Predicate<World> thundering;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final boolean enabled;
    private final Map<String, Step> steps = new HashMap<>();
    private final Map<CatchChest, Long> fullUntil = new HashMap<>();
    private final Map<String, VillagerFishingWaters.Spot> spots = new HashMap<>();
    /** Whether a resident likes fishing (Villagers API 3.3 pastimes); nobody does by default. */
    private java.util.function.Predicate<VillagerResidentView> likesFishing = view -> false;
    private final Map<String, Long> restUntil = new HashMap<>();
    private final Map<String, Long> noWaterUntil = new HashMap<>();
    /** Each village's selected fisher's missing rod, kept through other work and sleep until the character receives one. */
    private final Map<String, RodNeed> wantsRod = new HashMap<>();
    /** What each village's fishing was last said to wait on. */
    private final Map<String, String> said = new HashMap<>();
    private VillagerFishingSurveys surveys;
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * @param worldActions Core's world actions, for FISH
     * @param inventory Core's inventory, for the rod in hand and the deposits
     * @param capabilities whether Core lets a body fish
     * @param outcomes step ends learned from Core's events
     * @param catalog the village's chests
     * @param waters where a village fishes
     * @param chestsTakeFish whether a fisher's village's chests take more fish
     * @param thundering whether a world has a thunderstorm now
     * @param release ends a resident's roam and patrol before it is walked
     * @param clock wall clock for authorizations
     * @param logger where a village's fishing state is said
     * @param enabled {@code fishing.enabled}
     */
    VillagerFishing(
        final WorldActionService worldActions,
        final InventoryService inventory,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog,
        final VillagerFishingWaters waters,
        final Predicate<VillagerResidentView> chestsTakeFish,
        final Predicate<World> thundering,
        final Consumer<ActorId> release,
        final Supplier<Instant> clock,
        final Logger logger,
        final boolean enabled
    ) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.waters = Objects.requireNonNull(waters, "waters");
        this.chestsTakeFish = Objects.requireNonNull(chestsTakeFish, "chestsTakeFish");
        this.thundering = Objects.requireNonNull(thundering, "thundering");
        this.release = Objects.requireNonNull(release, "release");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.enabled = enabled;
    }

    /**
     * @param professionId a resident's role
     * @return whether it fishes as its work
     */
    static boolean fisherman(final String professionId) {
        return "fisherman".equals(professionId) || "fishmonger".equals(professionId);
    }

    /**
     * @param professionId a resident's role
     * @return whether it has no work of its own, so it may fish for a village with no fisherman
     */
    static boolean standIn(final String professionId) {
        return !VillagerRolePolicyCatalog.isGuardRole(professionId) && !VillagerRolePolicyCatalog.isFarmerRole(professionId)
            && !VillagerRolePolicyCatalog.isForesterRole(professionId) && !OWN_WORK.contains(professionId)
            && !VillagerCraftingRules.CRAFTER_ROLES.contains(professionId) && !fisherman(professionId);
    }

    /** Installs the host's server-thread scheduler and its live world and resident check. */
    void phaseSurveys(VillagerSurveySchedule.Later later, java.util.function.LongSupplier clock,
                      Predicate<VillagerResidentView> allowed) {
        this.surveys = new VillagerFishingSurveys(later, clock, allowed);
    }

    void suspendSurveys() {
        if (this.surveys != null) this.surveys.clear();
    }

    /**
     * Follows each village's step and, once a check is due, starts the next.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives
     * @param atTheEdge residents at the edge of starving, who do no work
     * @param radius a village's radius, by its key, in blocks
     */
    void tick(
        final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy,
        final Set<ActorId> atTheEdge, final java.util.function.ToIntFunction<String> radius
    ) {
        for (Map.Entry<String, Step> entry : Map.copyOf(this.steps).entrySet()) {
            final String key = entry.getKey();
            final Step step = entry.getValue();
            final boolean unsafeCast = !step.deposit() && (atTheEdge.contains(step.fisher()) || alarmed.contains(key)
                || capture.byActor(step.fisher()).filter(view -> view.villageKey().equals(key))
                    .map(view -> this.thundering.test(view.world())).orElse(false));
            this.follow(key, step, currentTick, unsafeCast);
        }
        this.restUntil.values().removeIf(until -> until <= currentTick);
        if (this.surveys != null) this.surveys.begin(currentTick, capture, alarmed, busy, atTheEdge, radius);
        final boolean due = currentTick >= this.nextCheckTick;
        if (!this.enabled || !capture.complete() || !due && (this.surveys == null || !this.surveys.hasReady())) {
            return;
        }
        if (due) {
            this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
            this.fullUntil.values().removeIf(until -> currentTick >= until);
            this.wantsRod.entrySet().removeIf(entry -> capture.byActor(entry.getValue().fisher())
                .filter(view -> view.villageKey().equals(entry.getKey()) && view.resident().identityId().equals(entry.getValue().character()))
                .filter(view -> this.carried(view.actorId()).getOrDefault(ROD, 0) <= 0).isEmpty());
        }
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            final var ready = this.surveys == null ? null : this.surveys.takeReady(key);
            if (!due && ready == null) continue;
            if (this.steps.containsKey(key) || this.restUntil.containsKey(key)) {
                continue;
            }
            final Optional<VillagerResidentView> fisher = this.fisher(key, capture, busy, atTheEdge);
            if (fisher.isEmpty()) {
                continue;
            }
            final VillagerResidentView view = fisher.orElseThrow();
            final boolean alarm = alarmed.contains(key);
            if (alarm || this.thundering.test(view.world())) {
                this.say(key, alarm ? "its alarm is up" : "a thunderstorm");
                continue;
            }
            final Map<ItemKey, Integer> carried = this.carried(view.actorId());
            final int caught = CATCH.stream().mapToInt(item -> catchAmount(carried, item)).sum();
            if (!this.chestsTakeFish.test(view)) {
                if (caught > 0) {
                    this.deposit(key, view, carried, currentTick);
                }
                this.say(key, "its chests hold all the food they take");
                continue;
            }
            if (carried.getOrDefault(ROD, 0) <= 0) {
                this.wantsRod.putIfAbsent(key, new RodNeed(view.actorId(), view.resident().identityId()));
                if (caught > 0) {
                    this.deposit(key, view, carried, currentTick);
                }
                this.say(key, view.resident().identityName() + " would fish but has no rod: it wants one, three sticks and two string,"
                    + " made by a crafter or got by trade");
                continue;
            }
            if (caught >= DEPOSIT_AT) {
                this.deposit(key, view, carried, currentTick);
                continue;
            }
            final int range = radius.applyAsInt(key);
            if (this.surveys != null && !this.surveys.allowed(view)) continue;
            final Optional<VillagerFishingWaters.Spot> spot;
            if (this.surveys == null) {
                spot = this.spot(village, range, currentTick);
            } else if (currentTick < this.noWaterUntil.getOrDefault(key, Long.MIN_VALUE)) {
                spot = Optional.empty();
            } else if (ready != null && ready.matches(village, range, view) && ready.search().found() == null) {
                this.noWaterUntil.put(key, currentTick + NO_WATER_RETRY_TICKS);
                spot = Optional.empty();
            } else {
                final var candidate = ready != null && ready.matches(village, range, view)
                    ? ready.search().found() : this.spots.get(key);
                spot = this.waters.recheck(village.center(), range, candidate);
                if (spot.isEmpty()) {
                    this.spots.remove(key);
                    this.surveys.request(village, range, view, this.waters);
                    continue;
                }
                this.spots.put(key, spot.orElseThrow());
            }
            if (spot.isEmpty()) {
                if (caught > 0) {
                    this.deposit(key, view, carried, currentTick);
                }
                this.say(key, "no fishable water within " + radius.applyAsInt(key) + " blocks and " + VillagerFishingWaters.LEVEL_BLOCKS
                    + " of its height: no water " + VillagerFishingWaters.DEPTH_BLOCKS + " deep with " + VillagerFishingWaters.OPEN_CELLS
                    + " open cells round it under open sky");
                continue;
            }
            this.cast(key, view, spot.orElseThrow(), currentTick);
        }
    }

    /**
     * @param likesFishing whether a resident likes fishing (Villagers API 3.3 pastimes): one that carries its own rod may fish
     *     in its free time when the village's fisherman or stand-in does not
     */
    void pastimeFishers(final java.util.function.Predicate<VillagerResidentView> likesFishing) {
        this.likesFishing = java.util.Objects.requireNonNull(likesFishing, "likesFishing");
    }

    /**
     * @param villageKey village cluster key
     * @param world the village's world
     * @return the bank of the village's known fishing water, where a resident may sit a while, empty when none is known
     */
    Optional<org.bukkit.Location> bank(final String villageKey, final org.bukkit.World world) {
        return Optional.ofNullable(this.spots.get(villageKey)).flatMap(spot -> this.waters.leisureBank(world, spot));
    }

    /**
     * The village's fisher now: an eligible professional or stand-in, equipped first and then by actor ID, else a pastime fisher
     * and carries its own rod; empty with a line why.
     */
    private Optional<VillagerResidentView> fisher(
        final String key, final VillagerResidentCapture capture, final Set<ActorId> busy, final Set<ActorId> atTheEdge
    ) {
        final List<VillagerResidentView> villagers = capture.residents().stream().filter(view -> view.villageKey().equals(key)).toList();
        final boolean hasFisherman = villagers.stream().anyMatch(view -> fisherman(view.professionId()));
        final java.util.function.Predicate<VillagerResidentView> able = view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty()
            && view.position() != null && !busy.contains(view.actorId()) && !atTheEdge.contains(view.actorId()) && VillagerGifts.atHome(view)
            && this.capabilities.availability(view.actorId(), ActorCapability.FISHING).value().map(CapabilityAvailability::available).orElse(false);
        // An outstanding rod order retains its receiver independently of who can actually fish now.
        // It must not bypass the profession/stand-in/pastime selection below.
        final var eligible = villagers.stream()
            .filter(view -> hasFisherman ? fisherman(view.professionId()) : standIn(view.professionId()))
            .filter(able)
            .sorted(Comparator.comparing(view -> view.actorId().toString()))
            .toList();
        final Optional<VillagerResidentView> chosen = eligible.stream()
            .filter(view -> this.carried(view.actorId()).getOrDefault(ROD, 0) > 0)
            .findFirst().or(() -> eligible.stream().findFirst());
        if (chosen.isEmpty()) {
            // One who likes fishing and carries its own rod may fish in its free time; it asks for no rod.
            final Optional<VillagerResidentView> pastime = villagers.stream().filter(this.likesFishing).filter(able)
                .filter(view -> this.carried(view.actorId()).getOrDefault(ROD, 0) > 0)
                .min(Comparator.comparing(view -> view.actorId().toString()));
            if (pastime.isPresent()) {
                return pastime;
            }
        }
        if (chosen.isEmpty() && !hasFisherman && villagers.stream().noneMatch(view -> standIn(view.professionId()))) {
            this.say(key, "nobody to fish: no fisherman and no resident without work of its own");
        }
        return chosen;
    }

    private Optional<VillagerFishingWaters.Spot> spot(final VillagerResidentCapture.Village village, final int radius, final long currentTick) {
        final VillagerFishingWaters.Spot known = this.spots.get(village.key());
        if (currentTick < this.noWaterUntil.getOrDefault(village.key(), Long.MIN_VALUE)) {
            return Optional.empty();
        }
        final Optional<VillagerFishingWaters.Spot> found = this.waters.find(village.center(), radius, known);
        found.ifPresentOrElse(spot -> this.spots.put(village.key(), spot), () -> {
            this.spots.remove(village.key());
            this.noWaterUntil.put(village.key(), currentTick + NO_WATER_RETRY_TICKS);
        });
        return found;
    }

    private void cast(final String key, final VillagerResidentView fisher, final VillagerFishingWaters.Spot spot, final long currentTick) {
        if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, fisher.actorId(), Optional.of(ROD)).succeeded()) {
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            return;
        }
        this.release.accept(fisher.actorId());
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), fisher.actorId(), WorldActionKind.FISH,
            VillagerWorldPositions.blockCenter(fisher.world(), spot.x(), spot.y(), spot.z()), Optional.of(ROD), VillagerFishingWaters.WATER,
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, fisher.resident().owner().ownerKey(), Set.of(WorldActionKind.FISH),
                PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            VillagerMutations.forAction(WorldActionKind.FISH, VillagerFishingWaters.WATER), true,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()));
        final String what = fisher.resident().identityName() + " fishes at " + spot.x() + "," + spot.y() + "," + spot.z();
        if (submitted.value().isEmpty()) {
            if ("not_water".equals(submitted.code()) || "water_covered".equals(submitted.code())) {
                this.spots.remove(key);
            }
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            this.logger.info(what + ": refused, " + submitted.code() + ".");
            return;
        }
        this.said.remove(key);
        final UUID request = submitted.value().orElseThrow().value();
        this.outcomes.watch(request);
        this.steps.put(key, new Step(fisher.actorId(), request, currentTick, null, false));
        this.logger.info(what + ".");
    }

    /** Keeps the working rod out of both the deposit threshold and the transfer quantity. */
    private static int catchAmount(final Map<ItemKey, Integer> carried, final ItemKey item) {
        return Math.max(0, carried.getOrDefault(item, 0) - (item.equals(ROD) ? 1 : 0));
    }

    private void deposit(final String key, final VillagerResidentView fisher, final Map<ItemKey, Integer> carried, final long currentTick) {
        final var chests = this.catalog.features(key, VillagerVillageFeatureKind.STORAGE).stream()
            .filter(found -> found.worldId().equals(fisher.world().getUID()) && !this.catalog.passedOver(found))
            .sorted(Comparator.comparingDouble(found -> found.target().distanceSquared(fisher.position()))).toList();
        for (ItemKey item : CATCH) {
            final int amount = catchAmount(carried, item);
            if (amount <= 0) continue;
            for (var chest : chests) {
                final var target = new CatchChest(fisher.actorId(), item, chest.worldId(), chest.x(), chest.y(), chest.z());
                if (!this.fullUntil.containsKey(target)) {
                    this.submitDeposit(key, fisher, target, amount, currentTick);
                    return;
                }
            }
        }
    }

    private void submitDeposit(final String key, final VillagerResidentView fisher, final CatchChest target,
                               final int amount, final long currentTick) {
        this.release.accept(fisher.actorId());
        final var position = VillagerWorldPositions.blockCenter(fisher.world(), target.x(), target.y(), target.z());
        final var submitted = this.inventory.submitContainerTransfer(new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, fisher.actorId(), position, ContainerTransferDirection.DEPOSIT,
            target.item(), amount, Optional.empty(), Optional.empty(), Optional.empty()));
        final String what = fisher.resident().identityName() + " goes to store its catch, " + target.item().value()
            + " x" + amount + ", at " + target.x() + "," + target.y() + "," + target.z();
        if (submitted.value().isEmpty()) {
            if (VillagerQuarry.CONTAINER_FULL.equals(submitted.code())) {
                this.fullUntil.put(target, currentTick + AFTER_FAILURE_TICKS);
            } else {
                this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            }
            this.logger.info(what + ": refused, " + submitted.code() + ".");
            return;
        }
        final UUID request = submitted.value().orElseThrow().value();
        this.outcomes.watch(request);
        this.steps.put(key, new Step(fisher.actorId(), request, currentTick, target, false));
        this.logger.info(what + ".");
    }

    /** Requests cancellation of the original cast. Only a matching terminal native status settles it. */
    private Optional<VillagerWorkOutcomes.Outcome> stopCast(final String key, final Step step) {
        if (!step.stopping()) {
            this.steps.put(key, new Step(step.fisher(), step.request(), step.startedTick(), null, true));
        }
        final var original = new WorldActionRequestId(step.request());
        return this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, original).value()
            .filter(status -> status.requestId().equals(original) && status.actorId().equals(step.fisher()))
            .filter(status -> status.state() == WorldActionState.FAILED || status.state() == WorldActionState.COMPLETED)
            .map(status -> new VillagerWorkOutcomes.Outcome(status.state() == WorldActionState.COMPLETED, status.detailCode()));
    }

    private void follow(final String key, final Step step, final long currentTick, final boolean unsafeCast) {
        var outcome = this.outcomes.outcome(step.request());
        if (outcome.isEmpty()) {
            final boolean timedOut = currentTick >= step.startedTick() + STEP_TIMEOUT_TICKS;
            if (!step.deposit() && (unsafeCast || step.stopping() || timedOut)) {
                outcome = this.stopCast(key, step);
                if (outcome.isEmpty()) {
                    return;
                }
            } else if (timedOut) {
                outcome = VillagerCoreCancels.terminalTransfer(this.inventory, step.fisher(), step.request())
                    .map(status -> status.state() == ContainerTransferState.COMPLETED
                        ? new VillagerWorkOutcomes.Outcome(true, "container_transfer_completed")
                        : new VillagerWorkOutcomes.Outcome(false, "container_transfer_failed_" + status.detailCode()));
                if (outcome.isEmpty()) {
                    return;
                }
            } else {
                return;
            }
        }
        this.outcomes.forget(step.request());
        this.steps.remove(key);
        final boolean completed = outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false);
        if (!completed) {
            final String code = outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out");
            if (!step.deposit() && (code.contains("not_water") || code.contains("water_covered") || code.contains("block_changed"))) {
                this.spots.remove(key);
            }
            final boolean calledOff = !step.deposit() && code.equals("cancelled");
            if (step.deposit() && code.equals("container_transfer_failed_" + VillagerQuarry.CONTAINER_FULL)) {
                this.fullUntil.put(step.destination(), currentTick + AFTER_FAILURE_TICKS);
            } else {
                this.restUntil.put(key, currentTick + (calledOff ? CHECK_PERIOD_TICKS : AFTER_FAILURE_TICKS));
            }
            this.logger.info((step.deposit() ? "A fisher's deposit" : "A cast") + " in village " + key + " ended without success: " + code + ".");
        }
    }

    /** Says once, while it stays the same, what a village's fishing waits on. */
    private void say(final String key, final String why) {
        if (!why.equals(this.said.put(key, why))) {
            this.logger.info("Village " + key + " fishes nothing: " + why + ".");
        }
    }

    /**
     * @param actorId a resident
     * @return its need for a rod, when it is its village's fisher and carries none
     */
    List<VillagerWish> wishes(final ActorId actorId) {
        return this.wantsRod.values().stream().anyMatch(need -> need.fisher().equals(actorId))
            ? List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL, List.of(ROD), 1, 0, "a fisherman needs a rod to fish"))
            : List.of();
    }

    /**
     * @param villageKey village cluster key
     * @return whether the village's fisher has no rod, as of the last check
     */
    boolean wantsRod(final String villageKey) {
        return this.wantsRod.containsKey(villageKey);
    }

    /** @return fishers whose step runs in Core */
    /** Protects a scheduled bank search from new optional dirt work until its result is consumed. */
    Set<ActorId> deferredDirtPitWorkers() {
        return this.surveys == null ? Set.of() : this.surveys.pendingActorIds();
    }

    Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new HashSet<>();
        this.steps.values().forEach(step -> active.add(step.fisher()));
        return Set.copyOf(active);
    }

    /**
     * Cancels a fisher's step because another owner has it now.
     *
     * @param actorId a resident
     * @param currentTick server tick
     */
    void preempt(final ActorId actorId, final long currentTick) {
        if (this.surveys != null) this.surveys.preempt(actorId);
        for (Map.Entry<String, Step> entry : Map.copyOf(this.steps).entrySet()) {
            final Step step = entry.getValue();
            if (step.fisher().equals(actorId)) {
                if (step.deposit()) {
                    this.inventory.cancelContainerTransfer(VillagerOwnership.PLUGIN_KEY, new ContainerTransferRequestId(step.request()));
                } else if (this.outcomes.outcome(step.request()).isEmpty() && this.stopCast(entry.getKey(), step).isEmpty()) {
                    return;
                }
                this.outcomes.forget(step.request());
                this.steps.remove(entry.getKey());
                this.restUntil.put(entry.getKey(), currentTick + CHECK_PERIOD_TICKS);
            }
        }
    }

    /** Forgets every step; one Core runs ends on its own. */
    void stop() {
        this.suspendSurveys();
        this.steps.values().forEach(step -> this.outcomes.forget(step.request()));
        this.steps.clear();
        this.fullUntil.clear();
        this.restUntil.clear();
        this.wantsRod.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    private Map<ItemKey, Integer> carried(final ActorId actorId) {
        return this.inventory.snapshot(actorId).value().map(snapshot -> {
            final var offhand = snapshot.equipment().get(EquipmentSlot.OFF_HAND);
            if (offhand == null || !offhand.key().equals(ROD)) return snapshot.aggregateCounts();
            final var counts = new HashMap<>(snapshot.aggregateCounts());
            counts.computeIfPresent(ROD, (item, count) -> Math.max(0, count - offhand.amount()));
            return counts;
        }).orElse(Map.of());
    }

    /** The character that asked for a rod; a replacement in the same bed inherits no order. */
    private record RodNeed(ActorId fisher, UUID character) {
    }

    /** Exact destination and carried item of a fisher's deposit, independent of later chest sightings. */
    private record CatchChest(ActorId fisher, ItemKey item, UUID world, int x, int y, int z) { }

    /** One original cast or deposit, retained until Core reports its terminal result. */
    private record Step(ActorId fisher, UUID request, long startedTick, CatchChest destination, boolean stopping) {
        boolean deposit() {
            return this.destination != null;
        }
    }
}
