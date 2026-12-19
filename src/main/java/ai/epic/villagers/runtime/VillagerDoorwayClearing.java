package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.world.SurveyedDoorway;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.World;
import org.bukkit.util.Vector;

/**
 * Keeps the way to each home's and each gather building's door clear: residents dig out fallen
 * snow and cut leaves, plants and trees that shut them out, on the way to the door only, never into
 * a wall.
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS} each village that is not alarmed has its doors read by
 * {@link VillagerDoorwaySurvey}: every doorway of its gather building ({@link VillagerGatherBuildings})
 * and each resident's home door. A door whose corridor holds blockers gets one job at a time per
 * village: the awake, active resident nearest the door that is off duty, not a guard, and driven by
 * no other owner clears it, one Core world action at a time ({@code worldActions().submit}, a
 * {@code BREAK_BLOCK} with Core's approach, which walks it to a stand point beside the block). A
 * tree's trunk is cut whole, top log first; the leaves left above it decay as natural leaves do.
 * Each blocker is read again before its break and skipped when it no longer blocks. Each break's end
 * comes from {@link VillagerWorkOutcomes}; a refused or failed break ends the job and leaves that
 * door for {@link #RETRY_TICKS}, so a block Core cannot reach does not hold up the village's other
 * doors. The job also ends when the alarm rises or the worker is gone. Breaking needs Core's block
 * breaking (an operator gate); while it is unavailable nothing is submitted, that is logged once,
 * and the gate is read again on the next check. A break may change two blocks, as a tall plant
 * does. The worker digs with what it carries; no tool is supplied. Each job's start and end are
 * logged, and so, once per door until a job starts on it, a blocked door no resident is free to
 * clear, with how many residents are asleep, guards or busy. Server-thread only.</p>
 *
 * <p>A home door whose step is gone is {@link VillagerDoorsteps}' ({@link #doorsteps}): it runs in the same pass, its
 * workers are reported with the clearing's ({@link #tick}, {@link #activeActorIds}) and are no clearing's worker, and
 * the blocks a resident lacks for its step are {@link #wishes}.</p>
 */
public final class VillagerDoorwayClearing {
    static final long CHECK_PERIOD_TICKS = 600L;
    static final long RETRY_TICKS = 6_000L;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_doorway_clearing";
    static final int MAXIMUM_CHANGED_BLOCKS = 2;

    private final WorldActionService worldActions;
    private final CapabilityService capabilities;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerGatherBuildings buildings;
    private final VillagerDoorwaySurvey survey;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<String, Job> jobs = new HashMap<>();
    private final Map<String, Long> nextCheckTick = new HashMap<>();
    private final Map<String, Long> doorRetryTick = new HashMap<>();
    private final Set<String> waitLogged = new HashSet<>();
    private boolean gateLogged;
    /** Sets a home door's missing step; none set, no step is built (tests only). */
    private VillagerDoorsteps steps;

    /** @param steps the owner of home doors whose step is gone */
    void doorsteps(final VillagerDoorsteps steps) {
        this.steps = Objects.requireNonNull(steps, "steps");
    }

    /**
     * Reports the blocks a resident lacks for the step to its door.
     *
     * @param actorId a resident
     * @return the need, empty where its door has its step or it carries the blocks
     */
    public List<VillagerWish> wishes(final ActorId actorId) {
        return this.steps == null ? List.of() : this.steps.wishes(actorId);
    }

