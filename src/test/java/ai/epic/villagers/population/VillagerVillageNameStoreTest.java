package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.PluginKey;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerVillageNameStore#follow}: a name follows its village's beds to a
 * new key when a lower bed joins or the lowest is removed, also in a store opened afresh over the
 * same database; it is dropped when all its beds are gone; a merge keeps the larger village's name
 * and a split keeps the name with the larger part; and a row from before beds were kept is adopted
 * while its key is still a village's.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerVillageNameStoreTest {
    private static final PluginKey MINDS = new PluginKey("epicai-minds");

    @Test
    void aLowerBedJoiningOrTheLowestLeavingMovesTheNameAlsoAfterARestart(final VillagerDatabase database) throws IOException {
        final VillagerVillageNameStore store = new VillagerVillageNameStore(database);
        store.load(Map.of("b", "b", "c", "b"));
        store.set("b", Optional.of("Hollowmere"), MINDS);

        final VillagerVillageNameStore.Followed joined = store.follow(Map.of("a", "a", "b", "a", "c", "a"));
        assertEquals(List.of(new VillagerVillageNameStore.Move("b", "a", "Hollowmere")), joined.moved());
        assertEquals(Optional.of("Hollowmere"), store.name("a"));
        assertEquals(Optional.empty(), store.name("b"));
        assertTrue(store.follow(Map.of("a", "a", "b", "a", "c", "a")).moved().isEmpty(), "nothing moves twice");

        final VillagerVillageNameStore restarted = new VillagerVillageNameStore(database);
        final VillagerVillageNameStore.Followed left = restarted.load(Map.of("b", "b", "c", "b"));
        assertEquals(List.of(new VillagerVillageNameStore.Move("a", "b", "Hollowmere")), left.moved(), "the lowest bed is gone");
        assertEquals(Optional.of("Hollowmere"), restarted.name("b"));

        final VillagerVillageNameStore.Followed gone = restarted.follow(Map.of("z", "z"));
        assertEquals(List.of("b"), gone.dropped().stream().map(VillagerVillageNameStore.Drop::villageKey).toList());
        assertEquals(Optional.empty(), restarted.name("b"));
        final VillagerVillageNameStore empty = new VillagerVillageNameStore(database);
        empty.load(Map.of("b", "b", "c", "b"));
        assertEquals(Optional.empty(), empty.name("b"), "a dropped name does not come back with its beds");
    }

    @Test
    void aMergeKeepsTheLargerVillagesNameAndASplitKeepsItWithTheLargerPart(final VillagerDatabase database) throws IOException {
        final VillagerVillageNameStore store = new VillagerVillageNameStore(database);
        store.load(Map.of("a", "a", "m", "m", "n", "m", "o", "m"));
        store.set("a", Optional.of("Smallford"), MINDS);
        store.set("m", Optional.of("Bigholt"), MINDS);

        final VillagerVillageNameStore.Followed merged = store.follow(Map.of("a", "a", "k", "a", "m", "a", "n", "a", "o", "a"));
        assertEquals(Optional.of("Bigholt"), store.name("a"), "three beds outweigh one");
        assertEquals(List.of("Smallford"), merged.dropped().stream().map(VillagerVillageNameStore.Drop::name).toList());
        assertEquals(List.of(new VillagerVillageNameStore.Move("m", "a", "Bigholt")), merged.moved());

        final VillagerVillageNameStore.Followed split = store.follow(Map.of("a", "a", "k", "a", "m", "m", "n", "m", "o", "m"));
        assertEquals(Optional.of("Bigholt"), store.name("m"), "the part with most of its beds keeps the name");
        assertEquals(Optional.empty(), store.name("a"));
        assertEquals(1, split.moved().size());
        assertTrue(split.dropped().isEmpty());
    }

    @Test
    void aRowFromBeforeBedsWereKeptIsAdoptedWhileItsKeyIsStillAVillages(final VillagerDatabase database) throws IOException {
        database.write(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO village_names (village_key, name, set_by) VALUES (?, ?, ?)")) {
                for (String village : List.of("b", "gone")) {
                    insert.setString(1, village);
                    insert.setString(2, "Name of " + village);
                    insert.setString(3, MINDS.value());
                    insert.addBatch();
                }
                insert.executeBatch();
            }
        });
        final VillagerVillageNameStore store = new VillagerVillageNameStore(database);
        final VillagerVillageNameStore.Followed adopted = store.load(Map.of("b", "b", "c", "b"));
        assertEquals(Optional.of("Name of b"), store.name("b"));
        assertEquals(List.of("gone"), adopted.dropped().stream().map(VillagerVillageNameStore.Drop::villageKey).toList());

        // Its beds are remembered now, so it follows like any other.
        store.follow(Map.of("a", "a", "b", "a", "c", "a"));
        assertEquals(Optional.of("Name of b"), store.name("a"));
    }
}
