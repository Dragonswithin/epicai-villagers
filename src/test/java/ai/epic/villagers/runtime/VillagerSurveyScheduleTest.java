package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** Exercises the same server-tick callbacks and current capture used by the host, without a world scan. */
final class VillagerSurveyScheduleTest {
    private long now;
    private boolean active = true;
    private final Map<Long,Runnable> tasks = new TreeMap<>();
    private final List<Long> observedAt = new ArrayList<>();
    private final List<VillagerResidentCapture.Village> observed = new ArrayList<>();
    private final VillagerSurveySchedule schedule = new VillagerSurveySchedule(() -> now, () -> active,
        (delay, task) -> {
            long due = now + delay;
            assertNull(tasks.put(due, task));
            return () -> tasks.remove(due, task);
        },
        (village, tick) -> {
            observed.add(village);
            observedAt.add(tick);
            return true;
        });

    @Test
    void oneVillagePerInterstitialTickPreservesEveryDeadlineAndServesTheWholeBacklog() {
        Map<String,VillagerResidentCapture.Village> villages = new LinkedHashMap<>();
        for (int i = 0; i < 12; i++) {
            String key = "village-" + i;
            villages.put(key, village(key));
        }
        for (now = 0; now <= 1_213; now++) {
            if (now % 10 == 0) {
                assertFalse(tasks.containsKey(now), "no survey runs on the resident work tick");
                schedule.admit(now, villages);
            }
            serve();
        }
        List<Long> first = List.of(1L,2L,3L,4L,5L,6L,7L,8L,9L,11L,12L,13L);
        assertEquals(first, observedAt.subList(0,12));
        assertEquals(first.stream().map(tick -> tick + 1_200).toList(), observedAt.subList(12,24));
        assertEquals(List.copyOf(villages.values()), observed.subList(0,12));
        assertEquals(observed.subList(0,12), observed.subList(12,24));
        assertEquals(0, tasks.size());
    }

    @Test
    void parkingAndIncompleteCaptureCancelPendingReadsAndResumeWithTheCurrentVillages() {
        var gone = village("gone");
        var old = village("retained");
        var current = village("retained");
        schedule.admit(now, Map.of("gone", gone, "retained", old));
        active = false;
        ++now;
        serve();
        assertTrue(observed.isEmpty());
        assertTrue(tasks.isEmpty());
        active = true;
        now = 10;
        schedule.admit(now, Map.of("retained",old));
        schedule.suspend();
        ++now;
        serve();
        assertTrue(observed.isEmpty());
        now = 20;
        schedule.admit(now, Map.of("retained",current));
        ++now;
        serve();
        assertSame(current, observed.getFirst());

        now = 30;
        schedule.admit(now, Map.of("added",village("added")));
        schedule.clear();
        assertTrue(tasks.isEmpty());
        now = 40;
        schedule.admit(now, Map.of("retained",current));
        ++now;
        serve();
        assertEquals(List.of(21L,41L), observedAt);
    }

    private void serve() {
        var task = tasks.remove(now);
        if (task != null) task.run();
    }

    private static VillagerResidentCapture.Village village(String key) {
        return new VillagerResidentCapture.Village(key,null,null,List.of());
    }
}
