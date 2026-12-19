package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerReplacementDebt;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerBedsideWalks} against Core fakes, one village of a guard, a carpenter at bed 4 and
 * a shepherd at bed 12 with a due bed at x 20: a bed whose chunk is loaded sends nobody; an unloaded one sends the
 * nearest free resident, never the guard, a hungry or a busy one, by a dry walk that ends within three blocks, and
 * only one walk a village; arrived, the resident stands until the bed is no longer due; a stand with nobody come
 * and a failed walk each leave the bed alone for a while; a village with nobody but guards sends a guard who is off
 * duty; a bed beyond the village's height band sends nobody; and a bed nobody can be sent to says why, once.
 */
final class VillagerBedsideWalksTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView guard = VillagerResidentViews.view(
        this.world, 18, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView carpenter = this.view(4);
    private final VillagerResidentView shepherd = VillagerResidentViews.view(
        this.world, 12, "shepherd", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final List<VillagerBedsideWalks.Bed> due = new ArrayList<>();
    private final List<ActorId> released = new ArrayList<>();
    private final List<String> logged = new ArrayList<>();
    private final VillagerBedsideWalks walks = new VillagerBedsideWalks(
        this.core.navigation, this.core.outcomes(), () -> List.copyOf(this.due), this.released::add, Logger.getLogger("bedside-test"));

    VillagerBedsideWalksTest() {
        Logger.getLogger("bedside-test").addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                VillagerBedsideWalksTest.this.logged.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
    }

    private VillagerResidentView view(final int bed) {
        return VillagerResidentViews.view(this.world, bed, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    }

    private VillagerBedsideWalks.Bed bed(final int y, final boolean loaded) {
        return new VillagerBedsideWalks.Bed("bed-20", this.world.worldId(), 20, y, 0, "farmer", loaded);
    }

    private void tick(final long tick, final Set<ActorId> hungry, final Set<ActorId> busy) {
        this.walks.tick(tick, VillagerResidentViews.capture(tick, this.guard, this.carpenter, this.shepherd), hungry, busy);
    }

    @Test
    void theNearestFreeResidentWalksToAnUnloadedDueBedAndStandsUntilTheReplacementComes() {
        this.due.add(this.bed(64, true));
        this.tick(0L, Set.of(), Set.of());
        assertTrue(this.core.navigation.requests.isEmpty(), "a loaded bed is seen already");

        this.due.set(0, this.bed(64, false));
        this.tick(VillagerBedsideWalks.CHECK_PERIOD_TICKS, Set.of(), Set.of());
        assertEquals(Set.of(this.shepherd.actorId()), this.walks.activeActorIds(), "nearer than the carpenter, and the guard never");
        assertEquals(List.of(this.shepherd.actorId()), this.released);
        final NavigationRequestId id = this.core.navigation.requests.keySet().iterator().next();
        final NavigationRequest request = this.core.navigation.requests.get(id);
        assertEquals(20.5D, request.target().x());
        assertEquals(VillagerNavigationRequests.DRY_VILLAGE_ROUTE, request.constraints());
        assertEquals(VillagerBedsideWalks.BEDSIDE, request.arrival());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("walks to stand by the bed at 20,64,0") && line.contains("its farmer is due")),
            this.logged.toString());

        // One walk a village: the next check sends nobody else.
        this.tick(2 * VillagerBedsideWalks.CHECK_PERIOD_TICKS, Set.of(), Set.of());
        assertEquals(1, this.core.navigation.requests.size());

        this.core.navigation.arrive(id);
        this.tick(2 * VillagerBedsideWalks.CHECK_PERIOD_TICKS + 1, Set.of(), Set.of());
        assertEquals(Set.of(this.shepherd.actorId()), this.walks.activeActorIds(), "it stands there");
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("stands by the bed at 20,64,0")), this.logged.toString());

        this.due.clear();
        this.tick(2 * VillagerBedsideWalks.CHECK_PERIOD_TICKS + 2, Set.of(), Set.of());
        assertTrue(this.walks.activeActorIds().isEmpty());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("its farmer has come")), this.logged.toString());
    }

    @Test
    void aHungryOrBusyResidentIsNotSentAndNobodyIsSentWhenNoneIsFree() {
        this.due.add(this.bed(64, false));
        this.tick(0L, Set.of(this.shepherd.actorId()), Set.of());
        assertEquals(Set.of(this.carpenter.actorId()), this.walks.activeActorIds());
        this.walks.stop();
        this.tick(0L, Set.of(this.shepherd.actorId()), Set.of(this.carpenter.actorId()));
        assertTrue(this.walks.activeActorIds().isEmpty(), "the guard does not go");
        // Said once for the bed, with why each resident was not sent; not again at the next check.
        this.tick(VillagerBedsideWalks.CHECK_PERIOD_TICKS, Set.of(this.shepherd.actorId()), Set.of(this.carpenter.actorId()));
        assertEquals(List.of("Nobody is sent to stand by the bed at 20,64,0 of village village-a, whose farmer is due but whose ground "
                + "is not loaded: 3 residents: 1 kept back as guard, 1 driven by another owner, 1 starving or at the edge."),
            this.logged.stream().filter(line -> line.startsWith("Nobody is sent")).toList());
    }

    @Test
    void aStandWithNobodyComeAndAFailedWalkLeaveTheBedAloneForAWhile() {
        this.due.add(this.bed(64, false));
        this.tick(0L, Set.of(), Set.of());
        final NavigationRequestId first = this.core.navigation.requests.keySet().iterator().next();
        this.core.navigation.fail(first);
        this.tick(1L, Set.of(), Set.of());
        assertTrue(this.walks.activeActorIds().isEmpty());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("did not get there")), this.logged.toString());
        this.tick(1L + VillagerBedsideWalks.CHECK_PERIOD_TICKS, Set.of(), Set.of());
        assertEquals(1, this.core.navigation.requests.size(), "left alone");

        final long again = 1L + VillagerBedsideWalks.RETRY_TICKS;
        this.tick(again, Set.of(), Set.of());
        assertEquals(2, this.core.navigation.requests.size());
        final NavigationRequestId second = this.core.navigation.requests.keySet().stream().filter(id -> !id.equals(first)).findFirst().orElseThrow();
        this.core.navigation.arrive(second);
        this.tick(again + 1, Set.of(), Set.of());
        this.tick(again + 1 + VillagerBedsideWalks.STAND_TICKS, Set.of(), Set.of());
        assertTrue(this.walks.activeActorIds().isEmpty());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("nobody came")), this.logged.toString());
    }

    @Test
    void dueBedPreservesTheOriginalSlotAndReadsCurrentChunkResidency() {
        final var owner = new VillageBedOwnerKey(this.world.worldId(), 20, 64, 0, "stone_mason", "female");
        final var debt = new VillagerReplacementDebt(java.util.UUID.randomUUID(), owner,
            VillagerScheduleKind.STANDARD, "Deceased", "Replacement", 100, 200, false);
        assertTrue(VillagerBedsideWalks.dueBeds(List.of(debt), 199, ignored -> this.world.world()).isEmpty());

        this.world.unloadedChunks.add("1,0");
        final var due = VillagerBedsideWalks.dueBeds(List.of(debt), 200, ignored -> this.world.world());
        assertEquals(List.of(new VillagerBedsideWalks.Bed(debt.bedSlotKey(), owner.worldUuid(),
            20, 64, 0, "stone mason", false)), due);

        this.world.unloadedChunks.clear();
        assertTrue(VillagerBedsideWalks.dueBeds(List.of(debt), 200, ignored -> this.world.world())
            .getFirst().chunkLoaded());
        assertTrue(VillagerBedsideWalks.dueBeds(List.of(debt), 200, ignored -> null)
            .getFirst().chunkLoaded(), "an unavailable world cannot dispatch a bedside walk");
    }

    @Test
    void aVillageOfGuardsOnlySendsAGuardWhoIsOffDuty() {
        this.due.add(this.bed(64, false));
        final VillagerResidentView onDuty = VillagerResidentViews.view(
            this.world, 19, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
        this.walks.tick(0L, VillagerResidentViews.capture(0L, onDuty, this.guard), Set.of(), Set.of());
        assertEquals(Set.of(this.guard.actorId()), this.walks.activeActorIds(), "the one off duty, though the other stands nearer");
    }

    @Test
    void aVillageOfGuardsOnlySendsAGuardOnDutyToABedInsideItsDefendedArea() {
        // Minds, 2026-11-14, as director: at 775 the only guard awake by day was on duty, so nobody was ever sent.
        this.due.add(this.bed(64, false));
        final VillagerResidentView onDuty = VillagerResidentViews.view(
            this.world, 19, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
        this.walks.defendedArea(village -> 8.0D);
        this.walks.tick(0L, VillagerResidentViews.capture(0L, onDuty), Set.of(), Set.of());
        assertTrue(this.walks.activeActorIds().isEmpty(), "the bed lies 12 blocks out, beyond the defended 8");
        this.walks.defendedArea(village -> 32.0D);
        this.walks.tick(VillagerBedsideWalks.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(VillagerBedsideWalks.CHECK_PERIOD_TICKS, onDuty), Set.of(), Set.of());
        assertEquals(Set.of(onDuty.actorId()), this.walks.activeActorIds(), "inside it, the guard on duty walks to the bed");
        assertEquals(List.of(onDuty.actorId()), this.released);
        final NavigationRequestId request = this.core.navigation.requests.keySet().iterator().next();
        this.core.navigation.arrive(request);
        final long arrival = VillagerBedsideWalks.CHECK_PERIOD_TICKS + 1;
        this.due.set(0, this.bed(64, true));
        this.walks.tick(arrival, VillagerResidentViews.capture(arrival, onDuty), Set.of(), Set.of());
        assertEquals(Set.of(onDuty.actorId()), this.walks.activeActorIds(), "loading the bed preserves the bedside hold");
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("stands by the bed at 20,64,0")));

        this.due.clear();
        this.walks.tick(arrival + 1, VillagerResidentViews.capture(arrival + 1, onDuty), Set.of(), Set.of());
        assertTrue(this.walks.activeActorIds().isEmpty(), "settlement releases the guard to ordinary duties");
        assertEquals(1, this.core.navigation.requests.size());
    }

    @Test
    void aBedBeyondTheVillagesHeightBandSendsNobody() {
        this.due.add(this.bed(64 + 13, false));
        this.tick(0L, Set.of(), Set.of());
        assertTrue(this.core.navigation.requests.isEmpty());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("13 blocks above the village's height")), this.logged.toString());
    }
}
