package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerOffLevelWatch}: a resident outside its village's height band is named once with its owner, again
 * when the owner changes, never inside the band, and anew after it comes back and leaves again.
 */
final class VillagerOffLevelWatchTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView miner = VillagerResidentViews.view(
        this.world, 10, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final List<String> said = new ArrayList<>();

    @Test
    void namesTheOwnerOfAResidentOffItsVillagesLevelOncePerOwner() {
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(final LogRecord entry) {
                VillagerOffLevelWatchTest.this.said.add(entry.getMessage());
            }

            @Override public void flush() {
            }

            @Override public void close() {
            }
        });
        final VillagerOffLevelWatch watch = new VillagerOffLevelWatch(logger);
        final Map<String, Set<ai.epic.core.api.actor.ActorId>> owners = new LinkedHashMap<>();
        owners.put("the quarry", Set.of(this.miner.actorId()));
        watch.look(VillagerResidentViews.capture(1L, this.miner), owners);
        assertTrue(this.said.isEmpty(), "at the village's height: nothing said");

        final VillagerResidentView below = this.at(64.0D - 20.0D);
        watch.look(VillagerResidentViews.capture(2L, below), owners);
        watch.look(VillagerResidentViews.capture(3L, below), owners);
        assertEquals(List.of("Resident10 stands 20 blocks below its village's height (y 64, where its homes stand) at 10,44,0, driven by the quarry."), this.said);
        owners.clear();
        watch.look(VillagerResidentViews.capture(4L, below), owners);
        assertEquals("Resident10 stands 20 blocks below its village's height (y 64, where its homes stand) at 10,44,0, driven by no owner.", this.said.getLast());
        watch.look(VillagerResidentViews.capture(5L, this.miner), owners);
        watch.look(VillagerResidentViews.capture(6L, below), owners);
        assertEquals(3, this.said.size(), "back in the band and out again: named anew");
    }

    private VillagerResidentView at(final double y) {
        return new VillagerResidentView(this.miner.resident(), this.miner.snapshot(), this.miner.world(),
            new Location(this.world.world(), 10.5D, y, 0.5D), this.miner.phase(), false, this.miner.villageKey(), this.miner.villageCenter());
    }
}
