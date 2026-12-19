package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.villagers.VillagerWorldFixture;
import java.util.List;
import java.util.Map;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGuardGoals} and the patrol's choice of where its points come from
 * ({@link VillagerGuardPatrolCoordinator#candidates}): goals are listed with their ground, nearest a
 * named point first with their distance; doubtful ground is counted; and a village patrols its
 * streets when it has any, otherwise its features.
 */
final class VillagerGuardGoalsTest {
    @Test
    void listsGoalsWithTheirGroundAndNearestANamedPointFirst() {
        final List<VillagerGuardGoals.Goal> goals = List.of(
            new VillagerGuardGoals.Goal("patrol street point", 10, 64, 0, "ok"),
            new VillagerGuardGoals.Goal("patrol street point", 3, 64, 4, "water below"),
            new VillagerGuardGoals.Goal("raid door stance", 0, 64, 20, "unloaded")
        );
        assertEquals(List.of(
            " goal patrol street point 10,64,0",
            " goal patrol street point 3,64,4 [water below]",
            " goal raid door stance 0,64,20 [unloaded]"
        ), VillagerGuardGoals.lines(goals, null));
        assertEquals(List.of(
            " goal patrol street point 3,64,4 [water below] 5.0 blocks from 0,64,0",
            " goal patrol street point 10,64,0 10.0 blocks from 0,64,0",
            " goal raid door stance 0,64,20 [unloaded] 20.0 blocks from 0,64,0"
        ), VillagerGuardGoals.lines(goals, new int[] {0, 64, 0}));
        assertEquals(1L, VillagerGuardGoals.doubtful(goals), "unloaded ground is unknown, not doubtful");
    }

    @Test
    void aVillagePatrolsItsStreetsWhenItHasAnyOtherwiseItsFeatures() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final Location street = world.location(4.5D, 64.0D, 0.5D);
        final Location well = world.location(8.5D, 64.0D, 0.5D);
        assertEquals(List.of(Map.entry("patrol street point", street)),
            VillagerGuardPatrolCoordinator.candidates(List.of(street), List.of(well)));
        assertEquals(List.of(Map.entry("patrol feature", well)),
            VillagerGuardPatrolCoordinator.candidates(List.of(), List.of(well)));
        assertEquals(List.of(), VillagerGuardPatrolCoordinator.candidates(List.of(), List.of()));
    }
}
