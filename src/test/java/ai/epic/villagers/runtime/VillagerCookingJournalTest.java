package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.*;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises durable cooking ownership, original bodily/physical movement evidence and reservation conflicts across a SQLite reopen. */
final class VillagerCookingJournalTest {
    private final UUID world = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();
    private final UUID body = UUID.randomUUID();
    private final BlockCoordinate furnace = new BlockCoordinate(11,64,5);
    private final BlockCoordinate storage = new BlockCoordinate(16,64,2);

    private VillagerCookingBatch batch(UUID id, UUID actor, UUID body, BlockCoordinate station) {
        return new VillagerCookingBatch(id,new ActorId(actor),character,body,"village-a",world,"minecraft:overworld",station,storage,
            new ItemKey("minecraft:cod"),new ItemKey("minecraft:cooked_cod"),5);
    }
    private ExactContainerTransfer.Receipt receipt(ExactContainerTransfer.Request original, UUID resident, UUID operation, int count) {
        var part = new ExactContainerTransfer.Source(original.direction() == ContainerTransferDirection.WITHDRAW
            ? ExactContainerTransfer.Area.CONTAINER : ExactContainerTransfer.Area.ACTOR_STORAGE,
            original.direction() == ContainerTransferDirection.WITHDRAW ? 2 : 7, "a".repeat(64),count);
        return new ExactContainerTransfer.Receipt(original,new ContainerTransferRequestId(operation),resident,
            ExactContainerTransfer.State.COMPLETED,List.of(part),OptionalLong.of(12),Optional.of(Instant.EPOCH),"complete");
    }

    @Test
    void confirmedPartialInputReopensWithItsOriginalOwnerAndCannotBeCancelledOrRefilled(@TempDir Path temp) throws Exception {
        var file = temp.resolve("villagers.db");
        var plan = batch(UUID.randomUUID(),actor,body,furnace);
        var original = receipt(plan.input(),body,UUID.randomUUID(),2);
        try (var db = VillagerDatabase.open(file)) {
            var ledger = new VillagerCookingJournal(db);
            ledger.reserve(plan);
            ledger.prepare(plan,VillagerCookingJournal.Role.INPUT,plan.input());
            assertThrows(IOException.class, () -> ledger.finish(plan,VillagerCookingJournal.Phase.CANCELLED));
        }
        try (var db = VillagerDatabase.open(file)) {
            var ledger = new VillagerCookingJournal(db);
            assertEquals(List.of(new VillagerCookingJournal.Order(plan,VillagerCookingJournal.Phase.ACTIVE)),ledger.active());
            assertTrue(ledger.movements(plan).getFirst().operation().isEmpty());
            ledger.observe(plan,original);
            ledger.observe(plan,original);
            assertThrows(IOException.class, () -> ledger.observe(plan,receipt(plan.input(),body,UUID.randomUUID(),3)));
            assertThrows(IOException.class, () -> ledger.finish(plan,VillagerCookingJournal.Phase.DONE));
            assertThrows(IOException.class, () -> ledger.finish(plan,VillagerCookingJournal.Phase.CANCELLED));
        }
        try (var db = VillagerDatabase.open(file)) {
            var ledger = new VillagerCookingJournal(db);
            var moved = ledger.movements(plan).getFirst();
            assertEquals(2,moved.moved());
            assertEquals(Optional.of(original.operation().value()),moved.operation());
            assertEquals(original.sources(),moved.sources());
            assertEquals(plan.input(),moved.request());
            ledger.prepare(plan,VillagerCookingJournal.Role.INPUT,plan.input());
            assertEquals(1,ledger.movements(plan).size());
        }
    }

