package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerLeafEscape}: a resident with a leaf block in a cell its body touches breaks it
 * with no approach and only as a natural block, feet before head, and not for a leaf in a cell the body does not touch; it
 * is reported as standing in leaves even while another owner drives it; a player's leaf is left for an hour;
 * anything but leaves is not broken.
 */
final class VillagerLeafEscapeTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final Map<String, String> blocks = new HashMap<>();
    private final VillagerLeafEscape escape = new VillagerLeafEscape(this.core.worldActions, this.core.workOutcomes(),
        (world, x, y, z) -> Optional.of(this.blocks.getOrDefault(x + "," + y + "," + z, "minecraft:air")), Instant::now,
        Logger.getLogger("test"));

    private String cell(final int dx, final int dy) {
        return (this.farmer.position().getBlockX() + dx) + "," + (this.farmer.position().getBlockY() + dy) + "," + this.farmer.position().getBlockZ();
    }

    @Test
    void aResidentInsideLeavesBreaksTheOneAtItsFeetThenTheOneAtItsHead() {
        this.blocks.put(this.cell(0, 0), "minecraft:oak_leaves");
        this.blocks.put(this.cell(0, 1), "minecraft:oak_leaves");
        this.escape.tick(1L, VillagerResidentViews.capture(1L, this.farmer), Set.of(this.farmer.actorId()));
        assertTrue(this.core.worldActions.submissions.isEmpty(), "another owner drives it");
        assertEquals(Set.of(this.farmer.actorId()), this.escape.standingActorIds(), "but it is known to stand in leaves");

        this.escape.tick(1L + VillagerLeafEscape.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(2L, this.farmer), Set.of());
        final WorldActionRequest feet = this.core.worldActions.last();
        assertEquals(WorldActionKind.BREAK_BLOCK, feet.kind());
        assertEquals(this.farmer.position().getBlockY() + 0.5D, feet.target().y(), 0.5D);
        assertEquals("minecraft:oak_leaves", feet.expectedBlockKey());
        assertFalse(feet.approach(), "the body is already there");
        assertTrue(feet.constraints().naturalBlocksOnly(), "a player's leaf is left");
        assertEquals(Set.of(this.farmer.actorId()), this.escape.activeActorIds());

        this.blocks.remove(this.cell(0, 0));
        this.core.worldActions.complete();
        this.escape.tick(1L + 2 * VillagerLeafEscape.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(3L, this.farmer), Set.of());
        assertEquals(2, this.core.worldActions.submissions.size(), "the head cell next");
        assertTrue(this.core.worldActions.last().target().y() >= this.farmer.position().getBlockY() + 1);
    }

    @Test
    void aLeafInACellTheBodyDoesNotTouchIsNotItsConcern() {
        // The body stands at the middle of its cell; 0.3 to either side does not reach the next one.
        this.blocks.put(this.cell(1, 0), "minecraft:birch_leaves");
        this.escape.tick(1L, VillagerResidentViews.capture(1L, this.farmer), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(this.escape.standingActorIds().isEmpty());
    }

    @Test
    void aPlayersLeafIsLeftAndNothingButLeavesIsBroken() {
        this.blocks.put(this.cell(0, 0), "minecraft:oak_leaves");
        this.escape.tick(1L, VillagerResidentViews.capture(1L, this.farmer), Set.of());
        this.core.worldActions.fail(VillagerMutations.PLAYER_PLACED);
        this.escape.tick(2L, VillagerResidentViews.capture(2L, this.farmer), Set.of());
        this.escape.tick(2L + 10 * VillagerLeafEscape.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(3L, this.farmer), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "left for an hour");

        final VillagerLeafEscape other = new VillagerLeafEscape(this.core.worldActions, this.core.workOutcomes(),
            (world, x, y, z) -> Optional.of("minecraft:dirt"), Instant::now, Logger.getLogger("test"));
        other.tick(1L, VillagerResidentViews.capture(1L, this.farmer), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "a body inside dirt is not this owner's");
    }
}
