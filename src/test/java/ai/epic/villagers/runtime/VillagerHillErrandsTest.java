package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerHillErrands}: a farmer of a village whose field lies far below its chests makes a
 * round at the chests before field work, gets no storehouse trip from its field except when it starves or a need
 * has stood, and carries its harvest until the evening; its stay at home is followed awake and on its walk home
 * and begins anew after its field or its sleep; a flat village's farmer is left alone.
 */
final class VillagerHillErrandsTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerHillErrands errands = new VillagerHillErrands(Logger.getLogger("test"));
    private long unservedAt = Long.MIN_VALUE;
    private boolean needs;

    private void tick(final long tick, final int chestY, final int fieldY, final boolean starving) {
        this.errands.tick(tick, VillagerResidentViews.capture(tick, this.farmer), key -> chestY, key -> new int[] {fieldY},
            starving ? Set.of(this.farmer.actorId()) : Set.of(), actorId -> this.needs, actorId -> this.unservedAt);
    }

    @Test
    void atHomeItMakesItsRoundUntilTheChestsHoldNothingMoreForIt() {
        final int feet = this.farmer.position().getBlockY();
        this.tick(1L, feet, feet - 70, false);
        assertEquals(Set.of(this.farmer.actorId()), this.errands.morningRound());
        assertTrue(this.errands.noTrip().isEmpty(), "at home trips are free");

        this.unservedAt = 40L;
        this.tick(41L, feet, feet - 70, false);
        assertTrue(this.errands.morningRound().isEmpty(), "nothing more for it: it may go down");
    }

    @Test
    void aRoundEndsAfterItsTimeWhateverTheChestsHold() {
        final int feet = this.farmer.position().getBlockY();
        this.tick(1L, feet, feet - 70, false);
        this.tick(1L + VillagerHillErrands.ROUND_TICKS, feet, feet - 70, false);
        assertTrue(this.errands.morningRound().isEmpty());
    }

    @Test
    void atItsFieldNoTripIsStartedUnlessItStarvesOrANeedHasStood() {
        final int feet = this.farmer.position().getBlockY();
        // The chests seventy blocks above where it stands.
        this.tick(1L, feet + 70, feet, false);
        assertEquals(Set.of(this.farmer.actorId()), this.errands.noTrip());
        assertTrue(this.errands.morningRound().isEmpty());
        assertTrue(this.errands.defersDeposit(this.farmer.actorId(), 3_000L, 20), "the harvest is carried");
        assertFalse(this.errands.defersDeposit(this.farmer.actorId(), VillagerHillErrands.EVENING_TICK, 20), "until the evening");
        assertFalse(this.errands.defersDeposit(this.farmer.actorId(), 3_000L, VillagerHillErrands.FULL_SURPLUS), "or until it carries stacks of it");

        this.tick(2L, feet + 70, feet, true);
        assertTrue(this.errands.noTrip().isEmpty(), "a starving one is served");

        this.needs = true;
        this.tick(3L, feet + 70, feet, false);
        assertEquals(Set.of(this.farmer.actorId()), this.errands.noTrip(), "a need just arisen waits");
        this.tick(3L + VillagerHillErrands.STUCK_TICKS, feet + 70, feet, false);
        assertTrue(this.errands.noTrip().isEmpty(), "one that has stood gets its trip");
    }

    @Test
    void aFarmerWalkingAboutNearTheEdgeOfHomeBeginsNoNewRound() {
        final int feet = this.farmer.position().getBlockY();
        this.tick(1L, feet, feet - 70, false);
        this.unservedAt = 40L;
        this.tick(41L, feet, feet - 70, false);
        // Live 2026-11-13: Alba, five to seven blocks from the chests' height, began five rounds in three minutes.
        this.tick(42L, feet + VillagerHillErrands.LEVEL_BLOCKS + 1, feet - 70, false);
        assertTrue(this.errands.noTrip().isEmpty(), "seven blocks off it is still at home");
        this.tick(43L, feet, feet - 70, false);
        assertTrue(this.errands.morningRound().isEmpty(), "and back at six no new round begins");
    }

    @Test
    void aStayAtHomeIsFollowedAwakeAndOnTheWalkHomeAndBeginsAnewAfterTheField() {
        final int feet = this.farmer.position().getBlockY();
        this.tick(1L, feet + 70, feet, false);
        assertTrue(this.errands.atHomeSince().isEmpty(), "at its field");
        // Up at the chests on its walk home: a stay, but no round.
        final VillagerResidentView walkingHome = VillagerResidentViews.withPhase(this.farmer, VillagerDailyPhase.RETURNING_HOME, false);
        this.errands.tick(50L, VillagerResidentViews.capture(50L, walkingHome), key -> feet, key -> new int[] {feet - 70},
            Set.of(), actorId -> false, actorId -> Long.MIN_VALUE);
        assertEquals(java.util.Map.of(this.farmer.actorId(), 50L), this.errands.atHomeSince());
        assertTrue(this.errands.morningRound().isEmpty());
        assertTrue(this.errands.noTrip().isEmpty());
        // Asleep it is not followed; awake at home next morning is a new stay, with its round.
        final VillagerResidentView asleep = VillagerResidentViews.withPhase(this.farmer, VillagerDailyPhase.SLEEPING, false);
        this.errands.tick(90L, VillagerResidentViews.capture(90L, asleep), key -> feet, key -> new int[] {feet - 70},
            Set.of(), actorId -> false, actorId -> Long.MIN_VALUE);
        assertTrue(this.errands.atHomeSince().isEmpty());
        this.tick(200L, feet, feet - 70, false);
        assertEquals(java.util.Map.of(this.farmer.actorId(), 200L), this.errands.atHomeSince());
        assertEquals(Set.of(this.farmer.actorId()), this.errands.morningRound());
    }

    @Test
    void aFlatVillagesFarmerIsLeftAlone() {
        final int feet = this.farmer.position().getBlockY();
        this.tick(1L, feet, feet - VillagerHillErrands.LEVEL_BLOCKS, false);
        assertTrue(this.errands.morningRound().isEmpty());
        assertTrue(this.errands.noTrip().isEmpty());
        assertFalse(this.errands.defersDeposit(this.farmer.actorId(), 3_000L, 20));
    }
}
