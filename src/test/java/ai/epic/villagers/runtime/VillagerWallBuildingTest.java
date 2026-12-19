package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.wall.VillagerWallCells;
import ai.epic.villagers.wall.VillagerWallPalette;
import ai.epic.villagers.wall.VillagerWallPlan;
import ai.epic.villagers.wall.VillagerWallShape;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerWallBuilding}: a carpenter clears leaves off the wall line, needs the
 * base block it lacks, then builds the lowest cell with it; a guard never builds; a cell part of a
 * building is passed over; a built cell is not built again; a builder walks to ground beside a
 * column's foot, the next side round on a later walk, the wall resting after a walk that fails; and a
 * preempt cancels the running placement or walk, leaving the cell to be built once the builder is free again.
 * A set cell behind the scan that a mob removed is built again once the owner is told of it.
 * A builder's wall blocks are kept from storing while it builds and for a game day after; it stays the wall's between
 * two steps while it carries a block the wall takes, and is given the next cell; one taken away after its walk walks
 * again, and only one standing by a column still unloaded benches it; a wooden piece is set and counted in any wood
 * and asked of a crafter in the wood the village's chests hold; a log the village's plan records is left standing;
 * a cell no builder can reach waits twice as long each time, is said once, and does not hold the next cell; each
 * dawn one line says how much of the wall is built; and a job whose builder is gone from the village ends.
 */
