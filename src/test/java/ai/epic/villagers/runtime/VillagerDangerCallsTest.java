package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDangerCalls}: a villager who sees a threat first, or starts to flee
 * one, calls the guards at once above its head, turned toward the danger; it calls a flight once
 * and waits out its cooldown; a guard calls for backup only when it needs it, here for a heavy
 * threat, never just for fleeing.
 */
final class VillagerDangerCallsTest {
    @Test
    void aVillagerWhoSeesOrFleesDangerCallsTheGuardsAtOnce() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView potter = VillagerResidentViews.view(
            world, 6, "potter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(baker.snapshot());
        core.actors.register(potter.snapshot());
        core.actors.register(guard.snapshot());
        final VillagerDangerCalls calls = new VillagerDangerCalls(new VillagerSpeech(core.mannequins, core.control,core.actors,
            actor->List.of(baker,potter,guard).stream().filter(view->view.actorId().equals(actor)).map(view->view.resident().identityId()).findFirst(), java.time.Instant::now));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, potter, guard);
        final UUID zombie = UUID.randomUUID();
        final UUID pillager = UUID.randomUUID();
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> fleeing = Map.of(
            potter.actorId(), List.of(new VillagerReflexEpisodes.Episode(
                ReflexEpisodeKind.THREAT_FLIGHT, Optional.of(pillager.toString()), 1L)),
            guard.actorId(), List.of(new VillagerReflexEpisodes.Episode(
                ReflexEpisodeKind.THREAT_FLIGHT, Optional.of(pillager.toString()), 1L))
        );

        assertEquals(2, calls.tick(1L, capture,
            List.of(new VillagerThreatWatch.Sighting(baker.actorId(), zombie, "minecraft:zombie", false)), fleeing));
        assertEquals("Zombies! Guards, help!", core.mannequins.labels.get(baker.resident().owner().ownerKey()).text());
        assertEquals(Optional.of(zombie), core.control.looks.get(baker.actorId()).entityId());
        assertEquals("Help! Guards!", core.mannequins.labels.get(potter.resident().owner().ownerKey()).text());
        assertFalse(core.mannequins.labels.containsKey(guard.resident().owner().ownerKey()));

        assertEquals(0, calls.tick(2L, capture,
            List.of(new VillagerThreatWatch.Sighting(baker.actorId(), UUID.randomUUID(), "minecraft:husk", false)), fleeing));
        assertEquals(1, calls.tick(2L + VillagerDangerCalls.CALL_COOLDOWN_TICKS, capture,
            List.of(new VillagerThreatWatch.Sighting(baker.actorId(), pillager, "minecraft:pillager", false)), fleeing));
        assertEquals("Raiders! Guards, to arms!", core.mannequins.labels.get(baker.resident().owner().ownerKey()).text());

        assertEquals(0, calls.tick(3L, capture,
            List.of(new VillagerThreatWatch.Sighting(guard.actorId(), UUID.randomUUID(), "minecraft:zombie", true)), Map.of()));
        assertFalse(core.mannequins.labels.containsKey(guard.resident().owner().ownerKey()));
        assertEquals(1, calls.tick(4L, capture,
            List.of(new VillagerThreatWatch.Sighting(guard.actorId(), UUID.randomUUID(), "minecraft:vindicator", true)), Map.of()));
        assertEquals("Backup! Over here!", core.mannequins.labels.get(guard.resident().owner().ownerKey()).text());
    }
}
