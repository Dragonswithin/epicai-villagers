package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerIdleGoodsStoring}: a made item is due for a chest only after its wait and while still
 * carried, and is forgotten once handed over; and a light kept for work under way is not idle.
 */
final class VillagerIdleGoodsStoringTest {
    @Test
    void aMadeItemIsDueOnlyAfterItsWaitAndWhileStillCarried() {
        final VillagerIdleGoodsStoring storing = new VillagerIdleGoodsStoring();
        final ActorId crafter = ActorId.random();
        final ItemKey hoe = new ItemKey("minecraft:wooden_hoe");
        storing.made(crafter, hoe, 100L, crafter, "village-a");
        assertTrue(storing.madeDue(crafter, Map.of(hoe, 1), 100L + VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS - 1L).isEmpty());
        assertEquals(Optional.of(hoe), storing.madeDue(crafter, Map.of(hoe, 1), 100L + VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS));
        assertTrue(storing.madeDue(crafter, Map.of(hoe, 1), 3_000L).isEmpty(), "due once");

        storing.made(crafter, hoe, 200L, crafter, "village-a");
        assertTrue(storing.madeDue(crafter, Map.of(), 200L + VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS).isEmpty(), "handed over");
    }

    @Test
    void aTorchKeptForTheWallIsNotCarriedToAChestAsIdle() {
        // Live 2026-11-30 on the test server: 20:43:17 "Anabel gives Bella minecraft:torch x32 (a builder needs minecraft:torch for the
        // wall", 20:45:31 "Crafter Bella goes to store the minecraft:torch it carries and has no use for".
        final var builder = VillagerResidentViews.view(new ai.epic.villagers.VillagerWorldFixture(), 10, "carpenter",
            ai.epic.villagers.api.VillagerScheduleKind.STANDARD, ai.epic.villagers.api.VillagerDailyPhase.ACTIVE, false);
        final var capture = VillagerResidentViews.capture(1L, builder);
        final ItemKey torch = new ItemKey("minecraft:torch");
        final Map<ItemKey, Integer> carried = Map.of(torch, 30);
        final VillagerIdleGoodsStoring idle = new VillagerIdleGoodsStoring();
        assertTrue(idle.idleDue(builder, capture, carried, 0L, () -> true).isEmpty());
        assertEquals(Optional.of(torch), idle.idleDue(builder, capture, carried, VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS, () -> true),
            "a torch with no use is stored after its wait");

        final VillagerIdleGoodsStoring kept = new VillagerIdleGoodsStoring();
        kept.kept(actor -> actor.equals(builder.actorId()) ? java.util.Set.of(torch) : java.util.Set.of());
        assertTrue(kept.idleDue(builder, capture, carried, 0L, () -> true).isEmpty());
        assertTrue(kept.idleDue(builder, capture, carried, VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS, () -> true).isEmpty(),
            "the wall builder's torch is no idle gear");
    }

    @Test
    void aSecondWorkpieceKeepsTheOriginalPickaxePendingForItsReceiver() {
        final var storing = new VillagerIdleGoodsStoring();
        final var maker = ActorId.random();
        final var miner = ActorId.random();
        final var pickaxe = new ItemKey("minecraft:wooden_pickaxe");
        final var torch = new ItemKey("minecraft:torch");
        storing.made(maker, pickaxe, 5L, miner, "village-a");
        storing.made(maker, torch, 10L, miner, "village-a");

        assertTrue(storing.pending("village-a", miner, List.of(pickaxe),
            (actor, item) -> actor.equals(maker) && item.equals(pickaxe)));
        assertFalse(storing.pending("village-a", maker, List.of(pickaxe), (actor, item) -> true));
        assertFalse(storing.pending("village-a", miner, List.of(pickaxe), (actor, item) -> false));
        assertEquals(Optional.of(pickaxe),
            storing.madeDue(maker, Map.of(pickaxe, 1, torch, 1), 5L + VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS));
        assertTrue(storing.pending("village-a", miner, List.of(pickaxe), (actor, item) -> true));
        assertTrue(storing.madeFor(maker, miner, pickaxe));
        storing.madeDue(maker, Map.of(torch, 1), 3_000L);
        assertFalse(storing.madeFor(maker, miner, pickaxe));
    }
}
