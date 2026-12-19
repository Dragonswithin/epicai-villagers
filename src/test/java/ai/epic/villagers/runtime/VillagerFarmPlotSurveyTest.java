package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import java.util.List;
import java.util.Optional;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerFarmPlotSurvey}: farmland around composters, a field found from the
 * surface with no composter beside it, trampled soil inside a field, and cell states.
 */
final class VillagerFarmPlotSurveyTest {
    @Test
    void findsFarmlandAroundTheComposterNearestTheCenterFirst() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.set(1, 63, 1, Material.FARMLAND);
        world.set(5, 64, 1, Material.FARMLAND);
        world.set(1, 60, 1, Material.FARMLAND);
        world.set(30, 63, 1, Material.FARMLAND);
        final VillagerFarmPlotSurvey survey = new VillagerFarmPlotSurvey(
            (w, center, radius) -> List.of(world.location(2.0D, 64.0D, 2.0D)),
            (w, cell) -> new VillagerFarmPlotSurvey.FieldState(true, true, Optional.empty(), false)
        );

        final List<VillagerFarmCell> cells = survey.observe(world.world(), world.location(8.0D, 64.0D, 0.0D));

        assertEquals(List.of(
            new VillagerFarmCell(world.worldId(), 5, 64, 1),
            new VillagerFarmCell(world.worldId(), 1, 63, 1)
        ), cells);
        assertTrue(survey.read(world.world(), cells.getFirst()).plantable());
        assertFalse(survey.read(world.world(), cells.getFirst()).harvestable());
        assertTrue(survey.observe(null, world.location(0.0D, 64.0D, 0.0D)).isEmpty());
    }

    @Test
    void findsAFieldWithNoComposterBesideItFromTheSurface() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerFarmPlotSurvey survey = new VillagerFarmPlotSurvey(
            (w, center, radius) -> List.of(),
            (w, cell) -> new VillagerFarmPlotSurvey.FieldState(true, true, Optional.empty(), false),
            (w, center, radius) -> List.of(world.location(30.0D, 63.0D, 1.0D))
        );
        assertEquals(List.of(new VillagerFarmCell(world.worldId(), 30, 63, 1)),
            survey.observe(world.world(), world.location(8.0D, 64.0D, 0.0D)));
    }

    @Test
    void keepsTrampledSoilInsideAFieldAndReadsItAsTillable() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.set(0, 63, 3, Material.FARMLAND);
        world.set(2, 63, 3, Material.FARMLAND);
        world.set(1, 63, 3, Material.DIRT);
        world.set(5, 63, 6, Material.FARMLAND);
        world.set(5, 63, 5, Material.DIRT);
        world.set(0, 63, 7, Material.FARMLAND);
        world.set(2, 63, 7, Material.FARMLAND);
        world.set(1, 63, 7, Material.DIRT);
        world.set(1, 64, 7, Material.STONE);
        final VillagerFarmPlotSurvey survey = new VillagerFarmPlotSurvey(
            (w, center, radius) -> List.of(world.location(2.0D, 64.0D, 2.0D)), VillagerFarmPlotSurvey::readCell
        );

        final List<VillagerFarmCell> cells = survey.observe(world.world(), world.location(8.0D, 64.0D, 0.0D));

        final VillagerFarmCell hole = new VillagerFarmCell(world.worldId(), 1, 63, 3);
        assertTrue(cells.contains(hole));
        assertFalse(cells.contains(new VillagerFarmCell(world.worldId(), 5, 63, 5)));
        assertFalse(cells.contains(new VillagerFarmCell(world.worldId(), 1, 63, 7)));
        assertEquals(6, cells.size());
        final VillagerFarmPlotSurvey.FieldState state = survey.read(world.world(), hole);
        assertTrue(state.tillable());
        assertFalse(state.plantable());
        assertFalse(survey.read(world.world(), new VillagerFarmCell(world.worldId(), 1, 63, 7)).tillable());
    }
}
