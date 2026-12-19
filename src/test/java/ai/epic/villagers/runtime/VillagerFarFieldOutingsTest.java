package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.navigation.NavigationFailureReason;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerFarFieldOutings} as {@link VillagerFarmWorkCoordinator} drives it, over the Core
 * navigation double: a farmer with no work it can read is walked out to its village's nearest plot that is not loaded
 * and counted as driven by field work; once there it is planned for from the cells now loaded, without its idle wait;
 * at the far plot it works that plot's cells before a ripe cell at home, kept from leisure and the stroll between two
 * patches and carrying its harvest until the last, and is let go when none is left; a walk that fails, or
 * arrives at ground still unloaded, rests that plot and says why once while another plot is tried; and another owner,
 * or the end of the working day, cancels the walk in Core. A farmer whose fields are all loaded and growing is driven
 * by nobody, and no owner that stood residents by a growing field remains ("Stroll and leisure"). The
 * home field's single cell has no work unless a test ripens it; the far plots lie in chunks the test lists as unloaded.
 */
final class VillagerFarFieldOutingsTest {
    private static final String FAR_CHUNK = "12,0";
    private static final String FARTHER_CHUNK = "25,0";

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Map<VillagerFarmCell, VillagerFarmPlotSurvey.FieldState> field = new HashMap<>();
    private final List<ActorId> claimed = new ArrayList<>();
    private final List<String> said = new ArrayList<>();
    private final VillagerFarmCell home = this.cell(0);
    private final VillagerFarmCell far = this.cell(200);
    private final VillagerFarmCell farBeside = this.cell(201);
    private final VillagerFarmCell farApart = this.cell(206);
    private final VillagerFarmCell farther = this.cell(400);
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 4, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );

    @Test
    void aFarmerWithNoWorkItCanReadWalksOutToAnUnloadedPlotAndIsPlannedForOnArrival() {
        // Live 2026-11-29 on the test server: Firholt's three plots, about 130 blocks from its houses, were never worked once built.
        this.world.unloadedChunks.add(FAR_CHUNK);
        this.field.put(this.far, ripe());
        final VillagerFarmWorkCoordinator farms = this.farms(List.of(this.far, this.farBeside));

        assertEquals(0, this.tick(farms, 1L, Set.of()).started());
        assertEquals(1, this.core.navigation.submissions.size(), "one durable goal");
        assertEquals(this.farmer.actorId(), this.core.navigation.submissions.getFirst().actorId());
        assertEquals(200.5D, this.core.navigation.submissions.getFirst().target().x(), "the cell of the plot nearest it");
        assertEquals(64.0D, this.core.navigation.submissions.getFirst().target().y());
        assertFalse(this.core.navigation.submissions.getFirst().constraints().allowWater(), "a dry village walk");
        assertEquals(List.of(this.farmer.actorId()), this.claimed, "its feature visit gives way first");
        assertEquals(Set.of(this.farmer.actorId()), farms.activeActorIds(), "driven by field work meanwhile");
        assertEquals(Set.of(this.farmer.actorId()), farms.carriedActorIds());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(this.said.stream().anyMatch(line -> line.contains("walks out to its village's field at 200,63,0")
            && line.contains("2 of the village's 3 field cells are not loaded")), this.said.toString());

        // The host counts the walker busy by the coordinator's own report: nothing is asked twice while it walks.
        final Set<ActorId> busy = Set.of(this.farmer.actorId());
        assertEquals(0, this.tick(farms, 11L, busy).started());
        assertEquals(1, this.core.navigation.submissions.size());

        // Core loads the ground round the body. The pass that sees the arrival still has the farmer busy by this
        // coordinator's own report; the next plans for it, its idle wait to tick 601 cleared.
        this.core.navigation.arrive(this.walk());
        this.world.unloadedChunks.clear();
        assertEquals(0, this.tick(farms, 21L, busy).started());
        assertTrue(farms.activeActorIds().isEmpty(), "arrived: free for any owner with work for it");
        assertEquals(Set.of(this.farmer.actorId()), farms.farFieldActorIds(), "and left there by leisure and the stroll");
        assertEquals(1, this.tick(farms, 31L, Set.of()).started(), "a plan from the cells now readable");
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(200.5D, this.core.worldActions.last().target().x());
        assertEquals(1, this.core.navigation.submissions.size());
    }

    @Test
    void atAFarPlotTheFarmerWorksItsCellsBeforeARipeCellAtHomeCarryingItsHarvestUntilTheLastPatch() {
        this.world.unloadedChunks.add(FAR_CHUNK);
        this.field.put(this.far, ripe());
        this.field.put(this.farApart, ripe());
        // It carries a harvest worth a walk to the chests from the start.
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:wheat", 100);
        final VillagerFarmWorkCoordinator farms = this.farms(List.of(this.far, this.farApart));
        this.tick(farms, 1L, Set.of());
        this.core.navigation.arrive(this.walk());
        this.world.unloadedChunks.clear();
        this.tick(farms, 11L, Set.of(this.farmer.actorId()));
        // A cell ripens at home meanwhile, nearer the captured body than either far cell: it waits.
        this.field.put(this.home, ripe());

        // The first far patch: another waits beyond it, so the harvest is carried and the farmer stays.
        assertEquals(1, this.tick(farms, 21L, Set.of()).started());
        final double first = this.core.worldActions.last().target().x();
        assertTrue(first == 200.5D || first == 206.5D, "a far cell, not the ripe one at home: " + first);
        this.field.put(this.cell((int) Math.floor(first)), growing());
        this.core.worldActions.complete();
        this.tick(farms, 22L, Set.of(this.farmer.actorId()));
        assertTrue(farms.activeActorIds().isEmpty(), "the session is over");
        assertTrue(this.core.inventory.transfers.isEmpty(), "no walk to the chests between two patches");
        assertEquals(Set.of(this.farmer.actorId()), farms.farFieldActorIds(), "nor a stroll or leisure home");

        // The last far patch: its deposit is the walk home, and the farmer's stay there is over.
        final long second = 22L + VillagerFarmWorkCoordinator.SESSION_COOLDOWN_TICKS;
        assertEquals(1, this.tick(farms, second, Set.of()).started());
        assertEquals(407.0D - first, this.core.worldActions.last().target().x(), "the other far cell");
        assertTrue(farms.farFieldActorIds().isEmpty());
        this.field.put(this.cell((int) Math.floor(this.core.worldActions.last().target().x())), growing());
        this.core.worldActions.complete();
        this.tick(farms, second + 1L, Set.of(this.farmer.actorId()));
        assertEquals(1, this.core.inventory.transfers.size(), "the harvest goes to the village storage");
        this.core.inventory.completeTransfer();
        this.tick(farms, second + 2L, Set.of(this.farmer.actorId()));
        assertTrue(farms.activeActorIds().isEmpty());

        // Then the cell at home, with no second walk out: the far field rests.
        final long third = second + 2L + VillagerFarmWorkCoordinator.SESSION_COOLDOWN_TICKS;
        assertEquals(1, this.tick(farms, third, Set.of()).started());
        assertEquals(0.5D, this.core.worldActions.last().target().x());
        assertEquals(1, this.core.navigation.submissions.size(), "one walk out, no going back and forth");
    }

    @Test
    void aFarPlotWithNoWorkIsLeftAtOnceAndNotWalkedToAgainForAWhile() {
        this.world.unloadedChunks.add(FAR_CHUNK);
        this.field.put(this.far, growing());
        final VillagerFarmWorkCoordinator farms = this.farms(List.of(this.far));
        this.tick(farms, 1L, Set.of());
        this.core.navigation.arrive(this.walk());
        this.world.unloadedChunks.clear();

        this.tick(farms, 11L, Set.of(this.farmer.actorId()));
        assertEquals(0, this.tick(farms, 21L, Set.of()).started());
        assertTrue(farms.farFieldActorIds().isEmpty(), "nothing to do there: nobody is kept standing at a field");
        assertTrue(farms.activeActorIds().isEmpty());

        // It goes home and the plot unloads again: no second walk until the plot has rested.
        this.world.unloadedChunks.add(FAR_CHUNK);
        this.tick(farms, 22L + VillagerFarmWorkCoordinator.IDLE_RETRY_TICKS, Set.of());
        assertEquals(1, this.core.navigation.submissions.size());
        this.tick(farms, 22L + VillagerFarFieldOutings.REST_TICKS, Set.of());
        assertEquals(2, this.core.navigation.submissions.size(), "looked at again once the rest is over");
    }

    @Test
    void aFarmerAtAFarPlotWithNoSessionForAWhileIsLetGo() {
        this.world.unloadedChunks.add(FAR_CHUNK);
        this.field.put(this.far, ripe());
        final VillagerFarmWorkCoordinator farms = this.farms(List.of(this.far));
        this.tick(farms, 1L, Set.of());
        this.core.navigation.arrive(this.walk());
        this.world.unloadedChunks.clear();
        // Another owner has it from the moment it arrives, so field work starts no session.
        final Set<ActorId> taken = Set.of(this.farmer.actorId());
        this.tick(farms, 11L, taken);
        assertEquals(Set.of(this.farmer.actorId()), farms.farFieldActorIds());
        this.tick(farms, 11L + VillagerFarFieldOutings.STATION_IDLE_TICKS, taken);
        assertTrue(farms.farFieldActorIds().isEmpty(), "nobody is counted at a field it does not work");
    }

    @Test
    void aWalkThatFailsRestsThatPlotAndSaysWhyOnceWhileAnotherPlotIsTried() {
        this.world.unloadedChunks.add(FAR_CHUNK);
        this.world.unloadedChunks.add(FARTHER_CHUNK);
        final VillagerFarmWorkCoordinator farms = this.farms(List.of(this.far, this.farBeside, this.farther));
        this.tick(farms, 1L, Set.of());
        this.failWalk();

        this.tick(farms, 11L, Set.of());
        assertEquals(2, this.core.navigation.submissions.size(), "the failed plot rests, both its cells; the next plot is tried");
        assertEquals(400.5D, this.core.navigation.submissions.getLast().target().x());
        this.failWalk();
        this.tick(farms, 21L, Set.of());
        assertTrue(farms.activeActorIds().isEmpty());
        this.tick(farms, 22L + VillagerFarmWorkCoordinator.IDLE_RETRY_TICKS, Set.of());
        assertEquals(2, this.core.navigation.submissions.size(), "both rest");

        final long rested = 11L + VillagerFarFieldOutings.REST_TICKS;
        this.tick(farms, rested, Set.of());
        assertEquals(3, this.core.navigation.submissions.size());
        assertEquals(200.5D, this.core.navigation.submissions.getLast().target().x(), "asked again after its rest");
        this.failWalk();
        this.tick(farms, rested + 10L, Set.of());
        assertEquals(1L, this.said.stream().filter(line -> line.contains("walk to its village's field at 200,63,0 did not get it there: no_route")
            && line.contains("rests " + VillagerFarFieldOutings.REST_TICKS / 20L + " s")).count(),
            "the same reason is said once: " + this.said);
        assertEquals(1L, this.said.stream().filter(line -> line.contains("field at 400,63,0 did not get it there")).count());
    }

    @Test
    void aWalkThatArrivesAtGroundStillUnloadedRestsThePlotInsteadOfBeingAskedAgain() {
        this.world.unloadedChunks.add(FAR_CHUNK);
        final VillagerFarmWorkCoordinator farms = this.farms(List.of(this.far));
        this.tick(farms, 1L, Set.of());
        this.core.navigation.arrive(this.walk());

        this.tick(farms, 11L, Set.of());
        this.tick(farms, 12L + VillagerFarmWorkCoordinator.IDLE_RETRY_TICKS, Set.of());
        assertEquals(1, this.core.navigation.submissions.size());
        assertTrue(farms.activeActorIds().isEmpty());
        assertTrue(this.said.stream().anyMatch(line -> line.contains("it arrived and the ground there is still not loaded")), this.said.toString());
    }

    @Test
    void anotherOwnerAndTheEndOfTheWorkingDayCancelTheWalkInCore() {
        this.world.unloadedChunks.add(FAR_CHUNK);
        final VillagerFarmWorkCoordinator farms = this.farms(List.of(this.far));
        this.tick(farms, 1L, Set.of());
        assertTrue(farms.interruptibleActorIds().contains(this.farmer.actorId()), "a walk is a safe point to take it at");
        assertTrue(farms.preempt(this.farmer.actorId(), 2L), "a conversation hold takes it");
        assertEquals(List.of(this.walk()), this.core.navigation.cancelled);
        assertTrue(farms.activeActorIds().isEmpty());

        this.tick(farms, 11L, Set.of());
        assertEquals(2, this.core.navigation.submissions.size(), "free again, it walks out again: nothing rested");
        final VillagerResidentView home = VillagerResidentViews.withPhase(this.farmer, VillagerDailyPhase.RETURNING_HOME, false);
        farms.tick(21L, VillagerResidentViews.capture(21L, home), Set.of(), Set.of(), true);
        assertEquals(2, this.core.navigation.cancelled.size(), "its working day is over");
        assertTrue(farms.activeActorIds().isEmpty());
    }

    @Test
    void anIdleFarmerBesideAGrowingFieldIsDrivenByNobodySoLeisureAndTheStrollMayHaveIt() {
        // "Stroll and leisure": "Remove the stand for everyone. An idle resident goes on to what idle
        // residents otherwise do". Live 2026-11-29 on the test server, 118 times a resident "has no other work and goes to its
        // growing field", and residents then stood five to seven minutes on field cells.
        this.field.put(this.home, growing());
        this.field.put(this.far, growing());
        final VillagerFarmWorkCoordinator farms = this.farms(List.of(this.far));
        assertEquals(0, this.tick(farms, 1L, Set.of()).started());
        assertTrue(this.core.navigation.submissions.isEmpty(), "every field cell is loaded and growing: nobody is walked to one");
        assertTrue(farms.activeActorIds().isEmpty(), "and the farmer is in no busy set the host gives leisure and the stroll");
        assertTrue(farms.carriedActorIds().isEmpty());
        // The owner that sent residents to stand by a field, and counted them busy for it, is gone with its wiring.
        org.junit.jupiter.api.Assertions.assertThrows(ClassNotFoundException.class,
            () -> Class.forName("ai.epic.villagers.runtime.VillagerFieldWatch"));
        assertTrue(java.util.Arrays.stream(VillagerRuntimeHost.class.getDeclaredFields())
            .noneMatch(member -> member.getType().getSimpleName().equals("VillagerFieldWatch")));
    }

    @Test
    void aPlotIsTheCellsJoinedAcrossAChannelAndNoFarther() {
        final Set<VillagerFarmCell> cells = Set.of(this.cell(200), this.cell(201), this.cell(204), this.cell(208));
        assertEquals(Set.of(this.cell(200), this.cell(201), this.cell(204)), VillagerFarFieldOutings.plot(this.cell(200), cells),
            "two blocks of water between strips join them; a frame, a gap and a frame do not");
    }

    private VillagerFarmWorkCoordinator farms(final List<VillagerFarmCell> plot) {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        this.core.capabilities.enable(ActorCapability.ITEM_ON_BLOCK_USE);
        this.core.capabilities.enable(ActorCapability.ITEM_PICKUP);
        this.world.set(this.home.x(), this.home.y(), this.home.z(), Material.FARMLAND);
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(final LogRecord record) {
                VillagerFarFieldOutingsTest.this.said.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        final VillagerFarmPlotSurvey survey = new VillagerFarmPlotSurvey(
            (w, center, radius) -> List.of(this.world.location(0.0D, 64.0D, 3.0D)),
            (w, cell) -> this.field.getOrDefault(cell, new VillagerFarmPlotSurvey.FieldState(true, false, Optional.empty(), false))
        );
        final VillagerVillageFeatureCatalog features = new VillagerVillageFeatureCatalog(
            (kind, w, x, y, z) -> new org.bukkit.Location(w, x + 0.5D, y, z + 1.5D));
        features.observe("village-a", this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 3, 64, 6)), 0L);
        final VillagerFarmWorkCoordinator farms = new VillagerFarmWorkCoordinator(
            this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(), survey,
            features, Instant::now, resident -> false, this.claimed::add, logger
        );
        farms.bankNavigation(this.core.navigation);
        farms.observe("village-a", this.world.world(), this.world.location(8.0D, 64.0D, 0.0D));
        farms.adopt("village-a", plot, VillagerCropKind.WHEAT);
        return farms;
    }

    private VillagerFarmWorkCoordinator.FarmSummary tick(final VillagerFarmWorkCoordinator farms, final long tick, final Set<ActorId> busy) {
        return farms.tick(tick, VillagerResidentViews.capture(tick, this.farmer), busy, Set.of(), true);
    }

    private NavigationRequestId walk() {
        return this.core.navigation.requestsFor(this.farmer.actorId()).getLast();
    }

    private void failWalk() {
        this.core.navigation.failures.put(this.walk(), NavigationFailureReason.NO_ROUTE);
        this.core.navigation.fail(this.walk());
    }

    private VillagerFarmCell cell(final int x) {
        return new VillagerFarmCell(this.world.worldId(), x, 63, 0);
    }

    private static VillagerFarmPlotSurvey.FieldState ripe() {
        return new VillagerFarmPlotSurvey.FieldState(true, false, Optional.of(VillagerCropKind.WHEAT), true);
    }

    private static VillagerFarmPlotSurvey.FieldState growing() {
        return new VillagerFarmPlotSurvey.FieldState(true, false, Optional.of(VillagerCropKind.WHEAT), false);
    }
}