    /**
     * Creates the owner.
     *
     * @param worldActions Core world actions for each break
     * @param capabilities Core capabilities, for the breaking gate
     * @param outcomes world action ends learned from Core events
     * @param buildings each village's gather building and surveyed buildings
     * @param survey reads each door's way in
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    public VillagerDoorwayClearing(
        final WorldActionService worldActions,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes outcomes,
        final VillagerGatherBuildings buildings,
        final VillagerDoorwaySurvey survey,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.buildings = Objects.requireNonNull(buildings, "buildings");
        this.survey = Objects.requireNonNull(survey, "survey");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Advances every village's clearing job and starts one where a door is blocked.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up; no job starts or continues in one
     * @param driven residents another owner drives now
     * @return residents that started a job or a door's step this pass, whose other work the host preempts
     */
    public Set<ActorId> tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> driven
    ) {
        if (!capture.complete()) {
            return Set.of();
        }
        // One setting a door's step clears no doorway, and one clearing a doorway sets no step.
        final Set<ActorId> busy = new HashSet<>(driven);
        if (this.steps != null) {
            busy.addAll(this.steps.activeActorIds());
        }
        final Map<String, VillagerResidentCapture.Village> villages = capture.villages();
        this.jobs.keySet().retainAll(villages.keySet());
        this.nextCheckTick.keySet().retainAll(villages.keySet());
        final Set<ActorId> started = new HashSet<>();
        for (VillagerResidentCapture.Village village : villages.values()) {
            final String key = village.key();
            final Job job = this.jobs.get(key);
            if (job != null) {
                this.advance(key, job, village.world(), alarmed.contains(key), capture, currentTick);
                continue;
            }
            if (alarmed.contains(key) || currentTick < this.nextCheckTick.getOrDefault(key, Long.MIN_VALUE)) {
                continue;
            }
            this.nextCheckTick.put(key, currentTick + CHECK_PERIOD_TICKS);
            this.start(key, village.world(), capture, busy, currentTick).ifPresent(started::add);
        }
        if (this.steps != null) {
            this.jobs.values().forEach(job -> busy.add(job.worker));
            started.addAll(this.steps.tick(currentTick, capture, alarmed, busy));
        }
        return Set.copyOf(started);
    }

    /** @return residents clearing a door or setting a door's step */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> workers = new HashSet<>();
        this.jobs.values().forEach(job -> workers.add(job.worker));
        if (this.steps != null) {
            workers.addAll(this.steps.activeActorIds());
        }
        return Set.copyOf(workers);
    }

    /** Forgets every job; a break already submitted finishes in Core. */
    public void stop() {
        if (this.steps != null) {
            this.steps.stop();
        }
        this.jobs.values().forEach(job -> {
            if (job.request != null) {
                this.outcomes.forget(job.request);
            }
        });
        this.jobs.clear();
        this.nextCheckTick.clear();
        this.doorRetryTick.clear();
        this.waitLogged.clear();
    }

    /**
     * Lists a village's doors to keep clear: its gather building's doorways, then each resident's
     * home door, once each.
     */
    List<VillagerDoorwaySurvey.Doorway> doorways(final String villageKey, final VillagerResidentCapture capture) {
        final Map<String, VillagerDoorwaySurvey.Doorway> doors = new LinkedHashMap<>();
        this.buildings.building(villageKey).ifPresent(building -> building.doorways().stream()
            .filter(SurveyedDoorway::handOpenable)
            .map(VillagerDoorwaySurvey.Doorway::of)
            .forEach(door -> doors.putIfAbsent(door.cell(), door)));
        final var passages = this.survey.sharedHomePassages();
        for (VillagerResidentView view : capture.residents()) {
            if (!view.villageKey().equals(villageKey)) {
                continue;
            }
            final var owner = view.resident().owner();
            this.survey.homeDoorway(view.world(), owner.bedX(), owner.bedY(), owner.bedZ(), this.buildings.surveyed(villageKey), passages)
                .ifPresent(door -> doors.putIfAbsent(door.cell(), door));
        }
        return List.copyOf(doors.values());
    }

    private Optional<ActorId> start(
        final String villageKey,
        final World world,
        final VillagerResidentCapture capture,
        final Set<ActorId> busy,
        final long currentTick
    ) {
        for (VillagerDoorwaySurvey.Doorway door : this.doorways(villageKey, capture)) {
            if (currentTick < this.doorRetryTick.getOrDefault(door.cell(), Long.MIN_VALUE)) {
                continue;
            }
            final List<VillagerDoorwaySurvey.Blocker> blockers = this.survey.blockers(world, door);
            if (blockers.isEmpty()) {
                continue;
            }
            final Optional<VillagerResidentView> worker = worker(villageKey, door, capture, busy);
            if (worker.isEmpty()) {
                if (this.waitLogged.add(door.cell())) {
                    this.logger.info("Village " + villageKey + " doorway " + door.cell() + " is blocked (" + summary(blockers)
                        + "); no free resident: " + candidates(villageKey, capture, busy) + ".");
                }
                return Optional.empty();
            }
            if (!this.gateOpen(worker.orElseThrow().actorId())) {
                return Optional.empty();
            }
            this.waitLogged.remove(door.cell());
            final VillagerResidentView chosen = worker.orElseThrow();
            this.jobs.put(villageKey, new Job(door, chosen.actorId(), chosen.resident().owner().ownerKey(), blockers));
            this.logger.info("Village " + villageKey + " doorway " + door.cell() + " clearing started by "
                + chosen.resident().identityName() + ": " + summary(blockers) + ".");
            return Optional.of(chosen.actorId());
        }
        return Optional.empty();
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
                this.end(villageKey, currentTick, "break " + (job.next + 1) + " of " + job.blockers.size() + " failed: " + code);
                if (VillagerMutations.playerPlaced(code)) {
                    // the maintainer's rule: a player's block is not an actor's to break; the doorway is left as the player made it.
                    this.doorRetryTick.put(job.door.cell(), currentTick + VillagerMutations.PLAYER_PLACED_REST_TICKS);
                    this.logger.warning("Village " + villageKey + " leaves the doorway " + job.door.cell()
                        + " blocked: a player placed what stands in it.");
                } else if (VillagerMutations.notYet(code)) {
                    this.doorRetryTick.put(job.door.cell(), currentTick + VillagerMutations.PROVENANCE_RETRY_TICKS);
                }
                return;
            }
            job.next++;
        }
        while (job.next < job.blockers.size()) {
            final Optional<VillagerDoorwaySurvey.Blocker> live = live(this.survey.blockers(world, job.door), job.blockers.get(job.next));
            if (live.isEmpty()) {
                job.next++;
                continue;
            }
            if (alarmed || capture.byActor(job.worker).isEmpty()) {
                this.end(villageKey, currentTick, alarmed ? "the alarm rose" : "the worker is gone");
                return;
            }
            final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(this.request(job, live.orElseThrow(), world));
            if (submitted.value().isEmpty()) {
                final String cell = job.door.cell();
                this.end(villageKey, currentTick, "break " + (job.next + 1) + " refused: " + submitted.code());
                if (VillagerMutations.paused(submitted.code())) {
                    // Core's pause for server pressure is no failure of the doorway: it is taken up again shortly.
                    this.doorRetryTick.put(cell, currentTick + VillagerMutations.PROVENANCE_RETRY_TICKS);
                }
                return;
            }
            job.request = submitted.value().orElseThrow().value();
            this.outcomes.watch(job.request);
            return;
        }
        this.jobs.remove(villageKey);
        this.logger.info("Village " + villageKey + " doorway " + job.door.cell() + " cleared ("
            + job.blockers.size() + " blocks).");
    }

    /** A listed blocker as the door's way reads now, or empty once it no longer blocks. */
    static Optional<VillagerDoorwaySurvey.Blocker> live(
        final List<VillagerDoorwaySurvey.Blocker> now,
        final VillagerDoorwaySurvey.Blocker listed
    ) {
        return now.stream()
            .filter(found -> found.x() == listed.x() && found.y() == listed.y() && found.z() == listed.z())
            .findFirst();
    }

    private WorldActionRequest request(final Job job, final VillagerDoorwaySurvey.Blocker blocker, final World world) {
        return new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()),
            job.worker,
            WorldActionKind.BREAK_BLOCK,
            VillagerWorldPositions.blockCenter(world, blocker.x(), blocker.y(), blocker.z()),
            Optional.empty(),
            blocker.key(),
            new WorldActionAuthorization(
                VillagerOwnership.PLUGIN_KEY, job.ownerKey, Set.of(WorldActionKind.BREAK_BLOCK),
                PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)
            ),
            VillagerMutations.forBreak(MAXIMUM_CHANGED_BLOCKS),
            true, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
        );
    }

    private void end(final String villageKey, final long currentTick, final String reason) {
        final Job job = this.jobs.remove(villageKey);
        if (job == null) {
            return;
        }
        this.doorRetryTick.put(job.door.cell(), currentTick + RETRY_TICKS);
        this.logger.info("Village " + villageKey + " doorway " + job.door.cell() + " clearing stopped: " + reason
            + "; retrying later.");
    }

    /** The awake, off-duty civilian nearest the door that nothing else drives. */
    static Optional<VillagerResidentView> worker(
        final String villageKey,
        final VillagerDoorwaySurvey.Doorway door,
        final VillagerResidentCapture capture,
        final Set<ActorId> busy
    ) {
        final Vector at = new Vector(door.x() + 0.5D, door.y(), door.z() + 0.5D);
        return capture.residents().stream()
            .filter(view -> view.villageKey().equals(villageKey) && view.position() != null && !view.onDuty())
            .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !busy.contains(view.actorId()))
            .filter(view -> !VillagerRolePolicyCatalog.isGuardRole(view.professionId()))
            .min(Comparator.comparingDouble(view -> view.position().toVector().distanceSquared(at)));
    }

    /** Why a village's residents are not free to clear a door, as {@code 2 asleep, 1 guard, 1 busy}. */
    static String candidates(final String villageKey, final VillagerResidentCapture capture, final Set<ActorId> busy) {
        int asleep = 0;
        int guards = 0;
        int driven = 0;
        int unplaced = 0;
        for (VillagerResidentView view : capture.residents()) {
            if (!view.villageKey().equals(villageKey)) {
                continue;
            }
            if (view.onDuty() || VillagerRolePolicyCatalog.isGuardRole(view.professionId())) {
                guards++;
            } else if (view.phase() != VillagerDailyPhase.ACTIVE) {
                asleep++;
            } else if (busy.contains(view.actorId())) {
                driven++;
            } else if (view.position() == null) {
                unplaced++;
            }
        }
        return asleep + " asleep, " + guards + " guards, " + driven + " busy, " + unplaced + " unplaced";
    }

    private boolean gateOpen(final ActorId actorId) {
        final boolean available = this.capabilities.availability(actorId, ActorCapability.BLOCK_BREAKING).value()
            .map(CapabilityAvailability::available)
            .orElse(false);
        if (!available && !this.gateLogged) {
            this.logger.info("Doorway clearing waits for Core's block breaking, which is off.");
        }
        this.gateLogged = !available;
        return available;
    }

    /** Counts a job's blockers by kind, as {@code snow 2, log 4}. */
    static String summary(final List<VillagerDoorwaySurvey.Blocker> blockers) {
        final Map<VillagerDoorwaySurvey.CellKind, Integer> counts = new LinkedHashMap<>();
        blockers.forEach(blocker -> counts.merge(blocker.kind(), 1, Integer::sum));
        final List<String> parts = new ArrayList<>();
        counts.forEach((kind, count) -> parts.add(kind.name().toLowerCase(java.util.Locale.ROOT) + " " + count));
        return String.join(", ", parts);
    }

    /** One village's clearing job: its door, its worker, the blockers, and the break in Core now. */
    private static final class Job {
        private final VillagerDoorwaySurvey.Doorway door;
        private final ActorId worker;
        private final OwnerKey ownerKey;
        private final List<VillagerDoorwaySurvey.Blocker> blockers;
        private int next;
        private UUID request;

        private Job(
            final VillagerDoorwaySurvey.Doorway door,
            final ActorId worker,
            final OwnerKey ownerKey,
            final List<VillagerDoorwaySurvey.Blocker> blockers
        ) {
            this.door = door;
            this.worker = worker;
            this.ownerKey = ownerKey;
            this.blockers = List.copyOf(blockers);
        }
    }
}
