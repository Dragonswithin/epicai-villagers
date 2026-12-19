package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.villagers.VillagerWorldFixture;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDoorwaySurvey}: deep snow, a snow block, leaves and a plant in a
 * door's corridor are blockers while one snow layer is not, and the corridor stops at a wall; a
 * natural trunk in the way is cut whole, top log first, while a log on stone or beside another log
 * (a building's) is left; a home door is the surveyed building's door nearest the bed, else the
 * nearest wooden door, its outside the side away from the bed; and an unloaded cell ends the
 * corridor.
 */
final class VillagerDoorwaySurveyTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Map<String, VillagerDoorwaySurvey.Cell> cells = new HashMap<>();
    private final VillagerDoorwaySurvey survey = new VillagerDoorwaySurvey(
        (blockWorld, x, y, z) -> this.cells.getOrDefault(x + "," + y + "," + z, open())
    );
    private final VillagerDoorwaySurvey.Doorway door = new VillagerDoorwaySurvey.Doorway(10, 64, 3, 0, 1);

    @Test
    void snowLeavesAndPlantsInTheCorridorBlockButOneSnowLayerDoesNot() {
        put(10, 64, 4, VillagerDoorwaySurvey.CellKind.SNOW, "minecraft:snow", 1);
        put(10, 65, 4, VillagerDoorwaySurvey.CellKind.LEAVES, "minecraft:spruce_leaves", 0);
        put(10, 64, 5, VillagerDoorwaySurvey.CellKind.SNOW, "minecraft:snow_block", 8);
        put(10, 65, 5, VillagerDoorwaySurvey.CellKind.PLANT, "minecraft:sweet_berry_bush", 0);
        put(10, 64, 6, VillagerDoorwaySurvey.CellKind.SNOW, "minecraft:snow_block", 8);

        assertEquals(List.of("10,65,4", "10,64,5", "10,65,5"), cells(this.survey.blockers(this.world.world(), this.door)));

        put(10, 64, 4, VillagerDoorwaySurvey.CellKind.OTHER, "minecraft:cobblestone_wall", 0);
        assertTrue(this.survey.blockers(this.world.world(), this.door).isEmpty());
        put(10, 64, 4, VillagerDoorwaySurvey.CellKind.UNREAD, "", 0);
        assertTrue(this.survey.blockers(this.world.world(), this.door).isEmpty());
    }

    @Test
    void aNaturalTrunkInTheWayIsCutWholeTopFirstButABuildingsLogIsLeft() {
        put(10, 63, 4, VillagerDoorwaySurvey.CellKind.SOIL, "minecraft:dirt", 0);
        for (int y = 64; y <= 67; y++) {
            put(10, y, 4, VillagerDoorwaySurvey.CellKind.LOG, "minecraft:spruce_log", 0);
        }

        assertEquals(List.of("10,67,4", "10,66,4", "10,65,4", "10,64,4"), cells(this.survey.blockers(this.world.world(), this.door)));

        put(11, 66, 4, VillagerDoorwaySurvey.CellKind.LOG, "minecraft:spruce_log", 0);
        assertTrue(this.survey.blockers(this.world.world(), this.door).isEmpty());
        this.cells.remove("11,66,4");
        put(10, 63, 4, VillagerDoorwaySurvey.CellKind.OTHER, "minecraft:cobblestone", 0);
        assertTrue(this.survey.blockers(this.world.world(), this.door).isEmpty());
    }

    @Test
    void aHomeDoorIsTheSurveyedBuildingsDoorElseTheNearestWoodenDoorFacingAwayFromTheBed() {
        final SurveyedBuilding home = VillagerGatherBuildingsTest.building(0, 1, 12, 2.0D, true, true);
        final VillagerDoorwaySurvey.Doorway surveyed = VillagerDoorwaySurvey.Doorway.of(home.doorways().getFirst());
        final int bedX = (int) Math.floor(home.minimum().x()) + 1;
        final int bedY = (int) Math.floor(home.minimum().y()) + 1;
        final int bedZ = (int) Math.floor(home.minimum().z()) + 1;

        assertEquals(Optional.of(surveyed), this.survey.homeDoorway(this.world.world(), bedX, bedY, bedZ, List.of(home)));

        this.cells.put("10,64,3", new VillagerDoorwaySurvey.Cell(
            VillagerDoorwaySurvey.CellKind.DOOR, "minecraft:spruce_door", 0, Optional.of(VillagerDoorwaySurvey.Axis.Z)
        ));
        this.cells.put("10,64,-7", new VillagerDoorwaySurvey.Cell(
            VillagerDoorwaySurvey.CellKind.DOOR, "minecraft:spruce_door", 0, Optional.of(VillagerDoorwaySurvey.Axis.Z)
        ));
        assertEquals(Optional.of(this.door), this.survey.homeDoorway(this.world.world(), 10, 64, 0, List.of()));
        assertEquals(new VillagerDoorwaySurvey.Doorway(10, 64, -7, 0, -1),
            VillagerDoorwaySurvey.outward(10, 64, -7, VillagerDoorwaySurvey.Axis.Z, 10, 0));
    }

    private void put(final int x, final int y, final int z, final VillagerDoorwaySurvey.CellKind kind, final String key, final int layers) {
        this.cells.put(x + "," + y + "," + z, new VillagerDoorwaySurvey.Cell(kind, key, layers, Optional.empty()));
    }

    private static VillagerDoorwaySurvey.Cell open() {
        return new VillagerDoorwaySurvey.Cell(VillagerDoorwaySurvey.CellKind.OPEN, "minecraft:air", 0, Optional.empty());
    }

    private static List<String> cells(final List<VillagerDoorwaySurvey.Blocker> blockers) {
        return blockers.stream().map(blocker -> blocker.x() + "," + blocker.y() + "," + blocker.z()).toList();
    }
}
