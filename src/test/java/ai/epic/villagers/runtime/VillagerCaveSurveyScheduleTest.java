package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.BiPredicate;
import java.util.function.Function;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/** Runs the actual Paper-facing census schedule against loaded, changing and invalidated village fixtures. */
final class VillagerCaveSurveyScheduleTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final List<VillagerResidentView> residents = new ArrayList<>();
    private final Map<Long, Runnable> scheduled = new TreeMap<>();
    private final Map<Long, Integer> reads = new HashMap<>();
    private final Map<Integer, List<Integer>> positions = new HashMap<>();
    private boolean running = true;
    private boolean current = true;
    private boolean loaded = true;
    private boolean inspectOrder;
    private boolean originalWeb;
    private long now;
    private final VillagerCaveWebScan scan = new VillagerCaveWebScan(new VillagerQuarrySites.Ground() {
        @Override public Optional<Integer> surface(World w, int x, int z) {
            throw new AssertionError("the cave census reads blocks only");
        }

        @Override public Optional<String> key(World w, int x, int y, int z) {
            reads.merge(now, 1, Integer::sum);
            if (!loaded) return Optional.empty();
            if (inspectOrder) {
                final int village = Math.floorDiv(x, 160);
                int offset = ((x & 15) * 16 + (z & 15)) * 57 + y - 36;
                assertEquals(-1, z >> 4);
                positions.computeIfAbsent(village, ignored -> new ArrayList<>()).add(offset);
            }
            if (originalWeb && x == 0 && y == 64 && z == -16) return Optional.of("minecraft:cobweb");
            return Optional.of(y < 64 ? "minecraft:stone" : "minecraft:air");
        }
    }, w -> current);
    private final VillagerCaveSurveySchedule schedule = new VillagerCaveSurveySchedule(scan);
    private final Function<String, BiPredicate<Integer, Integer>> clear = key -> (x, z) -> false;

    private VillagerResidentCapture capture(int count) {
        for (int i = residents.size(); i < count; i++) {
            final var original = VillagerResidentViews.view(world, 8 + i * 160, "guard", VillagerScheduleKind.STANDARD,
                VillagerDailyPhase.ACTIVE, false);
            residents.add(new VillagerResidentView(original.resident(), original.snapshot(), original.world(), original.position(),
                original.phase(), original.onDuty(), "v" + i, world.location(8 + i * 160, 64, 0)));
        }
        return new VillagerResidentCapture(residents.subList(0, count), true, now);
    }

    private void deadline(VillagerResidentCapture capture, long day) {
        for (var v : capture.villages().values()) {
            scan.step(v.key(), v.world(), v.center().getBlockX(), v.center().getBlockY(), v.center().getBlockZ(), clear, day);
        }
    }

    private void admit(VillagerResidentCapture capture) {
        schedule.admit(now, capture, () -> now, () -> running, (delay, callback) -> {
            assertTrue(delay > 0);
            long when = now + delay;
            assertNull(scheduled.put(when, callback));
            return () -> scheduled.remove(when, callback);
        });
    }

    private void service() {
        var callback = scheduled.remove(now);
        if (callback != null) callback.run();
    }

    @Test
    void sixVillagesReadTheExactOriginalChunkOffHostOnceAndAdoptOnlyOnTheDeadline() {
        final var group = capture(6);
        deadline(group, 0);
        assertTrue(reads.isEmpty(), "cold admission does no bulk world reads");
        inspectOrder = true;
        for (now = 0; now < 100; now++) {
            if (now % 10 == 0) admit(group);
            service();
        }
        assertEquals(66, reads.size());
        for (var entry : reads.entrySet()) {
            assertTrue(entry.getKey() % 10 != 0 && entry.getKey() % 10 != VillagerSavedTrees.PHASE_OFFSET);
            assertTrue(entry.getValue() <= 24 * 57);
        }
        final var expected = java.util.stream.IntStream.range(0, 256 * 57).boxed().toList();
        assertEquals(6, positions.size());
        for (int i = 0; i < 6; i++) {
            assertEquals(expected, positions.get(i), "village " + i);
            assertFalse(scan.pending("v" + i), "no second chunk before the ordinary deadline");
            assertTrue(scan.webs("v" + i).isEmpty());
        }
        inspectOrder = false;
        deadline(group, 0);
        assertEquals(6, reads.get(now), "one loaded check for each completed chunk");
        assertTrue(scan.pending("v5"));
    }

    @Test
    void missedCallbacksRestMissingCapturesAndWorldChangesCannotPublishOrCatchUp() {
        final var group = capture(1);
        deadline(group, 0);
        admit(group);
        var late = scheduled.remove(1L);
        now = 10;
        late.run();
        assertTrue(reads.isEmpty());
        admit(group);
        var original = scheduled.remove(11L);
        now = 11;
        original.run();
        original.run();
        assertEquals(24 * 57, reads.get(now));
        var stopped = scheduled.remove(12L);
        running = false;
        now++;
        stopped.run();
        assertFalse(reads.containsKey(now));
        assertTrue(scheduled.isEmpty());
        assertFalse(scan.pending("v0"));
        running = true;
        now = 100;
        deadline(group, 0);
        admit(group);
        now++;
        service();
        var stale = scheduled.remove(102L);
        now = 110;
        admit(VillagerResidentCapture.incomplete(now));
        stale.run();
        assertFalse(reads.containsKey(now));
        now = 200;
        deadline(group, 0);
        admit(group);
        current = false;
        now++;
        service();
        assertFalse(reads.containsKey(now));
        assertFalse(scan.pending("v0"));
        assertTrue(scan.webs("v0").isEmpty());
        current = true;
        now = 300;
        deadline(group, 0);
        admit(group);
        final var beforeMove = scheduled.remove(301L);
        final var first = residents.getFirst();
        final var moved = new VillagerResidentView(first.resident(), first.snapshot(), first.world(), first.position(),
            first.phase(), first.onDuty(), first.villageKey(), world.location(24, 64, 0));
        now = 310;
        admit(new VillagerResidentCapture(List.of(moved), true, now));
        beforeMove.run();
        assertFalse(scan.pending("v0"));
        assertFalse(reads.containsKey(now));
        now = 400;
        deadline(group, 0);
        admit(group);
        var stoppedAtClose = scheduled.remove(401L);
        schedule.clear();
        now++;
        stoppedAtClose.run();
        assertFalse(reads.containsKey(now));
        assertTrue(scheduled.isEmpty());
    }

    @Test
    void unloadingDiscardsEarlierWebsInThatChunkAndThePreviousCompletedDayStaysVisible() {
        final var group = capture(1);
        originalWeb = true;
        for (int chunk = 0; chunk <= 81; chunk++) {
            deadline(group, 0);
            while (scan.pending("v0")) scan.readPage("v0", 24);
        }
        assertEquals(1, scan.webs("v0").size());
        deadline(group, 1);
        scan.readPage("v0", 24);
        loaded = false;
        scan.readPage("v0", 24);
        assertFalse(scan.pending("v0"));
        assertEquals(1, scan.webs("v0").size());
        originalWeb = false;
        loaded = true;
        for (int chunk = 0; chunk < 81; chunk++) {
            deadline(group, 1);
            while (scan.pending("v0")) scan.readPage("v0", 24);
            assertEquals(1, scan.webs("v0").size());
        }
        deadline(group, 1);
        assertTrue(scan.webs("v0").isEmpty(), "the abandoned partial observation cannot enter the new complete result");
    }
}
