package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.farm.VillagerGardenGround;
import java.util.Optional;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGardens} at a real village's size: a village of the widest reach, flat grass
 * throughout (about thirteen thousand garden cells, more than any village holds), is read in slices with no pass
 * taking long, and judged; a door keeps the cells round it clear; a column in an unloaded chunk ends the read.
 *
 * <p>The world here is a fake that answers at once, so these times leave out the cost of Paper's own block reads;
 * what a read costs a real server is measured on the test server, not here.</p>
 */
final class VillagerGardensTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private int doorX = Integer.MIN_VALUE;
    private int unloadedX = Integer.MIN_VALUE;
    private final VillagerQuarrySites.Ground flat = new VillagerQuarrySites.Ground() {
        @Override
        public Optional<Integer> surface(final World ignored, final int x, final int z) {
            return x == VillagerGardensTest.this.unloadedX ? Optional.empty() : Optional.of(70);
        }

        @Override
        public Optional<String> key(final World ignored, final int x, final int y, final int z) {
            if (y == 71 && x == VillagerGardensTest.this.doorX && z == 0) {
                return Optional.of("minecraft:oak_door");
            }
            return Optional.of(y == 70 ? "minecraft:grass_block" : y < 70 ? "minecraft:dirt" : "minecraft:air");
        }
    };

    private VillagerGardenGround.Judged read(final VillagerGardens gardens, final long[] slowestPassMillis) {
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.farmer);
        final String key = this.farmer.villageKey();
        final long deadline = System.nanoTime() + (this.unloadedX == Integer.MIN_VALUE ? 20_000_000_000L : 200_000_000L);
        for (long tick = 0; tick < 4_000L && gardens.judged(key).isEmpty(); tick += 10L) {
            if (tick >= 2_000L) {
                // The judging runs off this thread once the read is whole: give it time, as passes on a server would.
                if (System.nanoTime() > deadline) {
                    break;
                }
                tick -= 10L;
                java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
            }
            final long started = System.nanoTime();
            gardens.tick(tick, capture, village -> true, village -> 60.0D, village -> (x, z) -> false, village -> 122,
                village -> java.util.List.of(new int[] {this.farmer.villageCenter().getBlockX(), 0, this.farmer.villageCenter().getBlockX() + 5, 5}));
            slowestPassMillis[0] = Math.max(slowestPassMillis[0], (System.nanoTime() - started) / 1_000_000L);
        }
        return gardens.judged(key).orElse(null);
    }

    @Test
    void aVillageOfTheWidestReachIsReadInSlicesAndNoPassIsLong() {
        final long[] slowest = new long[1];
        final VillagerGardenGround.Judged judged = this.read(new VillagerGardens(this.flat, Logger.getLogger("test")), slowest);
        final int cells = judged.soil().size() + judged.waters().size();
        assertTrue(cells > 12_000, "the whole disc of 64 blocks: " + cells);
        assertEquals(0, judged.dry());
        assertTrue(slowest[0] < 1_000L, "slowest pass " + slowest[0] + " ms for " + cells + " cells");
    }

    @Test
    void aDoorKeepsTheCellsRoundItClear() {
        final long[] slowest = new long[1];
        final int all = this.read(new VillagerGardens(this.flat, Logger.getLogger("test")), slowest).soil().size();
        this.doorX = this.farmer.villageCenter().getBlockX();
        final VillagerGardenGround.Judged judged = this.read(new VillagerGardens(this.flat, Logger.getLogger("test")), slowest);
        final long near = java.util.stream.Stream.concat(judged.soil().stream(), judged.waters().stream().map(VillagerGardenGround.Water::cell))
            .filter(cell -> Math.abs(cell.x() - this.doorX) <= VillagerGardens.DOOR_CLEAR_BLOCKS && Math.abs(cell.z()) <= VillagerGardens.DOOR_CLEAR_BLOCKS)
            .count();
        assertEquals(0L, near, "no garden cell within two blocks of a door");
        assertTrue(judged.soil().size() < all + 30);
    }

    @Test
    void anUnloadedColumnEndsTheRead() {
        this.unloadedX = this.farmer.villageCenter().getBlockX();
        assertEquals(null, this.read(new VillagerGardens(this.flat, Logger.getLogger("test")), new long[1]));
    }
}
