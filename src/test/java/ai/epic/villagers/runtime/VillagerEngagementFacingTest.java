package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.api.VillagerEngagementRequest;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerEngagementFacing}: a held resident faces its holder's focus
 * entity, a refused look is retried, the look is released with the hold or for a reflex, and a
 * renewal naming another speaker keeps the hold and turns the resident to that speaker in one pass.
 */
final class VillagerEngagementFacingTest {
    @Test
    void facesTheFocusRetriesARefusedLookAndReleasesWithTheHold() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        core.capabilities.enable(ActorCapability.LOOK);
        final VillagerEngagementRegistry registry = new VillagerEngagementRegistry();
        final VillagerEngagementFacing facing = new VillagerEngagementFacing(core.control, core.capabilities);
        final ActorId baker = ActorId.random();
        final ActorId potter = ActorId.random();
        final UUID player = UUID.randomUUID();
        registry.engage(new VillagerEngagementRequest(
            new PluginKey("epicai-minds"), baker, "player_dialogue", 200, Optional.of(player)
        ), 1L);
        registry.engage(new VillagerEngagementRequest(
            new PluginKey("epicai-minds"), potter, "player_dialogue", 200
        ), 1L);

        core.control.lookRefusal = true;
        assertEquals(0, facing.tick(registry.activeEngagements(), Set.of()));
        core.control.lookRefusal = false;
        assertEquals(1, facing.tick(registry.activeEngagements(), Set.of()));
        assertEquals(player, core.control.looks.get(baker).entityId().orElseThrow());
        assertEquals(0, facing.tick(registry.activeEngagements(), Set.of()));

        facing.tick(registry.activeEngagements(), Set.of(baker));
        assertEquals(List.of(baker), core.control.releasedLooks);
        assertEquals(1, facing.tick(registry.activeEngagements(), Set.of()));

        registry.clear();
        facing.tick(registry.activeEngagements(), Set.of());
        assertEquals(List.of(baker, baker), core.control.releasedLooks);
        assertTrue(facing.facingActorIds().isEmpty());
    }

    @Test
    void aRenewalWithAnotherSpeakerKeepsTheHoldAndTurnsToThatSpeakerInOnePass() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        core.capabilities.enable(ActorCapability.LOOK);
        final VillagerEngagementRegistry registry = new VillagerEngagementRegistry();
        final VillagerEngagementFacing facing = new VillagerEngagementFacing(core.control, core.capabilities);
        final PluginKey minds = new PluginKey("epicai-minds");
        final ActorId baker = ActorId.random();
        final UUID first = UUID.randomUUID();
        final UUID second = UUID.randomUUID();
        final var held = registry.engage(new VillagerEngagementRequest(minds, baker, "player_dialogue", 200, Optional.of(first)), 1L)
            .orElseThrow();
        assertEquals(1, facing.tick(registry.activeEngagements(), Set.of()));

        final var renewed = registry.engage(new VillagerEngagementRequest(minds, baker, "player_dialogue", 200, Optional.of(second)), 50L)
            .orElseThrow();
        assertEquals(held.engagementId(), renewed.engagementId());
        assertEquals(250L, renewed.expiresTick());
        assertEquals(1, facing.tick(registry.activeEngagements(), Set.of()));
        assertEquals(List.of(baker), core.control.releasedLooks);
        assertEquals(second, core.control.looks.get(baker).entityId().orElseThrow());
    }
}
