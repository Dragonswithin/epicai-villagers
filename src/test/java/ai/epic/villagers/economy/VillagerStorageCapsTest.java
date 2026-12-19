package ai.epic.villagers.economy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.plan.VillagerGroundBlocks;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerStorageCaps}: items count in their groups, an item no group names
 * takes the default, overrides by group or item key replace the starting caps, and a negative cap is
 * refused. Repeated queries of one grouped shelf retain its original quantities and single-item cap semantics.
 */
final class VillagerStorageCapsTest {
    @Test
    void groupedShelfMatchesIndividualSurplusAndRetainsTheObservedQuantities() {
        final var caps = VillagerStorageCaps.DEFAULTS.with(Map.of("stone", 73, "sand", 42, "food", 17,
            "dirt", 5, "minecraft:quartz", 3), Optional.of(9));
        final var held = new HashMap<ItemKey,Integer>();
        for (int i = 0; i < VillagerGroundBlocks.FILL_BLOCKS.size(); i++) {
            held.put(new ItemKey(VillagerGroundBlocks.FILL_BLOCKS.get(i)), 4 * i);
        }
        for (String key : java.util.List.of("dirt", "coarse_dirt", "rooted_dirt", "bread", "baked_potato",
            "oak_planks", "spruce_planks", "oak_log", "birch_log", "coal", "charcoal", "quartz", "iron_pickaxe")) {
            held.put(new ItemKey("minecraft:" + key), 12);
        }
        final var original = Map.copyOf(held);
        final var indexed = caps.surplusIn(held);
        held.clear();
        for (var item : original.keySet()) {
            assertEquals(caps.over(original, item), indexed.applyAsInt(item), item.value());
        }
        assertEquals(0, indexed.applyAsInt(new ItemKey("minecraft:dark_oak_planks")));
        assertEquals(0, caps.surplusIn(held).applyAsInt(new ItemKey("minecraft:sand")));
    }

    @Test
    void groupsItemsAndAppliesOverrides() {
        final VillagerStorageCaps caps = VillagerStorageCaps.DEFAULTS;
        assertEquals(VillagerStorageCaps.STONE, VillagerStorageCaps.group(new ItemKey("minecraft:cobbled_deepslate")));
        assertEquals(VillagerStorageCaps.FOOD, VillagerStorageCaps.group(new ItemKey("minecraft:bread")));
        assertEquals(VillagerStorageCaps.LOGS, VillagerStorageCaps.group(new ItemKey("minecraft:birch_log")));
        assertEquals("minecraft:raw_iron", VillagerStorageCaps.group(new ItemKey("minecraft:raw_iron")));
        assertEquals(1_024, caps.cap(new ItemKey("minecraft:cobblestone")));
        assertEquals(128, caps.cap(new ItemKey("minecraft:raw_iron")));
        assertEquals(64, caps.cap(new ItemKey("minecraft:wheat_seeds")));

        final VillagerStorageCaps changed = caps.with(Map.of("stone", 200, "minecraft:wheat_seeds", 10), Optional.of(32));
        assertEquals(200, changed.cap(new ItemKey("minecraft:andesite")));
        assertEquals(10, changed.cap(new ItemKey("minecraft:wheat_seeds")));
        assertEquals(32, changed.cap(new ItemKey("minecraft:string")));
        assertThrows(IllegalArgumentException.class, () -> caps.with(Map.of("dirt", -1), Optional.empty()));
    }
}
