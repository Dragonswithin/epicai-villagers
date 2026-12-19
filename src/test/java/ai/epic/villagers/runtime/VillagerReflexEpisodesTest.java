package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerReflexEpisodes}: open and close, overlap by kind, the resident filter, threats. */
final class VillagerReflexEpisodesTest {
    @Test
    void tracksOneOpenEpisodePerResidentUntilItsEnd() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final ActorId resident = ActorId.random();
        final ActorId stranger = ActorId.random();
        final VillagerReflexEpisodes episodes = new VillagerReflexEpisodes(resident::equals);
        core.events.subscribe(VillagerOwnership.PLUGIN_KEY, Set.of(CoreEventKind.STATE), episodes::onEvent);
        final UUID zombie = UUID.randomUUID();

        core.events.publish(CoreEventKind.STATE, resident, zombie.toString(), "reflex_started_threat_flight");
        core.events.publish(CoreEventKind.STATE, stranger, zombie.toString(), "reflex_started_threat_flight");

        assertEquals(Set.of(resident), episodes.actorIds());
        final VillagerReflexEpisodes.Episode flight = episodes.episode(resident).orElseThrow();
        assertEquals(ReflexEpisodeKind.THREAT_FLIGHT, flight.kind());
        assertEquals(zombie, flight.threatEntity().orElseThrow());

        core.events.publish(CoreEventKind.STATE, resident, zombie.toString(), "reflex_ended_threat_flight_no_refuge");
        assertTrue(episodes.actorIds().isEmpty());

        core.events.publish(CoreEventKind.STATE, resident, "drowning", "reflex_started_breathing_recovery");
        assertTrue(episodes.episode(resident).orElseThrow().threatEntity().isEmpty());
        episodes.clear();
        assertTrue(episodes.episodes().isEmpty());
    }

    @Test
    void overlappingEpisodesEndByKind() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final ActorId guard = ActorId.random();
        final VillagerReflexEpisodes episodes = new VillagerReflexEpisodes(actorId -> true);
        core.events.subscribe(VillagerOwnership.PLUGIN_KEY, Set.of(CoreEventKind.STATE), episodes::onEvent);
        final UUID zombie = UUID.randomUUID();

        core.events.publish(CoreEventKind.STATE, guard, zombie.toString(), "reflex_started_guard_engagement");
        core.events.publish(CoreEventKind.STATE, guard, "alight", "reflex_started_harm_egress");
        assertEquals(ReflexEpisodeKind.HARM_EGRESS, episodes.episode(guard).orElseThrow().kind());
        assertTrue(episodes.has(guard, ReflexEpisodeKind.GUARD_ENGAGEMENT));

        core.events.publish(CoreEventKind.STATE, guard, "alight", "reflex_ended_harm_egress_escaped");
        assertEquals(ReflexEpisodeKind.GUARD_ENGAGEMENT, episodes.episode(guard).orElseThrow().kind());
        core.events.publish(CoreEventKind.STATE, guard, zombie.toString(), "reflex_ended_threat_flight_unseen");
        assertTrue(episodes.has(guard, ReflexEpisodeKind.GUARD_ENGAGEMENT));
        core.events.publish(CoreEventKind.STATE, guard, zombie.toString(), "reflex_ended_guard_engagement_threat_gone");
        assertTrue(episodes.actorIds().isEmpty());
    }
}
