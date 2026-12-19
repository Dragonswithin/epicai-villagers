package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerOccupation;
import ai.epic.villagers.api.VillagerResidentActivity;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerActivityReporter} occupation precedence and failure codes, including {@code resident_replacing}. * A travelling trader on the road, bodiless, answers as {@code TRAVELLING} from Core's snapshot.
 */
final class VillagerActivityReporterTest {
    @Test
    void reportsOccupationsInPrecedenceOrder() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x, y, z)
        );
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 10, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 0, 64, 0)
        ), 0L);
        final VillagerGuardPatrolCoordinator guards =
            new VillagerGuardPatrolCoordinator(core.navigation, core.outcomes(), catalog);
        final VillagerFeatureRoamCoordinator roam =
            new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog);
        final VillagerDailyRhythmCoordinator rhythm = new VillagerDailyRhythmCoordinator(
            core.navigation, core.outcomes(),
            new VillagerBedEntries(core.control, core.capabilities, core.state, Logger.getLogger("test")),
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x, y, z)
        );
        final VillagerReflexEpisodes episodes = new VillagerReflexEpisodes(actorId -> true);
        core.events.subscribe(VillagerOwnership.PLUGIN_KEY, Set.of(CoreEventKind.STATE), episodes::onEvent);
        final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();
        final VillagerResidentDirectory directory = new VillagerResidentDirectory();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 8, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());
        directory.refresh(List.of(
            new VillagerResidentDirectory.LiveResident(baker.resident(), baker.snapshot()),
            new VillagerResidentDirectory.LiveResident(guard.resident(), guard.snapshot())
        ));
        final VillagerResidentCapture[] capture = {VillagerResidentCapture.incomplete(0L)};
        final VillagerActivityReporter reporter = new VillagerActivityReporter(
            () -> capture[0], directory, engagements, guards, roam, rhythm, episodes, shelter(core), Set::of, slot -> false
        );

        assertEquals("resident_capture_incomplete", reporter.activity(baker.actorId()).code());

        capture[0] = VillagerResidentViews.capture(50L, baker, guard);
        final VillagerResidentActivity idle = reporter.activity(baker.actorId()).value().orElseThrow();
        assertEquals(VillagerOccupation.IDLE, idle.occupation());
        assertEquals(ActorLifecycleState.ACTIVE, idle.lifecycleState());
        assertTrue(idle.bodyPresent());
        assertTrue(idle.entityId().isPresent());
        assertEquals(4.5D, idle.position().orElseThrow().x());
        assertEquals(50L, idle.capturedTick());
        assertEquals(baker.resident().identityId(), idle.identityId());

        guards.tick(50L, capture[0], Set.of(), true);
        roam.tick(50L, capture[0], Set.of(), Set.of(), true);
        assertEquals(VillagerOccupation.PATROLLING, reporter.activity(guard.actorId()).value().orElseThrow().occupation());
        final VillagerResidentActivity visiting = reporter.activity(baker.actorId()).value().orElseThrow();
        assertEquals(VillagerOccupation.VISITING, visiting.occupation());
        assertEquals(roam.activeVisitKind(baker.actorId()), visiting.visitTarget());
        assertTrue(visiting.visitTarget().isPresent());

        engagements.engage(new VillagerEngagementRequest(
            new PluginKey("epicai-minds"), baker.actorId(), "player_dialogue", 100
        ), 60L);
        final VillagerResidentActivity engaged = reporter.activity(baker.actorId()).value().orElseThrow();
        assertEquals(VillagerOccupation.ENGAGED, engaged.occupation());
        assertTrue(engaged.visitTarget().isEmpty());
        assertEquals("player_dialogue", engaged.engagement().orElseThrow().reasonCode());

        // A travelling trader on the road has no body and so no view: it still answers, as TRAVELLING.
        final VillagerResidentCapture withBaker = capture[0];
        capture[0] = VillagerResidentViews.capture(61L, guard);
        assertEquals("resident_not_observed", reporter.activity(baker.actorId()).code());
        reporter.travelling(actorId -> actorId.equals(baker.actorId())
            ? Optional.of(VillagerCoreApiFixture.snapshot(baker.actorId(), baker.resident().owner().ownerKey(),
                VillagerCoreApiFixture.position(200.0D, 70.0D, 0.0D), false, UUID.randomUUID(), ActorLifecycleState.SIMULATED,
                ai.epic.core.api.actor.ActorChunkResidencyPolicy.CORE_TICKETS))
            : Optional.empty());
        final VillagerResidentActivity onTheRoad = reporter.activity(baker.actorId()).value().orElseThrow();
        assertEquals(VillagerOccupation.TRAVELLING, onTheRoad.occupation());
        assertEquals(ActorLifecycleState.SIMULATED, onTheRoad.lifecycleState());
        assertFalse(onTheRoad.bodyPresent());
        assertEquals(200.0D, onTheRoad.position().orElseThrow().x());
        assertEquals(baker.resident().identityId(), onTheRoad.identityId());
        reporter.travelling(actorId -> Optional.empty());
        capture[0] = withBaker;

        final UUID zombie = UUID.randomUUID();
        core.events.publish(CoreEventKind.STATE, baker.actorId(), zombie.toString(), "reflex_started_threat_flight");
        assertEquals(VillagerOccupation.FLEEING, reporter.activity(baker.actorId()).value().orElseThrow().occupation());
        core.events.publish(CoreEventKind.STATE, guard.actorId(), zombie.toString(), "reflex_started_guard_engagement");
        assertEquals(VillagerOccupation.FIGHTING, reporter.activity(guard.actorId()).value().orElseThrow().occupation());
        core.events.publish(CoreEventKind.STATE, baker.actorId(), zombie.toString(), "reflex_ended_threat_flight_unseen");
        core.events.publish(CoreEventKind.STATE, guard.actorId(), zombie.toString(), "reflex_ended_guard_engagement_threat_gone");
        assertEquals(VillagerOccupation.ENGAGED, reporter.activity(baker.actorId()).value().orElseThrow().occupation());
        engagements.clear();

        roam.preempt(baker.actorId(), 70L);
        capture[0] = VillagerResidentViews.capture(
            70L, VillagerResidentViews.withPhase(baker, VillagerDailyPhase.RETURNING_HOME, false), guard
        );
        rhythm.tick(70L, capture[0], Set.of(), Set.of());
        assertEquals(VillagerOccupation.WALKING_HOME, reporter.activity(baker.actorId()).value().orElseThrow().occupation());

        core.navigation.arrive(core.navigation.requestsFor(baker.actorId()).getLast());
        capture[0] = VillagerResidentViews.capture(
            80L, VillagerResidentViews.withPhase(baker, VillagerDailyPhase.SLEEPING, false), guard
        );
        rhythm.tick(80L, capture[0], Set.of(), Set.of());
        final VillagerResidentActivity resting = reporter.activity(baker.actorId()).value().orElseThrow();
        assertEquals(VillagerOccupation.RESTING, resting.occupation());
        assertTrue(!resting.inBed());
    }

    @Test
    void distinguishesUnobservedResidentsFromStrangersAndHidesACharacterBeingReplaced() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> null
        );
        final VillagerResidentDirectory directory = new VillagerResidentDirectory();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        directory.refresh(List.of(
            new VillagerResidentDirectory.LiveResident(baker.resident(), baker.snapshot())
        ));
        final VillagerResidentCapture[] capture = {VillagerResidentViews.capture(1L)};
        final VillagerActivityReporter reporter = new VillagerActivityReporter(
            () -> capture[0],
            directory,
            new VillagerEngagementRegistry(),
            new VillagerGuardPatrolCoordinator(core.navigation, core.outcomes(), catalog),
            new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog),
            new VillagerDailyRhythmCoordinator(
                core.navigation, core.outcomes(),
                new VillagerBedEntries(core.control, core.capabilities, core.state, Logger.getLogger("test")),
                (kind, observedWorld, x, y, z) -> null
            ),
            new VillagerReflexEpisodes(actorId -> true),
            shelter(core),
            Set::of,
            slot -> slot.equals(baker.resident().bedSlotKey())
        );

        final ApiResult<VillagerResidentActivity> unobserved = reporter.activity(baker.actorId());
        assertEquals(ApiOutcome.UNAVAILABLE, unobserved.outcome());
        assertEquals("resident_not_observed", unobserved.code());

        final ApiResult<VillagerResidentActivity> stranger = reporter.activity(ActorId.random());
        assertEquals(ApiOutcome.NOT_FOUND, stranger.outcome());
        assertEquals("resident_not_found", stranger.code());

        capture[0] = VillagerResidentViews.capture(2L, baker);
        final ApiResult<VillagerResidentActivity> replacing = reporter.activity(baker.actorId());
        assertEquals(ApiOutcome.UNAVAILABLE, replacing.outcome());
        assertEquals("resident_replacing", replacing.code());
    }

    private static VillagerShelterCoordinator shelter(final VillagerCoreApiFixture core) {
        return new VillagerShelterCoordinator(
            core.perception, core.navigation, core.outcomes(), (kind, world, x, y, z) -> null, actorId -> java.util.Optional.empty()
        );
    }
}
