package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Exercises the host fallback and independent Paper tick slots, including stale callbacks already delivered. */
final class VillagerDutyMaintenanceTest {
    @Test
    void firstMissedReplacedAndParkedIntervalsCannotChargeOrReviveAnotherPass() {
        long[] tick = {0};
        boolean[] current = {true};
        final var capture = new VillagerResidentCapture(List.of(), true, 0);
        final Map<Long,Runnable> due = new HashMap<>();
        final var phases = new VillagerDutyMaintenance((delay, body) -> {
            long at = tick[0] + delay;
            assertNull(due.put(at,body));
            return () -> due.remove(at,body);
        }, () -> tick[0], ignored -> current[0]);
        List<Long> plans = new ArrayList<>();
        List<Long> doors = new ArrayList<>();
        phases.begin(0,capture);
        phases.plan(0,plans::add);
        assertFalse(phases.door(0,() -> true,doors::add));
        tick[0] = 10;
        phases.begin(10,capture);
        phases.plan(10,plans::add);
        assertTrue(phases.door(10,() -> true,doors::add));
        assertTrue(phases.door(10,() -> false,doors::add));
        tick[0] = 12; due.remove(12L).run();
        tick[0] = 14; due.remove(14L).run();
        tick[0] = 15; due.remove(15L).run();
        assertEquals(List.of(0L,12L),plans);
        assertEquals(List.of(14L),doors);
        tick[0] = 20; phases.begin(20,capture); phases.plan(20,plans::add);
        current[0] = false;
        tick[0] = 22; due.remove(22L).run();
        current[0] = true;
        tick[0] = 30; phases.begin(30,capture); phases.plan(30,plans::add);
        assertFalse(phases.door(30,() -> true,doors::add));
        tick[0] = 40; phases.begin(40,capture); phases.plan(40,plans::add);
        Runnable undelivered = due.get(42L);
        phases.suspend();
        tick[0] = 42; undelivered.run();
        assertEquals(List.of(0L,12L,30L),plans);
        assertTrue(due.isEmpty());
    }
}
