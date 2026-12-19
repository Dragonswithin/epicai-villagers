package ai.epic.villagers.role;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerWorkTool}: which carried items serve as each tool, and the one a resident asks for. */
final class VillagerWorkToolTest {
    @Test
    void matchesTheToolFamilyAndPrefersTheStoneOne() {
        assertTrue(VillagerWorkTool.AXE.matches(new ItemKey("minecraft:stone_axe")));
        assertFalse(VillagerWorkTool.AXE.matches(new ItemKey("minecraft:stone_pickaxe")));
        assertTrue(VillagerWorkTool.PICKAXE.matches(new ItemKey("minecraft:iron_pickaxe")));
        assertFalse(VillagerWorkTool.AXE.matches(new ItemKey("othermod:bronze_axe")));
        assertTrue(VillagerWorkTool.HOE.matches(new ItemKey("minecraft:netherite_hoe")));
        assertTrue(VillagerWorkTool.SHEARS.matches(new ItemKey("minecraft:shears")));
        assertFalse(VillagerWorkTool.SHEARS.matches(null));
        assertEquals(new ItemKey("minecraft:stone_hoe"), VillagerWorkTool.HOE.preferred());
    }
}
