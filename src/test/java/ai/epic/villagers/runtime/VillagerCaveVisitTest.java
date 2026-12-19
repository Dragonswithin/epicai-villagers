package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.mining.VillagerQuarryLayout;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Exercises {@link VillagerCaveVisit}, the maintainer's cave rule of 2026-12-01: "place blocks for a safe drop into the cave, run back
 * out and block the tunnel at the start of the cave if attacked, and explore and light up the cave if not attacked". The
 * ground is a map of blocks; anything unnamed is stone. Live 2026-12-01 on the test server Greywell's tunnel ended at cut 15, "its
 * floor at -574,96,631 is open", a cave below, and no iron was dug.
 */
final class VillagerCaveVisitTest {
    private final Map<String, String> blocks = new HashMap<>();
    private final VillagerQuarrySites.Ground ground = new VillagerQuarrySites.Ground() {
        @Override public Optional<Integer> surface(final World world, final int x, final int z) {
            return Optional.of(100);
        }

        @Override public Optional<String> key(final World world, final int x, final int y, final int z) {
            return Optional.of(VillagerCaveVisitTest.this.blocks.getOrDefault(x + "," + y + "," + z, "minecraft:stone"));
        }
    };
    private final VillagerQuarryLayout.Cell hole = new VillagerQuarryLayout.Cell(0, 95, 0, VillagerQuarryLayout.Part.BRANCH);

    private void air(final int fromY, final int toY) {
        for (int y = fromY; y <= toY; y++) {
            this.blocks.put("0," + y + ",0", "minecraft:air");
        }
    }

    @Test
    void aMinerDropsIntoTheCaveLightsItAndExploresIt() {
        this.air(88, 95);
        final VillagerCaveVisit visit = new VillagerCaveVisit();
        final var down = assertInstanceOf(VillagerCaveVisit.Step.Descend.class, visit.next("v", this.ground, null, this.hole, cell -> false));
        assertEquals(88, down.landing().y(), "the cave floor, seven below the hole");
        assertFalse(visit.in("v"));
        visit.descended("v");
        assertTrue(visit.in("v"));
        assertInstanceOf(VillagerCaveVisit.Step.Light.class, visit.next("v", this.ground, null, this.hole, cell -> false));
        assertInstanceOf(VillagerCaveVisit.Step.Explore.class, visit.next("v", this.ground, null, this.hole, cell -> false), "lit once");
    }

    @Test
    void attackedInTheCaveItRunsBackAndBlocksTheCavesStart() {
        this.air(88, 95);
        final VillagerCaveVisit visit = new VillagerCaveVisit();
        visit.next("v", this.ground, null, this.hole, cell -> false);
        visit.attacked("v");
        assertFalse(visit.retreating("v"), "not attacked before it is down");
        visit.descended("v");
        visit.attacked("v");
        assertInstanceOf(VillagerCaveVisit.Step.Retreat.class, visit.next("v", this.ground, null, this.hole, cell -> false));
        visit.back("v");
        final var seal = assertInstanceOf(VillagerCaveVisit.Step.Seal.class, visit.next("v", this.ground, null, this.hole, cell -> false));
        assertEquals(List.of(this.hole), seal.cells(), "the hole in the tunnel floor");
        this.blocks.put("0,95,0", "minecraft:cobblestone");
        assertTrue(assertInstanceOf(VillagerCaveVisit.Step.Seal.class, visit.next("v", this.ground, null, this.hole, cell -> false))
            .cells().isEmpty(), "blocked: the tunnel ends");

        final VillagerCaveVisit beside = new VillagerCaveVisit();
        this.air(88, 97);
        beside.next("w", this.ground, null, this.hole, this::isHole);
        beside.descended("w");
        beside.attacked("w");
        beside.back("w");
        assertEquals(2, assertInstanceOf(VillagerCaveVisit.Step.Seal.class, beside.next("w", this.ground, null, this.hole, this::isHole))
            .cells().size(), "an open tunnel cell beside the cave: its feet and head");
    }

    private boolean isHole(final VillagerQuarryLayout.Cell cell) {
        return cell.x() == this.hole.x() && cell.y() == this.hole.y() && cell.z() == this.hole.z();
    }

    @Test
    void aCaveBesideTheTunnelIsEnteredFromTheOpenSideNotTheTunnelFloor() {
        // Live on the test server 2026-12-03 Caleb's cave at -586,101,644 lay beside the tunnel; the scan down from the tunnel cell met
        // the tunnel's own floor and the visit was given up unsaid.
        final VillagerQuarryLayout.Cell behind = new VillagerQuarryLayout.Cell(-1, 95, 0, VillagerQuarryLayout.Part.BRANCH);
        this.blocks.put("0,95,0", "minecraft:air");
        this.blocks.put("0,96,0", "minecraft:air");
        this.blocks.put("-1,95,0", "minecraft:air");
        this.blocks.put("-1,96,0", "minecraft:air");
        for (int y = 90; y <= 97; y++) {
            this.blocks.put("0," + y + ",1", "minecraft:air");
        }
        final java.util.function.Predicate<VillagerQuarryLayout.Cell> tunnel = cell -> this.isHole(cell)
            || cell.x() == behind.x() && cell.y() == behind.y() && cell.z() == behind.z();
        assertTrue(VillagerCaveVisit.landing(this.ground, null, this.hole).isEmpty(), "straight down meets the tunnel floor");
        final var down = assertInstanceOf(VillagerCaveVisit.Step.Descend.class,
            new VillagerCaveVisit().next("v", this.ground, null, this.hole, tunnel));
        assertEquals(new VillagerQuarryLayout.Cell(0, 90, 1, this.hole.part()), down.landing(), "the cave's floor beside, not the tunnel behind");
    }

    @Test
    void aDropOntoWaterOrLavaOrNoFloorAndThreeFailedDescentsGiveTheVisitUp() {
        this.air(70, 95);
        assertTrue(VillagerCaveVisit.landing(this.ground, null, this.hole).isEmpty(), "no floor within the scan");
        this.blocks.clear();
        this.air(90, 95);
        this.blocks.put("0,90,0", "minecraft:lava");
        assertTrue(VillagerCaveVisit.landing(this.ground, null, this.hole).isEmpty(), "lava below");
        this.blocks.clear();
        this.air(88, 95);
        final VillagerCaveVisit visit = new VillagerCaveVisit();
        for (int tries = 0; tries < VillagerCaveVisit.DESCENT_TRIES; tries++) {
            assertInstanceOf(VillagerCaveVisit.Step.Descend.class, visit.next("v", this.ground, null, this.hole, cell -> false));
            visit.descentFailed("v");
        }
        assertInstanceOf(VillagerCaveVisit.Step.GivenUp.class, visit.next("v", this.ground, null, this.hole, cell -> false));
    }
}
