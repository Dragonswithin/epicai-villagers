package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerTraderTripStore}: a trip and a trader's last day of departure
 * survive a new store over the same database with every field, a saved trip replaces the earlier
 * one, and an ended trip is gone while the day stays; a relief trip is known as one after a restart;
 * and when relief last set out for each village, and when each village last sent relief, survive a restart, the
 * latest time kept.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerTraderTripStoreTest {
    @Test
    void aTripAndItsDaySurviveARestart(final VillagerDatabase database) throws IOException {
        final UUID trader = UUID.randomUUID();
        final UUID transit = UUID.randomUUID();
        final Map<String, Integer> carried = new LinkedHashMap<>();
        carried.put("minecraft:bread", 40);
        carried.put("minecraft:oak_log", 64);
        final VillagerTraderTripStore.Row row = new VillagerTraderTripStore.Row(
            trader, UUID.randomUUID(), UUID.randomUUID(), "village-a", "village-b", "OUTBOUND", Optional.of(transit), carried,
            Map.of("minecraft:bucket", 3), true, Optional.of(Map.of("minecraft:wheat", 7)));
        final VillagerTraderTripStore store = new VillagerTraderTripStore(database);
        store.load();
        store.save(new VillagerTraderTripStore.Row(trader, row.visitId(), row.actorId(), "village-a", "village-b", "LOADING",
            Optional.empty(), Map.of(), Map.of(), true, Optional.empty()));
        store.save(row);
        store.day(trader, 12L);

        final VillagerTraderTripStore restarted = new VillagerTraderTripStore(database);
        restarted.load();
        assertEquals(List.of(row), restarted.trips());
        assertEquals(Optional.of(12L), restarted.lastDay(trader));

        restarted.end(trader);
        final VillagerTraderTripStore again = new VillagerTraderTripStore(database);
        again.load();
        assertTrue(again.trips().isEmpty());
        assertEquals(Optional.of(12L), again.lastDay(trader), "the day of departure outlives the trip");
    }

    @Test
    void originalWithdrawalTermsSurviveAndSettledStepsAreRemoved(final VillagerDatabase database) throws IOException {
        final var trader = UUID.randomUUID();
        final var visit = UUID.randomUUID();
        final var actor = UUID.randomUUID();
        final var world = UUID.randomUUID();
        final var iron = new ItemKey("minecraft:iron_ingot");
        final var first = new VillagerTraderTripStore.LoadStep(UUID.randomUUID(), world, new BlockCoordinate(1, 64, 2), iron, 1);
        final var second = new VillagerTraderTripStore.LoadStep(UUID.randomUUID(), world, new BlockCoordinate(3, 64, 2), iron, 2);
        final var store = new VillagerTraderTripStore(database);
        store.save(new VillagerTraderTripStore.Row(trader, visit, actor, "source", "host", "LOADING", Optional.empty(),
            Map.of(), Map.of(), false, Optional.of(Map.of()), false, List.of(first, second)));

        final var reopened = new VillagerTraderTripStore(database);
        reopened.load();
        assertEquals(List.of(first, second), reopened.trips().getFirst().loading());

        final var settled = new VillagerTraderTripStore.Row(trader, visit, actor, "source", "host", "LOADING",
            Optional.empty(), Map.of(iron.value(), 1), Map.of(), false, Optional.of(Map.of()), false, List.of(second));
        reopened.save(settled);
        store.load();
        assertEquals(List.of(settled), store.trips());
        store.end(trader);
        reopened.load();
        assertTrue(reopened.trips().isEmpty());
    }

    @Test
    void aReliefTripIsKnownAsOneAfterARestartAndForgottenWithItsTrip(final VillagerDatabase database) throws IOException {
        final UUID trader = UUID.randomUUID();
        final VillagerTraderTripStore.Row relief = new VillagerTraderTripStore.Row(
            trader, UUID.randomUUID(), UUID.randomUUID(), "village-a", "village-b", "DELIVERING", Optional.empty(),
            Map.of("minecraft:wheat_seeds", 64), Map.of(), false, Optional.empty(), true);
        final VillagerTraderTripStore store = new VillagerTraderTripStore(database);
        store.load();
        store.save(relief);
        final VillagerTraderTripStore restarted = new VillagerTraderTripStore(database);
        restarted.load();
        assertEquals(List.of(relief), restarted.trips());
        assertTrue(restarted.trips().getFirst().relief());

        // The same trader's next, ordinary trip is no relief.
        restarted.end(trader);
        restarted.save(new VillagerTraderTripStore.Row(trader, relief.visitId(), relief.actorId(), "village-a", "village-b", "LOADING",
            Optional.empty(), Map.of(), Map.of(), false, Optional.empty()));
        final VillagerTraderTripStore again = new VillagerTraderTripStore(database);
        again.load();
        assertTrue(!again.trips().getFirst().relief());
    }

    @Test
    void whenReliefLastSetOutForAVillageOutlivesARestartAndTheLatestIsKept(final VillagerDatabase database) throws IOException {
        final VillagerTraderTripStore store = new VillagerTraderTripStore(database);
        store.load();
        assertEquals(OptionalLong.empty(), store.reliefSetOut("village-b"));
        store.reliefSetOut("village-b", 1_000L);
        store.reliefSetOut("village-b", 50_000L);
        store.reliefSetOut("village-c", 7L);
        store.reliefSentFrom("village-a", 49_000L);

        final VillagerTraderTripStore restarted = new VillagerTraderTripStore(database);
        restarted.load();
        assertEquals(OptionalLong.of(50_000L), restarted.reliefSetOut("village-b"));
        assertEquals(OptionalLong.of(7L), restarted.reliefSetOut("village-c"));
        assertEquals(OptionalLong.empty(), restarted.reliefSetOut("village-a"));
        assertEquals(OptionalLong.of(49_000L), restarted.reliefSentFrom("village-a"));
        assertEquals(OptionalLong.empty(), restarted.reliefSentFrom("village-b"));
    }
}
