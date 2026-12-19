package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerShutDoors}: a door with a barricade block at either height on one
 * side along its way through is found, door height first; one filled with other blocks, or a door
 * beyond reach of the bed, is not; the door of a long room, nine blocks from the bed, is.
 * Ordered batch reads cover the same available cells as separate searches. Their chunk checks,
 * including cross-chunk doorway sides, are exercised through unload, reload and physical changes.
 */
final class VillagerShutDoorsTest {
    private final List<String> reads = new ArrayList<>();
    private final Map<String, BlockFace> doors = new HashMap<>();
    private final Map<String, String> blocks = new HashMap<>();
    private final VillagerShutDoors shut = new VillagerShutDoors(new VillagerShutDoors.Cells() {
        @Override
        public Optional<BlockFace> doorFacing(final World world, final int x, final int y, final int z) {
            reads.add(x + "," + y + "," + z);
            return Optional.ofNullable(VillagerShutDoorsTest.this.doors.get(x + "," + y + "," + z));
        }

        @Override
        public String key(final World world, final int x, final int y, final int z) {
            return VillagerShutDoorsTest.this.blocks.getOrDefault(x + "," + y + "," + z, "minecraft:air");
        }
    }, Stream.of("minecraft:dirt", "minecraft:oak_planks"));

    @Test
    void overlappingChestsAndBedsReadEachDoorCandidateOnceInOriginalOrder() {
        final List<int[]> points = List.of(new int[] {-1, 64, 0}, new int[] {-1, 64, 0},
            new int[] {0, 64, 0}, new int[] {0, 65, 0}, new int[] {20, -1, 0});
        doors.put("-13,62,-12", BlockFace.EAST);
        blocks.put("-12,62,-12", "minecraft:dirt");
        blocks.put("-14,63,-12", "minecraft:oak_planks");
        doors.put("12,65,12", BlockFace.WEST);
        blocks.put("13,65,12", "minecraft:dirt");
        doors.put("0,67,-1", BlockFace.SOUTH);
        blocks.put("0,68,0", "minecraft:dirt");
        doors.put("32,-3,12", BlockFace.NORTH);
        blocks.put("32,-3,13", "minecraft:oak_planks");

        final var originalDoors = new LinkedHashSet<String>();
        for (int[] point : points) {
            shut.near(null, point[0], point[1], point[2]).forEach(pair ->
                originalDoors.add(VillagerBarricade.index(pair.getFirst()) + "/" + VillagerBarricade.index(pair.getLast())));
        }
        assertEquals(5, originalDoors.size());
        assertEquals(15_625, reads.size());
        final var originalCells = new LinkedHashSet<>(reads);
        assertEquals(7_000, originalCells.size());
        reads.clear();

        final var found = shut.nearPoints(null, points);
        assertEquals(List.copyOf(originalCells), reads);
        assertEquals(List.copyOf(originalDoors), found.stream().map(pair ->
            VillagerBarricade.index(pair.getFirst()) + "/" + VillagerBarricade.index(pair.getLast())).toList());

        blocks.clear();
        blocks.put("12,65,11", "minecraft:dirt");
        doors.put("12,64,11", BlockFace.WEST);
        blocks.put("11,65,11", "minecraft:dirt");
        final var changed = shut.nearPoints(null, points);
        assertEquals(List.of("11,64,11"), changed.stream().map(pair -> VillagerBarricade.index(pair.getFirst())).toList());
    }

