package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDoorwayClearing}: while Core's block breaking is on, the awake
 * off-duty civilian nearest a blocked home door clears it one break at a time with Core's
 * approach, a block that no longer blocks is skipped and the door counts as cleared; nothing starts
 * while the gate is off, in an alarmed village, or with only guards awake, and why no resident is
 * free is counted; and a failed break ends
 * the job and leaves that door alone until its retry.
 */
final class VillagerDoorwayClearingTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Map<String, VillagerDoorwaySurvey.Cell> cells = new HashMap<>();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView guard = VillagerResidentViews.view(
        this.world, 12, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
    );
    private final VillagerDoorwayClearing clearing = new VillagerDoorwayClearing(
        this.core.worldActions, this.core.capabilities, this.core.workOutcomes(),
        new VillagerGatherBuildings(this.core.survey, Logger.getLogger("test")),
        new VillagerDoorwaySurvey((blockWorld, x, y, z) -> this.cells.getOrDefault(x + "," + y + "," + z,
            new VillagerDoorwaySurvey.Cell(VillagerDoorwaySurvey.CellKind.OPEN, "minecraft:air", 0, Optional.empty()))),
        () -> Instant.EPOCH, Logger.getLogger("test")
    );

    VillagerDoorwayClearingTest() {
        this.cells.put("10,64,3", new VillagerDoorwaySurvey.Cell(
            VillagerDoorwaySurvey.CellKind.DOOR, "minecraft:spruce_door", 0, Optional.of(VillagerDoorwaySurvey.Axis.Z)
        ));
        snow(10, 64, 4);
        snow(10, 65, 4);
    }

    @Test
    void oneVillageDoorListReadsOverlappingHomesOnceAndKeepsTheOriginalNearestDoorOrder() {
        var near = VillagerResidentViews.view(world,-10,"baker",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        var next = VillagerResidentViews.view(world,-8,"guard",VillagerScheduleKind.DAY_GUARD,VillagerDailyPhase.ACTIVE,true);
        var capture = VillagerResidentViews.capture(70L, near, next);
        var observed = new HashMap<String,Integer>();
        var doors = new java.util.HashSet<String>();
        var empty = new VillagerDoorwaySurvey.Cell(VillagerDoorwaySurvey.CellKind.UNREAD,"",0,Optional.empty());
        var bottom = new VillagerDoorwaySurvey.Cell(VillagerDoorwaySurvey.CellKind.DOOR,"minecraft:oak_door",0,
            Optional.of(VillagerDoorwaySurvey.Axis.X));
        var survey = new VillagerDoorwaySurvey((w,x,y,z) -> {
            var at = x + "/" + y + "/" + z;
            observed.merge(at,1,Integer::sum);
            return doors.contains(at) ? bottom : empty;
        });
        var work = new VillagerDoorwayClearing(core.worldActions,core.capabilities,core.workOutcomes(),
            new VillagerGatherBuildings(core.survey, Logger.getLogger("test")), survey, () -> Instant.EPOCH,Logger.getLogger("test"));
        assertTrue(work.doorways("village-a",capture).isEmpty());
        assertEquals(19*17*7, observed.size());
        assertEquals(19*17*7, observed.values().stream().mapToInt(Integer::intValue).sum(),
            "each physical coordinate in the two overlapping fallback volumes is queried once");

        doors.addAll(List.of("-11/62/0","-11/65/0","-9/63/0","-7/65/0"));
        observed.clear();
        assertEquals(List.of(new VillagerDoorwaySurvey.Doorway(-11,62,0,-1,0),
            new VillagerDoorwaySurvey.Doorway(-9,63,0,-1,0)),work.doorways("village-a",capture));
        assertEquals(19,observed.size(),"the two closest proven columns settle both homes");
        assertTrue(observed.values().stream().allMatch(n -> n==1));
        doors.clear();
        assertTrue(work.doorways("village-a",capture).isEmpty(),"absent or changed doors are read again on the next decision");
    }

    @Test
    void anAwakeCivilianClearsABlockedHomeDoorOneBreakAtATime() {
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker, this.guard);

        assertTrue(this.clearing.tick(1L, capture, Set.of(), Set.of()).isEmpty());
        openGate();
        assertTrue(this.clearing.tick(2L, capture, Set.of(), Set.of()).isEmpty());
        assertEquals(Set.of(this.baker.actorId()),
            this.clearing.tick(2L + VillagerDoorwayClearing.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of()));

        final long start = 3L + VillagerDoorwayClearing.CHECK_PERIOD_TICKS;
        this.clearing.tick(start, capture, Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(this.baker.actorId(), this.core.worldActions.last().actorId());
        assertTrue(this.core.worldActions.last().approach());
        assertEquals("minecraft:snow_block", this.core.worldActions.last().expectedBlockKey());
        this.cells.remove("10,64,4");
        this.core.worldActions.complete();
        this.cells.remove("10,65,4");
        this.clearing.tick(start + 1L, capture, Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        assertTrue(this.clearing.activeActorIds().isEmpty());
    }

    @Test
    void nothingStartsInAnAlarmedVillageOrWithOnlyGuardsAwake() {
        openGate();

        assertTrue(this.clearing.tick(1L, VillagerResidentViews.capture(1L, this.baker), Set.of("village-a"), Set.of()).isEmpty());
        assertTrue(this.clearing.tick(2L, VillagerResidentViews.capture(2L, this.guard), Set.of(), Set.of()).isEmpty());
        assertTrue(this.clearing.tick(3L + VillagerDoorwayClearing.CHECK_PERIOD_TICKS,
            VillagerResidentViews.capture(3L, this.baker), Set.of(), Set.of(this.baker.actorId())).isEmpty());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals("0 asleep, 1 guards, 1 busy, 0 unplaced", VillagerDoorwayClearing.candidates(
            "village-a", VillagerResidentViews.capture(4L, this.baker, this.guard), Set.of(this.baker.actorId())));
    }

    @Test
    void aFailedBreakEndsTheJobAndLeavesThatDoorUntilItsRetry() {
        openGate();
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker);
        this.clearing.tick(1L, capture, Set.of(), Set.of());
        this.clearing.tick(2L, capture, Set.of(), Set.of());
        this.core.worldActions.fail("approach_failed");
        this.clearing.tick(3L, capture, Set.of(), Set.of());
        assertTrue(this.clearing.activeActorIds().isEmpty());

        final long checked = 3L + VillagerDoorwayClearing.CHECK_PERIOD_TICKS;
        assertTrue(this.clearing.tick(checked, capture, Set.of(), Set.of()).isEmpty());
        assertEquals(Set.of(this.baker.actorId()),
            this.clearing.tick(3L + VillagerDoorwayClearing.RETRY_TICKS + VillagerDoorwayClearing.CHECK_PERIOD_TICKS,
                capture, Set.of(), Set.of()));
        assertEquals("snow 2", VillagerDoorwayClearing.summary(List.of(
            new VillagerDoorwaySurvey.Blocker(0, 0, 0, VillagerDoorwaySurvey.CellKind.SNOW, "minecraft:snow_block"),
            new VillagerDoorwaySurvey.Blocker(0, 1, 0, VillagerDoorwaySurvey.CellKind.SNOW, "minecraft:snow_block")
        )));
    }

    private void openGate() {
        this.core.capabilities.platform.add(ActorCapability.BLOCK_BREAKING);
        this.core.capabilities.available.add(ActorCapability.BLOCK_BREAKING);
        this.core.actors.register(this.baker.snapshot());
        this.core.actors.register(this.guard.snapshot());
    }

    private void snow(final int x, final int y, final int z) {
        this.cells.put(x + "," + y + "," + z, new VillagerDoorwaySurvey.Cell(
            VillagerDoorwaySurvey.CellKind.SNOW, "minecraft:snow_block", 8, Optional.empty()
        ));
    }
}
