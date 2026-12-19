package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.api.VillagerEngagementStatus;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerEngagementRegistry}: single holder, renewal, release, expiry, and a
 * manual trade/independent same-player chat, and a hold's pending code from start ({@code stopping}) through the host's settling to effective.
 */
final class VillagerEngagementRegistryTest {
    private static final PluginKey MINDS = new PluginKey("epicai-minds");
    private static final PluginKey OTHER = new PluginKey("other-plugin");

    @Test void tradeHoldsTheResidentAcrossHumanSelectionTimeAndAllowsOnlyTheSamePlayersChat() {
        var registry = new VillagerEngagementRegistry();
        var actor = ActorId.random();
        var player = java.util.UUID.randomUUID();
        var other = java.util.UUID.randomUUID();
        var hold = registry.beginTrade(actor, player, 6000, 710).orElseThrow();
        var sameChat = new VillagerEngagementRequest(MINDS, actor, "player_dialogue", 300, java.util.Optional.of(player));
        var differentChat = new VillagerEngagementRequest(MINDS, actor, "player_dialogue", 300, java.util.Optional.of(other));
        assertTrue(registry.beginTrade(actor, other, 6000, 715).isEmpty());
        assertTrue(registry.beginTrade(ActorId.random(), player, 6000, 715).isEmpty());
        assertTrue(registry.engage(differentChat, 715).isEmpty());
        var paused = new java.util.ArrayList<ActorId>();
        var host = new VillagerHoldPreemption(java.util.List.of((resident, tick) -> paused.add(resident)), new java.util.LinkedHashMap<>());
        host.preempt(registry.activeActorIds(), 720);
        registry.settle(java.util.Map.of());
        assertEquals(java.util.List.of(actor), paused);
        assertTrue(registry.status(hold).orElseThrow().effective());
        assertEquals(java.util.Optional.of(player), registry.activeEngagements().get(actor).focusEntityId());
        var chat = registry.engage(sameChat, 800).orElseThrow();
        registry.end(chat.engagementId(), VillagerEngagementState.RELEASED);
        registry.expire(1270);
        assertTrue(registry.tradeHeld(actor, player, hold, 1270));
        assertEquals(hold, registry.activeFor(actor).orElseThrow().engagementId());
        var resumedChat = registry.engage(sameChat, 1280).orElseThrow();
        registry.end(hold, VillagerEngagementState.RELEASED);
        assertEquals(resumedChat, registry.activeFor(actor).orElseThrow());
        assertTrue(!registry.tradeHeld(actor, player, hold, 1281));
    }

    @Test void aTradeExpiresOrYieldsToTheOriginalChatsInterruptionWithoutReleasingAnotherVisit() {
        var registry = new VillagerEngagementRegistry();
        var actor = ActorId.random();
        var player = java.util.UUID.randomUUID();
        var chat = new VillagerEngagementRequest(MINDS, actor, "player_dialogue", 300, java.util.Optional.of(player));
        var first = registry.beginTrade(actor, player, 50, 10).orElseThrow();
        assertEquals(1, registry.expire(60));
        assertTrue(registry.activeActorIds().isEmpty());
        var talk = registry.engage(chat, 65).orElseThrow();
        var second = registry.beginTrade(actor, player, 100, 70).orElseThrow();
        assertTrue(registry.end(first, VillagerEngagementState.RELEASED).isEmpty());
        assertTrue(registry.tradeHeld(actor, player, second, 74));
        registry.leave(actor, new ai.epic.villagers.api.VillagerEngagementLeaving("village_alarmed", "", 75, 75));
        registry.end(talk.engagementId(), VillagerEngagementState.RELEASED);
        assertTrue(registry.activeActorIds().isEmpty());
        assertTrue(registry.beginTrade(actor, player, 100, 76).isEmpty());
    }

    @Test
    void oneHolderPerResidentRenewsInPlaceAndRefusesAnotherHolder() {
        final VillagerEngagementRegistry registry = new VillagerEngagementRegistry();
        final ActorId actor = ActorId.random();
        final VillagerEngagementRequest request = new VillagerEngagementRequest(
            MINDS, actor, "player_dialogue", 200
        );

        assertTrue(!registry.renews(request));
        final VillagerEngagementStatus first = registry.engage(request, 100L).orElseThrow();
        assertEquals(100L, first.startedTick());
        assertEquals(300L, first.expiresTick());
        assertTrue(registry.renews(request));

        final VillagerEngagementStatus renewed = registry.engage(request, 250L).orElseThrow();
        assertEquals(first.engagementId(), renewed.engagementId());
        assertEquals(100L, renewed.startedTick());
        assertEquals(450L, renewed.expiresTick());
        assertTrue(registry.engage(
            new VillagerEngagementRequest(OTHER, actor, "player_dialogue", 20), 260L
        ).isEmpty());
        assertEquals(Set.of(actor), registry.activeActorIds());
        assertEquals(renewed, registry.activeFor(actor).orElseThrow());
        assertEquals(renewed, registry.status(first.engagementId()).orElseThrow());
    }

