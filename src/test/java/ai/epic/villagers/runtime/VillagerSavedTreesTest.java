package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundFluid;
import ai.epic.core.api.world.GroundReadRequest;
import ai.epic.core.api.world.GroundReadSource;
import ai.epic.core.api.world.GroundTrunk;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerSavedTrees}: a village's ring is read in requests Core accepts, one
 * after another, and the trunks the facts show become the village's trees; the next read waits
 * {@link VillagerSavedTrees#REFRESH_TICKS}; a village with no tree in its ring is read on out to
 * {@link VillagerSavedTrees#WIDE_RADIUS_BLOCKS}. The real scheduling entry must keep all pages away
 * from the host tick, publish only a complete current village and prevent stale callbacks after cancellation.
 */
final class VillagerSavedTreesTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();

    @Test
    void readsTheRingInBatchesAndKeepsItsTrees() {
        this.core.survey.ground = (x, z) -> new GroundColumnFact(x, z, GroundReadSource.DISK, OptionalInt.of(63),
            Optional.of("minecraft:grass_block"), GroundFluid.NONE, OptionalInt.empty(),
            x == 40 && z == 0 ? Optional.of(new GroundTrunk("minecraft:oak_log", 64, 68, true)) : Optional.empty());
        final VillagerSavedTrees trees = new VillagerSavedTrees(this.core.survey, Logger.getLogger("test"));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, VillagerResidentViews.view(
            this.world, 10, "fletcher", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        ));

        long tick = 1L;
        trees.tick(tick, capture);
        while (trees.trees("village-a").isEmpty() && tick < 20L) {
            trees.tick(++tick, capture);
        }
        final int expected = VillagerSavedTrees.ring(8, 0).size();
        assertEquals(expected, this.core.survey.groundRequests.stream().mapToInt(request -> request.columns().size()).sum());
        assertTrue(this.core.survey.groundRequests.stream().allMatch(request -> request.columns().size() <= GroundReadRequest.MAXIMUM_COLUMNS));
        assertEquals(List.of(40), trees.trees("village-a").stream().map(VillagerTree::x).toList());

        final int requests = this.core.survey.groundRequests.size();
        trees.tick(tick + 1L, capture);
        assertEquals(requests, this.core.survey.groundRequests.size(), "the woods are read again only a day later");
    }

    @Test
    void aVillageWithNoTreeInItsRingIsReadOnFarther() {
        this.core.survey.ground = (x, z) -> new GroundColumnFact(x, z, GroundReadSource.DISK, OptionalInt.of(63),
            Optional.of("minecraft:grass_block"), GroundFluid.NONE, OptionalInt.empty(),
            x == 158 && z == 0 ? Optional.of(new GroundTrunk("minecraft:oak_log", 64, 68, true)) : Optional.empty());
        final VillagerSavedTrees trees = new VillagerSavedTrees(this.core.survey, Logger.getLogger("test"));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, VillagerResidentViews.view(
            this.world, 10, "fletcher", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        ));
        assertEquals(VillagerSavedTrees.RADIUS_BLOCKS, trees.reach("village-a"));

        long tick = 1L;
        trees.tick(tick, capture);
        while (trees.trees("village-a").isEmpty() && tick < 200L) {
            trees.tick(++tick, capture);
        }
        assertEquals(List.of(158), trees.trees("village-a").stream().map(VillagerTree::x).toList(), "150 blocks from the center");
        assertEquals(VillagerSavedTrees.WIDE_RADIUS_BLOCKS, trees.reach("village-a"));
        assertEquals(VillagerSavedTrees.ring(8, 0).size()
                + VillagerSavedTrees.ring(8, 0, VillagerSavedTrees.RADIUS_BLOCKS, VillagerSavedTrees.WIDE_RADIUS_BLOCKS).size(),
            this.core.survey.groundRequests.stream().mapToInt(request -> request.columns().size()).sum());
    }

    @Test
    void aWoodBillExpandsACompletedRingEvenWhenItHadOtherTreeHints() {
        this.core.survey.ground = (x, z) -> new GroundColumnFact(x, z, GroundReadSource.DISK, OptionalInt.of(63),
            Optional.of("minecraft:grass_block"), GroundFluid.NONE, OptionalInt.empty(),
            z != 0 ? Optional.empty() : x == 40
                ? Optional.of(new GroundTrunk("minecraft:birch_log", 64, 68, true)) : x == 110
                ? Optional.of(new GroundTrunk("minecraft:oak_log", 64, 68, true)) : Optional.empty());
        final var trees = new VillagerSavedTrees(this.core.survey, Logger.getLogger("test"));
        final var capture = VillagerResidentViews.capture(1L, VillagerResidentViews.view(
            this.world, 10, "fletcher", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false));

        long tick = 1;
        while (!trees.read("village-a") && tick < 100) trees.tick(tick++, capture);
        assertEquals(List.of(40), trees.trees("village-a").stream().map(VillagerTree::x).toList());
        trees.requestWiderWoods("village-a");
        while (trees.reach("village-a") == VillagerSavedTrees.RADIUS_BLOCKS && tick < 300) {
            trees.requestWiderWoods("village-a");
            trees.tick(tick++, capture);
        }
        assertEquals(VillagerSavedTrees.WIDE_RADIUS_BLOCKS, trees.reach("village-a"));
        assertEquals(List.of(40, 110), trees.trees("village-a").stream().map(VillagerTree::x).toList());
        final int requests = this.core.survey.groundRequests.size();
        trees.requestWiderWoods("village-a");
        trees.tick(tick, capture);
        assertEquals(requests, this.core.survey.groundRequests.size());
    }

    @Test
    void schedulesOneOriginalPageBetweenHostPassesAndPublishesOnlyOnTheNextHost() {
        var woods = new VillagerSavedTrees(this.core.survey, Logger.getLogger("test"));
        var member = resident();
        var other = new VillagerResidentView(member.resident(), member.snapshot(), member.world(), member.position(),
            member.phase(), member.onDuty(), "village-b", this.world.location(500, 64, 0));
        var capture = VillagerResidentViews.capture(1, member, other);
        // An actual near-ring tree in each village avoids extending the fixture to the empty outward ring.
        this.core.survey.ground = (x, z) -> ground(x, z, z == 0 && (x == 40 || x == 532));
        var phase = new Phase();
        for (long host = 100; host < 400 && !(woods.read("village-a") && woods.read("village-b")); host += 10) {
            phase.now = host;
            int before = this.core.survey.groundRequests.size();
            woods.admit(host, capture, () -> phase.now, () -> true, phase);
            assertEquals(before, this.core.survey.groundRequests.size(), "host never performs the native read");
            boolean firstWasPublished = woods.read("village-a");
            boolean secondWasPublished = woods.read("village-b");
            assertEquals(host + 8, phase.due);
            phase.now = phase.due;
            phase.action.run();
            int after = this.core.survey.groundRequests.size();
            assertTrue(after == before || after == before + 1);
            phase.action.run();
            assertEquals(after, this.core.survey.groundRequests.size(), "a duplicate callback cannot process a second page");
            assertEquals(firstWasPublished, woods.read("village-a"), "ready hints wait for the next host");
            assertEquals(secondWasPublished, woods.read("village-b"));
        }
        assertEquals(List.of(40), woods.trees("village-a").stream().map(VillagerTree::x).toList());
        assertEquals(List.of(532), woods.trees("village-b").stream().map(VillagerTree::x).toList());
        for (int center : new int[]{8, 500}) {
            var expected = VillagerSavedTrees.ring(center, 0);
            var actual = this.core.survey.groundRequests.stream().flatMap(r -> r.columns().stream())
                .filter(column -> Math.abs(column.x() - center) < 100).toList();
            assertEquals(expected, actual, "each original coordinate and both ring margins preserve their native order");
        }
    }

    @Test
    void restStopMissedDeadlineAndWorldReplacementRejectTheOriginalCallbackOrStagedResult() {
        this.core.survey.ground = (x, z) -> ground(x, z, x == 40 && z == 0);
        var woods = new VillagerSavedTrees(this.core.survey, Logger.getLogger("test"));
        var capture = VillagerResidentViews.capture(1, resident());
        var clock = new Phase();
        boolean[] allowed = {true};
        clock.now = 10;
        woods.admit(10, capture, () -> clock.now, () -> allowed[0], clock);
        var stale = clock.action;
        woods.suspend();
        assertTrue(clock.cancelled);
        clock.now = 18;
        stale.run();
        clock.now = 20;
        woods.admit(20, capture, () -> clock.now, () -> allowed[0], clock);
        allowed[0] = false;
        clock.now = 28;
        clock.action.run();
        allowed[0] = true;
        clock.now = 30;
        woods.admit(30, capture, () -> clock.now, () -> true, clock);
        clock.now = 40;
        clock.action.run();
        assertTrue(this.core.survey.groundRequests.isEmpty());

        int columns = VillagerSavedTrees.ring(8, 0).size();
        int pages = (columns + GroundReadRequest.MAXIMUM_COLUMNS - 1) / GroundReadRequest.MAXIMUM_COLUMNS;
        long host = 50;
        for (int step = 0; step <= pages; step++, host += 10) {
            clock.now = host;
            woods.admit(host, capture, () -> clock.now, () -> true, clock);
            clock.now += 8;
            clock.action.run();
        }
        assertEquals(pages, this.core.survey.groundRequests.size());
        assertFalse(woods.read("village-a"));
        woods.worldCurrent(w -> false);
        clock.now = host;
        woods.admit(host, capture, () -> clock.now, () -> true, clock);
        assertFalse(woods.read("village-a"), "a replaced world cannot receive an old ready observation");
        var afterStop = clock.action;
        woods.stop();
        woods.worldCurrent(w -> true);
        clock.now += 8;
        afterStop.run();
        assertEquals(pages, this.core.survey.groundRequests.size());
        assertFalse(woods.read("village-a"));
    }

    @Test
    void overlappingFactsReplaceOriginalHintsAndLargeResultsSealInBoundedPages() {
        var work = new VillagerWoodsSurveyWork(this.world.worldId(), 0, 0);
        for (int i = 0; i <= GroundReadRequest.MAXIMUM_COLUMNS + 1; i++) {
            work.add(ground(i % 100 - 50, i / 100 - 25, true));
        }
        var overlap = ground(-50, -25, false);
        work.add(overlap);
        assertFalse(work.finishPage(), "one callback may flatten at most one native page of hints");
        assertThrows(IllegalStateException.class, () -> work.add(overlap));
        assertTrue(work.finishPage());
        assertEquals(GroundReadRequest.MAXIMUM_COLUMNS + 2, work.facts().size());
        assertEquals(overlap, work.facts().getFirst());
        assertEquals(GroundReadRequest.MAXIMUM_COLUMNS + 1, work.trees().size());
        assertTrue(work.trees().stream().noneMatch(t -> t.x() == -50 && t.z() == -25));
        var distances = work.trees().stream().map(t -> t.horizontalDistanceSquared(0, 0)).toList();
        assertEquals(distances.stream().sorted().toList(), distances);
        assertThrows(UnsupportedOperationException.class, () -> work.facts().set(0, overlap));
    }

    private VillagerResidentView resident() {
        return VillagerResidentViews.view(this.world, 10, "fletcher",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    }

    private static GroundColumnFact ground(int x, int z, boolean trunk) {
        return new GroundColumnFact(x, z, GroundReadSource.DISK, OptionalInt.of(63),
            Optional.of("minecraft:grass_block"), GroundFluid.NONE, OptionalInt.empty(),
            trunk ? Optional.of(new GroundTrunk("minecraft:oak_log", 64, 68, true)) : Optional.empty());
    }

    /** A server-thread clock whose original queued callback can be retained past cancellation. */
    private static final class Phase implements VillagerSurveySchedule.Later {
        long now, due;
        boolean cancelled;
        Runnable action;

        @Override public Runnable schedule(long delay, Runnable action) {
            this.cancelled = false;
            this.due = this.now + delay;
            this.action = action;
            return () -> this.cancelled = true;
        }
    }
}
