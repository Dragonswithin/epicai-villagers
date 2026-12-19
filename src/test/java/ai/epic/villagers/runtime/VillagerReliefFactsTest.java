package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerReliefFacts}: a village's counts are what its residents are and carry, what its chests
 * hold and its fields grow; a village is in famine only while someone of it starves, its chests are read and hold no
 * food, and nobody carries any; and a village is not read for relief until a chest of it is catalogued, all are read
 * and its trees are surveyed.
 */
final class VillagerReliefFactsTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Map<ItemKey, Integer> chest = new HashMap<>();

    @Test
    void mixedWoodKeepsEveryOriginalPerTypeLimitWithOneDoorStockReadPerPocket() {
        final var pocket = new CountedPocket();
        final var oak = new ItemKey("minecraft:oak_log");
        final var spruce = new ItemKey("minecraft:spruce_planks");
        final var birch = new ItemKey("minecraft:birch_log");
        final var stripped = new ItemKey("minecraft:stripped_oak_log");
        final var other = new ItemKey("minecraft:bamboo_planks");
        pocket.putAll(Map.of(oak, 2, spruce, 1, birch, 1, CountedPocket.DIRT, 1, stripped, 2, other, 1,
            new ItemKey("minecraft:bread"), 4, new ItemKey("minecraft:stone_axe"), 1));
        int expected = originalWood("forester", pocket);
        int oldDoorReads = pocket.dirtReads;
        int oldMaterialReads = pocket.lookups;
        pocket.clearCounts();
        int actual = VillagerReliefFacts.spareWood("forester", pocket);
        assertEquals(7, expected);
        assertEquals(expected, actual);
        assertEquals(3, oldDoorReads);
        assertEquals(1, pocket.dirtReads);
        assertEquals(5 + 3 * VillagerNeedsPolicy.BARRICADE_BLOCKS.size(), oldMaterialReads);
        assertEquals(VillagerNeedsPolicy.BARRICADE_BLOCKS.size(), pocket.lookups);
        System.out.printf("relief wood original=%d changed=%d pocketLookups=%d/%d doorFamilyReads=%d/%d%n",
            expected, actual, oldMaterialReads, pocket.lookups, oldDoorReads, pocket.dirtReads);

        // Three types with one block apiece: each is subject to the same one-block surplus per type.
        pocket.put(oak, 1);
        pocket.remove(CountedPocket.DIRT);
        assertEquals(6, originalWood("farmer", pocket));
        assertEquals(6, VillagerReliefFacts.spareWood("farmer", pocket));
        pocket.remove(birch);
        for (String role : List.of("farmer", "miner", "shepherd", "forester", "  Town_Guard  ", "unknown_profession")) {
            assertEquals(originalWood(role, pocket), VillagerReliefFacts.spareWood(role, pocket), role);
        }
        assertEquals(3, VillagerReliefFacts.spareWood("miner", pocket), "two ordinary door blocks stay at home");
        pocket.clearCounts();
        assertEquals(5, VillagerReliefFacts.spareWood("  Town_Guard  ", pocket));
        assertEquals(0, pocket.dirtReads, "a guard keeps no door blocks");
        pocket.put(CountedPocket.DIRT, 2);
        assertEquals(5, VillagerReliefFacts.spareWood("farmer", pocket), "new dirt covers the reserve");
        pocket.put(oak, 0);
        pocket.remove(spruce);
        pocket.clearCounts();
        assertEquals(3, VillagerReliefFacts.spareWood("farmer", pocket));
        assertEquals(0, pocket.dirtReads, "unrestricted wood and zero holdings need no reserve lookup");
    }

    /** Original trader relief evaluated the general rule independently for each wood key. */
    private static int originalWood(String profession, Map<ItemKey, Integer> carried) {
        return carried.keySet().stream().filter(VillagerReliefRule::wood)
            .mapToInt(item -> VillagerNeedsPolicy.spare(profession, carried, item)).sum();
    }

    /** Counts actual inspections of the current pocket; dirt is examined once per full barricade family. */
    private static final class CountedPocket extends HashMap<ItemKey, Integer> {
        static final ItemKey DIRT = new ItemKey("minecraft:dirt");
        int lookups;
        int dirtReads;

        @Override
        public Integer getOrDefault(Object key, Integer fallback) {
            lookups++;
            if (DIRT.equals(key)) {
                dirtReads++;
            }
            return super.getOrDefault(key, fallback);
        }

        void clearCounts() {
            dirtReads = 0;
            lookups = 0;
        }
    }

    @Test
    @ExtendWith(VillagerTestDatabase.class)
    void reliefReadsEachResidentsCurrentAvailableQuantitiesAndKeepsItsOriginalUnavailableFallback(VillagerDatabase database) throws IOException {
        var farmer = VillagerResidentViews.view(this.world, 10, "farmer", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        var guard = VillagerResidentViews.view(this.world, 13, "town_guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, true);
        var capture = VillagerResidentViews.capture(1L, farmer, guard);
        var catalog = new VillagerVillageFeatureCatalog((kind, world, x, y, z) -> new Location(world, x, y, z));
        var chests = new VillagerChestReads(catalog, (world, x, y, z) -> Map.of(), id -> this.world.world(), Logger.getLogger("test"));
        var ledger = new VillagerObligations(new VillagerObligationStore(database), () -> 1L, Logger.getLogger("test"));
        var oak = new ItemKey("minecraft:oak_log");
        ledger.receiving(new ExchangeRequestId(UUID.randomUUID()), VillagerRequestId.random(), farmer.resident().identityId(),
            UUID.randomUUID(), List.of(new VillagerObligations.Line(oak, 2, VillagerObligationStore.Purpose.MATERIAL)));
        var inventory = new VillagerObligationReads(ledger).inventory(this.core.inventory,
            id -> capture.byActor(id).map(view -> view.resident().identityId()));
        var facts = new VillagerReliefFacts(() -> Set.of(farmer.actorId()), inventory, chests,
            (key, at) -> new VillagerFarmWorkCoordinator.FieldCounts(0, 0, 0, 0, 0, 0, 0), key -> 0, key -> true);
        this.core.inventory.carry(farmer.actorId(), oak.value(), 5);
        this.core.inventory.carry(farmer.actorId(), "minecraft:wheat_seeds", 4);
        this.core.inventory.carry(guard.actorId(), "minecraft:spruce_planks", 1);
        this.core.inventory.carry(guard.actorId(), "minecraft:bread", 2);
        int oldWood = 0;
        for (var resident : capture.residents()) {
            var original = inventory.snapshot(resident.actorId()).value().orElseThrow().aggregateCounts();
            oldWood += originalWood(resident.professionId(), original);
        }
        var once = Map.of(farmer.actorId(), 1, guard.actorId(), 1);
        assertEquals(once, this.core.inventory.snapshotReads);
        int oldFull = this.core.inventory.snapshotReads.values().stream().mapToInt(Integer::intValue).sum();
        this.core.inventory.snapshotReads.clear();
        var first = facts.of("village-a", capture);
        // This village has no catalogued chest: its chests are not read, never read and empty.
        assertEquals(new VillagerReliefRule.Village(2, 1, false, Map.of(), 2, 4, 0, true, oldWood, 0, 0), first);
        assertEquals(2, first.carriedWood());
        assertEquals(once, this.core.inventory.aggregateReads);
        assertTrue(this.core.inventory.snapshotReads.isEmpty());
        System.out.printf("relief pockets residents=2 originalFull=%d changedFull=%d changedQuantity=%d wood=%d/%d%n",
            oldFull, this.core.inventory.snapshotReads.size(), this.core.inventory.aggregateReads.size(), oldWood, first.carriedWood());

        this.core.inventory.carry(farmer.actorId(), "minecraft:dirt", 2);
        this.core.inventory.carry(farmer.actorId(), "minecraft:wooden_hoe", 1);
        this.core.inventory.unreadable.add(guard.actorId());
        var changed = facts.of("village-a", capture);
        assertEquals(new VillagerReliefRule.Village(2, 1, false, Map.of(), 0, 4, 0, false, 3, 1, 0), changed);
        assertEquals(Map.of(farmer.actorId(), 2, guard.actorId(), 2), this.core.inventory.aggregateReads);
        assertTrue(this.core.inventory.snapshotReads.isEmpty());
    }

    @Test
    void countsAVillageAndKnowsAFamineWhenItSeesOne() {
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView mason = VillagerResidentViews.view(
            this.world, 12, "mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(mason.actorId(), "minecraft:oak_log", 4);
        this.core.inventory.carry(mason.actorId(), "minecraft:wheat_seeds", 6);
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observed, x, y, z) -> new Location(observed, x + 0.5D, y, z + 0.5D));
        catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 1, 64, 0)), 0L);
        final VillagerChestReads chests = new VillagerChestReads(catalog, new VillagerStorehouse.ContentsReader() {
            @Override
            public Map<ItemKey, Integer> contents(final World chestWorld, final int x, final int y, final int z) {
                return Map.copyOf(VillagerReliefFactsTest.this.chest);
            }

            @Override
            public boolean loaded(final World chestWorld, final int x, final int y, final int z) {
                return true;
            }
        }, id -> this.world.world(), Logger.getLogger("test"));
        final VillagerReliefFacts facts = new VillagerReliefFacts(() -> Set.of(farmer.actorId()), this.core.inventory, chests,
            (key, at) -> new VillagerFarmWorkCoordinator.FieldCounts(9, 9, 9, 2, 1, 6, 0), key -> 3, key -> true);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, farmer, mason);

        final VillagerReliefRule.Village village = facts.of("village-a", capture);
        assertEquals(2, village.residents());
        assertEquals(1, village.hungry());
        assertEquals(6, village.carriedSeed());
        assertEquals(4 - ai.epic.villagers.role.VillagerNeedsPolicy.BARRICADE_BLOCKS_WANTED, village.carriedWood(),
            "the logs it keeps to shut its door are not counted");
        assertEquals(3, village.growing());
        assertTrue(village.farmersLackHoe());
        assertEquals(3, village.trees());
        assertTrue(facts.famine("village-a", capture), "a hungry farmer, no food in the chests or a pocket");

        this.chest.put(new ItemKey("minecraft:bread"), 2);
        assertFalse(facts.famine("village-a", capture), "bread in the chest");
    }

    @Test
    void aVillageIsNotReadUntilAChestOfItIsCataloguedAllAreReadAndItsTreesAreSurveyed() {
        // Live 2026-11-29 on the test server, at every start: "No village can supply Firholt ... (no wood and no hoe; ...)" while
        // Firholt's chests held about 250 logs: no chest was catalogued yet, which read as every chest read and empty, and
        // no tree page was read yet, which read as no tree.
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, farmer);
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observed, x, y, z) -> new Location(observed, x + 0.5D, y, z + 0.5D));
        final boolean[] loaded = {false};
        final boolean[] surveyed = {false};
        final VillagerChestReads chests = new VillagerChestReads(catalog, new VillagerStorehouse.ContentsReader() {
            @Override
            public Map<ItemKey, Integer> contents(final World chestWorld, final int x, final int y, final int z) {
                return Map.copyOf(VillagerReliefFactsTest.this.chest);
            }

            @Override
            public boolean loaded(final World chestWorld, final int x, final int y, final int z) {
                return loaded[0];
            }
        }, id -> this.world.world(), Logger.getLogger("test"));
        final VillagerReliefFacts facts = new VillagerReliefFacts(Set::of, this.core.inventory, chests,
            (key, at) -> new VillagerFarmWorkCoordinator.FieldCounts(0, 0, 0, 0, 0, 0, 0), key -> 0, key -> surveyed[0]);
        this.chest.put(new ItemKey("minecraft:oak_log"), 250);

        final VillagerReliefRule.Village uncatalogued = facts.of("village-a", capture);
        assertTrue(chests.whole("village-a"), "the chest reader's own answer for a village with no chest stays");
        assertFalse(uncatalogued.chestsRead(), "no chest catalogued yet");
        assertFalse(VillagerReliefRule.served(uncatalogued));

        catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 1, 64, 0)), 0L);
        assertFalse(facts.of("village-a", capture).chestsRead(), "catalogued, its chunk not loaded");
        loaded[0] = true;
        this.chest.clear();
        final VillagerReliefRule.Village unsurveyed = facts.of("village-a", capture);
        assertTrue(unsurveyed.chestsRead());
        assertFalse(unsurveyed.treesRead());
        assertFalse(VillagerReliefRule.served(unsurveyed), "an empty chest, but its trees are not surveyed yet");

        surveyed[0] = true;
        assertTrue(VillagerReliefRule.woodless(facts.of("village-a", capture)), "read: no wood, no hoe and no tree");
        this.chest.put(new ItemKey("minecraft:oak_log"), 250);
        assertFalse(VillagerReliefRule.served(facts.of("village-a", capture)), "read: its chest holds logs");
    }
}
