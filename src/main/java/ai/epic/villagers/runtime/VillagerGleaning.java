package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequest;
import ai.epic.core.api.inventory.PickupReceipt;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PickupState;
import ai.epic.core.api.inventory.PickupStance;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.EntitySightSnapshot;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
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
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Has residents pick up items lying on the ground that they need (residents pick
 * up anything they need, a dead resident's dropped kit included, when it is safe).
 *
 * Capacity refusals briefly defer that original item for that resident while other
 * residents can still choose it. The deferral is server-thread-only and clears on stop.
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS} up to {@link #SCENES_PER_PASS} residents, taken in turn (so a
 * village of a few dozen is looked over every few seconds, before a passer-by walks on), have
 * visible entities read from {@link PerceptionService#visibleEntities}. Exact items reserved by a
 * dedicated collector are excluded from both personal and village pickup selection. A separate
 * exact farm reservation prevents a native villager from taking an active harvest stack. With phased discovery,
 * {@link VillagerGleaningSurvey} looks one or two ticks early. A complete clear sight serves
 * that same candidate; every possible item is read anew in the ordinary work decision. Each is awake, standing in a world,
 * driven by no other owner, and of a village that is not alarmed. A seen item entity
 * ({@code minecraft:item}, with Core API 2.93's {@code item}, {@code count} and
 * {@code pickup_delay} traits) is wanted when its item is among the accepted items of the
 * resident's wishes ({@link VillagerWishlists}) that still miss some, or of a village neighbour's
 * needs, which {@link VillagerGifts} then hands over, it may be taken now (no
 * pickup delay), Core identifies the original as a world or actor drop ({@link #notAPlayers}), it lies within {@link #REACH_BLOCKS}, no other resident is already going for it,
 * and it is safe: nothing the same entity sight marks hostile stands within {@link #SAFE_BLOCKS} of it, and
 * it does not lie in a {@link #harmful} block such as a berry bush, or at the bottom of a shaft, nor more than
 * {@link ai.epic.villagers.farm.VillagerFarmSites#MAX_CLIMB} above or below its village's height, nor in or beside water
 * deeper than a body stands in ({@link VillagerLevelWay#besideDeepWater}).
 * The nearest such item is picked up through Core ({@code inventory().submitPickup} naming the item
 * entity; Core walks the resident to it), after the host has ended the resident's patrol or
 * feature visit ({@code release}), since Core takes one route per actor. Each pickup's start and a
 * refusal are logged. Admission refusals name the Core actor and item entity. Mob loot logs use
 * the amount credited by the exact Core pickup receipt.
 * A village chest deposit is bounded by that receipt and
 * the amount still carried above the original pocket stock. The pickup's end comes from {@link VillagerWorkOutcomes};
 * the resident is driven until then. Past {@link #PICKUP_TIMEOUT_TICKS} it is let go once Core's
 * {@code pickupStatus} no longer shows the pickup running (its walk holds the actor's one route, so
 * other owners' requests would be refused). An alarm or {@link #PICKUP_CAP_TICKS} requests
 * cancellation. A pickup Core is committing stays reserved until a terminal outcome, so its exact
 * credit is still settled. When another owner, such as a conversation hold, takes
 * a resident on its way, {@link #preempt} cancels the pickup in Core (API 2.104) and frees the
 * resident at once; one Core is already committing finishes as usual.</p>
 *
 * <p>Exact native loot from a village's kills takes priority over ordinary wishes.
 * {@link VillagerKillLoot} supplies its source village. The same safety, reach,
 * original-item and custody checks apply. Unwanted loot that storage cannot take
 * remains in the collector's inventory.
 *
 * <p>A resident that sees nothing wished for also picks up what lies within {@link #VILLAGE_BLOCKS} of
 * its village's middle, the trade catalog prices and the storehouse is under its cap for
 * ({@link VillageGoods}, set by {@link #storing}), never an item a player threw or one whose thrower
 * Core does not report ({@link #notAPlayers}). For personal, neighbour and stock wishes, at the final native pickup the original body
 * rechecks the native owner and reads current entity sight for the exact item and its origin, including changes caused by stack merging. The resident then carries what it gained to the village's chest
 * ({@code DEPOSIT}; cancellation is requested at {@link #STORE_TIMEOUT_TICKS} and a pending deposit keeps the resident reserved
 * until Core supplies its terminal result; the goods are kept by the resident when Core refuses
 * or the walk fails), so a dead resident's goods and a harvest left lying are not lost. An item
 * lying on or over farmland ({@link #onAField}) belongs to a resident who farms. {@link VillagerFieldPickup} selects
 * a dry edge and Core constrains this pickup's route and final native transfer to the chosen stance. An item whose pickup
 * ended {@link #NO_STANCE}, lying where no body can stand by it, or whose pickup Core refused at submission as
 * {@link #NOT_AT_A_STANDING_PLACE}, or an original break-custody refusal, is left alone by everyone for
 * {@link #OUT_OF_REACH_TICKS}. Server-thread only.</p>
 */
public final class VillagerGleaning implements org.bukkit.event.Listener {
    static final long CHECK_PERIOD_TICKS = 10L;
    private static final long NO_FIT_RETRY_TICKS = 3 * CHECK_PERIOD_TICKS;
    /** How far below the ground beside it an item may lie and still be gone for, in blocks. */
    static final int DEEP_BLOCKS = 4;
    /** Blocks that hurt a body standing in them, so an item lying in one is left. */
    static final Set<String> HARMFUL = Set.of(
        "SWEET_BERRY_BUSH", "FIRE", "SOUL_FIRE", "CACTUS", "POWDER_SNOW", "WITHER_ROSE", "LAVA", "CAMPFIRE", "SOUL_CAMPFIRE"
    );

    /**
     * Whether an item lies where a resident walking to it would be hurt: in a harmful block, or on
     * magma (live 2026-10-28: a miner sent for berries dropped inside a berry field was caught in a
     * bush, fell to 0.2 health, and starved there unable to step out).
     */
    static boolean harmful(final org.bukkit.World world, final WorldPosition at) {
        final int x = (int) Math.floor(at.x());
        final int y = (int) Math.floor(at.y());
        final int z = (int) Math.floor(at.z());
        return HARMFUL.contains(world.getBlockAt(x, y, z).getType().name())
            || "MAGMA_BLOCK".equals(world.getBlockAt(x, y - 1, z).getType().name())
            || deep(world, x, y, z);
    }

    /**
     * Whether an item lies on or just over a field: farmland at its own cell (an item rests inside the farmland's
     * shorter block) or in the cell below it.
     */
    static boolean onAField(final org.bukkit.World world, final WorldPosition at) {
        final int x = (int) Math.floor(at.x());
        final int y = (int) Math.floor(at.y());
        final int z = (int) Math.floor(at.z());
        return "FARMLAND".equals(world.getBlockAt(x, y, z).getType().name())
            || "FARMLAND".equals(world.getBlockAt(x, y - 1, z).getType().name());
    }

    /**
     * Whether an item lies at the bottom of a shaft or pit: more than {@link #DEEP_BLOCKS} below the
     * ground of a column beside it, so reaching it means a drop off the rim (live 2026-10-28: guards
     * Sara and Grace fell 25 blocks into a shaft going for sweet berries lying at its bottom).
     */
    private static boolean deep(final org.bukkit.World world, final int x, final int y, final int z) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if ((dx != 0 || dz != 0) && world.getHighestBlockYAt(x + dx, z + dz) > y + DEEP_BLOCKS) {
                    return true;
                }
            }
        }
        return false;
    }

    /** At most two scene reads in one tick (Core's condition, 2026-10-23), spread over the host's passes. */
    static final int SCENES_PER_PASS = 2;
    static final double REACH_BLOCKS = 24.0D;
    static final double SAFE_BLOCKS = 16.0D;
    static final long PICKUP_TIMEOUT_TICKS = 600L;
    static final long PICKUP_CAP_TICKS = 6_000L;
    static final String ITEM_TYPE = "minecraft:item";
    /** The item fact trait naming who threw the item: {@code none}, {@code actor}, {@code player} or {@code other}. */
    static final String THROWER_TRAIT = "thrower";
    /** How near its village's middle an item nobody wishes for is still the village's to store, in blocks. */
    static final double VILLAGE_BLOCKS = 64.0D;
    /** How long the walk to the chest with such an item is followed, in ticks. */
    static final long STORE_TIMEOUT_TICKS = 600L;

    /** What a village stores of the things lying in it, and where; the host answers from its chests and caps. */
    public interface VillageGoods {
        /** Stores nothing: only wished-for items are picked up. */
        VillageGoods NONE = new VillageGoods() {
            @Override
            public boolean takes(final VillagerResidentView view, final ItemKey item) {
                return false;
            }

            @Override
            public Optional<WorldPosition> chest(final VillagerResidentView view) {
                return Optional.empty();
            }
        };

        /**
         * @return whether the resident's village has a chest, the trade catalog prices the item and the village
         *     holds less of the item's kind than its cap
         */
        boolean takes(VillagerResidentView view, ItemKey item);

        /** @return the chest of its village the resident puts such an item into */
        Optional<WorldPosition> chest(VillagerResidentView view);
    }

    private final PerceptionService perception;
    private final InventoryService inventory;
    /** What Core's code holds for a pickup whose item lies where no body can stand by it. */
    static final String NO_STANCE = "goal_column_holds_no_stance";
    /**
     * Core's refusal, at submission, of a pickup whose item does not lie at a standing place: on a counter, in a fixture,
     * floating in deep water (Core, live 2026-11-13 23:39).
     */
    static final String NOT_AT_A_STANDING_PLACE = "item_not_at_a_standing_place";
    /** Ticks an item nobody can stand by is left alone by everyone: five minutes, as long as an item lies. */
    static final long OUT_OF_REACH_TICKS = 6_000L;
    /** Items a pickup could not be stood by, and until when each is left alone. */
    private final Map<UUID, Long> deferredItems = new HashMap<>();
    private final Map<NoFit, Long> noFitUntil = new HashMap<>();
    private final VillagerWorkOutcomes outcomes;
    private final Function<ActorId, ApiResult<List<VillagerWish>>> wishes;
    private final Consumer<ActorId> release;
    private java.util.function.Predicate<ActorId> navigating = ignored -> false;
    /** Whether an item lies in or beside water deeper than a body stands in, which no gleaner is sent to. */
    private final VillagerLevelWay shore;
    private final Logger logger;
    private final Map<ActorId, Pickup> pickups = new HashMap<>();
    /** The physical claim outlives ordinary movement ownership until cancellation or actual terminal evidence. */
    private record GleanClaim(ActorId actor, ActorProviderKey body, UUID item, ItemKey kind, boolean field) { }
    private final Map<UUID,GleanClaim> gleanClaims = new HashMap<>();
    /** Residents walking a picked-up village good to the chest: the transfer and when it began. */
    private final Map<ActorId, Pickup> storing = new HashMap<>();
    private VillagerKillLoot killLoot;
    private VillageGoods goods = VillageGoods.NONE;
    private java.util.function.Supplier<Set<UUID>> reservedItems = Set::of;

    /** Supplies the current native item IDs held by a dedicated collection owner. */
    void reservedItems(java.util.function.Supplier<Set<UUID>> items) {
        this.reservedItems = java.util.Objects.requireNonNull(items, "items");
    }
    private java.util.function.Predicate<UUID> reservedHarvest = item -> false;
    private final java.util.SequencedSet<UUID> reportedHarvestClaims = new java.util.LinkedHashSet<>();

    /** Reads only the farm owner's current server-thread collection queue. */
    void reservedHarvest(final java.util.function.Predicate<UUID> reserved) {
        this.reservedHarvest = Objects.requireNonNull(reserved, "reserved");
    }

    /** Keeps the original harvest available to its farmer during active collection. */
    @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.HIGHEST, ignoreCancelled = true)
    public void onReservedHarvestPickup(final org.bukkit.event.entity.EntityPickupItemEvent event) {
        if (event.getEntity().getType() != org.bukkit.entity.EntityType.VILLAGER) return;
        final UUID item = event.getItem().getUniqueId();
        if (!this.reservedHarvest.test(item)) return;
        event.setCancelled(true);
        if (this.reportedHarvestClaims.add(item)) {
            if (this.reportedHarvestClaims.size() > 128) this.reportedHarvestClaims.removeFirst();
            this.logger.info("Reserved crop pickup refused: collector=" + event.getEntity().getUniqueId() + " entity=" + item);
        }
    }

    void killLoot(VillagerKillLoot killLoot) {
        this.killLoot = Objects.requireNonNull(killLoot, "killLoot");
    }

    private long nextCheckTick = Long.MIN_VALUE;
    private int cursor;
    private VillagerGleaningSurvey surveys;

    void phaseSurveys(VillagerSurveySchedule.Later later, java.util.function.LongSupplier clock,
                      java.util.function.Predicate<VillagerResidentView> available) {
        suspendSurveys();
        surveys = new VillagerGleaningSurvey(later, clock, available, perception);
    }

    void suspendSurveys() {
        if (surveys != null) surveys.clear();
    }

    /** Checks Core's current route before asking it to admit a pickup. */
    void navigating(final java.util.function.Predicate<ActorId> navigating) {
        this.navigating = java.util.Objects.requireNonNull(navigating, "navigating");
    }

    /**
     * Creates the owner.
     *
     * @param perception Core perception, for what a resident sees
     * @param inventory Core inventory, for the pickup
     * @param outcomes pickup ends learned from Core events
     * @param wishes each resident's wishlist
     * @param release ends a resident's patrol or feature visit before its pickup
     * @param shore whether an item lies in or beside water deeper than a body stands in
     * @param logger plugin logger
     */
    public VillagerGleaning(
        final PerceptionService perception,
        final InventoryService inventory,
        final VillagerWorkOutcomes outcomes,
        final Function<ActorId, ApiResult<List<VillagerWish>>> wishes,
        final Consumer<ActorId> release,
        final VillagerLevelWay shore,
        final Logger logger
    ) {
        this.shore = Objects.requireNonNull(shore, "shore");
        this.perception = Objects.requireNonNull(perception, "perception");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.wishes = Objects.requireNonNull(wishes, "wishes");
        this.release = Objects.requireNonNull(release, "release");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Has residents also pick up what nobody wishes for and put it into the storehouse (on what
     * lies over a cap: "nothing is lost"; Minds, the same day: any item lying in a village that its storehouse is
     * under its cap for).
     *
     * @param goods what a village stores and where
     */
    public void storing(final VillageGoods goods) {
        this.goods = Objects.requireNonNull(goods, "goods");
    }

    /**
     * Ends finished pickups and, once a check is due, starts new ones.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives now
     * @return residents that started a pickup this pass
     */
    public Set<ActorId> tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> busy
    ) {
        if (!capture.complete()) {
            suspendSurveys();
            return Set.of();
        }
        for (Map.Entry<ActorId, Pickup> entry : Map.copyOf(this.pickups).entrySet()) {
            final Pickup pickup = entry.getValue();
            final var outcome = this.outcomes.outcome(pickup.request());
            final boolean village = capture.byActor(entry.getKey())
                .map(view -> !alarmed.contains(view.villageKey()))
                .orElse(false);
            final boolean late = currentTick >= pickup.startedTick() + PICKUP_TIMEOUT_TICKS
                && (currentTick >= pickup.startedTick() + PICKUP_CAP_TICKS || !this.running(pickup.request()));
            if (outcome.isPresent() || !village || late) {
                final var settled = outcome.or(() -> this.cancelOrSettlePickup(pickup.request()));
                if (settled.isEmpty()) continue;
                final boolean taken = settled.orElseThrow().completed();
                // An item nobody can stand by is left alone a while: asking again changes nothing while it lies there
                // (live 2026-11-13: a guard's pickup of an item on a roof failed goal_column_holds_no_stance five times
                // in a minute).
                settled.filter(result -> !result.completed()
                    && (result.code().contains(NO_STANCE) || result.code().contains("break_origin_changed")))
                    .ifPresent(result -> this.deferredItems.put(pickup.item(), currentTick + OUT_OF_REACH_TICKS));
                settled.filter(result -> !result.completed()
                    && result.code().contains("inventory_full"))
                    .ifPresent(result -> this.noFitUntil.put(new NoFit(entry.getKey(), pickup.item()), currentTick + NO_FIT_RETRY_TICKS));
                this.gleanClaims.remove(pickup.request());
                this.outcomes.forget(pickup.request());
                this.pickups.remove(entry.getKey());
                final boolean mobDrop = pickup.killLoot() || MOB_DROPS.contains(pickup.kind().value());
                if (taken && (mobDrop || (village && pickup.store() != null))) {
                    this.receipt(entry.getKey(), pickup).ifPresent(receipt -> {
                        if (mobDrop) {
                            final String resident = capture.byActor(entry.getKey()).map(view -> view.resident().identityName())
                                .orElseGet(() -> entry.getKey().toString());
                            VillagerActivityLogger.plain(this.logger).info("Picked up a mob's drop: " + resident + " "
                                + receipt.item().key().value() + " x" + receipt.item().amount() + " at " + pickup.where() + ".");
                        }
                        if (village && pickup.store() != null) {
                            capture.byActor(entry.getKey()).ifPresent(view -> this.store(view, pickup, receipt.item().amount(), currentTick));
                        }
                    });
                }
            }
        }
        for (Map.Entry<ActorId, Pickup> entry : Map.copyOf(this.storing).entrySet()) {
            final Pickup deposit = entry.getValue();
            final boolean ended = this.outcomes.outcome(deposit.request()).isPresent();
            if (ended || currentTick >= deposit.startedTick() + STORE_TIMEOUT_TICKS
                && VillagerCoreCancels.terminalTransfer(this.inventory, entry.getKey(), deposit.request()).isPresent()) {
                this.outcomes.forget(deposit.request());
                this.storing.remove(entry.getKey());
            }
        }
        if (currentTick < this.nextCheckTick) {
            return Set.of();
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        this.forgetEndedGleanClaims();
        if (this.killLoot != null) this.killLoot.prune(currentTick);
        this.deferredItems.values().removeIf(until -> until <= currentTick);
        this.noFitUntil.values().removeIf(until -> until <= currentTick);
        final List<VillagerResidentView> candidates = capture.residents().stream()
            .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && view.position() != null)
            .filter(view -> !alarmed.contains(view.villageKey()))
            .filter(view -> !busy.contains(view.actorId()) && !this.pickups.containsKey(view.actorId())
                && !this.storing.containsKey(view.actorId()))
            .sorted(Comparator.comparing(view -> view.actorId().toString()))
            .toList();
        final Set<ActorId> started = new HashSet<>();
        for (int scanned = 0; scanned < Math.min(SCENES_PER_PASS, candidates.size()); scanned++) {
            final VillagerResidentView view = candidates.get(Math.floorMod(this.cursor++, candidates.size()));
            if (surveys != null && surveys.clearAt(view, currentTick)) continue;
            this.start(view, capture, currentTick).ifPresent(pickup -> {
                this.pickups.put(view.actorId(), pickup);
                started.add(view.actorId());
            });
        }
        if (surveys != null) {
            // Prediction cannot advance the real cursor or reserve the resident against its other work.
            final var available = started.isEmpty() ? candidates
                : candidates.stream().filter(view -> !started.contains(view.actorId())).toList();
            surveys.prepare(currentTick, nextCheckTick, available, cursor);
        }
        return Set.copyOf(started);
    }

    /** @return residents going to pick something up or carrying a village good to the chest */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new HashSet<>(this.pickups.keySet());
        active.addAll(this.storing.keySet());
        return Set.copyOf(active);
    }

    /** Reads the actual credit for this actor, original entity and item kind. */
    private Optional<PickupReceipt> receipt(final ActorId actor, final Pickup pickup) {
        return this.inventory.pickupReceipt(new PickupRequestId(pickup.request())).value()
            .filter(found -> found.requestId().value().equals(pickup.request()) && found.actorId().equals(actor)
                && found.itemEntity().equals(pickup.item()) && found.item().key().equals(pickup.kind()));
    }

    /** Sends a resident to the chest with the village good it just picked up: no more than it gained by the pickup. */
    private void store(final VillagerResidentView view, final Pickup pickup, final int credited, final long currentTick) {
        final int gained = Math.min(credited,
            this.carried(view.actorId(), pickup.store()) - pickup.before());
        final Optional<WorldPosition> chest = this.goods.chest(view);
        if (gained <= 0 || chest.isEmpty()) {
            return;
        }
        final ApiResult<ContainerTransferRequestId> submitted = this.inventory.submitContainerTransfer(new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, view.actorId(), chest.orElseThrow(), ContainerTransferDirection.DEPOSIT, pickup.store(), gained,
            java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty()
        ));
        final String what = view.resident().identityName() + " " + pickup.store().value() + " x" + gained;
        if (submitted.value().isEmpty()) {
            this.logger.info("Storing refused for " + what + ": " + submitted.code() + "; it keeps them.");
            return;
        }
        this.logger.info("Storing started for " + what + ", picked up in its village.");
        final UUID request = submitted.value().orElseThrow().value();
        this.outcomes.watch(request);
        this.storing.put(view.actorId(), new Pickup(request, pickup.item(), currentTick, null, 0, pickup.kind(), pickup.where(), false));
    }

    private int carried(final ActorId actorId, final ItemKey item) {
        return this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).map(held -> held.getOrDefault(item, 0)).orElse(0);
    }

    /**
     * Ends a resident's pickup because another owner, such as a conversation hold, now has it: the
     * pickup is cancelled in Core and the resident is free at once. One Core is already committing,
     * or already ended, is left to end as usual on a later pass.
     *
     * @param actorId the resident
     * @param currentTick server tick, for the common preempt contract
     * @return true when a pickup was ended
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        if (surveys != null) surveys.invalidate(actorId);
        final Pickup pickup = this.pickups.get(actorId);
        if (pickup == null || this.outcomes.outcome(pickup.request()).isPresent()
            || !VillagerCoreCancels.pickup(this.inventory, pickup.request())) {
            return false;
        }
        this.outcomes.forget(pickup.request());
        this.pickups.remove(actorId);
        this.gleanClaims.remove(pickup.request());
        this.logger.info("Pickup by " + actorId + " cut short: another owner has the resident.");
        return true;
    }

    /** Rechecks the true origin only while this gleaner's own native pickup is committing.
     * Separate authorised gifts and original-property returns keep their own custody decisions. */
    @org.bukkit.event.EventHandler(priority=org.bukkit.event.EventPriority.HIGHEST, ignoreCancelled=true)
    public void onStorePickup(org.bukkit.event.entity.EntityPickupItemEvent event) {
        if (gleanClaims.isEmpty() || event.getEntity().getType()!=org.bukkit.entity.EntityType.MANNEQUIN) { return; }
        if (!allowsGleanPickup(ActorProviderKey.paperMannequin(event.getEntity().getUniqueId()),
                event.getItem().getUniqueId(), event.getItem().getOwner() != null,
                () -> event.getEntity().isOnGround() && VillagerFieldPickup.permits(event.getEntity().getLocation(), event.getEntity().getWidth(),
                    VillagerWorldPositions.of(event.getItem().getLocation())))) {
            event.setCancelled(true);
        }
    }

    boolean allowsGleanPickup(ActorProviderKey body, UUID item, boolean owned,
                              java.util.function.BooleanSupplier currentFieldEdge) {
        for (var entry : gleanClaims.entrySet()) {
            final var claim = entry.getValue();
            if (!claim.body().equals(body) || !claim.item().equals(item)) continue;
            try {
                // Core sets COMMITTING synchronously immediately before it emits this event.
                // A different named operation or a found-property probe can use the same body/item.
                final var request = new PickupRequestId(entry.getKey());
                final var result = inventory.pickupStatus(request);
                if (result.outcome() == ai.epic.core.api.ApiOutcome.NOT_FOUND && result.code().equals("pickup_not_found")) continue;
                final var status = result.value();
                if (status.isEmpty() || !request.equals(status.get().requestId())
                    || !claim.actor().equals(status.get().actorId())) return false;
                if (status.get().state() != PickupState.COMMITTING) continue;
                final var active = pickups.get(claim.actor());
                if (owned || active == null || !entry.getKey().equals(active.request())
                    || (claim.field() && !currentFieldEdge.getAsBoolean())) return false;
                return perception.visibleEntities(claim.actor()).value().stream().flatMap(sight -> sight.entities().stream())
                    .anyMatch(fact -> fact.entityId().equals(item) && VillagerFarmProducts.availableDrop(fact, claim.kind()));
            } catch (RuntimeException unreadable) {
                return false;
            }
        }
        return true;
    }

    /** A refused cancellation keeps the original actor, item and outcome watch until exact terminal evidence. */
    private Optional<VillagerWorkOutcomes.Outcome> cancelOrSettlePickup(final UUID request) {
        final var id = new PickupRequestId(request);
        final var cancellation = this.inventory.cancelPickup(VillagerOwnership.PLUGIN_KEY, id);
        final var status = cancellation.value().isPresent() ? cancellation : this.inventory.pickupStatus(id);
        if (status.value().isPresent()) {
            final var result = status.value().orElseThrow();
            return switch (result.state()) {
                case COMPLETED -> Optional.of(new VillagerWorkOutcomes.Outcome(true, result.detailCode()));
                case CANCELLED, FAILED -> Optional.of(new VillagerWorkOutcomes.Outcome(false, result.detailCode()));
                default -> Optional.empty();
            };
        }
        if (status.outcome() == ai.epic.core.api.ApiOutcome.NOT_FOUND && "pickup_not_found".equals(status.code())) {
            return Optional.of(new VillagerWorkOutcomes.Outcome(false, status.code()));
        }
        return Optional.empty();
    }

    private void cancelGleanClaim(UUID request) {
        if (gleanClaims.containsKey(request) && VillagerCoreCancels.pickup(inventory,request)) {
            gleanClaims.remove(request);
        }
    }

    private void forgetEndedGleanClaims() {
        gleanClaims.entrySet().removeIf(entry -> {
            var active=pickups.get(entry.getValue().actor());
            if (active!=null && entry.getKey().equals(active.request())) { return false; }
            var observed=inventory.pickupStatus(new PickupRequestId(entry.getKey()));
            return observed.value().map(status -> switch(status.state()) {
                case CANCELLED, COMPLETED, FAILED -> true;
                default -> false;
            }).orElse(observed.outcome()==ai.epic.core.api.ApiOutcome.NOT_FOUND && "pickup_not_found".equals(observed.code()));
        });
    }

    /** Cancels original glean pickups before relinquishing movement. An uncertain original keeps its event guard during a park. */
    public void stop() {
        this.reportedHarvestClaims.clear();
        suspendSurveys();
        this.pickups.values().forEach(pickup -> {
            this.cancelGleanClaim(pickup.request());
            this.outcomes.forget(pickup.request());
        });
        this.pickups.clear();
        this.storing.values().forEach(deposit -> this.outcomes.forget(deposit.request()));
        this.storing.clear();
        this.deferredItems.clear();
        this.noFitUntil.clear();
        if (this.killLoot != null) this.killLoot.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /** Whether Core still runs a pickup: its walk holds the actor's one route until it ends. */
    private boolean running(final UUID request) {
        return this.inventory.pickupStatus(new PickupRequestId(request)).value()
            .map(status -> status.state() != PickupState.COMPLETED && status.state() != PickupState.CANCELLED
                && status.state() != PickupState.FAILED)
            .orElse(false);
    }

    private Optional<Pickup> start(final VillagerResidentView view, final VillagerResidentCapture capture, final long currentTick) {
        final Optional<EntitySightSnapshot> sight = this.perception.visibleEntities(view.actorId()).value();
        if (sight.isEmpty() || sight.orElseThrow().entities().stream()
                .noneMatch(fact -> ITEM_TYPE.equals(fact.entityTypeKey()))) return Optional.empty();
        final Set<UUID> claimed = new HashSet<>(this.deferredItems.keySet());
        claimed.addAll(this.reservedItems.get());
        this.pickups.values().forEach(pickup -> claimed.add(pickup.item()));
        this.gleanClaims.values().forEach(claim -> claimed.add(claim.item()));
        final WorldPosition at = VillagerWorldPositions.of(view.position());
        final boolean farms = VillagerFarmWorkCoordinator.farms(view, capture);
        final Set<UUID> fieldItems = new HashSet<>();
        final Map<UUID, Optional<PickupStance>> fieldStances = new HashMap<>();
        final List<VisibleEntityFact> safe = sight.orElseThrow().entities().stream()
            .filter(fact -> !this.noFitUntil.containsKey(new NoFit(view.actorId(), fact.entityId())))
            .filter(fact -> !harmful(view.world(), fact.position()))
            .filter(fact -> {
                if (!onAField(view.world(), fact.position())) return true;
                if (!farms) return false;
                if (ITEM_TYPE.equals(fact.entityTypeKey())) fieldItems.add(fact.entityId());
                return true;
            })
            // Within the twelve-block band of its village's height: items drift down slopes and streams (Minds, as
            // director, 2026-11-15: no walking owner leaves the band).
            .filter(fact -> Math.abs(fact.position().y() - view.villageCenter().getY()) <= ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB)
            // Nor at a lake's edge (Minds, as director, 2026-11-15: the nine columns strolls and leisure keep from).
            .filter(fact -> !this.shore.besideDeepWater(view.world(), (int) Math.floor(fact.position().x()), (int) Math.floor(fact.position().z())))
            .toList();
        if (safe.stream().noneMatch(fact -> ITEM_TYPE.equals(fact.entityTypeKey()))) return Optional.empty();
        final Set<ItemKey> wanted = new HashSet<>();
        this.wishes.apply(view.actorId()).value().orElse(List.of())
            .forEach(wish -> wanted.addAll(wish.accepted()));
        // What a neighbour needs too, which VillagerGifts hands over (a spider's
        // string lies near the village only minutes, wherever the crafter that needs it is).
        capture.residents().stream()
            .filter(other -> other.villageKey().equals(view.villageKey()) && !other.actorId().equals(view.actorId()))
            .flatMap(other -> this.wishes.apply(other.actorId()).value().orElse(List.of()).stream())
            .filter(wish -> wish.kind() == ai.epic.villagers.api.VillagerWishKind.NEED)
            .forEach(wish -> wanted.addAll(wish.accepted()));
        // Only survey a field edge for a wanted, takeable original. Share its one answer
        // if the village stock fallback considers the same original in this decision.
        final java.util.function.Predicate<VisibleEntityFact> accessible = fact -> !fieldItems.contains(fact.entityId())
            || fieldStances.computeIfAbsent(fact.entityId(), id -> VillagerFieldPickup.choose(view, fact.position())).isPresent();
        final Optional<VisibleEntityFact> loot = choose(safe, item -> true, claimed, at,
            fact -> this.killLoot != null && this.killLoot.belongsTo(view.world(), fact.entityId(), view.villageKey())
                && accessible.test(fact));
        final Optional<VisibleEntityFact> wished = choose(safe, wanted::contains, claimed, at, accessible);
        // Nothing it or a neighbour wishes for: what lies in its village and the storehouse has room for.
        final WorldPosition middle = VillagerWorldPositions.of(view.villageCenter());
        // Asked once a kind: the answer reads the village's chests.
        final Map<ItemKey, Boolean> asked = new HashMap<>();
        final Optional<VisibleEntityFact> chosen = loot.or(() -> wished).or(() -> choose(safe.stream()
            .filter(fact -> Math.hypot(fact.position().x() - middle.x(), fact.position().z() - middle.z()) <= VILLAGE_BLOCKS).toList(),
            item -> asked.computeIfAbsent(item, key -> this.goods.takes(view, key)), claimed, at, accessible));
        return chosen.flatMap(item -> {
            final ItemKey key = new ItemKey(item.traits().get("item"));
            final boolean forVillage = loot.isPresent()
                ? !wanted.contains(key) && this.goods.takes(view, key)
                : wished.isEmpty();
            final int count = count(item);
            final Optional<PickupStance> stance = fieldStances.getOrDefault(item.entityId(), Optional.empty());
            this.release.accept(view.actorId());
            if (this.navigating.test(view.actorId())) return Optional.empty();
            final PickupRequest original = new PickupRequest(
                VillagerOwnership.PLUGIN_KEY, view.actorId(), Optional.of(item.entityId()), Optional.of(key),
                Math.min(32.0D, distance(at, item.position()) + 4.0D), count, Optional.empty(), Optional.empty()
            );
            final ApiResult<PickupRequestId> submitted = stance.isPresent() ? this.inventory.submitPickup(original, stance.orElseThrow())
                : this.inventory.submitPickup(original);
            final String where = (int) Math.floor(item.position().x()) + "," + (int) Math.floor(item.position().y()) + ","
                + (int) Math.floor(item.position().z());
            final String what = view.resident().identityName() + " " + key.value() + " x" + count + " at " + where;
            if (submitted.value().isEmpty()) {
                this.logger.info("Pickup refused for " + what + ": " + submitted.code()
                    + ". actor=" + view.actorId().value() + " entity=" + item.entityId());
                if (submitted.code().equals("inventory_full")) {
                    this.noFitUntil.put(new NoFit(view.actorId(), item.entityId()), currentTick + NO_FIT_RETRY_TICKS);
                }
                if (submitted.code().contains(NOT_AT_A_STANDING_PLACE) || submitted.code().equals("break_origin_changed")) {
                    // One refused original cannot hide the other drops in the same search.
                    this.deferredItems.put(item.entityId(), currentTick + OUT_OF_REACH_TICKS);
                }
                return Optional.<Pickup>empty();
            }
            this.logger.info("Pickup started for " + what + ".");
            final UUID request = submitted.value().orElseThrow().value();
            this.outcomes.watch(request);
            this.gleanClaims.put(request, new GleanClaim(view.actorId(), view.snapshot().providerKey(), item.entityId(), key, stance.isPresent()));
            return Optional.of(new Pickup(request, item.entityId(), currentTick, forVillage ? key : null,
                forVillage ? this.carried(view.actorId(), key) : 0, key, where, loot.isPresent()));
        });
    }

    /**
     * Chooses the item a resident goes for.
     *
     * @param seen what the resident sees
     * @param wanted the items its wishes accept
     * @param claimed item entities another resident is already going for
     * @param at where the resident stands
     * @return the nearest wanted, free, takeable and safe item within reach
     */
    static Optional<VisibleEntityFact> choose(
        final List<VisibleEntityFact> seen,
        final Set<ItemKey> wanted,
        final Set<UUID> claimed,
        final WorldPosition at
    ) {
        return choose(seen, wanted::contains, claimed, at, fact -> true);
    }

    private static Optional<VisibleEntityFact> choose(
        final List<VisibleEntityFact> seen,
        final java.util.function.Predicate<ItemKey> wanted,
        final Set<UUID> claimed,
        final WorldPosition at,
        final java.util.function.Predicate<VisibleEntityFact> accessible
    ) {
        final List<VisibleEntityFact> hostile = new ArrayList<>();
        seen.stream().filter(fact -> Boolean.parseBoolean(fact.traits().get("hostile"))).forEach(hostile::add);
        return seen.stream()
            .filter(fact -> ITEM_TYPE.equals(fact.entityTypeKey()))
            .filter(VillagerGleaning::notAPlayers)
            .filter(fact -> fact.traits().containsKey("item") && wanted.test(new ItemKey(fact.traits().get("item"))))
            .filter(fact -> "0".equals(fact.traits().getOrDefault("pickup_delay", "0")))
            .filter(fact -> !claimed.contains(fact.entityId()))
            .filter(fact -> distance(at, fact.position()) <= REACH_BLOCKS)
            .filter(fact -> hostile.stream().noneMatch(threat -> distance(threat.position(), fact.position()) <= SAFE_BLOCKS))
            .filter(accessible)
            .min(Comparator.comparingDouble(fact -> distance(at, fact.position())));
    }

    /**
     * Whether an item lying in a village is known not to be a player's: Core's scene must say who threw it
     * ({@link #THROWER_TRAIT}, Core API 2.111) as {@code none} (a block's drop, mob loot, a dead resident's goods)
     * or {@code actor} (an actor's own drop). What a player threw or died with is the player's and is left where it
     * lies (Minds, 2026-11-12); so is an item with a thrower Core cannot name ({@code other}, which may be a player
     * who threw it before Core stamped such items), and one from a Core that reports no thrower at all.
     */
    static boolean notAPlayers(final VisibleEntityFact item) {
        final String thrower = item.traits().get(THROWER_TRAIT);
        return "none".equals(thrower) || "actor".equals(thrower);
    }

    private static int count(final VisibleEntityFact item) {
        try {
            return Math.max(1, Math.min(64, Integer.parseInt(item.traits().getOrDefault("count", "1"))));
        } catch (NumberFormatException unreadable) {
            return 1;
        }
    }

    private static double distance(final WorldPosition first, final WorldPosition second) {
        final double dx = first.x() - second.x();
        final double dy = first.y() - second.y();
        final double dz = first.z() - second.z();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /**
     * One resident's pickup in Core, or its walk to the chest after one: its request, the item entity, and when it
     * began; for a village good nobody wished for, also its item, how many lay there and how many of it the resident
     * carried before, so that only what it gained goes into the chest.
     */
    /** A stack temporarily passed over by the resident whose inventory could not fit it. */
    private record NoFit(ActorId actor, UUID item) { }

    private record Pickup(UUID request, UUID item, long startedTick, ItemKey store, int before, ItemKey kind, String where, boolean killLoot) {
    }

    /**
     * What a hostile mob drops, whose pick-up is said in the plugin's ordinary log, whether or not activity lines are on
     * (Minds, as director, 2026-11-15: so that string from spiders can be seen, or seen to be missing).
     */
    static final Set<String> MOB_DROPS = Set.of("minecraft:string", "minecraft:spider_eye", "minecraft:bone", "minecraft:arrow",
        "minecraft:rotten_flesh", "minecraft:gunpowder", "minecraft:ender_pearl", "minecraft:slime_ball", "minecraft:phantom_membrane",
        "minecraft:glass_bottle", "minecraft:redstone", "minecraft:glowstone_dust", "minecraft:sugar", "minecraft:stick");
}
