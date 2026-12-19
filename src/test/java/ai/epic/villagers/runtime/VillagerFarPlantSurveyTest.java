package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/** Drives the production page callbacks against successive Paper ticks and ordinary village captures. */
final class VillagerFarPlantSurveyTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(world, 10, "farmer",
        VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentCapture capture = VillagerResidentViews.capture(0, farmer);
    private final VillagerResidentCapture.Village village = capture.villages().get(farmer.villageKey());
    private long now;
    private boolean active = true;
    private boolean worldCurrent = true;
    private final Map<Long, Runnable> timers = new TreeMap<>();
    private final List<Long> sampleTicks = new ArrayList<>();
    private final List<Integer> starts = new ArrayList<>();
    private final List<Integer> ends = new ArrayList<>();
    private final VillagerFarPlantSurvey survey = new VillagerFarPlantSurvey((world, x, z, r, start, end, blocks, found) -> {
        assertSame(village.world(), world);
        assertEquals(96, r);
        assertTrue(end - start <= VillagerFarPlantSurvey.PAGE_COLUMNS);
        assertTrue(now % 10 >= 1 && now % 10 <= 7);
        sampleTicks.add(now);
        starts.add(start);
        ends.add(end);
        found.add(new VillagerPlantGathering.Spot(start, 64, z, blocks.iterator().next()));
    }, world -> worldCurrent);
    private final VillagerSurveySchedule.Later later = (delay, task) -> {
        long due = now + delay;
        assertTrue(delay > 0);
        assertNull(timers.put(due, task));
        return () -> timers.remove(due, task);
    };

    private void schedule(VillagerResidentCapture residents, Set<String> alarms) {
        survey.schedule(now, residents, alarms, () -> now, () -> active, later);
    }

    private void serve() {
        var item = timers.remove(now);
        if (item != null) item.run();
    }

    @Test
    void completeScansCoverTheOriginalSquareInOrderWithOneBoundedPagePerInterstitialTick() {
        var berries = VillagerPlantGathering.Plant.BERRIES;
        var seed = VillagerPlantGathering.Plant.SEED_GRASS;
        assertTrue(survey.request(berries, village, 0).isEmpty());
        assertTrue(survey.request(seed, village, 0).isEmpty());
        for (now = 0; now <= 240; now++) {
            if (now % 10 == 0) schedule(capture, Set.of());
            serve();
            if (now == 90) assertTrue(survey.request(berries, village, now).isEmpty());
        }
        var first = survey.request(berries, village, now).orElseThrow();
        var second = survey.request(seed, village, now).orElseThrow();
        var original = new ArrayList<Integer>();
        for (int i = 0; i < 193 * 193; i += 512) original.add(i);
        assertEquals(original, first.stream().map(VillagerPlantGathering.Spot::x).toList());
        assertEquals(original, second.stream().map(VillagerPlantGathering.Spot::x).toList());
        assertEquals(193 * 193, ends.get(original.size() - 1));
        assertEquals(193 * 193, ends.getLast());
        assertEquals(sampleTicks.size(), sampleTicks.stream().distinct().count());
        assertTrue(timers.isEmpty());
    }

    @Test
    void lateDuplicateStoppedAlarmedAndReplacedWorkCannotPublishOldColumns() {
        var plant = VillagerPlantGathering.Plant.BERRIES;
        schedule(capture, Set.of());
        assertTrue(timers.isEmpty(), "startup with no ordinary demand");
        assertTrue(survey.request(plant, village, now).isEmpty());
        schedule(capture, Set.of());
        Runnable first = timers.remove(1L);
        now = 1;
        first.run();
        first.run();
        assertEquals(List.of(0), starts);
        Runnable late = timers.remove(2L);
        now = 10;
        late.run();
        assertEquals(1, starts.size(), "missed host pass cannot run a catch-up page");
        schedule(capture, Set.of(village.key()));
        assertTrue(timers.isEmpty());
        survey.request(plant, village, now);
        schedule(capture, Set.of());
        now++;
        serve();
        assertEquals(List.of(0, 0), starts);
        var pending = timers.remove(12L);
        survey.clear();
        now++;
        pending.run();
        assertEquals(2, starts.size());
        now = 20;
        survey.request(plant, village, now);
        schedule(capture, Set.of());
        active = false;
        now++;
        serve();
        assertTrue(timers.isEmpty());
        active = true;
        now = 30;
        survey.request(plant, village, now);
        schedule(VillagerResidentCapture.incomplete(now), Set.of());
        assertTrue(timers.isEmpty());
        survey.request(plant, village, now);
        var moved = new VillagerResidentCapture.Village(village.key(), village.world(),
            new Location(village.world(), village.center().getX() + 1, 64, village.center().getZ()), List.of());
        survey.request(plant, moved, now);
        schedule(capture, Set.of());
        assertTrue(timers.isEmpty(), "capture changed before the new center was observed");
        survey.request(plant, village, now);
        schedule(capture, Set.of());
        worldCurrent = false;
        now++;
        serve();
        assertTrue(timers.isEmpty());
        assertEquals(2, starts.size());
    }
}
