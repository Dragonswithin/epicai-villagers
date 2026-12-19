package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.*;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

final class VillagerBedBlocksTest {
    @Test
    void onlySixteenColouredBedsArePermanentPopulationHomes() {
        final var permanent=java.util.Arrays.stream(Material.values()).filter(VillagerBedBlocks::isBed).toList();
        assertEquals(16,permanent.size());
        assertTrue(VillagerBedBlocks.isBed(Material.WHITE_BED));
        assertTrue(VillagerBedBlocks.isBedKey("minecraft:red_bed"));
        assertFalse(VillagerBedBlocks.isBedKey("minecraft:straw_bed"));
        assertFalse(VillagerBedBlocks.isBed(Material.matchMaterial("STRAW_BED")));
        assertFalse(VillagerBedBlocks.isBedKey("minecraft:invented_bed"));
        assertFalse(VillagerBedBlocks.isBed(null));
    }
}
