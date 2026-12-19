package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmSites;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerFarmPlotSteps}: a cell is cleared above first, filled below next,
 * then dug, filled and tilled into farmland, given its frame block, or poured with water filled from
 * the plot's channel, or planted with berries on plain ground; a done cell and an unloaded one have
 * no step.
 */
final class VillagerFarmPlotStepsTest {
    private static final int LEVEL = 64;
    private static final VillagerFarmSites.Site SITE = new VillagerFarmSites.Site(0, 0, LEVEL, VillagerFarmLayout.Size.SMALL);
    private static final String FRAME = "minecraft:oak_log";

    private final Map<String, String> blocks = new HashMap<>();
    private final VillagerFarmPlotSteps.Cells cells = new VillagerFarmPlotSteps.Cells() {
        @Override
        public Optional<String> blockData(final World world, final int x, final int y, final int z) {
            return x > 100 ? Optional.empty() : Optional.of(VillagerFarmPlotStepsTest.this.blocks.getOrDefault(x + "," + y + "," + z, "minecraft:air"));
        }

        @Override
        public Optional<Integer> topY(final World world, final int x, final int z) {
            return Optional.empty();
        }
    };
    private final VillagerFarmPlotSteps steps = new VillagerFarmPlotSteps(
        this.cells, new VillagerFarWater(this.cells, java.util.logging.Logger.getLogger("test")));

    @Test
    void growingSoilIsNotClearedAgainWhileTheRestOfThePlotIsUnfinished() {
        final var soil=new VillagerFarmLayout.Cell(2,2,VillagerFarmLayout.Role.SOIL);
        this.blocks.put("2,63,2","minecraft:dirt");
        this.blocks.put("2,64,2","minecraft:farmland[moisture=7]");
        for (var crop:VillagerCropKind.values()) {
            this.blocks.put("2,65,2",crop.blockKey()+"[age=0]");
            assertTrue(this.steps.next(null,LEVEL,soil,FRAME,java.util.Set.of(),SITE,false).isEmpty(),
                "unfinished framing must not destroy newly planted "+crop);
        }
        this.blocks.put("2,66,2","minecraft:stone");
        assertEquals(66,this.next(soil).y(),"real overhead obstructions still need clearing");
    }

    @Test
    void dryChannelSoilKeepsCropsButAnActualChannelOrFrameStillClearsThem() {
        this.blocks.put("2,63,2","minecraft:dirt");
        this.blocks.put("2,64,2","minecraft:farmland[moisture=0]");
        this.blocks.put("2,65,2","minecraft:carrots[age=0]");
        final var channel=new VillagerFarmLayout.Cell(2,2,VillagerFarmLayout.Role.WATER);
        assertTrue(this.steps.next(null,LEVEL,channel,FRAME,java.util.Set.of(),SITE,true).isEmpty());
        assertEquals(VillagerFarmPlotSteps.StepKind.DIG,this.steps.next(null,LEVEL,channel,FRAME,java.util.Set.of(),SITE,false).orElseThrow().kind());
        final var frame=new VillagerFarmLayout.Cell(2,2,VillagerFarmLayout.Role.FRAME);
        assertEquals(VillagerFarmPlotSteps.StepKind.DIG,this.next(frame).kind());
    }

    @Test
    void cropExceptionRequiresFarmlandAndDoesNotSkipMissingFoundation() {
        final var soil=new VillagerFarmLayout.Cell(2,2,VillagerFarmLayout.Role.SOIL);
        this.blocks.put("2,64,2","minecraft:stone");
        this.blocks.put("2,65,2","minecraft:carrots[age=0]");
        assertEquals(VillagerFarmPlotSteps.StepKind.DIG,this.next(soil).kind());
        this.blocks.put("2,64,2","minecraft:farmland[moisture=0]");
        assertEquals(VillagerFarmPlotSteps.StepKind.PLACE,this.next(soil).kind());
        assertEquals(63,this.next(soil).y(),"a kept crop does not bypass foundation work");
    }

