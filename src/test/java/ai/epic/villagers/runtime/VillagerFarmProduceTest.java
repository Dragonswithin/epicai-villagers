package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerFarmProduce}: seed choice and the surplus a farmer stores. */
final class VillagerFarmProduceTest {
    private static final ItemKey WHEAT = new ItemKey("minecraft:wheat");
    private static final ItemKey SEEDS = new ItemKey("minecraft:wheat_seeds");
    private static final ItemKey CARROT = new ItemKey("minecraft:carrot");

    @Test
    void replantsTheCropTheCellBoreThenTheSeedCarriedMost() {
        assertEquals(CARROT, VillagerFarmProduce.chooseSeed(VillagerCropKind.CARROTS, Map.of(CARROT, 1, SEEDS, 9)).orElseThrow());
        assertEquals(SEEDS, VillagerFarmProduce.chooseSeed(VillagerCropKind.POTATOES, Map.of(CARROT, 1, SEEDS, 9)).orElseThrow());
        assertTrue(VillagerFarmProduce.chooseSeed(null, Map.of(WHEAT, 20)).isEmpty());
    }

    @Test
    void storesEverythingAboveTheSeedReserveOnceItIsWorthTheWalk() {
        final Map<ItemKey, Integer> surplus = VillagerFarmProduce.surplus(Map.of(WHEAT, 30, SEEDS, 40, CARROT, 20));

        assertEquals(Map.of(WHEAT, 30 - VillagerFarmProduce.WHEAT_RESERVE, SEEDS, 40 - VillagerFarmProduce.SEED_RESERVE), surplus);
        assertTrue(VillagerFarmProduce.worthStoring(surplus));
        assertFalse(VillagerFarmProduce.worthStoring(VillagerFarmProduce.surplus(Map.of(WHEAT, 15, SEEDS, 32))));
        assertTrue(VillagerFarmProduce.worthStoring(VillagerFarmProduce.surplus(Map.of(WHEAT, 16 + VillagerFarmProduce.WHEAT_RESERVE))));
    }
}