    @Test
    void aRoutineSurveyChecksEachChunkOnceAndRechecksBoundariesAndChangesOnTheNextCall() {
        final var unloaded = new java.util.HashSet<String>();
        final var chunks = new java.util.ArrayList<String>();
        final var candidates = new java.util.ArrayList<String>();
        final var singles = new java.util.ArrayList<String>();
        final var sideReads = new java.util.ArrayList<String>();
        final var cells = new VillagerShutDoors.Cells() {
            @Override public boolean surveyChunkLoaded(World world, int cx, int cz) {
                String key = cx + "," + cz;
                chunks.add(key);
                return !unloaded.contains(key);
            }
            @Override public Optional<BlockFace> doorFacing(World world, int x, int y, int z) {
                singles.add(x + "," + y + "," + z);
                return unloaded.contains((x >> 4) + "," + (z >> 4))
                    ? Optional.empty() : Optional.ofNullable(doors.get(x + "," + y + "," + z));
            }
            @Override public Optional<BlockFace> loadedDoorFacing(World world, int x, int y, int z) {
                assertTrue(!unloaded.contains((x >> 4) + "," + (z >> 4)), "unloaded candidate reached material read");
                final String cell = x + "," + y + "," + z;
                candidates.add(cell);
                return Optional.ofNullable(doors.get(cell));
            }
            @Override public String key(World world, int x, int y, int z) {
                final String key = x + "," + y + "," + z;
                sideReads.add(key);
                return unloaded.contains((x >> 4) + "," + (z >> 4)) ? "" : blocks.getOrDefault(key, "minecraft:air");
            }
        };
        final var scan = new VillagerShutDoors(cells, Stream.of("minecraft:dirt"));
        final List<int[]> points = List.of(new int[] {-1,63,0}, new int[] {1,65,0}, new int[] {-1,63,0});
        doors.put("-1,64,0", BlockFace.EAST);
        blocks.put("0,64,0", "minecraft:dirt");
        final var pair = List.of("0,64,0");
        assertEquals(pair, scan.nearPoints(null, points).stream().map(found -> VillagerBarricade.index(found.getFirst())).toList());
        assertEquals(4, chunks.size(), "two vertical height bands share one check of each horizontal chunk");
        assertEquals(java.util.Set.of("-1,-1","-1,0","0,-1","0,0"), java.util.Set.copyOf(chunks));
        assertEquals(candidates.size(), new LinkedHashSet<>(candidates).size());
        final var full = List.copyOf(candidates);
        unloaded.add("0,0");
        chunks.clear();
        candidates.clear();
        sideReads.clear();
        assertTrue(scan.nearPoints(null, points).isEmpty(), "the door is loaded but its east barricade is in an unreadable chunk");
        assertEquals(4, chunks.size());
        assertTrue(sideReads.contains("0,64,0"));
        assertTrue(candidates.size() < full.size());
        unloaded.clear();
        chunks.clear();
        candidates.clear();
        blocks.clear();
        blocks.put("-2,65,0","minecraft:dirt");
        assertEquals(List.of("-2,64,0"), scan.nearPoints(null, points).stream().map(found -> VillagerBarricade.index(found.getFirst())).toList());
        assertEquals(full, candidates);
        assertEquals(4, chunks.size());
        doors.clear();
        assertTrue(scan.nearPoints(null, points).isEmpty(), "after removal the candidate door must be read again");
        assertTrue(singles.isEmpty());
        chunks.clear();
        scan.nearPoints(null, List.of(points.getFirst()));
        assertEquals(3_125, singles.size(), "a single urgent/home scan retains its own loaded checks");
        assertTrue(chunks.isEmpty());
    }

    @Test
    void aDoorwayFilledAtBothHeightsIsFound() {
        this.doors.put("3,64,0", BlockFace.EAST);
        this.blocks.put("2,64,0", "minecraft:oak_planks");
        this.blocks.put("2,65,0", "minecraft:dirt");
        final List<List<int[]>> found = this.shut.near(null, 0, 64, 0);
        assertEquals(1, found.size());
        assertEquals(List.of(2, 64, 0), List.of(found.getFirst().get(0)[0], found.getFirst().get(0)[1], found.getFirst().get(0)[2]));
        assertEquals(65, found.getFirst().get(1)[1]);
    }

    @Test
    void aDoorwayFilledOnlyAtHeadHeightIsFound() {
        this.doors.put("3,64,0", BlockFace.EAST);
        this.blocks.put("2,65,0", "minecraft:dirt");
        final List<List<int[]>> found = this.shut.near(null, 0, 64, 0);
        assertEquals(1, found.size());
        assertEquals(64, found.getFirst().get(0)[1], "both cells, the door's height first");
    }

    @Test
    void theDoorOfALongRoomNineBlocksFromTheBedIsFound() {
        // Live 2026-11-12, Fallowmere: beds at x 37, the door at x 46, two dirt blocks just inside it.
        this.doors.put("46,79,-300", BlockFace.EAST);
        this.blocks.put("45,79,-300", "minecraft:dirt");
        this.blocks.put("45,80,-300", "minecraft:dirt");
        final List<List<int[]>> found = this.shut.near(null, 37, 79, -302);
        assertEquals(1, found.size());
        assertEquals(45, found.getFirst().get(0)[0]);
    }

    @Test
    void anOtherwiseBlockedOrFarDoorwayIsNot() {
        this.doors.put("0,64,3", BlockFace.NORTH);
        this.blocks.put("0,64,2", "minecraft:stone_bricks");
        this.blocks.put("0,65,2", "minecraft:stone_bricks");
        this.doors.put("20,64,0", BlockFace.EAST);
        this.blocks.put("19,64,0", "minecraft:dirt");
        this.blocks.put("19,65,0", "minecraft:dirt");
        assertTrue(this.shut.near(null, 0, 64, 0).isEmpty());
    }
}
