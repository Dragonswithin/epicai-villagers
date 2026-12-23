package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerChestReads}: a village is whole only when every storage chest is loaded, a village
 * with no chest is whole, and the wait is said once a state and its end once; what a village's chests hold is summed
 * over them, and its first reachable chest gives its level. The native standpoint resolver distinguishes unloaded,
 * inaccessible and destroyed storage. A counting world separates native focus checks from route geometry. The report's
 * reads give the same stock and forget no chest, which only the villages' own reads may do.
 */
final class VillagerChestReadsTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
    );
    private boolean farLoaded = true;
    private final List<String> said = new ArrayList<>();

    private VillagerChestReads reads() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 1, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 40, 64, 0)
        ), 0L);
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(final LogRecord record) {
                VillagerChestReadsTest.this.said.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return new VillagerChestReads(this.catalog, new VillagerStorehouse.ContentsReader() {
            @Override
            public Map<ItemKey, Integer> contents(final World chestWorld, final int x, final int y, final int z) {
                return x == 1 ? Map.of(new ItemKey("minecraft:bread"), 3) : Map.of(new ItemKey("minecraft:bread"), 2, new ItemKey("minecraft:dirt"), 5);
            }

            @Override
            public boolean loaded(final World chestWorld, final int x, final int y, final int z) {
                return x == 1 || VillagerChestReadsTest.this.farLoaded;
            }
        }, id -> this.world.world(), logger);
    }

    @Test
    void physicalStockAcrossThreeVillagesReadsOnlyItsFociAndRoutesStillCheckTheGround() {
        final var storage = VillagerVillageFeatureKind.STORAGE;
        final var bread = new ItemKey("minecraft:bread");
        final var nativeWorld = this.world.world();
        final Map<Integer, Integer> heights = Map.of(4, 64, 20, 67, 36, 64, 52, 64, 68, 64, 84, 64);
        final int[] blockReads = {0, 0}; // Original focus, all other block positions.
        final World observed = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
            (proxy, method, args) -> {
                if (method.getName().equals("getBlockAt") && args.length == 3) {
                    final boolean focus = args[1].equals(heights.get(args[0])) && args[2].equals(4);
                    blockReads[focus ? 0 : 1]++;
                    assertTrue(nativeWorld.isChunkLoaded((int) args[0] >> 4, (int) args[2] >> 4));
                }
                return method.invoke(nativeWorld, args);
            });
        final var catalog = new VillagerVillageFeatureCatalog(new VillagerFeatureStandpointResolver());
        final var quantities = new HashMap<>(Map.of(4, 3, 20, 4, 36, 5, 52, 6, 68, 11, 84, 13));
        final List<Integer> loaded = new ArrayList<>(), contents = new ArrayList<>();
        final var reads = new VillagerChestReads(catalog, new VillagerStorehouse.ContentsReader() {
            @Override public boolean loaded(World w, int x, int y, int z) {
                loaded.add(x);
                return w.isChunkLoaded(x >> 4, z >> 4);
            }
            @Override public Map<ItemKey, Integer> contents(World w, int x, int y, int z) {
                assertTrue(w.isChunkLoaded(x >> 4, z >> 4));
                contents.add(x);
                return Map.of(bread, quantities.get(x));
            }
        }, id -> observed, Logger.getAnonymousLogger());
        final var villages = List.of(List.of(4, 20, 36), List.of(52, 68), List.of(84));
        for (final var village : villages) {
            for (int x : village) {
                final int y = heights.get(x);
                world.set(x, y, 4, x == 68 ? Material.TRAPPED_CHEST : x == 84 ? Material.BARREL : Material.CHEST);
                world.set(x - 1, y - 1, 4, Material.GRASS_BLOCK);
            }
            catalog.observe(village.toString(), observed, village.stream()
                .map(x -> new VillagerFeatureSighting(storage, world.worldId(), x, heights.get(x), 4)).toList(), 1);
        }
        world.set(3, 63, 4, Material.AIR); // The first chest remains readable with no approach.
        world.unloadedChunks.add("2,0");
        world.set(52, 64, 4, Material.STONE);
        blockReads[0] = blockReads[1] = 0;
        final var totals = new ArrayList<Integer>();
        for (int i = 0; i < villages.size(); i++) {
            final String key = villages.get(i).toString();
            assertArrayEquals(i == 0 ? new int[]{1, 3} : new int[]{0, 1}, reads.counts(key));
            assertEquals(i != 0, reads.whole(key));
            final int amount = reads.count(key, bread);
            assertEquals(Map.of(bread, amount), reads.contents(key));
            totals.add(amount);
        }
        final int foci = blockReads[0], geometry = blockReads[1];
        assertEquals(List.of(7, 11, 13), totals);
        assertEquals(20, loaded.size());
        assertEquals(List.of(4, 20, 4, 20, 68, 68, 84, 84), contents);

        final String first = villages.getFirst().toString();
        final var sites = catalog.storageSites(first);
        assertEquals(List.of(4, 20, 36), sites.stream().map(site -> site.x()).toList());
        assertEquals(List.of(false, true, false), sites.stream().map(site -> site.walkable()).toList());
        assertEquals(67, reads.level(first, 90));
        assertTrue(blockReads[1] > geometry, "route and level still inspect native approaches");
        world.set(3, 63, 4, Material.GRASS_BLOCK);
        assertEquals(64, reads.level(first, 90), "a restored approach immediately changes the selected level");
        world.unloadedChunks.clear();
        quantities.put(36, 15);
        assertEquals(22, reads.count(first, bread), "reloaded native goods are read in the same remembered chest");
        world.set(52, 64, 4, Material.CHEST);
        assertEquals(11, reads.count(villages.get(1).toString(), bread), "the destroyed entry needs a new sighting");
        System.out.println("physical stock villages=3 totals=" + totals + " native loaded checks=20 contents reads=8"
            + " focus reads=" + foci + " other block reads=" + geometry + " first reachable level=67 reopened=64");
        assertEquals(0, geometry, "stock queries need no neighbouring block or support read");
        assertEquals(17, foci, "one native block per loaded focus per query, including first verified removal");
    }

    @Test
    void customStorageResolverStillOwnsNonstandardFociAndIsCalledAgainWhenLoaded() {
        final List<Integer> resolved = new ArrayList<>();
        final boolean[] accept = {true};
        final var custom = new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> {
            resolved.add(x);
            return accept[0] ? new Location(w, x + 0.5, y, z + 0.5) : null;
        });
        final var storage = VillagerVillageFeatureKind.STORAGE;
        world.set(4, 64, 4, Material.STONE);
        world.set(36, 64, 4, Material.BARREL);
        custom.observe("custom", world.world(), List.of(new VillagerFeatureSighting(storage, world.worldId(), 4, 64, 4),
            new VillagerFeatureSighting(storage, world.worldId(), 36, 64, 4)), 1);
        final var reads = new VillagerChestReads(custom, VillagerStorehouse.paper(), id -> world.world(), Logger.getAnonymousLogger());
        resolved.clear();
        assertArrayEquals(new int[]{0, 2}, reads.counts("custom"));
        assertEquals(List.of(4, 36), resolved, "a nonstandard storage focus may be accepted by the supplied resolver");
        resolved.clear();
        accept[0] = false;
        world.unloadedChunks.add("2,0");
        assertArrayEquals(new int[]{1, 1}, reads.counts("custom"));
        assertEquals(List.of(4), resolved, "only the loaded, newly rejected non-container was removed");
        world.unloadedChunks.clear();
        assertArrayEquals(new int[]{0, 1}, reads.counts("custom"));
        assertTrue(custom.features("custom", storage).isEmpty(), "the barrel is retained for accounting with no legal route");
    }

    @Test
    void realResolverRetainsUnloadedStorageUntilTheLoadedBlockIsActuallyGone() {
        final var catalog = new VillagerVillageFeatureCatalog(new VillagerFeatureStandpointResolver());
        final var storage = VillagerVillageFeatureKind.STORAGE;
        final var bread = new ItemKey("minecraft:bread");
        final var near = new VillagerFeatureSighting(storage, this.world.worldId(), 4, 64, 4);
        final var far = new VillagerFeatureSighting(storage, this.world.worldId(), 36, 64, 4);
        for (final var chest : List.of(near, far)) {
            this.world.set(chest.x(), 64, 4, org.bukkit.Material.CHEST);
            this.world.set(chest.x() - 1, 63, 4, org.bukkit.Material.GRASS_BLOCK);
        }
        final var loaded = VillagerStorehouse.paper();
        final var contents = new VillagerStorehouse.ContentsReader() {
            @Override public boolean loaded(final World w, final int x, final int y, final int z) {
                return loaded.loaded(w, x, y, z);
            }
            @Override public Map<ItemKey, Integer> contents(final World w, final int x, final int y, final int z) {
                assertTrue(this.loaded(w, x, y, z), "unloaded storage must never be inspected");
                return Map.of(bread, x == near.x() ? 3 : 12);
            }
        };
        final var reads = new VillagerChestReads(catalog, contents, ignored -> this.world.world(), Logger.getAnonymousLogger());
        catalog.observe("v", this.world.world(), List.of(near, far), 1);
        assertArrayEquals(new int[]{0, 2}, reads.counts("v"));

        this.world.unloadedChunks.add("2,0");
        assertEquals(List.of(near.x()), catalog.features("v", storage).stream().map(f -> f.x()).toList());
        catalog.features("v", VillagerVillageFeatureKind.WORKSTATION);
        catalog.featureCount("v");
        assertArrayEquals(new int[]{1, 2}, reads.counts("v"), "the unavailable second focus still belongs to this village");
        assertFalse(reads.whole("v"));
        assertEquals(Integer.MAX_VALUE, reads.notShort("v", () -> 3));
        assertEquals(3, reads.count("v", bread), "partial contents include only the readable chest");
        assertEquals(Map.of(bread, 3), reads.contents("v"));

        this.world.unloadedChunks.clear();
        assertArrayEquals(new int[]{0, 2}, reads.counts("v"), "the same chest returns without a fresh survey");
        assertEquals(List.of(near.x(), far.x()), catalog.features("v", storage).stream().map(f -> f.x()).toList());
        assertEquals(15, reads.count("v", bread));
        this.world.set(far.x() - 1, 63, 4, org.bukkit.Material.AIR);
        assertEquals(1, catalog.features("v", storage).size(), "the second chest currently has no legal approach");
        assertArrayEquals(new int[]{0, 2}, reads.counts("v"), "contents remain observable in a loaded chest with no standpoint");
        assertEquals(Map.of(bread, 15), reads.contents("v"));
        this.world.set(far.x(), 64, 4, org.bukkit.Material.STONE);
        assertArrayEquals(new int[]{0, 1}, reads.counts("v"));
        assertTrue(reads.whole("v"));
        this.world.set(far.x(), 64, 4, org.bukkit.Material.CHEST);
        this.world.set(far.x() - 1, 63, 4, org.bukkit.Material.GRASS_BLOCK);
        assertArrayEquals(new int[]{0, 1}, reads.counts("v"), "a removed identity requires another sighting");
        this.world.unloadedChunks.add("0,0");
        catalog.observe("v", this.world.world(), List.of(), VillagerVillageFeatureCatalog.FEATURE_MEMORY_TICKS + 2);
        assertArrayEquals(new int[]{0, 0}, reads.counts("v"), "unloaded storage still ages out normally");
    }

    @Test
    void aVillageIsWholeOnlyWhenEveryChestIsLoadedAndTheWaitIsSaidOnceAState() {
        final VillagerChestReads reads = this.reads();
        assertTrue(reads.whole("village-a"));
        assertTrue(reads.whole("village-with-no-chest"), "nothing to wait for");
        reads.say(List.of("village-a"));
        assertTrue(this.said.isEmpty());

        this.farLoaded = false;
        assertFalse(reads.whole("village-a"));
        assertArrayEquals(new int[] {1, 2}, reads.counts("village-a"));
        reads.say(List.of("village-a"));
        reads.say(List.of("village-a"));
        assertEquals(1, this.said.size(), "once a state");
        assertTrue(this.said.getFirst().contains("waits to read its chests: 1 of 2 are not loaded"));

        this.farLoaded = true;
        reads.say(List.of("village-a"));
        assertEquals(2, this.said.size());
        assertTrue(this.said.getLast().contains("reads all 2 of its chests again"));
    }

    @Test
    void nothingIsDecidedFromChestsThatAreNotRead() {
        final VillagerChestReads reads = this.reads();
        // All read: the callers' own answers pass through.
        assertTrue(reads.ifRead("village-a", () -> true), "a pickup for the village is taken when its chests have room");
        assertEquals(java.util.Optional.of("minecraft:cobblestone"), reads.ifRead("village-a", () -> java.util.Optional.of("minecraft:cobblestone")),
            "a crater is filled with what the village can spare");
        assertEquals(3, reads.notShort("village-a", () -> 3), "three ingots are three ingots");

        this.farLoaded = false;
        final boolean[] asked = {false};
        assertFalse(reads.ifRead("village-a", () -> asked[0] = true), "no pickup is taken on chests not read");
        assertFalse(asked[0], "and the part count is not even made");
        assertEquals(java.util.Optional.empty(), reads.ifRead("village-a", () -> java.util.Optional.of("minecraft:cobblestone")), "the crater waits");
        assertEquals(Integer.MAX_VALUE, reads.notShort("village-a", () -> 0), "not short: no ingot smelted, no spare bucket made");
    }

    @Test
    void offLevelStockDoesNotCountTowardSurfaceSupplies() {
        final var reads = this.reads();
        final var item = new ItemKey("minecraft:bread");
        final var keeper = VillagerResidentViews.view(this.world, 0, "farmer",
            ai.epic.villagers.api.VillagerScheduleKind.STANDARD,
            ai.epic.villagers.api.VillagerDailyPhase.ACTIVE, false);
        final var surface = new VillagerResidentView(keeper.resident(), keeper.snapshot(), keeper.world(),
            keeper.position(), keeper.phase(), false, "village-a", new Location(this.world.world(), 0, 77, 0));
        assertEquals(5, reads.count("village-a", item));
        assertEquals(0, reads.countAtVillageLevel(surface, item));
        final var near = new VillagerResidentView(keeper.resident(), keeper.snapshot(), keeper.world(),
            keeper.position(), keeper.phase(), false, "village-a", new Location(this.world.world(), 0, 76, 0));
        assertEquals(5, reads.countAtVillageLevel(near, item));
        this.farLoaded = false;
        assertEquals(3, reads.countAtVillageLevel(near, item));
    }

    @Test
    void aReportReadsTheSameStockAndLeavesAGoneChestCatalogued() {
        final var catalog = new VillagerVillageFeatureCatalog(new VillagerFeatureStandpointResolver());
        final var bread = new ItemKey("minecraft:bread");
        for (int x : List.of(4, 20, 36)) {
            this.world.set(x, 64, 4, Material.CHEST);
            this.world.set(x - 1, 63, 4, Material.GRASS_BLOCK);
        }
        final var loaded = VillagerStorehouse.paper();
        final var reads = new VillagerChestReads(catalog, new VillagerStorehouse.ContentsReader() {
            @Override public boolean loaded(final World w, final int x, final int y, final int z) {
                return loaded.loaded(w, x, y, z);
            }
            @Override public Map<ItemKey, Integer> contents(final World w, final int x, final int y, final int z) {
                assertTrue(this.loaded(w, x, y, z), "unloaded storage must never be inspected");
                return Map.of(bread, x);
            }
        }, ignored -> this.world.world(), Logger.getAnonymousLogger());
        catalog.observe("v", this.world.world(), List.of(4, 20, 36).stream()
            .map(x -> new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), x, 64, 4)).toList(), 1);
        this.world.unloadedChunks.add("2,0");
        this.world.set(20, 64, 4, Material.STONE);

        assertEquals(new VillagerChestReads.Stock(2, 1, Map.of(bread, 4)), reads.stock("v"));
        assertArrayEquals(new int[] {1, 2}, reads.standing("v"));
        this.world.set(20, 64, 4, Material.CHEST);
        assertEquals(new VillagerChestReads.Stock(3, 1, Map.of(bread, 24)), reads.stock("v"), "the look forgot no chest");

        this.world.set(20, 64, 4, Material.STONE);
        assertArrayEquals(new int[] {1, 2}, reads.counts("v"), "both say the same");
        this.world.set(20, 64, 4, Material.CHEST);
        assertArrayEquals(new int[] {1, 2}, reads.counts("v"), "the villages' own read did forget it");
        assertEquals(new VillagerChestReads.Stock(2, 1, Map.of(bread, 4)), reads.stock("v"));
        assertEquals(new VillagerChestReads.Stock(0, 0, Map.of()), reads.stock("village-with-no-chest"));
    }

    @Test
    void sumsWhatAVillagesChestsHoldAndGivesItsFirstChestsLevel() {
        final VillagerChestReads reads = this.reads();
        assertEquals(Map.of(new ItemKey("minecraft:bread"), 5, new ItemKey("minecraft:dirt"), 5), reads.contents("village-a"));
        assertEquals(5, reads.count("village-a", new ItemKey("minecraft:bread")));
        assertEquals(0, reads.count("village-b", new ItemKey("minecraft:bread")));
        assertEquals(64, reads.level("village-a", 70));
        assertEquals(70, reads.level("village-b", 70), "a village with no chest answers its fallback");
    }
}