    @Test
    void anotherActorOrBodyCannotTakeTheFurnaceAndAnUnknownResultStaysInReview(@TempDir Path temp) throws Exception {
        var file = temp.resolve("villagers.db");
        var original = batch(UUID.randomUUID(),actor,body,furnace);
        var other = batch(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),furnace);
        var reusedActor = batch(UUID.randomUUID(),actor,UUID.randomUUID(),new BlockCoordinate(99,64,5));
        try (var db = VillagerDatabase.open(file)) {
            var j = new VillagerCookingJournal(db);
            j.reserve(original);
            j.reserve(original);
            j.prepare(original,VillagerCookingJournal.Role.INPUT,original.input());
            assertThrows(IOException.class, () -> j.observe(original,receipt(original.input(),other.body(),UUID.randomUUID(),3)));
            j.finish(original,VillagerCookingJournal.Phase.REVIEW);
        }
        try (var db = VillagerDatabase.open(file)) {
            var j = new VillagerCookingJournal(db);
            assertThrows(IOException.class, () -> j.reserve(other));
            assertThrows(IOException.class, () -> j.reserve(reusedActor));
            assertThrows(IOException.class, () -> j.finish(original,VillagerCookingJournal.Phase.CANCELLED));
            assertEquals(VillagerCookingJournal.Phase.REVIEW,j.active().getFirst().phase());
        }
    }

    @Test
    void aReviewIsRetiredWithARecordAfterAGameDayAndItsFurnaceIsFreeAgain(@TempDir Path temp) throws Exception {
        // "Retire with a record". Live on the test server, a review in each of Firholt and Stonefield had kept its
        // village's only furnace since 2026-11-27, and neither village smelted anything.
        var file = temp.resolve("villagers.db");
        var stuck = batch(UUID.randomUUID(),actor,body,furnace);
        var next = batch(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),furnace);
        final long seen = 1_000_000L;
        try (var db = VillagerDatabase.open(file)) {
            var j = new VillagerCookingJournal(db);
            j.reserve(stuck);
            j.prepare(stuck,VillagerCookingJournal.Role.INPUT,stuck.input());
            j.finish(stuck,VillagerCookingJournal.Phase.REVIEW);
        }
        try (var db = VillagerDatabase.open(file)) {
            var j = new VillagerCookingJournal(db);
            var stations = new VillagerCookingStations(j,java.util.logging.Logger.getLogger("test"));
            var cell = new VillagerWorkstationBlocks.Cell(furnace.x(),furnace.y(),furnace.z());
            assertTrue(stations.retireOldReviews(seen).isEmpty(), "a review first seen now is dated, not retired");
            assertTrue(stations.retireOldReviews(seen + VillagerCookingStations.REVIEW_RETIRE_MS - 1L).isEmpty());
            assertTrue(stations.reserved(world,cell), "the furnace stays reserved until the day is up");
            assertThrows(IOException.class, () -> j.reserve(next));
        }
        try (var db = VillagerDatabase.open(file)) {
            var j = new VillagerCookingJournal(db);
            var stations = new VillagerCookingStations(j,java.util.logging.Logger.getLogger("test"));
            var cell = new VillagerWorkstationBlocks.Cell(furnace.x(),furnace.y(),furnace.z());
            assertEquals(List.of(stuck), stations.retireOldReviews(seen + VillagerCookingStations.REVIEW_RETIRE_MS),
                "the date survives a restart, and the day has passed");
            assertFalse(stations.reserved(world,cell));
            assertTrue(stations.forActor(stuck.actor()).isEmpty());
            assertTrue(j.active().isEmpty());
            var kept = j.orders(false);
            assertEquals(List.of(new VillagerCookingJournal.Order(stuck,VillagerCookingJournal.Phase.CANCELLED)), kept, "its row stays");
            assertEquals(1, j.movements(stuck).size(), "and so does its movement");
            j.reserve(next);
            assertTrue(stations.retireOldReviews(seen + 10L * VillagerCookingStations.REVIEW_RETIRE_MS).isEmpty(), "nothing is retired twice");
            assertEquals(Optional.of(stuck), stations.leftBy(world,cell), "what the furnace still holds is the retired order's to clear");
        }
        try (var db = VillagerDatabase.open(file)) {
            var j = new VillagerCookingJournal(db);
            var stations = new VillagerCookingStations(j,java.util.logging.Logger.getLogger("test"));
            var cell = new VillagerWorkstationBlocks.Cell(furnace.x(),furnace.y(),furnace.z());
            assertEquals(Optional.of(stuck), stations.leftBy(world,cell), "remembered across a restart");
            stations.leftoversGone(world,cell,seen + 11L * VillagerCookingStations.REVIEW_RETIRE_MS);
            assertTrue(stations.leftBy(world,cell).isEmpty(), "until the furnace is seen empty");
            assertTrue(j.retiredUncleared().isEmpty());
        }
    }

    @Test
    void anOrdinaryWithdrawalOfIdenticalCookedFishCannotProveItCameFromTheBatch(@TempDir Path temp) throws Exception {
        try (var db = VillagerDatabase.open(temp.resolve("villagers.db"))) {
            var j = new VillagerCookingJournal(db);
            var plan = batch(UUID.randomUUID(),actor,body,furnace);
            j.reserve(plan);
            j.prepare(plan,VillagerCookingJournal.Role.INPUT,plan.input());
            j.observe(plan,receipt(plan.input(),body,UUID.randomUUID(),2));
            var out = new ExactContainerTransfer.Request(plan.input().owner(),plan.key("output/0"),plan.actor(),plan.position(furnace),
                ContainerTransferDirection.WITHDRAW,plan.cooked(),2,Optional.empty(),Optional.of(ContainerSlotRole.OUTPUT));
            assertThrows(IOException.class,() -> j.prepare(plan,VillagerCookingJournal.Role.OUTPUT,out));
            assertThrows(IOException.class,() -> j.observe(plan,receipt(out,body,UUID.randomUUID(),2)));
            assertTrue(VillagerCookingJournal.remainingStorage(plan,j.movements(plan)).isEmpty());
        }
    }
}
