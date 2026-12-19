package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerEdgeStandIns}: a village whose farmer is not at the edge has no stand-in; once
 * every resident who farms for it is at the edge, one resident who is not is named, never a guard, one that does
 * not starve before one that does and one with no craft or mine to mind before one with; the one named is kept
 * while it stays off the edge and replaced when it reaches it; the stand-in is released when the farmer is above
 * the edge again; a village with nobody able has none; a village with nobody who farms at all has a stand-in
 * while it has a field and none without one; and a village of guards only has a guard stand in, one off duty first.
 */
final class VillagerEdgeStandInsTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = this.view(4, "farmer");
    private final VillagerResidentView guard = VillagerResidentViews.view(
        this.world, 6, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
    private final VillagerResidentView carpenter = this.view(8, "carpenter");
    private final VillagerResidentView shepherd = this.view(10, "shepherd");
    private final VillagerResidentView cleric = this.view(12, "cleric");
    private final VillagerResidentCapture capture =
        VillagerResidentViews.capture(1L, this.farmer, this.guard, this.carpenter, this.shepherd, this.cleric);
    private final VillagerEdgeStandIns standIns = new VillagerEdgeStandIns(Logger.getLogger("test"));
    private final String key = this.farmer.villageKey();

    @Test
    void oneWhoIsNotAtTheEdgeStandsInWhileEveryFarmerIs() {
        this.standIns.tick(this.capture, Set.of(), Set.of(), village -> true);
        assertTrue(this.standIns.standIns().isEmpty(), "the farmer works");

        // The shepherd starves, so the cleric, who does not, is named before it, and both before the carpenter.
        this.standIns.tick(this.capture, Set.of(this.farmer.actorId()), Set.of(this.shepherd.actorId()), village -> true);
        assertEquals(Map.of(this.key, this.cleric.actorId()), this.standIns.standIns());

        // Kept though another would now come first.
        this.standIns.tick(this.capture, Set.of(this.farmer.actorId()), Set.of(this.cleric.actorId()), village -> true);
        assertEquals(Map.of(this.key, this.cleric.actorId()), this.standIns.standIns());

        // At the edge itself, it is replaced.
        this.standIns.tick(this.capture, Set.of(this.farmer.actorId(), this.cleric.actorId()), Set.of(), village -> true);
        assertEquals(Map.of(this.key, this.shepherd.actorId()), this.standIns.standIns());

        this.standIns.tick(this.capture, Set.of(this.cleric.actorId()), Set.of(), village -> true);
        assertTrue(this.standIns.standIns().isEmpty(), "the farmer is above the edge again");
    }

    @Test
    void aCrafterStandsInOnlyWhenNobodyElseCanAndAGuardNever() {
        this.standIns.tick(this.capture, Set.of(this.farmer.actorId(), this.shepherd.actorId(), this.cleric.actorId()), Set.of(), village -> true);
        assertEquals(Map.of(this.key, this.carpenter.actorId()), this.standIns.standIns());
        this.standIns.tick(this.capture,
            Set.of(this.farmer.actorId(), this.shepherd.actorId(), this.cleric.actorId(), this.carpenter.actorId()), Set.of(), village -> true);
        assertTrue(this.standIns.standIns().isEmpty(), "only the guard is left, and a guard does not stand in");
    }

    @Test
    void aVillageOfGuardsOnlyHasAGuardStandInOneOffDutyFirst() {
        // Minds, 2026-11-14, as director: at 775 three guards starved beside 28 wheat in their chest.
        final VillagerResidentView resting = VillagerResidentViews.view(
            this.world, 16, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture guards = VillagerResidentViews.capture(1L, this.guard, resting);
        this.standIns.tick(guards, Set.of(), Set.of(), village -> true);
        assertEquals(Map.of(this.key, resting.actorId()), this.standIns.standIns(), "the guard off duty first");

        this.standIns.tick(guards, Set.of(resting.actorId()), Set.of(), village -> true);
        assertEquals(Map.of(this.key, this.guard.actorId()), this.standIns.standIns(), "else the one on duty");
    }

    @Test
    void anAwakeStandInComesBeforeOneAsleep() {
        // Minds' scout, 2026-11-14: 775's stand-in was a night guard, asleep all day, and nothing was baked.
        final VillagerResidentView sleeper = VillagerResidentViews.withPhase(
            VillagerResidentViews.view(this.world, 16, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, false),
            VillagerDailyPhase.SLEEPING, false);
        final VillagerResidentCapture guards = VillagerResidentViews.capture(1L, this.guard, sleeper);
        this.standIns.tick(guards, Set.of(), Set.of(), village -> true);
        assertEquals(Map.of(this.key, this.guard.actorId()), this.standIns.standIns(), "awake, though on duty, before one asleep");

        final VillagerResidentView awake = VillagerResidentViews.withPhase(sleeper, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView asleep = VillagerResidentViews.withPhase(this.guard, VillagerDailyPhase.SLEEPING, false);
        this.standIns.tick(VillagerResidentViews.capture(2L, asleep, awake), Set.of(), Set.of(), village -> true);
        assertEquals(Map.of(this.key, awake.actorId()), this.standIns.standIns(), "one gone to sleep gives way to one awake");
    }

    @Test
    void aVillageWithNobodyWhoFarmsHasAStandInWhileItHasAField() {
        // A carpenter, a miner and a guard: no crop farmer, and nobody who may farm in a farmer's place.
        final VillagerResidentView miner = this.view(14, "miner");
        final VillagerResidentCapture bare = VillagerResidentViews.capture(1L, this.guard, this.carpenter, miner);
        assertTrue(bare.residents().stream().noneMatch(view -> VillagerFarmWorkCoordinator.farms(view, bare)));

        this.standIns.tick(bare, Set.of(), Set.of(), village -> false);
        assertTrue(this.standIns.standIns().isEmpty(), "no field, nothing to stand in for");

        this.standIns.tick(bare, Set.of(), Set.of(miner.actorId()), village -> true);
        assertEquals(Map.of(this.key, this.carpenter.actorId()), this.standIns.standIns());
        assertEquals(Map.of(this.carpenter.actorId(), Set.of()), this.standIns.feeds());

        this.standIns.tick(bare, Set.of(), Set.of(), village -> false);
        assertTrue(this.standIns.standIns().isEmpty(), "released with its last field");
    }

    private VillagerResidentView view(final int bed, final String profession) {
        return VillagerResidentViews.view(this.world, bed, profession, VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    }
}
