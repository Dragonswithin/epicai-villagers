package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerCraftingRules}: a village with no crafter of a crafting role has exactly one
 * civilian craft for it, never a guard, and none once a carpenter lives there (with the stand-in miner of
 * {@link VillagerQuarry} beside it, which follows the same rule); a stand-in makes basic things and a bucket and
 * nothing else of iron; a farmer bakes only where no baker lives; and which wishes a crafter and a stand-in may
 * take an order for.
 */
final class VillagerCraftingRulesTest {
    @Test
    void aVillageWithoutACrafterHasOneCivilianCraftForIt() {
        final VillagerWorldFixture village = new VillagerWorldFixture();
        final VillagerResidentView forester = VillagerResidentViews.view(
            village, 40, "forester", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView miner = VillagerResidentViews.view(
            village, 42, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView guard = VillagerResidentViews.view(
            village, 44, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture crafterless = VillagerResidentViews.capture(1L, forester, miner, guard);
        assertEquals(1, List.of(forester, miner, guard).stream()
            .filter(view -> VillagerCraftingRules.standInCrafter(view, crafterless)).count(), "one civilian, never the guard");
        assertFalse(VillagerCraftingRules.standInCrafter(guard, crafterless));

        final VillagerResidentView carpenter = VillagerResidentViews.view(
            village, 46, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture crafted = VillagerResidentViews.capture(1L, forester, miner, guard, carpenter);
        assertTrue(List.of(forester, miner).stream().noneMatch(view -> VillagerCraftingRules.standInCrafter(view, crafted)),
            "a carpenter crafts instead");
        assertTrue(VillagerCraftingRules.basic(new ItemKey("minecraft:stone_pickaxe")));
        assertTrue(VillagerCraftingRules.basic(new ItemKey("minecraft:ladder")));
        assertTrue(VillagerCraftingRules.basic(new ItemKey("minecraft:spruce_door")));
        assertFalse(VillagerCraftingRules.basic(new ItemKey("minecraft:iron_sword")), "iron takes a blacksmith");
        assertTrue(VillagerCraftingRules.basic(new ItemKey("minecraft:bucket")), "the one iron thing a stand-in makes");
        assertFalse(VillagerCraftingRules.basic(new ItemKey("minecraft:shield")));
        assertFalse(VillagerCraftingRules.basic(new ItemKey("minecraft:crossbow")));

        assertEquals(0, List.of(forester, miner, guard).stream()
            .filter(view -> VillagerQuarry.standInMiner(view, crafterless)).count(), "a village with a miner has no stand-in");
        final VillagerResidentCapture minerless = VillagerResidentViews.capture(1L, forester, guard, carpenter);
        assertEquals(List.of(forester), List.of(forester, guard, carpenter).stream()
            .filter(view -> VillagerQuarry.standInMiner(view, minerless)).toList(), "only a civilian outside the crafting roles mines");
    }

    @Test
    void aFarmerBakesOnlyWhereNoBakerLives() {
        final VillagerWorldFixture village = new VillagerWorldFixture();
        final VillagerResidentView farmer = VillagerResidentViews.view(
            village, 40, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView baker = VillagerResidentViews.view(
            village, 42, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        assertTrue(VillagerCraftingRules.bakingFarmer(farmer, VillagerResidentViews.capture(1L, farmer)));
        assertFalse(VillagerCraftingRules.bakingFarmer(farmer, VillagerResidentViews.capture(1L, farmer, baker)));
        assertFalse(VillagerCraftingRules.bakingFarmer(baker, VillagerResidentViews.capture(1L, farmer, baker)));
    }

    @Test
    void ordersAreTakenByKindAndPurpose() {
        final VillagerWish pickaxe = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL,
            List.of(new ItemKey("minecraft:wooden_pickaxe")), 1, 0, "a miner needs a pickaxe");
        final VillagerWish bow = new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.WEAPON,
            List.of(new ItemKey("minecraft:bow")), 1, 0, "a guard wants a bow");
        final VillagerWish stoneSword = new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.WEAPON,
            List.of(new ItemKey("minecraft:stone_sword")), 1, 0, "a guard wants a better sword");
        assertTrue(VillagerCraftingRules.pickaxe(pickaxe));
        assertFalse(VillagerCraftingRules.pickaxe(bow));
        assertTrue(VillagerCraftingRules.orderable(pickaxe, false, true), "a stand-in makes a needed tool");
        assertTrue(VillagerCraftingRules.orderable(bow, false, false));
        assertFalse(VillagerCraftingRules.orderable(bow, false, true), "a stand-in makes no guard gear");
        final var saddle = new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.WANT,
            ai.epic.villagers.api.VillagerWishPurpose.TOOL, java.util.List.of(VillagerHorseSaddling.SADDLE), 1, 0, "a saddle");
        assertTrue(VillagerCraftingRules.orderable(saddle, false, false), "a crafting-role crafter makes a wanted saddle");
        assertFalse(VillagerCraftingRules.orderable(saddle, false, true), "a stand-in makes none");
        assertFalse(VillagerCraftingRules.orderable(stoneSword, false, false), "a stone upgrade waits for stone");
        assertTrue(VillagerCraftingRules.orderable(stoneSword, true, true));
        assertTrue(VillagerCraftingRules.handedOver(VillagerWishPurpose.TOOL));
        assertFalse(VillagerCraftingRules.handedOver(VillagerWishPurpose.FOOD));
    }

    @Test
    void mixedShovelToolWantsAreOrderableWithoutOpeningOtherOptionalTools() {
        final VillagerWish shovel = new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.TOOL,
            VillagerDirtPit.SHOVELS, 1, 0, "a pit digger wants a shovel");
        assertTrue(VillagerCraftingRules.orderable(shovel, false, false));
        assertTrue(VillagerCraftingRules.orderable(shovel, false, true));
        for (List<ItemKey> accepted : List.of(List.of(new ItemKey("minecraft:wooden_axe")),
            List.of(new ItemKey("minecraft:wooden_shovel"), new ItemKey("minecraft:iron_axe")))) {
            assertFalse(VillagerCraftingRules.orderable(new VillagerWish(VillagerWishKind.WANT,
                VillagerWishPurpose.TOOL, accepted, 1, 0, "other optional tool"), false, false));
        }
        assertFalse(VillagerCraftingRules.orderable(new VillagerWish(VillagerWishKind.WANT,
            VillagerWishPurpose.WEAPON, VillagerDirtPit.SHOVELS, 1, 0, "wrong purpose"), false, true));
    }

    @Test
    void aStandInBakesOnlyWhereNoBakerLivesAndTheHoeStandInMakesNothingElse() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView weaver = VillagerResidentViews.view(world, 10, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView baker = VillagerResidentViews.view(world, 12, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final java.util.Set<ai.epic.core.api.actor.ActorId> standIns = java.util.Set.of(weaver.actorId());
        assertTrue(VillagerCraftingRules.bakesAsFarmer(weaver, VillagerResidentViews.capture(1L, weaver), standIns), "no baker lives there");
        assertFalse(VillagerCraftingRules.bakesAsFarmer(weaver, VillagerResidentViews.capture(1L, weaver, baker), standIns), "a baker does");
        assertFalse(VillagerCraftingRules.bakesAsFarmer(weaver, VillagerResidentViews.capture(1L, weaver), java.util.Set.of()), "no stand-in");
        assertFalse(VillagerCraftingRules.hoeOnly(baker, VillagerResidentViews.capture(1L, weaver, baker), java.util.Set.of(), actorId -> true),
            "a crafter is never only the hoe's stand-in");
    }
}
