package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.BlockActivityState;
import ai.epic.core.api.world.BlockChangeActor;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.BlockHistoryFact;
import ai.epic.core.api.world.BlockRemoval;
import ai.epic.core.api.world.PlayerBlockActivity;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.villagers.FakeSurvey;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Exercises {@link VillagerHouseGaps} by the maintainer's rule of 2026-12-01, "Upgrade only if house is closed": an open house has
 * every gone recorded block claimed whoever removed it; a closed house has what a creeper or the world removed claimed,
 * and what a player took claimed only when no player has built there. The plan owner is a fake that lists one house,
 * a bed at 2,64,2 with its door at 2,64,0 and 2,65,0 and a wall block at 3,64,0 gone; Core is {@link FakeSurvey}, and
 * the closed room is {@link VillagerGatherBuildingsTest#building}'s, x 0..5, y 63..69, z 0..5.
 */
final class VillagerHouseGapsTest {
    private static final VillagerVillagePlans.Missing BED = new VillagerVillagePlans.Missing(2, 64, 2,
        "minecraft:red_bed[facing=north,occupied=false,part=head]");
    private static final VillagerVillagePlans.Missing DOOR = new VillagerVillagePlans.Missing(2, 64, 0,
        "minecraft:oak_door[facing=south,half=lower,hinge=right,open=false,powered=false]");
    private static final VillagerVillagePlans.Missing DOOR_TOP = new VillagerVillagePlans.Missing(2, 65, 0,
        "minecraft:oak_door[facing=south,half=upper,hinge=right,open=false,powered=false]");
    private static final VillagerVillagePlans.Missing WALL = new VillagerVillagePlans.Missing(3, 64, 0, "minecraft:cobblestone");

    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView resident = VillagerResidentViews.view(this.world, 10, "farmer", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);
    private final FakeSurvey core = new FakeSurvey();
    private final List<List<VillagerVillagePlans.Missing>> claims = new ArrayList<>();
    private List<SurveyedBuilding> buildings = List.of(VillagerGatherBuildingsTest.building(40, 1, 4, 0, true, true));

    private VillagerHouseGaps gaps() {
        final VillagerHouseGaps.Plans plans = new VillagerHouseGaps.Plans() {
            @Override
            public List<VillagerVillagePlans.HouseGaps> houses(final VillagerResidentCapture.Village village) {
                return List.of(new VillagerVillagePlans.HouseGaps(0, 63, 0, 5, 69, 5, BED, List.of(DOOR, DOOR_TOP, WALL)));
            }

            @Override
            public void claim(final String villageKey, final List<VillagerVillagePlans.Missing> cells) {
                VillagerHouseGapsTest.this.claims.add(cells);
            }
        };
        return new VillagerHouseGaps(this.core, plans, key -> this.buildings, Logger.getLogger("test"));
    }

    private void removedBy(final Map<BlockCoordinate, BlockRemoval> removals) {
        this.core.history = cell -> new BlockHistoryFact(cell, Optional.ofNullable(removals.get(cell)), false);
    }

    private static BlockRemoval creeper() {
        return new BlockRemoval(BlockChangeActor.ENTITY, Optional.of("minecraft:creeper"), "minecraft:oak_door", Instant.EPOCH);
    }

    private static BlockRemoval player() {
        return new BlockRemoval(BlockChangeActor.PLAYER, Optional.empty(), "minecraft:cobblestone", Instant.EPOCH);
    }

    private void run(final VillagerHouseGaps gaps) {
        for (long tick = 1; tick < 10; tick++) {
            gaps.tick(tick, VillagerResidentViews.capture(tick, this.resident));
        }
    }

    @Test
    void anOpenHouseHasEveryGoneBlockClaimedWhoeverRemovedIt() {
        // Live 2026-12-01 on the test server: a creeper opened a Wallbrook house on 2026-11-16 and zombies walked in after.
        removedBy(Map.of(new BlockCoordinate(2, 64, 0), creeper(), new BlockCoordinate(2, 65, 0), creeper(),
            new BlockCoordinate(3, 64, 0), player()));
        this.run(this.gaps());
        assertEquals(List.of(List.of(DOOR, DOOR_TOP, WALL)), this.claims, "the bed lies in no closed room");
        assertTrue(this.core.activityRequests.isEmpty(), "an open house is mended whoever took its blocks");
    }

    @Test
    void anOpenHouseIsMendedWhenTheBlockLogGivesNoAnswerAClosedOneIsNot() {
        // Live 2026-12-01 on the test server: Core failed the read of Wallbrook's open house (block_log_failed).
        this.core.historyFails = true;
        this.run(this.gaps());
        assertEquals(List.of(List.of(DOOR, DOOR_TOP, WALL)), this.claims);
        this.claims.clear();
        this.buildings = List.of(VillagerGatherBuildingsTest.building(0, 1, 4, 0, true, true));
        this.run(this.gaps());
        assertTrue(this.claims.isEmpty(), "a closed house is judged only on what the log says");
    }

    @Test
    void aClosedHouseHasABlastsBlocksClaimedAndAPlayersOnlyWhenNoPlayerBuiltThere() {
        this.buildings = List.of(VillagerGatherBuildingsTest.building(0, 1, 4, 0, true, true));
        removedBy(Map.of(new BlockCoordinate(2, 64, 0), creeper(), new BlockCoordinate(2, 65, 0), creeper(),
            new BlockCoordinate(3, 64, 0), player()));
        this.core.activityPlayers = List.of(new PlayerBlockActivity("Sam", 40, 12, List.of("minecraft:oak_planks"), 2, 64, 2,
            Instant.EPOCH, Instant.EPOCH, Optional.empty()));
        this.run(this.gaps());
        assertEquals(List.of(List.of(DOOR, DOOR_TOP)), this.claims, "the creeper's door, not the wall a player took and built past");
        assertEquals(1, this.core.activityRequests.size());

        this.claims.clear();
        this.core.activityRequests.clear();
        this.core.activityPlayers = List.of(new PlayerBlockActivity("Sam", 0, 1, List.of("minecraft:cobblestone"), 3, 64, 0,
            Instant.EPOCH, Instant.EPOCH, Optional.empty()));
        this.run(this.gaps());
        assertEquals(List.of(List.of(DOOR, DOOR_TOP), List.of(WALL)), this.claims, "a player who only took the wall built nothing");
    }

    @Test
    void aHouseWhoseGapsAreNeverClaimedDoesNotKeepTheNextHouseWaiting() {
        // Live 2026-12-01 on the test server: Wallbrook's open house waited behind one read again and again.
        final VillagerVillagePlans.Missing otherBed = new VillagerVillagePlans.Missing(30, 64, 2, BED.blockData());
        final VillagerVillagePlans.Missing otherWall = new VillagerVillagePlans.Missing(31, 64, 0, "minecraft:cobblestone");
        final VillagerHouseGaps.Plans plans = new VillagerHouseGaps.Plans() {
            @Override
            public List<VillagerVillagePlans.HouseGaps> houses(final VillagerResidentCapture.Village village) {
                return List.of(new VillagerVillagePlans.HouseGaps(0, 63, 0, 5, 69, 5, BED, List.of(WALL)),
                    new VillagerVillagePlans.HouseGaps(28, 63, 0, 33, 69, 5, otherBed, List.of(otherWall)));
            }

            @Override
            public void claim(final String villageKey, final List<VillagerVillagePlans.Missing> cells) {
                // The plan refuses them: nothing is claimed, and the first house still lists its gap.
            }
        };
        final VillagerHouseGaps gaps = new VillagerHouseGaps(this.core, plans, key -> this.buildings, Logger.getLogger("test"));
        this.run(gaps);
        for (long tick = VillagerHouseGaps.NEXT_HOUSE_TICKS; tick < VillagerHouseGaps.NEXT_HOUSE_TICKS + 5; tick++) {
            gaps.tick(tick, VillagerResidentViews.capture(tick, this.resident));
        }
        assertEquals(2, this.core.historyRequests.size());
        assertEquals(new BlockCoordinate(31, 64, 0), this.core.historyRequests.get(1).cells().getFirst(), "the next house's turn");
    }

    @Test
    void nothingIsJudgedBeforeCoresBuildingSurveyAndALookWaitsAGameDay() {
        this.buildings = List.of();
        final VillagerHouseGaps gaps = this.gaps();
        this.run(gaps);
        assertTrue(this.core.historyRequests.isEmpty(), "before a survey every house would read open");
        this.buildings = List.of(VillagerGatherBuildingsTest.building(40, 1, 4, 0, true, true));
        this.run(gaps);
        assertEquals(1, this.core.historyRequests.size());
        this.run(gaps);
        assertEquals(1, this.core.historyRequests.size(), "not at once");
        for (long tick = VillagerHouseGaps.NEXT_HOUSE_TICKS; tick < VillagerHouseGaps.NEXT_HOUSE_TICKS + 5; tick++) {
            gaps.tick(tick, VillagerResidentViews.capture(tick, this.resident));
        }
        assertEquals(1, this.core.historyRequests.size(), "its one house, just read, waits its own game day");
        for (long tick = VillagerHouseGaps.LOOK_TICKS + 10; tick < VillagerHouseGaps.LOOK_TICKS + 15; tick++) {
            gaps.tick(tick, VillagerResidentViews.capture(tick, this.resident));
        }
        assertEquals(2, this.core.historyRequests.size(), "and is read again after it");
        assertEquals(BlockActivityState.COMPLETE, this.core.activityState);
    }
}
