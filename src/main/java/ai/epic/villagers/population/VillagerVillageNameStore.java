package ai.epic.villagers.population;

import ai.epic.core.api.PluginKey;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Keeps the names a consumer gives villages (Villagers API 2.14; "A model writes
 * them") in the {@code village_names} table of {@link VillagerDatabase}, one row per village key,
 * with the bed slots that made up each named village in {@code village_name_beds}, and in memory
 * for the village reads that return them.
 *
 * <p>A village's key is the lowest bed-slot key of its cluster of beds, so it changes when that
 * bed's row is removed for good or a lower-keyed bed joins. The name is the village's, not the
 * key's (Minds, 2026-11-11: players must not find their village renamed by a roster change), so
 * {@link #follow} moves it: for each named village it looks where the beds it remembers are now
 * and takes the cluster holding most of them (ties: the lowest key). A name whose beds are all gone
 * is dropped; where two named villages' beds now share one cluster, the one with more of its beds
 * there keeps its name (ties: the lower old key) and the other's is dropped; when a village splits,
 * the name stays with the larger part and the rest is unnamed. A row from before beds were kept is
 * adopted while its key is still a village's, and dropped otherwise. Afterwards each named village
 * remembers its cluster's present beds.</p>
 *
 * <p>{@link #load} reads both tables once at startup and follows at once. {@link #set} writes the
 * row and the village's beds, as last told to {@link #load} or {@link #follow}, first and only then
 * updates memory, so a failed write leaves both as they were; {@link #follow} writes its moves and
 * drops in one transaction the same way. {@link #name} reads memory. The plugin calls
 * {@link #follow} whenever the roster changes, and publishes what it returns. A village that is
 * merely unobserved, its chunks unloaded, keeps its name. {@link #none} keeps everything in memory
 * only, for tests. Server-thread only.</p>
 */
public class VillagerVillageNameStore {
    private final VillagerDatabase database;
    private final Map<String, String> byVillage = new HashMap<>();
    private final Map<String, String> setBy = new HashMap<>();
    private final Map<String, Set<String>> beds = new HashMap<>();
    private Map<String, String> clusters = Map.of();

    /**
     * Creates the store.
     *
     * @param database the open database, or null for {@link #none}
     */
    public VillagerVillageNameStore(final VillagerDatabase database) {
        this.database = database;
    }

    /** @return a store that keeps nothing on disk */
    public static VillagerVillageNameStore none() {
        return new VillagerVillageNameStore(null);
    }

    /**
     * Reads every stored name and the beds remembered with it, then follows each to where its
     * village is now.
     *
     * @param clusterKeyByBedSlot every recorded bed slot's village key now
     * @return the names moved to a new key and dropped while following
     * @throws IOException when the tables cannot be read or the following cannot be written
     */
    public Followed load(final Map<String, String> clusterKeyByBedSlot) throws IOException {
        this.byVillage.clear();
        this.setBy.clear();
        this.beds.clear();
        if (this.database != null) {
            this.database.read(connection -> {
                try (PreparedStatement statement = connection.prepareStatement("SELECT village_key, name, set_by FROM village_names");
                    ResultSet row = statement.executeQuery()) {
                    while (row.next()) {
                        this.byVillage.put(row.getString("village_key"), row.getString("name"));
                        this.setBy.put(row.getString("village_key"), row.getString("set_by"));
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement("SELECT village_key, bed_slot_key FROM village_name_beds");
                    ResultSet row = statement.executeQuery()) {
                    while (row.next()) {
                        this.beds.computeIfAbsent(row.getString("village_key"), ignored -> new TreeSet<>()).add(row.getString("bed_slot_key"));
                    }
                }
                return null;
            });
            this.beds.keySet().retainAll(this.byVillage.keySet());
        }
        return this.follow(clusterKeyByBedSlot);
    }

    /**
     * Sets, replaces or clears a village's name, remembering the beds the village has now.
     *
     * @param villageKey the village
     * @param name the name, or empty to clear it
     * @param setBy the plugin that names it
     * @throws IOException when the rows cannot be written; nothing changes then
     */
    public void set(final String villageKey, final Optional<String> name, final PluginKey setBy) throws IOException {
        if (name.isEmpty()) {
            this.write(Map.of(), List.of(villageKey), Map.of());
            this.byVillage.remove(villageKey);
            this.setBy.remove(villageKey);
            this.beds.remove(villageKey);
            return;
        }
        final Set<String> now = this.bedsOf(villageKey);
        this.write(Map.of(villageKey, new String[] {name.orElseThrow(), setBy.value()}), List.of(), Map.of(villageKey, now));
        this.byVillage.put(villageKey, name.orElseThrow());
        this.setBy.put(villageKey, setBy.value());
        this.beds.put(villageKey, now);
    }

    /**
     * Reads a village's name.
     *
     * @param villageKey the village
     * @return its name, empty when none is stored
     */
    public Optional<String> name(final String villageKey) {
        return Optional.ofNullable(this.byVillage.get(villageKey));
    }

    /**
     * Moves each name to the key its village has now, drops the names of villages whose beds are all
     * gone or that lost a merge, and remembers every named village's present beds.
     *
     * @param clusterKeyByBedSlot every recorded bed slot's village key now
     * @return the names moved and dropped
     * @throws IOException when the changes cannot be written; memory keeps the earlier state then
     */
    public Followed follow(final Map<String, String> clusterKeyByBedSlot) throws IOException {
        this.clusters = Map.copyOf(clusterKeyByBedSlot);
        final Set<String> current = Set.copyOf(this.clusters.values());
        final List<Drop> dropped = new ArrayList<>();
        // Each named village's claim: the cluster holding most of the beds it remembers.
        final Map<String, String> target = new TreeMap<>();
        final Map<String, Integer> strength = new HashMap<>();
        for (String village : new TreeSet<>(this.byVillage.keySet())) {
            final Set<String> remembered = this.beds.getOrDefault(village, Set.of());
            if (remembered.isEmpty()) {
                // A row from before beds were kept: adopted while its key is still a village's.
                if (current.contains(village)) {
                    target.put(village, village);
                    strength.put(village, this.bedsOf(village).size());
                } else {
                    dropped.add(new Drop(village, this.byVillage.get(village), "no recorded resident is left"));
                }
                continue;
            }
            final Map<String, Integer> counts = new TreeMap<>();
            remembered.stream().map(this.clusters::get).filter(java.util.Objects::nonNull).forEach(key -> counts.merge(key, 1, Integer::sum));
            final Optional<Map.Entry<String, Integer>> most = counts.entrySet().stream()
                .max(Map.Entry.<String, Integer>comparingByValue().thenComparing(Map.Entry.comparingByKey(Comparator.reverseOrder())));
            if (most.isEmpty()) {
                dropped.add(new Drop(village, this.byVillage.get(village), "no recorded resident is left"));
            } else {
                target.put(village, most.orElseThrow().getKey());
                strength.put(village, most.orElseThrow().getValue());
            }
        }
        // Where two named villages claim one cluster, the one with more of its beds there keeps its name.
        final Map<String, String> keeper = new TreeMap<>();
        for (Map.Entry<String, String> claim : target.entrySet()) {
            final String rival = keeper.get(claim.getValue());
            if (rival == null) {
                keeper.put(claim.getValue(), claim.getKey());
            } else if (strength.get(claim.getKey()) > strength.get(rival)) {
                // Old keys are met in ascending order, so a tie stays with the lower one already kept.
                dropped.add(new Drop(rival, this.byVillage.get(rival), "its village merged into " + claim.getValue()
                    + ", which keeps the name " + this.byVillage.get(claim.getKey())));
                keeper.put(claim.getValue(), claim.getKey());
            } else {
                dropped.add(new Drop(claim.getKey(), this.byVillage.get(claim.getKey()), "its village merged into " + claim.getValue()
                    + ", which keeps the name " + this.byVillage.get(rival)));
            }
        }
        final List<Move> moved = new ArrayList<>();
        final Map<String, String[]> rows = new TreeMap<>();
        final Map<String, Set<String>> nowBeds = new TreeMap<>();
        final List<String> gone = new ArrayList<>(dropped.stream().map(Drop::villageKey).toList());
        for (Map.Entry<String, String> kept : keeper.entrySet()) {
            final String newKey = kept.getKey();
            final String oldKey = kept.getValue();
            final Set<String> present = this.bedsOf(newKey);
            if (!newKey.equals(oldKey)) {
                moved.add(new Move(oldKey, newKey, this.byVillage.get(oldKey)));
                gone.add(oldKey);
                rows.put(newKey, new String[] {this.byVillage.get(oldKey), this.setBy.getOrDefault(oldKey, "")});
                nowBeds.put(newKey, present);
            } else if (!present.equals(this.beds.getOrDefault(oldKey, Set.of()))) {
                nowBeds.put(newKey, present);
            }
        }
        // A key that is dropped or left and also taken over by a moved name is written, not deleted.
        gone.removeIf(rows::containsKey);
        if (!gone.isEmpty() || !rows.isEmpty() || !nowBeds.isEmpty()) {
            this.write(rows, gone, nowBeds);
        }
        final Map<String, String> names = new HashMap<>();
        final Map<String, String> setters = new HashMap<>();
        final Map<String, Set<String>> remembered = new HashMap<>();
        for (Map.Entry<String, String> kept : keeper.entrySet()) {
            names.put(kept.getKey(), this.byVillage.get(kept.getValue()));
            setters.put(kept.getKey(), this.setBy.getOrDefault(kept.getValue(), ""));
            remembered.put(kept.getKey(), this.bedsOf(kept.getKey()));
        }
        this.byVillage.clear();
        this.byVillage.putAll(names);
        this.setBy.clear();
        this.setBy.putAll(setters);
        this.beds.clear();
        this.beds.putAll(remembered);
        return new Followed(List.copyOf(moved), List.copyOf(dropped));
    }

    /** The bed slots of a village now, as last told. */
    private Set<String> bedsOf(final String villageKey) {
        final Set<String> present = new TreeSet<>();
        this.clusters.forEach((bed, cluster) -> {
            if (cluster.equals(villageKey)) {
                present.add(bed);
            }
        });
        return present;
    }

    /** Deletes the gone villages' rows, then writes the given name rows and bed lists, in one transaction. */
    private void write(final Map<String, String[]> rows, final List<String> gone, final Map<String, Set<String>> nowBeds) throws IOException {
        if (this.database == null) {
            return;
        }
        this.database.write(connection -> {
            try (PreparedStatement names = connection.prepareStatement("DELETE FROM village_names WHERE village_key = ?");
                PreparedStatement kept = connection.prepareStatement("DELETE FROM village_name_beds WHERE village_key = ?")) {
                for (String village : gone) {
                    names.setString(1, village);
                    names.addBatch();
                    kept.setString(1, village);
                    kept.addBatch();
                }
                for (String village : nowBeds.keySet()) {
                    kept.setString(1, village);
                    kept.addBatch();
                }
                names.executeBatch();
                kept.executeBatch();
            }
            try (PreparedStatement upsert = connection.prepareStatement(
                "INSERT INTO village_names (village_key, name, set_by) VALUES (?, ?, ?) "
                    + "ON CONFLICT(village_key) DO UPDATE SET name = excluded.name, set_by = excluded.set_by")) {
                for (Map.Entry<String, String[]> row : rows.entrySet()) {
                    upsert.setString(1, row.getKey());
                    upsert.setString(2, row.getValue()[0]);
                    upsert.setString(3, row.getValue()[1]);
                    upsert.addBatch();
                }
                upsert.executeBatch();
            }
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT OR IGNORE INTO village_name_beds (village_key, bed_slot_key) VALUES (?, ?)")) {
                for (Map.Entry<String, Set<String>> village : nowBeds.entrySet()) {
                    for (String bed : village.getValue()) {
                        insert.setString(1, village.getKey());
                        insert.setString(2, bed);
                        insert.addBatch();
                    }
                }
                insert.executeBatch();
            }
        });
    }

    /**
     * What one {@link #follow} changed.
     *
     * @param moved names that now stand under another village key
     * @param dropped names that were dropped
     */
    public record Followed(List<Move> moved, List<Drop> dropped) {
    }

    /**
     * A name that followed its village to a new key.
     *
     * @param oldKey the key it was stored under
     * @param newKey the village's key now
     * @param name the name
     */
    public record Move(String oldKey, String newKey, String name) {
    }

    /**
     * A name that was dropped.
     *
     * @param villageKey the key it was stored under
     * @param name the name
     * @param why why, for a log line
     */
    public record Drop(String villageKey, String name, String why) {
    }
}
