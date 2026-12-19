package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerPlaceRule}: which blocks and how many, the line the cells make, and each cell in air on solid
 * ground, inside the band and range, kept clear of nothing and beside no door.
 */
final class VillagerPlaceRuleTest {
    private static final ItemKey PLANKS = new ItemKey("minecraft:oak_planks");
    private static final ItemKey TORCH = new ItemKey("minecraft:torch");
    private static final BiPredicate<Integer, Integer> NOTHING = (x, z) -> false;
    private final Map<String, String> blocks = new HashMap<>();
    private final VillagerPlaceRule.KeyAt keys = (x, y, z) -> Optional.of(this.blocks.getOrDefault(x + "," + y + "," + z,
        y <= 63 ? "minecraft:grass_block" : "minecraft:air"));

    @Test
    void plainBlocksUpToEightAndOneLightAndNothingElse() {
        assertEquals(8, VillagerPlaceRule.most(PLANKS));
        assertEquals(8, VillagerPlaceRule.most(new ItemKey("minecraft:spruce_fence")));
        assertEquals(1, VillagerPlaceRule.most(TORCH));
        assertEquals(0, VillagerPlaceRule.most(new ItemKey("minecraft:tnt")));
        assertEquals(0, VillagerPlaceRule.most(new ItemKey("minecraft:chest")));
        assertEquals(0, VillagerPlaceRule.most(new ItemKey("minecraft:oak_door")));
        assertEquals(VillagerPlaceRule.NOT_PLACEABLE, this.code(TORCH, 2, NOTHING));
    }

    @Test
    void aShortLineOnTheGroundTheWayThePlayerFaced() {
        assertEquals(List.of("20,64,0", "21,64,0", "22,64,0"), VillagerPlaceRule.cells(this.looked(), 3).stream()
            .map(cell -> cell[0] + "," + cell[1] + "," + cell[2]).toList());
        assertTrue(VillagerPlaceRule.judge(PLANKS, 3, Optional.of(this.looked()), this.keys, 8.0D, 64.0D, 0.0D, NOTHING).isEmpty());
        this.blocks.put("21,64,0", "minecraft:stone");
        assertEquals(VillagerPlantRule.PLACE_UNSUITABLE, this.code(PLANKS, 3, NOTHING), "nothing solid is replaced");
        // Minds, as director, 2026-11-15: grass and a snow layer give way as they do to a player's block; a crop does not.
        this.blocks.put("21,64,0", "minecraft:short_grass");
        this.blocks.put("22,64,0", "minecraft:snow");
        assertTrue(VillagerPlaceRule.judge(PLANKS, 3, Optional.of(this.looked()), this.keys, 8.0D, 64.0D, 0.0D, NOTHING).isEmpty(),
            "short grass and a snow layer are replaced");
        this.blocks.put("22,64,0", "minecraft:wheat");
        final VillagerRequestPolicy.Refusal crop = VillagerPlaceRule.judge(PLANKS, 3, Optional.of(this.looked()), this.keys, 8.0D, 64.0D, 0.0D,
            NOTHING).orElseThrow();
        assertEquals(VillagerPlantRule.PLACE_UNSUITABLE, crop.code());
        assertTrue(crop.message().contains("minecraft:wheat") && crop.message().contains("never a crop"), crop.message());
        this.blocks.put("22,64,0", "minecraft:vine");
        assertEquals(VillagerPlantRule.PLACE_UNSUITABLE, this.code(PLANKS, 3, NOTHING), "a vine may be a player's decoration");
        this.blocks.remove("21,64,0");
        this.blocks.remove("22,64,0");
        this.blocks.put("22,63,0", "minecraft:water");
        assertEquals(VillagerPlantRule.PLACE_UNSUITABLE, this.code(PLANKS, 3, NOTHING), "never on water");
        this.blocks.remove("22,63,0");
        this.blocks.put("21,63,0", "minecraft:dirt_path");
        assertEquals(VillagerPlantRule.PLACE_UNSUITABLE, this.code(PLANKS, 3, NOTHING), "never on a path");
        this.blocks.put("21,63,0", "minecraft:farmland");
        assertEquals(VillagerPlantRule.PLACE_UNSUITABLE, this.code(PLANKS, 3, NOTHING), "never on a field");
        this.blocks.remove("21,63,0");
        this.blocks.put("22,64,1", "minecraft:oak_door");
        assertEquals(VillagerPlaceRule.BESIDE_DOOR, this.code(PLANKS, 3, NOTHING));
        this.blocks.remove("22,64,1");
        assertEquals(VillagerPlantRule.PLACE_KEPT_CLEAR, this.code(PLANKS, 3, (x, z) -> x == 21));
        assertEquals(VillagerPlantRule.NO_PLACE, VillagerPlaceRule.judge(PLANKS, 1, Optional.empty(), this.keys, 8.0D, 64.0D, 0.0D, NOTHING)
            .orElseThrow().code());
        assertEquals(VillagerPlantRule.PLACE_OUT_OF_REACH, VillagerPlaceRule.judge(PLANKS, 1, Optional.of(new VillagerPlaceRule.Looked(200, 63, 0,
            1, 0)), this.keys, 8.0D, 64.0D, 0.0D, NOTHING).orElseThrow().code());
    }

    private VillagerPlaceRule.Looked looked() {
        return new VillagerPlaceRule.Looked(20, 63, 0, 1, 0);
    }

    private String code(final ItemKey item, final int count, final BiPredicate<Integer, Integer> keptClear) {
        return VillagerPlaceRule.judge(item, count, Optional.of(this.looked()), this.keys, 8.0D, 64.0D, 0.0D, keptClear).orElseThrow().code();
    }
}
