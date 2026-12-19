package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDigOutGoal}: the nearest ground above a trapped body is its goal, the lowest rise
 * first, but never a roof, a wall top or a fence beside a house, however low; a resident sealed twelve under its village
 * finds the ground above, but not ground beyond the stair's reach; and with no natural ground in reach there is none.
 */
final class VillagerDigOutGoalTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    /** Each column's top block, x then z, and its key; dirt at 66 everywhere else. */
    private final Map<String, Integer> tops = new HashMap<>();
    private final Map<String, String> keys = new HashMap<>();
    private final VillagerDigOutGoal goal = new VillagerDigOutGoal(new VillagerQuarrySites.Ground() {
        @Override
        public Optional<Integer> surface(final World w, final int x, final int z) {
            return Optional.of(VillagerDigOutGoalTest.this.tops.getOrDefault(x + "," + z, 66));
        }

        @Override
        public Optional<String> key(final World w, final int x, final int y, final int z) {
            final int top = VillagerDigOutGoalTest.this.tops.getOrDefault(x + "," + z, 66);
            return Optional.of(y > top ? "minecraft:air"
                : y == top ? VillagerDigOutGoalTest.this.keys.getOrDefault(x + "," + z, "minecraft:dirt") : "minecraft:dirt");
        }
    });

    @Test
    void aRoofBesideTheTrapIsNoGoalHoweverLow() {
        // villagers-review on 5d6cd02: beside a house the heightmap's top is a roof, a wall top or a fence.
        final Location at = new Location(this.world.world(), 0.5D, 64.0D, 0.5D);
        this.tops.put("1,0", 64);
        this.keys.put("1,0", "minecraft:oak_stairs");
        this.tops.put("0,1", 64);
        this.keys.put("0,1", "minecraft:oak_fence");
        this.tops.put("-1,0", 64);
        this.keys.put("-1,0", "minecraft:cobblestone_wall");
        final Location found = this.goal.find(this.world.world(), at, at).orElseThrow();
        assertEquals(67.0D, found.getY(), "the ground two up, not the roof, fence or wall a block up");

        this.tops.put("2,0", 64);
        this.keys.put("2,0", "minecraft:grass_block");
        final Location ground = this.goal.find(this.world.world(), at, at).orElseThrow();
        assertEquals(java.util.List.of(2.5D, 65.0D), java.util.List.of(ground.getX(), ground.getY()), "natural ground a block up wins");
    }

    @Test
    void aResidentSealedTwelveUnderItsVillageDigsOutToTheGroundAboveButNotPastAStairsReach() {
        // "Dig out, natural ground", after Firholt's Hope was sealed about twelve under the surface.
        final Location sealed = new Location(this.world.world(), 0.5D, 54.0D, 0.5D);
        final Location home = new Location(this.world.world(), 36.5D, 67.0D, 0.5D);
        final Location found = this.goal.find(this.world.world(), sealed, home).orElseThrow();
        assertEquals(67.0D, found.getY(), "the dirt ground at 66, thirteen above the body's feet");
        // Live 2026-11-29 on the test server: a ledge two up inside Hope's basin was chosen twice; its rim leads home.
        this.tops.put("1,0", 55);
        assertEquals(67.0D, this.goal.find(this.world.world(), sealed, home).orElseThrow().getY(), "the rim level with home, not the ledge");
        assertEquals(56.0D, this.goal.find(this.world.world(), sealed, sealed).orElseThrow().getY(), "with nowhere higher to go, the lowest rise");
        this.tops.remove("1,0");
        final Location deeper = new Location(this.world.world(), 0.5D, 66.0D - VillagerDigOutGoal.RIM_BLOCKS - 1, 0.5D);
        assertTrue(this.goal.find(this.world.world(), deeper, home).isEmpty(), "ground beyond the stair's reach is no goal");
    }

    @Test
    void noNaturalGroundInReachIsNoGoal() {
        final Location at = new Location(this.world.world(), 0.5D, 64.0D, 0.5D);
        for (int dx = -VillagerDigOutGoal.REACH_BLOCKS; dx <= VillagerDigOutGoal.REACH_BLOCKS; dx++) {
            for (int dz = -VillagerDigOutGoal.REACH_BLOCKS; dz <= VillagerDigOutGoal.REACH_BLOCKS; dz++) {
                this.keys.put(dx + "," + dz, "minecraft:oak_planks");
            }
        }
        assertTrue(this.goal.find(this.world.world(), at, at).isEmpty(), "planks everywhere: a building's floor or roof");
        assertTrue(VillagerDigOutGoal.naturalGround("minecraft:sand") && VillagerDigOutGoal.naturalGround("minecraft:dirt_path")
            && !VillagerDigOutGoal.naturalGround("minecraft:oak_fence_gate"));
    }
}
