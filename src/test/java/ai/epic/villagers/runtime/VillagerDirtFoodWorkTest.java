package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.economy.VillagerStorageCaps;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDirtFoodWork}: a village waits on dirt only while it has a plot to till and its chests,
 * all read, hold none; there a starving miner may dig, said once, and anywhere else a starving miner keeps to stair
 * repair (Sandwall, 2026-11-14). A starving resident may dig its village's open pit only where an unbuilt plot waits on
 * what the pit yields: dirt for soil, or a plain block for a frame.
 */
final class VillagerDirtFoodWorkTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView miner = VillagerResidentViews.view(
        this.world, 10, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView mason = VillagerResidentViews.view(
        this.world, 12, "mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final Map<ItemKey, Integer> chest = new HashMap<>();
    private boolean plotToTill = true;
    private final List<String> said = new ArrayList<>();

    private VillagerDirtFoodWork work() {
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D));
        catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 1, 64, 0)), 0L);
        final VillagerStorehouseStock stock = new VillagerStorehouseStock(catalog, new VillagerStorehouse.ContentsReader() {
            @Override
            public Map<ItemKey, Integer> contents(final org.bukkit.World chestWorld, final int x, final int y, final int z) {
                return Map.copyOf(VillagerDirtFoodWorkTest.this.chest);
            }

            @Override
            public boolean loaded(final org.bukkit.World chestWorld, final int x, final int y, final int z) {
                return true;
            }
        }, VillagerStorageCaps.DEFAULTS, Logger.getLogger("test"));
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                VillagerDirtFoodWorkTest.this.said.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner, this.mason);
        return new VillagerDirtFoodWork(key -> this.plotToTill, stock, () -> capture, () -> 0L, logger);
    }

    @Test
    void aStarvingMinerDigsWhereThePlotsWaitOnDirtAndKeepsToRepairElsewhere() {
        final VillagerDirtFoodWork work = this.work();
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner, this.mason);
        final Set<ActorId> starving = Set.of(this.miner.actorId(), this.mason.actorId());
        assertTrue(work.waitsOnDirt("village-a"));
        assertEquals(Set.of(this.mason.actorId()), work.minersBarredFromDigging(starving, capture), "the miner digs; the mason does not");
        work.minersBarredFromDigging(starving, capture);
        assertEquals(1, this.said.stream().filter(line -> line.contains("starves but digs")).count(), "said once: " + this.said);
        assertFalse(work.waitsOnDirt("village-b"), "an unknown village waits on nothing");
    }

    @Test
    void aVillageWithDirtOrNoPlotToTillWaitsOnNothing() {
        this.chest.put(new ItemKey("minecraft:dirt"), 3);
        final VillagerDirtFoodWork held = this.work();
        assertFalse(held.waitsOnDirt("village-a"), "its chests hold dirt");
        assertEquals(Set.of(this.miner.actorId()), held.minersBarredFromDigging(Set.of(this.miner.actorId()),
            VillagerResidentViews.capture(1L, this.miner)));
        this.chest.clear();
        this.plotToTill = false;
        assertFalse(this.work().waitsOnDirt("village-a"), "no plot to till");
    }

    @Test
    void aStarvingResidentDigsThePitOnlyForWhatAPlotWaitsOn() {
        final VillagerDirtFoodWork work = this.work();
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner, this.mason);
        final Set<ActorId> starving = Set.of(this.mason.actorId());
        final Map<String, List<ai.epic.villagers.mining.VillagerDirtPitStore.Pit>> sandPit = Map.of("village-a", List.of(
            new ai.epic.villagers.mining.VillagerDirtPitStore.Pit(1, this.world.worldId(), 40, 0, 64, 0, 0, false, "minecraft:sand")));
        assertEquals(starving, work.pitDiggersBarred(starving, capture, sandPit, key -> false), "sand, and no frame waited on");
        assertEquals(Set.of(), work.pitDiggersBarred(starving, capture, sandPit, key -> true), "sand for the plot's frame");
        assertEquals(1, this.said.stream().filter(line -> line.contains("may dig its village's pit")).count(), this.said.toString());
        final Map<String, List<ai.epic.villagers.mining.VillagerDirtPitStore.Pit>> dirtPit = Map.of("village-a", List.of(
            new ai.epic.villagers.mining.VillagerDirtPitStore.Pit(1, this.world.worldId(), 40, 0, 64, 0, 0, false, "minecraft:grass_block")));
        assertEquals(Set.of(), work.pitDiggersBarred(starving, capture, dirtPit, key -> false), "dirt while the plots wait on dirt");
        this.chest.put(new ItemKey("minecraft:dirt"), 5);
        assertEquals(starving, this.work().pitDiggersBarred(starving, capture, dirtPit, key -> false), "not once the chests hold dirt");
        assertEquals(starving, work.pitDiggersBarred(starving, capture, Map.of(), key -> true), "no open pit, nothing to dig");
    }
}
