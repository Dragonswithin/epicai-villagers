package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.*;
import ai.epic.villagers.storage.*;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises {@link VillagerTreeReplantReasons} through the real {@link VillagerForestWorkCoordinator} and the
 * planting owner's own result codes: a forester owing a sapling says why it plants none once per change of
 * reason, with and without the host's phased surveys installed, and a bill forbidden before a start is not
 * said again. {@link VillagerForestWorkCoordinatorTest} is the fixture. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerTreeReplantReasonsTest {
    final VillagerForestWorkCoordinatorTest fixture = new VillagerForestWorkCoordinatorTest();

    @Test void aForesterOwingASaplingSaysWhyItDoesNotPlantOncePerChangeOfReason(VillagerDatabase db) {
        var lines = new ArrayList<String>();
        var handler = fixture.said(lines);
        try {
            fixture.setup(db);
            fixture.surveyThenRun();
            fixture.completeOriginalCut();
            fixture.run(101, 300); // The village's area and the grown tree's room are unknown (scope UNKNOWN).
            var spoken = lines.stream().filter(line -> line.contains("does not replant")).toList();
            assertEquals(1, spoken.size(), "once, not on each of twenty passes: " + spoken);
            assertEquals("Forester " + fixture.forester.resident().identityName() + " does not replant: the village's built area or the room"
                + " the grown tree needs is not known (1 felled tree).", spoken.getFirst());

            fixture.scope = VillagerTreeReplantPolicy.Decision.ALLOW; // Now it may plant, and carries no acacia sapling.
            fixture.run(310, 500);
            // One pass on which the area read comes back unknown, as when Core has not finished a growth read, is no new reason.
            fixture.scope = VillagerTreeReplantPolicy.Decision.UNKNOWN;
            fixture.tick(505, Set.of(), Set.of(), Set.of());
            fixture.scope = VillagerTreeReplantPolicy.Decision.ALLOW;
            // Busy elsewhere, then free again: neither is a new reason for the sapling staying out of the ground.
            for (long tick = 510; tick <= 600; tick += 10) fixture.tick(tick, Set.of(fixture.forester.actorId()), Set.of(), Set.of());
            fixture.run(610, 800);
            spoken = lines.stream().filter(line -> line.contains("does not replant")).toList();
            assertEquals(2, spoken.size(), spoken.toString());
            assertTrue(spoken.getLast().endsWith("does not replant: it carries too few saplings (1 felled tree)."), spoken.getLast());

            // the maintainer's rule: no tree is replanted inside the village walls or where its growth would block doors, paths, plots or pens.
            fixture.scope = VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE;
            fixture.run(810, 1_000);
            spoken = lines.stream().filter(line -> line.contains("does not replant")).toList();
            assertEquals(3, spoken.size(), spoken.toString());
            assertTrue(spoken.getLast().contains("so it is never replanted (1 felled tree)."), spoken.getLast());
            assertTrue(fixture.core.worldActions.submissions.isEmpty());
            fixture.forests.stop();

            fixture.setup(db); // A bill forbidden before this start is owed no longer: a start does not say it again.
            fixture.scope = VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE;
            fixture.run(0, 300);
            assertEquals(3, lines.stream().filter(line -> line.contains("does not replant")).count());
        } finally {
            Logger.getLogger("forest-test").removeHandler(handler);
        }
    }

    @Test void withTheHostsPhasedSurveysInstalledTheReasonIsStillSaidOnce(VillagerDatabase db) {
        var lines = new ArrayList<String>();
        var handler = fixture.said(lines);
        try {
            fixture.setup(db);
            fixture.surveyThenRun();
            fixture.completeOriginalCut();
            var callbacks = new TreeMap<Long,Runnable>();
            long[] clock = {101};
            fixture.forests.phaseSurveys((delay, run) -> {
                long at = clock[0] + delay;
                assertNull(callbacks.put(at, run));
                return () -> callbacks.remove(at, run);
            }, () -> clock[0], w -> w == fixture.world.world());
            fixture.scope = VillagerTreeReplantPolicy.Decision.ALLOW;
            for (long host = 101; host <= 301; host += 10) {
                clock[0] = host;
                fixture.tick(host, Set.of(), Set.of(), Set.of());
                while (!callbacks.isEmpty() && callbacks.firstKey() < host + 10) {
                    clock[0] = callbacks.firstKey();
                    callbacks.pollFirstEntry().getValue().run();
                }
            }
            var spoken = lines.stream().filter(line -> line.contains("does not replant")).toList();
            assertEquals(1, spoken.size(), spoken.toString());
            assertTrue(spoken.getFirst().endsWith("does not replant: it carries too few saplings (1 felled tree)."), spoken.getFirst());
        } finally {
            Logger.getLogger("forest-test").removeHandler(handler);
        }
    }
}
