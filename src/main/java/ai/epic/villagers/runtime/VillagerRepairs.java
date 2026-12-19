package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.plan.VillagerGroundDamageStore;
import ai.epic.villagers.plan.VillagerPlanBlocks;
import ai.epic.villagers.plan.VillagerRepairItems;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Has each village's builders put back the blocks its plan misses (villagers repair
 * damage to their village with the blocks and tools it takes; builders are carpenters and masons
 * first, any idle civilian when none is free, and guards keep guarding).
 *
 * <p>Only recorded explosion or Enderman damage starts repair work (any destructive blast since the maintainer, 2026-12-01; a
 * player's own breaking and placing never). Every {@link #CHECK_PERIOD_TICKS} known sites and existing jobs can give free
 * builders one cell, so several builders mend several cells at once and never two the same one. The
 * cells are the missing blocks of its tracked pieces ({@link VillagerVillagePlans#missing}) that a
 * repair places itself ({@link VillagerPlanBlocks#placeableNow}) and an item places
 * ({@link VillagerRepairItems#item}), taken doors first (a missing door is a night danger), then
 * walls and every other block of a building, then paths ({@link #order}); within each the lowest
 * first, and a cell right above another still to be put back waits for it, so a wall is rebuilt
 * from the bottom up. A free builder is awake, off duty, no guard, with Core's block placement
 * available, and driven by no other owner; the {@link #BUILDER_ROLES} come first, then any other
 * resident, and one carrying the items is preferred. A farmer whose food work comes first ({@link #farmersFirst}: its
 * village has a plot to build or a resident who starves or is at the edge) is no builder, and a mend it had been given and
 * not begun is given back, said once (Minds as director, 2026-11-15).</p>
 *
 * <p>{@link VillagerGroundPreparations} can rank changed journal geometry before a regular check.
 * Selection checks the actual journal, material choice, world and center after terrain settlement.
 * Each decision reads the current materials, builder commitments and backoffs before assigning work. For ground
 * repairs, existing loads keep their sites and an idle worker wins ties against one doing interruptible work.</p>
 *
 * <p>Routine work does not make a builder busy (villagers were not repairing; live
 * on the test server a village's three workers were at berries, in a talk or sheltering each time repair
 * looked). The host names the residents held only by work a repair outranks
 * ({@link VillagerInterruptibleWork}: field work at a safe point, berry and seed gathering, an
 * encounter Villagers holds, a trade walk not yet agreed); such a resident keeps at its work while
 * its repair waits for items, and only when the step is ready is that work ended as a hold ends it
 * ({@link #takes}), the builder counted as driven from then on, and the step submitted at the next
 * check. A consumer's hold or request, shelter, a meal, bed, guard duty, a chest trip, pickup or
 * hand-over, a craft, building, the quarry and an agreed trade are not outranked.</p>
 *
 * <p>A builder places a recorded plan block only with authority from the observed explosion,
 * an empty target, and the same authority and an empty cell for every companion door or bed part.
 * A partial door is left alone. A shovel can finish only dirt this owner successfully placed for
 * the same blasted path. A player's later edit revokes that authority and cancels pending work. Confirmed physical approach failures
 * and placements Core refuses for want of a place to stand ({@link #NO_STANDPOINT}) defer only the original mob claim
 * across a stop, measured in world game ticks, and for twice as long after each one in a row
 * ({@link VillagerGroundDamage#approachWaitTicks}); any other refusal or failure, which may be about the builder or
 * the server, rests the cell {@link #SKIP_TICKS} as before. After each of them the village is queued again at once
 * ({@link #moveOn}), so its next cell is offered in the same pass or the next, and a load kept for a site with no
 * other cell to start goes with its builder to the next cell it fits. A cell with full ground on all six sides is
 * closed and dropped, said once ({@link #shutIn}).</p>
 *
 * <p>Only the surviving journal of genuine explosion and Enderman damage supplies ground work.
 * Ground that carries a pen, a wall column or a house door is mended before open ground ({@link #groundSupports}).
 * Connected cells can share a builder's actual carried load above its combined door reserve.
 * What the village's smelter makes to order is asked for by the site, up to a stack, and its builder's need
 * stands while a smelter has the order ({@link #smelterOrders}).
 * The same reserve is checked against fresh inventory before a placement. Farm priority, other
 * owners and alarms still gate service. The server thread revalidates the authorized target and
 * terrain before each request. A conflicting player edit revokes the site immediately while its
 * original native request remains watched until settlement.</p>
 */
public final class VillagerRepairs {
    /** Roles that build first. */
    public static final Set<String> BUILDER_ROLES = Set.of("carpenter", "stone_mason", "blacksmith");
    static final long CHECK_PERIOD_TICKS = 40L;
    static final long STEP_TIMEOUT_TICKS = 6_000L;
    static final long WAIT_TICKS = 6_000L;
    static final long SKIP_TICKS = 6_000L;
    /** Core's refusal of a placement no body can stand to make, which says the cell itself cannot be worked now. */
    static final String NO_STANDPOINT = "no_interaction_standpoint";
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_repair";
    static final long EXPLAIN_TICKS = 1_200L;
    /**
     * How long a village starts no mend for an item it could not get within {@link #WAIT_TICKS},
     * unless a builder comes to carry it: dirt comes only from the village's dirt pit, which digs
     * while its chests are short of it ({@link VillagerDirtPit}), so the ground waits for what
     * the village comes to hold.
     */
    static final long SHORTAGE_REST_TICKS = 12_000L;
    /** Ground cells a village reads each check to drop those something has filled again. */
    static final int FILLED_PER_CHECK = 32;
    /** Vanilla shovels used for paths, farm construction and dirt pits. */
    static final List<ItemKey> SHOVELS = List.of(
        new ItemKey("minecraft:wooden_shovel"), new ItemKey("minecraft:stone_shovel"), new ItemKey("minecraft:copper_shovel"),
        new ItemKey("minecraft:iron_shovel"),
        new ItemKey("minecraft:golden_shovel"), new ItemKey("minecraft:diamond_shovel"), new ItemKey("minecraft:netherite_shovel")
    );

    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final CapabilityService capabilities;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerVillagePlans plans;
    private final VillagerVillagePlans.Cells cells;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    /** The repair each builder has, by builder: one a builder, several a village. */
    private final Map<ActorId, Job> jobs = new java.util.LinkedHashMap<>();
    /** Completed step whose builder still has real cargo for the same site, until the next pit survey. */
    private final Map<ActorId, Job> continuing = new HashMap<>();
    private final VillagerGroundPreparations groundOrders;
    private final Map<String, Long> skipUntil = new HashMap<>();
    /** The cells the village builds and breaks, so a repair and another rule cannot undo each other unseen. */
    private VillagerCellChurn churn;

    /** @param cells the cells the village builds and breaks ({@link VillagerCellChurn}) */
    void churn(final VillagerCellChurn cells) {
        this.churn = cells;
    }
    /** The cells explosions emptied inside villages, mended after the plan's blocks; null for none. */
    private final VillagerGroundDamage ground;
    /** Until when a village does not start a mend for an item it could not get, by village and item. */
    private final Map<String, Long> shortUntil = new HashMap<>();
    /** What each village was last told it lacks to mend its ground, by item, so it is said once. */
    private final Map<String, Map<String, Integer>> shortReported = new HashMap<>();
    /** Where each village's look for cells that are filled again goes on. */
    private final Map<String, Integer> filledCursor = new HashMap<>();
    private final Map<String, Long> explainedUntil = new HashMap<>();
    private static final long PLACEMENT_RECHECK_TICKS = 600L;
    private final Set<RepairCell> pathBases = new java.util.HashSet<>();
    private final VillagerRepairCadence cadence = new VillagerRepairCadence();
    private final Set<String> planWork = new java.util.HashSet<>();
    private final Set<String> groundWork = new java.util.HashSet<>();
    private boolean unread;
    private boolean restoreOutstanding = true;
    private long nextCheckTick = Long.MIN_VALUE;
    /**
     * Farmers whose food work comes first (Minds as director, 2026-11-15, after Hollowmead's only farmer was kept from its
     * plot by ground repairs and the chest trips they ask): a village's farmers while it has a plot to build or a resident
     * who starves or is at the edge. None until the host says.
     */
    private java.util.function.Supplier<Set<ActorId>> farmersFirst = Set::of;
    /** Each farmer passed over and the village it was passed over in, said once until it is free for repairs again. */
    private final Set<ActorId> passedOverSaid = new java.util.HashSet<>();
    private DoorReserve doorReserve = DoorReserve.NONE;
    private SmelterOrders smelterOrders = SmelterOrders.NONE;
    /** The key the shortage report counts missing door blocks under. */
    private static final String DOOR_BLOCKS = "door blocks";

    /**
     * Creates the owner.
     *
     * @param worldActions Core world actions, for the placement
     * @param inventory Core inventory, for what a builder carries and holds
     * @param capabilities Core capabilities, whether placement is available
     * @param outcomes placement ends learned from Core events
     * @param plans the villages' plans and what they miss
     * @param cells reads the block now in a cell
     * @param release ends a builder's patrol or feature visit before its walk
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    public VillagerRepairs(
        final WorldActionService worldActions,
        final InventoryService inventory,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes outcomes,
        final VillagerVillagePlans plans,
        final VillagerVillagePlans.Cells cells,
        final Consumer<ActorId> release,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this(worldActions, inventory, capabilities, outcomes, plans, cells, release, clock, logger, null);
    }

    /**
     * Creates the owner with the ground explosions emptied, which it mends after the plan's blocks.
     *
     * @param worldActions Core world actions, for the placement
     * @param inventory Core inventory, for what a builder carries and holds
     * @param capabilities Core capabilities, whether placement is available
     * @param outcomes placement ends learned from Core events
     * @param plans the villages' plans and what they miss
     * @param cells reads the block now in a cell
     * @param release ends a builder's patrol or feature visit before its walk
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     * @param ground the cells explosions emptied inside villages, or null for none
     */
    public VillagerRepairs(
        final WorldActionService worldActions,
        final InventoryService inventory,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes outcomes,
        final VillagerVillagePlans plans,
        final VillagerVillagePlans.Cells cells,
        final Consumer<ActorId> release,
        final Supplier<Instant> clock,
        final Logger logger,
        final VillagerGroundDamage ground
    ) {
        this.ground = ground;
        this.groundOrders = new VillagerGroundPreparations(ground);
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.plans = Objects.requireNonNull(plans, "plans");
        this.plans.onNewMissing(this.planWork::add);

        this.cells = Objects.requireNonNull(cells, "cells");
        this.release = Objects.requireNonNull(release, "release");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Ends finished repairs and, once a check is due, starts or advances them, taking no builder
     * from other work.
     *
     * @param currentTick server tick
     * @param capture the alert's overlay of the capture
     * @param alarmed villages whose alarm is up
     * @param holders residents other owners drive now, by what drives them
     */
    public void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Map<String, Set<ActorId>> holders
    ) {
        this.tick(currentTick, capture, alarmed, holders, VillagerInterruptibleWork.NONE);
    }

    /**
     * Ends finished repairs and, once a check is due, gives each free builder of each village a
     * cell and advances the repairs under way.
     *
     * @param currentTick server tick
     * @param capture the alert's overlay of the capture
     * @param alarmed villages whose alarm is up
     * @param holders residents other owners drive now, by what drives them
     * @param work residents held only by work a repair may take them from, and how it is ended
     */
    public void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Map<String, Set<ActorId>> holders,
        final VillagerInterruptibleWork work
    ) {
        this.groundOrders.cancelInterval();
        if (!capture.complete()) {
            this.groundOrders.clear();
            return;
        }
        if (this.restoreOutstanding) {
            if (this.ground != null) this.ground.repairVillages().forEach(this.cadence::damage);
            for (String home : capture.villages().keySet()) if (this.plans.hasDamage(home)) this.cadence.damage(home);
            this.restoreOutstanding = false;
        }
        if (this.ground != null) this.groundOrders.beginDuty(currentTick);
        final Set<ActorId> busy = new java.util.HashSet<>();
        holders.values().forEach(busy::addAll);
        // Work a repair outranks does not make its resident busy: berries, field work at a safe point and the like.
        busy.removeAll(work.interruptible());
        // But a farmer whose plot or fields come first is no builder: its food work goes on, and a mend it was asked for
        // and has not begun is given back for a resident who does not farm.
        final Set<ActorId> farmers = this.farmersFirst.get();
        this.passedOverSaid.retainAll(farmers);
        for (Job job : List.copyOf(this.jobs.values())) {
            if (farmers.contains(job.builder) && job.pending == null && !job.taken) {
                this.jobs.remove(job.builder);
                this.sayPassedOver(capture.byActor(job.builder).map(view -> view.resident().identityName()).orElse(job.builder.toString()),
                    job.builder, job.village);
            }
        }
        busy.addAll(farmers);
        for (Job job : List.copyOf(this.jobs.values())) {
            this.end(job, currentTick);
        }
        this.skipUntil.values().removeIf(until -> until <= currentTick);
        for (Job visit : List.copyOf(this.continuing.values())) {
            if (alarmed.contains(visit.village) || farmers.contains(visit.builder)
                || capture.byActor(visit.builder).filter(view -> view.villageKey().equals(visit.village)
                    && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty()).isEmpty()) {
                this.releaseVisit(visit.builder, "its alarm, duty or availability changed");
            } else if (!visit.anySite && visit.site.stream()
                .noneMatch(point -> this.ground.kept(visit.village, point.x(), point.y(), point.z()))) {
                this.releaseVisit(visit.builder, "the last recorded cell at this site was filled");
            }
        }
        final boolean scheduled = currentTick >= this.nextCheckTick;
        if (scheduled) {
            this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        }
        final var villages = capture.villages();
        this.groundOrders.retain(villages.keySet());
        for (VillagerResidentCapture.Village village : villages.values()) {
            final String key = village.key();
            if (this.ground != null && this.ground.ageApproachWaits(village)) this.groundWork.add(key);
            if (alarmed.contains(key)) continue;
            final String reason = this.cadence.reason(key, currentTick);
            boolean hasReceipt = reason != null && (this.ground != null && this.ground.count(key) > 0 || this.plans.hasDamage(key));
            if (reason != null && !hasReceipt) this.cadence.forget(key);
            final boolean full = hasReceipt;
            final boolean knownPlans = (scheduled || full) && this.planWork.remove(key) && this.plans.hasDamage(key);
            final boolean knownGround = (scheduled || full) && this.groundWork.remove(key)
                && this.ground != null && this.ground.count(key) > 0;
            final boolean continuingNow = this.continuing.values().stream().anyMatch(job ->
                job.village.equals(key) && (scheduled || job.stepTick == currentTick));
            final boolean active = scheduled && this.jobs.values().stream().anyMatch(job ->
                job.village.equals(key) && job.pending == null);
            if (!full && !knownPlans && !knownGround && !active && !continuingNow) continue;
            this.unread = false;
            final List<VillagerResidentView> free = capture.residents().stream()
                .filter(view -> view.villageKey().equals(key) && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty())
                .filter(view -> view.position() != null && !busy.contains(view.actorId()))
                .filter(view -> !VillagerRolePolicyCatalog.isGuardRole(view.professionId()) && this.canPlace(view.actorId()))
                .sorted(Comparator.comparing((VillagerResidentView view) -> BUILDER_ROLES.contains(view.professionId()) ? 0 : 1)
                    .thenComparing(view -> view.actorId().toString()))
                .toList();
            if (free.isEmpty() && (knownGround || knownPlans || full)) {
                if (full && this.plans.hasDamage(key)) this.planWork.add(key);
                if (full && this.ground != null && this.ground.count(key) > 0) this.groundWork.add(key);
                if (knownGround) this.groundWork.add(key);
                if (knownPlans) this.planWork.add(key);
                if (!active && !full) continue;
            }
            if (active) for (Job job : List.copyOf(this.jobs.values())) {
                if (job.village.equals(key) && job.pending == null) {
                    this.advance(job, free, work, currentTick);
                }
            }
            if (!full && (free.isEmpty() || !knownPlans && !knownGround && !continuingNow)) {
                if (this.ground != null) this.releaseDoorStock(key, new GroundMaterialReads(key));
                continue;
            }
            final List<VillagerVillagePlans.Missing> waiting = this.waiting(key, village);
            if (!waiting.isEmpty()) {
                // The plan's blocks come first: a mend of the ground still waiting for its item gives its builder back.
                this.jobs.values().removeIf(job -> job.village.equals(key) && job.ground && job.pending == null && !job.taken
                    && (job.topUpFrom > 0 || this.carried(job) < job.count));
            }
            final List<VillagerResidentView> idle = new java.util.ArrayList<>(
                free.stream().filter(view -> !this.jobs.containsKey(view.actorId())).toList());
            // One repair a builder: every free builder takes the next cell in order, doors first.
            if (full || knownPlans) for (VillagerVillagePlans.Missing block : waiting) {
                if (idle.isEmpty()) {
                    break;
                }
                // A path that is plain ground again only needs a shovel; one that is gone is placed as dirt first.
                final boolean shovel = this.readCell(village.world(), block.x(), block.y(), block.z())
                    .map(now -> VillagerPlanBlocks.unpathed(block.blockData(), now)).orElse(false);
                final List<ItemKey> accepted = shovel ? SHOVELS : List.of(VillagerRepairItems.item(block.blockData()).orElseThrow());
                final int count = shovel ? 1 : VillagerRepairItems.count(block.blockData());
                final VillagerResidentView builder = idle.stream().filter(view -> this.carried(view.actorId(), accepted) >= count).findFirst()
                    .orElse(idle.getFirst());
                idle.remove(builder);
                final Job started = new Job(key, builder.actorId(), block, accepted, count, currentTick, shovel);
                started.worldId = village.world().getUID();
                this.releaseVisit(started.builder, "its builder was assigned a damaged plan block");
                this.jobs.put(started.builder, started);
                this.advance(started, free, work, currentTick);
            }
            if (this.ground != null && (full || knownGround || continuingNow)) {
                if (!full && !knownGround) idle.removeIf(view -> !this.continuing.containsKey(view.actorId()));
                if (full || waiting.isEmpty()) this.mendGround(key, village, idle, free, work, currentTick, full);
            }
            if (full) this.cadence.inspected(key, currentTick, reason, !this.unread,
                this.ground != null && this.ground.count(key) > 0 || !this.plans.repairableMissing(key).isEmpty());
            if (full && this.jobs.values().stream().noneMatch(job -> job.village.equals(key))) {
                this.explain(key, !waiting.isEmpty(), capture, holders, work, currentTick);
            }
        }
        if (scheduled && this.ground != null) {
            for (Job visit : List.copyOf(this.continuing.values())) {
                if (currentTick >= visit.stepTick + 2 * CHECK_PERIOD_TICKS) {
                    this.releaseVisit(visit.builder, busy.contains(visit.builder)
                        ? "another duty still holds its builder" : visit.anySite
                            ? "no other cell of its village could take it" : "no next cell was available at this site");
                }
            }
            this.ground.seen(capture.villages().keySet(), currentTick);
            if (capture.complete()) {
                this.ground.retireDeep(capture.villages().values());
            }
            // Stone is asked of a village's smelter; where nobody smelts, cobblestone stands in.
            final Set<String> smelting = capture.residents().stream()
                .filter(view -> VillagerSmelting.SMELTER_ROLES.contains(view.professionId()))
                .map(VillagerResidentView::villageKey).collect(java.util.stream.Collectors.toSet());
            this.ground.smelters(smelting::contains);
        }
        final long nextDuty = currentTick + VillagerRuntimeHost.PERIOD_TICKS;
        this.groundOrders.beforeCheck(currentTick, nextDuty, capture, alarmed, key ->
            this.cadence.reason(key, nextDuty) != null
                || nextDuty >= this.nextCheckTick && this.groundWork.contains(key));
    }

    /** Releases a carried remainder only from its own site and records why another owner can now use it. */
    private boolean releaseVisit(final ActorId builder, final String reason) {
        final Job visit = this.continuing.remove(builder);
        if (visit != null) {
            this.logger.info("Ground repair load at " + cell(visit.village, visit.block) + " released for " + builder
                + " (" + visit.item.value() + " x" + visit.fetch + " assigned): " + reason + ".");
        }
        return visit != null;
    }

    /**
     * @param farmersFirst the farmers whose plot and field work rank ahead of repairs and the chest trips they ask, while
     *     their village has a plot to build or a resident who starves or is at the edge
     */
    void farmersFirst(final java.util.function.Supplier<Set<ActorId>> farmersFirst) {
        this.farmersFirst = java.util.Objects.requireNonNull(farmersFirst, "farmersFirst");
    }

    /** Says, once while it lasts, that a farmer is kept at its food work rather than a repair. */
    private void sayPassedOver(final String name, final ActorId farmer, final String village) {
        if (this.passedOverSaid.add(farmer)) {
            this.logger.info("Village " + village + "'s repairs pass over its farmer " + name + ": its plot waits or a resident starves,"
                + " so its food work comes first and the mend goes to a resident who does not farm.");
        }
    }

    /**
     * Gives a village's idle builders the ground an explosion emptied, after the plan's blocks: cells
     * that carry something first, then the lowest ({@link VillagerGroundOrder}), one resting on another
     * still to be mended waiting for it. A cell something
     * fills again is dropped ({@link #FILLED_PER_CHECK} read a check). A builder that carries the
     * item can top up a new site visit from verified spare stock before placing. One builder at a time needs the
     * item, so the storehouse and its neighbours bring it, and an item that did not come within
     * {@link #WAIT_TICKS} is not asked for again for {@link #SHORTAGE_REST_TICKS}
     * ({@link #shortage}). A need a smelter has taken an order for stands until the order ends and holds back
     * only a second request for the same item, so the village's other cells are asked for meanwhile.
     */
    private void mendGround(
        final String key,
        final VillagerResidentCapture.Village village,
        final List<VillagerResidentView> idle,
        final List<VillagerResidentView> free,
        final VillagerInterruptibleWork work,
        final long currentTick,
        final boolean survey
    ) {
        if (this.ground.count(key) == 0) {
            this.groundOrders.forget(key);
            this.shortReported.remove(key);
            return;
        }
        final Set<String> taken = new java.util.HashSet<>();
        this.jobs.values().stream().filter(job -> job.village.equals(key)).forEach(job -> taken.add(cell(key, job.block)));
        if (survey) {
            final var kept = this.ground.surveyOrder(key);
            final int start = Math.floorMod(this.filledCursor.getOrDefault(key, 0), kept.size());
            for (int read = 0; read < Math.min(FILLED_PER_CHECK, kept.size()); read++) {
                final ai.epic.villagers.plan.VillagerGroundDamageStore.Cell cell = kept.get((start + read) % kept.size());
                if (!taken.contains(key + "|" + cell.x() + "," + cell.y() + "," + cell.z())
                    && this.readCell(village.world(), cell.x(), cell.y(), cell.z()).map(now -> !air(now)).orElse(false)) {
                    this.groundOrders.settled(key, cell.x(), cell.y(), cell.z(), false);
                }
            }
            this.filledCursor.put(key, start + FILLED_PER_CHECK);
        }
        final GroundMaterialReads materials = new GroundMaterialReads(key);
        this.releaseDoorStock(key, materials);
        if (idle.isEmpty()) {
            return;
        }
        this.shortUntil.values().removeIf(until -> until <= currentTick);
        final VillagerGroundOrder order = this.groundOrders.select(currentTick, village, Optional.empty(), this.ground.smelts(key));
        final var groups = this.ground.loads.groups(key, order.rows());
        final Map<VillagerGroundRepairLoads.Point, Double> nearby = new HashMap<>();
        for (VillagerResidentView builder : idle) {
            final Job visit = this.continuing.get(builder.actorId());
            if (visit != null) {
                for (var cell : visit.site) {
                    final double dx = (double) cell.x() - visit.block.x();
                    final double dy = (double) cell.y() - visit.block.y();
                    final double dz = (double) cell.z() - visit.block.z();
                    nearby.merge(cell, dx * dx + dy * dy + dz * dz, Math::min);
                }
            }
        }
        final var ordered = order.available(key, taken, this.skipUntil.keySet(), nearby);
        final Comparator<VillagerResidentView> byInterruption =
            Comparator.comparing(view -> work.interruptible().contains(view.actorId()));
        // What a smelter is making for one builder is asked of no second one, and holds no other item's request back.
        final Set<ItemKey> smelting = this.jobs.values().stream().filter(job -> job.village.equals(key) && job.ground
            && job.pending == null && this.smelterHas(job)).map(job -> job.item).collect(java.util.stream.Collectors.toSet());
        boolean asking = this.jobs.values().stream().anyMatch(job -> job.village.equals(key) && job.ground && job.pending == null
            && (job.topUpFrom > 0 || materials.carried(job) < job.count) && !smelting.contains(job.item));
        Job newSupply = null;
        int uncovered = 0;
        int checkedForContinuation = 0;
        final Set<VillagerGroundRepairLoads.Point> supplied = new java.util.HashSet<>();
        for (VillagerVillagePlans.Missing planned : ordered) {
            if (idle.isEmpty()) {
                break;
            }
            if (this.ground.approachDeferred(key, planned.x(), planned.y(), planned.z())) continue;
            final var point = point(planned);
            final var block = planned;
            final ItemKey item = groups.item(block.blockData()).orElseThrow();
            final int count = VillagerRepairItems.count(block.blockData());
            final Optional<VillagerResidentView> carrier = idle.stream()
                .filter(view -> !this.continuing.containsKey(view.actorId()) || this.continuesAt(view.actorId(), point, item))
                .filter(view -> materials.carried(view.actorId(), List.of(item), this.groundProfession(view)) >= count)
                .min(Comparator.comparing((VillagerResidentView view) -> !this.continuing.containsKey(view.actorId()))
                    .thenComparing(byInterruption));
            if (carrier.isEmpty() && materials.heldForDoors(item)) {
                // The village's stock of it is no more than its residents still miss for their doors: an open door
                // at night kills, an open crater does not, so the ground waits and the line says so.
                materials.reportDoorShortage(item);
                continue;
            }
            if (carrier.isEmpty() && (asking || smelting.contains(item) || this.shortUntil.containsKey(key + "|" + item.value()))) {
                continue;
            }
            if (carrier.isEmpty() && supplied.contains(new VillagerGroundRepairLoads.Point(block.x(), block.y(), block.z()))) {
                continue;
            }
            final VillagerResidentView builder = carrier.orElseGet(() -> idle.stream()
                .filter(view -> !this.continuing.containsKey(view.actorId())).min(byInterruption).orElse(null));
            if (builder == null) {
                continue;
            }
            if (this.continuing.containsKey(builder.actorId())) {
                // A different builder or player may have filled yesterday's nearest journal entry. Keep
                // this builder and its load available for the next eligible cell in the same pass.
                if (checkedForContinuation >= FILLED_PER_CHECK) {
                    continue;
                }
                checkedForContinuation++;
                final var actual = this.readCell(village.world(), block.x(), block.y(), block.z());
                if (actual.isEmpty()) {
                    continue;
                }
                if (!VillagerPlanBlocks.gone(actual.orElseThrow())) {
                    this.groundOrders.settled(key, block.x(), block.y(), block.z(), false);
                    groups.settled(point);
                    materials.invalidate();
                    continue;
                }
            }
            idle.remove(builder);
            final Job started = new Job(key, builder.actorId(), block, List.of(item), count, currentTick, false);
            started.worldId = village.world().getUID();
            started.ground = true;
            started.groundProfession = this.groundProfession(builder);
            started.claim = this.ground.claim(key, block.x(), block.y(), block.z());
            final Job previous = this.continuing.remove(started.builder);
            if (count == 1) {
                started.site = previous != null && previous.site.contains(point) ? previous.site : groups.at(point, item);
                final int held = materials.carried(started);
                final int remainingLoad = previous == null ? started.site.size() : previous.fetch;
                started.fetch = Math.min(remainingLoad, held);
                // Let an established site visit spend its actual cargo before considering another trip.
                // Only a real shared stock reader can justify delaying a worker who already carries fill.
                if (carrier.isEmpty() || (previous == null && !asking && held < remainingLoad
                    && held < VillagerGroundRepairLoads.STACK && this.doorReserve != DoorReserve.NONE
                    && !this.shortUntil.containsKey(key + "|" + item.value()))) {
                    started.doorReserve = materials.neededFor(item);
                    final int demand = this.uncoveredCells(started, materials);
                    if (demand <= 0) supplied.addAll(started.site);
                    final int target = this.groundLoad(started, demand, materials, held);
                    if (target > held) {
                        started.fetch = target;
                        started.topUpFrom = held;
                        newSupply = started;
                        uncovered = demand;
                        asking = true;
                    } else if (held == 0) {
                        idle.add(builder);
                        continue;
                    }
                }
            } else {
                asking |= carrier.isEmpty();
            }
            // A later-loaded worker chosen in this pass also covers part of this same site's demand.
            // Apply that credit before any queued wish can reach a chest, without reducing a stock-
            // limited order when plenty of cells remain.
            if (newSupply != null && newSupply != started && previous == null && carrier.isPresent()
                && newSupply.item.equals(item) && newSupply.site.contains(point)) {
                uncovered -= Math.max(count, started.fetch);
                newSupply.fetch = Math.min(newSupply.fetch, Math.max(newSupply.topUpFrom, uncovered));
                if (newSupply.fetch == newSupply.topUpFrom) {
                    if (newSupply.fetch == 0) this.jobs.remove(newSupply.builder);
                    newSupply.topUpFrom = 0;
                    newSupply = null;
                    asking = false;
                }
            }
            this.jobs.put(started.builder, started);
            if (started.topUpFrom == 0) {
                final int before = this.ground.count(key);
                this.advance(started, free, work, currentTick);
                if (this.ground.count(key) < before) groups.settled(point);
            }
            materials.invalidate();
        }
    }

    private static VillagerGroundRepairLoads.Point point(final VillagerVillagePlans.Missing block) {
        return new VillagerGroundRepairLoads.Point(block.x(), block.y(), block.z());
    }

    private boolean continuesAt(final ActorId builder, final VillagerGroundRepairLoads.Point point, final ItemKey item) {
        final Job visit = this.continuing.get(builder);
        return visit != null && visit.item.equals(item) && (visit.anySite || visit.site.contains(point));
    }

    /** Other builders keep their individual cell and the material they already carry to this site. */
    private int uncoveredCells(final Job job, final GroundMaterialReads materials) {
        final var group = job.site;
        int needed = group.size();
        for (Job other : this.jobs.values()) {
            if (other.ground && other.village.equals(job.village) && job.item.equals(other.item)
                && group.contains(new VillagerGroundRepairLoads.Point(other.block.x(), other.block.y(), other.block.z()))) {
                needed -= Math.max(other.count, materials.carried(other));
            }
        }
        for (Job visit : this.continuing.values()) {
            if (visit.village.equals(job.village) && visit.item.equals(job.item) && visit.site.contains(point(job.block))) {
                needed -= materials.carried(visit);
            }
        }
        return needed;
    }

    /** Actual carrying capacity and available chest stock bound one native withdrawal. */
    private int groundLoad(final Job job, final int needed, final GroundMaterialReads materials, final int held) {
        if (held >= needed) return Math.max(0, needed);
        final int stock = this.availableGroundStock(job, materials.stock(job.item), held == 0);
        if (stock == 0) return held;
        final int space = materials.slots(job.builder).map(snapshot ->
            snapshot.slots().isEmpty() ? (held == 0 ? 1 : 0) : VillagerGroundRepairLoads.headroom(snapshot, job.item)).orElse(0);
        return held + Math.min(needed - held, Math.min(space, stock));
    }

    private int availableGroundStock(final Job job) {
        if (job.topUpFrom > 0) job.doorReserve = this.doorBlocksNeeded(job.village, job.item);
        return this.availableGroundStock(job, this.doorReserve.stock(job.village, job.item), job.topUpFrom == 0);
    }

    private int availableGroundStock(final Job job, final int observedStock, final boolean allowNeighbour) {
        final int free = Math.max(0, observedStock - job.doorReserve);
        // A single ordinary repair can also receive its missing block from a neighbour. What a smelter of the village
        // makes to order is asked for by the site whatever the chests hold, a stack at most: an order is as many as the
        // need misses. Live 2026-11-29 on the test server: with no stone in the chests each need was for one, and 23 orders
        // ("Smelter Bella takes an order: 1 minecraft:stone") made 3 stone.
        return allowNeighbour && job.doorReserve == 0
            ? Math.max(this.smelterMakes(job) ? VillagerGroundRepairLoads.STACK : 1, free) : free;
    }

    /** Whether a job's item is one its village's smelter makes in a furnace: stone, where somebody smelts. */
    private boolean smelterMakes(final Job job) {
        return this.ground.smelts(job.village) && ai.epic.villagers.role.VillagerSmeltingRecipes.recipe(job.item).isPresent();
    }

    /**
     * Whether a smelter of the village has taken an order for what a waiting ground job needs, as the smelting owner
     * reads its own orders ({@link #smelterOrders}). False once the builder carries the block.
     */
    private boolean smelterHas(final Job job) {
        return this.smelterOrders != SmelterOrders.NONE && this.jobs.get(job.builder) == job
            && this.wishes(job.builder).stream().anyMatch(wish -> this.smelterOrders.ordered(job.village, job.builder, wish));
    }

    private int doorBlocksNeeded(final String village, final ItemKey item) {
        return ai.epic.villagers.role.VillagerNeedsPolicy.BARRICADE_BLOCKS.contains(item)
            ? this.doorReserve.missingDoorBlocks(village) : 0;
    }

    /**
     * Notes that a village could not get an item to mend its ground with, rests that item, and says
     * once what the village lacks to finish: every item under rest with how many cells need it. It
     * is said again only when a count has changed by half or by eight, or after a shortage ended
     * (an item came and a cell was mended with it) and came back.
     */
    /**
     * The items a village's repairs wait on now: those under their rest after a builder could not get them, and the item of
     * every claimed cell that can be put back now, for a crafter to
     * make for the village's chests ({@link VillagerCrafting}: "We need to add ways for the villagers to
     * get the original blocks").
     *
     * @param villageKey village cluster key
     * @return the items
     */
    public Set<ItemKey> shortItems(final String villageKey) {
        final String prefix = villageKey + "|";
        final Set<ItemKey> items = new java.util.HashSet<>();
        for (String key : this.shortUntil.keySet()) {
            if (key.startsWith(prefix)) {
                items.add(new ItemKey(key.substring(prefix.length())));
            }
        }
        // And what every claimed cell is put back with, whether or not a builder has tried it: live 2026-12-01 on the test server
        // Wallbrook's builders never took the cells of its open house, so no shortage was ever kept, no crafter made its
        // door, and an eighteenth resident died there. The crafter passes over what the chests already hold.
        for (VillagerVillagePlans.Missing cell : this.plans.repairableMissing(villageKey)) {
            if (VillagerPlanBlocks.placeableNow(cell.blockData())) {
                VillagerRepairItems.item(cell.blockData()).ifPresent(items::add);
            }
        }
        return Set.copyOf(items);
    }

    private void shortage(final String key, final ItemKey item, final long currentTick) {
        this.shortUntil.put(key + "|" + item.value(), currentTick + SHORTAGE_REST_TICKS);
        this.reportShortage(new GroundMaterialReads(key), Set.of());
    }

    /**
     * Says what a village lacks to finish mending its ground: every item under rest, and every item
     * named here as held back for doors, with how many cells need it, and how many door blocks its
     * residents still miss. Said again only when a count has changed by half or by eight or a new
     * one joined. It names where dirt comes from, the village's dirt pit ({@link VillagerDirtPit};
     * "Wood doors + dirt pit"), and each other item the village still lacks.
     */
    private void reportShortage(final GroundMaterialReads materials, final Set<String> heldBack) {
        final String key = materials.village;
        final Map<String, Integer> needs = new java.util.TreeMap<>();
        materials.damagedMaterials().forEach((item,count) -> {
            if (this.shortUntil.containsKey(key + "|" + item) || heldBack.contains(item)) {
                needs.put(item,count);
            }
        });
        final int doors = materials.doors();
        final Map<String, Integer> counted = new java.util.TreeMap<>(needs);
        if (doors > 0) {
            counted.put(DOOR_BLOCKS, doors);
        }
        final Map<String, Integer> told = this.shortReported.getOrDefault(key, Map.of());
        final boolean news = counted.entrySet().stream().anyMatch(need -> !told.containsKey(need.getKey())
            || Math.abs(need.getValue() - told.get(need.getKey())) >= Math.max(8, told.get(need.getKey()) / 2));
        if (news && !needs.isEmpty()) {
            this.shortReported.put(key, counted);
            final boolean dirt = needs.containsKey(VillagerDirtPit.DIRT.value());
            final String rest = needs.keySet().stream().filter(item -> !item.equals(VillagerDirtPit.DIRT.value()))
                .collect(java.util.stream.Collectors.joining(", "));
            this.logger.warning("Village " + key + " cannot finish mending the ground: needs " + needs.entrySet().stream()
                .map(need -> need.getKey() + " x" + need.getValue()
                    + (ai.epic.villagers.plan.VillagerGroundBlocks.isStandIn(need.getKey()) && !this.ground.smelts(key)
                        ? " (standing in for stone, since nobody here smelts)"
                        : ai.epic.villagers.plan.VillagerGroundBlocks.standIn(need.getKey()).isPresent()
                            ? " (its smelter makes it from " + ai.epic.villagers.plan.VillagerGroundBlocks.standIn(need.getKey()).orElseThrow() + ")" : ""))
                .collect(java.util.stream.Collectors.joining(", "))
                + (!dirt ? "; the ground waits for what the village comes to hold"
                    : "; dirt comes from its dirt pit, which digs while its chests are short of it, "
                        + (rest.isEmpty() ? "so the ground waits for what the pit brings up"
                            : "and the rest (" + rest + ") waits for what the village comes to hold"))
                + (doors > 0 ? "; its residents still miss " + doors + " door blocks" : "") + ".");
        }
    }

    /**
     * Current material facts shared while candidates are only being considered. A physical work
     * advance or settled journal cell ends the scope. Later decisions, including actual storehouse
     * and placement checks, read their own current facts. Available material counts suffice for
     * choosing a carrier. Only sizing a withdrawal reads its builder's physical slots. An
     * unavailable read can be retried in the same decision. The map of shortage totals retains the
     * same recorded and stand-in materials as the ordinary ground survey.
     */
    private final class GroundMaterialReads {
        private final String village;
        private final Map<ActorId, Map<ItemKey, Integer>> quantities = new HashMap<>();
        private final Map<ActorId, InventorySnapshot> slotDetails = new HashMap<>();
        private final Map<ItemKey,Integer> stocks = new HashMap<>();
        private Map<String,Integer> damage;
        private ItemKey lastReportedForDoors;
        private Integer missing;
        private VillagerGroundDamage.Fill fill;

        GroundMaterialReads(String village) { this.village = village; }

        Optional<Map<ItemKey, Integer>> counts(ActorId actor) {
            return Optional.ofNullable(quantities.computeIfAbsent(actor, id -> inventory.aggregateCounts(id).value().orElse(null)));
        }

        Optional<InventorySnapshot> slots(ActorId actor) {
            var known = slotDetails.get(actor);
            if (known != null) return Optional.of(known);
            var read = inventory.snapshot(actor).value();
            read.ifPresent(snapshot -> {
                slotDetails.put(actor, snapshot);
                quantities.put(actor, snapshot.aggregateCounts());
            });
            return read;
        }

        int carried(Job job) {
            return carried(job.builder, job.accepted, job.groundProfession);
        }

        int carried(ActorId actor, List<ItemKey> accepted, String profession) {
            return counts(actor).map(available -> spendable(available, accepted, profession)).orElse(0);
        }

        void invalidate() {
            fill = ground.fillFor(village);
            quantities.clear();
            slotDetails.clear();
            stocks.clear();
            damage = null;
            missing = null;
            lastReportedForDoors = null;
        }

        /** Consecutive cells held for the same doors produce the same warning and thresholds in this observation. */
        void reportDoorShortage(final ItemKey item) {
            if (!item.equals(lastReportedForDoors)) {
                reportShortage(this, Set.of(item.value()));
                lastReportedForDoors = item;
            }
        }

        int doors() {
            if (missing == null) missing = doorReserve.missingDoorBlocks(village);
            return missing;
        }

        int neededFor(ItemKey item) {
            return ai.epic.villagers.role.VillagerNeedsPolicy.BARRICADE_BLOCKS.contains(item) ? doors() : 0;
        }

        int stock(ItemKey item) {
            return stocks.computeIfAbsent(item, material -> doorReserve.stock(village, material));
        }

        boolean heldForDoors(ItemKey item) {
            int required = neededFor(item);
            return required > 0 && stock(item) <= required;
        }

        Map<String,Integer> damagedMaterials() {
            if (damage == null) {
                damage = new HashMap<>();
                for (var cell : ground.cells(village,Map.of(),fill)) {
                    VillagerRepairItems.item(cell.blockData()).ifPresent(item ->
                        damage.merge(item.value(), VillagerRepairItems.count(cell.blockData()), Integer::sum));
                }
            }
            return damage;
        }
    }

    /** What a village's residents still miss for their doors, and what its chests hold, as the host reads them. */
    public interface DoorReserve {
        /** Nothing missed and everything in stock, for callers without a storehouse. */
        DoorReserve NONE = new DoorReserve() {
            @Override
            public int missingDoorBlocks(final String villageKey) {
                return 0;
            }

            @Override
            public int stock(final String villageKey, final ItemKey item) {
                return Integer.MAX_VALUE;
            }
        };

        /** @return how many door blocks the village's residents still miss, all together */
        int missingDoorBlocks(String villageKey);

        /** @return how many of the item the village's chests hold */
        int stock(String villageKey, ItemKey item);
    }

    /**
     * Tells repairs what the doors still need, so mending the ground leaves it in the chests (the maintainer's
     * order of 2026-11-11 through Minds: a resident's own door blocks come before the ground).
     *
     * @param reserve the village's missing door blocks and chest stock
     */
    public void doorReserve(final DoorReserve reserve) {
        this.doorReserve = Objects.requireNonNull(reserve, "reserve");
    }

    /** Whether a smelter has taken an order for a resident's need, as the smelting owner reads its own orders. */
    @FunctionalInterface
    public interface SmelterOrders {
        /** No smelter takes orders, for callers without smelting. */
        SmelterOrders NONE = (villageKey, receiver, wish) -> false;

        /** @return true while a smelter of the village has an order for that resident's need */
        boolean ordered(String villageKey, ActorId receiver, VillagerWish wish);
    }

    /**
     * Tells repairs which needs a smelter has taken an order for, so a builder's need for stone stands while it is
     * being made. Live 2026-11-29 on the test server: "Smelter Bella takes an order: 1 minecraft:stone" at 21:21:46, "waits:
     * every furnace of its village is taken", then "dropped: the receiver no longer wishes for it" at 21:26:46, when
     * the builder's wait of {@link #WAIT_TICKS} ended its need.
     *
     * @param orders the smelting owner's read of its orders ({@code VillagerSmelting#ordered})
     */
    public void smelterOrders(final SmelterOrders orders) {
        this.smelterOrders = Objects.requireNonNull(orders, "orders");
    }

    /**
     * Tells the ground order which cells carry something a village builds or keeps, so they are mended before open
     * ground.
     *
     * @param supports for a village key, whether one of its cells carries a pen, a wall column or a house door
     *     ({@link VillagerGroundSupports#of})
     */
    void groundSupports(
        final java.util.function.Function<String, java.util.function.Predicate<VillagerGroundRepairLoads.Point>> supports
    ) {
        this.groundOrders.carrying(supports);
    }

    /**
     * Counts a village's ground cells for an operator.
     *
     * @param villageKey village cluster key
     * @return how many cells are to mend, and how many of them a builder may start now (not
     *     resting after a failure, and not waiting for an item the village could not get)
     */
    public int[] groundStatus(final String villageKey) {
        if (this.ground == null) {
            return new int[] {0, 0};
        }
        final List<ai.epic.villagers.plan.VillagerGroundDamageStore.Cell> kept = this.ground.cells(villageKey);
        final long startable = kept.stream()
            .filter(cell -> !this.ground.approachDeferred(villageKey, cell.x(), cell.y(), cell.z()))
            .filter(cell -> !this.skipUntil.containsKey(villageKey + "|" + cell.x() + "," + cell.y() + "," + cell.z()))
            .filter(cell -> VillagerRepairItems.item(cell.blockData())
                .map(item -> !this.shortUntil.containsKey(villageKey + "|" + item.value())).orElse(false))
            .count();
        return new int[] {kept.size(), (int) startable};
    }

    private void releaseDoorStock(String key, GroundMaterialReads materials) {
        // A mend still waiting for a block the doors now need gives it up, and its builder back.
        for (Job job : List.copyOf(this.jobs.values())) {
            if (job.village.equals(key) && job.ground && job.pending == null && !job.taken
                && materials.carried(job) < job.count) {
                job.doorReserve = this.doorBlocksNeeded(key, job.item);
                if (job.doorReserve > 0 && this.doorReserve.stock(key, job.item) <= job.doorReserve) {
                    this.jobs.remove(job.builder);
                }
            }
        }
    }

    /** Queues known sites for another allocation after actual work, without surveying old damage. */
    private void nextSite(Job job) {
        (job.ground ? this.groundWork : this.planWork).add(job.village);
    }

    /** World coordinates touched by submitted controls. Retained path bases come only from our own successful dirt placement. */
    private record RepairCell(UUID world, int x, int y, int z) {}

    private static boolean air(String data) {
        return data.equals("minecraft:air") || data.equals("minecraft:cave_air") || data.equals("minecraft:void_air");
    }

    private boolean permitted(Job job, org.bukkit.World world, String actual) {
        if (!world.getUID().equals(job.worldId)) return false;
        final var block = job.block;
        final var target = new RepairCell(job.worldId, block.x(), block.y(), block.z());
        if (job.ground && !this.sameClaim(job)) return false;
        if (job.shovel) {
            if (!this.pathBases.contains(target) || !actual.equals("minecraft:dirt")) return false;
        } else if (!air(actual)) return false;
        final var footprint = job.footprint();
        if (footprint.isEmpty()) return false;
        for (var part : footprint) {
            if (this.ground != null && this.ground.playerProtected(job.worldId, part.x(), part.y(), part.z())) return false;
            if (job.ground ? !this.ground.kept(job.village, part.x(), part.y(), part.z())
                    : !this.plans.authorized(job.village, part.x(), part.y(), part.z(), part.blockData())) return false;
            if (part != block && !this.readCell(world, part.x(), part.y(), part.z()).filter(VillagerRepairs::air).isPresent()) return false;
        }
        return true;
    }

    boolean repairInterest(UUID world, int x, int y, int z) {
        if (this.pathBases.contains(new RepairCell(world, x, y, z))) return true;
        return this.jobs.values().stream().anyMatch(job -> world.equals(job.worldId) && job.footprint().stream()
            .anyMatch(cell -> cell.x() == x && cell.y() == y && cell.z() == z));
    }

    void playerEdited(UUID world, int x, int y, int z) {
        this.pathBases.remove(new RepairCell(world, x, y, z));
        for (Job job : List.copyOf(this.jobs.values())) {
            if (!world.equals(job.worldId) || job.footprint().stream()
                    .noneMatch(cell -> cell.x() == x && cell.y() == y && cell.z() == z)) continue;
            this.releaseVisit(job.builder, "a player edited the repair site");
            if (job.revoked) continue;
            job.revoked = true;
            job.interrupted = true;
            if (job.pending == null) {
                this.jobs.remove(job.builder);
            } else if (this.outcomes.outcome(job.pending).or(() ->
                VillagerCoreCancels.terminalWorldAction(this.worldActions, this.outcomes, job.builder, job.pending)).isPresent()) {
                this.outcomes.forget(job.pending);
                this.jobs.remove(job.builder);
            }
        }
    }

    void damageFromMob(String key) {
        this.cadence.damage(key);
    }

    /** A missing native cell retains the inspection for a later loaded duty. */
    private Optional<String> readCell(org.bukkit.World world, int x, int y, int z) {
        var read = this.cells.blockData(world, x, y, z);
        if (read.isEmpty()) this.unread = true;
        return read;
    }

    /**
     * The cells a village may start now, in the order builders take them: doors first (a missing
     * door is a night danger), then walls and every other block of a building, then paths; within
     * each the lowest first and then the nearest the center. A cell another builder has, one that
     * waits, a path with a block over it, and a cell right above another that is still to be put back
     * (a wall is rebuilt from the bottom up) are left out.
     */
    private List<VillagerVillagePlans.Missing> waiting(final String key, final VillagerResidentCapture.Village village) {
        final Set<String> taken = new java.util.HashSet<>();
        this.jobs.values().stream().filter(job -> job.village.equals(key)).forEach(job -> taken.add(cell(key, job.block)));
        final List<VillagerVillagePlans.Missing> open = this.plans.repairableMissing(key).stream()
            .filter(block -> VillagerPlanBlocks.placeableNow(block.blockData()) && VillagerRepairItems.item(block.blockData()).isPresent())
            .filter(block -> !this.skipUntil.containsKey(cell(key, block)))
            .filter(block -> !this.coveredPath(village.world(), block))
            .toList();
        final Set<String> below = new java.util.HashSet<>(taken);
        open.forEach(block -> below.add(cell(key, block)));
        return open.stream()
            .filter(block -> !taken.contains(cell(key, block)))
            .filter(block -> !below.contains(key + "|" + block.x() + "," + (block.y() - 1) + "," + block.z()))
            .sorted(Comparator.comparingInt((VillagerVillagePlans.Missing block) -> order(block.blockData()))
                .thenComparingInt(VillagerVillagePlans.Missing::y)
                .thenComparingDouble(block -> village.center().distanceSquared(new org.bukkit.Location(
                    village.world(), block.x(), block.y(), block.z()))))
            .toList();
    }

    /**
     * Where a recorded block stands in the order of repair.
     *
     * @param blockData the recorded block data
     * @return 0 for a door, 2 for a path, 1 for anything else
     */
    static int order(final String blockData) {
        final String key = VillagerPlanBlocks.key(blockData);
        return key.endsWith("_door") ? 0 : VillagerPlanBlocks.DIRT_PATH.equals(key) ? 2 : 1;
    }

    /**
     * Reports a builder's need for the blocks of its repair.
     *
     * @param actorId a resident
     * @return the need, while its repair waits for the items
     */
    public List<VillagerWish> wishes(final ActorId actorId) {
        final Job job = this.jobs.get(actorId);
        if (job == null || job.pending != null || job.item == null) {
            return List.of();
        }
        final var pocket = this.inventory.aggregateCounts(actorId).value().orElse(Map.of());
        final int held = spendable(pocket, job.accepted, job.groundProfession);
        final int total = spendable(pocket, job.accepted, null);
        if (job.ground && held >= job.count && (job.topUpFrom == 0 || held != job.topUpFrom)) {
            return List.of();
        }
        final int wanted = job.ground && job.count == 1
            ? held + Math.min(job.fetch - held, this.availableGroundStock(job)) : job.count;
        if (wanted <= 0 || (job.ground && wanted <= held)) {
            return List.of();
        }
        // Report the real carried count so a merged wishlist still asks for the missing spare amount.
        return List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, job.accepted, wanted + total - held,
            Math.min(wanted - 1, held) + total - held, "a builder needs " + job.item.value() + " to repair the village"));
    }

    /** Quantity of the named material assigned to this builder's ground job or continuing site. */
    int reservedGround(final ActorId builder, final ItemKey item) {
        final Job current = this.jobs.get(builder);
        final Job job = current == null ? this.continuing.get(builder) : current;
        return job != null && job.ground && item.equals(job.item) ? job.fetch : 0;
    }

    /** @return builders with a running or just-taken step, or a carried load continuing at the same ground site */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new java.util.HashSet<>(this.continuing.keySet());
        this.jobs.values().stream().filter(job -> job.pending != null || job.taken).forEach(job -> active.add(job.builder));
        return Set.copyOf(active);
    }

    /**
     * Ends a builder's repair because another owner, such as a conversation hold, now has it. A
     * placement, path or door-break running in Core is asked to cancel. The job keeps its builder
     * and footprint until Core reports the original request's terminal outcome. A repair
     * still waiting for its items drives nobody and is left as it is, its need with it. A cell cut
     * short is not passed over, so the village takes it up again at its next check.
     *
     * @param actorId the builder
     * @param currentTick server tick, for the common preempt contract; nothing here waits on it
     * @return true when a repair was ended
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final boolean releasedVisit = this.releaseVisit(actorId, "another owner explicitly took its builder");
        final Job waiting = this.jobs.get(actorId);
        if (waiting == null || waiting.pending == null && !waiting.taken
            && (!waiting.ground || this.carried(waiting) < waiting.count)) {
            // A repair still waiting for its block drives nobody, so another owner's hold ends nothing: the job and its
            // need stay, and the builder is taken only once it is free (live 2026-11-11: the job was ended and started
            // again every two seconds while a talk or an encounter held its builder, 28 "cut short" lines in eight minutes).
            return releasedVisit;
        }
        final Job job = waiting;
        if (job.pending != null) {
            job.interrupted = true;
            this.end(job, currentTick);
            return true;
        }
        this.jobs.remove(actorId);
        this.nextSite(job);
        final String key = job.village;
        this.logger.info("Repair at " + job.block.x() + "," + job.block.y() + "," + job.block.z() + " in village " + key
            + " cut short: another owner has its builder; the cell is tried again.");
        return true;
    }

    /** Owns this repair controller's server-thread projection schedule and lifecycle. */
    VillagerGroundPreparations groundPreparations() {
        return this.groundOrders;
    }

    /** Persists known terminal ground outcomes before releasing watches. A still-running request remains Core-owned. */
    public void stop() {
        for (Job job : this.jobs.values()) {
            if (job.pending != null) {
                this.settleGroundAtRelease(job);
                this.outcomes.forget(job.pending);
            }
        }
        this.jobs.clear();
        this.continuing.clear();
        this.groundOrders.clear();
        this.skipUntil.clear();
        this.shortUntil.clear();
        this.shortReported.clear();
        this.nextCheckTick = Long.MIN_VALUE;
        this.cadence.clear();
        this.restoreOutstanding = true;
        this.pathBases.clear();
        this.planWork.clear();
        this.groundWork.clear();
    }

    /** Places the block once the builder carries the items and is free; gives up after waiting too long. */
    private void advance(
        final Job job, final List<VillagerResidentView> free, final VillagerInterruptibleWork work, final long currentTick
    ) {
        final String key = job.village;
        if (job.ground && !this.ground.kept(key, job.block.x(), job.block.y(), job.block.z())) {
            this.jobs.remove(job.builder);
            this.keepGroundLoad(job, currentTick);
            return;
        }
        if (job.ground && currentTick >= job.waitFromTick + WAIT_TICKS && this.smelterHas(job)) {
            // A smelter has taken an order for what this builder waits on: the need stands, or the order dies with it.
            job.waitFromTick = currentTick;
        }
        if (job.ground && currentTick >= job.waitFromTick + WAIT_TICKS) {
            // A builder still missing material reports a shortage; a loaded worker can also have timed out under pressure.
            this.jobs.remove(job.builder);
            if (this.carried(job) < job.count) {
                this.shortage(key, job.item, currentTick);
                this.groundWork.add(key);
            }
            return;
        }
        if (!job.ground && currentTick >= job.startedTick + WAIT_TICKS) {
            this.drop(job, currentTick, "waited too long for " + job.count + " " + job.item.value());
            return;
        }
        final Optional<VillagerResidentView> builder = free.stream().filter(view -> view.actorId().equals(job.builder)).findFirst();
        if (builder.isEmpty() || currentTick < job.notBeforeTick) {
            return;
        }
        final int held = this.carried(job);
        if (held < job.count) {
            job.topUpFrom = 0;
            return;
        }
        if (job.topUpFrom > 0) {
            // Storehouse runs before construction. Give its ordinary dispatch a full interval.
            // While it owns the actor the free-builder check above already prevents a placement.
            if (held == job.topUpFrom && currentTick < job.startedTick + 2 * VillagerStorehouse.CHECK_PERIOD_TICKS
                && this.availableGroundStock(job) > 0) return;
            job.fetch = Math.min(job.fetch, held);
            job.topUpFrom = 0;
        }
        final VillagerVillagePlans.Missing block = job.block;
        final Optional<String> read = this.readCell(builder.orElseThrow().world(), block.x(), block.y(), block.z());
        if (read.isEmpty()) {
            // The cell's chunk is not loaded (no player or body near it); the repair waits for it (live 2026-10-23).
            return;
        }
        final String now = read.orElseThrow();
        if (job.ground && !air(now)) {
            this.jobs.remove(job.builder);
            this.groundOrders.settled(key, block.x(), block.y(), block.z(), false);
            this.keepGroundLoad(job, currentTick);
            return;
        }
        if (!this.permitted(job, builder.orElseThrow().world(), now)) {
            this.jobs.remove(job.builder);
            this.skipUntil.put(cell(key, block), currentTick + PLACEMENT_RECHECK_TICKS);
            return;
        }
        if (this.takes(job, builder.orElseThrow(), work, currentTick)) {
            return;
        }
        final String who = "Builder " + builder.orElseThrow().resident().identityName();
        if (!job.shovel && this.churn != null && !this.churn.mayChange(builder.orElseThrow().world().getUID(), block.x(), block.y(), block.z(),
            VillagerCellChurn.Change.BUILT, who, currentTick)) {
            this.jobs.remove(job.builder);
            this.skipUntil.put(cell(key, block), currentTick + VillagerCellChurn.WINDOW_TICKS);
            this.keepGroundLoad(job, currentTick);
            return;
        }
        final var pocket = this.inventory.aggregateCounts(job.builder).value().orElse(Map.of());
        final ItemKey hand = job.accepted.stream()
            .filter(item -> spendable(pocket, List.of(item), job.groundProfession) > 0).findFirst()
            .orElse(job.item);
        if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, job.builder, Optional.of(hand)).succeeded()) {
            this.drop(job, currentTick, who + " could not take " + hand.value() + " in hand");
            return;
        }
        this.release.accept(job.builder);
        if (this.jobs.get(job.builder) != job || (job.ground && this.carried(job) < job.count)
                || !this.permitted(job, builder.orElseThrow().world(),
                this.readCell(builder.orElseThrow().world(), block.x(), block.y(), block.z()).orElse(""))) {
            this.jobs.remove(job.builder, job);
            return;
        }
        final boolean twoCell = VillagerRepairItems.twoCell(block.blockData());
        // A shovel used on plain ground makes the path again; anything else is placed in its recorded state.
        final WorldActionKind kind = job.shovel ? WorldActionKind.USE_ITEM_ON_BLOCK : WorldActionKind.PLACE_BLOCK;
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), job.builder, kind,
            VillagerWorldPositions.blockCenter(builder.orElseThrow().world(), block.x(), block.y(), block.z()), Optional.of(hand),
            VillagerPlanBlocks.key(now),
            new WorldActionAuthorization(
                VillagerOwnership.PLUGIN_KEY, builder.orElseThrow().resident().owner().ownerKey(), Set.of(kind),
                PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)
            ),
            twoCell ? new MutationConstraints(true, false, true, true, 2) : MutationConstraints.strictSingleBlock(),
            true, Optional.empty(), Optional.empty(), Optional.empty(),
            job.shovel ? Optional.empty() : Optional.of(VillagerRepairItems.placedState(block.blockData()))
        ));
        final String what = who + " requests " + (job.shovel ? "a path repair at " : job.ground ? "a ground repair at " : "a repair at ") + block.x() + "," + block.y() + ","
            + block.z() + " with " + hand.value() + (job.count > 1 ? " x" + job.count : "");
        if (submitted.value().isEmpty() && job.ground && NO_STANDPOINT.equals(submitted.code())) {
            this.noStandpoint(job, builder.orElseThrow().world(), currentTick, what + " refused: " + submitted.code());
            return;
        }
        if (submitted.value().isEmpty()) {
            this.drop(job, currentTick, what + " refused: " + submitted.code());
            return;
        }
        job.pending = submitted.value().orElseThrow().value();
        job.stepTick = currentTick;
        job.taken = false;
        if (job.ground) {
            final var world = builder.orElseThrow().world();
            this.outcomes.watch(job.pending, () -> job.endedGameTick = world.getGameTime());
        } else {
            this.outcomes.watch(job.pending);
        }
        this.logger.info(what + " (request " + job.pending + ").");
    }

    /**
     * Takes a builder that is ready for its step from work a repair outranks: that work is ended as
     * a hold ends it, the builder counts as driven from then on so nothing else claims it, and the
     * step is submitted at the next check, by when Core has let go of the cut-short request.
     *
     * @return true when the builder was taken now, so the step waits a check
     */
    private boolean takes(
        final Job job, final VillagerResidentView builder, final VillagerInterruptibleWork work, final long currentTick
    ) {
        if (job.taken || !work.interruptible().contains(job.builder)) {
            return false;
        }
        work.leave().accept(job.builder, currentTick);
        job.taken = true;
        job.notBeforeTick = currentTick + CHECK_PERIOD_TICKS;
        this.logger.info("Builder " + builder.resident().identityName() + " leaves its work to repair " + job.block.x() + ","
            + job.block.y() + "," + job.block.z() + " in village " + job.village + ".");
        return true;
    }

    private boolean sameClaim(final Job job) {
        return job.claim != null && this.ground.claim(job.village, job.block.x(), job.block.y(), job.block.z()) == job.claim;
    }

    /** Only a confirmed native approach timeout or exhausted route spends the cell's normal physical failure delay. */
    private boolean deferFailedApproach(final Job job, final VillagerWorkOutcomes.Outcome outcome) {
        if (!job.ground || outcome.completed() || job.endedGameTick < 0 || VillagerMutations.notYet(outcome.code())
            || VillagerMutations.playerPlaced(outcome.code())) return false;
        final String code = outcome.code();
        if (!code.equals("world_action_failed_approach_timed_out") && !code.startsWith("world_action_failed_approach_failed_")) return false;
        return this.ground.approachFailed(job.village, job.claim, job.endedGameTick);
    }

    private void settleGroundAtRelease(final Job job) {
        if (!job.ground || !sameClaim(job)) return;
        this.outcomes.outcome(job.pending).ifPresent(outcome -> {
            if (outcome.completed()) {
                this.groundOrders.settled(job.village, job.block.x(), job.block.y(), job.block.z(), true);
            } else {
                this.deferFailedApproach(job, outcome);
            }
        });
    }

    private void end(final Job job, final long currentTick) {
        if (job.pending == null) {
            return;
        }
        final String key = job.village;
        final var outcome = this.outcomes.outcome(job.pending).or(() -> {
            if ((!job.interrupted && currentTick < job.stepTick + STEP_TIMEOUT_TICKS)
                || currentTick < job.nextCancelTick) return Optional.empty();
            job.nextCancelTick = currentTick + CHECK_PERIOD_TICKS;
            return VillagerCoreCancels.terminalWorldAction(this.worldActions, this.outcomes, job.builder, job.pending);
        });
        if (outcome.isEmpty()) return;
        this.outcomes.forget(job.pending);
        this.jobs.remove(job.builder);
        if (job.revoked) return;
        if (job.ground && !sameClaim(job)) {
            this.nextSite(job);
            return;
        }
        if (outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
            this.nextSite(job);
            if (!job.ground) {
                if (this.ground != null && this.ground.count(key) > 0) this.groundWork.add(key);
                var target = new RepairCell(job.worldId, job.block.x(), job.block.y(), job.block.z());
                if (!job.shovel && VillagerPlanBlocks.DIRT_PATH.equals(VillagerPlanBlocks.key(job.block.blockData()))) {
                    this.pathBases.add(target);
                } else {
                    this.pathBases.remove(target);
                    for (var cell : job.footprint()) this.plans.playerEdited(job.worldId, cell.x(), cell.y(), cell.z());
                }
            }
        }
        if (job.ground && outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
            this.groundOrders.settled(key, job.block.x(), job.block.y(), job.block.z(), true);
            job.fetch = Math.max(0, job.fetch - job.count);
            this.keepGroundLoad(job, currentTick);
            // The item came after all: its shortage is over, and is told again if it comes back.
            this.shortUntil.remove(key + "|" + job.item.value());
            final Map<String, Integer> told = this.shortReported.get(key);
            if (told != null) {
                final Map<String, Integer> left = new HashMap<>(told);
                left.remove(job.item.value());
                this.shortReported.put(key, left);
            }
            this.logger.info("Ground at " + job.block.x() + "," + job.block.y() + "," + job.block.z() + " in village " + key
                + " mended (request " + job.pending + ").");
            return;
        }
        if (outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
            if (!this.pathBases.contains(new RepairCell(job.worldId, job.block.x(), job.block.y(), job.block.z()))) {
                this.skipUntil.put(cell(key, job.block), currentTick + PLACEMENT_RECHECK_TICKS);
            }
            this.logger.info("Repair at " + job.block.x() + "," + job.block.y() + "," + job.block.z() + " in village " + key
                + " done (request " + job.pending + ").");
            return;
        }
        final String code = outcome.orElseThrow().code();
        if (job.interrupted && ("cancelled".equals(code) || "world_action_failed_cancelled".equals(code))) {
            this.nextSite(job);
            return;
        }
        if (this.pauseGround(job, currentTick, code)) {
            return;
        }
        this.keepGroundLoad(job, currentTick);
        if (VillagerMutations.playerPlaced(code)) {
            // the maintainer's rule: a player's block is not an actor's to break; the plan's block waits for the player.
            this.skipUntil.put(cell(key, job.block), currentTick + VillagerMutations.PLAYER_PLACED_REST_TICKS);
            this.logger.warning("Repair at " + job.block.x() + "," + job.block.y() + "," + job.block.z() + " in village " + key
                + " is left alone: a player placed what stands there.");
            return;
        }
        if (outcome.isEmpty() || !this.deferFailedApproach(job, outcome.orElseThrow())) {
            this.skipUntil.put(cell(key, job.block), currentTick
                + (VillagerMutations.notYet(code) ? VillagerMutations.PROVENANCE_RETRY_TICKS : SKIP_TICKS));
        }
        this.logger.info("Repair at " + job.block.x() + "," + job.block.y() + "," + job.block.z() + " in village " + key
            + " ended without success: " + code + " (request " + job.pending + ").");
        this.moveOn(job);
    }

    /**
     * Ends a ground job whose placement Core refused at submission because no body can stand to make it
     * ({@link #NO_STANDPOINT}). The cell waits by the world's own clock, as after a failed approach and for longer
     * after each failure in a row, so the wait outlasts a stop; a cell closed in on every side is dropped instead; and
     * the village moves on ({@link #moveOn}). Every other refusal is {@link #drop}'s.
     */
    private void noStandpoint(final Job job, final org.bukkit.World world, final long currentTick, final String why) {
        final String key = job.village;
        final VillagerVillagePlans.Missing block = job.block;
        this.jobs.remove(job.builder);
        this.keepGroundLoad(job, currentTick);
        if (this.shutIn(world, block)) {
            this.groundOrders.settled(key, block.x(), block.y(), block.z(), false);
            this.logger.info("Ground at " + block.x() + "," + block.y() + "," + block.z() + " in village " + key
                + " is closed in by full ground on all six sides, so nothing can be placed there; it is counted as filled and"
                + " leaves the cells to mend.");
        } else {
            if (!this.ground.approachFailed(key, job.claim, world.getGameTime())) {
                // The claim changed under the request: the cell still rests, so it is not asked for again at once.
                this.skipUntil.put(cell(key, block), currentTick + SKIP_TICKS);
            }
            this.logger.info("Repair at " + block.x() + "," + block.y() + "," + block.z() + " in village " + key + " "
                + why + "; the cell waits.");
        }
        this.moveOn(job);
    }

    /**
     * Moves a village on from a ground cell that failed: the village is queued again, so its next cell in order is
     * offered at the next check and not at the next game day, and a load its builder keeps goes to whichever cell it
     * fits when the failed cell's own site has no other to start. Live 2026-11-29 on the test server: Firholt's lowest cell
     * 607,59,-1134 was refused nine times in two hours, each time followed four seconds later by "Ground repair load
     * ... released ... no next cell was available at this site", and its other dirt cell 607,62,-1089 was first
     * offered at the very end, though the village held 136 dirt.
     */
    private void moveOn(final Job job) {
        if (!job.ground) {
            return;
        }
        this.nextSite(job);
        if (this.continuing.get(job.builder) == job) {
            job.anySite = !this.siteOffersAnother(job);
        }
    }

    /** Whether a failed cell's site holds another recorded cell a builder may start now: not waiting, and resting on no hole. */
    private boolean siteOffersAnother(final Job job) {
        for (VillagerGroundRepairLoads.Point cell : job.site) {
            if ((cell.x() != job.block.x() || cell.y() != job.block.y() || cell.z() != job.block.z())
                && this.ground.kept(job.village, cell.x(), cell.y(), cell.z())
                && !this.ground.kept(job.village, cell.x(), cell.y() - 1, cell.z())
                && !this.ground.approachDeferred(job.village, cell.x(), cell.y(), cell.z())
                && !this.skipUntil.containsKey(job.village + "|" + cell.x() + "," + cell.y() + "," + cell.z())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether full ground stands on all six sides of a cell, so no body can stand against a side of it and nothing can
     * be placed there ({@code VillagerGroundBlocks#fullGround}). A side that is not read, or holds anything else,
     * leaves the cell open. Live 2026-11-29 on the test server: Stonefield's 799,64,597, sealed on all six sides by the cells
     * mended around it, was refused {@code no_interaction_standpoint} five times in two hours.
     */
    private boolean shutIn(final org.bukkit.World world, final VillagerVillagePlans.Missing block) {
        final int[][] sides = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        for (int[] side : sides) {
            if (!this.cells.blockData(world, block.x() + side[0], block.y() + side[1], block.z() + side[2])
                .map(ai.epic.villagers.plan.VillagerGroundBlocks::fullGround).orElse(false)) {
                return false;
            }
        }
        return true;
    }

    /** Carries the same site's actual remainder onward after either a commit or a local obstacle. */
    private void keepGroundLoad(final Job job, final long currentTick) {
        if (!job.interrupted && job.ground && job.fetch > 0 && this.carried(job) >= job.count) {
            job.stepTick = currentTick;
            this.continuing.put(job.builder, job);
        }
    }

    /** A server-pressure refusal spends no item and releases only the submitted physical request. */
    private boolean pauseGround(final Job job, final long currentTick, final String code) {
        if (!job.ground || !VillagerMutations.paused(code)) {
            return false;
        }
        job.pending = null;
        job.taken = true;
        job.notBeforeTick = currentTick + VillagerMutations.PROVENANCE_RETRY_TICKS;
        this.jobs.put(job.builder, job);
        this.logger.info("Ground repair at " + job.block.x() + "," + job.block.y() + "," + job.block.z() + " in village " + job.village
            + " waits for server pressure to ease; its builder keeps the assigned material.");
        return true;
    }

    private void drop(final Job job, final long currentTick, final String why) {
        if (this.pauseGround(job, currentTick, why)) {
            return;
        }
        final String key = job.village;
        this.jobs.remove(job.builder);
        this.keepGroundLoad(job, currentTick);
        // A refusal for Core's pause for server pressure says nothing about the cell: it is asked again shortly.
        this.skipUntil.put(cell(key, job.block), currentTick + (VillagerMutations.paused(why) ? VillagerMutations.PROVENANCE_RETRY_TICKS : SKIP_TICKS));
        this.logger.info("Repair at " + job.block.x() + "," + job.block.y() + "," + job.block.z() + " in village " + key + " "
            + why + "; the cell waits.");
        this.moveOn(job);
    }

    /** Logs, at most every {@link #EXPLAIN_TICKS} per village, why a village with blocks to repair starts none. */
    /**
     * Whether a path cell that is plain ground again has a block over it, such as a trapdoor at the
     * path's edge: a shovel cannot make it a path, as a player's cannot (Core, 2026-10-28).
     */
    private boolean coveredPath(final org.bukkit.World world, final VillagerVillagePlans.Missing block) {
        final boolean unpathed = this.readCell(world, block.x(), block.y(), block.z())
            .map(now -> VillagerPlanBlocks.unpathed(block.blockData(), now)).orElse(false);
        return unpathed && this.readCell(world, block.x(), block.y() + 1, block.z())
            .map(above -> !above.startsWith("minecraft:air") && !above.startsWith("minecraft:cave_air")).orElse(false);
    }

    private void explain(
        final String key,
        final boolean blockWaiting,
        final VillagerResidentCapture capture,
        final Map<String, Set<ActorId>> holders,
        final VillagerInterruptibleWork work,
        final long currentTick
    ) {
        if (this.plans.missing(key).isEmpty() || currentTick < this.explainedUntil.getOrDefault(key, Long.MIN_VALUE)) {
            return;
        }
        this.explainedUntil.put(key, currentTick + EXPLAIN_TICKS);
        if (!blockWaiting) {
            this.logger.info("Village " + key + " misses " + this.plans.missing(key).size() + " blocks, none to start now: "
                + this.plans.missing(key).stream().limit(5)
                    .map(block -> block.x() + "," + block.y() + "," + block.z() + " " + block.blockData()
                        + (this.skipUntil.containsKey(cell(key, block)) ? " (waits until " + this.skipUntil.get(cell(key, block)) + ")"
                            : !VillagerPlanBlocks.placeableNow(block.blockData()) ? " (placed with its other half)"
                            : VillagerRepairItems.item(block.blockData()).isEmpty() ? " (no item places it)" : ""))
                    .toList() + ".");
            return;
        }
        final List<VillagerResidentView> residents = capture.residents().stream().filter(view -> view.villageKey().equals(key)).toList();
        this.logger.info("Village " + key + " has a block to repair and no free builder: "
            + residents.stream().filter(view -> view.phase() != VillagerDailyPhase.ACTIVE).count() + " not awake, "
            + residents.stream().filter(VillagerResidentView::onDuty).count() + " on duty, "
            + residents.stream().filter(view -> VillagerRolePolicyCatalog.isGuardRole(view.professionId())).count() + " guards, "
            + residents.stream().filter(view -> !this.canPlace(view.actorId())).count() + " without Core's placement; busy: "
            + residents.stream()
                // Only what a repair may not take a resident from: work it outranks is not named.
                .filter(view -> !VillagerRolePolicyCatalog.isGuardRole(view.professionId()) && !work.interruptible().contains(view.actorId()))
                .flatMap(view -> holders.entrySet().stream().filter(entry -> entry.getValue().contains(view.actorId()))
                    .map(entry -> view.resident().identityName() + " (" + entry.getKey() + ")"))
                .toList() + ".");
    }

    private boolean canPlace(final ActorId actorId) {
        return this.capabilities.availability(actorId, ActorCapability.BLOCK_PLACEMENT).value()
            .map(CapabilityAvailability::available).orElse(false);
    }

    private String groundProfession(VillagerResidentView view) {
        return this.doorReserve == DoorReserve.NONE ? null : view.professionId();
    }

    private int carried(Job job) {
        var pocket = this.inventory.aggregateCounts(job.builder).value().orElse(Map.of());
        return spendable(pocket, job.accepted, job.groundProfession);
    }

    private static int spendable(Map<ItemKey, Integer> pocket, List<ItemKey> accepted, String profession) {
        int total = accepted.stream().mapToInt(item -> pocket.getOrDefault(item, 0)).sum();
        if (profession == null) return total;
        int doorBlocks = accepted.stream().filter(VillagerNeedsPolicy.BARRICADE_BLOCKS::contains)
            .mapToInt(item -> pocket.getOrDefault(item, 0)).sum();
        return total - Math.max(0, doorBlocks - VillagerNeedsPolicy.spareBarricadeLimit(profession, pocket));
    }

    private int carried(final ActorId actorId, final List<ItemKey> accepted) {
        final Map<ItemKey, Integer> held = this.inventory.aggregateCounts(actorId).value().orElse(Map.of());
        return accepted.stream().mapToInt(item -> held.getOrDefault(item, 0)).sum();
    }

    private static String cell(final String key, final VillagerVillagePlans.Missing block) {
        return key + "|" + block.x() + "," + block.y() + "," + block.z();
    }

    /** One builder's repair: its village, which block, with what, and the placement running in Core. */
    private static final class Job {
        private final String village;
        private final ActorId builder;
        private final VillagerVillagePlans.Missing block;
        /** The items that serve, the preferred first. */
        private final List<ItemKey> accepted;
        /** The preferred item for this repair. */
        private final ItemKey item;
        private final int count;
        /** The pickup target is independent of the amount spent on this single repair. */
        private int fetch;
        /** Initial physical carry on an optional supply trip. Zero while placing or waiting for the first block. */
        private int topUpFrom;
        /** Snapshot of the site this builder is supplying; never represents items or reserves cells. */
        private Set<VillagerGroundRepairLoads.Point> site = Set.of();
        /** Ordinary missing door demand from the role-only reader, refreshed before an optional top-up. */
        private int doorReserve;
        /** Role whose carried door stock is unavailable to this ground load. Null for other work. */
        private String groundProfession;
        private final long startedTick;
        /** The tick its wait for its items counts from: its start, or the last time a smelter still had an order for them. */
        private long waitFromTick;
        /** After its cell failed with no other of its site to start: its kept load may go to any cell of the village it fits. */
        private boolean anySite;
        /** Whether the job uses a shovel on plain ground to make a path, rather than placing a block. */
        private final boolean shovel;
        private UUID worldId;
        private UUID pending;
        private long stepTick;
        private long nextCancelTick;
        private boolean interrupted;
        /** A player edit supersedes any policy effect of this request's late terminal result. */
        private boolean revoked;
        /** Whether the builder was taken from other work for a step not yet submitted, so it counts as driven. */
        private boolean taken;
        /** Whether the cell is ground an explosion emptied, not a block of the plan. */
        private boolean ground;
        private VillagerGroundDamageStore.Cell claim;
        private long endedGameTick = -1;
        /** The tick before which no step is submitted, after the builder was taken from other work. */
        private long notBeforeTick = Long.MIN_VALUE;

        private List<VillagerVillagePlans.Missing> footprint() {
            final String state = this.block.blockData();
            if (!VillagerRepairItems.twoCell(state)) return List.of(this.block);
            int dx = 0;
            int dy = 0;
            int dz = 0;
            String other;
            if (state.contains("half=lower")) {
                dy = 1;
                other = state.replace("half=lower", "half=upper");
            } else {
                if (state.contains("facing=north")) dz = -1;
                else if (state.contains("facing=south")) dz = 1;
                else if (state.contains("facing=east")) dx = 1;
                else if (state.contains("facing=west")) dx = -1;
                else return List.of();
                other = state.replace("part=foot", "part=head");
            }
            return List.of(this.block, new VillagerVillagePlans.Missing(this.block.x() + dx,
                this.block.y() + dy, this.block.z() + dz, other));
        }

        private Job(
            final String village,
            final ActorId builder,
            final VillagerVillagePlans.Missing block,
            final List<ItemKey> accepted,
            final int count,
            final long startedTick,
            final boolean shovel
        ) {
            this.village = village;
            this.builder = builder;
            this.block = block;
            this.accepted = List.copyOf(accepted);
            this.item = accepted.isEmpty() ? null : accepted.getFirst();
            this.count = count;
            this.fetch = count;
            this.startedTick = startedTick;
            this.waitFromTick = startedTick;
            this.shovel = shovel;
        }
    }
}
