package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerPlotFrames}' stored waits: a village's wait for a frame block it holds nowhere outlasts a
 * stop and is read by a new owner over the same database, so a restart sends no farmer out to learn it again; a wait
 * forgotten in the store is gone at the next start. A stored origin survives plot rotation and legacy village-wide waits never claim a sibling.
 * A plain frame is given only where the village holds a whole frame's worth of one block, chests and pockets together,
 * and the count the host answers with is of the exact item in the chests read now, so another log species neither ends
 * a wait for oak logs nor keeps it alive.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerPlotFramesTest {
    @Test
    void aFrameWaitOutlastsARestartUntilItIsForgotten(final VillagerDatabase database) throws Exception {
        // villagers-scout, 2026-11-14: Sandwall's starving farmer walked 112 blocks to its plot after the 03:30 restart.
        final VillagerFarmPlotStore store = new VillagerFarmPlotStore(database);
        final VillagerPlotFrames frames = this.frames(store);
        assertFalse(frames.waiting("sandwall"));
        frames.lacked("sandwall", new VillagerFarmSites.Site(20, 40, 64, VillagerFarmLayout.Size.SMALL), new ItemKey("minecraft:sandstone"));
        assertTrue(frames.waiting("sandwall"));
        frames.stop();
        assertFalse(frames.waiting("sandwall"), "a stop forgets the wait in memory");

        final VillagerPlotFrames again = this.frames(store);
        assertTrue(again.waiting("sandwall"), "and the next start reads it back");
        assertTrue(again.frameWait("sandwall").orElseThrow().contains("minecraft:sandstone"));
        assertEquals(Map.of("sandwall", "minecraft:sandstone"), store.loadFrameWaits());

        store.forgetFrameWait("sandwall");
        assertFalse(this.frames(store).waiting("sandwall"));
    }

    @Test
    void restartedFrameDecisionKeepsItsOriginalPlotAndLegacyWaitCannotReframeASibling(final VillagerDatabase database)
        throws Exception {
        final var store = new VillagerFarmPlotStore(database);
        final String key = "stonefield";
        final var original = new VillagerFarmPlotStore.Plot(
            new VillagerFarmSites.Site(858, 570, 69, VillagerFarmLayout.Size.SMALL), "minecraft:wheat", false);
        final var sibling = new VillagerFarmPlotStore.Plot(
            new VillagerFarmSites.Site(829, 622, 69, VillagerFarmLayout.Size.LARGE), "minecraft:wheat", false);
        final var plots = List.of(sibling, original);
        final var village = new VillagerResidentCapture.Village(key, null, null, List.of());
        final var capture = new VillagerResidentCapture(List.of(), true, 20);
        final String siblingKey = VillagerFarmBuilding.siteKey(key, sibling.site());
        final String originalKey = VillagerFarmBuilding.siteKey(key, original.site());
        store.saveFrame(siblingKey, "minecraft:coarse_dirt");
        this.frames(store).lacked(key, original.site(), new ItemKey("minecraft:oak_log"));
        final var restarted = this.frames(store);
        restarted.frameStock((ignored, item) -> item.value().equals("minecraft:dirt"));
        assertFalse(restarted.waitsOn(key, village, capture, plots));
        final var expected = Map.of(siblingKey, "minecraft:coarse_dirt", originalKey, "minecraft:dirt");
        assertEquals(expected, store.loadFrames());
        assertTrue(store.loadFrameWaitRecords().isEmpty());

        store.saveFrameWait(key, "minecraft:oak_log");
        final var legacy = this.frames(store);
        legacy.frameStock((ignored, item) -> false);
        assertTrue(legacy.waitsOn(key, village, capture, plots), "legacy shortage still holds while no supply is observed");
        legacy.frameStock((ignored, item) -> item.value().equals("minecraft:sand"));
        assertFalse(legacy.waitsOn(key, village, capture, plots));
        assertEquals(expected, store.loadFrames(), "an unscoped wait cannot change either assigned frame");
    }

    @Test
    void upgradingExistingFrameWaitsKeepsTheirMaterialAndLeavesTheirOriginUnknown(@TempDir final Path directory) throws Exception {
        final Path file = directory.resolve("villagers.db");
        try (var old = VillagerDatabase.open(file)) {
            old.write(connection -> {
                try (var statement = connection.createStatement()) {
                    statement.execute("DROP TABLE farm_frame_waits");
                    statement.execute("CREATE TABLE farm_frame_waits(village_key TEXT PRIMARY KEY, frame TEXT NOT NULL)");
                    statement.execute("INSERT INTO farm_frame_waits VALUES ('village-a', 'minecraft:oak_log')");
                }
            });
        }
        try (var upgraded = VillagerDatabase.open(file)) {
            final var store = new VillagerFarmPlotStore(upgraded);
            assertEquals(Map.of("village-a", new VillagerFarmPlotStore.FrameWait("minecraft:oak_log", null, null)),
                store.loadFrameWaitRecords());
            store.saveFrameWait("village-b", new VillagerFarmPlotStore.FrameWait("minecraft:sandstone", -10, 40));
        }
        try (var reopened = VillagerDatabase.open(file)) {
            assertEquals(Map.of("village-a", new VillagerFarmPlotStore.FrameWait("minecraft:oak_log", null, null),
                "village-b", new VillagerFarmPlotStore.FrameWait("minecraft:sandstone", -10, 40)),
                new VillagerFarmPlotStore(reopened).loadFrameWaitRecords());
        }
    }

    @Test
    void aPlainFrameIsGivenOnlyWhereTheVillageHoldsAWholeFramesWorthOfIt(final VillagerDatabase database) throws Exception {
        final var store = new VillagerFarmPlotStore(database);
        final var world = new ai.epic.villagers.VillagerWorldFixture();
        final var carrier = VillagerResidentViews.view(world, 4, "farmer", ai.epic.villagers.api.VillagerScheduleKind.STANDARD,
            ai.epic.villagers.api.VillagerDailyPhase.ACTIVE, false);
        final String key = carrier.villageKey();
        // A small plot's frame is its 32 edge blocks.
        final var plot = new VillagerFarmPlotStore.Plot(
            new VillagerFarmSites.Site(858, 570, 69, VillagerFarmLayout.Size.SMALL), "minecraft:wheat", false);
        final var village = new VillagerResidentCapture.Village(key, null, null, List.of());
        final var capture = new VillagerResidentCapture(List.of(carrier), true, 20);
        final Map<String, Integer> chests = new java.util.HashMap<>();
        final Map<ItemKey, Integer> pocket = new java.util.HashMap<>();
        final var frames = new VillagerPlotFrames(store, ignored -> "minecraft:plains",
            actorId -> actorId.equals(carrier.actorId()) ? pocket : Map.of(), Logger.getLogger("test"));
        frames.frameCounts((ignored, item) -> chests.getOrDefault(item.value(), 0));
        frames.lacked(key, plot.site(), new ItemKey("minecraft:oak_log"));

        chests.put("minecraft:dirt", 30);
        chests.put("minecraft:cobblestone", 31);
        assertTrue(frames.waitsOn(key, village, capture, List.of(plot)), "no plain block in a frame's worth: it would only wait again");
        assertTrue(store.loadFrames().isEmpty());

        pocket.put(new ItemKey("minecraft:cobblestone"), 1);
        assertFalse(frames.waitsOn(key, village, capture, List.of(plot)), "31 in the chests and one in a pocket frame it");
        assertEquals(Map.of(VillagerFarmBuilding.siteKey(key, plot.site()), "minecraft:cobblestone"), store.loadFrames(),
            "the first plain block held in a frame's worth; the 30 dirt are passed over");
        assertTrue(store.loadFrameWaitRecords().isEmpty());

        // One of the very block it waited for ends a wait with no plain frame given: the job goes on with it.
        frames.lacked(key, plot.site(), new ItemKey("minecraft:spruce_log"));
        chests.clear();
        pocket.clear();
        chests.put("minecraft:spruce_log", 1);
        assertFalse(frames.waitsOn(key, village, capture, List.of(plot)));
        assertFalse(frames.waiting(key));
    }

    @Test
    void anotherLogSpeciesInTheChestsNeitherEndsNorKeepsAWaitForOakLogs(final VillagerDatabase database) throws Exception {
        // Live 2026-11-29 on the test server: Stonefield's plots waited two hours for oak logs. Its chests held acacia logs; the host
        // answered with the stock of the whole log group, and "may hold" while a chest was unread, so each wait ended as held
        // and was learned again after another ten minutes.
        final var world = new ai.epic.villagers.VillagerWorldFixture();
        final String key = "stonefield";
        final var catalog = new VillagerVillageFeatureCatalog((kind, observed, x, y, z) -> new org.bukkit.Location(observed, x + 0.5D, y, z + 0.5D));
        catalog.observe(key, world.world(), List.of(
            new VillagerFeatureSighting(ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, world.worldId(), 1, 64, 0),
            new VillagerFeatureSighting(ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, world.worldId(), 3, 64, 0)), 0L);
        final ItemKey oak = new ItemKey("minecraft:oak_log");
        final ItemKey acacia = new ItemKey("minecraft:acacia_log");
        final boolean[] farLoaded = {true};
        final var reader = new VillagerStorehouse.ContentsReader() {
            @Override
            public Map<ItemKey, Integer> contents(final org.bukkit.World chestWorld, final int x, final int y, final int z) {
                return x == 1 ? Map.of(acacia, 40) : Map.of();
            }

            @Override
            public boolean loaded(final org.bukkit.World chestWorld, final int x, final int y, final int z) {
                return x == 1 || farLoaded[0];
            }
        };
        final var stock = new VillagerStorehouseStock(catalog, reader, ai.epic.villagers.economy.VillagerStorageCaps.DEFAULTS, Logger.getLogger("test"));
        assertEquals(40, stock.held(key, world.world(), oak, 0L), "the stock counts the whole log group");
        farLoaded[0] = false;
        assertFalse(stock.whole(key, world.world(), VillagerStorehouseStock.REFRESH_TICKS), "and with one chest not read it said \"may hold\"");

        final var village = new VillagerResidentCapture.Village(key, world.world(), null, List.of());
        final var counts = VillagerRuntimeHost.frameCounts(new VillagerChestReads(catalog, reader, id -> world.world(), Logger.getLogger("test")));
        assertEquals(0, counts.applyAsInt(village, oak), "the host answers with the exact item in the chests read now");
        assertEquals(40, counts.applyAsInt(village, acacia));

        final var store = new VillagerFarmPlotStore(database);
        final var plot = new VillagerFarmPlotStore.Plot(
            new VillagerFarmSites.Site(815, 632, 69, VillagerFarmLayout.Size.SMALL), "minecraft:wheat", false);
        final var frames = new VillagerPlotFrames(store, ignored -> "minecraft:plains", actorId -> Map.of(), Logger.getLogger("test"));
        frames.frameCounts(counts);
        frames.lacked(key, plot.site(), oak);
        assertFalse(frames.waitsOn(key, village, new VillagerResidentCapture(List.of(), true, 20), List.of(plot)));
        assertEquals(Map.of(VillagerFarmBuilding.siteKey(key, plot.site()), "minecraft:acacia_log"), store.loadFrames(),
            "framed with the logs it holds instead of waiting on for oak");
    }

    private VillagerPlotFrames frames(final VillagerFarmPlotStore store) {
        return new VillagerPlotFrames(store, village -> "minecraft:desert", actorId -> Map.of(), Logger.getLogger("test"));
    }
}
