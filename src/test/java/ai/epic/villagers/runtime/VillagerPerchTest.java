package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerPerch} on built ground: a body on a roof four above flat ground is on a perch and
 * its way down is a drop of four that costs one health, the landing nearest the point given; a roof with a stair
 * of steps down, or a ladder, or open flat ground, is ground with a way on, and so is a fenced pen with a gate; a roof seven up has no way down within
 * six and its lowest edge is told; a landing on farmland, magma or another closed perch is not taken; water two
 * deep with a shore beside it is a landing that costs nothing; ground not read is no perch; and a roof as large as
 * a village house is read within the bounds.
 */
final class VillagerPerchTest {
    private final Map<String, String> blocks = new HashMap<>();
    private int floor = 63;
    private boolean unread;

    private Optional<String> key(final int x, final int y, final int z) {
        if (this.unread && x == 40) {
            return Optional.empty();
        }
        return Optional.of(this.blocks.getOrDefault(x + "," + y + "," + z, y <= this.floor ? "minecraft:stone" : "minecraft:air"));
    }

    private void box(final int x0, final int z0, final int x1, final int z1, final int y0, final int y1, final String block) {
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                for (int y = y0; y <= y1; y++) {
                    this.blocks.put(x + "," + y + "," + z, block);
                }
            }
        }
    }

    private VillagerPerch.Read read(final int x, final int y, final int z) {
        return VillagerPerch.read(this::key, x, y, z, 100, 0);
    }

    @Test
    void aRoofFourUpIsAPerchWithADropThatCostsOne() {
        // A house 5 by 5, its roof's top at y 67: a body on it stands at y 68, four above the ground at 64.
        this.box(0, 0, 4, 4, 64, 67, "minecraft:sandstone");
        final VillagerPerch.Read read = this.read(2, 68, 2);
        assertTrue(read.perch());
        assertEquals(25, read.places());
        assertEquals(4, read.lowestEdge());
        final VillagerPerch.Landing landing = read.landing().orElseThrow();
        assertEquals(4, landing.drop());
        assertEquals(1, landing.cost());
        assertEquals(64, landing.y());
        assertEquals(5, landing.x(), "the side nearest the point given");
    }

    @Test
    void aFieldOfWheatIsGroundWithAWayOn() {
        // Live 2026-11-14: Greenhollow's Maya, on farmland among wheat, was read as a one-place perch: crops were walls.
        this.box(0, 0, 40, 40, 64, 64, "minecraft:farmland");
        this.box(0, 0, 40, 40, 65, 65, "minecraft:wheat");
        assertFalse(this.read(20, 65, 20).perch());
    }

    @Test
    void noDropDestinationLandsOnFlowerPotsAlongThePreferredEdge() {
        this.box(0, 0, 4, 4, 64, 67, "minecraft:sandstone");
        this.box(5, 0, 5, 4, 63, 63, "minecraft:potted_dead_bush");
        final var landing = this.read(2, 68, 2).landing().orElseThrow();
        assertFalse(landing.x()==5&&landing.z()>=0&&landing.z()<=4,
            "a shallow fixture cannot be selected as the landing support");
    }

    @Test
    void aPocketUnderLeavesAtHeadHeightIsNoPerch() {
        // Live 2026-11-15, the desert village: Leon stood at -830,74,602 under the jungle tree he felled, ground on every side
        // at his feet and leaves at his head on three sides, the log on the fourth; he was read as on a one-place perch and
        // waited an hour for a block to stand on.
        this.box(-3, -3, 3, 3, 65, 65, "minecraft:jungle_leaves");
        this.blocks.put("0,65,0", "minecraft:air");
        this.box(1, 0, 1, 0, 64, 67, "minecraft:jungle_log");
        assertFalse(this.read(0, 64, 0).perch(), "the leaves are broken to go on");
    }

    @Test
    void groundWithAWayOnIsNoPerch() {
        assertFalse(this.read(0, 64, 0).perch(), "open flat ground");
        this.box(0, 0, 4, 4, 64, 67, "minecraft:sandstone");
        // Steps down one side: 67, 66, 65 beside the roof.
        this.box(5, 2, 5, 2, 64, 66, "minecraft:sandstone");
        this.box(6, 2, 6, 2, 64, 65, "minecraft:sandstone");
        this.box(7, 2, 7, 2, 64, 64, "minecraft:sandstone");
        assertFalse(this.read(2, 68, 2).perch(), "a stair of steps");
        this.blocks.clear();
        this.box(0, 0, 4, 4, 64, 67, "minecraft:sandstone");
        this.blocks.put("5,68,2", "minecraft:ladder");
        assertFalse(this.read(2, 68, 2).perch(), "a ladder at its edge");
        this.blocks.clear();
        // Live 2026-11-29 on the test server: Stonefield's sheep pen, five by five inside a fence ring with one gate.
        this.box(-1, -1, 5, 5, 64, 64, "minecraft:oak_fence");
        this.box(0, 0, 4, 4, 64, 64, "minecraft:air");
        final VillagerPerch.Read penned = this.read(2, 64, 2);
        assertTrue(penned.perch() && penned.places() == 25 && penned.landing().isEmpty(), "a ring of fence with no gate closes it");
        this.blocks.put("2,64,-1", "minecraft:oak_fence_gate[facing=south,in_wall=false,open=false,powered=false]");
        assertFalse(this.read(2, 64, 2).perch(), "a pen's gate is a way on, as a door is");
        this.blocks.clear();
        this.box(0, 0, 4, 4, 64, 67, "minecraft:sandstone");
        this.unread = true;
        assertFalse(VillagerPerch.read(this::key, 39, 64, 0, 0, 0).perch(), "ground not read");
    }

    @Test
    void aRoofSevenUpHasNoWayDownWithinSix() {
        this.box(0, 0, 4, 4, 64, 70, "minecraft:sandstone");
        final VillagerPerch.Read read = this.read(2, 71, 2);
        assertTrue(read.perch());
        assertTrue(read.landing().isEmpty());
        assertEquals(7, read.lowestEdge(), "what would help is a block to stand on");
        assertEquals(7, read.beyond().orElseThrow().drop(), "one block at its foot would bring it within six");
    }

    @Test
    void aLandingOnFarmlandMagmaOrAnotherPerchIsNotTaken() {
        this.box(0, 0, 0, 0, 64, 67, "minecraft:sandstone");
        // Round the pillar: farmland east, magma west, another pillar's top south; plain ground north.
        this.blocks.put("1,63,0", "minecraft:farmland");
        this.blocks.put("-1,63,0", "minecraft:magma_block");
        final VillagerPerch.Landing landing = this.read(0, 68, 0).landing().orElseThrow();
        assertTrue(landing.x() == 0 && Math.abs(landing.z()) == 1, "north or south, on plain ground: " + landing);
        // A pit 12 deep all round but for one cell four below, itself a pillar's top: no way down.
        this.blocks.clear();
        this.floor = 50;
        this.box(0, 0, 0, 0, 51, 67, "minecraft:sandstone");
        this.box(1, 0, 1, 0, 51, 63, "minecraft:sandstone");
        final VillagerPerch.Read read = this.read(0, 68, 0);
        assertTrue(read.perch());
        assertTrue(read.landing().isEmpty(), "the only ledge within six is a perch again");
        assertEquals(4, read.lowestEdge());
    }

    @Test
    void deepWaterWithAShoreCostsNothing() {
        this.floor = 50;
        this.box(0, 0, 0, 0, 51, 67, "minecraft:sandstone");
        // A lake whose surface lies six below the body, four deep, with a bank four off.
        this.box(-8, -8, 8, 8, 59, 62, "minecraft:water");
        this.box(0, 0, 0, 0, 51, 67, "minecraft:sandstone");
        this.box(4, -8, 8, 8, 51, 62, "minecraft:stone");
        final VillagerPerch.Landing landing = this.read(0, 68, 0).landing().orElseThrow();
        assertTrue(landing.water());
        assertEquals(0, landing.cost());
    }

    @Test
    void aRoofTheSizeOfAVillageHouseIsReadWithinItsBounds() {
        // 15 by 15, the largest plains house and more: 225 places, under the 256 at which a spread is ground with a way on.
        this.box(0, 0, 14, 14, 64, 67, "minecraft:sandstone");
        final VillagerPerch.Read read = this.read(7, 68, 7);
        assertTrue(read.perch());
        assertEquals(225, read.places());
        // 17 by 17 is taken for ground: 289 places.
        this.blocks.clear();
        this.box(0, 0, 16, 16, 64, 67, "minecraft:sandstone");
        assertFalse(this.read(8, 68, 8).perch());
    }
}
