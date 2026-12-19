package ai.epic.villagers.wall;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerWallPlanner}: on flat ground every column is built one above the
 * ground with a light every 8 wall columns and none on a gate; a lake across the outline bends the
 * wall inward to its shore, and so does a narrow but deep channel, while a shallow stream is filled
 * under; ground far below the center is
 * skipped as below a cliff, a gentle slope is followed, every side keeps a gate on built ground,
 * and ground never generated is skipped; and columns not read yet are named
 * missing, with no plan.
 */
final class VillagerWallPlannerTest {
    private static final VillagerWallPlanner.Ground FLAT = new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.LAND, 64, 64);

    @Test
    void nearbyColumnsSpreadOverTheHash() {
        // Live 2026-12-03 on the test server: the record's own hash gave a ring's columns few values, and probing sets of them took a
        // fifth of the server thread.
        final java.util.Set<Integer> hashes = new java.util.HashSet<>();
        for (int x = -760; x < -600; x++) {
            for (int z = 640; z < 800; z++) {
                hashes.add(new VillagerWallPlanner.Cell(x, z).hashCode());
            }
        }
        org.junit.jupiter.api.Assertions.assertEquals(160 * 160, hashes.size());
        org.junit.jupiter.api.Assertions.assertEquals(new VillagerWallPlanner.Cell(3, -4), new VillagerWallPlanner.Cell(3, -4));
        org.junit.jupiter.api.Assertions.assertEquals(new VillagerWallPlanner.Cell(3, -4).hashCode(),
            new VillagerWallPlanner.Cell(3, -4).hashCode());
    }

    @Test
    void flatGroundBuildsEveryColumnWithALightEveryEighthWallColumn() {
        final VillagerWallLayout.Outline outline = VillagerWallLayout.layOut(VillagerWallShape.SQUARE, new Random(1L), 0.0D, 0.0D, 20.0D);
        final VillagerWallPlan plan = VillagerWallPlanner.plan(outline, VillagerWallPalette.PLAINS, 0, 0, (x, z) -> FLAT).plan().orElseThrow();

        assertEquals(outline.columns().size(), plan.columns().size());
        assertTrue(plan.columns().stream().allMatch(column -> column.baseY() == 65));
        assertEquals(4, plan.gates());
        assertEquals(0, plan.skipped());
        assertTrue(plan.columns().stream().noneMatch(column -> column.kind() == VillagerWallPlan.Kind.GATE && column.light()));
        final long walls = plan.columns().stream().filter(column -> column.kind() == VillagerWallPlan.Kind.WALL).count();
        assertEquals(walls / VillagerWallPlanner.LIGHT_SPACING, plan.lights());
        assertEquals(2 * (int) walls, plan.baseBlocks());
        assertEquals(plan.columns().size(), plan.topBlocks());
    }

    @Test
    void aLakeBendsTheWallInwardAStreamIsFilledAndACliffEndsIt() {
        final VillagerWallLayout.Outline outline = VillagerWallLayout.layOut(VillagerWallShape.SQUARE, new Random(1L), 0.0D, 0.0D, 20.0D);
        final VillagerWallPlan plan = VillagerWallPlanner.plan(outline, VillagerWallPalette.PLAINS, 0, 0, (x, z) -> {
            if (x >= 17) {
                return new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.WATER, 60, 63);
            }
            if (z <= -20 && x == -3) {
                return new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.WATER, 62, 63);
            }
            if (z >= 20 && x < -10) {
                return new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.LAND, 40, 40);
            }
            return FLAT;
        }).plan().orElseThrow();

        assertTrue(plan.columns().stream().noneMatch(column -> column.x() >= 17), "a column stands in the lake");
        assertTrue(plan.columns().stream().anyMatch(column -> column.x() == 16));
        assertTrue(plan.columns().stream().anyMatch(column -> column.x() == -3 && column.fillBelow() == 1 && column.baseY() == 64));
        assertTrue(plan.skipped() > 0);
        assertTrue(plan.columns().stream().filter(column -> column.kind() == VillagerWallPlan.Kind.SKIPPED)
            .allMatch(column -> column.z() >= 20 && column.x() < -10));
        final VillagerWallPlanner.Result unread = VillagerWallPlanner.plan(outline, VillagerWallPalette.PLAINS, 0, 0,
            (x, z) -> new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.UNKNOWN, 0, 0));
        assertTrue(unread.plan().isEmpty());
        assertEquals(outline.columns().size() + 1, unread.missing().size());
        final VillagerWallPlan gap = VillagerWallPlanner.plan(outline, VillagerWallPalette.PLAINS, 0, 0,
            (x, z) -> x > 10 ? new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.UNREAD, 0, 0) : FLAT).plan().orElseThrow();
        assertTrue(gap.columns().stream().filter(column -> column.x() > 10)
            .allMatch(column -> column.kind() == VillagerWallPlan.Kind.SKIPPED));
    }

    @Test
    void aGentleSlopeIsFollowedAndEverySideKeepsAGateOnBuiltGround() {
        final VillagerWallLayout.Outline outline = VillagerWallLayout.layOut(VillagerWallShape.SQUARE, new Random(1L), 0.0D, 0.0D, 20.0D);
        final VillagerWallPlan slope = VillagerWallPlanner.plan(outline, VillagerWallPalette.PLAINS, 0, 0, (x, z) -> {
            final int y = 64 - Math.max(0, Math.abs(x) - 4) / 2 - Math.max(0, Math.abs(z) - 4) / 2;
            return new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.LAND, x == 0 && z == 0 ? 64 : y, y);
        }).plan().orElseThrow();
        assertEquals(0, slope.skipped());

        final VillagerWallPlan cliff = VillagerWallPlanner.plan(outline, VillagerWallPalette.PLAINS, 0, 0,
            (x, z) -> z <= -20 && Math.abs(x) < 6 ? new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.LAND, 40, 40) : FLAT
        ).plan().orElseThrow();
        assertEquals(4, cliff.gates());
        assertTrue(cliff.columns().stream().filter(column -> column.kind() == VillagerWallPlan.Kind.GATE)
            .noneMatch(column -> column.z() <= -20 && Math.abs(column.x()) < 6));
    }

    @Test
    void aNarrowButDeepChannelBendsTheWallInsteadOfFillingIt() {
        final VillagerWallLayout.Outline outline = VillagerWallLayout.layOut(VillagerWallShape.SQUARE, new Random(1L), 0.0D, 0.0D, 20.0D);
        final VillagerWallPlan plan = VillagerWallPlanner.plan(outline, VillagerWallPalette.PLAINS, 0, 0, (x, z) ->
            z <= -18 && Math.abs(x) <= 1 ? new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.WATER, 50, 63) : FLAT
        ).plan().orElseThrow();
        assertTrue(plan.columns().stream().allMatch(column -> column.fillBelow() <= VillagerWallPlanner.MAXIMUM_FILL_BLOCKS));
        assertTrue(plan.columns().stream().noneMatch(column -> column.z() <= -18 && Math.abs(column.x()) <= 1));
    }

    @Test
    void palettesFollowTheBiome() {
        assertEquals(VillagerWallPalette.SNOWY, VillagerWallPalette.of("minecraft:snowy_plains"));
        assertEquals(VillagerWallPalette.DESERT, VillagerWallPalette.of("minecraft:desert"));
        assertEquals(VillagerWallPalette.SAVANNA, VillagerWallPalette.of("minecraft:savanna_plateau"));
        assertEquals(VillagerWallPalette.TAIGA, VillagerWallPalette.of("minecraft:old_growth_spruce_taiga"));
        assertEquals(VillagerWallPalette.SNOWY, VillagerWallPalette.of("minecraft:snowy_taiga"));
        assertEquals(VillagerWallPalette.PLAINS, VillagerWallPalette.of("minecraft:meadow"));
    }
}
