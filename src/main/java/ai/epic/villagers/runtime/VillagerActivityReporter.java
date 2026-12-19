package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.api.VillagerOccupation;
import ai.epic.villagers.api.VillagerResidentActivity;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.population.VillagerResidentDirectory;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Joins the latest resident capture with the coordinators' live state into one
 * {@link VillagerResidentActivity} for the public resident service.
 *
 * <p>Core evidence comes from the capture's snapshot; the occupation is derived in precedence
 * order from the reflex episode Core runs on the body, the engagement registry, the shelter
 * from rain or an alarm, the guard and visit coordinators, the residents the farm, forest, and herd
 * coordinators drive, the rhythm coordinator, and the
 * daily phase. While a death replacement is completing in the resident's bed slot (its new body
 * may be live before the roster names the new character), the activity is {@code UNAVAILABLE
 * resident_replacing}, so no consumer talks to the new body as the dead character. The reporter
 * reads only; it never submits or cancels a request. Server-thread only, because the coordinators
 * it reads are.</p>
 *
 * <p>A travelling trader on the road has no body and so no view in the capture; {@link #travelling}
 * lets the host name such residents, and their activity is then answered from Core's snapshot as
 * {@code TRAVELLING} (Villagers API 2.15) where anyone else without a view is not observed.</p>
 */
public final class VillagerActivityReporter {
    private java.util.function.Function<ActorId, Optional<ai.epic.core.api.actor.ActorSnapshot>> travelling = actorId -> Optional.empty();
    private final Supplier<VillagerResidentCapture> capture;
    private final VillagerResidentDirectory directory;
    private final VillagerEngagementRegistry engagements;
    private final VillagerGuardPatrolCoordinator guards;
    private final VillagerFeatureRoamCoordinator roam;
    private final VillagerDailyRhythmCoordinator rhythm;
    private final VillagerReflexEpisodes episodes;
    private final VillagerShelterCoordinator shelter;
    private final Supplier<Set<ActorId>> working;
    private final java.util.function.Predicate<String> replacing;

    /**
     * Creates the reporter over the host's live collaborators.
     *
     * @param capture latest reconciliation capture, with called-up guards on duty
     * @param directory live binding index, used to tell an unobserved resident from a stranger
     * @param engagements active conversation holds
     * @param guards guard patrol coordinator
     * @param roam feature visit coordinator
     * @param rhythm daily rhythm coordinator
     * @param episodes reflex episodes Core runs on residents
     * @param shelter shelter coordinator, for rain and alarms
     * @param working residents a farm, forest, or herd session drives now
     * @param replacing bed slots whose new character's body may be live before the roster names it
     */
    public VillagerActivityReporter(
        final Supplier<VillagerResidentCapture> capture,
        final VillagerResidentDirectory directory,
        final VillagerEngagementRegistry engagements,
        final VillagerGuardPatrolCoordinator guards,
        final VillagerFeatureRoamCoordinator roam,
        final VillagerDailyRhythmCoordinator rhythm,
        final VillagerReflexEpisodes episodes,
        final VillagerShelterCoordinator shelter,
        final Supplier<Set<ActorId>> working,
        final java.util.function.Predicate<String> replacing
    ) {
        this.capture = java.util.Objects.requireNonNull(capture, "capture");
        this.directory = java.util.Objects.requireNonNull(directory, "directory");
        this.engagements = java.util.Objects.requireNonNull(engagements, "engagements");
        this.guards = java.util.Objects.requireNonNull(guards, "guards");
        this.roam = java.util.Objects.requireNonNull(roam, "roam");
        this.rhythm = java.util.Objects.requireNonNull(rhythm, "rhythm");
        this.episodes = java.util.Objects.requireNonNull(episodes, "episodes");
        this.shelter = java.util.Objects.requireNonNull(shelter, "shelter");
        this.working = java.util.Objects.requireNonNull(working, "working");
        this.replacing = java.util.Objects.requireNonNull(replacing, "replacing");
    }

    /**
     * Tells the reporter which residents are travelling traders on the road (Villagers API 2.15),
     * so their activity reads {@link VillagerOccupation#TRAVELLING} though they have no body.
     *
     * @param travelling Core's snapshot of a trader on the road, empty for anyone else
     */
    public void travelling(final java.util.function.Function<ActorId, Optional<ai.epic.core.api.actor.ActorSnapshot>> travelling) {
        this.travelling = java.util.Objects.requireNonNull(travelling, "travelling");
    }

    /**
     * Reports a resident's current activity.
     *
     * @param actorId Core actor identity
     * @return the activity or a typed failure as {@code VillagerResidentService.activity} documents
     */
    public ApiResult<VillagerResidentActivity> activity(final ActorId actorId) {
        final VillagerResidentCapture current = this.capture.get();
        if (!current.complete()) {
            return ApiResult.failure(
                ApiOutcome.UNAVAILABLE,
                "resident_capture_incomplete",
                "Villagers has not completed a reconciliation pass against Core yet."
            );
        }
        final VillagerResidentView view = current.byActor(actorId).orElse(null);
        if (view == null) {
            // A travelling trader on the road has no body, and so no view: it answers from Core's snapshot.
            final Optional<ai.epic.core.api.actor.ActorSnapshot> road = this.directory.residentForActor(actorId).isPresent()
                ? this.travelling.apply(actorId) : Optional.empty();
            if (road.isPresent()) {
                return ApiResult.success(new VillagerResidentActivity(
                    actorId, this.directory.residentForActor(actorId).orElseThrow().identityId(), road.orElseThrow().lifecycleState(),
                    road.orElseThrow().bindingAvailable(), Optional.empty(), road.orElseThrow().position(), VillagerDailyPhase.ACTIVE,
                    false, VillagerOccupation.TRAVELLING, Optional.empty(), false, this.engagements.activeFor(actorId),
                    current.capturedTick()
                ));
            }
            return this.directory.residentForActor(actorId).isPresent()
                ? ApiResult.failure(
                    ApiOutcome.UNAVAILABLE,
                    "resident_not_observed",
                    "The resident has no live body in a loaded world."
                )
                : ApiResult.failure(
                    ApiOutcome.NOT_FOUND,
                    "resident_not_found",
                    "The actor is not a Villagers resident."
                );
        }
        if (this.replacing.test(view.resident().bedSlotKey())) {
            return ApiResult.failure(
                ApiOutcome.UNAVAILABLE,
                "resident_replacing",
                "A new character is taking this resident's bed; its roster row still names the old one."
            );
        }
        final Optional<VillagerEngagementStatus> engagement = this.engagements.activeFor(actorId);
        final Optional<VillagerVillageFeatureKind> visit = this.roam.activeVisitKind(actorId);
        final boolean inBed = this.rhythm.inBed(actorId);
        final Optional<VillagerOccupation> reflex = this.episodes.episode(actorId)
            .flatMap(VillagerActivityReporter::reflexOccupation);
        final VillagerOccupation occupation;
        if (reflex.isPresent()) {
            occupation = reflex.orElseThrow();
        } else if (engagement.isPresent()) {
            occupation = VillagerOccupation.ENGAGED;
        } else if (this.shelter.activeActorIds().contains(actorId)) {
            occupation = VillagerOccupation.SHELTERING;
        } else if (this.guards.activeActorIds().contains(actorId)) {
            occupation = VillagerOccupation.PATROLLING;
        } else if (this.working.get().contains(actorId)) {
            occupation = VillagerOccupation.WORKING;
        } else if (visit.isPresent()) {
            occupation = VillagerOccupation.VISITING;
        } else if (this.rhythm.walkingHome().contains(actorId)) {
            occupation = VillagerOccupation.WALKING_HOME;
        } else if (view.phase() == VillagerDailyPhase.SLEEPING) {
            occupation = VillagerOccupation.RESTING;
        } else {
            occupation = VillagerOccupation.IDLE;
        }
        return ApiResult.success(new VillagerResidentActivity(
            actorId,
            view.resident().identityId(),
            view.snapshot().lifecycleState(),
            view.snapshot().bindingAvailable(),
            VillagerResidentDirectory.providerEntityId(view.snapshot()),
            view.snapshot().position(),
            view.phase(),
            view.onDuty(),
            occupation,
            occupation == VillagerOccupation.VISITING ? visit : Optional.empty(),
            inBed,
            engagement,
            current.capturedTick()
        ));
    }

    /** The occupation a survival reflex reports; eating is no danger and reports none. */
    private static Optional<VillagerOccupation> reflexOccupation(final VillagerReflexEpisodes.Episode episode) {
        return switch (episode.kind()) {
            case THREAT_FLIGHT -> Optional.of(VillagerOccupation.FLEEING);
            case GUARD_ENGAGEMENT -> Optional.of(VillagerOccupation.FIGHTING);
            case HARM_EGRESS, BREATHING_RECOVERY -> Optional.of(VillagerOccupation.ESCAPING_HARM);
            case FOOD_RECOVERY -> Optional.empty();
        };
    }
}
