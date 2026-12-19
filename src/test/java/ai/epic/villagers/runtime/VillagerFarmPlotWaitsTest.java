package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerFarmPlotWaits}: a wait counts on from what a stop stored, under a new owner over the
 * same database and a tick counter begun anew; it is stored every {@link VillagerFarmPlotWaits#STORE_TICKS}; a wait
 * ended and forgotten starts from nothing; a plot farmed dry stays dry over a restart until it is built; and a
 * stored wait of a plot no longer to be built is forgotten at creation.
 * The Firholt case checks a partially elapsed water wait against the production threshold.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerFarmPlotWaitsTest {
    @Test
    void aWaitGoesOnOverAStopAndIsStoredAsItRuns(final VillagerDatabase database) throws Exception {
        final VillagerFarmPlotStore store = new VillagerFarmPlotStore(database);
        final VillagerFarmPlotWaits waits = this.waits(database, "plot");
        assertEquals(0L, waits.waited("plot", 1_000L));
        assertTrue(store.loadWaits().isEmpty(), "nothing stored before the first period");
        assertEquals(VillagerFarmPlotWaits.STORE_TICKS, waits.waited("plot", 1_000L + VillagerFarmPlotWaits.STORE_TICKS));
        assertEquals(Map.of("plot", new VillagerFarmPlotStore.Wait(VillagerFarmPlotWaits.STORE_TICKS, false)), store.loadWaits());
        assertEquals(900L, waits.waited("plot", 1_900L));
        waits.stop();
        assertEquals(Map.of("plot", new VillagerFarmPlotStore.Wait(900L, false)), store.loadWaits());

        final VillagerFarmPlotWaits again = this.waits(database, "plot");
        assertEquals(900L, again.waited("plot", 40L), "a restart's tick counter begins anew; the wait does not");
        assertEquals(960L, again.waited("plot", 100L));
        again.end("plot", true);
        assertTrue(store.loadWaits().isEmpty());
        assertEquals(0L, again.waited("plot", 200L));
    }

    @Test
    void resumedWaterWaitReachesTheDryThresholdWithoutResetting(final VillagerDatabase database) throws Exception {
        final VillagerFarmPlotStore store = new VillagerFarmPlotStore(database);
        final String plot = "firholt|722,-994";
        final long savedWait = 9_000L;
        final long firstCheck = 40L;
        store.saveWait(plot, new VillagerFarmPlotStore.Wait(savedWait, false));

        final VillagerFarmPlotWaits resumed = this.waits(database, plot);
        final long dueTick = firstCheck + VillagerFarmBuilding.WAIT_TICKS - savedWait;
        assertEquals(savedWait, resumed.waited(plot, firstCheck));
        assertEquals(VillagerFarmBuilding.WAIT_TICKS - 1, resumed.waited(plot, dueTick - 1));
        assertFalse(resumed.dry(plot));
        assertEquals(VillagerFarmBuilding.WAIT_TICKS, resumed.waited(plot, dueTick));

        resumed.farmedDry(plot);
        resumed.stop();
        assertTrue(this.waits(database, plot).dry(plot));
        assertEquals(Map.of(plot, new VillagerFarmPlotStore.Wait(0L, true)), store.loadWaits());
    }

    @Test
    void aDryPlotStaysDryUntilBuiltAndABuiltPlotsWaitIsForgotten(final VillagerDatabase database) throws Exception {
        final VillagerFarmPlotStore store = new VillagerFarmPlotStore(database);
        final VillagerFarmPlotWaits waits = this.waits(database, "plot", "other");
        waits.waited("plot", 0L);
        waits.farmedDry("plot");
        assertTrue(waits.dry("plot"));
        assertFalse(waits.dry("other"));
        waits.waited("other", 0L);
        waits.waited("other", 700L);
        waits.stop();

        final VillagerFarmPlotWaits again = this.waits(database, "plot");
        assertTrue(again.dry("plot"));
        assertEquals(Map.of("plot", new VillagerFarmPlotStore.Wait(0L, true)), store.loadWaits(), "the other plot is no longer to be built");
        again.built("plot");
        assertFalse(again.dry("plot"));
        assertTrue(store.loadWaits().isEmpty());
    }

    @Test
    void aLaterMaterialWaitCannotEraseAnUnfinishedPlotsDryFlag(final VillagerDatabase database) throws Exception {
        final String plot = "firholt|722,-994";
        final var store = new VillagerFarmPlotStore(database);
        final var first = this.waits(database, plot);
        first.farmedDry(plot);
        first.waited(plot, 100);
        first.waited(plot, 700);
        assertEquals(new VillagerFarmPlotStore.Wait(600, true), store.loadWaits().get(plot));
        first.waited(plot, 1000);
        first.stop();

        final var reopened = this.waits(database, plot);
        assertTrue(reopened.dry(plot));
        assertEquals(900, reopened.waited(plot, 4));
        reopened.end(plot, true);
        assertEquals(new VillagerFarmPlotStore.Wait(0, true), store.loadWaits().get(plot));
        final var afterMaterials = this.waits(database, plot);
        assertTrue(afterMaterials.dry(plot));
        assertEquals(0, afterMaterials.waited(plot, 2));
        afterMaterials.built(plot);
        assertTrue(store.loadWaits().isEmpty());
    }

    private VillagerFarmPlotWaits waits(final VillagerDatabase database, final String... unbuilt) {
        return new VillagerFarmPlotWaits(new VillagerFarmPlotStore(database), Set.of(unbuilt), Logger.getLogger("test"));
    }
}
