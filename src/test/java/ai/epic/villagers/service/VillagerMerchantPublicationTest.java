package ai.epic.villagers.service;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerEventCursor;
import ai.epic.villagers.api.VillagerMerchantReceipt;
import ai.epic.villagers.api.VillagerMerchantReplay;
import ai.epic.villagers.storage.VillagerDatabase;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Verifies independent durable merchant history, exact original attribution and immutable two-sided evidence. */
final class VillagerMerchantPublicationTest {
    @TempDir Path folder;

    @Test void coldReplayBindsHistoricalPartiesAndTimeAndDoesNotEnterGiftHistory() throws Exception {
        var paid = List.of(new ExchangeLine(new ItemKey("minecraft:dirt"), 3), new ExchangeLine(new ItemKey("minecraft:emerald"), 1));
        var result = new ExchangeLine(new ItemKey("minecraft:bread"), 7);
        var receipt = new VillagerMerchantReceipt(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), ActorId.random(),
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Instant.parse("2026-11-18T16:21:02.123456789Z"), paid, result);
        Path file = folder.resolve("native.db");
        var holder = VillagerDispositionService.HOLDER;
        VillagerEventCursor start;
        try (var db = VillagerDatabase.open(file); var sales = new VillagerMerchantPublication(db);
             var gifts = new VillagerGiftPublication(db)) {
            start = sales.replay(holder, Optional.empty(), 8).value().orElseThrow().nextCursor();
            sales.delivered(receipt);
            sales.delivered(receipt);
            var gift = gifts.replay(holder, Optional.empty(), 8).value().orElseThrow();
            assertTrue(gift.receipts().isEmpty());
            assertNotEquals(start.sourceId(), gift.nextCursor().sourceId());
            assertTrue(sales.replay(new PluginKey("other"), Optional.empty(), 8).value().isEmpty());
        }
        try (var db = VillagerDatabase.open(file); var sales = new VillagerMerchantPublication(db)) {
            var replay = sales.replay(holder, Optional.of(start), 8).value().orElseThrow();
            assertEquals(List.of(receipt), replay.receipts());
            assertEquals(start.sequence() + 1, replay.nextCursor().sequence());
            assertTrue(replay.gaps().isEmpty());
            var foreign = sales.replay(holder, Optional.of(new VillagerEventCursor(UUID.randomUUID(), 10)), 8).value().orElseThrow();
            assertTrue(foreign.gaps().contains(VillagerMerchantReplay.Gap.SOURCE_REPLACED));
            assertEquals(VillagerMerchantReceipt.StockSource.RESIDENT_CARRIED,replay.receipts().getFirst().source());
            var shop = new VillagerMerchantReceipt(UUID.randomUUID(),UUID.randomUUID(),receipt.playerId(),receipt.actorId(),
                receipt.identityId(),receipt.bodyId(),receipt.worldId(),receipt.settledAt(),paid,result,
                VillagerMerchantReceipt.StockSource.VILLAGE_STORE);
            sales.delivered(shop);
            var withSource = sales.replay(holder,Optional.of(replay.nextCursor()),8).value().orElseThrow();
            assertEquals(List.of(shop),withSource.receipts());
            assertThrows(java.io.IOException.class,() -> sales.delivered(new VillagerMerchantReceipt(receipt.operationId(),
                receipt.sessionId(),receipt.playerId(),receipt.actorId(),receipt.identityId(),receipt.bodyId(),receipt.worldId(),
                receipt.settledAt(),paid,result,VillagerMerchantReceipt.StockSource.VILLAGE_STORE)));
            var changed = new VillagerMerchantReceipt(receipt.operationId(), receipt.sessionId(), receipt.playerId(), receipt.actorId(),
                receipt.identityId(), receipt.bodyId(), receipt.worldId(), receipt.settledAt(), paid,
                new ExchangeLine(result.item(), 99));
            assertThrows(java.io.IOException.class, () -> sales.delivered(changed));
        }
    }
}
