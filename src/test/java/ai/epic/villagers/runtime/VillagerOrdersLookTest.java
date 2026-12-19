package ai.epic.villagers.runtime;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises the host wake deadline, identity-bound real looks and the fixed one-minute storehouse wait. */
final class VillagerOrdersLookTest {
    @Test
    void ordersAreTakenWhenEveryCrafterLookedOrAMinuteHasPassed() {
        var look = new VillagerOrdersLook();
        var world = new VillagerWorldFixture();
        var maker = VillagerResidentViews.view(world, 22, "carpenter", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        var capture = VillagerResidentViews.capture(1, maker);
        look.guardThrough(81);
        look.startClock(1);
        look.inspected(maker, true);
        look.finish(1, true, true, 1, 0, true);
        assertFalse(look.taken());
        assertFalse(look.first());
        look.guardThrough(81);
        look.startClock(41);
        look.finish(41, true, false, 1, 0, true);
        assertFalse(look.taken());
        look.startClock(81);
        look.finish(81, true, false, 1, 0, true);
        look.guardThrough(81);
        look.startClock(1241);
        assertTrue(look.deadlineLooks(1241, capture, v -> true, actor -> true).isEmpty());
        look.finish(1241, true, false, 1, 0, true);
        assertFalse(look.taken(), "deadline is measured from the first original edge after the wake guard");
        look.startClock(1281);
        assertTrue(look.deadlineLooks(1281, capture, v -> true, actor -> true).isEmpty());
        look.finish(1281, true, false, 1, 0, true);
        assertTrue(look.taken());
        look.await();
        assertTrue(look.first());
        look.startClock(5000);
        look.inspected(maker, false);
        look.finish(5000, true, true, 1, 0, true);
        assertTrue(look.taken(), "a genuine new wake and successful full look can release wants");
    }
}
