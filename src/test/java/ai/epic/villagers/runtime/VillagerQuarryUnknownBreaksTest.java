package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.mining.VillagerQuarryStore;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerQuarryUnknownBreaks}: a journaled break is given up only after Core has answered
 * {@code world_action_not_found} with the expected block still standing for the whole hold; any other answer, a
 * changed or unloaded cell, or a world no captured resident stands in keeps the quarry holding.
 */
final class VillagerQuarryUnknownBreaksTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private String code = "world_action_not_found";
    private Optional<String> block = Optional.of("minecraft:stone");
    private final VillagerQuarryUnknownBreaks breaks = new VillagerQuarryUnknownBreaks(
        request -> this.code,
        new VillagerQuarrySites.Ground() {
            @Override public Optional<Integer> surface(final World in, final int x, final int z) {
                return Optional.empty();
            }

            @Override public Optional<String> key(final World in, final int x, final int y, final int z) {
                return VillagerQuarryUnknownBreaksTest.this.block;
            }
        });

    private VillagerQuarryStore.BreakIntent intent(final UUID worldId) {
        final var miner = VillagerResidentViews.view(this.world, 10, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        return new VillagerQuarryStore.BreakIntent(new WorldActionRequestId(UUID.randomUUID()), miner.actorId(), worldId, 640, -1162, 0,
            165, new BlockCoordinate(640, 46, -1162), "minecraft:stone");
    }

    private List<VillagerResidentView> residents() {
        return List.of(VillagerResidentViews.view(this.world, 12, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false));
    }

    @Test
    void aBreakCoreForgotWhoseBlockStillStandsIsGivenUpAfterTheHold() {
        // Live 2026-11-27 to 29 on the test server: Firholt's quarry waited on break 7a6ea376 at 640,46,-1162, still stone.
        final var intent = this.intent(this.world.worldId());

        assertFalse(this.breaks.abandoned("firholt", intent, this.residents(), 100L), "first seen");
        assertFalse(this.breaks.abandoned("firholt", intent, this.residents(), 100L + VillagerQuarryUnknownBreaks.HOLD_TICKS - 1L));
        assertTrue(this.breaks.abandoned("firholt", intent, this.residents(), 100L + VillagerQuarryUnknownBreaks.HOLD_TICKS));
    }

    @Test
    void anyOtherAnswerOrCellStartsTheWaitAgain() {
        final var intent = this.intent(this.world.worldId());
        final long late = 100L + VillagerQuarryUnknownBreaks.HOLD_TICKS;
        assertFalse(this.breaks.abandoned("firholt", intent, this.residents(), 100L));

        this.block = Optional.of("minecraft:air");
        assertFalse(this.breaks.abandoned("firholt", intent, this.residents(), late), "a dug cell may owe its drop");
        this.block = Optional.of("minecraft:stone");
        assertFalse(this.breaks.abandoned("firholt", intent, this.residents(), late), "the wait began again");

        this.block = Optional.empty();
        assertFalse(this.breaks.abandoned("firholt", intent, this.residents(), late + 1L), "an unloaded cell is not read");
        this.block = Optional.of("minecraft:stone");
        this.code = "world_action_receipt_unavailable";
        assertFalse(this.breaks.abandoned("firholt", intent, this.residents(), late + 2L));
        this.code = "world_action_not_found";
        assertFalse(this.breaks.abandoned("firholt", intent, this.residents(), late + 3L));
        assertFalse(this.breaks.abandoned("firholt", this.intent(UUID.randomUUID()), this.residents(), 3L * late),
            "no captured resident stands in that world");
        assertFalse(this.breaks.abandoned("firholt", intent, this.residents(), 3L * late), "the wait began again");
        assertTrue(this.breaks.abandoned("firholt", intent, this.residents(), 4L * late));
    }
}