final class VillagerWallBuildingTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView carpenter = VillagerResidentViews.view(
        this.world, 10, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView guard = VillagerResidentViews.view(
        this.world, 12, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, false
    );
    private final Map<String, String> blocks = new HashMap<>();
    private final VillagerWallPlan plan = new VillagerWallPlan(VillagerWallShape.values()[0], VillagerWallPalette.PLAINS, List.of(
        new VillagerWallPlan.Column(14, 0, 64, VillagerWallPlan.Kind.WALL, false, 0),
        new VillagerWallPlan.Column(15, 0, 64, VillagerWallPlan.Kind.WALL, false, 0)
    ));
    private final VillagerWallBuilding building = new VillagerWallBuilding(
        this.core.navigation, this.core.outcomes(), this.core.worldActions, this.core.inventory, this.core.capabilities,
        this.core.workOutcomes(), key -> Optional.of(this.plan), key -> List.of(),
        (cellWorld, x, y, z) -> Optional.of(this.blocks.getOrDefault(x + "," + y + "," + z, "minecraft:air")),
        actorId -> { }, Instant::now, Logger.getLogger("test")
    );
    private long tick = 1L;

    @Test
    void equivalentWarmInputsDoNotExpandTheWallAndEqualSizeChangesExpandExactlyOnce() {
        var expansions = new java.util.ArrayList<VillagerWallPlan>();
        java.util.function.Function<VillagerWallPlan, List<VillagerWallCells.Cell>> compile = value -> {
            expansions.add(value);
            return VillagerWallCells.cells(value);
        };
        var left = new VillagerWallCells.Cell(1,64,0,"minecraft:torch",-1,false);
        var right = new VillagerWallCells.Cell(2,64,0,"minecraft:torch",-2,false);
        var posts = new java.util.ArrayList<>(List.of(left, right));
        var layout = VillagerWallBuilding.Layout.current(null, this.plan, posts, compile);
        var equal = new VillagerWallPlan(this.plan.shape(), this.plan.palette(), this.plan.columns());
        for (int i = 0; i < 100; i++) {
            org.junit.jupiter.api.Assertions.assertSame(layout, VillagerWallBuilding.Layout.current(layout, equal, List.copyOf(posts), compile));
        }
        assertEquals(1, expansions.size());
        java.util.Collections.swap(posts, 0, 1);
        var reordered = VillagerWallBuilding.Layout.current(layout, this.plan, posts, compile);
        assertEquals(List.of(left,right), layout.cells().subList(0,2));
        assertEquals(List.of(right,left), reordered.cells().subList(0,2));
        var translated = new VillagerWallPlan(this.plan.shape(), this.plan.palette(), List.of(
            new VillagerWallPlan.Column(39,0,64,VillagerWallPlan.Kind.WALL,false,0), this.plan.columns().getLast()));
        var moved = VillagerWallBuilding.Layout.current(reordered, translated, posts, compile);
        assertEquals(39, moved.cells().get(2).x());
        assertEquals(layout.cells().size(), moved.cells().size());
        assertEquals(List.of(this.plan, this.plan, translated), expansions);
    }

    @Test
    void changedEqualSizeWallResetsObservedCursorAndCannotDispatchTheSupersededCell() {
        var current = new java.util.concurrent.atomic.AtomicReference<>(this.plan);
        var posts = new java.util.ArrayList<VillagerWallCells.Cell>();
        var capture = VillagerResidentViews.capture(1, this.carpenter);
        var key = this.carpenter.villageKey();
        var reads = new java.util.ArrayList<String>();
        var walls = new VillagerWallBuilding(this.core.navigation, this.core.outcomes(), this.core.worldActions,
            this.core.inventory, this.core.capabilities, this.core.workOutcomes(), k -> Optional.of(current.get()), k -> posts,
            (world, x, y, z) -> {
                var cell = x + "," + y + "," + z;
                reads.add(cell);
                return Optional.of(this.blocks.getOrDefault(cell, "minecraft:air"));
            }, actor -> {}, Instant::now, Logger.getLogger("test"));
        for (var cell : VillagerWallCells.cells(this.plan)) this.blocks.put(cell.x()+","+cell.y()+","+cell.z(), cell.blockData());
        var post = new VillagerWallCells.Cell(11,64,0,"minecraft:torch",-1,false);
        posts.add(post);
        this.blocks.put("11,64,0", "minecraft:torch");
        walls.tick(1, capture, Set.of(), Set.of());
        assertEquals(Optional.of(this.plan), walls.observedBuiltBoundary(key));
        current.set(new VillagerWallPlan(this.plan.shape(), this.plan.palette(), List.of(
            new VillagerWallPlan.Column(31,0,64,VillagerWallPlan.Kind.WALL,false,0),
            new VillagerWallPlan.Column(32,0,64,VillagerWallPlan.Kind.WALL,false,0))));
        reads.clear();
        assertTrue(walls.observedBuiltBoundary(key).isEmpty());
        assertTrue(reads.isEmpty(), "querying the boundary does not walk the work cursor");
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        walls.tick(41, capture, Set.of(), Set.of());
        assertEquals(List.of("11,64,0", "31,64,0", "31,64,0", "31,64,0", "31,65,0", "31,66,0", "32,64,0", "32,65,0", "32,66,0"), reads,
            "reconsider from the first post; the next active cell is observed again before acting, and since the worker"
                + " lacks its block, every unfinished cell is looked over once for one it can do");
        assertTrue(!walls.wishes(this.carpenter.actorId()).isEmpty(), "the worker lacks the new wall base block");
        posts.set(0, new VillagerWallCells.Cell(12,64,0,"minecraft:torch",-1,false));
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 4);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:torch", 1);
        walls.tick(81, capture, Set.of(), Set.of());
        assertEquals(12, (int) Math.floor(this.core.worldActions.last().target().x()),
            "a pending materials wish cannot dispatch its superseded target after the post moves");
        var submitted = this.core.worldActions.last();
        posts.set(0, new VillagerWallCells.Cell(13,64,0,"minecraft:torch",-1,false));
        reads.clear();
        walls.tick(121, capture, Set.of(), Set.of());
        assertTrue(reads.isEmpty(), "the original ongoing physical step keeps authority through its result");
        org.junit.jupiter.api.Assertions.assertSame(submitted, this.core.worldActions.last());
        this.core.worldActions.complete();
        walls.tick(161, capture, Set.of(), Set.of());
        assertEquals("13,64,0", reads.getFirst());
        assertEquals(13, (int) Math.floor(this.core.worldActions.last().target().x()));
        walls.stop();
        assertTrue(walls.observedBuiltBoundary(key).isEmpty());
    }

    @Test
    void aCellWhoseBlockIsMissingDoesNotHoldTheWallWhileAnotherCanBeBuiltWithWhatIsCarried() {
        // "Whatever is on hand". Live on the test server: each torchless light post held Stonefield's wall five minutes.
        var post = new VillagerWallCells.Cell(11, 64, 0, "minecraft:torch", -1, false);
        var walls = new VillagerWallBuilding(this.core.navigation, this.core.outcomes(), this.core.worldActions,
            this.core.inventory, this.core.capabilities, this.core.workOutcomes(), k -> Optional.of(this.plan), k -> List.of(post),
            (world, x, y, z) -> Optional.of(this.blocks.getOrDefault(x + "," + y + "," + z, "minecraft:air")),
            actor -> { }, Instant::now, Logger.getLogger("test"));
        var capture = VillagerResidentViews.capture(1, this.carpenter);
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 1);

        walls.tick(1, capture, Set.of(), Set.of());

        var placed = this.core.worldActions.last();
        assertEquals(WorldActionKind.PLACE_BLOCK, placed.kind());
        assertEquals(14, (int) Math.floor(placed.target().x()), "the first base cell, past the post that lacks its torch");
        assertEquals(64, (int) Math.floor(placed.target().y()), "the lowest cell of its column, never one above a gap");
        var wished = walls.wishes(this.carpenter.actorId()).stream().flatMap(wish -> wish.accepted().stream()).map(item -> item.value()).toList();
        assertTrue(wished.contains("minecraft:torch"), "the torch stays wished for: " + wished);
        assertTrue(wished.stream().anyMatch(item -> item.endsWith("_fence")), "and so does the fence for the top: " + wished);
    }

    @Test
    void planAloneIsNotABuiltBoundaryButExactFullPhysicalObservationIs() {
        assertTrue(this.building.observedBuiltBoundary("village-a").isEmpty());
        this.step();assertTrue(this.building.observedBuiltBoundary("village-a").isEmpty());
        for(var cell:ai.epic.villagers.wall.VillagerWallCells.cells(this.plan)){this.blocks.put(cell.x()+","+cell.y()+","+cell.z(),cell.blockData());}
        this.step();assertEquals(Optional.of(this.plan),this.building.observedBuiltBoundary("village-a"));
    }

    @Test
    void aSetCellAMobRemovedBehindTheScanIsBuiltAgainByTheOrdinaryWallWork() {
        // "All the village built": "built wall pieces". The scan only moves forward.
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 1);
        for (var cell : VillagerWallCells.cells(this.plan)) this.blocks.put(cell.x() + "," + cell.y() + "," + cell.z(), cell.blockData());
        this.step();
        assertEquals(Optional.of(this.plan), this.building.observedBuiltBoundary("village-a"));
        this.blocks.remove("14,65,0");
        this.step();
        assertTrue(this.core.worldActions.submissions.isEmpty(), "the scan has passed the cell and does not look back by itself");
        this.building.damaged("village-a", List.of(new VillagerVillagePlans.Missing(14, 65, 0, "minecraft:oak_planks"),
            new VillagerVillagePlans.Missing(20, 64, 0, "minecraft:cobblestone")));
        assertEquals(Optional.of(this.plan), this.building.observedBuiltBoundary("village-a"),
            "a block that was not the cell's own, and one off the wall, are not the wall's");
        this.building.damaged("village-a", List.of(new VillagerVillagePlans.Missing(15, 64, 0, "minecraft:dirt"),
            new VillagerVillagePlans.Missing(14, 65, 0, "minecraft:cobblestone")));
        assertTrue(this.building.observedBuiltBoundary("village-a").isEmpty(), "a breached wall is no built boundary");
        this.step();
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(List.of(14.0D, 65.0D, 0.0D), List.of(Math.floor(this.core.worldActions.last().target().x()),
            Math.floor(this.core.worldActions.last().target().y()), Math.floor(this.core.worldActions.last().target().z())));
        assertEquals(Optional.of("minecraft:cobblestone"), this.core.worldActions.last().placedState());
        this.blocks.put("14,65,0", "minecraft:cobblestone");
        this.core.worldActions.complete();
        this.step();
        this.step();
        assertEquals(Optional.of(this.plan), this.building.observedBuiltBoundary("village-a"), "whole again");
        assertEquals(1, this.core.worldActions.submissions.size(), "nothing else was set twice");
    }

    @Test
    void countsATorchAsTheLanternBuilt() {
        final ai.epic.villagers.wall.VillagerWallCells.Cell lantern =
            new ai.epic.villagers.wall.VillagerWallCells.Cell(0, 67, 0, "minecraft:lantern[hanging=false]", 0, false);
        assertTrue(VillagerWallBuilding.built(lantern, "minecraft:torch"));
        assertTrue(VillagerWallBuilding.built(lantern, "minecraft:lantern[hanging=false,waterlogged=false]"));
        assertTrue(!VillagerWallBuilding.built(lantern, "minecraft:air"));
    }

    @Test
    void clearsTheLineThenBuildsWithTheBlocksItNeeds() {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.blocks.put("14,64,0", "minecraft:oak_leaves[distance=7,persistent=false,waterlogged=false]");
        this.step();
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:oak_leaves", this.core.worldActions.last().expectedBlockKey());
        this.blocks.remove("14,64,0");
        this.core.worldActions.complete();
        this.step();
        this.step();
        this.core.inventory.aggregateReads.clear();
        this.core.inventory.snapshotReads.clear();
        assertEquals(List.of("minecraft:cobblestone"), this.building.wishes(this.carpenter.actorId()).getFirst().accepted().stream()
            .map(item -> item.value()).toList());
        assertEquals(4, this.building.wishes(this.carpenter.actorId()).getFirst().wanted(), "the base blocks just ahead");
        assertTrue(this.building.wishes(this.guard.actorId()).isEmpty());
        assertEquals(4, this.core.inventory.aggregateReads.get(this.carpenter.actorId()),
            "one count per wish and call: the base block, and the fence for the top that the look ahead found missing");
        assertTrue(this.core.inventory.snapshotReads.isEmpty(), "wall material wishes need only current counts");

        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 4);
        this.step();
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(64.0D, Math.floor(this.core.worldActions.last().target().y()));
        assertEquals(Optional.of("minecraft:cobblestone"), this.core.worldActions.last().placedState());
    }

    @Test
    void passesOverACellPartOfABuildingAndSkipsBuiltOnes() {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.blocks.put("14,64,0", "minecraft:oak_planks");
        this.blocks.put("14,65,0", "minecraft:cobblestone");
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_fence", 2);
        this.step();
        this.step();
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(66.0D, Math.floor(this.core.worldActions.last().target().y()),
            "the planks are passed, the cobblestone is built already, the fence comes next");
        assertEquals(Optional.of("minecraft:oak_fence"), this.core.worldActions.last().placedState());
    }

    @Test
    void walksBesideTheColumnsFootAndLetsAnUnreachableColumnWait() {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        final VillagerWallBuilding far = new VillagerWallBuilding(
            this.core.navigation, this.core.outcomes(), this.core.worldActions, this.core.inventory, this.core.capabilities,
            this.core.workOutcomes(), key -> Optional.of(new VillagerWallPlan(VillagerWallShape.values()[0], VillagerWallPalette.PLAINS,
                List.of(new VillagerWallPlan.Column(60, 0, 64, VillagerWallPlan.Kind.WALL, false, 0),
                    new VillagerWallPlan.Column(61, 0, 64, VillagerWallPlan.Kind.WALL, false, 0)))),
            key -> List.of(), (cellWorld, x, y, z) -> Optional.empty(), actorId -> { }, Instant::now, Logger.getLogger("test")
        );
        far.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Set.of());
        final var first = this.core.navigation.submissions.getLast();
        assertEquals(64.0D, first.target().y(), "the level of the column's foot");
        // Live 2026-11-29 on the test server: 14 walks to a built column's own foot ended goal_column_holds_no_stance.
        final int firstX = (int) Math.floor(first.target().x());
        final int firstZ = (int) Math.floor(first.target().z());
        assertTrue(firstZ != 0 || firstX < 60 || firstX > 61, "ground beside the wall, never a cell of its own line: " + firstX + "," + firstZ);
        assertEquals(1, Math.abs(firstX - 60) + Math.abs(firstZ), "a cell next to the column");
        assertEquals(2.0D, first.arrival().verticalRadius(), "the ground there is unread: two above or below arrives, the wall's top does not");
        this.core.navigation.fail(List.copyOf(this.core.navigation.requests.keySet()).getLast());
        final int walks = this.core.navigation.submissions.size();
        for (int pass = 1; pass <= 5; pass++) {
            far.tick(this.tick + pass * VillagerWallBuilding.CHECK_PERIOD_TICKS,
                VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Set.of());
        }
        assertEquals(walks, this.core.navigation.submissions.size(), "the village's wall rests after a failed walk");
    }

    @Test
    void aWalkCoreEndsForWorldNotYetReadIsTriedAgainSoonByItsTypedReason() {
        // core-opus, 2026-11-15: read Core's typed reason, never the detail text, which moves (goal_not_searched).
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        final VillagerWallBuilding far = new VillagerWallBuilding(
            this.core.navigation, this.core.outcomes(), this.core.worldActions, this.core.inventory, this.core.capabilities,
            this.core.workOutcomes(), key -> Optional.of(new VillagerWallPlan(VillagerWallShape.values()[0], VillagerWallPalette.PLAINS,
                List.of(new VillagerWallPlan.Column(60, 0, 64, VillagerWallPlan.Kind.WALL, false, 0)))),
            key -> List.of(), (cellWorld, x, y, z) -> Optional.empty(), actorId -> { }, Instant::now, Logger.getLogger("test")
        );
        far.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Set.of());
        this.core.navigation.failForWorldData(List.copyOf(this.core.navigation.requests.keySet()).getLast());
        final int walks = this.core.navigation.submissions.size();
        far.tick(this.tick + VillagerWallBuilding.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Set.of());
        far.tick(this.tick + VillagerWallBuilding.CHECK_PERIOD_TICKS + VillagerWallBuilding.RETRY_WALK_TICKS + VillagerWallBuilding.CHECK_PERIOD_TICKS,
            VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Set.of());
        assertEquals(walks + 1, this.core.navigation.submissions.size(), "tried again after a short rest, not the column's wait");
        final var again = this.core.navigation.submissions.getLast().target();
        final var before = this.core.navigation.submissions.get(walks - 1).target();
        assertTrue(again.x() != before.x() || again.z() != before.z(), "the next walk to a column aims at its next side round");
    }

    @Test
    void aPreemptCancelsTheRunningStepAndTheCellIsTakenUpAgain() {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 4);
        assertFalse(this.building.preempt(this.carpenter.actorId(), this.tick), "no job yet");
        this.step();
        final ai.epic.core.api.world.WorldActionRequestId placing = this.core.worldActions.last().requestId();

        this.core.worldActions.cancelDecision = request -> ai.epic.core.api.ApiResult.success(
            new ai.epic.core.api.world.WorldActionStatus(request, this.carpenter.actorId(),
                ai.epic.core.api.world.WorldActionState.FAILED, 0, "cancelled", Instant.now()));
        assertTrue(this.building.preempt(this.carpenter.actorId(), this.tick));

        assertEquals(List.of(placing), this.core.worldActions.cancelled, "the placement is cancelled through Core");
        assertTrue(this.building.activeActorIds().isEmpty(), "the builder is free at once");
        assertFalse(this.building.preempt(this.carpenter.actorId(), this.tick), "a second preempt finds no job");
        this.building.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(),
            Set.of(this.carpenter.actorId()));
        this.tick += VillagerWallBuilding.CHECK_PERIOD_TICKS;
        assertEquals(1, this.core.worldActions.submissions.size(), "no step for a held builder");
        this.step();
        assertEquals(2, this.core.worldActions.submissions.size());
        assertEquals(64.0D, Math.floor(this.core.worldActions.last().target().y()), "the same cell, not passed over");
    }

    @Test
    void aCommittingPlacementRemainsOwnedThroughPreemptionAndItsDeadline() {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 4);
        this.step();
        final var placing = this.core.worldActions.last();
        this.core.worldActions.cancelDecision = request -> ai.epic.core.api.ApiResult.success(
            new ai.epic.core.api.world.WorldActionStatus(request, this.carpenter.actorId(),
                ai.epic.core.api.world.WorldActionState.COMMITTING, 1, "committing", Instant.now()));
        assertTrue(this.building.preempt(this.carpenter.actorId(), this.tick));
        assertEquals(Set.of(this.carpenter.actorId()), this.building.activeActorIds());

        final long deadline = this.tick + VillagerWallBuilding.STEP_TIMEOUT_TICKS;
        final var capture = VillagerResidentViews.capture(deadline, this.carpenter);
        this.building.tick(deadline, capture, Set.of(), Set.of());
        assertEquals(List.of(placing.requestId(), placing.requestId()), this.core.worldActions.cancelled);
        assertEquals(Set.of(this.carpenter.actorId()), this.building.activeActorIds());
        assertEquals(1, this.core.worldActions.submissions.size());

        this.core.worldActions.complete();
        this.building.tick(deadline + 1, capture, Set.of(), Set.of(this.carpenter.actorId()));
        assertTrue(this.building.activeActorIds().isEmpty());
        assertEquals(1, this.core.worldActions.submissions.size());
    }

    @Test
    void aPreemptCancelsTheWalkToTheWall() {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        final VillagerWallBuilding far = new VillagerWallBuilding(
            this.core.navigation, this.core.outcomes(), this.core.worldActions, this.core.inventory, this.core.capabilities,
            this.core.workOutcomes(), key -> Optional.of(this.plan), key -> List.of(), (cellWorld, x, y, z) -> Optional.empty(),
            actorId -> { }, Instant::now, Logger.getLogger("test")
        );
        far.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Set.of());
        final ai.epic.core.api.navigation.NavigationRequestId walk = List.copyOf(this.core.navigation.requests.keySet()).getLast();

        assertTrue(far.preempt(this.carpenter.actorId(), this.tick + 1));

        assertEquals(List.of(walk), this.core.navigation.cancelled);
        assertTrue(far.activeActorIds().isEmpty());
        assertTrue(this.core.worldActions.cancelled.isEmpty());
    }

    @Test
    void aBuildersWallBlocksAreKeptFromStoringWhileItBuildsAndForAGameDayAfter() {
        // Live 2026-11-30 on the test server: Oren, handed 15 cobblestone for the wall, set one and stored the other 14 in his own chest.
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        final ItemKey cobblestone = new ItemKey("minecraft:cobblestone");
        assertTrue(this.building.reserved(this.carpenter.actorId()).isEmpty(), "nobody builds yet");
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 15);
        this.step();
        final Set<ItemKey> kept = this.building.reserved(this.carpenter.actorId());
        assertTrue(kept.contains(cobblestone), "the base block of the cells still open: " + kept);
        assertTrue(kept.contains(new ItemKey("minecraft:oak_fence")) && kept.contains(new ItemKey("minecraft:acacia_fence")),
            "and the fence of their tops, in any wood: " + kept);
        assertTrue(this.building.reserved(this.guard.actorId()).isEmpty(), "a resident who is no wall builder keeps nothing for it");

        this.blocks.put("14,64,0", "minecraft:cobblestone");
        this.core.worldActions.complete();
        this.step();
        final long lastJob = this.tick - VillagerWallBuilding.CHECK_PERIOD_TICKS;
        final Set<ai.epic.core.api.actor.ActorId> elsewhere = Set.of(this.carpenter.actorId());
        this.building.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), elsewhere);
        assertTrue(this.building.reserved(this.carpenter.actorId()).contains(cobblestone), "between two cells, with no job, they stay its own");
        this.building.tick(lastJob + VillagerWallBuilding.BUILDER_TICKS, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), elsewhere);
        assertTrue(this.building.reserved(this.carpenter.actorId()).contains(cobblestone), "for a game day after its last wall job");
        this.building.tick(lastJob + VillagerWallBuilding.BUILDER_TICKS + 1L, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), elsewhere);
        assertTrue(this.building.reserved(this.carpenter.actorId()).isEmpty(), "and no longer");
    }

    @Test
    void aBuilderStaysTheWallsBetweenTwoStepsWhileItCarriesABlockTheWallTakes() {
        // Live 2026-11-30 on the test server: between a step's end and the wall's next check a builder was free, and its field, a
        // crafting order or a furnace took it; the hold names it to those owners until its next step runs.
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 4);
        this.step();
        assertTrue(this.building.sessionActorIds().isEmpty(), "a running step is named by activeActorIds");
        this.blocks.put("14,64,0", "minecraft:cobblestone");
        this.core.worldActions.complete();
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter, this.guard);
        // A host pass that is no wall check: the step has ended and the next cannot start yet.
        this.building.tick(this.tick - 30L, capture, Set.of(), Set.of());
        assertTrue(this.building.activeActorIds().isEmpty());
        assertEquals(Set.of(this.carpenter.actorId()), this.building.sessionActorIds(), "held for its next step");
        this.step();
        assertEquals(Set.of(this.carpenter.actorId()), this.building.sessionActorIds(), "still held while the built cell is read");
        this.step();
        assertEquals(2, this.core.worldActions.submissions.size(), "the next step runs");
        assertEquals(65.0D, Math.floor(this.core.worldActions.last().target().y()));

        // Its last block set, it carries nothing the wall takes and is free at once.
        this.blocks.put("14,65,0", "minecraft:cobblestone");
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 0);
        this.core.worldActions.complete();
        this.building.tick(this.tick - 30L, capture, Set.of(), Set.of());
        assertTrue(this.building.sessionActorIds().isEmpty(), "no hold without a block for the wall");
    }

    @Test
    void theHoldEndsWhenAnotherOwnerHasTheBuilderOrPreemptsIt() {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 4);
        this.step();
        this.blocks.put("14,64,0", "minecraft:cobblestone");
        this.core.worldActions.complete();
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        this.building.tick(this.tick - 30L, capture, Set.of(), Set.of());
        assertEquals(Set.of(this.carpenter.actorId()), this.building.sessionActorIds());
        this.building.tick(this.tick, capture, Set.of(), Set.of(this.carpenter.actorId()));
        assertTrue(this.building.sessionActorIds().isEmpty(), "a repair or a meal that has it now ends the hold");

        this.building.tick(this.tick + VillagerWallBuilding.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        this.building.tick(this.tick + 2L * VillagerWallBuilding.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        this.blocks.put("14,65,0", "minecraft:cobblestone");
        this.core.worldActions.complete();
        this.building.tick(this.tick + 2L * VillagerWallBuilding.CHECK_PERIOD_TICKS + 10L, capture, Set.of(), Set.of());
        assertEquals(Set.of(this.carpenter.actorId()), this.building.sessionActorIds());
        this.building.preempt(this.carpenter.actorId(), this.tick + 2L * VillagerWallBuilding.CHECK_PERIOD_TICKS + 10L);
        assertTrue(this.building.sessionActorIds().isEmpty(), "a conversation hold lets it go");
    }

    @Test
    void theBuilderBetweenTwoStepsIsGivenTheNextCellBeforeTheFirstFreeOne() {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        final VillagerResidentView other = VillagerResidentViews.view(
            this.world, 11, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        // The builder that sorts last starts alone; the one that sorts first, and would be chosen, is free from then on.
        final boolean carpenterLast = this.carpenter.actorId().toString().compareTo(other.actorId().toString()) > 0;
        final VillagerResidentView last = carpenterLast ? this.carpenter : other;
        final VillagerResidentView first = carpenterLast ? other : this.carpenter;
        this.core.inventory.carry(last.actorId(), "minecraft:cobblestone", 4);
        this.core.inventory.carry(first.actorId(), "minecraft:cobblestone", 4);
        this.building.tick(1L, VillagerResidentViews.capture(1L, last), Set.of(), Set.of());
        assertEquals(last.actorId(), this.core.worldActions.last().actorId());
        this.blocks.put("14,64,0", "minecraft:cobblestone");
        this.core.worldActions.complete();
        final var both = VillagerResidentViews.capture(41L, first, last);
        this.building.tick(41L, both, Set.of(), Set.of());
        this.building.tick(81L, both, Set.of(), Set.of());
        assertEquals(2, this.core.worldActions.submissions.size());
        assertEquals(last.actorId(), this.core.worldActions.last().actorId(), "the builder at the wall goes on with it");
    }

    @Test
    void aJobWhoseBuilderIsGoneFromTheVillageEndsAndAnotherBuilderTakesTheCell() {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        final VillagerResidentView other = VillagerResidentViews.view(
            this.world, 11, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.building.tick(1L, VillagerResidentViews.capture(1L, this.carpenter), Set.of(), Set.of());
        assertFalse(this.building.wishes(this.carpenter.actorId()).isEmpty(), "it waits for cobblestone, with the village's one job");
        // The builder dies; a job only goes on while its own builder is free.
        this.core.inventory.carry(other.actorId(), "minecraft:cobblestone", 4);
        final var left = VillagerResidentViews.capture(41L, other);
        this.building.tick(41L, left, Set.of(), Set.of());
        this.building.tick(81L, left, Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "the cell goes to a builder who is there");
        assertEquals(other.actorId(), this.core.worldActions.last().actorId());
    }

    @Test
    void aBuilderTakenAwayAfterItsWalkWalksAgainAndOnlyOneStandingByAnUnloadedColumnBenchesIt() {
        // Live 2026-11-30 on the test server: 21:21:14 "Builder Faye walks to the wall at 765,84,505", 21:22:06 she was sent to her
        // field, 21:22:30 "the wall at 765,84,505 is still not loaded after the walk; its column waits."
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        final VillagerWallBuilding far = new VillagerWallBuilding(
            this.core.navigation, this.core.outcomes(), this.core.worldActions, this.core.inventory, this.core.capabilities,
            this.core.workOutcomes(), key -> Optional.of(new VillagerWallPlan(VillagerWallShape.values()[0], VillagerWallPalette.PLAINS,
                List.of(new VillagerWallPlan.Column(60, 0, 64, VillagerWallPlan.Kind.WALL, false, 0)))),
            key -> List.of(), (cellWorld, x, y, z) -> Optional.empty(), actorId -> { }, Instant::now, Logger.getLogger("test")
        );
        far.tick(1L, VillagerResidentViews.capture(1L, this.carpenter), Set.of(), Set.of());
        assertEquals(1, this.core.navigation.submissions.size());
        this.core.navigation.arrive(List.copyOf(this.core.navigation.requests.keySet()).getLast());
        // The walk has ended, but the builder stands where another owner left it, fifty blocks from the column.
        far.tick(41L, VillagerResidentViews.capture(41L, this.carpenter), Set.of(), Set.of());
        assertEquals(2, this.core.navigation.submissions.size(), "it walks again; the column is not benched");

        this.core.navigation.arrive(List.copyOf(this.core.navigation.requests.keySet()).getLast());
        final VillagerResidentView there = new VillagerResidentView(this.carpenter.resident(), this.carpenter.snapshot(),
            this.carpenter.world(), this.world.location(61.5D, 64.0D, 0.5D), this.carpenter.phase(), this.carpenter.onDuty(),
            this.carpenter.villageKey(), this.carpenter.villageCenter());
        for (long at = 81L; at <= 81L + VillagerWallBuilding.AFTER_WALK_FAILURE_TICKS - VillagerWallBuilding.CHECK_PERIOD_TICKS;
            at += VillagerWallBuilding.CHECK_PERIOD_TICKS) {
            far.tick(at, VillagerResidentViews.capture(at, there), Set.of(), Set.of());
        }
        assertEquals(2, this.core.navigation.submissions.size(), "standing by a column that is still unloaded, it lets the column wait");
    }

    @Test
    void aWoodenPieceIsSetInTheWoodCarriedAndCountsAsBuiltInAnyWood() {
        // "Any wood on hand": "One wall may then show more than one kind of wood."
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        for (String base : List.of("14,64,0", "14,65,0", "15,64,0", "15,65,0")) {
            this.blocks.put(base, "minecraft:cobblestone");
        }
        this.blocks.put("15,66,0", "minecraft:jungle_fence[east=false,north=false,south=false,waterlogged=false,west=false]");
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:acacia_fence", 1);
        this.step();
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(66.0D, Math.floor(this.core.worldActions.last().target().y()));
        assertEquals(Optional.of(new ItemKey("minecraft:acacia_fence")), this.core.worldActions.last().carriedItem(), "the fence it carries");
        assertEquals(Optional.of("minecraft:acacia_fence"), this.core.worldActions.last().placedState());
        this.blocks.put("14,66,0", "minecraft:acacia_fence[east=false,north=false,south=false,waterlogged=false,west=false]");
        this.core.worldActions.complete();
        this.step();
        this.step();
        assertEquals(Optional.of(this.plan), this.building.observedBuiltBoundary("village-a"),
            "an acacia and a jungle fence on an oak wall are built cells");
        assertEquals(1, this.core.worldActions.submissions.size(), "and are not set again");

        final VillagerWallCells.Cell gate = new VillagerWallCells.Cell(0, 64, 0, "minecraft:oak_fence_gate[facing=north]", 0, false);
        assertTrue(VillagerWallBuilding.built(gate, "minecraft:birch_fence_gate[facing=north,in_wall=false,open=false,powered=false]"));
        assertFalse(VillagerWallBuilding.built(gate, "minecraft:birch_fence[east=false,north=false,south=false,waterlogged=false,west=false]"));
        assertFalse(VillagerWallBuilding.built(new VillagerWallCells.Cell(0, 64, 0, "minecraft:cobblestone", 0, false), "minecraft:stone"),
            "stone stays what the palette names");
    }

    @Test
    void aGateIsSetInTheWoodCarriedWithItsOwnFacing() {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        final VillagerWallBuilding gated = new VillagerWallBuilding(
            this.core.navigation, this.core.outcomes(), this.core.worldActions, this.core.inventory, this.core.capabilities,
            this.core.workOutcomes(), key -> Optional.of(new VillagerWallPlan(VillagerWallShape.values()[0], VillagerWallPalette.PLAINS,
                List.of(new VillagerWallPlan.Column(14, 0, 64, VillagerWallPlan.Kind.GATE, false, 0)))),
            key -> List.of(), (cellWorld, x, y, z) -> Optional.of("minecraft:air"), actorId -> { }, Instant::now, Logger.getLogger("test")
        );
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:birch_fence_gate", 1);
        gated.tick(1L, VillagerResidentViews.capture(1L, this.carpenter), Set.of(), Set.of());
        assertEquals(Optional.of(new ItemKey("minecraft:birch_fence_gate")), this.core.worldActions.last().carriedItem());
        assertEquals(Optional.of("minecraft:birch_fence_gate[facing=north]"), this.core.worldActions.last().placedState());
    }

    @Test
    void theNeedForAWoodenPieceAcceptsEveryWoodAndAsksForTheOneTheVillagesChestsHold() {
        // Live 2026-11-30 on the test server: "Crafting order for minecraft:oak_fence ... dropped: its materials are not in the
        // village, and those for minecraft:acacia_planks are" and "Builder Faye waited too long for minecraft:oak_fence".
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        for (String base : List.of("14,64,0", "14,65,0", "15,64,0", "15,65,0")) {
            this.blocks.put(base, "minecraft:cobblestone");
        }
        this.step();
        var wish = this.building.wishes(this.carpenter.actorId()).getFirst();
        assertEquals("minecraft:oak_fence", wish.preferred().value(), "with no stock known, the palette's own wood");
        assertEquals(9, wish.accepted().size(), "a fence of any wood fills it: " + wish.accepted());

        final Map<ItemKey, Integer> chests = new HashMap<>(Map.of(new ItemKey("minecraft:acacia_log"), 9, new ItemKey("minecraft:jungle_log"), 4));
        this.building.villageStock(village -> chests);
        this.building.tick(this.tick + VillagerWallBuilding.ON_HAND_TICKS, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Set.of());
        wish = this.building.wishes(this.carpenter.actorId()).getFirst();
        assertEquals("minecraft:acacia_fence", wish.preferred().value(), "the wood its village's chests hold most of");
        assertEquals("a builder needs minecraft:acacia_fence for the wall", wish.reason());
        assertTrue(wish.accepted().contains(new ItemKey("minecraft:oak_fence")) && wish.accepted().contains(new ItemKey("minecraft:jungle_fence")));
        assertEquals(Optional.of(new ItemKey("minecraft:acacia_fence")),
            ai.epic.villagers.role.VillagerCraftingRecipes.target(wish.accepted(), Map.of()), "which is what a crafter then makes");

        chests.put(new ItemKey("minecraft:oak_planks"), 2);
        this.building.tick(this.tick + 2L * VillagerWallBuilding.ON_HAND_TICKS, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Set.of());
        assertEquals("minecraft:oak_fence", this.building.wishes(this.carpenter.actorId()).getFirst().preferred().value(),
            "the palette's own wood again once the village holds it");
    }

    @Test
    void aLogItsVillagesPlanRecordsIsABuildingsAndIsLeftStanding() {
        // Live 2026-11-30 on the test server: Firholt's line crosses a house, and four builders were sent five times to break the
        // spruce log of its roof ridge at 650,69,-1037.
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 4);
        this.blocks.put("14,64,0", "minecraft:spruce_log[axis=x]");
        this.blocks.put("15,64,0", "minecraft:spruce_log[axis=y]");
        this.building.recordedBlocks((village, x, y, z) -> "village-a".equals(village) && x == 14 && y == 64 && z == 0);
        this.step();
        assertTrue(this.core.worldActions.submissions.isEmpty(), "the roof's log is not broken");
        this.step();
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(65.0D, Math.floor(this.core.worldActions.last().target().y()), "the wall is built on over it, as over any block of a building");
        this.blocks.put("14,65,0", "minecraft:cobblestone");
        this.core.worldActions.complete();
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 0);
        this.step();
        this.step();
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind(), "a log no plan records is a tree's and is cleared");
        assertEquals(15, (int) Math.floor(this.core.worldActions.last().target().x()));
    }

    @Test
    void aCellNoBuilderCanReachWaitsTwiceAsLongEachTimeIsSaidOnceAndDoesNotHoldTheNextCell() {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        final List<String> lines = new java.util.ArrayList<>();
        final var first = new VillagerWallCells.Cell(11, 64, 0, "minecraft:torch", -1, false);
        final var second = new VillagerWallCells.Cell(12, 64, 0, "minecraft:torch", -2, false);
        final VillagerWallBuilding walls = new VillagerWallBuilding(this.core.navigation, this.core.outcomes(), this.core.worldActions,
            this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            key -> Optional.of(new VillagerWallPlan(VillagerWallShape.values()[0], VillagerWallPalette.PLAINS,
                List.of(new VillagerWallPlan.Column(14, 0, 64, VillagerWallPlan.Kind.SKIPPED, false, 0)))),
            key -> List.of(first, second),
            (cellWorld, x, y, z) -> Optional.of(this.blocks.getOrDefault(x + "," + y + "," + z, "minecraft:air")),
            actorId -> { }, Instant::now, logger(lines));
        final var capture = VillagerResidentViews.capture(1L, this.carpenter);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:torch", 8);
        final java.util.function.LongConsumer pass = at -> walls.tick(at, capture, Set.of(), Set.of());
        final java.util.function.IntSupplier targetX = () -> (int) Math.floor(this.core.worldActions.last().target().x());

        pass.accept(1L);
        assertEquals(11, targetX.getAsInt());
        this.core.worldActions.fail("approach_timed_out");
        pass.accept(41L);
        assertEquals(12, targetX.getAsInt(), "the next cell is taken up at once");
        this.blocks.put("12,64,0", "minecraft:torch");
        this.core.worldActions.complete();
        pass.accept(81L);
        pass.accept(121L);
        final long failed = 41L;
        pass.accept(failed + VillagerWallBuilding.SKIP_TICKS - VillagerWallBuilding.CHECK_PERIOD_TICKS);
        assertEquals(2, this.core.worldActions.submissions.size(), "the cell waits");
        pass.accept(failed + VillagerWallBuilding.SKIP_TICKS);
        assertEquals(3, this.core.worldActions.submissions.size());
        assertEquals(11, targetX.getAsInt(), "and is tried again");
        this.core.worldActions.fail("approach_timed_out");
        final long failedAgain = failed + VillagerWallBuilding.SKIP_TICKS + VillagerWallBuilding.CHECK_PERIOD_TICKS;
        pass.accept(failedAgain);
        pass.accept(failedAgain + 2L * VillagerWallBuilding.SKIP_TICKS - VillagerWallBuilding.CHECK_PERIOD_TICKS);
        assertEquals(3, this.core.worldActions.submissions.size(), "twice as long after the second failure");
        pass.accept(failedAgain + 2L * VillagerWallBuilding.SKIP_TICKS);
        assertEquals(4, this.core.worldActions.submissions.size());
        assertTrue(lines.stream().noneMatch(line -> line.contains("can come within reach")), "two failures are not yet said: " + lines);
        this.core.worldActions.fail("approach_timed_out");
        final long failedThird = failedAgain + 2L * VillagerWallBuilding.SKIP_TICKS + VillagerWallBuilding.CHECK_PERIOD_TICKS;
        pass.accept(failedThird);
        assertEquals(List.of("No builder of village village-a can come within reach of the wall cell at 11,64,0 to build it: 3 steps in a row"
                + " ended world_action_failed_approach_timed_out. It waits twice as long after each further try, at most 12 game days, and"
                + " the wall is built on without it."),
            lines.stream().filter(line -> line.contains("can come within reach")).toList());
        pass.accept(failedThird + 4L * VillagerWallBuilding.SKIP_TICKS);
        assertEquals(5, this.core.worldActions.submissions.size());
        this.core.worldActions.fail("approach_timed_out");
        pass.accept(failedThird + 4L * VillagerWallBuilding.SKIP_TICKS + VillagerWallBuilding.CHECK_PERIOD_TICKS);
        assertEquals(1, lines.stream().filter(line -> line.contains("can come within reach")).count(), "said once");
    }

    @Test
    void eachDawnOneLineSaysHowMuchOfTheWallIsBuilt() {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        final List<String> lines = new java.util.ArrayList<>();
        final VillagerWallDays days = new VillagerWallDays(logger(lines));
        days.labels(village -> "Stonefield (" + village + ")");
        // Column 15 lies in a chunk that is not loaded: its three cells are never read.
        final VillagerWallBuilding walls = new VillagerWallBuilding(this.core.navigation, this.core.outcomes(), this.core.worldActions,
            this.core.inventory, this.core.capabilities, this.core.workOutcomes(), key -> Optional.of(this.plan), key -> List.of(),
            (cellWorld, x, y, z) -> x == 15 ? Optional.empty() : Optional.of(this.blocks.getOrDefault(x + "," + y + "," + z, "minecraft:air")),
            actorId -> { }, Instant::now, Logger.getLogger("test"));
        walls.days(days);
        final var capture = VillagerResidentViews.capture(1L, this.carpenter);
        this.world.time(1_000L);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 2);
        walls.tick(1L, capture, Set.of(), Set.of());
        this.blocks.put("14,64,0", "minecraft:cobblestone");
        this.core.worldActions.complete();
        walls.tick(41L, capture, Set.of(), Set.of());
        walls.tick(81L, capture, Set.of(), Set.of());
        this.blocks.put("14,65,0", "minecraft:cobblestone");
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:cobblestone", 0);
        this.core.worldActions.complete();
        walls.tick(121L, capture, Set.of(), Set.of());
        walls.tick(161L, capture, Set.of(), Set.of());
        assertTrue(lines.stream().noneMatch(line -> line.startsWith("Wall of village")), "nothing is said within a day");

        this.world.time(24_010L);
        walls.tick(171L, capture, Set.of(), Set.of());
        assertEquals(List.of("Wall of village Stonefield (village-a): 2 of 6 cells built, 2 set yesterday, 1 waiting on minecraft:oak_fence x1."
            + " 3 cells not read yet. Not a whole day: the server started during it."),
            lines.stream().filter(line -> line.startsWith("Wall of village")).toList());

        this.world.time(48_010L);
        walls.tick(181L, capture, Set.of(), Set.of());
        assertEquals("Wall of village Stonefield (village-a): 2 of 6 cells built, 0 set yesterday, 1 waiting on minecraft:oak_fence x1."
            + " 3 cells not read yet.", lines.stream().filter(line -> line.startsWith("Wall of village")).toList().getLast());
    }

    private static Logger logger(final List<String> lines) {
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                lines.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return logger;
    }

    private void step() {
        this.building.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter, this.guard), Set.of(), Set.of());
        this.tick += VillagerWallBuilding.CHECK_PERIOD_TICKS;
    }
}
