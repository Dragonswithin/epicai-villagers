package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.control.BedAction;
import ai.epic.core.api.control.BedInteractionRequest;
import ai.epic.core.api.control.ControlRequestId;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.control.ControlState;
import ai.epic.core.api.control.ControlStatus;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.state.ActorPose;
import ai.epic.core.api.state.StateService;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Owns each resident's night in its own bed through Core's directed bed use.
 *
 * <p>{@link #enter} asks Core to walk the resident onto its bed and lie it down
 * ({@code BedAction.ENTER}); Core's approach is an ordinary navigation request on Villagers'
 * behalf, so an approaching resident counts as driven. Core publishes the entry's end as a
 * {@code CONTROL} event whose typed detail is a {@code RequestEnded} of family
 * {@code BED_ENTRY} (API 2.38), which {@link #onEvent} applies; {@link #advance} also reads the request's
 * {@code ControlStatus} each pass while it approaches, so a missed event cannot strand it. A sleeper that damage
 * wakes (a {@code CONTROL} event with a {@code BedWoken} detail) has ended that bed entry; once its
 * reflex episode is over and {@link #RETRY_DELAY_TICKS} have passed it walks back to bed, as a
 * failed approach is retried, at most {@link #MAX_NIGHTLY_ATTEMPTS} entries a night.
 * {@link #rise} stands a sleeper up ({@code BedAction.WAKE}) and forgets the night. A resident still
 * walking to bed at its wake time is woken too: since Core API 2.98 a {@code WAKE} cancels the
 * walk (the {@code ENTER} ends {@code FAILED}, {@code bed_approach_cancelled_by_wake}), so no walk
 * to bed holds a body into the day (live 2026-10-23, such holds kept residents from every job all
 * day). A refused wake is tried again only while the body still lies down. Without {@code BED_USE}, or for a bed Core refuses as
 * invalid, the resident stays beside its bed for the night.</p>
 *
 * <p>Core keeps only its newest 256 bed statuses and advances only the approaches it still
 * keeps, so entries are paced: at most {@link #MAX_ENTRIES_PER_PASS} are submitted per pass and
 * at most {@link #MAX_CONCURRENT_APPROACHES} may be walking to bed at once; a resident over the
 * limit is entered on a later pass. A status Core no longer reports is resolved from the body's
 * live pose ({@code state().physical}): a body in Core's {@code SLEEPING} pose is in its bed,
 * any other was not laid down and is entered again. A Core hold alone says nothing, because Core
 * holds every body whose route arrived, failed, or paused at a goal. Server-thread only.</p>
 */
public final class VillagerBedEntries {
    static final long RETRY_DELAY_TICKS = 200L;
    static final int MAX_NIGHTLY_ATTEMPTS = 3;
    static final int MAX_ENTRIES_PER_PASS = 8;
    static final int MAX_CONCURRENT_APPROACHES = 64;
    private static final String SLEEPING_IN_BED = "sleeping_in_bed";

    private final ControlService control;
    private final CapabilityService capabilities;
    private final StateService state;
    private final Logger logger;
    private final Map<ActorId, Night> nights = new HashMap<>();
    /** Residents whose wake before a walk was asked and who still lie down. */
    private final java.util.Set<ActorId> standingUp = new java.util.HashSet<>();
    /** How often each such wake was refused in a row, so the refusal is not said at every call. */
    private final Map<ActorId, Integer> wakeRefusals = new HashMap<>();
    private int submittedThisPass;
    private boolean bedUseUnavailableLogged;

    private java.util.function.Function<VillagerResidentView, Optional<ai.epic.core.api.WorldPosition>> temporaryTargets = view -> Optional.empty();

    void temporaryTargets(final java.util.function.Function<VillagerResidentView, Optional<ai.epic.core.api.WorldPosition>> targets) {
        this.temporaryTargets = java.util.Objects.requireNonNull(targets, "targets");
    }

    /** A newly missing original bed cannot keep its old refusal ahead of a real guest destination. */
    void forgetUnusablePermanent(ActorId actor) {
        var night = this.nights.get(actor);
        if (night != null && night.temporary.isEmpty() && !this.holdsBody(actor)) {
            this.nights.remove(actor);
        }
    }

    /** Cached native bed control for an operator's single-resident bedding read. */
    String nightReport(ActorId actor) {
        var night = this.nights.get(actor);
        if (night == null) { return "bed_stage=none"; }
        return "bed_stage=" + night.stage + " bed_attempts=" + night.attempts + " bed_since_tick=" + night.sinceTick
            + " bed_request=" + Optional.ofNullable(night.requestId).map(id -> id.value().toString()).orElse("none")
            + " temporary_bed=" + night.temporary.isPresent();
    }

    boolean hasNight(final ActorId actor) { return this.nights.containsKey(actor); }

    /**
     * @param actor a resident in its sleeping phase
     * @return how many of tonight's bed entries have failed while the latest stands failed, else 0
     */
    int failedEntries(final ActorId actor) {
        final Night night = this.nights.get(actor);
        return night != null && night.stage == Stage.FAILED ? night.attempts : 0;
    }

    /**
     * Creates the tracker.
     *
     * @param control Core control service for bed entry and wake
     * @param capabilities Core capability service for {@code BED_USE} availability
     * @param state Core state service for the body's live pose
     * @param logger plugin logger
     */
    public VillagerBedEntries(
        final ControlService control,
        final CapabilityService capabilities,
        final StateService state,
        final Logger logger
    ) {
        this.control = java.util.Objects.requireNonNull(control, "control");
        this.capabilities = java.util.Objects.requireNonNull(capabilities, "capabilities");
        this.state = java.util.Objects.requireNonNull(state, "state");
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
    }

    /** Starts a pass: resets the per-pass entry budget. */
    public void beginPass() {
        this.submittedThisPass = 0;
    }

    /**
     * Starts the resident's night: asks Core to put it in its bed.
     *
     * @param view resident entering its sleeping phase
     * @param currentTick server tick
     * @return true when the transition is settled (submitted, or the resident stands by the
     *     bed tonight); false to retry on the next pass
     */
    public boolean enter(final VillagerResidentView view, final long currentTick) {
        return this.enter(view, Optional.empty(), currentTick);
    }

    /** Enters an actual temporary guest surface without changing the resident's permanent owner/bed. */
    boolean enterTemporary(final VillagerResidentView view, final ai.epic.core.api.WorldPosition target, final long currentTick) {
        return this.enter(view, Optional.of(target), currentTick);
    }

    private boolean enter(final VillagerResidentView view, final Optional<ai.epic.core.api.WorldPosition> temporary, final long currentTick) {
        final ActorId actorId = view.actorId();
        if (!this.bedUseAvailable(actorId)) {
            this.nights.remove(actorId);
            return true;
        }
        final Night night = new Night(actorId, temporary);
        if (this.submitEntry(view, night, currentTick) == Submission.RETRY) {
            return false;
        }
        this.nights.put(actorId, night);
        return true;
    }

    /**
     * Follows an entered resident through its sleeping phase.
     *
     * @param view resident in its sleeping phase
     * @param currentTick server tick
     * @param mayWalk whether no reflex episode or other owner has the resident now
     */
    public void advance(final VillagerResidentView view, final long currentTick, final boolean mayWalk) {
        final Night night = this.nights.get(view.actorId());
        if (night == null) {
            return;
        }
        if (night.stage == Stage.APPROACHING) {
            this.followApproach(night, currentTick);
        }
        if ((night.stage == Stage.WOKEN || night.stage == Stage.FAILED)
            && mayWalk
            && night.attempts < MAX_NIGHTLY_ATTEMPTS
            && currentTick - night.sinceTick >= RETRY_DELAY_TICKS) {
            if (night.stage == Stage.FAILED && this.lyingDown(view.actorId())) {
                night.stage = Stage.ASLEEP;
            } else {
                if (night.temporary.isPresent()) {
                    final Optional<ai.epic.core.api.WorldPosition> next = this.temporaryTargets.apply(view);
                    if (next.isEmpty()) { return; }
                    night.temporary = next;
                }
                this.submitEntry(view, night, currentTick);
            }
        }
    }

    /**
     * Ends the resident's night: stands a sleeper up.
     *
     * @param actorId resident entering its active phase
     * @param currentTick server tick
     * @return true when settled; false to retry while the wake was refused for a body still lying
     *     down
     */
    public boolean rise(final ActorId actorId, final long currentTick) {
        final Night night = this.nights.get(actorId);
        if (night == null) {
            return true;
        }
        if (night.stage == Stage.APPROACHING) {
            this.followApproach(night, currentTick);
        }
        if (night.stage == Stage.ASLEEP || night.stage == Stage.APPROACHING) {
            // A wake also cancels a walk still running to bed (Core API 2.98).
            final ApiResult<ControlRequestId> woken = this.wake(actorId);
            if (!woken.succeeded() && woken.outcome() != ApiOutcome.ACCEPTED
                && woken.outcome() != ApiOutcome.UNAVAILABLE
                && woken.outcome() != ApiOutcome.UNSUPPORTED) {
                if (this.lyingDown(actorId)) {
                    if (night.attempts++ == 0) {
                        this.logger.info("Wake of " + actorId + " refused (" + woken.code() + "); trying again.");
                    }
                    return false;
                }
                this.logger.info("Wake of " + actorId + " refused (" + woken.code() + ") with the body already up; the hold is released.");
            }
        }
        this.nights.remove(actorId);
        return true;
    }

    /**
     * Gets a resident on its feet before a walk is asked of it: Core accepts a walk for a body lying in a bed and
     * plans it from the top of the bed, where every step stalls (Core, 2026-11-13: a guard was sent a follow thirty
     * times from his bed; he lay there after a restart with no night on record here, was on duty by his day, and
     * his patrol was submitted from the bed every eight seconds). A body lying down is woken with
     * {@code BedAction.WAKE}, once until it stands, and its night here is forgotten.
     *
     * @param actorId the resident
     * @return true when it is not lying down; false while its wake is under way
     */
    public boolean standUp(final ActorId actorId) {
        if (!this.lyingDown(actorId)) {
            this.standingUp.remove(actorId);
            this.wakeRefusals.remove(actorId);
            return true;
        }
        if (this.standingUp.add(actorId)) {
            final ApiResult<ControlRequestId> woken = this.wake(actorId);
            this.nights.remove(actorId);
            final boolean accepted = woken.succeeded() || woken.outcome() == ApiOutcome.ACCEPTED;
            // A refused wake is asked again at the next call, and said the first time and then every thirtieth.
            final int refusals = accepted ? 0 : this.wakeRefusals.merge(actorId, 1, Integer::sum);
            if (accepted || refusals % 30 == 1) {
                this.logger.info("Resident " + actorId + " lies in a bed though it is awake by its day, with no night of its own on record: "
                    + "it is woken before anything is asked of it (" + (accepted ? "wake accepted" : "wake refused: " + woken.code()
                        + ", asked again until it stands") + ").");
            }
            if (!accepted) {
                this.standingUp.remove(actorId);
            }
        }
        return false;
    }

    /**
     * Releases a hold Villagers' bed entry does not own: the hold Core leaves on a body whose
     * route arrived, failed, or paused at a goal is cleared with {@code setHeld(false)}, and a
     * body lying down although Villagers put none to bed (one Paper saved lying in bed before a
     * restart) is stood up with {@code BedAction.WAKE}, which also releases it.
     *
     * @param actorId held resident
     * @return true when the hold is gone
     */
    public boolean releaseStrayHold(final ActorId actorId) {
        if (this.lyingDown(actorId) && this.bedUseAvailable(actorId)) {
            final ApiResult<ControlRequestId> woken = this.wake(actorId);
            if (woken.succeeded() || woken.outcome() == ApiOutcome.ACCEPTED) {
                return true;
            }
        }
        return this.control.setHeld(
            VillagerOwnership.PLUGIN_KEY, actorId, false, "villagers_release"
        ).succeeded();
    }

    /**
     * Records a bed entry's end (a {@code BED_ENTRY} {@code RequestEnded}, API 2.38) or a sleeper
     * woken by damage ({@code BedWoken}).
     *
     * @param event Core event; other events and other requests are ignored
     */
    public void onEvent(final CoreEvent event) {
        if (event.actorId().isEmpty() || event.stableReference().isEmpty() || event.detail().isEmpty()) {
            return;
        }
        final Night night = this.nights.get(event.actorId().orElseThrow());
        if (night == null || night.requestId == null
            || !night.requestId.value().toString().equals(event.stableReference().orElseThrow())) {
            return;
        }
        final CoreEventDetail detail = event.detail().orElseThrow();
        if (detail instanceof CoreEventDetail.BedWoken) {
            night.stage = Stage.WOKEN;
        } else if (night.stage == Stage.APPROACHING && detail instanceof CoreEventDetail.RequestEnded ended
            && ended.family() == CoreEventDetail.RequestFamily.BED_ENTRY) {
            night.stage = ended.completed() ? Stage.ASLEEP : Stage.FAILED;
        } else {
            return;
        }
        night.sinceTick = event.serverTick();
    }

    /**
     * Reports whether the resident is lying in its bed now.
     *
     * @param actorId resident actor
     * @return true while Core reports it sleeping and no wake has been seen since
     */
    public boolean asleep(final ActorId actorId) {
        final Night night = this.nights.get(actorId);
        return night != null && night.stage == Stage.ASLEEP;
    }

    /**
     * Reports whether Villagers' bed entry owns the resident's body: walking to bed or lying in
     * it under Core's hold.
     *
     * @param actorId resident actor
     * @return true when the body must not be released or given another route
     */
    public boolean holdsBody(final ActorId actorId) {
        final Night night = this.nights.get(actorId);
        return night != null && (night.stage == Stage.APPROACHING || night.stage == Stage.ASLEEP);
    }

    /** @return residents whose body {@link #holdsBody} reports held: walking to bed or lying in it */
    public Set<ActorId> heldBodies() {
        final Set<ActorId> held = new HashSet<>();
        this.nights.keySet().forEach(actorId -> {
            if (this.holdsBody(actorId)) {
                held.add(actorId);
            }
        });
        return Set.copyOf(held);
    }

    /** @return residents Core is walking to bed */
    public Set<ActorId> approaching() {
        final Set<ActorId> approaching = new HashSet<>();
        this.nights.forEach((actorId, night) -> {
            if (night.stage == Stage.APPROACHING) {
                approaching.add(actorId);
            }
        });
        return Set.copyOf(approaching);
    }

    /**
     * Forgets residents no longer observed.
     *
     * @param observed actors in the latest capture
     */
    public void retainAll(final Set<ActorId> observed) {
        this.nights.keySet().retainAll(observed);
    }

    /** Forgets every night; bodies are left as they are. */
    public void clear() {
        this.nights.clear();
    }

    private Submission submitEntry(
        final VillagerResidentView view,
        final Night night,
        final long currentTick
    ) {
        if (this.submittedThisPass >= MAX_ENTRIES_PER_PASS
            || this.approaching().size() >= MAX_CONCURRENT_APPROACHES) {
            return Submission.RETRY;
        }
        final VillageBedOwnerKey owner = view.resident().owner();
        this.submittedThisPass++;
        final ApiResult<ControlRequestId> result = this.control.submitBedInteraction(
            new BedInteractionRequest(
                VillagerOwnership.PLUGIN_KEY,
                view.actorId(),
                BedAction.ENTER,
                Optional.of(night.temporary.orElseGet(() -> VillagerWorldPositions.blockCenter(
                    view.world(), owner.bedX(), owner.bedY(), owner.bedZ()
                ))), Optional.empty()
            )
        );
        if (result.outcome() == ApiOutcome.ACCEPTED || result.succeeded()) {
            night.stage = Stage.APPROACHING;
            night.requestId = result.value().orElseThrow();
            night.attempts++;
            night.sinceTick = currentTick;
            return Submission.ACCEPTED;
        }
        if (result.outcome() == ApiOutcome.CONFLICT || VillagerMutations.paused(result.code())) {
            // Busy, or Core has paused its walks for server pressure: asked again, and no attempt of the night is spent.
            return Submission.RETRY;
        }
        if (result.outcome() == ApiOutcome.INVALID || result.outcome() == ApiOutcome.UNSUPPORTED) {
            night.stage = Stage.STANDING;
            this.logger.fine(
                "Resident " + view.actorId() + " stays beside bed " + owner.bedSlotKey()
                    + " tonight: " + result.code()
            );
            return Submission.SETTLED;
        }
        night.stage = Stage.FAILED;
        night.attempts++;
        night.sinceTick = currentTick;
        return Submission.SETTLED;
    }

    private void followApproach(final Night night, final long currentTick) {
        final ControlStatus status = this.control.status(night.requestId).value().orElse(null);
        if (status == null) {
            night.stage = this.lyingDown(night.actorId) ? Stage.ASLEEP : Stage.FAILED;
            night.sinceTick = currentTick;
            return;
        }
        if (status.state() == ControlState.COMPLETED) {
            night.stage = SLEEPING_IN_BED.equals(status.detailCode()) ? Stage.ASLEEP : Stage.WOKEN;
            night.sinceTick = currentTick;
        } else if (status.state() == ControlState.FAILED || status.state() == ControlState.CANCELLED) {
            night.stage = Stage.FAILED;
            night.sinceTick = currentTick;
        }
    }

    private boolean lyingDown(final ActorId actorId) {
        return this.state.physical(actorId).value()
            .map(physical -> physical.pose() == ActorPose.SLEEPING)
            .orElse(false);
    }

    private ApiResult<ControlRequestId> wake(final ActorId actorId) {
        return this.control.submitBedInteraction(new BedInteractionRequest(
            VillagerOwnership.PLUGIN_KEY, actorId, BedAction.WAKE, Optional.empty(), Optional.empty()
        ));
    }

    private boolean bedUseAvailable(final ActorId actorId) {
        final boolean available = this.capabilities
            .availability(actorId, ActorCapability.BED_USE)
            .value()
            .map(CapabilityAvailability::available)
            .orElse(false);
        if (!available && !this.bedUseUnavailableLogged) {
            this.bedUseUnavailableLogged = true;
            this.logger.info(
                "EpicAI-Core reports bed use unavailable; residents stand beside their beds "
                    + "through the night."
            );
        }
        return available;
    }

    private enum Stage {
        APPROACHING,
        ASLEEP,
        WOKEN,
        FAILED,
        STANDING
    }

    private enum Submission {
        ACCEPTED,
        SETTLED,
        RETRY
    }

    /** One resident's bed entry state for the current night. */
    private static final class Night {
        private final ActorId actorId;
        private Stage stage = Stage.FAILED;
        private ControlRequestId requestId;
        private int attempts;
        private long sinceTick;

        private Optional<ai.epic.core.api.WorldPosition> temporary;

        private Night(final ActorId actorId, final Optional<ai.epic.core.api.WorldPosition> temporary) {
            this.actorId = actorId;
            this.temporary = temporary;
        }
    }
}
