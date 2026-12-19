package ai.epic.villagers.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerPlanDoors}: either broken half finds both halves as the plan records them, whether the
 * door was recorded open or shut; a door of another wood or hinge, a half the plan does not record, a block that is no
 * door and a door in a piece no longer tracked find nothing.
 */
final class VillagerPlanDoorsTest {
    private static final String LOWER = "minecraft:oak_door[facing=east,half=lower,hinge=left,open=true,powered=false]";
    private static final String UPPER = "minecraft:oak_door[facing=east,half=upper,hinge=left,open=true,powered=false]";
    private static final String SHUT_UPPER = "minecraft:oak_door[facing=east,half=upper,hinge=left,open=false,powered=false]";
    private static final String SHUT_LOWER = "minecraft:oak_door[facing=east,half=lower,hinge=left,open=false,powered=false]";

    /** A piece one block wide and deep at 5,64,-2, three high: the door's halves and a plank over them. */
    private static VillagerVillagePlan plan(final boolean tracked, final String... column) {
        final List<String> palette = java.util.Arrays.stream(column).filter(java.util.Objects::nonNull).distinct().toList();
        final int[] cells = java.util.Arrays.stream(column).mapToInt(block -> block == null ? -1 : palette.indexOf(block)).toArray();
        return new VillagerVillagePlan("village-a", UUID.randomUUID(), List.of(
            new VillagerVillagePlan.Piece(5, 64, -2, 5, 66, -2, palette, cells, tracked, tracked ? "" : "a player sleeps in its bed")));
    }

    @Test
    void eitherBrokenHalfFindsTheDoorAsThePlanRecordsIt() {
        final VillagerVillagePlan plan = plan(true, LOWER, UPPER, "minecraft:oak_planks");
        final Optional<VillagerPlanDoors.Door> door = Optional.of(new VillagerPlanDoors.Door(5, 64, -2, LOWER, UPPER));
        assertEquals(door, VillagerPlanDoors.recorded(plan, 5, 65, -2, SHUT_UPPER), "recorded open, broken shut, upper half named");
        assertEquals(door, VillagerPlanDoors.recorded(plan, 5, 64, -2, SHUT_LOWER), "lower half named");
        assertEquals(door, VillagerPlanDoors.recorded(plan, 5, 64, -2, LOWER));
    }

    @Test
    void anotherDoorAHalfDoorNoDoorAndAnUntrackedPieceFindNothing() {
        final VillagerVillagePlan plan = plan(true, LOWER, UPPER, "minecraft:oak_planks");
        assertTrue(VillagerPlanDoors.recorded(plan, 5, 65, -2, SHUT_UPPER.replace("oak_door", "spruce_door")).isEmpty(), "another wood");
        assertTrue(VillagerPlanDoors.recorded(plan, 5, 65, -2, SHUT_UPPER.replace("hinge=left", "hinge=right")).isEmpty(), "hung the other way");
        assertTrue(VillagerPlanDoors.recorded(plan, 5, 65, -2, SHUT_UPPER.replace("facing=east", "facing=north")).isEmpty(), "turned");
        assertTrue(VillagerPlanDoors.recorded(plan, 5, 66, -2, SHUT_UPPER).isEmpty(), "a door one block up is not the recorded one");
        assertTrue(VillagerPlanDoors.recorded(plan, 9, 65, -2, SHUT_UPPER).isEmpty(), "outside every piece");
        assertTrue(VillagerPlanDoors.recorded(plan, 5, 66, -2, "minecraft:oak_planks").isEmpty(), "no door");
        assertTrue(VillagerPlanDoors.recorded(plan, 5, 65, -2, "minecraft:oak_trapdoor[facing=east,half=top,open=false,powered=false,waterlogged=false]")
            .isEmpty(), "a trapdoor is no door half");
        assertTrue(VillagerPlanDoors.recorded(plan(true, LOWER, null, "minecraft:oak_planks"), 5, 64, -2, SHUT_LOWER).isEmpty(),
            "only one half recorded");
        assertTrue(VillagerPlanDoors.recorded(plan(false, LOWER, UPPER, "minecraft:oak_planks"), 5, 65, -2, SHUT_UPPER).isEmpty(),
            "a piece the village no longer keeps up");
    }
}
