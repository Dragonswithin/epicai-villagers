package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockSide;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
 * Puts a missing step back in front of a resident's home door (in the question dialog: "Build a step",
 * after Stonefield's baker Gillian stood outside her house on the test server for two hours: the ground in front of its door lay
 * two blocks under the sill, so no walk could step up to it, and she stood on open ground with nothing to dig out to).
 *
 * <p>{@link VillagerDoorwayClearing} runs this beside its own clearing and reports its workers as its own. Every
 * {@link #CHECK_PERIOD_TICKS} each village that is not alarmed has each resident's home door read
 * ({@link VillagerDoorwaySurvey#homeDoorway}) and the ground straight out from it measured ({@link #plan}). Where that
 * ground lies two or {@link #DEEPEST_GAP} blocks under the sill, or drops two at once further out, the home's own
 * resident fills the stair's cells, at most {@link #MAXIMUM_BLOCKS}, with plain blocks it carries ({@link #BLOCKS}), one
 * Core world action at a time ({@code worldActions().submit}, a {@code PLACE_BLOCK} against the block below with
 * Core's approach, the block taken in hand first): awake, active, off duty and driven by no other owner, one resident
 * to a door. One that carries fewer blocks than the stair takes needs them ({@link #wishes}), so the village's store
 * or a neighbour supplies them as any building need, and starts once it carries them all. The plan is read again
 * before each block, so a step someone else set ends the job.
 * Each placement's end comes from {@link VillagerWorkOutcomes}; a refused or failed one, or one unended after
 * {@link #STEP_TIMEOUT_TICKS}, ends the job and leaves that door for {@link #RETRY_TICKS}. Core refuses a placement
 * against a block a player placed where it can tell; nothing is broken here. A door with deeper ground at it, water or
 * anything but air in the cells to fill is left as it is. Memory only: a restart reads the doors again. Server-thread
 * only.</p>
 */
final class VillagerDoorsteps {
    static final long CHECK_PERIOD_TICKS = 600L;
    static final long RETRY_TICKS = 6_000L;
    static final long STEP_TIMEOUT_TICKS = 1_200L;
    /** How far under a door's sill the ground in front of it may lie and still get a stair, in blocks. */
    static final int DEEPEST_GAP = 3;
    /** The most blocks {@link #plan} lists for one door: one for ground two under the sill, three for ground three under. */
    static final int MAXIMUM_BLOCKS = 3;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_doorstep";
    static final String REASON = "a resident needs a block for the step to its door";
    /** The plain blocks a step is made of, preferred first: what a way out of a pit is stepped with. */
    static final List<ItemKey> BLOCKS = List.of(new ItemKey("minecraft:dirt"), new ItemKey("minecraft:cobblestone"),
        new ItemKey("minecraft:cobbled_deepslate"), new ItemKey("minecraft:stone"), new ItemKey("minecraft:andesite"),
        new ItemKey("minecraft:diorite"), new ItemKey("minecraft:granite"));
    private static final String AIR = "minecraft:air";

    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerGatherBuildings buildings;
    private final VillagerDoorwaySurvey survey;
    private final VillagerQuarrySites.Ground ground;
    private final Supplier<Instant> clock;
    private final Logger logger;
    /** The step each resident is building at its own door. */
    private final Map<ActorId, Job> jobs = new HashMap<>();
    /** How many blocks the step at each resident's door takes, while it has carried too few for it. */
    private final Map<ActorId, Integer> needs = new HashMap<>();
    private final Map<String, Long> nextCheckTick = new HashMap<>();
    private final Map<String, Long> doorRetryTick = new HashMap<>();
    /** Doors whose missing step has been said, until the step is back. */
    private final Set<String> said = new HashSet<>();

    /**
     * @param worldActions Core world actions for each placement
     * @param inventory Core inventory, for what a resident carries and the block taken in hand
     * @param outcomes world action ends learned from Core events
     * @param buildings each village's surveyed buildings, for the home doors
     * @param survey finds each resident's home door
     * @param ground reads a block where its chunk is loaded
     * @param clock wall clock for authorization expiry
     * @param logger where a missing step, its building and its end are said
     */
    VillagerDoorsteps(
        final WorldActionService worldActions, final InventoryService inventory, final VillagerWorkOutcomes outcomes,
        final VillagerGatherBuildings buildings, final VillagerDoorwaySurvey survey, final VillagerQuarrySites.Ground ground,
        final Supplier<Instant> clock, final Logger logger
    ) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.buildings = Objects.requireNonNull(buildings, "buildings");
        this.survey = Objects.requireNonNull(survey, "survey");
        this.ground = Objects.requireNonNull(ground, "ground");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Advances every step under way and starts one where a home door lacks its step.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads, complete
     * @param alarmed villages whose alarm is up; no step starts or goes on in one
     * @param busy residents another owner drives now
     * @return residents that started a step this pass, whose other work the host preempts
     */
    Set<ActorId> tick(final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy) {
        final Map<String, VillagerResidentCapture.Village> villages = capture.villages();
        this.nextCheckTick.keySet().retainAll(villages.keySet());
        for (ActorId worker : List.copyOf(this.jobs.keySet())) {
            this.advance(worker, capture, alarmed, currentTick);
        }
        final Set<ActorId> started = new HashSet<>();
        final Set<ActorId> seen = new HashSet<>();
        capture.residents().forEach(view -> seen.add(view.actorId()));
        this.needs.keySet().retainAll(seen);
        for (VillagerResidentCapture.Village village : villages.values()) {
            final String key = village.key();
            if (alarmed.contains(key) || currentTick < this.nextCheckTick.getOrDefault(key, Long.MIN_VALUE)) {
                continue;
            }
            this.nextCheckTick.put(key, currentTick + CHECK_PERIOD_TICKS);
            final var passages = this.survey.sharedHomePassages();
            for (VillagerResidentView view : capture.residents()) {
                if (!view.villageKey().equals(key) || this.jobs.containsKey(view.actorId())) {
                    continue;
                }
                final var owner = view.resident().owner();
                final Optional<VillagerDoorwaySurvey.Doorway> door = this.survey.homeDoorway(
                    view.world(), owner.bedX(), owner.bedY(), owner.bedZ(), this.buildings.surveyed(key), passages);
                if (door.isPresent() && this.check(view, door.orElseThrow(), busy, currentTick)) {
                    started.add(view.actorId());
                }
            }
        }
        return Set.copyOf(started);
    }

    /**
     * Reports the blocks a resident lacks for its door's step.
     *
     * @param actorId a resident
     * @return the need, while its door lacks a step and it carries too few blocks for it; what it carries is read now,
     *     since a need left standing until the next check was supplied again and again (live 2026-11-29 on the test server:
     *     three storehouse trips for one missing block)
     */
    List<VillagerWish> wishes(final ActorId actorId) {
        final Integer wanted = this.needs.get(actorId);
        final int held = wanted == null ? 0 : this.carried(actorId);
        return wanted == null || held >= wanted ? List.of()
            : List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, BLOCKS, wanted, held, REASON));
    }

    /** @return residents building a step */
    Set<ActorId> activeActorIds() {
        return Set.copyOf(this.jobs.keySet());
    }

    /** Forgets every step and need; a placement already submitted finishes in Core. */
    void stop() {
        this.jobs.values().forEach(job -> {
            if (job.request != null) {
                this.outcomes.forget(job.request);
            }
        });
        this.jobs.clear();
        this.needs.clear();
        this.nextCheckTick.clear();
        this.doorRetryTick.clear();
        this.said.clear();
    }

    /**
     * The cells to fill so a body can step up to a door, in the order to fill them: nearest the door first, each column
     * from its ground up. The stair's line drops one block for each cell out from the door, {@link #DEEPEST_GAP} cells
     * at most. A column whose ground lies under the line is filled up to it; one whose ground lies on it is a tread
     * already, a set one or the ground's own, and the stair goes on past it; ground above the line ends the stair. So
     * the cells still to fill read the same before and after each block is set (live 2026-11-29 on the test server: with the
     * first tread counted as the stair's end, Gillian's two-block step read as done after one).
     *
     * @param world the door's world
     * @param door the door, whose lower block's height is where a body's feet pass
     * @return the cells as x, y, z; empty where the door has its step, and where none can be set: ground more than
     *     {@link #DEEPEST_GAP} under the sill at the door, a cell to fill that is not air, no room for a body over a
     *     tread, or an unloaded chunk. Deeper ground further out ends the stair at the treads before it.
     */
    List<int[]> plan(final World world, final VillagerDoorwaySurvey.Doorway door) {
        final List<int[]> fill = new ArrayList<>();
        if (door.stepX() == 0 && door.stepZ() == 0) {
            return List.of();
        }
        final int sill = door.y();
        for (int out = 1; out <= DEEPEST_GAP; out++) {
            final int x = door.x() + door.stepX() * out;
            final int z = door.z() + door.stepZ() * out;
            // The highest block this column's tread may be: one lower for each cell out from the door.
            final int tread = sill - out - 1;
            int top = sill - 1;
            while (top >= sill - DEEPEST_GAP - 1 && this.passable(world, x, top, z).orElse(false)) {
                top--;
            }
            if (top >= sill - DEEPEST_GAP - 1 && this.passable(world, x, top, z).isEmpty()) {
                return List.of();
            }
            if (top < sill - DEEPEST_GAP - 1) {
                // Too deep to step: no stair at the door itself, and further out the stair ends at the treads before it.
                return out == 1 ? List.of() : List.copyOf(fill);
            }
            if (top > tread) {
                return List.copyOf(fill);
            }
            if (top == tread) {
                continue;
            }
            for (int y = top + 1; y <= tread; y++) {
                if (!AIR.equals(this.ground.key(world, x, y, z).orElse(""))) {
                    return List.of();
                }
                fill.add(new int[] {x, y, z});
            }
            for (int y = tread + 1; y <= sill + 1; y++) {
                if (!this.passable(world, x, y, z).orElse(false)) {
                    return List.of();
                }
            }
        }
        return List.copyOf(fill);
    }

    /** Whether a body passes through a cell; empty where its chunk is not loaded. Water and lava are no room to build in. */
    private Optional<Boolean> passable(final World world, final int x, final int y, final int z) {
        return this.ground.key(world, x, y, z)
            .map(key -> VillagerBodyCells.passable(key) && !key.contains("water") && !key.contains("lava"));
    }

    /** Reads one resident's door, keeps its need, and starts its step when it carries the blocks and is free. */
    private boolean check(
        final VillagerResidentView view, final VillagerDoorwaySurvey.Doorway door, final Set<ActorId> busy, final long currentTick
    ) {
        final ActorId actorId = view.actorId();
        final int blocks = this.plan(view.world(), door).size();
        if (blocks == 0) {
            this.needs.remove(actorId);
            this.said.remove(door.cell());
            return false;
        }
        final int carried = this.carried(actorId);
        if (carried < blocks) {
            this.needs.put(actorId, blocks);
        } else {
            this.needs.remove(actorId);
        }
        if (this.said.add(door.cell())) {
            this.logger.info("The door at " + door.cell() + ", home of " + view.resident().identityName()
                + ", has lost its step: the ground in front lies too far under it. It takes " + blocks + " block(s) of dirt or stone; "
                + view.resident().identityName() + " carries " + carried + ".");
        }
        if (carried < blocks || currentTick < this.doorRetryTick.getOrDefault(door.cell(), Long.MIN_VALUE)
            || view.phase() != VillagerDailyPhase.ACTIVE || view.onDuty() || view.position() == null || busy.contains(actorId)
            || this.jobs.values().stream().anyMatch(job -> job.door.cell().equals(door.cell()))) {
            return false;
        }
        final Job job = new Job(door);
        this.jobs.put(actorId, job);
        this.logger.info(view.resident().identityName() + " sets the step at its door at " + door.cell() + ": " + blocks + " block(s).");
        this.place(view, job, currentTick);
        return this.jobs.containsKey(actorId);
    }

    private void advance(final ActorId worker, final VillagerResidentCapture capture, final Set<String> alarmed, final long currentTick) {
        final Job job = this.jobs.get(worker);
        if (job.request != null) {
            final Optional<VillagerWorkOutcomes.Outcome> ended = this.outcomes.outcome(job.request);
            if (ended.isEmpty()) {
                if (currentTick - job.since > STEP_TIMEOUT_TICKS) {
                    this.end(worker, currentTick, RETRY_TICKS, "a block took too long to set");
                }
                return;
            }
            this.outcomes.forget(job.request);
            job.request = null;
            if (!ended.orElseThrow().completed()) {
                final String code = ended.orElseThrow().code();
                this.end(worker, currentTick, VillagerMutations.playerPlaced(code) ? VillagerMutations.PLAYER_PLACED_REST_TICKS
                    : VillagerMutations.notYet(code) ? VillagerMutations.PROVENANCE_RETRY_TICKS : RETRY_TICKS, "a block was not set: " + code);
                return;
            }
            job.placed++;
        }
        final Optional<VillagerResidentView> view = capture.byActor(worker);
        if (view.isEmpty() || alarmed.contains(view.orElseThrow().villageKey())) {
            this.end(worker, currentTick, CHECK_PERIOD_TICKS, view.isEmpty() ? "the resident is gone" : "the alarm rose");
            return;
        }
        this.place(view.orElseThrow(), job, currentTick);
    }

    /** Sets the next block the door's step lacks as it reads now, or ends the job with the step done. */
    private void place(final VillagerResidentView view, final Job job, final long currentTick) {
        final ActorId worker = view.actorId();
        final List<int[]> left = this.plan(view.world(), job.door);
        if (left.isEmpty()) {
            this.jobs.remove(worker);
            this.said.remove(job.door.cell());
            this.logger.info("The door at " + job.door.cell() + " has its step again (" + job.placed + " block(s) set by "
                + view.resident().identityName() + ").");
            return;
        }
        final Map<ItemKey, Integer> carried = this.inventory.aggregateCounts(worker).value().orElse(Map.of());
        final Optional<ItemKey> block = BLOCKS.stream().filter(item -> carried.getOrDefault(item, 0) > 0).findFirst();
        if (block.isEmpty() || !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, worker, block).succeeded()) {
            this.end(worker, currentTick, CHECK_PERIOD_TICKS, block.isEmpty() ? "it carries no block for it now" : "it could not take the block in hand");
            return;
        }
        final int[] cell = left.getFirst();
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), worker, WorldActionKind.PLACE_BLOCK,
            VillagerWorldPositions.blockCenter(view.world(), cell[0], cell[1], cell[2]), block, AIR,
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(),
                Set.of(WorldActionKind.PLACE_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            VillagerMutations.forAction(WorldActionKind.PLACE_BLOCK, AIR), true, Optional.empty(), Optional.empty(),
            // Against the ground or the tread under it, never the house's wall, which may be a player's.
            Optional.of(BlockSide.DOWN), Optional.empty()
        ));
        if (submitted.value().isEmpty()) {
            this.end(worker, currentTick, VillagerMutations.paused(submitted.code()) ? VillagerMutations.PROVENANCE_RETRY_TICKS : RETRY_TICKS,
                "a block at " + cell[0] + "," + cell[1] + "," + cell[2] + " was refused: " + submitted.code());
            return;
        }
        job.request = submitted.value().orElseThrow().value();
        job.since = currentTick;
        this.outcomes.watch(job.request);
        this.logger.info(view.resident().identityName() + " sets " + block.orElseThrow().value() + " at " + cell[0] + "," + cell[1] + ","
            + cell[2] + " for the step at its door.");
    }

    private void end(final ActorId worker, final long currentTick, final long rest, final String reason) {
        final Job job = this.jobs.remove(worker);
        if (job == null) {
            return;
        }
        if (job.request != null) {
            this.outcomes.forget(job.request);
        }
        this.doorRetryTick.put(job.door.cell(), currentTick + rest);
        this.logger.info("The step at the door at " + job.door.cell() + " is left for " + rest / 20L + " s after " + job.placed
            + " block(s): " + reason + ".");
    }

    private int carried(final ActorId actorId) {
        final Map<ItemKey, Integer> carried = this.inventory.aggregateCounts(actorId).value().orElse(Map.of());
        return BLOCKS.stream().mapToInt(item -> carried.getOrDefault(item, 0)).sum();
    }

    private static final class Job {
        private final VillagerDoorwaySurvey.Doorway door;
        private UUID request;
        private long since;
        private int placed;

        private Job(final VillagerDoorwaySurvey.Doorway door) {
            this.door = door;
        }
    }
}
