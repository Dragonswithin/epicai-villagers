package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockSide;
import ai.epic.core.api.world.LadderColumn;
import ai.epic.core.api.world.LadderFixture;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.role.VillagerGuardKit;
import ai.epic.villagers.core.VillagerWorldPositions;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerLadderPrep}: a column's steps clear the eave, swap the wall-top
 * roof block and place each missing rung against the wall, bottom to top; a complete column needs
 * none; and one on-duty guard carrying the ladders and the roof block (Villagers supplies none;
 * one carrying too few builds nothing) builds the column step by
 * step while the placement and breaking gates are on, holding each placed block and its sword after, asking for a new survey once done, while an
 * alarm or a closed gate starts nothing and the gates are read again soon after; and a break is
 * skipped where the cell is already open or holds the roof block, and a place where its block is
 * already there, so a roof opened by an earlier job gets its block and nothing done is undone; and
 * a wall torch in a rung cell is broken just before its rung and hung again from a torch beside
 * the ladder just after, its re-hang done once the wall torch is there; and a torch broken by a job
 * that stops is owed, so the next job hangs it first even when the fresh survey reads the column
 * complete. Loaded-rung checks withhold a broken column until Core surveys it again. Unloaded cells
 * do not trigger repair, and another intact column can serve in place of a broken one.
 */
final class VillagerLadderPrepTest {
    @Test
    void expandedWishlistsReadInventoryOnlyForAnAssignedLadderShortfall() {
        var core = new VillagerCoreApiFixture();
        var world = new VillagerWorldFixture();
        var guard = VillagerResidentViews.view(world, 10, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, true);
        var neighbour = VillagerResidentViews.view(world, 14, "forester", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        var capture = VillagerResidentViews.capture(1L, guard, neighbour);
        var buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        var prep = new VillagerLadderPrep(core.worldActions, core.inventory, core.capabilities, core.workOutcomes(),
            buildings, (w, x, y, z) -> "minecraft:air", () -> Instant.EPOCH, Logger.getLogger("test"));
        var lists = new VillagerWishlists(core.inventory, actor -> true, prep::wishes);
        lists.tick(1L, capture);
        core.inventory.snapshotReads.clear();
        for (int pass = 0; pass < 5; pass++) {
            assertTrue(lists.wishes(guard.actorId()).succeeded());
            assertTrue(lists.wishes(neighbour.actorId()).succeeded());
        }
        assertTrue(core.inventory.snapshotReads.isEmpty(),
            () -> "Ten composite wishlist expansions with no ladder bill made " + core.inventory.snapshotReads);

        core.actors.register(guard.snapshot());
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(building(column(List.of(false, false), false))), 0);
        buildings.tick(2L, capture);
        core.capabilities.platform.addAll(Set.of(ActorCapability.BLOCK_PLACEMENT, ActorCapability.BLOCK_BREAKING));
        core.capabilities.available.addAll(Set.of(ActorCapability.BLOCK_PLACEMENT, ActorCapability.BLOCK_BREAKING));
        prep.tick(3L, capture, Set.of(), Set.of());
        core.inventory.snapshotReads.clear();
        var missing = prep.wishes(guard.actorId()).getFirst();
        assertEquals(VillagerGuardKit.LADDER, missing.preferred().value());
        assertEquals(2, missing.missing());
        core.inventory.carry(guard.actorId(), VillagerGuardKit.LADDER, 1);
        assertEquals(1, prep.wishes(guard.actorId()).getFirst().missing());
        core.inventory.carry(guard.actorId(), VillagerGuardKit.LADDER, 2);
        assertTrue(prep.wishes(guard.actorId()).isEmpty());
        assertTrue(prep.wishes(neighbour.actorId()).isEmpty());
        assertEquals(java.util.Map.of(guard.actorId(), 3), core.inventory.snapshotReads);
        prep.stop();
        core.inventory.carry(guard.actorId(), VillagerGuardKit.LADDER, 0);
        assertTrue(prep.wishes(guard.actorId()).isEmpty());
        assertEquals(java.util.Map.of(guard.actorId(), 3), core.inventory.snapshotReads);
    }

