package ai.epic.villagers.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.api.VillagerEngagementId;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.runtime.VillagerEngagementRegistry;
import ai.epic.villagers.runtime.VillagerRequestRegistry;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link DefaultVillagerEngagementService} validation and hold lifecycle, and its
 * refusals of a hold over another plugin's live resident request and of a new hold on a resident
 * a raid duty holds ({@code resident_busy}; a renewal is still accepted), and a new hold's pending
 * code read at once.
 */
final class DefaultVillagerEngagementServiceTest {
    private static final UUID WORLD_ID = UUID.fromString("0e4ff701-773a-4173-b058-27450b470b60");
    private static final PluginKey MINDS = new PluginKey("epicai-minds");
    private static final PluginKey OTHER = new PluginKey("other-plugin");

    @Test
    void engagesObservedResidentsOnlyAndEnforcesHolderOwnership() {
        final VillagerResident opal = new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, 4, 64, 0, "farmer", "female"),
            UUID.randomUUID(), "Opal", VillagerScheduleKind.STANDARD, 1L
        );
        final VillagerResidentDirectory index = new VillagerResidentDirectory();
        index.refresh(List.of(new VillagerResidentDirectory.LiveResident(
            opal, VillagerCoreApiFixture.snapshot(opal.actorId(), opal.owner().ownerKey(), null, true, UUID.randomUUID())
        )));
        final VillagerEngagementRegistry registry = new VillagerEngagementRegistry();
        final long[] tick = {100L};
        final java.util.Map<ActorId, String> pending = new java.util.HashMap<>();
        final DefaultVillagerEngagementService service = new DefaultVillagerEngagementService(
            registry, index, requests(), actorId -> Optional.ofNullable(pending.get(actorId)), () -> tick[0], () -> true);

        final ApiResult<VillagerEngagementId> stranger = service.engage(
            new VillagerEngagementRequest(MINDS, ActorId.random(), "player_dialogue", 100)
        );
        assertEquals(ApiOutcome.NOT_FOUND, stranger.outcome());
        assertEquals("resident_not_observed", stranger.code());

        for (String emergency : List.of("threat_flight", "village_alarmed")) {
            pending.put(opal.actorId(), emergency);
            var refused = service.engage(new VillagerEngagementRequest(MINDS, opal.actorId(), "conversation", 100, Optional.empty()));
            assertEquals(emergency, refused.code());
            assertTrue(registry.activeFor(opal.actorId()).isEmpty());
        }
        pending.put(opal.actorId(), "on_duty");
        final ApiResult<VillagerEngagementId> carried = service.engage(
            new VillagerEngagementRequest(MINDS, opal.actorId(), "player_dialogue", 100)
        );
        assertEquals(ApiOutcome.CONFLICT, carried.outcome());
        assertEquals("resident_busy", carried.code());
        assertTrue(registry.activeActorIds().isEmpty());
        pending.put(opal.actorId(), "finishing_chest_trip");

        final ApiResult<VillagerEngagementId> started = service.engage(
            new VillagerEngagementRequest(MINDS, opal.actorId(), "player_dialogue", 100)
        );
        assertEquals(ApiOutcome.ACCEPTED, started.outcome());
        assertEquals(Optional.of("finishing_chest_trip"), service.status(started.value().orElseThrow()).value().orElseThrow().pendingCode());
        pending.put(opal.actorId(), "on_duty");
        final VillagerEngagementId id = started.value().orElseThrow();
        final ApiResult<VillagerEngagementId> renewed = service.engage(
            new VillagerEngagementRequest(MINDS, opal.actorId(), "player_dialogue", 300)
        );
        assertEquals(ApiOutcome.SUCCESS, renewed.outcome());
        assertEquals(id, renewed.value().orElseThrow());
        assertEquals(400L, service.status(id).value().orElseThrow().expiresTick());
        pending.clear();
        final ApiResult<VillagerEngagementId> conflict = service.engage(
            new VillagerEngagementRequest(OTHER, opal.actorId(), "player_dialogue", 10)
        );
        assertEquals(ApiOutcome.CONFLICT, conflict.outcome());
        assertEquals("resident_engaged", conflict.code());

        assertEquals(ApiOutcome.UNAUTHORIZED, service.release(OTHER, id).outcome());
        final VillagerEngagementStatus released = service.release(MINDS, id).value().orElseThrow();
        assertEquals(VillagerEngagementState.RELEASED, released.state());
        assertEquals(released, service.release(MINDS, id).value().orElseThrow());
        assertTrue(registry.activeActorIds().isEmpty());
        assertEquals(ApiOutcome.NOT_FOUND, service.release(MINDS, VillagerEngagementId.random()).outcome());
        assertEquals(ApiOutcome.NOT_FOUND, service.status(VillagerEngagementId.random()).outcome());
        assertEquals(ApiOutcome.INVALID, service.engage(null).outcome());
        assertEquals(ApiOutcome.INVALID, service.release(null, id).outcome());
        assertEquals(ApiOutcome.INVALID, service.status(null).outcome());
    }

    @Test
    void refusesAHoldOverAnotherPluginsLiveRequestButNotItsHoldersOwn() {
        final VillagerResident opal = new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, 4, 64, 0, "farmer", "female"),
            UUID.randomUUID(), "Opal", VillagerScheduleKind.STANDARD, 1L
        );
        final VillagerResidentDirectory index = new VillagerResidentDirectory();
        index.refresh(List.of(new VillagerResidentDirectory.LiveResident(
            opal, VillagerCoreApiFixture.snapshot(opal.actorId(), opal.owner().ownerKey(), null, true, UUID.randomUUID())
        )));
        final VillagerRequestRegistry requests = requests();
        requests.accept(new VillagerResidentRequest(
            MINDS, opal.actorId(), opal.identityId(), UUID.randomUUID(), new VillagerRequestAction.Follow(), 200), 1L);
        final DefaultVillagerEngagementService service = new DefaultVillagerEngagementService(
            new VillagerEngagementRegistry(), index, requests, actorId -> Optional.empty(), () -> 1L, () -> true
        );

        final ApiResult<VillagerEngagementId> other = service.engage(
            new VillagerEngagementRequest(OTHER, opal.actorId(), "player_dialogue", 10)
        );
        assertEquals(ApiOutcome.CONFLICT, other.outcome());
        assertEquals("resident_requested", other.code());
        assertEquals(ApiOutcome.ACCEPTED, service.engage(
            new VillagerEngagementRequest(MINDS, opal.actorId(), "player_dialogue", 10)
        ).outcome());
    }

    private static VillagerRequestRegistry requests() {
        return new VillagerRequestRegistry(Logger.getLogger("test"));
    }

    @Test
    void refusesOffThreadCalls() {
        final DefaultVillagerEngagementService service = new DefaultVillagerEngagementService(
            new VillagerEngagementRegistry(), new VillagerResidentDirectory(), requests(), actorId -> Optional.empty(), () -> 1L, () -> false
        );
        final VillagerEngagementId id = VillagerEngagementId.random();

        assertEquals("server_thread_required", service.engage(
            new VillagerEngagementRequest(MINDS, ActorId.random(), "player_dialogue", 1)
        ).code());
        assertEquals(ApiOutcome.UNAVAILABLE, service.release(MINDS, id).outcome());
        assertEquals(ApiOutcome.UNAVAILABLE, service.status(id).outcome());
    }

    @Test
    void aResidentThatLeftATalkForAStarvingNeighbourTakesNoNewHoldForAMinute() {
        // a resident leaves a player's talk only for a starving neighbour, and says so.
        final VillagerResident paige = new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, 8, 64, 0, "baker", "female"),
            UUID.randomUUID(), "Paige", VillagerScheduleKind.STANDARD, 1L
        );
        final VillagerResidentDirectory index = new VillagerResidentDirectory();
        index.refresh(List.of(new VillagerResidentDirectory.LiveResident(
            paige, VillagerCoreApiFixture.snapshot(paige.actorId(), paige.owner().ownerKey(), null, true, UUID.randomUUID())
        )));
        final VillagerEngagementRegistry registry = new VillagerEngagementRegistry();
        final long[] tick = {100L};
        final DefaultVillagerEngagementService service = new DefaultVillagerEngagementService(
            registry, index, requests(), actorId -> Optional.empty(), () -> tick[0], () -> true);
        final VillagerEngagementId talk = service.engage(
            new VillagerEngagementRequest(MINDS, paige.actorId(), "player_dialogue", 2_000)).value().orElseThrow();
        registry.leave(paige.actorId(), new ai.epic.villagers.api.VillagerEngagementLeaving(
            ai.epic.villagers.api.VillagerEngagementLeaving.FEEDS_NEIGHBOUR, "Declan", 100L, 200L));
        assertTrue(service.status(talk).value().orElseThrow().leaving().isPresent(), "the consumer reads the notice on the hold");
        registry.expire(200L);
        tick[0] = 300L;
        final ApiResult<VillagerEngagementId> again = service.engage(
            new VillagerEngagementRequest(MINDS, paige.actorId(), "player_dialogue", 2_000));
        assertEquals(ApiOutcome.CONFLICT, again.outcome());
        assertEquals("feeds_neighbour", again.code());
        tick[0] = 200L + VillagerEngagementRegistry.AFTER_LEAVING_TICKS;
        assertEquals(ApiOutcome.ACCEPTED, service.engage(
            new VillagerEngagementRequest(MINDS, paige.actorId(), "player_dialogue", 2_000)).outcome());
    }
}
