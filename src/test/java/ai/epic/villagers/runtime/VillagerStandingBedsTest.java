package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import org.bukkit.Material;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerStandingBeds}: a buried bed retired in the middle of a village keeps joining its beds
 * across a restart, so the village keeps one key; once the bed is gone the village splits as the two-village rule says.
 */
final class VillagerStandingBedsTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();

    @TempDir
    Path folder;

    @AfterEach
    void forget() {
        VillagerVillageClusterSupport.keyMemory(VillagerVillageClusterSupport.KeyMemory.NONE);
    }

    @Test
    void aBuriedBedRetiredInTheMiddleOfAVillageKeepsItOneVillageUntilTheBedIsGone() throws IOException {
        // villagers-review, 2026-11-15, on 421f90d: a bed retired as no home would leave the roster and split the village.
        final VillageBedOwnerKey a = new VillageBedOwnerKey(this.world.worldId(), 0, 64, 0, "farmer", "male");
        final VillageBedOwnerKey b = new VillageBedOwnerKey(this.world.worldId(), 20, 64, 0, "farmer", "male");
        final VillageBedOwnerKey middle = new VillageBedOwnerKey(this.world.worldId(), 70, 64, 0, "miner", "male");
        final VillageBedOwnerKey c = new VillageBedOwnerKey(this.world.worldId(), 140, 64, 0, "baker", "male");
        this.world.set(70, 64, 0, Material.RED_BED);
        try (VillagerDatabase database = VillagerDatabase.open(this.folder.resolve(VillagerDatabase.FILE_NAME))) {
            VillagerVillageClusterSupport.keyMemory(VillagerVillageKeys.load(database, Logger.getLogger("test")));
            final String key = VillagerVillageClusterSupport.recordClusterKeys(List.of(a, b, middle, c)).get(c.bedSlotKey());
            VillagerStandingBeds.load(database, Logger.getLogger("test")).keep(middle);

            final VillagerStandingBeds restarted = VillagerStandingBeds.load(database, Logger.getLogger("test"));
            final List<VillageBedOwnerKey> roster = List.of(a, b, c);
            final List<VillageBedOwnerKey> chained = new ArrayList<>(roster);
            chained.addAll(restarted.chaining(roster, id -> this.world.world()));
            final Map<String, String> keys = VillagerVillageClusterSupport.recordClusterKeys(chained);
            assertEquals(key, keys.get(a.bedSlotKey()));
            assertEquals(key, keys.get(c.bedSlotKey()), "the bed still stands: one village, one key");

            this.world.set(70, 64, 0, Material.AIR);
            assertTrue(restarted.chaining(roster, id -> this.world.world()).isEmpty(), "a bed that is gone joins nothing");
            final Map<String, String> split = VillagerVillageClusterSupport.recordClusterKeys(roster);
            assertEquals(c.bedSlotKey(), split.get(c.bedSlotKey()), "only then is it two villages");
            assertTrue(VillagerStandingBeds.load(database, Logger.getLogger("test")).chaining(roster, id -> this.world.world()).isEmpty(),
                "and the gone bed is forgotten");
        }
    }
}
