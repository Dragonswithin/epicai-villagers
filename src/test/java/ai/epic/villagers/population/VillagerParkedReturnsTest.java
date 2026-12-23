package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.core.api.mannequin.EnsureMannequinRequest;
import ai.epic.core.api.mannequin.MannequinSpawnPlacement;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerParkedReturns} within the village of {@link VillagerParkedReturnsFixture}, for residents an unpark cannot
 * bring back at once.
 *
 * <p>Such a resident keeps its bed, place, health and goods, nobody new is made for its bed, and it is asked for again after
 * growing pauses, also over a restart, until it is back as it was. A dead one is not brought back and is replaced as before,
 * and its successor does not get its goods. One that another owner answers for is left to it. How it comes home when its place
 * takes nobody for about an hour is tested in {@link VillagerHomeAfterAnHourTest}.</p>
 */
final class VillagerParkedReturnsTest extends VillagerParkedReturnsFixture {
    private static final long DAWN = 23_600L;

    @Test
    void aFailedReturnKeepsItsBedAndGoodsAndALaterTrySucceeds() throws IOException {
        this.parkAndUnpark();
        this.core.mannequins.complete(this.asked(this.rhys).orElseThrow());
        this.refuse(this.ada, NO_ROOM);

        assertTrue(this.villages.parking.active(), "the villages run again without her");
        final VillagerMissingResident missing = this.villages.parking.missing().getFirst();
        assertEquals(new VillagerMissingResident(this.ada, 1, NO_ROOM, java.time.Instant.ofEpochMilli(this.now), FIRST_PAUSE / 1_000L, false,
            Optional.of(CAVE), false, true), missing);
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("could not restore Ada at 40,31,-13: " + NO_ROOM + " (try 1). Its bed and goods are kept")),
            this.logged::toString);
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("back in Core except 1: Ada (" + NO_ROOM + ")")), this.logged::toString);

        // Her bed stands free, Core lists nobody for it and a player is near: before the repair a new character got it now.
        final int asked = this.core.mannequins.submissions.size();
        for (int pass = 0; pass < 20; pass++) {
            this.villages.pass();
        }
        assertEquals(asked, this.core.mannequins.submissions.size(), "nobody new is made, and Core is not asked before the pause is over");
        assertEquals(0, this.villages.population.pendingCount());
        assertEquals(this.ada, this.villages.roster.byOwner(this.ada.owner()).orElseThrow());
        assertEquals(List.of(this.ada.identityId()), this.kept().identities(), "her goods are kept");
        assertEquals(List.of(this.ada.identityId()), this.bodies().identities(), "and where and how she stood");

        this.now += FIRST_PAUSE;
        this.villages.pass();
        final EnsureMannequinRequest again = this.core.mannequins.submissions.getLast();
        assertEquals(asked + 1, this.core.mannequins.submissions.size());
        assertEquals(this.ada.owner().ownerKey(), again.ownerKey());
        assertEquals("Ada", again.presentation().displayName());
        assertEquals(CAVE, again.anchoredSpawn(), "she is asked for where she stood");
        assertEquals(MannequinSpawnPlacement.EXACT_STANCE, again.spawnPlacement());
        assertEquals(13.0D, again.bodyState().orElseThrow().health(), "as hurt and hungry as she was");
        assertEquals(5, again.bodyState().orElseThrow().foodLevel());
        assertTrue(this.villages.parking.missing().getFirst().trying());

        this.core.mannequins.complete(this.asked(this.ada).orElseThrow());
        this.villages.pass();
        assertTrue(this.villages.parking.missing().isEmpty());
        assertEquals(List.of("minecraft:bread x12"), this.given(this.ada));
        assertTrue(this.kept().identities().isEmpty());
        assertTrue(this.bodies().identities().isEmpty());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("put Ada back where it stood, 40,31,-13") && line.contains("after 1 failed try")),
            this.logged::toString);
        assertEquals(List.of(this.ada, this.rhys), this.villages.roster.all(), "the same two characters live here");
    }

    @Test
    void severalFailuresInARowAreTriedEverMoreSeldomAndNoneIsTheLast() throws IOException {
        this.parkAndUnpark();
        this.core.mannequins.complete(this.asked(this.rhys).orElseThrow());
        final long since = this.now;
        final List<Long> pauses = new ArrayList<>();
        for (int failure = 1; failure <= 9; failure++) {
            // The fifth finds the place's chunk unavailable; the reason is said again when it changes, not at each try.
            this.refuse(this.ada, failure < 5 ? NO_ROOM : "spawn_chunk_unavailable");
            final VillagerMissingResident missing = this.villages.parking.missing().getFirst();
            assertEquals(failure, missing.failures());
            assertEquals(since, missing.since().toEpochMilli());
            pauses.add(missing.secondsToNextTry());
            this.now += missing.secondsToNextTry() * 1_000L - 1L;
            this.villages.pass();
            assertTrue(this.asked(this.ada).isEmpty(), "not before its time");
            this.now++;
            this.villages.pass();
            assertTrue(this.asked(this.ada).isPresent(), "but then");
        }
        assertEquals(List.of(30L, 60L, 120L, 240L, 480L, 600L, 600L, 600L, 600L), pauses);
        assertEquals(2, this.logged.stream().filter(line -> line.contains("could not restore Ada")).count(), this.logged::toString);
        assertEquals(List.of(this.ada.identityId()), this.kept().identities());

        this.core.mannequins.complete(this.asked(this.ada).orElseThrow());
        this.villages.pass();
        assertTrue(this.villages.parking.missing().isEmpty());
        assertEquals(List.of("minecraft:bread x12"), this.given(this.ada));
        assertEquals(List.of(this.ada, this.rhys), this.villages.roster.all());
        assertEquals(0, this.villages.population.pendingCount());
    }

    @Test
    void theTriesGoOnOverRestarts() throws IOException {
        this.parkAndUnpark();
        // The server stops in the middle of the unpark, and comes back before Core has read who is there.
        this.restart();
        this.core.actors.registryLoading = true;
        this.villages.pass();
        assertEquals(VillagerResidentParking.State.RESTORING, this.villages.parking.state());
        assertTrue(this.asked(this.ada).isEmpty(), "asked now, Core would refuse everyone");
        this.core.actors.registryLoading = false;
        this.villages.pass();
        this.core.mannequins.complete(this.asked(this.rhys).orElseThrow());
        this.refuse(this.ada, NO_ROOM);
        final VillagerMissingResident before = this.villages.parking.missing().getFirst();

        this.now += 10_000L;
        this.restart();
        final VillagerMissingResident after = this.villages.parking.missing().getFirst();
        assertEquals(before.since(), after.since());
        assertEquals(1, after.failures());
        assertEquals(20L, after.secondsToNextTry(), "the pause goes on, it does not start over");
        this.villages.pass();
        assertTrue(this.asked(this.ada).isEmpty());
        this.now += 20_000L;
        this.villages.pass();
        assertEquals(CAVE, this.core.mannequins.requests.get(this.asked(this.ada).orElseThrow()).anchoredSpawn());

        // It stops while Core makes her body, which Core forgets: she is asked for again at once.
        this.restart();
        assertFalse(this.villages.parking.missing().getFirst().trying());
        this.villages.pass();
        this.core.mannequins.complete(this.asked(this.ada).orElseThrow());
        // It stops once more before anybody saw her: Core has her now, and she gets her goods.
        this.restart();
        this.villages.pass();
        assertTrue(this.villages.parking.missing().isEmpty());
        assertEquals(List.of("minecraft:bread x12"), this.given(this.ada));
        assertTrue(this.kept().identities().isEmpty());
        assertTrue(this.bodies().identities().isEmpty());
        assertEquals(List.of(this.ada, this.rhys), this.villages.roster.all());
        assertEquals(0, this.villages.population.pendingCount(), "and nobody new came in all that time");
    }

    @Test
    void aWorldThatIsNotLoadedAndACoreThatCannotSayAreWaitedOut() throws IOException {
        this.villages.parking.park(List::of);
        assertTrue(this.villages.parking.unpark());
        this.worldLoaded = false;
        this.villages.pass();
        assertTrue(this.villages.parking.active());
        assertTrue(this.core.mannequins.submissions.isEmpty(), "nothing can be made there");
        assertEquals(List.of("world_unavailable", "world_unavailable"),
            this.villages.parking.missing().stream().map(VillagerMissingResident::refusal).toList());
        assertEquals(List.of(this.ada.identityId(), this.rhys.identityId()), this.bodies().identities(), "both places are kept");

        this.worldLoaded = true;
        this.now += FIRST_PAUSE;
        this.core.actors.registryLoading = true;
        this.villages.pass();
        assertTrue(this.core.mannequins.submissions.isEmpty());
        assertEquals(1, this.villages.parking.missing().getFirst().failures(), "that Core cannot say who is there is no failed return");
        this.core.actors.registryLoading = false;
        this.villages.pass();
        assertTrue(this.asked(this.ada).isPresent());
        assertTrue(this.asked(this.rhys).isPresent());
    }

    @Test
    void aDeadResidentIsNotBroughtBackAndIsReplacedAsBefore() throws IOException {
        this.settleTwoMoreGuards();
        assertTrue(this.villages.replacements.recordDeath(this.ada.actorId(), "mob_attack").orElseThrow().accepted());
        final VillagerReplacementDebt owed = this.villages.replacements.debtAt(this.ada.bedSlotKey()).orElseThrow();
        assertEquals(this.ada.owner(), owed.owner(), "her successor will live under her own owner key");
        this.parkAndUnpark();
        assertEquals(List.of("Cleo", "Finn", "Rhys"), this.core.mannequins.submissions.stream()
            .map(request -> request.presentation().displayName()).sorted().toList(), "her row stands until her successor lives, but she is dead");
        this.othersReturn();
        assertTrue(this.villages.parking.active());
        assertTrue(this.villages.parking.missing().isEmpty());

        this.replaceAtDawn(this.ada, owed);
        assertTrue(this.villages.parking.missing().isEmpty());
    }

    @Test
    void oneThatDiesAsSoonAsItIsBackIsReplacedAndItsSuccessorDoesNotGetItsGoods() throws IOException {
        this.settleTwoMoreGuards();
        this.parkAndUnpark();
        this.othersReturn();
        this.refuse(this.ada, NO_ROOM);
        this.now += FIRST_PAUSE;
        this.villages.pass();
        // Core made her body, and she died in the same breath, before a pass saw her.
        this.core.mannequins.complete(this.asked(this.ada).orElseThrow());
        assertTrue(this.villages.replacements.recordDeath(this.ada.actorId(), "drown").orElseThrow().accepted());
        final VillagerReplacementDebt owed = this.villages.replacements.debtAt(this.ada.bedSlotKey()).orElseThrow();
        assertFalse(owed.restore());
        assertEquals(this.ada.owner(), owed.owner(), "her successor will live under her own owner key");
        this.villages.pass();
        assertTrue(this.villages.parking.missing().isEmpty(), "a death is no failed return");
        assertTrue(this.bodies().identities().isEmpty());

        this.replaceAtDawn(this.ada, owed);
        assertTrue(this.core.mannequins.loadouts.isEmpty(), "what she carried is not her successor's");
        assertTrue(this.kept().identities().isEmpty());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("dropped the kept inventory of Ada")), this.logged::toString);
    }

    @Test
    void anOperatorCanGiveTheBedOfAMissingOneAway() throws IOException {
        this.settleTwoMoreGuards();
        this.parkAndUnpark();
        this.othersReturn();
        this.refuse(this.ada, NO_ROOM);
        this.now += FIRST_PAUSE;
        this.villages.pass();
        final ActorSpawnRequestId running = this.asked(this.ada).orElseThrow();

        assertTrue(this.villages.replacements.queueRecovery(this.ada.owner(), VillagerScheduleKind.STANDARD, "Ada").accepted());
        final VillagerReplacementDebt owed = this.villages.replacements.debtAt(this.ada.bedSlotKey()).orElseThrow();
        this.villages.pass();
        assertEquals(List.of(running), this.core.mannequins.cancelled, "she and her successor would share one owner key");
        assertTrue(this.villages.parking.missing().isEmpty());
        this.replaceAtDawn(this.ada, owed);
        assertTrue(this.core.mannequins.loadouts.isEmpty(), "what she carried is not her successor's");
        assertTrue(this.kept().identities().isEmpty());
    }

    @Test
    void aTravellerAndOneOwedAPutBackAreLeftToTheirOwnPath() throws IOException {
        this.villages.parking.relocating(this.ada.identityId()::equals);
        this.villages.parking.park(List::of);
        assertTrue(this.villages.replacements.putBack(this.rhys, "the road").orElseThrow().accepted());
        assertTrue(this.villages.parking.unpark());
        this.villages.pass();
        this.refuse(this.ada, NO_ROOM);
        this.refuse(this.rhys, NO_ROOM);
        assertTrue(this.villages.parking.active());
        assertTrue(this.villages.parking.missing().isEmpty(), "never two owners for one resident");
        assertEquals(List.of(this.ada.identityId()), this.kept().identities(), "her goods wait for her all the same");
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("Ada") && line.contains("its new village")), this.logged::toString);
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("Rhys") && line.contains("What is owed at its bed")), this.logged::toString);
        final int asked = this.core.mannequins.submissions.size();
        this.now += 2L * VillagerParkingStore.LONGEST_PAUSE_MILLIS;
        this.villages.pass();
        assertEquals(asked, this.core.mannequins.submissions.size());
    }

    @Test
    void aSecondParkTakesTheMissingAlong() throws IOException {
        this.parkAndUnpark();
        this.core.mannequins.complete(this.asked(this.rhys).orElseThrow());
        this.refuse(this.ada, NO_ROOM);
        this.core.inventory.carry(this.rhys.actorId(), "minecraft:arrow", 5);

        assertEquals(1, this.villages.parking.park(List::of).removed(), "Rhys alone is there to be removed");
        assertTrue(this.villages.parking.missing().isEmpty(), "all are away now");
        assertEquals(List.of(this.ada.identityId(), this.rhys.identityId()), this.kept().identities());
        this.now += FIRST_PAUSE;
        this.villages.pass();
        assertTrue(this.asked(this.ada).isEmpty(), "nobody is brought back while parked");
        this.restart();
        assertTrue(this.villages.parking.unpark());
        this.villages.pass();
        assertEquals(CAVE, this.core.mannequins.requests.get(this.asked(this.ada).orElseThrow()).anchoredSpawn());
        this.core.mannequins.complete(this.asked(this.ada).orElseThrow());
        this.core.mannequins.complete(this.asked(this.rhys).orElseThrow());
        this.villages.pass();
        assertTrue(this.villages.parking.active());
        assertEquals(List.of("minecraft:bread x12"), this.given(this.ada));
        assertEquals(List.of("minecraft:arrow x5"), this.given(this.rhys));
    }

    @Test
    void aParkEndsATryUnderWay() throws IOException {
        this.parkAndUnpark();
        this.core.mannequins.complete(this.asked(this.rhys).orElseThrow());
        this.refuse(this.ada, NO_ROOM);
        this.now += FIRST_PAUSE;
        this.villages.pass();
        final ActorSpawnRequestId running = this.asked(this.ada).orElseThrow();
        this.villages.parking.park(List::of);
        assertEquals(List.of(running), this.core.mannequins.cancelled);
        assertEquals(0, this.villages.parking.restoringCount());
        assertEquals(List.of(this.ada.identityId(), this.rhys.identityId()), this.bodies().identities());
    }

    @Test
    void oneAnEarlierVersionGaveUpIsTriedAgain() throws IOException {
        // As it was left before the missing were on record: goods and place kept, no actor in Core, and the state active.
        this.villages.parking.park(List::of);
        Files.writeString(this.villages.directory.resolve(VillagerResidentParking.FILE_NAME), "schema-version: 1\nstate: active\n");
        this.restart();
        assertTrue(this.villages.parking.missing().isEmpty(), "not known yet");
        this.villages.pass();
        assertEquals(CAVE, this.core.mannequins.requests.get(this.asked(this.ada).orElseThrow()).anchoredSpawn());
        final VillagerMissingResident found = this.villages.parking.missing().getFirst();
        assertEquals(this.ada, found.resident());
        assertEquals(0, found.failures());
        assertEquals(VillagerParkedReturns.NOT_ON_RECORD, found.refusal());
        this.core.mannequins.complete(this.asked(this.ada).orElseThrow());
        this.villages.pass();
        assertEquals(List.of("minecraft:bread x12"), this.given(this.ada));
        assertEquals(0, this.villages.population.pendingCount());
    }

    @Test
    void oneWithoutAKeptPlaceComesBackAtItsBed() throws IOException {
        this.villages.parking.park(List::of);
        Files.delete(this.villages.directory.resolve(VillagerParkedBodies.FILE_NAME));
        this.restart();
        assertTrue(this.villages.parking.unpark());
        this.villages.pass();
        this.core.mannequins.complete(this.asked(this.rhys).orElseThrow());
        this.core.mannequins.fail(this.asked(this.ada).orElseThrow(), NO_ROOM);
        this.villages.pass();
        final VillagerMissingResident missing = this.villages.parking.missing().getFirst();
        assertTrue(missing.place().isEmpty());
        assertTrue(missing.goodsKept());
        this.now += FIRST_PAUSE;
        this.villages.pass();
        this.core.mannequins.complete(this.asked(this.ada).orElseThrow());
        this.villages.pass();
        assertEquals(List.of("minecraft:bread x12"), this.given(this.ada));
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("put Ada back at its bed") && line.contains("after 1 failed try")),
            this.logged::toString);
    }

    @Test
    void oneThatLeavesTheRosterIsMissedNoLongerAndItsGoodsAreDropped() throws IOException {
        this.parkAndUnpark();
        this.core.mannequins.complete(this.asked(this.rhys).orElseThrow());
        this.refuse(this.ada, NO_ROOM);
        this.villages.roster.remove(this.ada.bedSlotKey());
        assertTrue(this.villages.parking.missing().isEmpty(), "she is nobody's resident any more");
        this.beds.removeFirst();
        this.villages.pass();
        this.restart();
        assertTrue(this.kept().identities().isEmpty());
        assertTrue(this.bodies().identities().isEmpty());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("dropped the kept inventory of Ada")), this.logged::toString);
        this.now += FIRST_PAUSE;
        this.villages.pass();
        assertTrue(this.asked(this.ada).isEmpty());
    }

    @Test
    void goodsWaitForABodyThatIsThere() throws IOException {
        this.parkAndUnpark();
        this.core.mannequins.complete(this.asked(this.rhys).orElseThrow());
        this.refuse(this.ada, NO_ROOM);
        // Core has her again without this owner's doing, first without a body in the world.
        this.core.actors.register(VillagerCoreApiFixture.snapshot(this.ada.actorId(), this.ada.owner().ownerKey(), CAVE, false, UUID.randomUUID()));
        this.villages.pass();
        assertTrue(this.villages.parking.missing().isEmpty());
        assertTrue(this.logged.stream().anyMatch(line -> line.contains("no longer misses Ada")), this.logged::toString);
        assertEquals(0, this.kept().entry(this.ada.identityId()).orElseThrow().attempts(), "no try is spent on a body that is not there");
        this.stands(this.ada, CAVE);
        this.villages.pass();
        assertEquals(List.of("minecraft:bread x12"), this.given(this.ada));
        assertTrue(this.kept().identities().isEmpty());
    }

    @Test
    void oneCoreLosesWithoutAParkKeepsItsBedAndIsPutBackAsItself() throws IOException {
        this.core.actors.snapshots.remove(this.ada.actorId());
        for (int pass = 0; pass < 8; pass++) {
            this.villages.pass();
        }
        assertTrue(this.core.mannequins.submissions.isEmpty(), "nobody new comes to her bed");
        final VillagerReplacementDebt owed = this.villages.replacements.debtAt(this.ada.bedSlotKey()).orElseThrow();
        assertTrue(owed.restore());
        this.world.time(DAWN);
        this.villages.pass();
        this.core.mannequins.complete(this.asked(this.ada).orElseThrow());
        this.villages.pass();
        assertEquals(List.of(this.ada, this.rhys), this.villages.roster.all());
        assertEquals(0, this.villages.replacements.pendingCount());
    }

    /** With three guards a village is not short of them, so a dead farmer's successor is a farmer, under the same owner key. */
    private void settleTwoMoreGuards() throws IOException {
        this.settle(8, "guard", "Cleo", VillagerCoreApiFixture.position(8.5D, 64.0D, 0.5D));
        this.settle(10, "guard", "Finn", VillagerCoreApiFixture.position(10.5D, 64.0D, 0.5D));
    }

    /** Core brings back everyone it was asked for except Ada. */
    private void othersReturn() {
        for (VillagerResident resident : this.villages.roster.all()) {
            if (!resident.equals(this.ada)) {
                this.core.mannequins.complete(this.asked(resident).orElseThrow());
            }
        }
        this.villages.pass();
    }

    /** Has the replacement owed for a dead resident come at the next dawn, and checks who lives at the bed then. */
    private void replaceAtDawn(final VillagerResident dead, final VillagerReplacementDebt owed) {
        final int residents = this.villages.roster.size();
        this.now += VillagerReplacementCoordinator.DEATH_COOLDOWN_MILLIS;
        this.world.time(DAWN);
        this.villages.pass();
        final ActorSpawnRequestId request = List.copyOf(this.core.mannequins.requests.keySet()).getLast();
        assertEquals(owed.replacementName(), this.core.mannequins.requests.get(request).presentation().displayName());
        this.core.mannequins.complete(request);
        this.villages.pass();
        this.villages.pass();
        final VillagerResident successor = this.villages.roster.byBedSlot(dead.bedSlotKey()).orElseThrow();
        assertEquals(owed.replacementId(), successor.identityId());
        assertNotEquals(dead.identityId(), successor.identityId());
        assertEquals(residents, this.villages.roster.size());
        assertEquals(0, this.villages.replacements.pendingCount());
    }
}
