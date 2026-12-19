package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.*;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class VillagerPersonalStorageGoodsTest {
    private static ItemKey key(String item) { return new ItemKey("minecraft:" + item); }

    @Test void ownMissingSuppliesAreFetchedBeforeOptionalStoring() {
        var wish = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL, List.of(key("wooden_hoe"), key("stone_hoe")), 1, 0, "a farmer needs a hoe");
        var choice = VillagerPersonalStorageGoods.choose("farmer", Map.of(key("emerald"), 12), Map.of(key("stone_hoe"), 1), List.of(wish), false, Set.of()).orElseThrow();
        assertEquals(ContainerTransferDirection.WITHDRAW, choice.direction()); assertEquals(key("stone_hoe"), choice.item()); assertEquals(1, choice.amount());
    }

    @Test void roleToolsGuestBeddingAndWorkBillsStayCarried() {
        var held = Map.of(key("wooden_hoe"), 1, key("straw_bed"), 1, key("oak_log"), 3);
        var order = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(key("oak_log")), 4, 3, "a current crafting bill");
        assertTrue(VillagerPersonalStorageGoods.choose("farmer", held, Map.of(), List.of(order), false, Set.of()).isEmpty());
    }

    @Test void aBuildersWallBlocksAreNotChosenForItsOwnChest() {
        // Live 2026-11-30 on the test server: 21:19:35 "Morgan gives Oren minecraft:cobblestone x15 (a builder needs ... for the wall",
        // 21:20:00 "Builder Oren builds the wall at 769,83,505", 21:21:13 "Personal storage DEPOSIT ... actual=14 item=minecraft:cobblestone".
        var core = new ai.epic.villagers.VillagerCoreApiFixture();
        var builder = VillagerResidentViews.view(new ai.epic.villagers.VillagerWorldFixture(), 10, "carpenter",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        var plan = new ai.epic.villagers.wall.VillagerWallPlan(ai.epic.villagers.wall.VillagerWallShape.values()[0],
            ai.epic.villagers.wall.VillagerWallPalette.PLAINS, List.of(new ai.epic.villagers.wall.VillagerWallPlan.Column(
                14, 0, 64, ai.epic.villagers.wall.VillagerWallPlan.Kind.WALL, false, 0)));
        var wall = new VillagerWallBuilding(core.navigation, core.outcomes(), core.worldActions, core.inventory, core.capabilities,
            core.workOutcomes(), village -> java.util.Optional.of(plan), village -> List.of(),
            (world, x, y, z) -> java.util.Optional.of("minecraft:air"), actor -> { }, java.time.Instant::now, java.util.logging.Logger.getLogger("test"));
        core.capabilities.enable(ai.epic.core.api.capability.ActorCapability.BLOCK_PLACEMENT);
        core.inventory.carry(builder.actorId(), "minecraft:cobblestone", 15);
        var carried = Map.of(key("cobblestone"), 14, key("acacia_fence"), 2);
        var stored = VillagerPersonalStorageGoods.choose("carpenter", Map.of(key("cobblestone"), 14), Map.of(), List.of(), false,
            wall.reserved(builder.actorId())).orElseThrow();
        assertEquals(key("cobblestone"), stored.item(), "one who builds no wall stores its spare cobblestone, as before");
        assertEquals(14, stored.amount());

        wall.tick(1, VillagerResidentViews.capture(1, builder), Set.of(), Set.of());

        assertEquals(ai.epic.core.api.world.WorldActionKind.PLACE_BLOCK, core.worldActions.last().kind(), "it builds the wall");
        assertTrue(VillagerPersonalStorageGoods.choose("carpenter", carried, Map.of(), List.of(), false, wall.reserved(builder.actorId())).isEmpty(),
            "the wall's builder keeps the cobblestone and the fence the open cells take");
        var other = Map.of(key("cobblestone"), 14, key("emerald"), 3);
        assertEquals(key("emerald"), VillagerPersonalStorageGoods.choose("carpenter", other, Map.of(), List.of(), false, wall.reserved(builder.actorId()))
            .orElseThrow().item(), "and still stores what the wall does not take");
    }

    @Test void optionalFoodStorageYieldsToTheVillagesMissingMealsAndKeepsTheRoleReserve() {
        var held = Map.of(key("bread"), 20);
        assertTrue(VillagerPersonalStorageGoods.choose("farmer", held, Map.of(), List.of(), true, Set.of()).isEmpty());
        var choice = VillagerPersonalStorageGoods.choose("farmer", held, Map.of(), List.of(), false, Set.of()).orElseThrow();
        assertEquals(VillagerNeedsPolicy.spare("farmer", held, key("bread")), choice.amount());
    }
}
