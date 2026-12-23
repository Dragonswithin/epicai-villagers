package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.List;
import java.util.Map;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerVillageClusterSupport}: connected beds share one village, including a
 * bed 75 blocks from its nearest neighbour (a savanna village's spread), while distant beds do not.
 */
final class VillagerVillageClusterSupportTest {
    @Test
    void connectedBedsShareOneCenterAndKeyWhileDistantBedsDoNot() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillageBedOwnerKey near = new VillageBedOwnerKey(world.worldId(), 0, 64, 0, "farmer", "male");
        final VillageBedOwnerKey chained = new VillageBedOwnerKey(world.worldId(), 60, 64, 0, "baker", "male");
        final VillageBedOwnerKey farther = new VillageBedOwnerKey(world.worldId(), 110, 64, 0, "guard", "male");
        final VillageBedOwnerKey remote = new VillageBedOwnerKey(world.worldId(), 400, 64, 0, "miner", "male");
        final VillageBedOwnerKey spread = new VillageBedOwnerKey(world.worldId(), -75, 64, 0, "farmer", "female");
        final List<VillagerVillageClusterSupport.Member> members = List.of(
            new VillagerVillageClusterSupport.Member(spread.actorId(), spread, world.world()),
            new VillagerVillageClusterSupport.Member(near.actorId(), near, world.world()),
            new VillagerVillageClusterSupport.Member(chained.actorId(), chained, world.world()),
            new VillagerVillageClusterSupport.Member(farther.actorId(), farther, world.world()),
            new VillagerVillageClusterSupport.Member(remote.actorId(), remote, world.world())
        );

        final Map<ActorId, Location> centers = VillagerVillageClusterSupport.centers(members);
        final Map<String, String> keys = VillagerVillageClusterSupport.clusterKeys(
            List.of(near, chained, farther, remote, spread)
        );

        assertEquals(centers.get(near.actorId()), centers.get(farther.actorId()));
        assertNotEquals(centers.get(near.actorId()), centers.get(remote.actorId()));
        assertEquals(keys.get(near.bedSlotKey()), keys.get(farther.bedSlotKey()));
        assertNotEquals(keys.get(near.bedSlotKey()), keys.get(remote.bedSlotKey()));
        assertEquals(keys.get(near.bedSlotKey()), keys.get(spread.bedSlotKey()));
        assertEquals(24.25D, centers.get(near.actorId()).getX(), 0.001D);
        org.junit.jupiter.api.Assertions.assertArrayEquals(new double[] {24.25D, 64.0D, 0.5D},
            VillagerVillageClusterSupport.middle(List.of(near, chained, farther, spread)), 0.001D, "the same middle from the beds alone");
    }

    @Test
    void aVillageKeepsItsKeyAsBedsJoinItAndAcrossARestart(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path folder)
        throws java.io.IOException {
        // Minds, as director, 2026-11-15: the new world's first village took four keys in three minutes as its beds
        // filled, and left its wall, pits and woods read under the earlier ones.
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillageBedOwnerKey first = new VillageBedOwnerKey(world.worldId(), -300, 64, 0, "farmer", "male");
        final VillageBedOwnerKey later = new VillageBedOwnerKey(world.worldId(), -240, 64, 0, "baker", "male");
        assertTrue(later.bedSlotKey().compareTo(first.bedSlotKey()) < 0, "the later bed's key sorts first");
        try (ai.epic.villagers.storage.VillagerDatabase database = ai.epic.villagers.storage.VillagerDatabase.open(
            folder.resolve(ai.epic.villagers.storage.VillagerDatabase.FILE_NAME))) {
            VillagerVillageClusterSupport.keyMemory(VillagerVillageKeys.load(database, java.util.logging.Logger.getLogger("test")));
            try {
                assertEquals(first.bedSlotKey(), VillagerVillageClusterSupport.recordClusterKeys(List.of(first)).get(first.bedSlotKey()));
                final Map<String, String> grown = VillagerVillageClusterSupport.recordClusterKeys(List.of(first, later));
                assertEquals(first.bedSlotKey(), grown.get(later.bedSlotKey()), "the village keeps its key as a bed joins it");
                assertEquals(first.bedSlotKey(), VillagerVillageClusterSupport.clusterKeys(List.of(later)).get(later.bedSlotKey()),
                    "a reader sees the kept key, even for the new bed alone");

                VillagerVillageClusterSupport.keyMemory(VillagerVillageKeys.load(database, java.util.logging.Logger.getLogger("test")));
                assertEquals(first.bedSlotKey(), VillagerVillageClusterSupport.clusterKeys(List.of(first, later)).get(later.bedSlotKey()),
                    "and after a restart");
            } finally {
                VillagerVillageClusterSupport.keyMemory(VillagerVillageClusterSupport.KeyMemory.NONE);
            }
        }
        assertEquals(later.bedSlotKey(), VillagerVillageClusterSupport.clusterKeys(List.of(first, later)).get(first.bedSlotKey()),
            "with nothing kept, the smallest bed key, as before");
    }
}
