package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.core.api.world.WorldActionStatus;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerFarmBuilding}, first {@link VillagerFarmBuilding#preempt}: a conversation hold on a crop farmer building
 * a stored, unbuilt plot cancels its running world action or its walk to an unloaded cell through
 * Core, frees the farmer at once, submits no step while it is held, and leaves the cell to be worked
 * again; a resident with no plot job is not preempted. Also the plot's wait for an item: it goes on
 * across a park's {@code stop} and a new builder over the same database, and
 * {@link VillagerFarmPlotStore} keeps a wait and a dry mark until they are forgotten. And a built plot farmed dry:
 * its farmer wants a bucket, needs one once the village has the means, and with a water bucket in hand works
 * the plot's channel cells only ({@link VillagerDryPlotWatering}). And a plot its village cannot frame: no job while it
 * holds no frame block, even after a fresh builder reads the durable shortage; its farmers remain free until supply
 * returns. A plain block the village holds instead can become the saved frame.
 * An unfinished plot without a bucket takes the dry fallback at its retained wait threshold.
 * And a built plot a mob took frame blocks of: once told, its farmer needs the frame block and sets only those cells
 * again, a restart in between included.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerFarmBuildingTest {
    private static final VillagerFarmSites.Site SITE = new VillagerFarmSites.Site(40, 0, 64, VillagerFarmLayout.Size.SMALL);

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 4, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 6, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );

    @Test
    void completedBerryRowsUseStoredBushPositionsAndExcludeKnownPlayerCrops(final VillagerDatabase database) throws Exception {
        final VillagerFarmPlotStore store = new VillagerFarmPlotStore(database);
        final String key = this.farmer.villageKey();
        final var row = new VillagerFarmSites.Site(10, -8, 63, VillagerFarmLayout.Size.ROW);
        final var planned = new VillagerFarmSites.Site(30, -8, 63, VillagerFarmLayout.Size.ROW);
        final var wrongCrop = new VillagerFarmSites.Site(50, -8, 63, VillagerFarmLayout.Size.ROW);
        store.save(key, List.of(new VillagerFarmPlotStore.Plot(row, VillagerFarmPlotSteps.BUSH, true),
            new VillagerFarmPlotStore.Plot(planned, VillagerFarmPlotSteps.BUSH, false),
            new VillagerFarmPlotStore.Plot(wrongCrop, "minecraft:wheat", true),
            new VillagerFarmPlotStore.Plot(SITE, VillagerFarmPlotSteps.BUSH, true)));
        store.save("other-village", List.of(new VillagerFarmPlotStore.Plot(planned, VillagerFarmPlotSteps.BUSH, true)));
        final var farms = this.fieldWork();
        final var builder = this.rebuilt(database, new Cells(Optional.empty()), farms);
        final var village = VillagerResidentViews.capture(1L, this.farmer).villages().get(key);
        final var original = java.util.stream.IntStream.range(10, 19)
            .mapToObj(x -> new VillagerUnattendedGrowth.Cell(this.world.worldId(), x, 64, -8)).toList();
        assertEquals(original, builder.growableBerryRows(village), "recognized row survives restart in an unloaded chunk");
        assertEquals(18, builder.berryRows(key).size(), "gathering can still inspect real ripe bushes in unfinished rows");
        final var protectedSoil = new VillagerFarmCell(this.world.worldId(), 12, 63, -8);
        farms.playerPlant("other-village", protectedSoil);
        assertEquals(original, builder.growableBerryRows(village));
        farms.playerPlant(key, protectedSoil);
        assertEquals(original.stream().filter(cell -> cell.x() != 12).toList(), builder.growableBerryRows(village));
    }

    @Test
    void aPlotsFrameCellsAreKnownToTheWaysOut(final VillagerDatabase database) throws Exception {
        // Team-lead, 2026-11-15: a plot's frame is never a way out (VillagerOwnBlocks). SITE is 9 by 9 at 40,0, level 64.
        final VillagerFarmBuilding building = this.building(database, new Cells(Optional.of("minecraft:air")));
        final var ledger = new VillagerBarricadeLedger();
        ledger.keepIn(database, java.util.logging.Logger.getLogger("escapes"));
        final int[] barricade = {-5, 63, 2};
        final var original = new ai.epic.core.api.world.BlockCoordinate(-5, 63, 2);
        ledger.placed(this.world.worldId(), barricade, "minecraft:dirt");
        ledger.placed(java.util.UUID.randomUUID(), new int[]{31, 64, 10}, "minecraft:dirt");
        final var owned = VillagerOwnBlocks.cells(this.world.worldId(), ledger, building, village -> true).orElseThrow();
        assertTrue(owned.contains(original));
        assertTrue(owned.contains(new ai.epic.core.api.world.BlockCoordinate(40, 64, 0)));
        assertFalse(owned.contains(new ai.epic.core.api.world.BlockCoordinate(31, 64, 10)));
        assertFalse(owned.contains(new ai.epic.core.api.world.BlockCoordinate(42, 64, 2)));
        final var source = VillagerOwnBlocks.registered(ledger, building, (world, village) -> world.equals(this.world.worldId()));
        final var nearby = source.local(this.world.worldId()).orElseThrow();
        for (int y = 63; y <= 65; y++) {
            for (int x = 39; x <= 49; x++) {
                for (int z = -1; z <= 9; z++) {
                    final var cell = new ai.epic.core.api.world.BlockCoordinate(x, y, z);
                    assertEquals(owned.contains(cell), nearby.test(cell));
                }
            }
        }
        assertTrue(nearby.test(original));
        assertFalse(source.local(java.util.UUID.randomUUID()).orElseThrow().test(original));
        ledger.removed(this.world.worldId(), barricade);
        assertFalse(nearby.test(original));
        assertFalse(source.cells(this.world.worldId()).orElseThrow().contains(original));
        assertFalse(VillagerOwnBlocks.cells(this.world.worldId(), ledger, building, village -> true).orElseThrow().contains(original));
        assertTrue(owned.contains(original), "an issued grant is immutable");
        assertEquals(List.of(List.of(40, 64, 0)), building.frameCells(village -> true, 40, 64, 0, 40, 64, 0).stream()
            .map(cell -> List.of(cell[0], cell[1], cell[2])).toList(), "its corner");
        assertEquals(1, building.frameCells(village -> true, 30, 60, 4, 40, 70, 4).size(), "its west edge, reached from outside");
        assertTrue(building.frameCells(village -> true, 42, 64, 2, 46, 64, 6).isEmpty(), "its soil inside the frame");
        assertTrue(building.frameCells(village -> true, 40, 65, 0, 48, 70, 8).isEmpty(), "above its level");
        assertTrue(building.frameCells(village -> false, 40, 64, 0, 40, 64, 0).isEmpty(), "a village of another world");
    }

    @Test
    void aDrainingTreeActionLetsTheBuilderRetryTheSameCellAfterAShortRest(final VillagerDatabase database) throws Exception {
        final var builder = this.building(database, new Cells(Optional.of("minecraft:stone")));
        this.core.worldActions.decide = ignored -> ApiResult.failure(
            ApiOutcome.CONFLICT, "actor_tree_busy", "a prior native action is still draining");
        this.tick(builder, 1L, Set.of());
        final var original = this.core.worldActions.last();
        this.core.worldActions.decide = null;
        this.tick(builder, 1L + VillagerFarmBuilding.CHECK_PERIOD_TICKS, Set.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "the short rest prevents immediate retry");
        this.tick(builder, 201L, Set.of());
        assertEquals(2, this.core.worldActions.submissions.size());
        assertEquals(original.target(), this.core.worldActions.last().target(), "retry stays on the same cell");
        assertFalse(original.requestId().equals(this.core.worldActions.last().requestId()));
    }

    @Test
    void processingSuspensionLeavesTheSameFoundationCellEligible(final VillagerDatabase database) throws Exception {
        final var builder = this.building(database, new Cells(Optional.of("minecraft:stone")));
        this.core.worldActions.decide = ignored -> ApiResult.failure(
            ApiOutcome.UNAVAILABLE, "actor_body_processing_suspended", "the body is waiting for its turn");
        this.tick(builder, 1L, Set.of());
        final var original = this.core.worldActions.last();
        this.core.worldActions.decide = null;
        this.tick(builder, 1L + VillagerFarmBuilding.CHECK_PERIOD_TICKS, Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        this.tick(builder, 201L, Set.of());
        assertEquals(2, this.core.worldActions.submissions.size());
        assertEquals(original.target(), this.core.worldActions.last().target());
    }

    @Test
    void stoppingCancelsTheOutstandingNativeStep(final VillagerDatabase database) throws Exception {
        final var builder = this.building(database, new Cells(Optional.of("minecraft:stone")));
        this.tick(builder, 1L, Set.of());
        final var request = this.core.worldActions.last().requestId();
        builder.stop();
        assertEquals(List.of(request), this.core.worldActions.cancelled);
        assertTrue(builder.activeActorIds().isEmpty());
        builder.stop();
        assertEquals(List.of(request), this.core.worldActions.cancelled);
    }

    @Test
    void stoppingDoesNotCancelACompletedNativeStep(final VillagerDatabase database) throws Exception {
        final var builder = this.building(database, new Cells(Optional.of("minecraft:stone")));
        this.tick(builder, 1L, Set.of());
        this.core.worldActions.complete();
        builder.stop();
        assertTrue(this.core.worldActions.cancelled.isEmpty());
        assertTrue(builder.activeActorIds().isEmpty());
    }

    @Test
    void aPreemptCancelsTheRunningStepAndTheCellIsWorkedAgain(final VillagerDatabase database) throws Exception {
        // Stone above every cell: the first step digs it.
        final VillagerFarmBuilding building = this.building(database, new Cells(Optional.of("minecraft:stone")));
        assertFalse(building.preempt(this.farmer.actorId(), 1L), "no job yet");
        this.tick(building, 1L, Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        final WorldActionRequestId digging = this.core.worldActions.last().requestId();
        final double diggingY = this.core.worldActions.last().target().y();
        this.core.worldActions.cancelDecision = id -> ApiResult.success(new WorldActionStatus(
            id, this.farmer.actorId(), WorldActionState.FAILED, 0, "cancelled", Instant.EPOCH));

        assertTrue(building.preempt(this.farmer.actorId(), 2L));

        assertEquals(List.of(digging), this.core.worldActions.cancelled, "the dig is cancelled through Core");
        assertTrue(building.activeActorIds().isEmpty(), "the farmer is free at once");
        assertFalse(building.preempt(this.farmer.actorId(), 3L), "a second preempt finds no job");
        assertFalse(building.preempt(this.baker.actorId(), 3L), "the baker builds no plot");
        this.tick(building, 1L + VillagerFarmBuilding.CHECK_PERIOD_TICKS, Set.of(this.farmer.actorId()));
        assertEquals(1, this.core.worldActions.submissions.size(), "no step for a held farmer");
        this.tick(building, 1L + 2 * VillagerFarmBuilding.CHECK_PERIOD_TICKS, Set.of());
        assertEquals(2, this.core.worldActions.submissions.size());
        assertEquals(diggingY, this.core.worldActions.last().target().y(), "the same cell, not passed over");
    }

    @Test
    void aPreemptKeepsTheCommittingStepReservedUntilSettlement(final VillagerDatabase database) throws Exception {
        final var builder = this.building(database, new Cells(Optional.of("minecraft:stone")));
        this.tick(builder, 1L, Set.of());
        final var request = this.core.worldActions.last().requestId();
        this.core.worldActions.cancelDecision = id -> ApiResult.success(new WorldActionStatus(
            id, this.farmer.actorId(), WorldActionState.COMMITTING, 1, "committing", Instant.EPOCH));
        assertFalse(builder.preempt(this.farmer.actorId(), 2L));
        assertFalse(builder.preempt(this.farmer.actorId(), 3L));
        assertEquals(List.of(request), this.core.worldActions.cancelled);
        assertEquals(Set.of(this.farmer.actorId()), builder.activeActorIds());
        this.core.worldActions.complete();
        assertEquals(Set.of(this.farmer.actorId()), builder.settleSteps(4L));
        assertTrue(builder.activeActorIds().isEmpty());
    }

    @Test
    void anExpiredCommittingStepKeepsItsFarmerUntilTheOriginalCompletes(final VillagerDatabase database) throws Exception {
        final var builder = this.building(database, new Cells(Optional.of("minecraft:stone")));
        this.tick(builder, 1L, Set.of());
        final var request = this.core.worldActions.last().requestId();
        this.core.worldActions.cancelDecision = id -> ApiResult.success(new WorldActionStatus(
            id, this.farmer.actorId(), WorldActionState.COMMITTING, 1, "committing", Instant.EPOCH));
        final long deadline = 1 + VillagerFarmBuilding.STEP_TIMEOUT_TICKS;
        assertTrue(builder.settleSteps(deadline).isEmpty());
        assertEquals(Set.of(this.farmer.actorId()), builder.activeActorIds());
        assertTrue(builder.settleSteps(deadline + 1).isEmpty());
        assertEquals(List.of(request), this.core.worldActions.cancelled, "the retry is bounded");
        assertEquals(1, this.core.worldActions.submissions.size());
        this.core.worldActions.complete();
        assertEquals(Set.of(this.farmer.actorId()), builder.settleSteps(deadline + 2));
        assertTrue(builder.activeActorIds().isEmpty());
    }

    @Test
    void anExpiredCancelledStepReleasesItsFarmer(final VillagerDatabase database) throws Exception {
        final var builder = this.building(database, new Cells(Optional.of("minecraft:stone")));
        this.tick(builder, 1L, Set.of());
        final var request = this.core.worldActions.last().requestId();
        this.core.worldActions.cancelDecision = id -> ApiResult.success(new WorldActionStatus(
            id, this.farmer.actorId(), WorldActionState.FAILED, 0, "cancelled", Instant.EPOCH));
        assertTrue(builder.settleSteps(1 + VillagerFarmBuilding.STEP_TIMEOUT_TICKS).isEmpty());
        assertEquals(List.of(request), this.core.worldActions.cancelled);
        assertTrue(builder.activeActorIds().isEmpty());
    }

    @Test
    void aPlotFieldWorkKeptWaitingTwoMinutesGetsItsFarmer(final VillagerDatabase database) throws Exception {
        // Minds, as director, 2026-11-15, from the one-day watch: every village's plot waited on a farmer at field work.
        final VillagerFarmBuilding building = this.building(database, new Cells(Optional.empty()));
        final Set<ai.epic.core.api.actor.ActorId> working = Set.of(this.farmer.actorId());
        building.tick(1L, VillagerResidentViews.capture(1L, this.farmer, this.baker), Set.of(), Map.of("field work", working));
        assertTrue(building.plotTurn().isEmpty(), "not yet");
        final long later = 1L + VillagerFarmBuilding.PLOT_TURN_TICKS + VillagerFarmBuilding.CHECK_PERIOD_TICKS;
        building.tick(later, VillagerResidentViews.capture(later, this.farmer, this.baker), Set.of(), Map.of("field work", working));
        assertEquals(Set.of(this.farmer.actorId()), building.plotTurn(), "field work lets it go after its step");
        final long free = later + VillagerFarmBuilding.CHECK_PERIOD_TICKS;
        building.tick(free, VillagerResidentViews.capture(free, this.farmer, this.baker), Set.of(), Map.of());
        assertEquals(Set.of(this.farmer.actorId()), building.activeActorIds(), "free again, it goes to the plot");
        assertTrue(building.plotTurn().isEmpty());
    }

    @Test
    void aTradeBetweenFieldSessionsDoesNotRestartAnUnbuiltPlotsWait(final VillagerDatabase database) throws Exception {
        final VillagerFarmBuilding building = this.building(database, new Cells(Optional.empty()));
        final var farmerIds = Set.of(this.farmer.actorId());
        building.tick(1L, VillagerResidentViews.capture(1L, this.farmer, this.baker), Set.of(), Map.of("field work", farmerIds));
        final long trade = 1L + VillagerFarmBuilding.CHECK_PERIOD_TICKS;
        building.tick(trade, VillagerResidentViews.capture(trade, this.farmer, this.baker), Set.of(), Map.of("trade", farmerIds));
        assertTrue(building.plotTurn().isEmpty());
        assertTrue(building.activeActorIds().isEmpty());

        final long due = 1L + VillagerFarmBuilding.PLOT_TURN_TICKS + VillagerFarmBuilding.CHECK_PERIOD_TICKS;
        building.tick(due, VillagerResidentViews.capture(due, this.farmer, this.baker), Set.of(), Map.of("field work", farmerIds));
        assertEquals(farmerIds, building.plotTurn());
        assertTrue(building.activeActorIds().isEmpty(), "the current field action keeps its owner");
        final long free = due + VillagerFarmBuilding.CHECK_PERIOD_TICKS;
        building.tick(free, VillagerResidentViews.capture(free, this.farmer, this.baker), Set.of(), Map.of());
        assertEquals(farmerIds, building.activeActorIds());
        assertTrue(building.plotTurn().isEmpty());
    }

    @Test
    void aPreemptCancelsTheWalkToAnUnloadedPlot(final VillagerDatabase database) throws Exception {
        final VillagerFarmBuilding building = this.building(database, new Cells(Optional.empty()));
        this.tick(building, 1L, Set.of());
        final NavigationRequestId walk = List.copyOf(this.core.navigation.requests.keySet()).getLast();
        assertEquals(Set.of(this.farmer.actorId()), building.activeActorIds());

        assertTrue(building.preempt(this.farmer.actorId(), 2L));

        assertEquals(List.of(walk), this.core.navigation.cancelled);
        assertTrue(building.activeActorIds().isEmpty());
        assertTrue(this.core.worldActions.cancelled.isEmpty());
    }

    @Test
    void aPlotThatLacksAMaterialIsNotWalkedToAgainUntilItsFarmerCarriesIt(final VillagerDatabase database) throws Exception {
        final java.util.concurrent.atomic.AtomicBoolean loaded = new java.util.concurrent.atomic.AtomicBoolean(true);
        final VillagerFarmPlotSteps.Cells cells = new VillagerFarmPlotSteps.Cells() {
            @Override
            public Optional<String> blockData(final World cellWorld, final int x, final int y, final int z) {
                return loaded.get() ? Optional.of("minecraft:air") : Optional.empty();
            }

            @Override
            public Optional<Integer> topY(final World cellWorld, final int x, final int z) {
                return loaded.get() ? Optional.of(70) : Optional.empty();
            }
        };
        new VillagerFarmPlotStore(database).save("village-a", List.of(new VillagerFarmPlotStore.Plot(SITE, "minecraft:wheat", false)));
        final VillagerFarmWorkCoordinator farms = new VillagerFarmWorkCoordinator(
            this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            new VillagerFarmPlotSurvey((w, center, radius) -> List.of(),
                (w, cell) -> new VillagerFarmPlotSurvey.FieldState(false, false, Optional.empty(), false, false)),
            new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null), Instant::now,
            resident -> false, resident -> { }, Logger.getLogger("test")
        );
        final VillagerFarmBuilding building = new VillagerFarmBuilding(
            this.core.survey, this.core.navigation, this.core.outcomes(), this.core.worldActions, this.core.inventory,
            this.core.workOutcomes(), cells, key -> Optional.empty(), farms, new VillagerFarmPlotStore(database), village -> "minecraft:plains",
            resident -> { }, Instant::now, Logger.getLogger("test")
        );
        // At the plot, loaded, its first step lacks something the farmer does not carry.
        this.tick(building, 1L, Set.of());
        final List<ai.epic.villagers.api.VillagerWish> wished = building.wishes(this.farmer.actorId());
        assertFalse(wished.isEmpty(), "it asks for what the plot lacks");
        assertTrue(this.core.navigation.requests.isEmpty());

        // Taken elsewhere, the plot's ground unloads. It is not walked back to for the same lack.
        loaded.set(false);
        for (long tick = 1L; tick <= 5L; tick++) {
            this.tick(building, 1L + tick * VillagerFarmBuilding.CHECK_PERIOD_TICKS, Set.of());
        }
        assertTrue(this.core.navigation.requests.isEmpty(), "no walk to find the same thing missing");
        assertFalse(building.wishes(this.farmer.actorId()).isEmpty(), "the wish stands");

        // Carrying it, the farmer walks to its plot again.
        wished.getFirst().accepted().forEach(item -> this.core.inventory.carry(this.farmer.actorId(), item.value(), 16));
        this.tick(building, 1L + 7 * VillagerFarmBuilding.CHECK_PERIOD_TICKS, Set.of());
        assertEquals(1, this.core.navigation.requests.size());
    }

    @Test
    void aPlotsWaitForAnItemSurvivesAParkAndARestart(final VillagerDatabase database) throws Exception {
        // Every cell reads as air, so the first step fills below with dirt the farmer does not carry.
        final VillagerFarmBuilding first = this.building(database, new Cells(Optional.of("minecraft:air")));
        this.tick(first, 1L, Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "the farmer lacks the item, so nothing is submitted");
        final long most = VillagerFarmBuilding.WAIT_TICKS - 2 * VillagerFarmBuilding.CHECK_PERIOD_TICKS;
        this.tick(first, 1L + most, Set.of());
        assertTrue(first.plotFarmers(VillagerResidentViews.capture(1L, this.farmer, this.baker)).contains(this.farmer.actorId()));
        first.stop();

        // A new instance over the same database, its ticks starting again: the wait goes on where it was.
        final VillagerFarmBuilding second = this.rebuilt(database, new Cells(Optional.of("minecraft:air")));
        this.tick(second, 1L, Set.of());
        assertTrue(second.plotFarmers(VillagerResidentViews.capture(1L, this.farmer, this.baker)).contains(this.farmer.actorId()));
        this.tick(second, 1L + 3 * VillagerFarmBuilding.CHECK_PERIOD_TICKS, Set.of());
        assertFalse(second.plotFarmers(VillagerResidentViews.capture(1L, this.farmer, this.baker)).contains(this.farmer.actorId()),
            "ten minutes in all: the plot steps aside");
        assertTrue(new VillagerFarmPlotStore(database).loadWaits().isEmpty(), "a wait that ended keeps no row");
    }

    @Test
    void anUnfinishedPlotWithoutABucketSwitchesToDryAtTheSavedThreshold(final VillagerDatabase database) throws Exception {
        final var store = new VillagerFarmPlotStore(database);
        final String village = this.farmer.villageKey();
        final String plot = VillagerFarmBuilding.siteKey(village, SITE);
        store.save(village, List.of(new VillagerFarmPlotStore.Plot(SITE, "minecraft:wheat", false)));
        store.saveFrame(plot, "minecraft:oak_log");
        store.saveWait(plot, new VillagerFarmPlotStore.Wait(9_000L, false));
        final var layout = VillagerFarmLayout.cells(SITE.minX(), SITE.minZ(), SITE.size());
        final var builder = this.rebuilt(database, new VillagerFarmPlotSteps.Cells() {
            @Override public Optional<String> blockData(final World world, final int x, final int y, final int z) {
                if (y < SITE.level()) return Optional.of("minecraft:dirt");
                if (y > SITE.level()) return Optional.of("minecraft:air");
                return Optional.of(layout.stream().filter(cell -> cell.x() == x && cell.z() == z)
                    .findFirst().map(cell -> switch (cell.role()) {
                        case FRAME -> "minecraft:oak_log";
                        case SOIL -> "minecraft:farmland";
                        default -> "minecraft:air";
                    }).orElse("minecraft:air"));
            }

            @Override public Optional<Integer> topY(final World world, final int x, final int z) {
                return Optional.of(SITE.level());
            }
        });
        this.tick(builder, 1L, Set.of());
        assertTrue(builder.wishes(this.farmer.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(VillagerFarmBuilding.WATER_BUCKET)));
        this.tick(builder, 2_961L, Set.of());
        assertFalse(store.loadWaits().get(plot).dry());
        this.tick(builder, 3_001L, Set.of());
        assertEquals(new VillagerFarmPlotStore.Wait(0L, true), store.loadWaits().get(plot));
        assertTrue(this.core.worldActions.submissions.isEmpty(), "the dry transition submits no water operation");
    }

    @Test
    void aPlotItsVillageCannotFrameStartsNoJobUntilTheFrameBlockIsHeld(final VillagerDatabase database) throws Exception {
        // Minds, 2026-11-13: Sandwall's farmer sat at a plot waiting on sandstone, 135 blocks from the hoe meant for her.
        final VillagerFarmPlotSteps.Cells cells = new VillagerFarmPlotSteps.Cells() {
            @Override
            public Optional<String> blockData(final World cellWorld, final int x, final int y, final int z) {
                return Optional.of(y >= SITE.level() ? "minecraft:air" : "minecraft:dirt");
            }

            @Override
            public Optional<Integer> topY(final World cellWorld, final int x, final int z) {
                return Optional.of(SITE.level() - 1);
            }
        };
        final VillagerFarmBuilding building = this.building(database, new Cells(Optional.of("minecraft:air")));
        final VillagerFarmBuilding framed = this.rebuilt(database, cells);
        framed.frameStock((village, item) -> false);
        this.tick(framed, 1L, Set.of());
        assertEquals(List.of("minecraft:oak_log"), framed.wishes(this.farmer.actorId()).stream()
            .flatMap(wish -> wish.accepted().stream()).map(ai.epic.core.api.inventory.ItemKey::value).distinct().limit(1).toList(), "a frame cell needs its log");
        this.tick(framed, 1L + VillagerFarmBuilding.WAIT_TICKS, Set.of());
        assertTrue(framed.frameWait("village-a").isPresent(), "it waited in vain: the plan says so");

        // Start a fresh coordinator over the durable wait, with no old in-memory cooldown or job.
        framed.stop();
        final var restarted = this.rebuilt(database, cells);
        restarted.frameStock((village, item) -> false);
        final int asked = this.core.worldActions.submissions.size() + this.core.navigation.submissions.size();
        this.tick(restarted, 1L, Set.of());
        assertTrue(restarted.frameWait("village-a").isPresent());
        assertEquals(asked, this.core.worldActions.submissions.size() + this.core.navigation.submissions.size(), "no step, no walk");
        assertTrue(restarted.activeActorIds().isEmpty());
        assertFalse(restarted.plotFarmers(VillagerResidentViews.capture(1L, this.farmer, this.baker)).contains(this.farmer.actorId()));

        // A log in a pocket: the same plot becomes work again and the durable shortage clears.
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 4);
        final long resumed = 1L + VillagerFarmBuilding.CHECK_PERIOD_TICKS;
        this.tick(restarted, resumed, Set.of());
        assertTrue(restarted.frameWait("village-a").isEmpty());
        assertTrue(new VillagerFarmPlotStore(database).loadFrameWaitRecords().isEmpty());
        assertTrue(restarted.plotFarmers(VillagerResidentViews.capture(resumed, this.farmer, this.baker)).contains(this.farmer.actorId()));
        restarted.stop();
        building.stop();
    }

    @Test
    void aPlotItsVillageCannotFrameIsFramedWithAPlainBlockItHoldsAndKeepsIt(final VillagerDatabase database) throws Exception {
        // "Another plain block". The farmer waited in vain for its oak log; the village holds dirt.
        final VillagerFarmPlotSteps.Cells cells = new VillagerFarmPlotSteps.Cells() {
            @Override
            public Optional<String> blockData(final World cellWorld, final int x, final int y, final int z) {
                return Optional.of(y >= SITE.level() ? "minecraft:air" : "minecraft:dirt");
            }

            @Override
            public Optional<Integer> topY(final World cellWorld, final int x, final int z) {
                return Optional.of(SITE.level() - 1);
            }
        };
        this.building(database, new Cells(Optional.of("minecraft:air"))).stop();
        final VillagerFarmBuilding framed = this.rebuilt(database, cells);
        framed.frameStock((village, item) -> false);
        this.tick(framed, 1L, Set.of());
        this.tick(framed, 1L + VillagerFarmBuilding.WAIT_TICKS, Set.of());
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 32);
        final long after = 1L + VillagerFarmBuilding.WAIT_TICKS + VillagerFarmBuilding.STALL_TICKS + VillagerFarmBuilding.CHECK_PERIOD_TICKS;
        this.tick(framed, after, Set.of());
        assertTrue(framed.frameWait("village-a").isEmpty(), "framed with dirt: nothing to wait for");
        assertTrue(framed.wishes(this.farmer.actorId()).stream().anyMatch(wish -> wish.accepted().stream()
            .anyMatch(item -> item.value().equals("minecraft:dirt"))), "the farmer asks for dirt for the frame");
        assertEquals(List.of("minecraft:dirt"), List.copyOf(new VillagerFarmPlotStore(database).loadFrames().values()), "kept for a restart");
    }

    @Test
    void thePlotThatTimedOutKeepsItsFallbackWhileTheFarmerRotatesToAnother(final VillagerDatabase database) throws Exception {
        final String key = this.farmer.villageKey();
        final var store = new VillagerFarmPlotStore(database);
        final var sibling = new VillagerFarmSites.Site(64, 0, SITE.level(), VillagerFarmLayout.Size.LARGE);
        final String originalKey = VillagerFarmBuilding.siteKey(key, SITE);
        final String siblingKey = VillagerFarmBuilding.siteKey(key, sibling);
        store.save(key, List.of(new VillagerFarmPlotStore.Plot(SITE, "minecraft:wheat", false),
            new VillagerFarmPlotStore.Plot(sibling, "minecraft:wheat", false)));
        store.saveFrame(siblingKey, "minecraft:coarse_dirt");
        store.saveWait(originalKey, new VillagerFarmPlotStore.Wait(10_960L, false));
        final VillagerFarmPlotSteps.Cells cells = new VillagerFarmPlotSteps.Cells() {
            @Override public Optional<String> blockData(final World world, final int x, final int y, final int z) {
                return Optional.of(y >= SITE.level() ? "minecraft:air" : "minecraft:dirt");
            }
            @Override public Optional<Integer> topY(final World world, final int x, final int z) {
                return Optional.of(SITE.level() - 1);
            }
        };
        final var building = this.rebuilt(database, cells);
        building.frameStock((village, item) -> false);
        // A whole frame's worth: a plain block the village holds fewer of is passed over.
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 32);
        this.tick(building, 1, Set.of());
        final long timeout = 1 + VillagerFarmBuilding.WAIT_TICKS - 10_960L;
        this.tick(building, timeout, Set.of());
        assertTrue(building.frameWait(key).isPresent());
        this.tick(building, timeout + VillagerFarmBuilding.CHECK_PERIOD_TICKS, Set.of());
        assertEquals(Map.of(originalKey, "minecraft:dirt", siblingKey, "minecraft:coarse_dirt"), store.loadFrames());
        assertTrue(building.frameWait(key).isEmpty());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "a material decision does not place a block");
    }

    @Test
    void aPlotWaitingOnItsOwnLogIsFramedWithAnotherLogItsVillageHolds(final VillagerDatabase database) throws Exception {
        // Live 2026-11-15: the 775 village's plot waited for acacia logs while its chests held other logs at their cap.
        final VillagerFarmPlotSteps.Cells cells = new VillagerFarmPlotSteps.Cells() {
            @Override
            public Optional<String> blockData(final World cellWorld, final int x, final int y, final int z) {
                return Optional.of(y >= SITE.level() ? "minecraft:air" : "minecraft:dirt");
            }

            @Override
            public Optional<Integer> topY(final World cellWorld, final int x, final int z) {
                return Optional.of(SITE.level() - 1);
            }
        };
        this.building(database, new Cells(Optional.of("minecraft:air"))).stop();
        final VillagerFarmBuilding framed = this.rebuilt(database, cells);
        framed.frameStock((village, item) -> false);
        this.tick(framed, 1L, Set.of());
        this.tick(framed, 1L + VillagerFarmBuilding.WAIT_TICKS, Set.of());
        this.core.inventory.carry(this.baker.actorId(), "minecraft:spruce_log", 32);
        final long after = 1L + VillagerFarmBuilding.WAIT_TICKS + VillagerFarmBuilding.STALL_TICKS + VillagerFarmBuilding.CHECK_PERIOD_TICKS;
        this.tick(framed, after, Set.of());
        assertTrue(framed.frameWait("village-a").isEmpty(), "framed with spruce: nothing to wait for");
        assertEquals(List.of("minecraft:spruce_log"), List.copyOf(new VillagerFarmPlotStore(database).loadFrames().values()));
    }

    @Test
    void thePlanSaysWhatAnUnbuiltPlotStillLacks(final VillagerDatabase database) throws Exception {
        // Minds' scout, 2026-11-14: nothing said how much dirt Sandwall's plots would take.
        final VillagerFarmPlotSteps.Cells cells = new VillagerFarmPlotSteps.Cells() {
            @Override
            public Optional<String> blockData(final World cellWorld, final int x, final int y, final int z) {
                return Optional.of(y >= SITE.level() ? "minecraft:air" : "minecraft:sand");
            }

            @Override
            public Optional<Integer> topY(final World cellWorld, final int x, final int z) {
                return Optional.of(SITE.level() - 1);
            }
        };
        this.building(database, new Cells(Optional.of("minecraft:air"))).stop();
        final VillagerFarmBuilding plotted = this.rebuilt(database, cells);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.farmer, this.baker);
        final List<String> lines = plotted.plotsLack(capture.villages().values().iterator().next());
        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().contains("minecraft:oak_log=") && lines.getFirst().contains("minecraft:dirt="), lines.getFirst());
    }

    @Test
    void theStoreKeepsAWaitAndADryPlotUntilForgotten(final VillagerDatabase database) throws Exception {
        final VillagerFarmPlotStore store = new VillagerFarmPlotStore(database);
        store.saveWait("village-a|0,0", new VillagerFarmPlotStore.Wait(7_000L, false));
        store.saveWait("village-a|16,0", new VillagerFarmPlotStore.Wait(0L, true));
        store.saveWait("village-a|0,0", new VillagerFarmPlotStore.Wait(8_000L, false));
        assertEquals(Map.of("village-a|0,0", new VillagerFarmPlotStore.Wait(8_000L, false),
            "village-a|16,0", new VillagerFarmPlotStore.Wait(0L, true)), new VillagerFarmPlotStore(database).loadWaits());
        store.forgetWait("village-a|0,0");
        assertEquals(Set.of("village-a|16,0"), store.loadWaits().keySet());
    }

    @Test
    void aVillageWithNoCropFarmerHasItsStandInBuildThePlot(final VillagerDatabase database) throws Exception {
        final VillagerFarmBuilding building = this.building(database, new Cells(Optional.of("minecraft:air")));
        assertEquals(Set.of(this.farmer.actorId()), building.plotFarmers(VillagerResidentViews.capture(1L, this.farmer, this.baker)));
        // With the farmer gone, the village's stand-in farmer has the plot: of its civilians, the one the
        // stand-in rule names once a stand-in crafter and miner are taken.
        final List<VillagerResidentView> others = new java.util.ArrayList<>();
        for (int bed = 8; bed <= 14; bed += 2) {
            others.add(VillagerResidentViews.view(this.world, bed, "shepherd", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false));
        }
        final VillagerResidentCapture left = VillagerResidentViews.capture(1L, others.toArray(VillagerResidentView[]::new));
        final List<VillagerResidentView> standIn = others.stream().filter(view -> VillagerFarmWorkCoordinator.farms(view, left)).toList();
        assertEquals(1, standIn.size(), "one stand-in farmer in a village with no crop farmer");
        assertEquals(Set.of(standIn.getFirst().actorId()), building.plotFarmers(left));
    }

    @Test
    void aBuiltPlotFarmedDryIsWateredOnceItsFarmerCarriesABucket(final VillagerDatabase database) throws Exception {
        // Built, every cell dirt: the channel holds no water, and there is none around to fill a bucket from.
        new VillagerFarmPlotStore(database).save("village-a", List.of(new VillagerFarmPlotStore.Plot(SITE, "minecraft:wheat", true)));
        final VillagerFarmBuilding building = this.rebuilt(database, new Cells(Optional.of("minecraft:dirt")));
        final java.util.concurrent.atomic.AtomicBoolean iron = new java.util.concurrent.atomic.AtomicBoolean();
        building.bucketMeans(village -> iron.get());
        long tick = 1L;
        this.tick(building, tick, Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "nothing is dug without a bucket");
        assertEquals(List.of(ai.epic.villagers.api.VillagerWishKind.WANT),
            building.wishes(this.farmer.actorId()).stream().map(ai.epic.villagers.api.VillagerWish::kind).toList(),
            "with no iron in the chests a bucket is only wanted, so no crafter takes it");

        iron.set(true);
        tick += VillagerDryPlotWatering.CHECK_TICKS;
        this.tick(building, tick, Set.of());
        assertEquals(List.of(ai.epic.villagers.api.VillagerWishKind.NEED),
            building.wishes(this.farmer.actorId()).stream().map(ai.epic.villagers.api.VillagerWish::kind).toList());

        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bucket", 1);
        tick += VillagerDryPlotWatering.CHECK_TICKS;
        this.tick(building, tick, Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "an empty bucket and no water to fill it: the plot stays dry");

        this.core.inventory.carry(this.farmer.actorId(), "minecraft:water_bucket", 1);
        tick += VillagerDryPlotWatering.CHECK_TICKS;
        this.tick(building, tick, Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind(), "the channel is cleared first");
        final int x = (int) Math.floor(this.core.worldActions.last().target().x());
        final int z = (int) Math.floor(this.core.worldActions.last().target().z());
        assertTrue(VillagerFarmLayout.cells(SITE.minX(), SITE.minZ(), SITE.size()).stream()
            .anyMatch(cell -> cell.role() == VillagerFarmLayout.Role.WATER && cell.x() == x && cell.z() == z),
            "only a channel cell is worked, not the frame or the soil: " + x + "," + z);
    }

    @Test
    void aDryPlotWaitsForTheFarmerWithTheUsableBucket(final VillagerDatabase database) throws Exception {
        new VillagerFarmPlotStore(database).save("village-a", List.of(new VillagerFarmPlotStore.Plot(SITE, "minecraft:wheat", true)));
        final var second = VillagerResidentViews.view(this.world, 5, "farmer",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var building = this.rebuilt(database, new Cells(Optional.of("minecraft:dirt")));
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bucket", 1);
        this.core.inventory.carry(second.actorId(), "minecraft:water_bucket", 1);
        building.tick(1L, VillagerResidentViews.capture(1L, this.farmer, second),
            Set.of(), Map.of("other work", Set.of(second.actorId())));
        assertTrue(this.core.worldActions.submissions.isEmpty(), "an empty bucket cannot claim the dry plot");

        final long tick = 1L + VillagerFarmBuilding.CHECK_PERIOD_TICKS;
        building.tick(tick, VillagerResidentViews.capture(tick, this.farmer, second), Set.of(), Map.of());
        assertEquals(second.actorId(), this.core.worldActions.last().actorId());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
    }

    @Test
    void aBuiltPlotsFrameAMobRemovedIsSetAgainAndNothingElseOfThePlotIsWorked(final VillagerDatabase database) throws Exception {
        // "All the village built": "plot frames". A built plot is not read again by itself.
        new VillagerFarmPlotStore(database).save("village-a", List.of(new VillagerFarmPlotStore.Plot(SITE, "minecraft:wheat", true)));
        final Map<String, String> blocks = new java.util.HashMap<>();
        final List<VillagerFarmLayout.Cell> layout = VillagerFarmLayout.cells(SITE.minX(), SITE.minZ(), SITE.size());
        for (VillagerFarmLayout.Cell cell : layout) {
            blocks.put(cell.x() + "," + SITE.level() + "," + cell.z(), switch (cell.role()) {
                case FRAME -> "minecraft:oak_log[axis=y]";
                case WATER -> "minecraft:water[level=0]";
                default -> "minecraft:farmland[moisture=7]";
            });
            if (cell.role() == VillagerFarmLayout.Role.SOIL) {
                blocks.put(cell.x() + "," + (SITE.level() + 1) + "," + cell.z(), "minecraft:wheat[age=3]");
            }
        }
        final VillagerFarmPlotSteps.Cells cells = new Mapped(blocks, SITE.level());
        final VillagerFarmBuilding building = this.rebuilt(database, cells);
        final var village = VillagerResidentViews.capture(1L, this.farmer, this.baker).villages().get("village-a");
        // The blast takes two frame blocks and a soil cell with its crop.
        final VillagerFarmLayout.Cell soil = layout.stream().filter(cell -> cell.role() == VillagerFarmLayout.Role.SOIL).findFirst().orElseThrow();
        blocks.remove("40,64,0");
        blocks.remove("41,64,0");
        blocks.remove(soil.x() + ",64," + soil.z());
        blocks.remove(soil.x() + ",65," + soil.z());
        long tick = 1L;
        this.tick(building, tick, Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "a built plot is not read again by itself");

        building.framesDamaged(village, List.of(new VillagerVillagePlans.Missing(40, 63, 0, "minecraft:oak_log[axis=y]"),
            new VillagerVillagePlans.Missing(40, 64, 0, "minecraft:cobblestone"),
            new VillagerVillagePlans.Missing(soil.x(), 64, soil.z(), "minecraft:farmland[moisture=7]")));
        tick += VillagerFarmBuilding.CHECK_PERIOD_TICKS;
        this.tick(building, tick, Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty() && building.wishes(this.farmer.actorId()).isEmpty(),
            "a block under the frame, one that was not the frame's own and a soil cell do not open the plot again");

        building.framesDamaged(village, List.of(new VillagerVillagePlans.Missing(40, 64, 0, "minecraft:oak_log[axis=y]"),
            new VillagerVillagePlans.Missing(41, 64, 0, "minecraft:oak_log[axis=y]")));
        tick += VillagerFarmBuilding.CHECK_PERIOD_TICKS;
        this.tick(building, tick, Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "nothing is placed from nothing");
        assertTrue(building.wishes(this.farmer.actorId()).stream().anyMatch(wish -> wish.kind() == ai.epic.villagers.api.VillagerWishKind.NEED
            && wish.accepted().stream().anyMatch(item -> item.value().equals("minecraft:oak_log"))), "the farmer needs the plot's frame block");

        // A restart before the frame block came: the plot is still one to frame again.
        building.stop();
        assertEquals(Set.of("village-a|40,0"), new VillagerFarmPlotStore(database).loadReframes());
        final VillagerFarmBuilding restarted = this.rebuilt(database, cells);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:oak_log", 2);
        final List<String> placed = new java.util.ArrayList<>();
        for (int step = 0; step < 6; step++) {
            tick += VillagerFarmBuilding.CHECK_PERIOD_TICKS;
            final int before = this.core.worldActions.submissions.size();
            this.tick(restarted, tick, Set.of());
            if (this.core.worldActions.submissions.size() == before) {
                continue;
            }
            final var sent = this.core.worldActions.last();
            assertEquals(WorldActionKind.PLACE_BLOCK, sent.kind());
            assertEquals(Optional.of(new ai.epic.core.api.inventory.ItemKey("minecraft:oak_log")), sent.carriedItem());
            final String at = (int) Math.floor(sent.target().x()) + "," + (int) Math.floor(sent.target().y()) + "," + (int) Math.floor(sent.target().z());
            placed.add(at);
            blocks.put(at, "minecraft:oak_log[axis=y]");
            this.core.worldActions.complete();
        }
        assertEquals(List.of("40,64,0", "41,64,0"), placed, "both frame blocks and nothing else: the soil cell and its crop are the field's");
        assertFalse(blocks.containsKey(soil.x() + ",64," + soil.z()));
        assertTrue(new VillagerFarmPlotStore(database).loadReframes().isEmpty(), "framed again, it is forgotten");
    }

    @Test
    void aPlotStillToBuildComesBeforeABuiltPlotToFrameAgain(final VillagerDatabase database) throws Exception {
        // Food first: the built plot's lost frame block waits while the village has a plot to build.
        final VillagerFarmSites.Site next = new VillagerFarmSites.Site(60, 0, 64, VillagerFarmLayout.Size.SMALL);
        new VillagerFarmPlotStore(database).save("village-a", List.of(new VillagerFarmPlotStore.Plot(SITE, "minecraft:wheat", true),
            new VillagerFarmPlotStore.Plot(next, "minecraft:wheat", false)));
        final VillagerFarmBuilding building = this.rebuilt(database, new Mapped(Map.of(), SITE.level()));
        final var village = VillagerResidentViews.capture(1L, this.farmer, this.baker).villages().get("village-a");
        building.framesDamaged(village, List.of(new VillagerVillagePlans.Missing(40, 64, 0, "minecraft:oak_log[axis=y]")));
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:oak_log", 4);
        this.tick(building, 1L, Set.of());
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(60.0D, Math.floor(this.core.worldActions.last().target().x()), "the unbuilt plot's first frame cell, not the built plot's");
    }

    @Test
    void aBuiltPlotAtWaterThatLostItsCornerFrameIsFramedAgainAndNotDropped(final VillagerDatabase database) throws Exception {
        // An unbuilt plot at water whose corner frame is not set and whose water no longer holds is dropped and laid out
        // again; a built one that a blast took that corner of, and the water beside its mouth, must not be.
        final VillagerFarmSites.Site site = new VillagerFarmSites.Site(40, 0, 64, VillagerFarmLayout.Size.INLET_NORTH);
        new VillagerFarmPlotStore(database).save("village-a", List.of(new VillagerFarmPlotStore.Plot(site, "minecraft:wheat", true)));
        final Map<String, String> blocks = new java.util.HashMap<>();
        for (VillagerFarmLayout.Cell cell : VillagerFarmLayout.cells(site.minX(), site.minZ(), site.size())) {
            blocks.put(cell.x() + "," + site.level() + "," + cell.z(), switch (cell.role()) {
                case FRAME -> "minecraft:oak_log[axis=y]";
                case FLOW, MOUTH -> "minecraft:water[level=1]";
                default -> "minecraft:farmland[moisture=7]";
            });
        }
        final VillagerFarmBuilding building = this.rebuilt(database, new Mapped(blocks, site.level()));
        building.waterPlaces().readGround((groundWorld, x, z) -> Optional.of(new VillagerFarmSites.Ground(63, "minecraft:dirt", true, false)));
        final var village = VillagerResidentViews.capture(1L, this.farmer, this.baker).villages().get("village-a");
        assertEquals(Optional.of(false), building.waterPlaces().holds(village, site), "no still water stands beside its mouth any more");
        blocks.remove("40,64,0");
        building.framesDamaged(village, List.of(new VillagerVillagePlans.Missing(40, 64, 0, "minecraft:oak_log[axis=y]")));
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:oak_log", 1);
        this.tick(building, 1L, Set.of());
        org.junit.jupiter.api.Assertions.assertArrayEquals(new int[] {1, 1}, building.plotCounts("village-a"), "the built plot stays on record");
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(List.of(40.0D, 64.0D, 0.0D), List.of(Math.floor(this.core.worldActions.last().target().x()),
            Math.floor(this.core.worldActions.last().target().y()), Math.floor(this.core.worldActions.last().target().z())));
    }

    private void tick(final VillagerFarmBuilding building, final long tick, final Set<ai.epic.core.api.actor.ActorId> held) {
        building.tick(tick, VillagerResidentViews.capture(tick, this.farmer, this.baker), Set.of(), Map.of("conversation", held));
    }

    private VillagerFarmBuilding building(final VillagerDatabase database, final Cells cells) throws Exception {
        new VillagerFarmPlotStore(database).save("village-a", List.of(new VillagerFarmPlotStore.Plot(SITE, "minecraft:wheat", false)));
        return this.rebuilt(database, cells);
    }

    /** A new plot builder over what the database already holds, as after a restart. */
    private VillagerFarmBuilding rebuilt(final VillagerDatabase database, final VillagerFarmPlotSteps.Cells cells) throws Exception {
        return this.rebuilt(database, cells, this.fieldWork());
    }

    private VillagerFarmWorkCoordinator fieldWork() {
        return new VillagerFarmWorkCoordinator(
            this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            new VillagerFarmPlotSurvey((w, center, radius) -> List.of(),
                (w, cell) -> new VillagerFarmPlotSurvey.FieldState(false, false, Optional.empty(), false, false)),
            new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null), Instant::now,
            resident -> false, resident -> { }, Logger.getLogger("test")
        );
    }

    private VillagerFarmBuilding rebuilt(final VillagerDatabase database, final VillagerFarmPlotSteps.Cells cells,
        final VillagerFarmWorkCoordinator farms) {
        final VillagerFarmPlotStore store = new VillagerFarmPlotStore(database);
        return new VillagerFarmBuilding(
            this.core.survey, this.core.navigation, this.core.outcomes(), this.core.worldActions, this.core.inventory,
            this.core.workOutcomes(), cells, key -> Optional.empty(), farms, store, village -> "minecraft:plains",
            resident -> { }, Instant::now, Logger.getLogger("test")
        );
    }

    /** Reads the blocks given by {@code x,y,z}; any other cell is dirt below the level and air from it up. */
    private record Mapped(Map<String, String> blocks, int level) implements VillagerFarmPlotSteps.Cells {
        @Override
        public Optional<String> blockData(final World cellWorld, final int x, final int y, final int z) {
            return Optional.of(this.blocks.getOrDefault(x + "," + y + "," + z, y < this.level ? "minecraft:dirt" : "minecraft:air"));
        }

        @Override
        public Optional<Integer> topY(final World cellWorld, final int x, final int z) {
            return Optional.of(this.level);
        }
    }

    /** Every cell reads as the given block, or every chunk as unloaded. */
    private record Cells(Optional<String> block) implements VillagerFarmPlotSteps.Cells {
        @Override
        public Optional<String> blockData(final World cellWorld, final int x, final int y, final int z) {
            return this.block;
        }

        @Override
        public Optional<Integer> topY(final World cellWorld, final int x, final int z) {
            return this.block.map(ignored -> 70);
        }
    }
}
