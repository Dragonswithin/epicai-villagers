package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerBarricadeLedger}: a block a resident placed in a door is held across a restart until
 * one breaks it, dirt grown over still counts, a cell on no record holds nothing, and the first enable's adoption of
 * barricades standing from before ends after a game day for good.
 */
final class VillagerBarricadeLedgerTest {
    @TempDir
    Path folder;

    @Test
    void theAdoptionEndsAfterAGameDayAndIsNotRunAgain() throws IOException {
        final ai.epic.villagers.VillagerWorldFixture world = new ai.epic.villagers.VillagerWorldFixture();
        final java.util.List<int[]> door = java.util.List.of(new int[] {0, 64, 1}, new int[] {0, 65, 1});
        try (VillagerDatabase database = VillagerDatabase.open(this.folder.resolve(VillagerDatabase.FILE_NAME))) {
            final VillagerBarricadeLedger ledger = new VillagerBarricadeLedger();
            ledger.keepIn(database, Logger.getLogger("test"));
            assertTrue(ledger.adopt(world.world(), door, door.get(0), "minecraft:oak_planks", 10L));
            assertFalse(ledger.adopt(world.world(), door, door.get(1), "minecraft:oak_planks", 10L + VillagerBarricadeLedger.ADOPT_TICKS),
                "a game day on, nothing more is adopted");
            assertTrue(database.meta(VillagerBarricadeLedger.ADOPTED).isPresent());
            final VillagerBarricadeLedger restarted = new VillagerBarricadeLedger();
            restarted.keepIn(database, Logger.getLogger("test"));
            assertFalse(restarted.adopt(world.world(), door, door.get(1), "minecraft:oak_planks", 1L), "and not at the next enable");
            assertTrue(restarted.holds(world.world().getUID(), door.get(0), "minecraft:oak_planks"), "what was adopted stays on record");
        }
    }

    @Test
    void aSandstoneBarricadeInASandstoneHouseIsAdoptedAndEarthBeyondABuriedDoorIsNot() throws IOException {
        // villagers-review, 2026-11-15: the desert village's sandstone walls beside a doorway read as the ground round it.
        final ai.epic.villagers.VillagerWorldFixture world = new ai.epic.villagers.VillagerWorldFixture();
        final java.util.List<int[]> house = java.util.List.of(new int[] {0, 64, 1}, new int[] {0, 65, 1});
        world.set(0, 64, 0, org.bukkit.Material.OAK_DOOR);
        world.set(0, 65, 0, org.bukkit.Material.OAK_DOOR);
        for (int y = 64; y <= 66; y++) {
            world.set(1, y, 1, org.bukkit.Material.SANDSTONE);
            world.set(-1, y, 1, org.bukkit.Material.SANDSTONE);
        }
        world.set(0, 66, 1, org.bukkit.Material.SANDSTONE);
        // Beyond the door from the room: a buried door's earth.
        final java.util.List<int[]> buried = java.util.List.of(new int[] {10, 64, 1}, new int[] {10, 65, 1});
        world.set(10, 64, 0, org.bukkit.Material.SPRUCE_DOOR);
        world.set(10, 65, 0, org.bukkit.Material.SPRUCE_DOOR);
        world.set(10, 64, 2, org.bukkit.Material.DIRT);
        world.set(10, 65, 2, org.bukkit.Material.DIRT);
        try (VillagerDatabase database = VillagerDatabase.open(this.folder.resolve(VillagerDatabase.FILE_NAME))) {
            final VillagerBarricadeLedger ledger = new VillagerBarricadeLedger();
            ledger.keepIn(database, Logger.getLogger("test"));
            assertTrue(ledger.adopt(world.world(), house, house.get(0), "minecraft:sandstone", 1L), "the house's walls are no ground");
            assertTrue(ledger.adopt(world.world(), house, house.get(1), "minecraft:sandstone", 1L), "nor is its ceiling");
            assertFalse(ledger.adopt(world.world(), buried, buried.get(0), "minecraft:dirt", 1L), "earth beyond the door is ground");
            assertFalse(ledger.adopt(world.world(), buried, buried.get(1), "minecraft:dirt", 1L));
        }
    }

    @Test
    void theAdoptionEndsOnItsOwnClockWithNoDoorReadAfterItsStart() throws IOException {
        // Live 2026-11-15, b125579c: the mark was to be written at the next door read after the day, which might never come.
        try (VillagerDatabase database = VillagerDatabase.open(this.folder.resolve(VillagerDatabase.FILE_NAME))) {
            final VillagerBarricadeLedger ledger = new VillagerBarricadeLedger();
            ledger.keepIn(database, Logger.getLogger("test"));
            assertFalse(ledger.tick(5L));
            assertTrue(database.meta(VillagerBarricadeLedger.ADOPTED).isEmpty());
            assertTrue(ledger.tick(5L + VillagerBarricadeLedger.ADOPT_TICKS));
            assertTrue(database.meta(VillagerBarricadeLedger.ADOPTED).isPresent(), "a game day on, the mark is kept");
        }
    }

