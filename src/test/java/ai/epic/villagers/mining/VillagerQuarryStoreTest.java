package ai.epic.villagers.mining;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemStackSnapshot;
import ai.epic.core.api.inventory.PickupReceipt;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.world.WorldActionDrop;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.WorldActionRequestId;

import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.Optional;
import java.util.OptionalInt;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerQuarryStore}: quarries survive a save and load with their progress,
 * a village key's colons included. Break adoption checks the original intent and advances the
 * matching cursor once, while a stale attempt leaves both records intact. A pickup marked
 * for review keeps its original evidence without reentering automatic recovery after restart.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerQuarryStoreTest {
    @Test
    void keepsQuarriesAndTheirProgress(final VillagerDatabase database) throws IOException {
        final VillagerQuarryStore store = new VillagerQuarryStore(database);
        final VillagerQuarryStore.Quarry quarry = new VillagerQuarryStore.Quarry(10, -20, 70, 3, 16, 41, true);
        store.save("world:1:2:3", quarry);
        assertEquals(Map.of("world:1:2:3", quarry), store.load());
        assertEquals(42, quarry.advanced().next());

        store.save("world:1:2:3", quarry.advanced());
        assertEquals(Map.of("world:1:2:3", quarry.advanced()), store.load());
    }
    @Test
    void retainsAndAdoptsOnlyTheOriginalBreakAtItsRecordedCursor(@TempDir Path folder) throws IOException {
        var file = folder.resolve(VillagerDatabase.FILE_NAME);
        var pit = new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, 83, false);
        var cut = VillagerQuarryLayout.cells(40, 0, 64, 0, 16).get(83);
        var target = new BlockCoordinate(cut.x(), cut.y(), cut.z());
        var actor = new ActorId(UUID.randomUUID());
        var world = UUID.randomUUID();
        var original = new VillagerQuarryStore.BreakIntent(new WorldActionRequestId(UUID.randomUUID()),
            actor, world, 40, 0, 0, 83, target, "minecraft:stone");
        var foreign = new VillagerQuarryStore.BreakIntent(new WorldActionRequestId(UUID.randomUUID()),
            actor, world, 40, 0, 0, 83, target, "minecraft:stone");
        var drop = new WorldActionDrop(UUID.randomUUID(), UUID.randomUUID(), world, new ItemKey("minecraft:coal"), 3);
        var side = new VillagerQuarryStore.BreakIntent(new WorldActionRequestId(UUID.randomUUID()),
            actor, world, 40, 0, 0, 83, new BlockCoordinate(cut.x(), cut.y(), cut.z() + 1), "minecraft:coal_ore");
        try (var database = VillagerDatabase.open(file)) {
            var store = new VillagerQuarryStore(database);
            store.save("village", pit);
            store.save("side", pit);
            assertTrue(store.beginBreak("village", original));
            assertTrue(store.beginBreak("village", original));
            assertFalse(store.beginBreak("village", foreign));
            assertTrue(store.beginBreak("side", side));
        }
        try (var database = VillagerDatabase.open(file)) {
            var reopened = new VillagerQuarryStore(database);
            assertFalse(reopened.adoptLayoutBreak("village", foreign, List.of()));
            assertFalse(reopened.adoptLayoutBreak("side", side, List.of()));
            reopened.save("village", pit.advanced());
            assertFalse(reopened.adoptLayoutBreak("village", original, List.of()));
            assertEquals(Map.of("village", original, "side", side), reopened.loadBreaks());
            reopened.save("village", pit);
            assertTrue(reopened.adoptLayoutBreak("village", original, List.of(drop)));
            assertFalse(reopened.adoptLayoutBreak("village", original, List.of(drop)));
            assertEquals(Map.of("village", pit.advanced(), "side", pit), reopened.load());
            assertEquals(Map.of("side", side), reopened.loadBreaks());
        }
        try (var database = VillagerDatabase.open(file)) {
            var reopened = new VillagerQuarryStore(database);
            assertEquals(List.of(new VillagerQuarryStore.OwedPickup(original.request(), actor, drop, Optional.empty())),
                reopened.loadPickups("village"));
            var pickup = new PickupRequestId(UUID.randomUUID());
            reopened.recordPickup("village", original.request(), drop, pickup);
            var taken = new ItemStackSnapshot(drop.item(), 2, 64, OptionalInt.empty(), OptionalInt.empty(),
                false, Map.of(), false, Optional.empty(), Optional.empty(), Map.of());
            var foreignReceipt = new PickupReceipt(UUID.randomUUID(), new PickupRequestId(UUID.randomUUID()), actor,
                drop.entityId(), taken, 5, Instant.EPOCH);
            reopened.settlePickup("village", foreignReceipt);
            assertEquals(3, reopened.loadPickups("village").getFirst().drop().amount());
            var receipt = new PickupReceipt(UUID.randomUUID(), pickup, actor, drop.entityId(), taken, 5, Instant.EPOCH);
            reopened.settlePickup("village", receipt);
            reopened.settlePickup("village", receipt);
            assertEquals(1, reopened.loadPickups("village").getFirst().drop().amount());
            final var remainder = reopened.loadPickups("village").getFirst();
            assertTrue(remainder.pickup().isEmpty());
            reopened.reviewPickup("village", remainder, "original_drop_unavailable");
        }
        try (var database = VillagerDatabase.open(file)) {
            final var reopened = new VillagerQuarryStore(database);
            assertTrue(reopened.loadPickups("village").isEmpty());
            assertEquals(pit.advanced(), reopened.load().get("village"));
            final var evidence = database.read(connection -> {
                try (var statement = connection.prepareStatement("""
                    SELECT request_id, entity_id, amount, review_reason
                    FROM quarry_pickup_owed WHERE village_key='village'
                    """); var rows = statement.executeQuery()) {
                    assertTrue(rows.next());
                    final var retained = List.of(rows.getString("request_id"), rows.getString("entity_id"),
                        rows.getString("amount"), rows.getString("review_reason"));
                    assertFalse(rows.next());
                    return retained;
                }
            });
            assertEquals(List.of(original.request().value().toString(), drop.entityId().toString(),
                "1", "original_drop_unavailable"), evidence);
        }
    }
}
