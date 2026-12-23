package ai.epic.villagers.role;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerNeedsPolicy}: an empty-handed guard needs food and a sword and
 * wants a shield, a ranged weapon, arrows and armour, the stone sword preferred; a carried sword
 * and enough food leave only wants; farmers, miners, shepherds and foresters need their
 * tool, and a weaver, which keeps sheep to shear them, needs shears as a shepherd does and keeps one pair;
 * a resident with plenty of food and its stone tool wishes for nothing; and a
 * wooden hoe or sword leaves a want for the stone one, an axe's want reading like the rest.
 * The door wish prefers planks, then logs, and dirt last. Of a tool family a role keeps, the best tier is kept
 * and the lesser spared. What fills a wish is named by its kind where any of a kind will do.
 */
final class VillagerNeedsPolicyTest {
    @Test
    void anEmptyHandedGuardNeedsFoodAndASwordAndWantsTheRest() {
        final List<VillagerWish> wishes = VillagerNeedsPolicy.wishes("guard", Map.of());

        assertEquals(VillagerWishPurpose.FOOD, wishes.get(0).purpose());
        assertEquals(VillagerWishKind.NEED, wishes.get(0).kind());
        assertEquals(VillagerNeedsPolicy.FOOD_NEEDED, wishes.get(0).missing());
        assertEquals(VillagerWishPurpose.WEAPON, wishes.get(1).purpose());
        assertEquals(VillagerWishKind.NEED, wishes.get(1).kind());
        assertEquals(new ItemKey("minecraft:stone_sword"), wishes.get(1).preferred());
        assertEquals(2, wishes.stream().filter(wish -> wish.kind() == VillagerWishKind.NEED).count());
        assertEquals(4, wishes.stream().filter(wish -> wish.purpose() == VillagerWishPurpose.ARMOR).count());
        assertTrue(wishes.stream().filter(wish -> wish.purpose() == VillagerWishPurpose.ARMOR)
            .allMatch(wish -> wish.accepted().stream().anyMatch(item -> item.value().startsWith("minecraft:copper_"))));
        assertTrue(wishes.stream().anyMatch(wish -> wish.purpose() == VillagerWishPurpose.AMMUNITION
            && wish.wanted() == VillagerNeedsPolicy.ARROWS_WANTED));

        final List<VillagerWish> armed = VillagerNeedsPolicy.wishes("guard", Map.of(
            new ItemKey("minecraft:iron_sword"), 1, new ItemKey("minecraft:bread"), 6
        ));
        assertTrue(armed.stream().allMatch(wish -> wish.kind() == VillagerWishKind.WANT));
        assertEquals(6, armed.getFirst().held());
    }

