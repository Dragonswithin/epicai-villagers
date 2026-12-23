package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationFailureReason;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationRoutePurpose;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.navigation.NavigationStatus;
import ai.epic.core.api.navigation.StartExit;
import ai.epic.villagers.VillagerWorldFixture;
import java.time.Instant;
import java.util.Optional;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerCutOff}: a walk home that fails on routing with no progress is asked once with water,
 * then as a dig out; progress is measured from where the first failed walk began, so a body that only moves about its
 * trap between walks still reaches the dig out; a bed entry failed away from the bed counts as a failed walk home; real
 * progress clears the count; and the ticks until a walk is asked again agree with whether it may be asked.
 */
final class VillagerCutOffTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerCutOff cutOff = new VillagerCutOff(Logger.getLogger("test"));
    private final ActorId hope = ActorId.random();
    /** Hope's bed above the pocket, as on the test server. */
    private final WorldPosition home = new WorldPosition(this.world.worldId(), "minecraft:overworld", 627.5D, 67.56D, -1077.5D, 0.0F, 0.0F);

    private Location at(final double x, final double y, final double z) {
        return this.world.location(x, y, z);
    }

    private NavigationStatus failedAt(final double x, final double y, final double z) {
        return new NavigationStatus(NavigationRequestId.random(), this.hope, NavigationState.FAILED, this.home,
            Optional.of(new WorldPosition(this.world.worldId(), "minecraft:overworld", x, y, z, 0.0F, 0.0F)), NavigationRoutePurpose.NONE, 0, 0, false,
            Optional.of(NavigationFailureReason.NO_ROUTE), "frontier_unresolved_gain", Optional.empty(), 1, Instant.EPOCH,
            StartExit.UNKNOWN);
    }

    @Test
    void aBodyMovingAboutItsSealedPocketBetweenWalksStillDigsOut() {
        // Live 2026-11-28 on the test server: each of Hope's failed walks home ended over four blocks nearer it after Core's
        // retreat, and measured from its own start she was never cut off.
        final var first = this.cutOff.failed("Hope", this.hope, VillagerCutOff.Purpose.HOME, this.at(588.5D, 54.0D, -1092.5D),
            this.failedAt(590.0D, 54.0D, -1091.0D), 1L);
        assertEquals(VillagerCutOff.Verdict.WADE, first, "under two blocks nearer: no progress");
        final var second = this.cutOff.failed("Hope", this.hope, VillagerCutOff.Purpose.HOME, this.at(584.0D, 55.0D, -1097.0D),
            this.failedAt(590.0D, 54.0D, -1091.0D), 2L);
        assertEquals(VillagerCutOff.Verdict.DIG, second,
            "seven blocks nearer than this walk's start, but under two nearer than the first: still cut off");
    }

    @Test
    void bedEntriesFailedAwayFromTheBedLeadToTheDigOutAsWalksHomeDo() {
        // Live 2026-11-28 on the test server: at bedtime Hope's only walks home were Core bed entries.
        final Location bed = this.at(627.5D, 67.0D, -1077.5D);
        assertEquals(VillagerCutOff.Verdict.WADE, this.cutOff.bedEntryFailed("Hope", this.hope, this.at(590.0D, 54.0D, -1091.0D), bed, 1L));
        assertEquals(VillagerCutOff.Verdict.DIG, this.cutOff.bedEntryFailed("Hope", this.hope, this.at(588.0D, 55.0D, -1093.0D), bed, 2L));
        assertEquals(VillagerCutOff.Verdict.BACK_OFF, this.cutOff.bedEntryFailed("Hope", this.hope, this.at(589.0D, 54.0D, -1092.0D), bed, 3L));
        assertEquals(false, this.cutOff.mayAsk(this.hope, VillagerCutOff.Purpose.HOME, 4L), "and the walk home backs off");
        final long left = this.cutOff.askedAgainIn(this.hope, VillagerCutOff.Purpose.HOME, 4L);
        assertTrue(left > 0L && left <= VillagerCutOff.MAX_WAIT_TICKS, "asked again in " + left);
        assertEquals(false, this.cutOff.mayAsk(this.hope, VillagerCutOff.Purpose.HOME, 4L + left - 1L));
        assertTrue(this.cutOff.mayAsk(this.hope, VillagerCutOff.Purpose.HOME, 4L + left));
        assertEquals(0L, this.cutOff.askedAgainIn(this.hope, VillagerCutOff.Purpose.HOME, 4L + left));
        assertEquals(0L, this.cutOff.askedAgainIn(ActorId.random(), VillagerCutOff.Purpose.HOME, 4L), "nobody else waits");
    }

    @Test
    void realProgressFromTheFirstFailedWalkClearsTheCount() {
        this.cutOff.failed("Hope", this.hope, VillagerCutOff.Purpose.HOME, this.at(588.5D, 54.0D, -1092.5D),
            this.failedAt(590.0D, 54.0D, -1091.0D), 1L);
        final var later = this.cutOff.failed("Hope", this.hope, VillagerCutOff.Purpose.HOME, this.at(600.0D, 60.0D, -1088.0D),
            this.failedAt(610.0D, 64.0D, -1082.0D), 2L);
        assertEquals(VillagerCutOff.Verdict.NONE, later, "twenty blocks nearer home than the first walk began");
        assertEquals(VillagerCutOff.Verdict.WADE, this.cutOff.failed("Hope", this.hope, VillagerCutOff.Purpose.HOME,
            this.at(610.0D, 64.0D, -1082.0D), this.failedAt(610.5D, 64.0D, -1081.5D), 3L), "the count starts again");
    }
}