    @Test
    void aBuildingsOwnBlockIsNeverAdoptedButABarricadeOnRecordOutranksThePlan() throws IOException {
        // Live 2026-11-15, village 4: builders put back the planks beside a door that the barricade look kept breaking.
        final ai.epic.villagers.VillagerWorldFixture world = new ai.epic.villagers.VillagerWorldFixture();
        final java.util.List<int[]> door = java.util.List.of(new int[] {26, 68, -1331}, new int[] {26, 69, -1331});
        try (VillagerDatabase database = VillagerDatabase.open(this.folder.resolve(VillagerDatabase.FILE_NAME))) {
            final VillagerBarricadeLedger ledger = new VillagerBarricadeLedger();
            ledger.keepIn(database, Logger.getLogger("test"));
            final java.util.List<int[]> unrecorded = new java.util.ArrayList<>();
            ledger.structure(new VillagerBarricadeLedger.Structure() {
                @Override
                public boolean records(final UUID id, final int x, final int y, final int z) {
                    return x == 26 && z == -1331;
                }

                @Override
                public void unrecord(final UUID id, final int x, final int y, final int z) {
                    unrecorded.add(new int[] {x, y, z});
                }
            });
            assertFalse(ledger.adopt(world.world(), door, door.get(0), "minecraft:oak_planks", 1L), "the house's own planks, on no record");

            // villagers-review on aea99a9b: a barricade the village placed, in a plan captured while it stood, is still one.
            ledger.placed(world.world().getUID(), door.get(1), "minecraft:oak_planks");
            assertTrue(ledger.holds(world.world().getUID(), door.get(1), "minecraft:oak_planks"), "the record outranks the plan");
            assertEquals(1, unrecorded.size(), "and the plan leaves the cell out, so no builder puts the block back");
            assertEquals(69, unrecorded.getFirst()[1]);
        }
    }

    @Test
    void aBarricadeBlockAPlayerBrokeAndPutBackIsTheVillagesNoMore() {
        // villagers-review on bc8c28ff, the maintainer's rule on players' blocks: a player breaks the barricade at night and puts the
        // same block back; the record must not stand, or the morning break takes the player's block unasked.
        final ai.epic.villagers.VillagerWorldFixture world = new ai.epic.villagers.VillagerWorldFixture();
        final VillagerBarricadeLedger ledger = new VillagerBarricadeLedger();
        final int[] cell = {5, 64, 5};
        world.set(5, 64, 5, org.bukkit.Material.DIRT);
        ledger.placed(world.world().getUID(), cell, "minecraft:dirt");
        ledger.sweep(id -> world.world());
        assertTrue(ledger.holds(world.world().getUID(), cell, "minecraft:dirt"), "still standing: still the village's");
        world.set(5, 64, 5, org.bukkit.Material.AIR);
        ledger.sweep(id -> world.world());
        world.set(5, 64, 5, org.bukkit.Material.DIRT);
        assertFalse(ledger.holds(world.world().getUID(), cell, "minecraft:dirt"), "put back by a player: on record no more");
    }

    @Test
    void aCellBeingOpenedIsLeftToItsStepNotSaidGoneByTheSweep() {
        // 22:06 dawn on 5449ed98: some 30 cells were said gone by the sweep while their residents were opening them.
        final ai.epic.villagers.VillagerWorldFixture world = new ai.epic.villagers.VillagerWorldFixture();
        final VillagerBarricadeLedger ledger = new VillagerBarricadeLedger();
        final int[] cell = {5, 64, 5};
        world.set(5, 64, 5, org.bukkit.Material.DIRT);
        ledger.placed(world.world().getUID(), cell, "minecraft:dirt");
        ledger.opening(world.world().getUID(), cell);
        world.set(5, 64, 5, org.bukkit.Material.AIR);
        ledger.sweep(id -> world.world());
        world.set(5, 64, 5, org.bukkit.Material.DIRT);
        assertTrue(ledger.holds(world.world().getUID(), cell, "minecraft:dirt"), "left to the step under way");
        ledger.opened(world.world().getUID(), cell);
        world.set(5, 64, 5, org.bukkit.Material.AIR);
        ledger.sweep(id -> world.world());
        world.set(5, 64, 5, org.bukkit.Material.DIRT);
        assertFalse(ledger.holds(world.world().getUID(), cell, "minecraft:dirt"), "its step over, a gone block is read as gone");
    }

    @Test
    void whatAResidentPlacedIsHeldAcrossARestartUntilItIsBroken() throws IOException {
        final UUID world = UUID.randomUUID();
        final int[] cell = {10, 64, 3};
        try (VillagerDatabase database = VillagerDatabase.open(this.folder.resolve(VillagerDatabase.FILE_NAME))) {
            final VillagerBarricadeLedger ledger = new VillagerBarricadeLedger();
            ledger.keepIn(database, Logger.getLogger("test"));
            assertFalse(ledger.holds(world, cell, "minecraft:dirt"), "on no record");
            ledger.placed(world, cell, "minecraft:dirt");

            final VillagerBarricadeLedger restarted = new VillagerBarricadeLedger();
            restarted.keepIn(database, Logger.getLogger("test"));
            assertTrue(restarted.holds(world, cell, "minecraft:dirt"), "kept across a restart");
            assertTrue(restarted.holds(world, cell, "minecraft:grass_block"), "dirt grown over is still the barricade");
            assertFalse(restarted.holds(world, cell, "minecraft:oak_planks"), "another block is not what was placed");
            restarted.removed(world, cell);
            assertTrue(database.meta(VillagerBarricadeLedger.ADOPTED).isEmpty(), "the adoption lasts a game day from the first door read");

            final VillagerBarricadeLedger again = new VillagerBarricadeLedger();
            again.keepIn(database, Logger.getLogger("test"));
            assertFalse(again.holds(world, cell, "minecraft:dirt"), "broken, it is forgotten");
        }
    }
}
