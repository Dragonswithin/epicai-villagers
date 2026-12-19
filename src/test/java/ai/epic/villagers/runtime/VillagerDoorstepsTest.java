package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDoorsteps}: which cells a door's lost step takes ({@code plan}: none for ground level
 * with the sill or one under it, one block for ground two under, a stair of three for ground three under, the treads
 * before deeper ground further out, and none where the ground at the door is deeper or a cell to fill is not air), and
 * that the cells left read the same after each block is set; a resident without a block needs one, read from its
 * pockets when asked, and one that carries the blocks sets them at its own door through Core, one at a time, and is
 * done once the step reads back; nothing starts asleep, on duty, driven by another owner or in an alarmed village; a
 * failed placement leaves the door until its retry; and {@link VillagerDoorwayClearing} reports the step's worker and
 * need as its own.
 *
 * <p>The door stands at 10,64,3 with the baker's bed at 10,64,0, so the way out runs along +z: 10,*,4 and on.</p>
 */
final class VillagerDoorstepsTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    /** Each column's top solid block, by "x,z"; 63 elsewhere, level with the door's sill. */
    private final Map<String, Integer> tops = new HashMap<>();
    /** Exact cells that hold something else, by "x,y,z". */
    private final Map<String, String> cells = new HashMap<>();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerGatherBuildings buildings = new VillagerGatherBuildings(this.core.survey, Logger.getLogger("test"));
    private final VillagerDoorwaySurvey survey = new VillagerDoorwaySurvey((blockWorld, x, y, z) -> x == 10 && y == 64 && z == 3
        ? new VillagerDoorwaySurvey.Cell(VillagerDoorwaySurvey.CellKind.DOOR, "minecraft:spruce_door", 0, Optional.of(VillagerDoorwaySurvey.Axis.Z))
        : new VillagerDoorwaySurvey.Cell(VillagerDoorwaySurvey.CellKind.OPEN, "minecraft:air", 0, Optional.empty()));
    private final VillagerDoorsteps steps = new VillagerDoorsteps(
        this.core.worldActions, this.core.inventory, this.core.workOutcomes(), this.buildings, this.survey,
        new VillagerQuarrySites.Ground() {
            @Override
            public Optional<Integer> surface(final World blockWorld, final int x, final int z) {
                return Optional.of(VillagerDoorstepsTest.this.tops.getOrDefault(x + "," + z, 63));
            }

            @Override
            public Optional<String> key(final World blockWorld, final int x, final int y, final int z) {
                final String exact = VillagerDoorstepsTest.this.cells.get(x + "," + y + "," + z);
                return Optional.of(exact != null ? exact
                    : y <= VillagerDoorstepsTest.this.tops.getOrDefault(x + "," + z, 63) ? "minecraft:dirt" : "minecraft:air");
            }
        }, () -> Instant.EPOCH, Logger.getLogger("test"));
    private final VillagerDoorwaySurvey.Doorway door = new VillagerDoorwaySurvey.Doorway(10, 64, 3, 0, 1);

    @Test
    void theStairADoorTakesFollowsTheGroundInFrontOfIt() {
        assertTrue(this.steps.plan(this.world.world(), this.door).isEmpty(), "ground level with the sill");
        this.ground(62, 62, 62);
        assertTrue(this.steps.plan(this.world.world(), this.door).isEmpty(), "one under the sill is a step already");

        // Live 2026-11-29 on the test server: Stonefield's door at 724,78,550 over grass at 75, two under its sill.
        this.ground(61, 61, 61);
        assertEquals(List.of(List.of(10, 62, 4)), this.plan(), "ground two under: one block makes it one under");

        this.ground(60, 60, 60);
        assertEquals(List.of(List.of(10, 61, 4), List.of(10, 62, 4), List.of(10, 61, 5)), this.plan(),
            "ground three under: two at the door and one before them, nearest the door first and each column from its ground up");
        this.ground(60, 61, 61);
        assertEquals(List.of(List.of(10, 61, 4), List.of(10, 62, 4)), this.plan(), "the ground one out already meets the stair");

        assertEquals(VillagerDoorsteps.MAXIMUM_BLOCKS, 3, "which is the most one door takes");

        this.ground(59, 59, 59);
        assertTrue(this.plan().isEmpty(), "four under at the door is no doorstep's work");
        this.ground(60, 60, 59);
        assertEquals(3, this.plan().size(), "deeper ground further out ends the stair at the treads before it");
        this.ground(61, 61, 61);
        this.cells.put("10,62,4", "minecraft:short_grass");
        assertTrue(this.plan().isEmpty(), "a cell to fill that is not air is left");
        this.cells.put("10,62,4", "minecraft:water");
        assertTrue(this.plan().isEmpty(), "and so is water");
        this.cells.clear();
        this.cells.put("10,65,4", "minecraft:oak_leaves");
        assertTrue(this.plan().isEmpty(), "no room for a body over the tread");
    }

    @Test
    void theCellsLeftReadTheSameAfterEachBlockIsSet() {
        // Live 2026-11-29 on the test server: Gillian's door stood over ground two under its sill and three under one cell on. The
        // plan read two blocks, and after the first was set, none: the tread she had set was read as the stair's end.
        this.ground(61, 60, 60);
        assertEquals(List.of(List.of(10, 62, 4), List.of(10, 61, 5)), this.plan());
        this.ground(62, 60, 60);
        assertEquals(List.of(List.of(10, 61, 5)), this.plan(), "the set tread is on the stair's line: the stair goes on past it");
        this.ground(62, 61, 60);
        assertTrue(this.plan().isEmpty(), "both set: every cell lies on the line");

        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 2);
        this.ground(61, 60, 60);
        this.steps.tick(1L, VillagerResidentViews.capture(1L, this.baker), Set.of(), Set.of());
        assertEquals(4.5D, this.core.worldActions.last().target().z(), "the tread at the door first");
        this.core.worldActions.complete();
        this.ground(62, 60, 60);
        this.steps.tick(2L, VillagerResidentViews.capture(2L, this.baker), Set.of(), Set.of());
        assertEquals(List.of(2, 5.5D, 61.0D), List.of(this.core.worldActions.submissions.size(),
            this.core.worldActions.last().target().z(), this.core.worldActions.last().target().y()), "then the one before it");
        this.core.worldActions.complete();
        this.ground(62, 61, 60);
        this.steps.tick(3L, VillagerResidentViews.capture(3L, this.baker), Set.of(), Set.of());
        assertTrue(this.steps.activeActorIds().isEmpty(), "done after both");
        assertEquals(2, this.core.worldActions.submissions.size());
    }

    @Test
    void aResidentNeedsABlockThenSetsTheStepAtItsOwnDoorAndIsDone() {
        this.ground(61, 61, 61);
        assertTrue(this.steps.tick(1L, VillagerResidentViews.capture(1L, this.baker), Set.of(), Set.of()).isEmpty());
        final VillagerWish need = this.steps.wishes(this.baker.actorId()).getFirst();
        assertEquals(List.of(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, 1, 0),
            List.of(need.kind(), need.purpose(), need.wanted(), need.held()));
        assertEquals("minecraft:dirt", need.preferred().value());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "nothing to set it with");

        this.core.inventory.carry(this.baker.actorId(), "minecraft:cobblestone", 1);
        // Live 2026-11-29 on the test server: a need left standing until the next check drew three storehouse trips for one block.
        assertTrue(this.steps.wishes(this.baker.actorId()).isEmpty(), "it carries the block: the need is read from its pockets when asked");
        final long second = 1L + VillagerDoorsteps.CHECK_PERIOD_TICKS;
        assertEquals(Set.of(this.baker.actorId()), this.steps.tick(second, VillagerResidentViews.capture(second, this.baker), Set.of(), Set.of()));
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(List.of(10.5D, 62.0D, 4.5D), List.of(this.core.worldActions.last().target().x(),
            this.core.worldActions.last().target().y(), this.core.worldActions.last().target().z()), "the cell in front of the door");
        assertEquals(Optional.of(ai.epic.core.api.world.BlockSide.DOWN), this.core.worldActions.last().placedAgainst(),
            "against the ground under it, not the house's wall");
        assertEquals("minecraft:cobblestone", this.core.inventory.held.get(this.baker.actorId()).value());
        assertEquals(Set.of(this.baker.actorId()), this.steps.activeActorIds());

        this.core.worldActions.complete();
        this.ground(62, 61, 61);
        this.steps.tick(second + 1L, VillagerResidentViews.capture(second + 1L, this.baker), Set.of(), Set.of());
        assertTrue(this.steps.activeActorIds().isEmpty(), "the step reads back: done");
        assertEquals(1, this.core.worldActions.submissions.size());
    }

    @Test
    void nothingStartsAsleepOnDutyDrivenOrAlarmedAndAFailedBlockLeavesTheDoorAWhile() {
        this.ground(61, 61, 61);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 2);
        long tick = 1L;
        this.steps.tick(tick, VillagerResidentViews.capture(tick, VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.SLEEPING, false)),
            Set.of(), Set.of());
        tick += VillagerDoorsteps.CHECK_PERIOD_TICKS;
        this.steps.tick(tick, VillagerResidentViews.capture(tick, VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.ACTIVE, true)),
            Set.of(), Set.of());
        tick += VillagerDoorsteps.CHECK_PERIOD_TICKS;
        this.steps.tick(tick, VillagerResidentViews.capture(tick, this.baker), Set.of(), Set.of(this.baker.actorId()));
        tick += VillagerDoorsteps.CHECK_PERIOD_TICKS;
        this.steps.tick(tick, VillagerResidentViews.capture(tick, this.baker), Set.of(this.baker.villageKey()), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "asleep, on duty, driven by another owner, alarmed");

        tick += VillagerDoorsteps.CHECK_PERIOD_TICKS;
        this.steps.tick(tick, VillagerResidentViews.capture(tick, this.baker), Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        this.core.worldActions.fail("approach_failed");
        this.steps.tick(tick + 1L, VillagerResidentViews.capture(tick + 1L, this.baker), Set.of(), Set.of());
        assertTrue(this.steps.activeActorIds().isEmpty(), "the failed block ends the job");
        final long failed = tick + 1L;
        tick += VillagerDoorsteps.CHECK_PERIOD_TICKS;
        this.steps.tick(tick, VillagerResidentViews.capture(tick, this.baker), Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "and the door is left until its retry");
        tick = failed + VillagerDoorsteps.RETRY_TICKS;
        this.steps.tick(tick, VillagerResidentViews.capture(tick, this.baker), Set.of(), Set.of());
        assertEquals(2, this.core.worldActions.submissions.size(), "then it is tried again");
    }

    @Test
    void theDoorwayOwnerReportsTheStepsWorkerAndNeedAsItsOwn() {
        this.ground(61, 61, 61);
        final VillagerDoorwayClearing clearing = new VillagerDoorwayClearing(
            this.core.worldActions, this.core.capabilities, this.core.workOutcomes(), this.buildings, this.survey,
            () -> Instant.EPOCH, Logger.getLogger("test"));
        assertTrue(clearing.wishes(this.baker.actorId()).isEmpty(), "with no doorstep owner there is no need");
        clearing.doorsteps(this.steps);
        clearing.tick(1L, VillagerResidentViews.capture(1L, this.baker), Set.of(), Set.of());
        assertEquals(VillagerDoorsteps.REASON, clearing.wishes(this.baker.actorId()).getFirst().reason());

        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 1);
        final long second = 1L + VillagerDoorsteps.CHECK_PERIOD_TICKS;
        assertEquals(Set.of(this.baker.actorId()), clearing.tick(second, VillagerResidentViews.capture(second, this.baker), Set.of(), Set.of()),
            "the host preempts the starter's other work");
        assertEquals(Set.of(this.baker.actorId()), clearing.activeActorIds());
        clearing.stop();
        assertTrue(clearing.activeActorIds().isEmpty());
    }

    /** Sets the ground's top block one, two and three cells out from the door. */
    private void ground(final int first, final int second, final int third) {
        this.tops.put("10,4", first);
        this.tops.put("10,5", second);
        this.tops.put("10,6", third);
    }

    private List<List<Integer>> plan() {
        return this.steps.plan(this.world.world(), this.door).stream().map(cell -> List.of(cell[0], cell[1], cell[2])).toList();
    }
}
