package ai.epic.villagers.service;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerEventCursor;
import ai.epic.villagers.api.VillagerGiftReceipt;
import ai.epic.villagers.api.VillagerAcceptedGiftReceipt;
import ai.epic.villagers.api.VillagerGroundPickup;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.villagers.api.VillagerGiftReplay;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises original physical receipt deduplication and offline memory replay through real SQLite. */
final class VillagerGiftPublicationTest {
    @TempDir Path folder;
    private final UUID player = UUID.randomUUID(), character = UUID.randomUUID(), world = UUID.randomUUID();
    private final ActorId actor = ActorId.random();
    private final ItemKey bread = new ItemKey("minecraft:bread");

    private VillagerGiftReceipt accepted(final int amount) {
        return new VillagerGiftReceipt(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), player, actor,
            character, UUID.randomUUID(), world, Instant.parse("2026-11-18T10:20:01.987654321Z"),
            List.of(new ExchangeLine(bread, amount)));
    }

    @Test void unifiedReplayKeepsOriginalWindowAndGroundActsInOrderAcrossColdPagesAndLegacyReads() throws Exception {
        var window = accepted(1);
        var pickup = new VillagerGroundPickup(new PickupRequestId(UUID.randomUUID()),UUID.randomUUID(),UUID.randomUUID(),bread,2);
        var ground = new VillagerAcceptedGiftReceipt(pickup.receiptId(),UUID.randomUUID(),player,actor,character,UUID.randomUUID(),
            world,Instant.parse("2026-11-18T11:30:00.123456789Z"),List.of(new ExchangeLine(bread,2)),
            VillagerAcceptedGiftReceipt.Source.AGREED_GROUND_PICKUP,Optional.empty(),Optional.of(pickup));
        var file = folder.resolve("mixed.db");
        VillagerEventCursor cursor;
        try (var db = VillagerDatabase.open(file); var journal = new VillagerGiftPublication(db)) {
            var initial = journal.accepted(VillagerDispositionService.HOLDER,Optional.empty(),1).value().orElseThrow();
            assertEquals(Set.of(VillagerGiftReplay.Gap.PRIOR_HISTORY_UNKNOWN),initial.gaps());
            journal.delivered(window);
            journal.delivered(ground);
            var first = journal.accepted(VillagerDispositionService.HOLDER,Optional.of(initial.nextCursor()),1).value().orElseThrow();
            assertEquals(List.of(VillagerAcceptedGiftReceipt.window(window)),first.receipts());
            cursor = first.nextCursor();
        }
        try (var db = VillagerDatabase.open(file); var reopened = new VillagerGiftPublication(db)) {
            reopened.delivered(ground);
            assertTrue(reopened.accepted(new PluginKey("unauthorized"),Optional.of(cursor),8).value().isEmpty());
            var page = reopened.accepted(VillagerDispositionService.HOLDER,Optional.of(cursor),1).value().orElseThrow();
            assertEquals(List.of(ground),page.receipts());
            assertEquals(cursor.sequence()+1,page.highWater());
            assertTrue(page.gaps().isEmpty());
            var old = reopened.replay(VillagerDispositionService.HOLDER,Optional.of(cursor),1).value().orElseThrow();
            assertEquals(page.nextCursor(),old.nextCursor()); assertTrue(old.receipts().isEmpty());
            var retained = reopened.replay(VillagerDispositionService.HOLDER,Optional.empty(),4).value().orElseThrow();
            assertEquals(List.of(window),retained.receipts());
        }
    }

    @Test void privateAcceptedSubsetSurvivesRestartReplayAndRetiresOnlyWithItsWorld() throws Exception {
        final var receipt = accepted(3);
        final Path file = folder.resolve("state.db");
        final VillagerEventCursor starting;
        try (var db = VillagerDatabase.open(file); var publication = new VillagerGiftPublication(db)) {
            final var first = publication.replay(VillagerDispositionService.HOLDER, Optional.empty(), 8).value().orElseThrow();
            assertEquals(Set.of(VillagerGiftReplay.Gap.PRIOR_HISTORY_UNKNOWN), first.gaps());
            starting = first.nextCursor();
            publication.delivered(receipt);
            publication.delivered(receipt);
            assertTrue(publication.replay(new PluginKey("other"), Optional.empty(), 8).value().isEmpty());
        }
        try (var db = VillagerDatabase.open(file); var reopened = new VillagerGiftPublication(db)) {
            final var page = reopened.replay(VillagerDispositionService.HOLDER, Optional.of(starting), 8).value().orElseThrow();
            assertEquals(List.of(receipt), page.receipts());
            assertEquals(starting.sequence() + 1L, page.nextCursor().sequence());
            assertTrue(page.gaps().isEmpty());
            final var replacementCursor = new VillagerEventCursor(UUID.randomUUID(), 9000);
            final var fromNewSource = reopened.replay(VillagerDispositionService.HOLDER, Optional.of(replacementCursor), 8).value().orElseThrow();
            assertEquals(List.of(receipt), fromNewSource.receipts());
            assertTrue(fromNewSource.gaps().contains(VillagerGiftReplay.Gap.SOURCE_REPLACED));
            db.writeDurable(c -> {
                try (var remove = c.prepareStatement("DELETE FROM gift_receipt_journal WHERE world_id=?")) {
                    remove.setString(1, world.toString());
                    assertEquals(1, remove.executeUpdate());
                }
            });
            final var removed = reopened.replay(VillagerDispositionService.HOLDER, Optional.of(starting), 8).value().orElseThrow();
            assertTrue(removed.receipts().isEmpty());
            assertEquals(Set.of(VillagerGiftReplay.Gap.RETAINED_HISTORY_GAP), removed.gaps());
        }
    }

    @Test void unchangedReceiptRemainsIdempotentAfterThePublicEventRetentionLimit() throws Exception {
        final var original = accepted(4);
        try (var db = VillagerDatabase.open(folder.resolve("state.db")); var gifts = new VillagerGiftPublication(db)) {
            gifts.delivered(original);
            for (int count = 0; count < VillagerPublicationJournal.CAPACITY; count++) {
                gifts.delivered(accepted(1));
            }
            gifts.delivered(original);
            final var first = gifts.replay(VillagerDispositionService.HOLDER, Optional.empty(), 2).value().orElseThrow();
            assertEquals(List.of(original), first.receipts());
            assertEquals(VillagerPublicationJournal.CAPACITY + 2L, first.highWater());
            var different = new VillagerGiftReceipt(original.operationId(), original.sessionId(), original.closeEventId(),
                player, actor, character, original.bodyId(), world, original.acceptedAt(), List.of(new ExchangeLine(bread, 5)));
            assertThrows(IOException.class, () -> gifts.delivered(different));
        }
    }
}
