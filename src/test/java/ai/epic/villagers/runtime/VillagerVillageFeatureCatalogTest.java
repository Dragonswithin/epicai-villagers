package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerVillageFeatureCatalog}: aggregation, kind rotation, patrol order,
 * revalidation, a storage no resident reached being passed over by {@code nearest}, and height
 * counting in {@code nearest}. Ordinary storage/workstation readers refresh their requested kind;
 * full selectors and reported counts still remove invalid sightings.
 */
final class VillagerVillageFeatureCatalogTest {
    @Test
    void aggregatesDistinctFeaturesRotatesKindsAndOrdersPatrols() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
        );
        final ActorId actorId = ActorId.random();
        final List<VillagerFeatureSighting> sightings = List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 0, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, world.worldId(), 8, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 16, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.HOMESTEAD, world.worldId(), 24, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.HOMESTEAD, world.worldId(), 24, 64, 0)
        );

        catalog.observe("village-a", world.world(), sightings, 1_000L);

        assertEquals(4, catalog.featureCount());
        final EnumSet<VillagerVillageFeatureKind> selectedKinds = EnumSet.noneOf(VillagerVillageFeatureKind.class);
        for (long sequence = 0L; sequence < 30L; sequence++) {
            selectedKinds.add(catalog.select("village-a", actorId, "reeve", Set.of(), Set.of(), null, sequence).kind());
        }
        assertEquals(EnumSet.allOf(VillagerVillageFeatureKind.class), selectedKinds);

        final VillagerVillageFeatureCatalog.Feature first = catalog.select("village-a", actorId, "reeve", Set.of(), Set.of(), null, 2L);
        final VillagerVillageFeatureCatalog.Feature next = catalog.select(
            "village-a", actorId, "reeve", Set.of(first.key()), Set.of(), first.kind(), 3L
        );
        assertNotEquals(first.key(), next.key());
        assertNotEquals(first.kind(), next.kind());

        final List<Location> tour = catalog.patrolWaypoints("village-a", world.location(30, 64, 0), 3, post -> true);
        assertEquals(3, tour.size());
        assertEquals(16.5D, tour.getFirst().getX());
        assertEquals(8.5D, tour.get(1).getX());
        assertEquals(0.5D, tour.get(2).getX());
        assertNull(catalog.select("unknown", actorId, "reeve", Set.of(), Set.of(), null, 1L));
    }

    @Test
    void storageAndWorkshopReadsCheckTheirOwnFreshStancesAndKeepSightingOrder() {
        var world = new VillagerWorldFixture();
        var storage = VillagerVillageFeatureKind.STORAGE;
        var workshop = VillagerVillageFeatureKind.WORKSTATION;
        var actualReads = new ArrayList<Integer>();
        var missing = new HashSet<Integer>();
        int[] height = {64};
        var catalog = new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> {
            actualReads.add(x);
            return missing.contains(x) ? null : new Location(w, x, height[0], z);
        });
        catalog.observe("v", world.world(), List.of(
            new VillagerFeatureSighting(storage, world.worldId(), 9, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.HOMESTEAD, world.worldId(), 4, 64, 0),
            new VillagerFeatureSighting(workshop, world.worldId(), 7, 64, 0),
            new VillagerFeatureSighting(storage, world.worldId(), 2, 64, 0)), 110);
        actualReads.clear();

        var chests = new VillagerChestReads(catalog, (w, x, y, z) -> Map.of(),
            ignored -> world.world(), java.util.logging.Logger.getLogger("catalog-test"));
        assertTrue(chests.whole("v"));
        assertEquals(List.of(9, 2), actualReads);
        actualReads.clear();
        assertEquals(List.of(7), catalog.features("v", workshop).stream().map(f -> f.x()).toList());
        assertEquals(List.of(7), actualReads);

        height[0] = 65;
        missing.add(9);
        actualReads.clear();
        var current = catalog.features("v", storage);
        assertEquals(List.of(9, 2), actualReads);
        assertEquals(List.of(2), current.stream().map(f -> f.x()).toList());
        assertEquals(65, current.getFirst().target().getBlockY());
        assertEquals(110, current.getFirst().observedTick());
        missing.clear();
        assertEquals(List.of(2), catalog.features("v", storage).stream().map(f -> f.x()).toList());
        catalog.observe("v", world.world(), List.of(new VillagerFeatureSighting(storage, world.worldId(), 9, 64, 0)), 117);
        assertEquals(List.of(2, 9), catalog.features("v", storage).stream().map(f -> f.x()).toList());
    }

    @Test
    void countsReconcileSkippedKindsOnceAndFullSelectorsStillValidateAllCurrentFeatures() {
        var world = new VillagerWorldFixture();
        var storage = VillagerVillageFeatureKind.STORAGE;
        var bed = VillagerVillageFeatureKind.HOMESTEAD;
        var reads = new ArrayList<Integer>();
        var missing = new HashSet<Integer>();
        var catalog = new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> {
            reads.add(x);
            return missing.contains(x) ? null : new Location(w, x, y, z);
        });
        catalog.observe("a", world.world(), List.of(new VillagerFeatureSighting(storage, world.worldId(), 1, 64, 0),
            new VillagerFeatureSighting(bed, world.worldId(), 2, 64, 0)), 1);
        catalog.observe("b", world.world(), List.of(new VillagerFeatureSighting(storage, world.worldId(), 3, 64, 0),
            new VillagerFeatureSighting(bed, world.worldId(), 4, 64, 0)), 1);
        missing.addAll(List.of(2, 4));
        catalog.features("a", storage);
        catalog.features("b", storage);
        reads.clear();
        assertEquals(1, catalog.featureCount("a"));
        assertEquals(List.of(2), reads);
        reads.clear();
        assertEquals(2, catalog.featureCount());
        assertEquals(List.of(4), reads);
        reads.clear();
        assertEquals(2, catalog.featureCount());
        assertTrue(reads.isEmpty());

        missing.clear();
        catalog.observe("a", world.world(), List.of(new VillagerFeatureSighting(bed, world.worldId(), 2, 64, 0)), 2);
        catalog.features("a", storage);
        reads.clear();
        missing.add(1);
        assertEquals(bed, catalog.select("a", ActorId.random(), "farmer", Set.of(), Set.of(), null, 0).kind());
        assertEquals(List.of(1, 2), reads);
        reads.clear();
        assertEquals(1, catalog.featureCount("a"));
        assertTrue(reads.isEmpty());
    }

    @Test
    void routineRoamSpreadsSixDeferredVillagesEveryTenTicksAndUsesLiveStandpoints() {
        var world = new VillagerWorldFixture();
        var storage = VillagerVillageFeatureKind.STORAGE;
        var home = VillagerVillageFeatureKind.HOMESTEAD;
        long[] tick = {90};
        var reads = new ArrayList<String>();
        var absent = new HashSet<Integer>();
        var catalog = new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> {
            reads.add(tick[0] + "/" + x);
            return absent.contains(x) ? null : new Location(w, x, y, z);
        });
        var core = new ai.epic.villagers.VillagerCoreApiFixture();
        var roam = new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog);
        var capture = new VillagerResidentCapture(List.of(), true, 90);
        var callbacks = new java.util.TreeMap<Long, Runnable>();
        boolean[] awake = {true};
        var upkeep = new VillagerCatalogUpkeep(catalog, () -> tick[0], () -> awake[0], (delay, action) -> {
            long at = tick[0] + delay;
            assertNull(callbacks.put(at, action));
            return () -> callbacks.remove(at, action);
        });
        for (int i = 0; i < 6; i++) {
            String key = "village-" + i;
            catalog.observe(key, world.world(), List.of(
                new VillagerFeatureSighting(storage, world.worldId(), 10 * i, 64, 0),
                new VillagerFeatureSighting(home, world.worldId(), 10 * i + 1, 64, 0)), tick[0]);
            catalog.features(key, storage);
        }
        reads.clear();
        assertEquals(12, roam.tick(tick[0], capture, Set.of(), Set.of(), false).knownFeatures());
        assertEquals(List.of("90/1", "90/11", "90/21", "90/31", "90/41", "90/51"), reads);

        for (long start : List.of(100L, 110L)) {
            tick[0] = start;
            upkeep.admit(start);
            for (int i = 0; i < 6; i++) catalog.features("village-" + i, storage);
            reads.clear();
            assertEquals(12, roam.tick(start, capture, Set.of(), Set.of(), false, false).knownFeatures());
            assertTrue(reads.isEmpty(), "ordinary host summary makes no native calls");
            if (start == 110) absent.add(21);
            for (int offset = 1; offset <= 9; offset++) {
                tick[0] = start + offset;
                var job = callbacks.remove(tick[0]);
                if (job != null) job.run();
            }
            assertEquals(java.util.stream.IntStream.range(0, 6)
                .mapToObj(i -> (start + i + 1) + "/" + (10 * i + 1)).toList(), reads);
        }
        assertEquals(11, catalog.retainedCount(), "the changed home was evicted at its ordinary slot");
        absent.add(0);
        assertTrue(catalog.features("village-0", storage).isEmpty(),
            "a changed storage is rejected immediately, before its next maintenance slot");

        tick[0] = 120;
        upkeep.admit(tick[0]);
        catalog.features("village-1", storage);
        var stale = callbacks.get(122L);
        upkeep.suspend();
        tick[0] = 122;
        reads.clear();
        stale.run();
        assertTrue(callbacks.isEmpty());
        assertTrue(reads.isEmpty());
        tick[0] = 130;
        upkeep.admit(tick[0]);
        awake[0] = false;
        tick[0] = 132;
        callbacks.remove(132L).run();
        assertTrue(reads.isEmpty());
        upkeep.clear();
        assertTrue(callbacks.isEmpty());
    }

    @Test
    void passesOverAStorageNoResidentReached() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
        );
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 4, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 20, 64, 0)
        ), 1_000L);
        final VillagerVillageFeatureCatalog.Feature near = catalog.nearest(
            "village-a", VillagerVillageFeatureKind.STORAGE, world.location(0, 64, 0)).orElseThrow();
        assertEquals(4, near.x());

        catalog.unreachable(near);

        assertEquals(20, catalog.nearest("village-a", VillagerVillageFeatureKind.STORAGE, world.location(0, 64, 0)).orElseThrow().x());
        assertTrue(catalog.passedOver(near));
    }

    @Test
    void aRefusalDoesNotCoolTheSameChestCoordinatesInAnotherWorld() {
        final var first = new VillagerWorldFixture();
        final var other = new VillagerWorldFixture(java.util.UUID.randomUUID());
        final var catalog = new VillagerVillageFeatureCatalog(
            (kind, world, x, y, z) -> new Location(world, x + 0.5D, y, z + 0.5D));
        final var storage = VillagerVillageFeatureKind.STORAGE;
        catalog.observe("village-a", first.world(),
            List.of(new VillagerFeatureSighting(storage, first.worldId(), 4, 64, 0)), 1_000L);
        catalog.observe("village-b", other.world(),
            List.of(new VillagerFeatureSighting(storage, other.worldId(), 4, 64, 0)), 1_000L);

        catalog.unreachable(catalog.nearest("village-a", storage, first.location(0, 64, 0)).orElseThrow());

        assertTrue(catalog.nearest("village-a", storage, first.location(0, 64, 0)).isEmpty());
        assertEquals(other.worldId(), catalog.nearest("village-b", storage, other.location(0, 64, 0))
            .orElseThrow().worldId());
    }

    @Test
    void ranksAStorageFarBelowBehindALevelOneFurtherOut() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
        );
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 2, -33, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 30, 64, 0)
        ), 1_000L);

        assertEquals(30, catalog.nearest("village-a", VillagerVillageFeatureKind.STORAGE, world.location(0, 64, 0)).orElseThrow().x());
    }

    @Test
    void dropsFeaturesTheWorldNoLongerValidatesAndForgetsStaleOnes() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final boolean[] valid = {true};
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> valid[0] ? new Location(observedWorld, x, y, z) : null
        );
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 0, 64, 0)
        ), 1_000L);

        valid[0] = false;
        assertNull(catalog.select("village-a", ActorId.random(), "farmer", Set.of(), Set.of(), null, 1L));
        assertEquals(0, catalog.featureCount());

        valid[0] = true;
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 0, 64, 0)
        ), 1_000L);
        catalog.observe("village-b", world.world(), List.of(), 1_000L + VillagerVillageFeatureCatalog.FEATURE_MEMORY_TICKS + 1L);
        assertTrue(catalog.featureCount() == 0);
    }
}