    @Test
    void workersWishForTheirToolAndAFedWorkerWithItWishesForNothing() {
        assertEquals(new ItemKey("minecraft:stone_hoe"), tool("farmer").preferred());
        assertEquals(VillagerWishKind.NEED, tool("farmer").kind());
        assertEquals(new ItemKey("minecraft:stone_pickaxe"), tool("miner").preferred());
        assertEquals(new ItemKey("minecraft:shears"), tool("shepherd").preferred());
        assertEquals(VillagerWishKind.NEED, tool("forester").kind(), "a crafter makes a forester's axe");
        assertTrue(VillagerNeedsPolicy.wishes("farmer", Map.of(
            new ItemKey("minecraft:stone_hoe"), 1, new ItemKey("minecraft:baked_potato"), VillagerNeedsPolicy.FOOD_WANTED,
            new ItemKey("minecraft:wheat_seeds"), VillagerNeedsPolicy.SEEDS_NEEDED,
            new ItemKey("minecraft:dirt"), VillagerNeedsPolicy.BARRICADE_BLOCKS_WANTED
        )).isEmpty());
        assertTrue(VillagerNeedsPolicy.wishes("farmer", Map.of(
            new ItemKey("minecraft:stone_hoe"), 1, new ItemKey("minecraft:baked_potato"), VillagerNeedsPolicy.FOOD_WANTED,
            new ItemKey("minecraft:wheat_seeds"), VillagerNeedsPolicy.SEEDS_NEEDED
        )).stream().anyMatch(wish -> wish.kind() == VillagerWishKind.WANT && wish.accepted().equals(VillagerNeedsPolicy.BARRICADE_BLOCKS)),
            "a resident keeps two blocks to barricade the door");
        assertTrue(VillagerNeedsPolicy.wishes("farmer", Map.of(
            new ItemKey("minecraft:stone_hoe"), 1, new ItemKey("minecraft:baked_potato"), VillagerNeedsPolicy.FOOD_WANTED
        )).stream().anyMatch(wish -> wish.kind() == VillagerWishKind.NEED && wish.accepted().equals(VillagerNeedsPolicy.SEEDS)),
            "a farmer without seed needs some");
        final List<VillagerWish> wooden = VillagerNeedsPolicy.wishes("farmer", Map.of(
            new ItemKey("minecraft:wooden_hoe"), 1, new ItemKey("minecraft:baked_potato"), VillagerNeedsPolicy.FOOD_WANTED,
            new ItemKey("minecraft:wheat_seeds"), VillagerNeedsPolicy.SEEDS_NEEDED,
            new ItemKey("minecraft:dirt"), VillagerNeedsPolicy.BARRICADE_BLOCKS_WANTED
        ));
        assertEquals(List.of(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.TOOL,
            List.of(new ItemKey("minecraft:stone_hoe"), new ItemKey("minecraft:copper_hoe")), 1, 0, "a farmer wants a stone or copper hoe")), wooden,
            "a wooden hoe can be replaced by stone or copper");
        assertEquals("a guard wants a stone or copper sword", VillagerNeedsPolicy.wishes("guard", Map.of(
            new ItemKey("minecraft:wooden_sword"), 1)).stream()
            .filter(wish -> wish.accepted().equals(List.of(new ItemKey("minecraft:stone_sword"), new ItemKey("minecraft:copper_sword")))).findFirst().orElseThrow().reason());
        assertTrue(VillagerNeedsPolicy.wishes("baker", Map.of(new ItemKey("minecraft:bread"), 20,
            new ItemKey("minecraft:oak_planks"), VillagerNeedsPolicy.BARRICADE_BLOCKS_WANTED)).isEmpty());
    }

    @Test
    void aWeaverKeepsSheepToShearThemAndNeedsShearsAsAShepherdDoes() {
        // "Weavers shear too": "A weaver shears ready sheep near its village, as a shepherd does, with
        // shears it gets like any other tool". Live, neither village has a shepherd, the 17th role filled; both have a weaver.
        assertEquals(java.util.Optional.of(VillagerLivestockKind.SHEEP), VillagerLivestockKind.keptBy("weaver"));
        assertEquals(java.util.Optional.of(VillagerLivestockKind.SHEEP), VillagerLivestockKind.keptBy("shepherd"));
        assertTrue(VillagerLivestockKind.SHEEP.shorn());
        assertTrue(VillagerLivestockKind.shearsOnly(" Weaver "), "it breeds none");
        for (String keeper : List.of("shepherd", "rancher", "swineherd", "farmer")) {
            assertTrue(!VillagerLivestockKind.shearsOnly(keeper), keeper);
        }
        assertTrue(!VillagerLivestockKind.shearsOnly(null));

        final VillagerWish shears = tool("weaver");
        assertEquals(VillagerWishKind.NEED, shears.kind());
        assertEquals(List.of(new ItemKey("minecraft:shears")), shears.accepted());
        assertEquals("a weaver needs shears", shears.reason());
        assertEquals("a shepherd needs shears", tool("shepherd").reason());
        final Map<ItemKey, Integer> carried = Map.of(new ItemKey("minecraft:shears"), 1,
            new ItemKey("minecraft:bread"), VillagerNeedsPolicy.FOOD_WANTED, new ItemKey("minecraft:dirt"), VillagerNeedsPolicy.BARRICADE_BLOCKS_WANTED);
        assertTrue(VillagerNeedsPolicy.wishes("weaver", carried).isEmpty(), "with its shears it wishes for nothing");
        assertEquals(0, VillagerNeedsPolicy.spare("weaver", carried, new ItemKey("minecraft:shears")), "its one pair is not spare");
        assertTrue(VillagerNeedsPolicy.wishes("rancher", Map.of(new ItemKey("minecraft:bread"), VillagerNeedsPolicy.FOOD_WANTED)).stream()
            .noneMatch(wish -> wish.purpose() == VillagerWishPurpose.TOOL), "a keeper of animals nobody shears needs none");
    }

    private static VillagerWish tool(final String role) {
        return VillagerNeedsPolicy.wishes(role, Map.of(new ItemKey("minecraft:bread"), VillagerNeedsPolicy.FOOD_WANTED))
            .stream().filter(wish -> wish.purpose() == VillagerWishPurpose.TOOL).findFirst().orElseThrow();
    }

    @Test
    void ofAToolFamilyTheBestTierIsKeptAndTheLesserIsSpare() {
        // Live 2026-11-29 on the test server: every tool of a family was equally spare, and Stonefield's only miner paid a
        // neighbour with his stone pickaxe while he also carried a wooden one.
        final ItemKey stone = new ItemKey("minecraft:stone_pickaxe");
        final ItemKey wooden = new ItemKey("minecraft:wooden_pickaxe");
        final ItemKey iron = new ItemKey("minecraft:iron_pickaxe");
        final Map<ItemKey, Integer> two = Map.of(stone, 1, wooden, 1);
        assertEquals(0, VillagerNeedsPolicy.spare("miner", two, stone), "the better pickaxe is the one kept");
        assertEquals(1, VillagerNeedsPolicy.spare("miner", two, wooden), "the lesser is the one to spare");
        final Map<ItemKey, Integer> three = Map.of(stone, 1, wooden, 1, iron, 1);
        assertEquals(0, VillagerNeedsPolicy.spare("miner", three, iron));
        assertEquals(1, VillagerNeedsPolicy.spare("miner", three, stone));
        assertEquals(1, VillagerNeedsPolicy.spare("miner", three, wooden));
        assertEquals(1, VillagerNeedsPolicy.spare("miner", Map.of(wooden, 2), wooden), "of two alike one is spare");
        assertEquals(0, VillagerNeedsPolicy.spare("miner", Map.of(wooden, 1), wooden), "its only pickaxe is kept, whatever its tier");
        assertEquals(0, VillagerNeedsPolicy.spare("farmer", Map.of(new ItemKey("minecraft:copper_hoe"), 1,
            new ItemKey("minecraft:stone_hoe"), 1), new ItemKey("minecraft:copper_hoe")), "copper before stone, as for swords");
        assertEquals(1, VillagerNeedsPolicy.spare("baker", two, stone), "a role that wants no pickaxe spares every one");
        assertEquals(1, VillagerNeedsPolicy.spare("baker", two, wooden));
    }

    @Test
    void whatFillsAWishIsNamedByItsKindWhereAnyOfAKindWillDo() {
        assertEquals("any food", VillagerNeedsPolicy.filledBy(VillagerNeedsPolicy.wishes("guard", Map.of()).getFirst()));
        assertEquals("any hoe", VillagerNeedsPolicy.filledBy(tool("farmer")), "not the preferred stone one alone");
        assertEquals("minecraft:shears", VillagerNeedsPolicy.filledBy(tool("weaver")), "only one item will do");
    }

    @Test
    void aWoodenAxeLeavesAWantThatSaysWantsNotNeeds() {
        // " needs a " never matched "needs an axe", so the upgrade want kept the need's words.
        final List<VillagerWish> wooden = VillagerNeedsPolicy.wishes("forester", Map.of(
            new ItemKey("minecraft:wooden_axe"), 1, new ItemKey("minecraft:bread"), VillagerNeedsPolicy.FOOD_WANTED,
            new ItemKey("minecraft:dirt"), VillagerNeedsPolicy.BARRICADE_BLOCKS_WANTED));
        assertEquals(List.of(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.TOOL,
            List.of(new ItemKey("minecraft:stone_axe"), new ItemKey("minecraft:copper_axe")), 1, 0, "a forester wants a stone or copper axe")), wooden);
        assertEquals("a forester needs an axe", tool("forester").reason(), "the need itself reads as before");
    }

    @Test
    void aDoorIsShutWithWoodBeforeDirt() {
        final ai.epic.villagers.api.VillagerWish door = VillagerNeedsPolicy.wishes("weaver", java.util.Map.of()).stream()
            .filter(VillagerNeedsPolicy::doorBlocks).findFirst().orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals("minecraft:oak_planks", door.preferred().value());
        org.junit.jupiter.api.Assertions.assertEquals("minecraft:dirt", door.accepted().getLast().value(), "dirt still shuts a door, last");
        org.junit.jupiter.api.Assertions.assertTrue(door.accepted().indexOf(new ai.epic.core.api.inventory.ItemKey("minecraft:spruce_planks"))
            < door.accepted().indexOf(new ai.epic.core.api.inventory.ItemKey("minecraft:oak_log")), "planks before logs");
        org.junit.jupiter.api.Assertions.assertEquals(2, door.missing());
        org.junit.jupiter.api.Assertions.assertTrue(VillagerNeedsPolicy.wishes("guard", java.util.Map.of()).stream()
            .noneMatch(VillagerNeedsPolicy::doorBlocks));
    }
    @Test
    void everyProfessionKeepsOneRealNativeGuestBedAndCanSpareOnlyTheSurplus() {
        for (String profession : java.util.List.of("farmer", "forester", "guard", "carpenter", "baker", "trader")) {
            final ItemKey bed = new ItemKey("minecraft:straw_bed");
            assertEquals(0, VillagerNeedsPolicy.spare(profession, java.util.Map.of(bed, 1), bed));
            assertEquals(3, VillagerNeedsPolicy.spare(profession, java.util.Map.of(bed, 4), bed));
            assertEquals(0, VillagerNeedsPolicy.spare(profession, java.util.Map.of(), bed));
        }
    }

}
