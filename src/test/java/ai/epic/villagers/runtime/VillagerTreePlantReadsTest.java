package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.FakeSurvey;
import org.junit.jupiter.api.Test;

/**
 * Exercises {@link VillagerTreePlantReads}' yield: while another reader's block is waited on, a replant check sends no new
 * page, and sends it once the wait ends. The intent is {@link VillagerTreeFellingTasksTest#intent}'s, a two-by-two dark
 * oak with its replant bill. Live 2026-12-01 on the test server: Core's diagnostic found two 2-cell replant pages, sent again each
 * pass, holding both of the plugin's block-read slots while Greywell's miner waited on its quarry's next cell.
 */
final class VillagerTreePlantReadsTest {
    private final FakeSurvey core = new FakeSurvey();
    private final VillagerTreeFellingTasksTest fixture = new VillagerTreeFellingTasksTest();

    @Test
    void noReplantPageIsSentWhileABlockIsWaitedOnAndOneIsSentAfter() {
        final boolean[] waiting = {true};
        final VillagerTreePlantReads reads = new VillagerTreePlantReads(this.core);
        reads.yieldReads(() -> waiting[0]);
        final VillagerTreeFellingIntent intent = this.fixture.intent(0);

        reads.current(intent, 1L, false);
        reads.current(intent, 2L, false);
        assertTrue(this.core.blockRequests.isEmpty(), "no page while the block is waited on");

        waiting[0] = false;
        reads.current(intent, 3L, false);
        assertEquals(1, this.core.blockRequests.size());
    }
}
