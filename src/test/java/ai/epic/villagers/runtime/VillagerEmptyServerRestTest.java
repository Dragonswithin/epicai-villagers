package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerEmptyServerRest}: villages rest only after the server has had no player for
 * {@link VillagerEmptyServerRest#REST_AFTER_TICKS}, a player back before then keeps them working,
 * one joining wakes them at once, a start with nobody online rests at once, and a rest begins in one pass only, the
 * pass at which the host ends the guards' patrols; the villages wake in one pass only, at a join or at a start with a
 * player online, the pass at which the residents' first walks are spread out.
 */
final class VillagerEmptyServerRestTest {
    @Test
    void restsOnlyAfterTheServerStaysEmptyForTheDelay() {
        final VillagerEmptyServerRest rest = new VillagerEmptyServerRest(java.util.logging.Logger.getLogger("test"));
        rest.update(50L, 1);
        assertEquals(VillagerEmptyServerRest.Change.NONE, rest.update(100L, 0));
        assertEquals(VillagerEmptyServerRest.Change.NONE, rest.update(100L + VillagerEmptyServerRest.REST_AFTER_TICKS - 1L, 0));
        assertFalse(rest.resting());
        assertEquals(VillagerEmptyServerRest.Change.RESTING, rest.update(100L + VillagerEmptyServerRest.REST_AFTER_TICKS, 0));
        assertTrue(rest.resting());
        assertEquals(VillagerEmptyServerRest.Change.NONE, rest.update(100L + 2L * VillagerEmptyServerRest.REST_AFTER_TICKS, 0));
    }

    @Test
    void aQuickRelogStartsTheDelayOver() {
        final VillagerEmptyServerRest rest = new VillagerEmptyServerRest(java.util.logging.Logger.getLogger("test"));
        rest.update(0L, 1);
        rest.update(1L, 0);
        rest.update(VillagerEmptyServerRest.REST_AFTER_TICKS - 10L, 1);
        assertEquals(VillagerEmptyServerRest.Change.NONE, rest.update(VillagerEmptyServerRest.REST_AFTER_TICKS, 0));
        assertFalse(rest.resting());
    }

    @Test
    void aStartWithNobodyOnlineRestsAtOnceAndAfterAPlayerTheDelayAppliesAgain() {
        final VillagerEmptyServerRest rest = new VillagerEmptyServerRest(java.util.logging.Logger.getLogger("test"));
        assertEquals(VillagerEmptyServerRest.Change.RESTING, rest.update(7L, 0), "no minute of work on an empty server after a start");
        assertTrue(rest.resting());
        assertEquals(VillagerEmptyServerRest.Change.NONE, rest.update(47L, 0));
        assertEquals(VillagerEmptyServerRest.Change.AWAKE, rest.update(100L, 1));
        assertEquals(VillagerEmptyServerRest.Change.NONE, rest.update(200L, 0));
        assertFalse(rest.resting(), "a player who leaves is given the delay");
        assertEquals(VillagerEmptyServerRest.Change.RESTING, rest.update(200L + VillagerEmptyServerRest.REST_AFTER_TICKS, 0));
    }

    @Test
    void aRestBeginsInOnePassOnlyTheOneThatEndsThePatrols() {
        final VillagerEmptyServerRest rest = new VillagerEmptyServerRest(java.util.logging.Logger.getLogger("test"));
        rest.restsThisPass(0L, 1);
        assertFalse(rest.began());
        rest.restsThisPass(10L, 0);
        assertFalse(rest.began(), "the delay");
        assertTrue(rest.restsThisPass(10L + VillagerEmptyServerRest.REST_AFTER_TICKS, 0));
        assertTrue(rest.began(), "the first pass of the rest");
        assertTrue(rest.restsThisPass(20L + VillagerEmptyServerRest.REST_AFTER_TICKS, 0));
        assertFalse(rest.began(), "not again while it rests");
        rest.restsThisPass(30L + VillagerEmptyServerRest.REST_AFTER_TICKS, 1);
        assertFalse(rest.began());
    }

    @Test
    void theVillagesWakeInOnePassOnly() {
        final VillagerEmptyServerRest rest = new VillagerEmptyServerRest(java.util.logging.Logger.getLogger("test"));
        rest.restsThisPass(0L, 1);
        assertTrue(rest.woke(), "a start with a player online is a wake");
        rest.restsThisPass(1L, 1);
        assertFalse(rest.woke());
        rest.restsThisPass(2L, 0);
        rest.restsThisPass(2L + VillagerEmptyServerRest.REST_AFTER_TICKS, 0);
        assertFalse(rest.woke(), "a rest is no wake");
        rest.restsThisPass(3L + VillagerEmptyServerRest.REST_AFTER_TICKS, 1);
        assertTrue(rest.woke(), "a player joining is");
        rest.restsThisPass(4L + VillagerEmptyServerRest.REST_AFTER_TICKS, 1);
        assertFalse(rest.woke());

        final VillagerEmptyServerRest empty = new VillagerEmptyServerRest(java.util.logging.Logger.getLogger("test"));
        empty.restsThisPass(0L, 0);
        assertFalse(empty.woke(), "a start on an empty server rests");
    }

    @Test
    void aPlayerJoiningWakesTheVillagesAtOnce() {
        final VillagerEmptyServerRest rest = new VillagerEmptyServerRest(java.util.logging.Logger.getLogger("test"));
        rest.update(0L, 0);
        rest.update(VillagerEmptyServerRest.REST_AFTER_TICKS, 0);
        assertEquals(VillagerEmptyServerRest.Change.AWAKE, rest.update(VillagerEmptyServerRest.REST_AFTER_TICKS + 10L, 1));
        assertFalse(rest.resting());
        assertEquals(VillagerEmptyServerRest.Change.NONE, rest.update(VillagerEmptyServerRest.REST_AFTER_TICKS + 20L, 2));
    }
}