    @Test
    void aBucketIsNeverFilledFromACellOfThePlotItself() {
        // villagers-scout, 2026-11-14: Hollowmead's Alba poured a plot cell and scooped it up again, every two seconds.
        final Map<String, String> water = new HashMap<>();
        final VillagerFarmPlotSteps.Cells read = new VillagerFarmPlotSteps.Cells() {
            @Override
            public Optional<String> blockData(final World world, final int x, final int y, final int z) {
                return Optional.of(water.getOrDefault(x + "," + y + "," + z, "minecraft:air"));
            }

            @Override
            public Optional<Integer> topY(final World world, final int x, final int z) {
                return Optional.of(LEVEL);
            }
        };
        final VillagerFarmPlotSteps reading = new VillagerFarmPlotSteps(read, new VillagerFarWater(read, java.util.logging.Logger.getLogger("test")));
        final VillagerFarmLayout.Cell poured = VillagerFarmLayout.cells(SITE.minX(), SITE.minZ(), SITE.size()).stream()
            .filter(cell -> cell.role() == VillagerFarmLayout.Role.WATER).findFirst().orElseThrow();
        water.put(poured.x() + "," + LEVEL + "," + poured.z(), "minecraft:water[level=0]");
        assertTrue(reading.water(null, SITE, LEVEL).isEmpty(), "the water it just poured is no source");
        water.put("-3," + LEVEL + ",2", "minecraft:water[level=0]");
        assertEquals(-3, reading.water(null, SITE, LEVEL).orElseThrow()[0], "water beside the plot is");
    }

    @Test
    void clearsAboveFillsBelowThenTillsSoil() {
        final VillagerFarmLayout.Cell soil = new VillagerFarmLayout.Cell(2, 2, VillagerFarmLayout.Role.SOIL);
        this.blocks.put("2,65,2", "minecraft:short_grass");
        this.blocks.put("2,64,2", "minecraft:stone");
        assertEquals(VillagerFarmPlotSteps.StepKind.DIG, this.next(soil).kind());
        assertEquals(65, this.next(soil).y());

        this.blocks.remove("2,65,2");
        assertEquals(VillagerFarmPlotSteps.StepKind.PLACE, this.next(soil).kind());
        assertEquals(63, this.next(soil).y());

        this.blocks.put("2,63,2", "minecraft:dirt");
        assertEquals(VillagerFarmPlotSteps.StepKind.DIG, this.next(soil).kind());
        this.blocks.remove("2,64,2");
        assertEquals(VillagerFarmPlotSteps.DIRT, this.next(soil).item());
        this.blocks.put("2,64,2", "minecraft:grass_block[snowy=false]");
        assertEquals(VillagerFarmPlotSteps.StepKind.TILL, this.next(soil).kind());
        this.blocks.put("2,64,2", "minecraft:farmland[moisture=0]");
        assertTrue(this.steps.next(null, LEVEL, soil, FRAME, java.util.Set.of(), SITE, false).isEmpty());
    }

    @Test
    void aDirtFrameGrownOverWithGrassIsNotDugAgain() {
        // Live 2026-11-30, the test server, Stonefield: grass spread onto plot 815,632's dirt frame, and its farmer dug and filled
        // the same cells for two hours.
        this.fillBelow();
        final VillagerFarmLayout.Cell frame = new VillagerFarmLayout.Cell(0, 0, VillagerFarmLayout.Role.FRAME);
        this.blocks.put("0,64,0", "minecraft:grass_block[snowy=false]");
        assertTrue(this.steps.next(null, LEVEL, frame, "minecraft:dirt", java.util.Set.of(), SITE, false).isEmpty());
        assertEquals(VillagerFarmPlotSteps.StepKind.DIG,
            this.steps.next(null, LEVEL, frame, FRAME, java.util.Set.of(), SITE, false).orElseThrow().kind(), "a log frame still digs grass");
    }

    @Test
    void placesTheFrameAndPoursWaterFromTheChannel() {
        this.fillBelow();
        final VillagerFarmLayout.Cell frame = new VillagerFarmLayout.Cell(0, 0, VillagerFarmLayout.Role.FRAME);
        assertEquals(VillagerFarmPlotSteps.StepKind.PLACE, this.next(frame).kind());
        assertEquals(FRAME, this.next(frame).item().value());
        this.blocks.put("0,64,0", "minecraft:oak_log[axis=y]");
        assertTrue(this.steps.next(null, LEVEL, frame, FRAME, java.util.Set.of(), SITE, false).isEmpty());
        // A plot framed with dirt instead keeps a log already set there: no swap.
        assertTrue(this.steps.next(null, LEVEL, frame, "minecraft:dirt", java.util.Set.of(FRAME), SITE, false).isEmpty());
        assertEquals(VillagerFarmPlotSteps.StepKind.DIG,
            this.steps.next(null, LEVEL, frame, "minecraft:dirt", java.util.Set.of(), SITE, false).orElseThrow().kind(), "else it would be dug");

        final VillagerFarmLayout.Cell channel = new VillagerFarmLayout.Cell(4, 2, VillagerFarmLayout.Role.WATER);
        assertEquals(VillagerFarmPlotSteps.StepKind.POUR, this.next(channel).kind());
        assertTrue(this.next(channel).source().isEmpty());
        this.blocks.put("4,64,1", "minecraft:water[level=0]");
        this.blocks.put("4,64,3", "minecraft:water[level=0]");
        assertTrue(this.next(channel).source().isEmpty(), "a source taken from here would not come back");
        this.blocks.put("4,64,4", "minecraft:water[level=0]");
        this.blocks.put("4,64,5", "minecraft:water[level=0]");
        assertEquals(4, this.next(channel).source().orElseThrow()[2], "one with a source on either side refills");
        this.blocks.put("4,64,2", "minecraft:water[level=0]");
        assertTrue(this.steps.next(null, LEVEL, channel, FRAME, java.util.Set.of(), SITE, false).isEmpty());
    }

