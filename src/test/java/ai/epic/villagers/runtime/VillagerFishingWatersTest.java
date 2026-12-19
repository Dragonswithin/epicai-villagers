package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import java.util.List;
import java.util.Optional;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/** Exercises the ordered water and bank selection through {@link VillagerFishingWaters#find}.
 * The terrain changes between searches. Counting height reads at radius zero isolates water classification
 * from the native dry-bank checks exercised by the same selector at radius four.
 */
final class VillagerFishingWatersTest {
    @Test
    void theSameCenterNeedsNineWaterTopsAndAFullSquareStartsItsBankOutside() {
        final var world = new VillagerWorldFixture();
        final var center = new Location(world.world(), 0.5D, 64, 0.5D);
        final int[] surfaceReads = {0};
        final var observed = new VillagerQuarrySites.Ground() {
            @Override public Optional<Integer> surface(World w, int x, int z) {
                surfaceReads[0]++;
                // The missing corner becomes readable when the full pond is prepared below.
                if (x == -2 && z == -2 && w.getBlockAt(x, 63, z).getType() != Material.WATER) {
                    return Optional.empty();
                }
                return Optional.of(63);
            }
            @Override public Optional<String> key(World w, int x, int y, int z) {
                return Optional.of(w.getBlockAt(x, y, z).getType().getKey().toString());
            }
        };
        final var waters = new VillagerFishingWaters(observed);
        // Only the center is two deep, so a wider search cannot choose a different water cell.
        world.set(0, 62, 0, Material.WATER);
        for (int wet : List.of(8, 9, 25)) {
            for (int x = -4; x <= 4; x++) {
                for (int z = -4; z <= 4; z++) {
                    final int index = (x + 2) * 5 + z + 2;
                    final boolean water = Math.abs(x) <= 2 && Math.abs(z) <= 2
                        && (wet == 25 || (x == 0 && z == 0) || (index > 0 && index < wet));
                    world.set(x, 63, z, water ? Material.WATER : Material.GRASS_BLOCK);
                }
            }
            // Radius zero isolates one spot and contains no possible bank. Count its actual height reads.
            surfaceReads[0] = 0;
            assertTrue(waters.find(center, 0, null).isEmpty());
            assertEquals(wet == 9 ? 10 : 25, surfaceReads[0], "surface reads at " + wet + " water tops");
            final var spot = waters.find(center, 4, null);
            assertEquals(wet >= 9, spot.isPresent());
            if (spot.isPresent()) {
                final var selected = spot.orElseThrow();
                assertEquals(0, selected.x());
                assertEquals(0, selected.z());
                final var bank = selected.bank();
                assertEquals(wet == 25 ? 3 : 2, Math.max(Math.abs(bank.x()), Math.abs(bank.z())));
                assertEquals(Material.GRASS_BLOCK, world.world().getBlockAt(bank.x(), bank.y() - 1, bank.z()).getType());
            }
        }
    }
}
