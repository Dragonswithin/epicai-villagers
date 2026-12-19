package ai.epic.villagers.farm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerFarmPlotStore}: plots keyed by a village key with colons survive a
 * save and a load in order, a save touches only its village, an empty database reads as none, and a
 * row of an unknown size fails the load. A built plot to frame again is kept once until it is forgotten.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerFarmPlotStoreTest {
    @Test
    void savesAndLoadsPlotsUnchanged(final VillagerDatabase database) throws Exception {
        final VillagerFarmPlotStore store = new VillagerFarmPlotStore(database);
        assertTrue(store.load().isEmpty());
        final String key = "20469983-50c6-46f0-9d4e-ef03d37d64e5:-315:64:-2452";
        final List<VillagerFarmPlotStore.Plot> plots = List.of(
            new VillagerFarmPlotStore.Plot(new VillagerFarmSites.Site(-340, -2480, 63, VillagerFarmLayout.Size.SMALL),
                "minecraft:wheat", true),
            new VillagerFarmPlotStore.Plot(new VillagerFarmSites.Site(-290, -2420, 65, VillagerFarmLayout.Size.LARGE),
                "minecraft:beetroots", false)
        );

        store.save(key, plots);
        store.save("other", plots.subList(0, 1));
        store.save("other", List.of());

        assertEquals(Map.of(key, plots), store.load());
    }

    @Test
    void keepsWhatAVillageKnowsOfItsPlaceAtWater(final VillagerDatabase database) throws Exception {
        final VillagerFarmPlotStore store = new VillagerFarmPlotStore(database);
        assertTrue(store.loadWaterNotes().isEmpty());
        final VillagerFarmPlotStore.WaterNote place = VillagerFarmPlotStore.WaterNote.place(
            new VillagerFarmSites.Site(-2772, -873, 62, VillagerFarmLayout.Size.INLET_NORTH), 36);
        store.saveWaterNote("a", VillagerFarmPlotStore.WaterNote.waiting(48_000L));
        store.saveWaterNote("a", place);
        store.saveWaterNote("b", VillagerFarmPlotStore.WaterNote.none());
        store.saveWaterNote("c", VillagerFarmPlotStore.WaterNote.waiting(72_000L));
        store.saveWaterNote("d", place);
        store.forgetWaterNote("d");

        assertEquals(Map.of("a", place, "b", VillagerFarmPlotStore.WaterNote.none(), "c", VillagerFarmPlotStore.WaterNote.waiting(72_000L)),
            store.loadWaterNotes());
    }

    @Test
    void keepsTheBuiltPlotsToFrameAgainUntilEachIsForgotten(final VillagerDatabase database) throws Exception {
        final VillagerFarmPlotStore store = new VillagerFarmPlotStore(database);
        assertTrue(store.loadReframes().isEmpty());
        store.saveReframe("village-a|40,0");
        store.saveReframe("village-a|40,0");
        store.saveReframe("village-a|60,0");
        store.forgetReframe("village-a|60,0");
        store.forgetReframe("village-b|1,1");
        assertEquals(java.util.Set.of("village-a|40,0"), store.loadReframes());
    }

    @Test
    void refusesARowItCannotRead(final VillagerDatabase database) throws Exception {
        database.write(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO farm_plots VALUES ('a', 0, 0, 64, 'HUGE', 'minecraft:wheat', 0)");
            }
        });

        assertThrows(IOException.class, () -> new VillagerFarmPlotStore(database).load());
    }
}
