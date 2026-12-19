package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.economy.VillagerStorageCaps;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerStorehouseStock}: a group is accepted until its stock across the
 * village's chests reaches the cap, then not until it falls to three quarters; room is what the cap
 * leaves; and readings are kept for {@link VillagerStorehouseStock#REFRESH_TICKS}.
 */
final class VillagerStorehouseStockTest {
    private static final ItemKey COBBLE = new ItemKey("minecraft:cobblestone");

    @Test
    void aVillageWithAChestNotLoadedIsNotShortAndKeepsItsLastWholeCount() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
        );
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 1, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 3, 64, 0)
        ), 0L);
        final boolean[] farLoaded = {true};
        final VillagerStorehouseStock stock = new VillagerStorehouseStock(catalog, new VillagerStorehouse.ContentsReader() {
            @Override
            public Map<ItemKey, Integer> contents(final org.bukkit.World chestWorld, final int x, final int y, final int z) {
                return x == 1 ? Map.of(COBBLE, 10) : farLoaded[0] ? Map.of(COBBLE, 95) : Map.of();
            }

            @Override
            public boolean loaded(final org.bukkit.World chestWorld, final int x, final int y, final int z) {
                return x == 1 || farLoaded[0];
            }
        }, VillagerStorageCaps.DEFAULTS.with(Map.of("stone", 100), Optional.empty()), Logger.getLogger("test"));

        assertFalse(stock.accepts("village-a", world.world(), COBBLE, 0L), "105 stone are over the cap");
        // Nobody stands near the full chest any more: the loaded one alone holds 10, which would read as short.
        farLoaded[0] = false;
        final long later = VillagerStorehouseStock.REFRESH_TICKS;
        assertFalse(stock.accepts("village-a", world.world(), COBBLE, later), "a chest not read is not an empty chest");
        assertEquals(0, stock.room("village-a", world.world(), COBBLE, later));
        assertFalse(stock.whole("village-a", world.world(), later));
        assertEquals(105, stock.held("village-a", world.world(), COBBLE, later), "the last whole count stays what is known");
    }

    @Test
    void pausesAtTheCapAndResumesAtThreeQuarters() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
        );
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 1, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 3, 64, 0)
        ), 0L);
        final Map<String, Map<ItemKey, Integer>> chests = new HashMap<>();
        chests.put("1", Map.of(COBBLE, 60));
        chests.put("3", Map.of(new ItemKey("minecraft:andesite"), 40));
        final VillagerStorehouseStock stock = new VillagerStorehouseStock(catalog,
            (chestWorld, x, y, z) -> chests.getOrDefault(String.valueOf(x), Map.of()),
            VillagerStorageCaps.DEFAULTS.with(Map.of("stone", 100), Optional.empty()), Logger.getLogger("test"));

        assertFalse(stock.accepts("village-a", world.world(), COBBLE, 0L), "60 + 40 stone reach the cap of 100");
        assertEquals(0, stock.room("village-a", world.world(), COBBLE, 0L));

        chests.put("1", Map.of(COBBLE, 40));
        assertFalse(stock.accepts("village-a", world.world(), COBBLE, 1L), "the reading is kept");
        assertFalse(stock.accepts("village-a", world.world(), COBBLE, VillagerStorehouseStock.REFRESH_TICKS), "80 is above 3/4");
        chests.put("1", Map.of(COBBLE, 35));
        assertTrue(stock.accepts("village-a", world.world(), COBBLE, 2 * VillagerStorehouseStock.REFRESH_TICKS));
        assertEquals(25, stock.room("village-a", world.world(), COBBLE, 2 * VillagerStorehouseStock.REFRESH_TICKS));
    }
}
