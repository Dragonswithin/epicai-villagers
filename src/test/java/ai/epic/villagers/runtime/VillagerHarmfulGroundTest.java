package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerHarmfulGround}: a free resident standing in a sweet-berry bush walks to the nearest
 * harmless place, past the bushes round it; a driven one is left to its owner; one on harmless ground is left alone.
 */
final class VillagerHarmfulGroundTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView miner = VillagerResidentViews.view(
        this.world, 10, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    /** Feet-level blocks by x,z; grass under every cell, air above. */
    private final Map<String, String> feet = new HashMap<>();
    private final VillagerHarmfulGround harmful = new VillagerHarmfulGround(this.core.navigation, new VillagerQuarrySites.Ground() {
        @Override
        public Optional<Integer> surface(final World w, final int x, final int z) {
            return Optional.of(63);
        }

        @Override
        public Optional<String> key(final World w, final int x, final int y, final int z) {
            return Optional.of(y < 64 ? "minecraft:grass_block" : y == 64
                ? VillagerHarmfulGroundTest.this.feet.getOrDefault(x + "," + z, "minecraft:air") : "minecraft:air");
        }
    }, Logger.getLogger("test"));

    @Test
    void aResidentInABerryBushStepsOutPastTheBushesRoundIt() {
        // Live 2026-11-15 on the new world: the taiga village's Wesley stood among berry bushes through two harm escapes.
        final int x = this.miner.position().getBlockX();
        final int z = this.miner.position().getBlockZ();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                this.feet.put((x + dx) + "," + (z + dz), "minecraft:sweet_berry_bush");
            }
        }
        this.harmful.tick(1L, VillagerResidentViews.capture(1L, this.miner), Set.of(this.miner.actorId()));
        assertTrue(this.core.navigation.submissions.isEmpty(), "a resident another owner drives is left to it");

        this.harmful.tick(1L + VillagerHarmfulGround.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(1L, this.miner), Set.of());
        assertEquals(1, this.core.navigation.submissions.size());
        final double tx = this.core.navigation.submissions.getLast().target().x();
        final double tz = this.core.navigation.submissions.getLast().target().z();
        assertEquals(2.0D, Math.max(Math.abs(Math.floor(tx) - x), Math.abs(Math.floor(tz) - z)), "the nearest cell past the bushes");
        assertEquals(Set.of(this.miner.actorId()), this.harmful.activeActorIds());
    }

    @Test
    void aResidentOnHarmlessGroundIsLeftAlone() {
        this.harmful.tick(1L, VillagerResidentViews.capture(1L, this.miner), Set.of());
        assertTrue(this.core.navigation.submissions.isEmpty());
    }
}
