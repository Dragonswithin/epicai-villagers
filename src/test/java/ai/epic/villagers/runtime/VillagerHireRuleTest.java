package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerHireTerms;
import ai.epic.villagers.api.VillagerHireWork;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerHireRule}: who guards, how long a hire may last before dusk, the bounds a hired resident keeps,
 * the whole-number terms, and what of the pay goes back for which end.
 */
final class VillagerHireRuleTest {
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(this.world, 10, "farmer", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView guard = VillagerResidentViews.view(this.world, 12, "guard", VillagerScheduleKind.DAY_GUARD,
        VillagerDailyPhase.ACTIVE, false);

    @Test
    void aGuardIsAGuardOrArmedAndOnlyAGuardServesPastDusk() {
        assertEquals(Optional.of(VillagerHireRule.NOT_ARMED), VillagerHireRule.unavailable(VillagerHireWork.GUARD, this.farmer, Map.of()));
        assertTrue(VillagerHireRule.unavailable(VillagerHireWork.GUARD, this.farmer, Map.of(new ItemKey("minecraft:stone_sword"), 1)).isEmpty());
        assertTrue(VillagerHireRule.unavailable(VillagerHireWork.GUARD, this.guard, Map.of()).isEmpty());
        assertTrue(VillagerHireRule.unavailable(VillagerHireWork.PORTER, this.farmer, Map.of()).isEmpty());

        // A standard resident is awake until its night at 12,500, its walk home from 10,500 included (
        // "Anything while awake"): at 6,000 it has five whole minutes and a little more, on its walk home at 11,000 one.
        assertEquals(5 * VillagerRequestService.HIRE_MINUTE_TICKS, VillagerHireRule.longest(this.farmer, 6_000L));
        assertEquals(VillagerRequestService.HIRE_MINUTE_TICKS, VillagerHireRule.longest(this.farmer, 11_000L));
        assertEquals(0, VillagerHireRule.longest(this.farmer, 13_000L), "in its night, on its way to bed");
        // no new hire in the guest's night, bed or not.
        assertEquals(0, VillagerHireRule.longest(this.farmer, 13_000L));
        assertEquals(VillagerRequestService.MAX_HIRE_TICKS, VillagerHireRule.longest(this.guard, 11_000L));
    }

    @Test
    void aGuardOnItsWatchIsHiredToGuardButNotToCarry() {
        // Minds, as director, 2026-11-15, Tessa: a guard's whole active day is its watch, so no guard could ever be hired.
        final VillagerResidentView onWatch = VillagerResidentViews.view(this.world, 14, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, true);
        assertTrue(VillagerHireRule.unavailable(VillagerHireWork.GUARD, onWatch, Map.of()).isEmpty());
        assertEquals(Optional.of(VillagerHoldPreemption.ON_DUTY), VillagerHireRule.unavailable(VillagerHireWork.PORTER, onWatch, Map.of()));
    }

    @Test
    void aVillagesLastUnhiredGuardOnWatchIsNotHiredAway() {
        // Minds, as director, 2026-11-15: a player must not hire a village's whole patrol away.
        final VillagerResidentView first = VillagerResidentViews.view(this.world, 14, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, true);
        final VillagerResidentView second = VillagerResidentViews.view(this.world, 16, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, true);
        final VillagerResidentView resting = VillagerResidentViews.view(this.world, 18, "guard", VillagerScheduleKind.NIGHT_GUARD,
            VillagerDailyPhase.SLEEPING, false);
        assertTrue(VillagerHireRule.lastOnWatch(first, VillagerResidentViews.capture(1L, first, resting), actorId -> false),
            "the night guard asleep keeps no watch");
        assertTrue(!VillagerHireRule.lastOnWatch(first, VillagerResidentViews.capture(1L, first, second), actorId -> false),
            "another keeps the watch");
        assertTrue(VillagerHireRule.lastOnWatch(first, VillagerResidentViews.capture(1L, first, second), second.actorId()::equals),
            "unless a player has hired it already");
    }

    @Test
    void aHiredResidentKeepsToItsVillagesBandAndRange() {
        assertTrue(VillagerHireRule.outOfBounds(this.farmer).isEmpty());
        assertEquals(Optional.of(VillagerHireRule.OUT_OF_BOUNDS), VillagerHireRule.outOfBounds(this.at(8.0D, 80.0D, 0.0D)), "16 blocks up");
        assertEquals(Optional.of(VillagerHireRule.OUT_OF_BOUNDS), VillagerHireRule.outOfBounds(this.at(120.0D, 64.0D, 0.0D)), "112 blocks off");
        assertTrue(VillagerHireRule.outOfBounds(this.at(90.0D, 70.0D, 0.0D)).isEmpty());
    }

    @Test
    void termsAndTheUnservedShareOfThePay() {
        assertEquals(new VillagerHireTerms(VillagerHireWork.PORTER, 8, 1), VillagerHireRule.terms(VillagerHireWork.PORTER, 0.06D, 0.5D, 20));
        assertEquals(new VillagerHireTerms(VillagerHireWork.PORTER, 5, 1), VillagerHireRule.terms(VillagerHireWork.PORTER, 0.06D, 0.5D, 5));
        assertEquals(new VillagerHireTerms(VillagerHireWork.GUARD, 1, 3), VillagerHireRule.terms(VillagerHireWork.GUARD, 1.2D, 0.5D, 20));

        assertEquals(List.of(new ExchangeLine(EMERALD, 2)), VillagerHireRule.unserved(List.of(new ExchangeLine(EMERALD, 5)), 0.5D));
        assertEquals(List.of(), VillagerHireRule.unserved(List.of(new ExchangeLine(EMERALD, 1)), 0.5D));
        assertTrue(VillagerHireRule.refundsPay("village_alarmed"));
        assertTrue(VillagerHireRule.refundsPay("day_over"));
        assertTrue(VillagerHireRule.refundsPay(VillagerHireRule.HUNGRY));
        assertFalse(VillagerHireRule.refundsPay("player_lost"));
        assertFalse(VillagerHireRule.refundsPay("cancelled"));
        assertFalse(VillagerHireRule.refundsPay(VillagerHireRule.OUT_OF_BOUNDS));
        assertEquals(List.of(new ExchangeLine(EMERALD, 3)),
            VillagerHireRule.merged(List.of(new ExchangeLine(EMERALD, 1)), List.of(new ExchangeLine(EMERALD, 2))));
    }

    private VillagerResidentView at(final double x, final double y, final double z) {
        return new VillagerResidentView(this.farmer.resident(), this.farmer.snapshot(), this.farmer.world(),
            new Location(this.world.world(), x, y, z), VillagerDailyPhase.ACTIVE, false, this.farmer.villageKey(), this.farmer.villageCenter());
    }
}