    @Test
    void stepsClearTheEaveSwapTheRoofBlockThenPlaceEachMissingRung() {
        final LadderColumn column = column(List.of(true, false, false), true);
        final List<VillagerLadderPrep.Step> steps = VillagerLadderPrep.steps(column);

        assertEquals(List.of(
            WorldActionKind.BREAK_BLOCK, WorldActionKind.BREAK_BLOCK, WorldActionKind.PLACE_BLOCK,
            WorldActionKind.PLACE_BLOCK, WorldActionKind.PLACE_BLOCK
        ), steps.stream().map(VillagerLadderPrep.Step::kind).toList());
        assertEquals(column.clear().orElseThrow(), steps.get(0).cell());
        assertEquals("minecraft:oak_planks", steps.get(2).item().orElseThrow().value());
        assertEquals(column.cells().get(1), steps.get(3).cell());
        assertEquals(Optional.of(BlockSide.WEST), steps.get(4).against());
        assertFalse(VillagerLadderPrep.complete(column));
        assertTrue(VillagerLadderPrep.complete(column(List.of(true, true, true), false)));
        assertTrue(VillagerLadderPrep.steps(column(List.of(true, true, true), false)).isEmpty());
    }

    @Test
    void aGuardBuildsTheColumnStepByStepWhileTheGatesAreOn() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());
        core.inventory.carry(guard.actorId(), VillagerGuardKit.LADDER, 16);
        core.inventory.carry(guard.actorId(), "minecraft:oak_planks", 4);
        core.inventory.carry(guard.actorId(), "minecraft:iron_sword", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guard);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(building(column(List.of(false, false), true))), 0);
        buildings.tick(2L, capture);
        final VillagerLadderPrep prep = new VillagerLadderPrep(
            core.worldActions, core.inventory, core.capabilities, core.workOutcomes(), buildings,
            (blockWorld, x, y, z) -> "minecraft:oak_stairs", () -> Instant.EPOCH, Logger.getLogger("test")
        );

        assertTrue(prep.tick(3L, capture, Set.of(), Set.of()).isEmpty());
        assertTrue(core.worldActions.submissions.isEmpty());

        core.capabilities.platform.addAll(Set.of(ActorCapability.BLOCK_PLACEMENT, ActorCapability.BLOCK_BREAKING));
        core.capabilities.available.addAll(Set.of(ActorCapability.BLOCK_PLACEMENT, ActorCapability.BLOCK_BREAKING));
        assertTrue(prep.tick(4L, capture, Set.of(), Set.of()).isEmpty());
        assertTrue(prep.tick(4L + VillagerLadderPrep.GATE_RECHECK_TICKS, capture, Set.of("village-a"), Set.of()).isEmpty());
        assertEquals(Set.of(guard.actorId()), prep.tick(5L + VillagerLadderPrep.GATE_RECHECK_TICKS, capture, Set.of(), Set.of()));
        assertTrue(core.mannequins.loadouts.isEmpty());

        final long start = 6L + VillagerLadderPrep.GATE_RECHECK_TICKS;
        for (int step = 0; step < 5; step++) {
            prep.tick(start + step * 2L, capture, Set.of(), Set.of());
            assertEquals(step + 1, core.worldActions.submissions.size());
            assertTrue(core.worldActions.last().approach());
            core.worldActions.complete();
        }
        assertEquals(WorldActionKind.BREAK_BLOCK, core.worldActions.submissions.getFirst().kind());
        assertEquals(VillagerGuardKit.LADDER, core.inventory.held.get(guard.actorId()).value());
        assertEquals(Optional.of(BlockSide.WEST), core.worldActions.last().placedAgainst());
        assertEquals(Set.of(guard.actorId()), prep.activeActorIds());
        prep.tick(start + 20L, capture, Set.of(), Set.of());
        assertTrue(prep.activeActorIds().isEmpty());
        assertEquals("minecraft:iron_sword", core.inventory.held.get(guard.actorId()).value());
        assertTrue(prep.tick(start + 21L + VillagerLadderPrep.RETRY_TICKS, capture, Set.of(), Set.of()).isEmpty());
        assertEquals(5, core.worldActions.submissions.size());
        buildings.tick(start + 22L + VillagerLadderPrep.RETRY_TICKS, capture);
        assertEquals(2, core.survey.requests.size());
    }

    @Test
    void aGuardCarryingNoLaddersBuildsNothing() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());
        core.capabilities.platform.addAll(Set.of(ActorCapability.BLOCK_PLACEMENT, ActorCapability.BLOCK_BREAKING));
        core.capabilities.available.addAll(Set.of(ActorCapability.BLOCK_PLACEMENT, ActorCapability.BLOCK_BREAKING));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guard);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(building(column(List.of(false, false), false))), 0);
        buildings.tick(2L, capture);
        final VillagerLadderPrep prep = new VillagerLadderPrep(
            core.worldActions, core.inventory, core.capabilities, core.workOutcomes(), buildings,
            (blockWorld, x, y, z) -> "minecraft:air", () -> Instant.EPOCH, Logger.getLogger("test")
        );

        core.inventory.carry(guard.actorId(), VillagerGuardKit.LADDER, 1);
        assertTrue(prep.tick(3L, capture, Set.of(), Set.of()).isEmpty());
        assertTrue(core.worldActions.submissions.isEmpty());
        assertTrue(core.mannequins.loadouts.isEmpty());
    }

    @Test
    void aBreakIsSkippedWhereTheCellIsAlreadyOpenSoAnOpenedRoofGetsItsBlock() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());
        core.inventory.carry(guard.actorId(), VillagerGuardKit.LADDER, 16);
        core.inventory.carry(guard.actorId(), "minecraft:oak_planks", 4);
        core.capabilities.platform.addAll(Set.of(ActorCapability.BLOCK_PLACEMENT, ActorCapability.BLOCK_BREAKING));
        core.capabilities.available.addAll(Set.of(ActorCapability.BLOCK_PLACEMENT, ActorCapability.BLOCK_BREAKING));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guard);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(building(column(List.of(false, false), true))), 0);
        buildings.tick(2L, capture);
        final VillagerLadderPrep prep = new VillagerLadderPrep(
            core.worldActions, core.inventory, core.capabilities, core.workOutcomes(), buildings,
            (blockWorld, x, y, z) -> "minecraft:air", () -> Instant.EPOCH, Logger.getLogger("test")
        );

        prep.tick(3L, capture, Set.of(), Set.of());
        prep.tick(4L, capture, Set.of(), Set.of());
        prep.tick(5L, capture, Set.of(), Set.of());
        prep.tick(6L, capture, Set.of(), Set.of());
        assertEquals(1, core.worldActions.submissions.size());
        assertEquals(WorldActionKind.PLACE_BLOCK, core.worldActions.last().kind());
        assertEquals("minecraft:oak_planks", core.worldActions.last().carriedItem().orElseThrow().value());
        assertTrue(VillagerLadderPrep.open("minecraft:cave_air"));
        assertFalse(VillagerLadderPrep.open("minecraft:oak_stairs"));
        final List<VillagerLadderPrep.Step> steps = VillagerLadderPrep.steps(column(List.of(false, false), true));
        assertTrue(VillagerLadderPrep.done(steps.get(1), "minecraft:oak_planks"));
        assertFalse(VillagerLadderPrep.done(steps.get(1), "minecraft:oak_stairs"));
        assertTrue(VillagerLadderPrep.done(steps.get(2), "minecraft:oak_planks"));
        assertTrue(VillagerLadderPrep.done(steps.get(3), VillagerGuardKit.LADDER));
        assertFalse(VillagerLadderPrep.done(steps.get(3), "minecraft:air"));
    }

    @Test
    void aTorchInTheLineIsBrokenFirstAndHungAgainBesideTheLadderLast() {
        final LadderColumn plain = column(List.of(false, true), false);
        final LadderFixture torch = new LadderFixture(
            plain.cells().getFirst(), "minecraft:wall_torch",
            VillagerCoreApiFixture.position(6.0D, 65.0D, 3.0D), BlockSide.WEST, "minecraft:torch"
        );
        final LadderColumn column = new LadderColumn(
            plain.foot(), plain.cells(), plain.against(), plain.topOut(), plain.present(), plain.fromGround(),
            Optional.empty(), Optional.empty(), Optional.empty(), List.of(torch)
        );
        final List<VillagerLadderPrep.Step> steps = VillagerLadderPrep.steps(column);

        assertEquals(List.of(WorldActionKind.BREAK_BLOCK, WorldActionKind.PLACE_BLOCK, WorldActionKind.PLACE_BLOCK),
            steps.stream().map(VillagerLadderPrep.Step::kind).toList());
        assertEquals(torch.cell(), steps.getFirst().cell());
        assertTrue(VillagerLadderPrep.done(steps.getFirst(), VillagerGuardKit.LADDER));
        assertFalse(VillagerLadderPrep.done(steps.getFirst(), "minecraft:wall_torch"));
        assertEquals(torch.rehang(), steps.getLast().cell());
        assertEquals("minecraft:torch", steps.getLast().item().orElseThrow().value());
        assertEquals(Optional.of(BlockSide.WEST), steps.getLast().against());
        assertTrue(VillagerLadderPrep.done(steps.getLast(), "minecraft:wall_torch"));
        assertFalse(VillagerLadderPrep.done(steps.getLast(), "minecraft:air"));
        assertFalse(VillagerLadderPrep.complete(column));
        assertEquals(java.util.Map.of(new ItemKey(VillagerGuardKit.LADDER), 1, new ItemKey("minecraft:torch"), 1),
            VillagerLadderPrep.needed(column, List.of()));
    }

    @Test
    void aTorchBrokenByAStoppedJobIsOwedAndHungByTheNextJob() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());
        core.inventory.carry(guard.actorId(), VillagerGuardKit.LADDER, 16);
        core.inventory.carry(guard.actorId(), "minecraft:torch", 4);
        core.capabilities.platform.addAll(Set.of(ActorCapability.BLOCK_PLACEMENT, ActorCapability.BLOCK_BREAKING));
        core.capabilities.available.addAll(Set.of(ActorCapability.BLOCK_PLACEMENT, ActorCapability.BLOCK_BREAKING));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guard);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        final LadderColumn plain = column(List.of(false, true), false);
        final LadderFixture torch = new LadderFixture(
            plain.cells().getFirst(), "minecraft:wall_torch",
            VillagerCoreApiFixture.position(6.0D, 65.0D, 3.0D), BlockSide.WEST, "minecraft:torch"
        );
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(building(new LadderColumn(
            plain.foot(), plain.cells(), plain.against(), plain.topOut(), plain.present(), plain.fromGround(),
            Optional.empty(), Optional.empty(), Optional.empty(), List.of(torch)
        ))), 0);
        buildings.tick(2L, capture);
        final String[] live = {"minecraft:wall_torch"};
        final VillagerLadderPrep prep = new VillagerLadderPrep(
            core.worldActions, core.inventory, core.capabilities, core.workOutcomes(), buildings,
            (blockWorld, x, y, z) -> live[0], () -> Instant.EPOCH, Logger.getLogger("test")
        );

        assertEquals(Set.of(guard.actorId()), prep.tick(3L, capture, Set.of(), Set.of()));
        prep.tick(4L, capture, Set.of(), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, core.worldActions.last().kind());
        core.worldActions.complete();
        live[0] = "minecraft:air";
        prep.tick(5L, capture, Set.of(), Set.of());
        assertEquals(List.of(torch), prep.owed("village-a"));
        core.worldActions.fail("blocked");
        prep.tick(6L, capture, Set.of(), Set.of());
        assertTrue(prep.activeActorIds().isEmpty());
        assertEquals(List.of(torch), prep.owed("village-a"));

        buildings.tick(7L, capture);
        core.survey.complete(core.survey.last(), List.of(building(column(List.of(true, true), false))), 0);
        buildings.tick(8L, capture);
        final long retry = 7L + VillagerLadderPrep.RETRY_TICKS;
        assertEquals(Set.of(guard.actorId()), prep.tick(retry, capture, Set.of(), Set.of()));
        prep.tick(retry + 1L, capture, Set.of(), Set.of());
        assertEquals(List.of(6, 65, 3), List.of(
            (int) Math.floor(core.worldActions.last().target().x()), (int) Math.floor(core.worldActions.last().target().y()),
            (int) Math.floor(core.worldActions.last().target().z())
        ));
        assertEquals("minecraft:torch", core.worldActions.last().carriedItem().orElseThrow().value());
        core.worldActions.complete();
        prep.tick(retry + 2L, capture, Set.of(), Set.of());
        assertTrue(prep.owed("village-a").isEmpty());
        prep.tick(retry + 3L, capture, Set.of(), Set.of());
        assertTrue(prep.activeActorIds().isEmpty());
    }

    @Test
    void aMissingLiveRungStopsTheRoofPostAndTheNewSurveyRepairsJustThatRung() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guard);
        core.actors.register(guard.snapshot());
        core.inventory.carry(guard.actorId(), VillagerGuardKit.LADDER, 1);
        core.capabilities.platform.addAll(Set.of(ActorCapability.BLOCK_PLACEMENT, ActorCapability.BLOCK_BREAKING));
        core.capabilities.available.addAll(core.capabilities.platform);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        final Set<Integer> present = new HashSet<>(Set.of(64, 65));
        final VillagerLadderPrep prep = new VillagerLadderPrep(
            core.worldActions, core.inventory, core.capabilities, core.workOutcomes(), buildings,
            (blockWorld, x, y, z) -> present.contains(y) ? VillagerGuardKit.LADDER : "minecraft:air",
            () -> Instant.EPOCH, Logger.getLogger("test")
        );
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(building(column(List.of(true, true), false))), 0);
        buildings.tick(2L, capture);
        prep.observeRungs(2L, capture);
        assertTrue(prep.ready("village-a").isPresent());
        present.remove(65);

        final long now = 2L + VillagerLadderPrep.RUNG_CHECK_TICKS;
        prep.observeRungs(now, capture);
        assertTrue(prep.ready("village-a").isEmpty());
        assertTrue(prep.tick(now, capture, Set.of("village-a"), Set.of()).isEmpty());
        buildings.tick(now + 1L, capture);
        assertEquals(2, core.survey.requests.size());
        assertTrue(core.worldActions.submissions.isEmpty());
        final LadderColumn broken = column(List.of(true, false), false);
        core.survey.complete(core.survey.last(), List.of(building(broken)), 0);
        buildings.tick(now + 2L, capture);
        prep.observeRungs(now + 2L, capture);
        assertTrue(prep.tick(now + 2L, capture, Set.of("village-a"), Set.of()).isEmpty());
        assertEquals(Set.of(guard.actorId()), prep.tick(now + 3L, capture, Set.of(), Set.of()));
        prep.tick(now + 4L, capture, Set.of(), Set.of());
        assertEquals(1, core.worldActions.submissions.size());
        assertEquals(WorldActionKind.PLACE_BLOCK, core.worldActions.last().kind());
        assertEquals(VillagerWorldPositions.blockCenter(world.world(), 6, 65, 2), core.worldActions.last().target());
        assertEquals(VillagerGuardKit.LADDER, core.worldActions.last().carriedItem().orElseThrow().value());
    }

    @Test
    void anUnloadedColumnDoesNotLoadOrClaimRepairAndAKnownBreakStaysBlocked() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guard);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        final AtomicInteger reads = new AtomicInteger();
        final VillagerLadderPrep prep = new VillagerLadderPrep(
            core.worldActions, core.inventory, core.capabilities, core.workOutcomes(), buildings,
            (blockWorld, x, y, z) -> {
                reads.incrementAndGet();
                return "minecraft:stone";
            },
            () -> Instant.EPOCH, Logger.getLogger("test")
        );
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(building(column(List.of(true, true), false))), 0);
        buildings.tick(2L, capture);
        world.unloadedChunks.add("0,0");
        prep.observeRungs(2L, capture);
        buildings.tick(3L, capture);
        assertEquals(0, reads.get());
        assertEquals(1, core.survey.requests.size());

        world.unloadedChunks.clear();
        final long now = 2L + VillagerLadderPrep.RUNG_CHECK_TICKS;
        prep.observeRungs(now, capture);
        assertEquals(1, reads.get());
        assertTrue(prep.ready("village-a").isEmpty());
        prep.observeRungs(now + 1L, capture);
        assertEquals(1, reads.get());
        world.unloadedChunks.add("0,0");
        prep.observeRungs(now + VillagerLadderPrep.RUNG_CHECK_TICKS, capture);
        assertTrue(prep.ready("village-a").isEmpty());
        assertEquals(1, reads.get());
        assertTrue(core.worldActions.submissions.isEmpty());
    }

    @Test
    void aCompleteColumnIsKeptOverTheEarlierOneOnceThatIsBroken() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guard);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        final VillagerLadderPrep prep = new VillagerLadderPrep(
            core.worldActions, core.inventory, core.capabilities, core.workOutcomes(), buildings,
            (blockWorld, x, y, z) -> "minecraft:air", () -> Instant.EPOCH, Logger.getLogger("test")
        );
        final LadderColumn first = column(List.of(true, true), false);
        final LadderColumn other = shifted(column(List.of(true, true), false), 4.0D);
        final SurveyedBuilding hall = building(first);
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(withColumns(hall, List.of(first, other))), 0);
        buildings.tick(2L, capture);
        assertEquals(first.foot(), prep.column("village-a").orElseThrow().foot());

        buildings.refresh("village-a");
        buildings.tick(3L, capture);
        final LadderColumn broken = column(List.of(false, false), false);
        core.survey.complete(core.survey.last(), List.of(withColumns(hall, List.of(broken, other))), 0);
        buildings.tick(4L, capture);

        assertEquals(other.foot(), prep.ready("village-a").orElseThrow().foot());
    }

    private static LadderColumn shifted(final LadderColumn column, final double dz) {
        final java.util.function.UnaryOperator<WorldPosition> move = position -> VillagerCoreApiFixture.position(
            position.x(), position.y(), position.z() + dz
        );
        return new LadderColumn(
            move.apply(column.foot()), column.cells().stream().map(move).toList(), column.against(),
            move.apply(column.topOut()), column.present(), column.fromGround(),
            Optional.empty(), Optional.empty(), Optional.empty(), List.of()
        );
    }

    private static SurveyedBuilding withColumns(final SurveyedBuilding hall, final List<LadderColumn> columns) {
        return new SurveyedBuilding(
            hall.doorways(), hall.interiorStances(), hall.stances(), hall.roofStances(),
            hall.minimum(), hall.maximum(), hall.centerDistance(), columns
        );
    }

    /** A column of rungs up a wall facing west, with an eave to clear and a roof block to swap when asked. */
    static LadderColumn column(final List<Boolean> present, final boolean eave) {
        final List<WorldPosition> cells = java.util.stream.IntStream.range(0, present.size())
            .mapToObj(index -> VillagerCoreApiFixture.position(6.0D, 64.0D + index, 2.0D))
            .toList();
        return new LadderColumn(
            VillagerCoreApiFixture.position(6.5D, 64.0D, 2.5D), cells, BlockSide.WEST,
            VillagerCoreApiFixture.position(5.5D, 64.0D + present.size() + 1, 2.5D), present, present.size(),
            eave ? Optional.of(cells.getLast()) : Optional.empty(),
            eave ? Optional.of(VillagerCoreApiFixture.position(5.0D, 64.0D + present.size(), 2.0D)) : Optional.empty(),
            eave ? Optional.of("minecraft:oak_planks") : Optional.empty(), List.of()
        );
    }

    /** The test hall with one ladder column. */
    static SurveyedBuilding building(final LadderColumn column) {
        final SurveyedBuilding hall = VillagerGatherBuildingsTest.building(0, 1, 12, 2.0D, true, true);
        return new SurveyedBuilding(
            hall.doorways(), hall.interiorStances(), hall.stances(), hall.roofStances(),
            hall.minimum(), hall.maximum(), hall.centerDistance(), List.of(column)
        );
    }
}