    @Test
    void digsTheChannelAndMouthOfAPlotAtWaterAndPoursNothing() {
        this.fillBelow();
        for (VillagerFarmLayout.Role role : java.util.List.of(VillagerFarmLayout.Role.FLOW, VillagerFarmLayout.Role.MOUTH)) {
            final VillagerFarmLayout.Cell cell = new VillagerFarmLayout.Cell(4, 2, role);
            this.blocks.put("4,64,2", "minecraft:grass_block[snowy=false]");
            assertEquals(VillagerFarmPlotSteps.StepKind.DIG, this.next(cell).kind());
            this.blocks.put("4,64,2", "minecraft:air");
            assertTrue(this.steps.next(null, LEVEL, cell, FRAME, java.util.Set.of(), SITE, false).isEmpty(), "dug, it waits for the water");
            this.blocks.put("4,64,2", "minecraft:water[level=3]");
            assertTrue(this.steps.next(null, LEVEL, cell, FRAME, java.util.Set.of(), SITE, false).isEmpty(), "running water is a finished cell");
        }
    }

    @Test
    void plantsABerryBushOnPlainGroundAndThenLeavesIt() {
        this.fillBelow();
        final VillagerFarmLayout.Cell bush = new VillagerFarmLayout.Cell(3, 3, VillagerFarmLayout.Role.BUSH);
        this.blocks.put("3,64,3", "minecraft:sand");
        assertEquals(VillagerFarmPlotSteps.StepKind.DIG, this.next(bush).kind());
        this.blocks.put("3,64,3", "minecraft:grass_block[snowy=false]");
        assertEquals(VillagerFarmPlotSteps.StepKind.PLANT, this.next(bush).kind());
        assertEquals(VillagerFarmPlotSteps.BERRIES, this.next(bush).item());
        assertEquals(64, this.next(bush).y());
        this.blocks.put("3,65,3", "minecraft:sweet_berry_bush[age=0]");
        assertTrue(this.steps.next(null, LEVEL, bush, FRAME, java.util.Set.of(), SITE, false).isEmpty());
    }

    @Test
    void theChannelOfAPlotFarmedDryIsSoilAndBareDirtIsLeftForTheSeed() {
        this.fillBelow();
        final VillagerFarmLayout.Cell channel = new VillagerFarmLayout.Cell(4, 2, VillagerFarmLayout.Role.WATER);
        this.blocks.put("4,64,2", "minecraft:grass_block[snowy=false]");
        assertEquals(VillagerFarmPlotSteps.StepKind.TILL, this.steps.next(null, LEVEL, channel, FRAME, java.util.Set.of(), SITE, true).orElseThrow().kind());
        this.blocks.put("4,64,2", "minecraft:dirt");
        assertTrue(this.steps.next(null, LEVEL, channel, FRAME, java.util.Set.of(), SITE, true).isEmpty(),
            "dry farmland with no crop turns back to dirt, so the farm session tills it with a seed in hand");
    }

    @Test
    void hasNoStepInAnUnloadedChunk() {
        assertTrue(this.steps.next(null, LEVEL, new VillagerFarmLayout.Cell(200, 0, VillagerFarmLayout.Role.SOIL), FRAME, java.util.Set.of(), SITE, false).isEmpty());
    }

    private void fillBelow() {
        for (int x = 0; x < 9; x++) {
            for (int z = 0; z < 9; z++) {
                this.blocks.put(x + ",63," + z, "minecraft:dirt");
            }
        }
    }

    private VillagerFarmPlotSteps.Step next(final VillagerFarmLayout.Cell cell) {
        return this.steps.next(null, LEVEL, cell, FRAME, java.util.Set.of(), SITE, false).orElseThrow();
    }
}
