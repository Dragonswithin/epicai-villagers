package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

/** Checks physical hay placement and which pile tops can be collected. */
final class VillagerHayStacksTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(world,0,"baker",
        VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);

    @Test
    void stacksAboveAnExistingBaleAtNineteenAndStopsAtTwenty() {
        for (int x=-9;x<=9;x++) world.set(x,64,0,Material.HAY_BLOCK);
        var target=VillagerHayStacks.placement(baker,(x,z) -> false).orElseThrow();
        assertEquals(65.0,target.y());
        world.set(10,64,0,Material.HAY_BLOCK);

        assertTrue(VillagerHayStacks.placement(baker,(x,z) -> false).isEmpty());
    }

    @Test
    void gathersUnderLeavesOnlyWhenTheTopBaleHasAirAboveIt() {
        world.motionBlockingHeights(66, 64);
        world.set(8, 64, 0, Material.HAY_BLOCK);
        world.set(8, 66, 0, Material.OAK_LEAVES);
        var plants = VillagerHayStacks.plants();
        var blocks = java.util.Set.of("minecraft:hay_block");
        var spots = plants.find(world.world(), baker.villageCenter(), 1, blocks);
        assertEquals(1, spots.size());
        assertEquals(64, spots.getFirst().y());

        world.set(8, 65, 0, Material.OAK_LEAVES);
        assertTrue(plants.find(world.world(), baker.villageCenter(), 1, blocks).isEmpty());
    }

    @Test
    void unavailableChunksAndProtectedColumnsDoNotAdmitPlacement() {
        world.set(0,64,1,Material.HAY_BLOCK);
        assertTrue(VillagerHayStacks.placement(baker,(x,z) -> true).isEmpty());
        world.unloadedChunks.add("0,0");
        assertTrue(VillagerHayStacks.placement(baker,(x,z) -> false).isEmpty());
    }
}
