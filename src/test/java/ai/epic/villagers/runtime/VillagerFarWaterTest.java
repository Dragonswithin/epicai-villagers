package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmSites;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerFarWater}: the nearest still source beyond the near search and within reach is
 * taken and kept, a plot with none is not searched again at once, and a source a fill failed at is dropped along
 * with the water right around it.
 */
final class VillagerFarWaterTest {
    private static final int LEVEL = 64;
    private static final VillagerFarmSites.Site SITE = new VillagerFarmSites.Site(0, 0, LEVEL, VillagerFarmLayout.Size.SMALL);
    private static final int MIDDLE_X = SITE.size().width() / 2;
    private static final int MIDDLE_Z = SITE.size().depth() / 2;

    private final Set<String> water = new HashSet<>();
    private int reads;
    private final VillagerFarWater far = new VillagerFarWater(new VillagerFarmPlotSteps.Cells() {
        @Override
        public Optional<String> blockData(final World world, final int x, final int y, final int z) {
            return Optional.of(VillagerFarWaterTest.this.water.contains(x + "," + z) ? "minecraft:water[level=0]" : "minecraft:grass_block");
        }

        @Override
        public Optional<Integer> topY(final World world, final int x, final int z) {
            VillagerFarWaterTest.this.reads++;
            return Optional.of(LEVEL);
        }
    }, Logger.getLogger("test"));

    @Test
    void theNearestSourceBeyondTheNearSearchIsTakenAndKept() {
        this.water.add((MIDDLE_X + 80) + "," + MIDDLE_Z);
        this.water.add((MIDDLE_X + 40) + "," + MIDDLE_Z);
        this.water.add((MIDDLE_X + 10) + "," + MIDDLE_Z);
        this.water.add((MIDDLE_X + 200) + "," + MIDDLE_Z);
        assertArrayEquals(new int[] {MIDDLE_X + 40, LEVEL, MIDDLE_Z}, this.far.source(null, SITE).orElseThrow(),
            "water within the near search is that search's, and of the rest the nearest is taken");
        final int read = this.reads;
        assertArrayEquals(new int[] {MIDDLE_X + 40, LEVEL, MIDDLE_Z}, this.far.source(null, SITE).orElseThrow());
        assertTrue(this.reads == read, "a kept source is not searched for again");

        this.water.remove((MIDDLE_X + 40) + "," + MIDDLE_Z);
        assertArrayEquals(new int[] {MIDDLE_X + 80, LEVEL, MIDDLE_Z}, this.far.source(null, SITE).orElseThrow(),
            "a source that is no water any more is dropped");
    }

    @Test
    void aPlotWithNoWaterInReachIsNotSearchedAgainAtOnce() {
        this.water.add((MIDDLE_X + 200) + "," + MIDDLE_Z);
        assertTrue(this.far.source(null, SITE).isEmpty());
        final int read = this.reads;
        this.water.add((MIDDLE_X + 40) + "," + MIDDLE_Z);
        assertTrue(this.far.source(null, SITE).isEmpty());
        assertTrue(this.reads == read, "none found is kept a while");
        this.far.tick(VillagerFarWater.RETRY_TICKS);
        assertTrue(this.far.source(null, SITE).isPresent());
    }

    @Test
    void aSourceAFillFailedAtIsDroppedWithTheWaterAroundIt() {
        this.water.add((MIDDLE_X + 40) + "," + MIDDLE_Z);
        this.water.add((MIDDLE_X + 44) + "," + MIDDLE_Z);
        this.water.add((MIDDLE_X + 60) + "," + MIDDLE_Z);
        assertFalse(this.far.unreached(SITE, MIDDLE_X + 40, LEVEL, MIDDLE_Z, "no_route"), "nothing is kept yet");
        this.far.source(null, SITE);
        assertFalse(this.far.unreached(SITE, 1, LEVEL, 1, "no_route"), "a fill elsewhere, at the plot's channel, is not its concern");
        assertTrue(this.far.unreached(SITE, MIDDLE_X + 40, LEVEL, MIDDLE_Z, "no_route"));
        assertArrayEquals(new int[] {MIDDLE_X + 60, LEVEL, MIDDLE_Z}, this.far.source(null, SITE).orElseThrow(),
            "the water four blocks from the failed source is left alone too");
        this.far.unreached(SITE, MIDDLE_X + 60, LEVEL, MIDDLE_Z, "no_route");
        assertTrue(this.far.source(null, SITE).isEmpty());
        this.far.tick(VillagerFarWater.UNREACHED_TICKS);
        assertTrue(this.far.source(null, SITE).isPresent(), "after a day the shore is tried again");
    }
}
