package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.storage.VillagerDatabase;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class VillagerPersonalStorageIsolationTest {
    @TempDir Path folder;
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private static final Logger LOG = Logger.getLogger("private-stock-test");

    @Test void everyCommunalCatalogPathExcludesOriginalAndPotentialMergedHalfAfterRestart() throws Exception {
        var file = folder.resolve("villagers.db");
        var resident = VillagerResidentViews.view(world, 0, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        try (var database = VillagerDatabase.open(file)) {
            var claims = new VillagerPersonalStorageClaims(database, LOG);
            assertTrue(claims.reserve(resident, 3, 64, 3, UUID.randomUUID()));
        }
        try (var database = VillagerDatabase.open(file)) {
            var claims = new VillagerPersonalStorageClaims(database, LOG);
            var catalog = new VillagerVillageFeatureCatalog((kind, world, x, y, z) -> this.world.location(x, y, z));
            // Exercise removal of entries catalogued before the ownership filter was installed, too.
            catalog.observe("v", world.world(), List.of(sighting(3, 3), sighting(4, 3), sighting(10, 10)), 10);
            catalog.communalStorage(claims::communal);
            var emerald = new ItemKey("minecraft:emerald");
            var reads = new VillagerChestReads(catalog, (ignored, x, y, z) -> Map.of(emerald, x == 10 ? 5 : 99),
                ignored -> world.world(), LOG);
            assertEquals(5, reads.count("v", emerald));
            assertEquals(1, catalog.storageBlocks("v").size()); assertEquals(1, catalog.storageSites("v").size());
            assertEquals(1, catalog.features("v", VillagerVillageFeatureKind.STORAGE).size());
            assertEquals(10, catalog.nearest("v", VillagerVillageFeatureKind.STORAGE, world.location(3, 64, 3)).orElseThrow().x());
            catalog.observe("v", world.world(), List.of(sighting(3, 3), sighting(4, 3)), 20);
            assertEquals(1, catalog.features("v", VillagerVillageFeatureKind.STORAGE).size(), "sighting never turns personal goods into village supplies");
        }
    }

    @Test void unreadableOwnershipWithholdsSharedStockRatherThanTreatingPrivateAsPublic() throws Exception {
        var database = VillagerDatabase.open(folder.resolve("villagers.db"));
        database.close();
        var claims = new VillagerPersonalStorageClaims(database, LOG);
        assertFalse(claims.readable());
        assertFalse(claims.communal(world.worldId(), 0, 64, 0));
    }

    private VillagerFeatureSighting sighting(int x, int z) {
        return new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), x, 64, z);
    }
}