    @Test
    void aNewHoldIsPendingUntilTheHostSettlesItAndARenewalKeepsWhatIsPending() {
        final VillagerEngagementRegistry registry = new VillagerEngagementRegistry();
        final ActorId actor = ActorId.random();
        final VillagerEngagementRequest request = new VillagerEngagementRequest(MINDS, actor, "player_dialogue", 200);

        final VillagerEngagementStatus fresh = registry.engage(request, 100L).orElseThrow();
        assertEquals(java.util.Optional.of(VillagerEngagementRegistry.STOPPING), fresh.pendingCode());
        assertTrue(!fresh.effective());

        registry.settle(java.util.Map.of(actor, "finishing_chest_trip"));
        assertEquals(java.util.Optional.of("finishing_chest_trip"), registry.activeFor(actor).orElseThrow().pendingCode());
        assertEquals(java.util.Optional.of("finishing_chest_trip"), registry.engage(request, 120L).orElseThrow().pendingCode());

        registry.settle(java.util.Map.of());
        final VillagerEngagementStatus stopped = registry.status(fresh.engagementId()).orElseThrow();
        assertTrue(stopped.effective());
        assertTrue(stopped.pendingCode().isEmpty());

        registry.settle(java.util.Map.of(actor, "reflex"));
        final VillagerEngagementStatus ended = registry.end(fresh.engagementId(), VillagerEngagementState.RELEASED).orElseThrow();
        assertTrue(ended.pendingCode().isEmpty());
        assertTrue(!ended.effective());
    }

    @Test
    void releaseAndExpiryEndHoldsAndKeepTerminalStatusesReadable() {
        final VillagerEngagementRegistry registry = new VillagerEngagementRegistry();
        final ActorId talker = ActorId.random();
        final ActorId walker = ActorId.random();
        final VillagerEngagementStatus talking = registry.engage(
            new VillagerEngagementRequest(MINDS, talker, "player_dialogue", 100), 10L
        ).orElseThrow();
        final VillagerEngagementStatus walking = registry.engage(
            new VillagerEngagementRequest(MINDS, walker, "npc_dialogue", 50), 10L
        ).orElseThrow();

        assertEquals(0, registry.expire(59L));
        assertEquals(1, registry.expire(60L));
        assertEquals(VillagerEngagementState.EXPIRED, registry.status(walking.engagementId()).orElseThrow().state());
        assertEquals(Set.of(talker), registry.activeActorIds());

        final VillagerEngagementStatus released = registry.end(
            talking.engagementId(), VillagerEngagementState.RELEASED
        ).orElseThrow();
        assertEquals(VillagerEngagementState.RELEASED, released.state());
        assertTrue(registry.end(talking.engagementId(), VillagerEngagementState.RELEASED).isEmpty());
        assertTrue(registry.activeActorIds().isEmpty());
        assertTrue(registry.activeFor(talker).isEmpty());
        assertEquals(released, registry.status(talking.engagementId()).orElseThrow());

        registry.clear();
        assertTrue(registry.status(talking.engagementId()).isEmpty());
    }

    @Test
    void endedHistoryIsBounded() {
        final VillagerEngagementRegistry registry = new VillagerEngagementRegistry();
        final VillagerEngagementStatus oldest = registry.engage(
            new VillagerEngagementRequest(MINDS, ActorId.random(), "player_dialogue", 1), 0L
        ).orElseThrow();
        registry.end(oldest.engagementId(), VillagerEngagementState.RELEASED);
        assertTrue(registry.status(oldest.engagementId()).isPresent());
        for (int index = 0; index < VillagerEngagementRegistry.ENDED_HISTORY; index++) {
            registry.engage(
                new VillagerEngagementRequest(MINDS, ActorId.random(), "player_dialogue", 1), 0L
            );
        }
        assertEquals(VillagerEngagementRegistry.ENDED_HISTORY, registry.expire(1L));

        assertTrue(registry.status(oldest.engagementId()).isEmpty());
        assertTrue(registry.activeActorIds().isEmpty());
    }
}
