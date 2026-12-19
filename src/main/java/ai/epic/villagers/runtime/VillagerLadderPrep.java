package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockSide;
import ai.epic.core.api.world.LadderColumn;
import ai.epic.core.api.world.LadderFixture;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.role.VillagerGuardKit;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Prepares each gather building's ladder column before any attack, so roof archers can climb to
 * its roof when the alarm rises.
 *
 * <p>Core's building survey ({@link VillagerGatherBuildings}, Core API 2.84) lists the building's
 * ladder columns: cells up an outside wall, which hold a ladder already, and, where the roof's
 * eave is in the way, one eave block to clear and the wall-top roof block to replace with the
 * roof's full block (swap the eave rather than back the ladder). A wall torch standing in a
 * rung cell is a fixture with a cell beside the line to hang it again (break it and re-hang it
 * beside the ladder). {@link #column} keeps one buildable column per village: a complete one
 * first, so a built column that a player or mob breaks is not rebuilt while another stands, then
 * the one kept before, then the one with the least to do. While the village is not alarmed and the column is
 * incomplete, one on-duty guard that nothing else drives and that carries what the column needs
 * (a ladder for each missing rung, the roof block and the fixtures' items, read from
 * {@code inventory().snapshot}; what the chosen guard lacks is its need, {@link #wishes}) builds it
 * through Core world actions
 * with approach, one at a time: breaks the eave block, breaks the wall-top block and places the
 * roof block there, then places every missing ladder bottom to top against the column's wall; a
 * rung whose cell holds a fixture is preceded by breaking it and followed by hanging it again from
 * its item against the same wall (Core places an item's wall form against a side). A survey no
 * longer names a fixture once it is broken, so a fixture broken by a job that stops before hanging
 * it again stays owed to its village: the next job hangs it first, and one starts for an owed
 * fixture even on a column that reads complete (in memory; a restart forgets it). Each step is
 * skipped where the live block already shows it done: a break at an open cell or at the block that
 * replaces it, a place where its block is already there. The builder takes each placed block into its hand first
 * ({@code inventory().selectHeldItem}; Core places only what is held) and its sword back once the
 * job ends. Each step's end comes from {@link VillagerWorkOutcomes}; a refused
 * or failed step ends the job, which is tried again after {@link #RETRY_TICKS} on a fresh survey. Once every step is
 * done the survey is asked to run again, which reads the column complete; no new job starts on
 * the survey a job already worked from, so a built column waits for that fresh read. Placing and breaking
 * need Core's block placement and breaking (an operator gate); while either is unavailable
 * nothing is submitted, that is logged once, and the gates are read again every
 * {@link #GATE_RECHECK_TICKS}, so a job starts soon after they open. The selected, surveyed complete column is checked against its loaded rung cells before roof posts are assigned.
 * A missing rung withholds that roof route and requests a new Core survey, which alone authorizes the next repair
 * plan. Checking does not load chunks or replace an occupied rung. Server-thread only.</p>
 */
public final class VillagerLadderPrep {
    static final long RUNG_CHECK_TICKS = 200L;
    static final long RETRY_TICKS = 6_000L;
    static final long GATE_RECHECK_TICKS = 200L;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_ladder_prep";

    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final CapabilityService capabilities;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerGatherBuildings buildings;
    private final BlockKeys blocks;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<String, Job> jobs = new HashMap<>();
    private final Map<ActorId, Map<ItemKey, Integer>> shortfall = new HashMap<>();
    private final Map<String, Long> retryTick = new HashMap<>();
    private final Map<String, RungCheck> rungChecks = new HashMap<>();
    private final Map<String, String> chosenFoot = new HashMap<>();
    private final Map<String, SurveyedBuilding> workedFrom = new HashMap<>();
    private final Map<String, Map<String, LadderFixture>> owed = new HashMap<>();
    private boolean gateLogged;

    /**
     * Creates the owner.
     *
     * @param worldActions Core world actions for each placement and break
     * @param inventory Core inventory, to take each placed block into the builder's hand
     * @param capabilities Core capabilities, for the placement and breaking gates
     * @param outcomes world action ends learned from Core events
     * @param buildings each village's gather building
     * @param blocks reads a block's namespaced key, which a world action must name
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    public VillagerLadderPrep(
        final WorldActionService worldActions,
        final InventoryService inventory,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes outcomes,
        final VillagerGatherBuildings buildings,
        final BlockKeys blocks,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.buildings = Objects.requireNonNull(buildings, "buildings");
        this.blocks = Objects.requireNonNull(blocks, "blocks");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Advances every village's ladder job and starts one where a column needs work.
     *
     * @param currentTick server tick
     * @param capture the capture with called-up guards on duty
     * @param alarmed villages whose alarm is up; no job starts or continues in one
     * @param busy residents another owner drives now
     * @return guards that started a job this pass, whose patrol the host preempts
     */
    public Set<ActorId> tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> busy
    ) {
        if (!capture.complete()) {
            return Set.of();
        }
        final Map<String, VillagerResidentCapture.Village> villages = capture.villages();
        this.jobs.keySet().retainAll(villages.keySet());
        this.retryTick.keySet().retainAll(villages.keySet());
        this.workedFrom.keySet().retainAll(villages.keySet());
        final Set<ActorId> started = new java.util.HashSet<>();
        for (VillagerResidentCapture.Village village : villages.values()) {
            final String key = village.key();
            final Job job = this.jobs.get(key);
            if (job != null) {
                this.advance(key, job, village.world(), alarmed.contains(key), capture, currentTick);
                continue;
            }
            final Optional<LadderColumn> column = this.column(key);
            final List<LadderFixture> owedFixtures = List.copyOf(this.owed.getOrDefault(key, Map.of()).values());
            if (alarmed.contains(key) || column.isEmpty() || complete(column.orElseThrow()) && owedFixtures.isEmpty()
                || currentTick < this.retryTick.getOrDefault(key, Long.MIN_VALUE)
                || this.buildings.building(key).orElse(null) == this.workedFrom.get(key)) {
                continue;
            }
            this.builder(key, column.orElseThrow(), capture, busy).ifPresent(builder -> {
                if (!this.gatesOpen(builder.actorId())) {
                    this.retryTick.put(key, currentTick + GATE_RECHECK_TICKS);
                } else if (this.carries(builder, column.orElseThrow(), owedFixtures)) {
                    final LadderColumn chosen = column.orElseThrow();
                    final List<Step> steps = new ArrayList<>();
                    owedFixtures.forEach(fixture -> steps.add(rehang(fixture)));
                    steps.addAll(steps(chosen));
                    this.jobs.put(key, new Job(builder.actorId(), builder.resident().owner().ownerKey(), List.copyOf(steps)));
                    this.workedFrom.put(key, this.buildings.building(key).orElseThrow());
                    started.add(builder.actorId());
                    this.logger.info("Village " + key + " ladder column started by " + builder.resident().identityName()
                        + ": foot " + cell(chosen.foot()) + ", " + chosen.cells().size() + " rungs against " + chosen.against()
                        + chosen.clear().map(clear -> ", clear " + cell(clear)).orElse("")
                        + chosen.replace().map(replace -> ", replace " + cell(replace) + " with " + chosen.replaceBlock().orElse("?")).orElse("")
                        + chosen.fixtures().stream().map(fixture -> ", re-hang " + fixture.blockKey() + " from "
                            + cell(fixture.cell()) + " to " + cell(fixture.rehang())).collect(java.util.stream.Collectors.joining())
                        + owedFixtures.stream().map(fixture -> ", owed " + fixture.blockKey() + " at " + cell(fixture.rehang()))
                            .collect(java.util.stream.Collectors.joining())
                        + ", " + steps.size() + " steps.");
                } else {
                    // What the guard lacks becomes its need, which the storehouse, neighbours and crafters fill.
                    final Map<ItemKey, Integer> carried = this.inventory.snapshot(builder.actorId()).value()
                        .map(snapshot -> snapshot.aggregateCounts()).orElse(Map.of());
                    final Map<ItemKey, Integer> lacking = new HashMap<>();
                    needed(column.orElseThrow(), owedFixtures).forEach((item, count) -> {
                        if (carried.getOrDefault(item, 0) < count) {
                            lacking.put(item, count);
                        }
                    });
                    this.shortfall.put(builder.actorId(), Map.copyOf(lacking));
                    this.retryTick.put(key, currentTick + RETRY_TICKS);
                }
            });
        }
        return Set.copyOf(started);
    }

    /**
     * Reports what a guard chosen for a ladder column lacks, as needs (live 2026-10-28: no guard ever
     * carried ladders, so none was ever crafted). Only an assigned material bill needs a fresh inventory read.
     *
     * @param actorId a resident
     * @return one need per item it lacks
     */
    public List<ai.epic.villagers.api.VillagerWish> wishes(final ActorId actorId) {
        final Map<ItemKey, Integer> bill = this.shortfall.get(actorId);
        if (bill == null || bill.isEmpty()) {
            return List.of();
        }
        final Map<ItemKey, Integer> carried = this.inventory.snapshot(actorId).value()
            .map(snapshot -> snapshot.aggregateCounts()).orElse(Map.of());
        return bill.entrySet().stream()
            .filter(entry -> carried.getOrDefault(entry.getKey(), 0) < entry.getValue())
            .map(entry -> new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
                ai.epic.villagers.api.VillagerWishPurpose.BUILDING, List.of(entry.getKey()), entry.getValue(),
                carried.getOrDefault(entry.getKey(), 0), "a guard needs " + entry.getKey().value() + " for the ladder column"))
            .toList();
    }

    /**
     * Reports a village's ladder column.
     *
     * @param villageKey village cluster key
     * @return the column kept for it, built or not
     */
    public Optional<LadderColumn> column(final String villageKey) {
        final Optional<SurveyedBuilding> building = this.buildings.building(villageKey);
        if (building.isEmpty()) {
            return Optional.empty();
        }
        final List<LadderColumn> buildable = building.orElseThrow().ladderColumns().stream()
            .filter(VillagerGatherBuildings::buildable)
            .toList();
        final String previous = this.chosenFoot.get(villageKey);
        final Optional<LadderColumn> chosen = buildable.stream().min(
            Comparator.comparing((LadderColumn column) -> !complete(column))
                .thenComparing(column -> !cell(column.foot()).equals(previous))
                .thenComparingInt(VillagerLadderPrep::work)
        );
        chosen.ifPresentOrElse(column -> this.chosenFoot.put(villageKey, cell(column.foot())), () -> this.chosenFoot.remove(villageKey));
        return chosen;
    }

    /**
     * Checks the selected, surveyed ladder before guard posts are assigned. Loaded cells can contradict a
     * survey. An unloaded cell cannot establish either a break or a repair of an already observed break.
     */
    void observeRungs(final long currentTick, final VillagerResidentCapture capture) {
        if (!capture.complete()) {
            return;
        }
        this.rungChecks.keySet().retainAll(capture.villages().keySet());
        for (final VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            final SurveyedBuilding building = this.buildings.building(key).orElse(null);
            if (building == null) {
                this.rungChecks.remove(key);
                continue;
            }
            final RungCheck previous = this.rungChecks.get(key);
            if (previous != null && previous.building() == building && currentTick < previous.nextTick()) {
                continue;
            }
            final long nextTick = currentTick + RUNG_CHECK_TICKS;
            final LadderColumn column = this.column(key).filter(VillagerLadderPrep::complete).orElse(null);
            if (column == null || !column.foot().worldId().equals(village.world().getUID())) {
                this.rungChecks.put(key, new RungCheck(building, null, nextTick, false));
                continue;
            }
            boolean allLoaded = true;
            boolean missing = false;
            for (final WorldPosition rung : column.cells()) {
                final int x = (int) Math.floor(rung.x());
                final int z = (int) Math.floor(rung.z());
                if (!village.world().isChunkLoaded(x >> 4, z >> 4)) {
                    allLoaded = false;
                } else if (!VillagerGuardKit.LADDER.equals(this.blocks.key(village.world(), x, (int) Math.floor(rung.y()), z))) {
                    missing = true;
                    break;
                }
            }
            if (missing) {
                this.buildings.refresh(key);
            }
            this.rungChecks.put(key, new RungCheck(building, column, nextTick,
                missing || !allLoaded && previous != null && previous.missing() && previous.column().equals(column)));
        }
    }

    /**
     * Reports a village's ladder column once it is complete, for its roof archers.
     *
     * @param villageKey village cluster key
     * @return the column when nothing is left to build on it
     */
    public Optional<LadderColumn> ready(final String villageKey) {
        final RungCheck check = this.rungChecks.get(villageKey);
        return this.column(villageKey).filter(VillagerLadderPrep::complete)
            .filter(column -> check == null || !check.missing() || !check.column().equals(column));
    }

    /** @return guards building a ladder column */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> builders = new java.util.HashSet<>();
        this.jobs.values().forEach(job -> builders.add(job.builder));
        return Set.copyOf(builders);
    }

    /** Forgets every job; a step already submitted finishes in Core. */
    public void stop() {
        this.rungChecks.clear();
        this.shortfall.clear();
        this.jobs.values().forEach(job -> {
            if (job.request != null) {
                this.outcomes.forget(job.request);
            }
        });
        this.jobs.clear();
        this.retryTick.clear();
        this.workedFrom.clear();
    }

    /**
     * Blocks still to change on a column: the eave to clear, the roof block to replace, then each
     * missing rung bottom to top, a fixture in its cell broken just before it and hung again just after.
     */
    static List<Step> steps(final LadderColumn column) {
        final List<Step> steps = new ArrayList<>();
        final Optional<String> ladder = Optional.of(VillagerGuardKit.LADDER);
        column.clear().ifPresent(cell -> steps.add(new Step(
            WorldActionKind.BREAK_BLOCK, cell, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
        )));
        column.replace().ifPresent(cell -> {
            final Optional<String> roof = column.replaceBlock();
            steps.add(new Step(WorldActionKind.BREAK_BLOCK, cell, Optional.empty(), Optional.empty(), roof, Optional.empty()));
            steps.add(new Step(WorldActionKind.PLACE_BLOCK, cell, roof.map(ItemKey::new), Optional.empty(), roof, Optional.empty()));
        });
        for (int index = 0; index < column.cells().size(); index++) {
            if (index < column.present().size() && column.present().get(index)) {
                continue;
            }
            final WorldPosition rung = column.cells().get(index);
            final Optional<LadderFixture> fixture = column.fixtures().stream()
                .filter(found -> cell(found.cell()).equals(cell(rung)))
                .findFirst();
            fixture.ifPresent(found -> steps.add(new Step(
                WorldActionKind.BREAK_BLOCK, rung, Optional.empty(), Optional.empty(), ladder, fixture
            )));
            steps.add(new Step(
                WorldActionKind.PLACE_BLOCK, rung, ladder.map(ItemKey::new), Optional.of(column.against()), ladder, Optional.empty()
            ));
            fixture.ifPresent(found -> steps.add(rehang(found)));
        }
        return List.copyOf(steps);
    }

    /** The step that hangs a fixture again from its item beside the ladder. */
    static Step rehang(final LadderFixture fixture) {
        return new Step(
            WorldActionKind.PLACE_BLOCK, fixture.rehang(), Optional.of(new ItemKey(fixture.rehangItem())),
            Optional.of(fixture.rehangAgainst()), Optional.of(fixture.blockKey()), Optional.empty()
        );
    }

    /**
     * Fixtures a village is owed: broken by an earlier job and not hung again yet.
     *
     * @param villageKey village cluster key
     * @return the owed fixtures
     */
    List<LadderFixture> owed(final String villageKey) {
        return List.copyOf(this.owed.getOrDefault(villageKey, Map.of()).values());
    }

    /**
     * Whether a step is already done where it stands: a break where the cell is open or already
     * holds the block that replaces it, a place where the cell already holds its block.
     */
    static boolean done(final Step step, final String liveBlockKey) {
        final boolean shown = step.shows().filter(liveBlockKey::equals).isPresent();
        return step.kind() == WorldActionKind.BREAK_BLOCK ? open(liveBlockKey) || shown : shown;
    }

    /** Whether a block key names air, which a break must not be sent at. */
    static boolean open(final String blockKey) {
        return "minecraft:air".equals(blockKey) || "minecraft:cave_air".equals(blockKey) || "minecraft:void_air".equals(blockKey);
    }

    static boolean complete(final LadderColumn column) {
        return column.fixtures().isEmpty() && column.clear().isEmpty() && column.replace().isEmpty()
            && column.present().stream().allMatch(Boolean::booleanValue);
    }

    private static int work(final LadderColumn column) {
        return steps(column).size();
    }

    private void advance(
        final String villageKey,
        final Job job,
        final World world,
        final boolean alarmed,
        final VillagerResidentCapture capture,
        final long currentTick
    ) {
        if (job.request != null) {
            final Optional<VillagerWorkOutcomes.Outcome> ended = this.outcomes.outcome(job.request);
            if (ended.isEmpty()) {
                return;
            }
            this.outcomes.forget(job.request);
            job.request = null;
            if (!ended.orElseThrow().completed()) {
                final String code = ended.orElseThrow().code();
                this.end(villageKey, currentTick, "step " + (job.next + 1) + " of " + job.steps.size() + " failed: " + code);
                if (VillagerMutations.playerPlaced(code)) {
                    // the maintainer's rule: a player's block is not an actor's to break; the column waits for the player.
                    this.retryTick.put(villageKey, currentTick + VillagerMutations.PLAYER_PLACED_REST_TICKS);
                    this.logger.warning("Village " + villageKey + " leaves its ladder column: a player placed a block in its way.");
                } else if (VillagerMutations.notYet(code)) {
                    this.retryTick.put(villageKey, currentTick + VillagerMutations.PROVENANCE_RETRY_TICKS);
                }
                return;
            }
            this.settle(villageKey, job.steps.get(job.next));
            job.next++;
        }
        if (job.next >= job.steps.size()) {
            this.jobs.remove(villageKey);
            this.holdSword(job.builder);
            this.buildings.refresh(villageKey);
            this.logger.info("Village " + villageKey + " ladder column built (" + job.steps.size() + " steps).");
            return;
        }
        if (alarmed || capture.byActor(job.builder).isEmpty()) {
            this.end(villageKey, currentTick, alarmed ? "the alarm rose" : "the builder is gone");
            return;
        }
        final Step step = job.steps.get(job.next);
        final String live = this.blocks.key(world,
            (int) Math.floor(step.cell().x()), (int) Math.floor(step.cell().y()), (int) Math.floor(step.cell().z()));
        if (done(step, live)) {
            this.settle(villageKey, step);
            job.next++;
            return;
        }
        if (step.kind() == WorldActionKind.PLACE_BLOCK
            && !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, job.builder, step.item()).succeeded()) {
            this.end(villageKey, currentTick, "step " + (job.next + 1) + " could not take " + step.item().map(ItemKey::value).orElse("its block") + " in hand");
            return;
        }
        final WorldActionRequest request = this.request(job, step, world);
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(request);
        if (submitted.value().isEmpty()) {
            this.end(villageKey, currentTick, "step " + (job.next + 1) + " refused: " + submitted.code());
            if (VillagerMutations.paused(submitted.code())) {
                // Core's pause for server pressure is no failure of the column: it is taken up again shortly.
                this.retryTick.put(villageKey, currentTick + VillagerMutations.PROVENANCE_RETRY_TICKS);
            }
            return;
        }
        job.request = submitted.value().orElseThrow().value();
        this.outcomes.watch(job.request);
    }

    /** Records a finished step: a broken fixture is owed to its village until its re-hang is done. */
    private void settle(final String villageKey, final Step step) {
        step.fixture().ifPresent(fixture -> this.owed.computeIfAbsent(villageKey, ignored -> new HashMap<>())
            .putIfAbsent(cell(fixture.rehang()), fixture));
        if (step.kind() == WorldActionKind.PLACE_BLOCK) {
            final Map<String, LadderFixture> village = this.owed.get(villageKey);
            if (village != null && village.remove(cell(step.cell())) != null && village.isEmpty()) {
                this.owed.remove(villageKey);
            }
        }
    }

    private WorldActionRequest request(final Job job, final Step step, final World world) {
        final int x = (int) Math.floor(step.cell().x());
        final int y = (int) Math.floor(step.cell().y());
        final int z = (int) Math.floor(step.cell().z());
        return new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()),
            job.builder,
            step.kind(),
            VillagerWorldPositions.blockCenter(world, x, y, z),
            step.item(),
            this.blocks.key(world, x, y, z),
            new WorldActionAuthorization(
                VillagerOwnership.PLUGIN_KEY, job.ownerKey,
                Set.of(WorldActionKind.BREAK_BLOCK, WorldActionKind.PLACE_BLOCK),
                PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)
            ),
            VillagerMutations.forAction(step.kind(), this.blocks.key(world, x, y, z)),
            true,
            Optional.empty(),
            Optional.empty(),
            step.against(), Optional.empty()
        );
    }

    private void end(final String villageKey, final long currentTick, final String reason) {
        final Job job = this.jobs.remove(villageKey);
        if (job != null) {
            this.holdSword(job.builder);
        }
        this.buildings.refresh(villageKey);
        this.retryTick.put(villageKey, currentTick + RETRY_TICKS);
        this.logger.info("Village " + villageKey + " ladder column stopped: " + reason + "; retrying later.");
    }

    private Optional<VillagerResidentView> builder(
        final String villageKey,
        final LadderColumn column,
        final VillagerResidentCapture capture,
        final Set<ActorId> busy
    ) {
        return capture.residents().stream()
            .filter(view -> view.villageKey().equals(villageKey) && view.onDuty() && view.position() != null)
            .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !busy.contains(view.actorId()))
            .filter(view -> VillagerRolePolicyCatalog.isGuardRole(view.professionId()))
            .min(Comparator.comparingDouble(view -> view.position().toVector().distanceSquared(
                new org.bukkit.util.Vector(column.foot().x(), column.foot().y(), column.foot().z())
            )));
    }

    /** Gives the builder the best sword it carries back in hand once its job is over. */
    private void holdSword(final ActorId builder) {
        final Map<ItemKey, Integer> carried = this.inventory.snapshot(builder).value()
            .map(snapshot -> snapshot.aggregateCounts())
            .orElse(Map.of());
        VillagerGuardKit.SWORDS.stream()
            .filter(sword -> carried.getOrDefault(sword, 0) > 0)
            .findFirst()
            .ifPresent(sword -> this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, builder, Optional.of(sword)));
    }

    private boolean gatesOpen(final ActorId actorId) {
        for (ActorCapability capability : List.of(ActorCapability.BLOCK_PLACEMENT, ActorCapability.BLOCK_BREAKING)) {
            final boolean available = this.capabilities.availability(actorId, capability).value()
                .map(CapabilityAvailability::available)
                .orElse(false);
            if (!available) {
                if (!this.gateLogged) {
                    this.gateLogged = true;
                    this.logger.info("Ladder columns wait for Core's block placement and breaking, which are off.");
                }
                return false;
            }
        }
        this.gateLogged = false;
        return true;
    }

    /** Whether the builder carries every item the column's steps place. */
    private boolean carries(final VillagerResidentView builder, final LadderColumn column, final List<LadderFixture> owedFixtures) {
        final Map<ItemKey, Integer> carried = this.inventory.snapshot(builder.actorId()).value()
            .map(snapshot -> snapshot.aggregateCounts())
            .orElse(Map.of());
        return needed(column, owedFixtures).entrySet().stream()
            .allMatch(need -> carried.getOrDefault(need.getKey(), 0) >= need.getValue());
    }

    /**
     * The items a column's job places: a ladder per missing rung, the roof block, and each fixture's item.
     *
     * @param column the column to build
     * @param owedFixtures fixtures owed to the village
     * @return item counts
     */
    static Map<ItemKey, Integer> needed(final LadderColumn column, final List<LadderFixture> owedFixtures) {
        final Map<ItemKey, Integer> needed = new HashMap<>();
        for (Step step : steps(column)) {
            step.item().ifPresent(item -> needed.merge(item, 1, Integer::sum));
        }
        owedFixtures.forEach(fixture -> needed.merge(new ItemKey(fixture.rehangItem()), 1, Integer::sum));
        return Map.copyOf(needed);
    }

    private static String cell(final WorldPosition position) {
        return (int) Math.floor(position.x()) + "," + (int) Math.floor(position.y()) + "," + (int) Math.floor(position.z());
    }

    /** Reads a block's namespaced key, such as {@code minecraft:oak_stairs}. */
    @FunctionalInterface
    public interface BlockKeys {
        /**
         * Reads a block.
         *
         * @param world the world
         * @param x block x
         * @param y block y
         * @param z block z
         * @return its namespaced key
         */
        String key(World world, int x, int y, int z);
    }

    /**
     * One block change of a ladder job.
     *
     * @param kind break or place
     * @param cell the block
     * @param item the item placed, taken in hand first
     * @param against the wall a ladder or a fixture is placed against
     * @param shows the block whose presence shows the step done: for a break, the block that
     *     replaces the broken one; for a place, the block it leaves, such as a wall torch from a torch
     * @param fixture for a break, the fixture it removes, owed to the village until hung again
     */
    record Step(
        WorldActionKind kind,
        WorldPosition cell,
        Optional<ItemKey> item,
        Optional<BlockSide> against,
        Optional<String> shows,
        Optional<LadderFixture> fixture
    ) {
    }

    /** Most recent loaded-rung observation and earliest server tick to recheck the same survey. */
    private record RungCheck(SurveyedBuilding building, LadderColumn column, long nextTick, boolean missing) { }

    /** One village's ladder job: its builder, the steps, and the one in Core now. */
    private static final class Job {
        private final ActorId builder;
        private final OwnerKey ownerKey;
        private final List<Step> steps;
        private int next;
        private UUID request;

        private Job(final ActorId builder, final OwnerKey ownerKey, final List<Step> steps) {
            this.builder = builder;
            this.ownerKey = ownerKey;
            this.steps = steps;
        }
    }
}
