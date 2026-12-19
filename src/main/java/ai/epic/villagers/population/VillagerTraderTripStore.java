package ai.epic.villagers.population;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

/**
 * Keeps travelling traders' trips under way, the day each trader last set out (Villagers API
 * 2.15) and when the last relief trip for each village set out, in the {@code trader_trips},
 * {@code trader_trip_before}, {@code trader_trip_relief}, {@code trader_trip_loading}, {@code trader_days}, {@code relief_set_out} and
 * {@code relief_sent_from} tables of {@link VillagerDatabase}, so a server restart in the middle of a journey
 * resumes it with the request Core itself resumes, a trader does not set out again the morning after a
 * restart, and neither the order in which villages are served relief ({@code VillagerReliefRule#order}) nor a
 * supplier's one relief a day is reset.
 *
 * <p>One row per trader with a trip under way: its visit and actor, the two villages, the phase the
 * runtime's {@code VillagerTravellingTraders} had reached, Core's transit request while on the
 * road, what it took to sell and what it looks to buy (both as text, {@code item=amount} and item
 * keys joined by {@code ;}), and whether an operator sent it as a stand-in. What the trader held of
 * its own before the trip is kept beside it in {@code trader_trip_before}, a table of its own so
 * that trips stored before it existed read as "not known", and so after a restart the trader puts
 * back only the village's goods. The ordered loading rows preserve original chest coordinates,
 * amounts and per-step identities alongside the trip. Loading queue and settled cargo changes
 * commit together through the durable database write before the in-memory row advances.
 * Older trips have no recorded loading queue.
 * {@link #save} replaces a
 * trader's row, {@link #end} deletes it; {@link #lastDay} and {@link #day} keep the day of game time of the
 * last departure. {@link #reliefSetOut(String)} and {@link #reliefSetOut(String, long)} keep, by the
 * village's key, the world's game time (which {@code /time set} does not move back) when its last
 * relief trip set out, and {@link #reliefSentFrom(String)} and {@link #reliefSentFrom(String, long)} the
 * same of the village that sent it; a village whose key changes reads as never served and as having sent none. {@link #none} keeps
 * everything in memory only, for tests. Not thread-safe; used on the server thread.</p>
 */
public class VillagerTraderTripStore {
    private final VillagerDatabase database;
    private final Map<UUID, Row> trips = new LinkedHashMap<>();
    private final Map<UUID, Long> days = new HashMap<>();
    private final Map<String, Long> reliefSetOut = new HashMap<>();
    private final Map<String, Long> reliefSentFrom = new HashMap<>();

    /**
     * Creates the store.
     *
     * @param database Villagers' database, or null to keep trips in memory only
     */
    public VillagerTraderTripStore(final VillagerDatabase database) {
        this.database = database;
    }

    /** @return a store that keeps trips in memory only */
    public static VillagerTraderTripStore none() {
        return new VillagerTraderTripStore(null);
    }

    /** Whether this store can commit source terms before physical dispatch. */
    public boolean persistent() {
        return this.database != null;
    }

    /**
     * Reads every stored trip and day.
     *
     * @throws IOException when the tables cannot be read or a row cannot be understood
     */
    public void load() throws IOException {
        this.trips.clear();
        this.days.clear();
        this.reliefSetOut.clear();
        this.reliefSentFrom.clear();
        if (this.database == null) {
            return;
        }
        this.database.read(connection -> {
            final Map<UUID, List<LoadStep>> loading = new HashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT identity_id, step_id, world_id, x, y, z, item, amount FROM trader_trip_loading ORDER BY queue_index");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    try {
                        final UUID identity = UUID.fromString(row.getString("identity_id"));
                        loading.computeIfAbsent(identity, ignored -> new ArrayList<>()).add(new LoadStep(
                            UUID.fromString(row.getString("step_id")), UUID.fromString(row.getString("world_id")),
                            new BlockCoordinate(row.getInt("x"), row.getInt("y"), row.getInt("z")),
                            new ItemKey(row.getString("item")), row.getInt("amount")));
                    } catch (IllegalArgumentException malformed) {
                        throw new IOException("A stored trader load step cannot be read: " + malformed.getMessage(), malformed);
                    }
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT t.identity_id, visit_id, actor_id, home_village, host_village, phase, transit_id, carried, wanted, stand_in, held,"
                    + " r.identity_id AS relief FROM trader_trips t LEFT JOIN trader_trip_before b ON b.identity_id = t.identity_id"
                    + " LEFT JOIN trader_trip_relief r ON r.identity_id = t.identity_id ORDER BY t.rowid");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    try {
                        final UUID identity = UUID.fromString(row.getString("identity_id"));
                        this.trips.put(identity, new Row(
                            identity, UUID.fromString(row.getString("visit_id")), UUID.fromString(row.getString("actor_id")),
                            row.getString("home_village"), row.getString("host_village"), row.getString("phase"),
                            Optional.ofNullable(row.getString("transit_id")).map(UUID::fromString),
                            amounts(row.getString("carried")), amounts(row.getString("wanted")), row.getInt("stand_in") != 0,
                            Optional.ofNullable(row.getString("held")).map(VillagerTraderTripStore::amounts),
                            row.getString("relief") != null, loading.getOrDefault(identity, List.of())
                        ));
                    } catch (IllegalArgumentException malformed) {
                        throw new IOException("A stored trader trip cannot be read: " + malformed.getMessage(), malformed);
                    }
                }
            }
            try (PreparedStatement statement = connection.prepareStatement("SELECT identity_id, last_day FROM trader_days");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    this.days.put(UUID.fromString(row.getString("identity_id")), row.getLong("last_day"));
                }
            }
            try (PreparedStatement statement = connection.prepareStatement("SELECT village_key, game_time FROM relief_set_out");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    this.reliefSetOut.put(row.getString("village_key"), row.getLong("game_time"));
                }
            }
            try (PreparedStatement statement = connection.prepareStatement("SELECT village_key, game_time FROM relief_sent_from");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    this.reliefSentFrom.put(row.getString("village_key"), row.getLong("game_time"));
                }
            }
            return null;
        });
    }

    /** @return the trips under way, in the order first stored */
    public List<Row> trips() {
        return List.copyOf(this.trips.values());
    }

    /**
     * Stores a trader's trip as it now stands.
     *
     * @param row the trip
     * @throws IOException if the write fails. The prior row remains current for a durable loading
     *     change. Ordinary trips keep their existing in-memory fallback.
     */
    public void save(final Row row) throws IOException {
        final Row prior = this.trips.get(row.identityId());
        final boolean durableLoad = !row.loading().isEmpty() || prior != null && !prior.loading().isEmpty();
        if (this.database == null || !durableLoad) {
            this.trips.put(row.identityId(), row);
        }
        if (this.database == null) {
            return;
        }
        final VillagerDatabase.Write change = connection -> {
            try (PreparedStatement upsert = connection.prepareStatement(
                "INSERT OR REPLACE INTO trader_trips (identity_id, visit_id, actor_id, home_village, host_village, phase,"
                    + " transit_id, carried, wanted, stand_in) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                upsert.setString(1, row.identityId().toString());
                upsert.setString(2, row.visitId().toString());
                upsert.setString(3, row.actorId().toString());
                upsert.setString(4, row.homeVillage());
                upsert.setString(5, row.hostVillage());
                upsert.setString(6, row.phase());
                upsert.setString(7, row.transitId().map(UUID::toString).orElse(null));
                upsert.setString(8, text(row.carried()));
                upsert.setString(9, text(row.wanted()));
                upsert.setInt(10, row.standIn() ? 1 : 0);
                upsert.executeUpdate();
            }
            try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM trader_trip_loading WHERE identity_id = ?")) {
                delete.setString(1, row.identityId().toString());
                delete.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO trader_trip_loading (identity_id, queue_index, step_id, world_id, x, y, z, item, amount)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                int index = 0;
                for (LoadStep step : row.loading()) {
                    insert.setString(1, row.identityId().toString());
                    insert.setInt(2, index++);
                    insert.setString(3, step.id().toString());
                    insert.setString(4, step.world().toString());
                    insert.setInt(5, step.chest().x());
                    insert.setInt(6, step.chest().y());
                    insert.setInt(7, step.chest().z());
                    insert.setString(8, step.item().value());
                    insert.setInt(9, step.amount());
                    insert.addBatch();
                }
                insert.executeBatch();
            }
            if (row.relief()) {
                try (PreparedStatement upsert = connection.prepareStatement(
                    "INSERT OR REPLACE INTO trader_trip_relief (identity_id) VALUES (?)")) {
                    upsert.setString(1, row.identityId().toString());
                    upsert.executeUpdate();
                }
            }
            if (row.before().isPresent()) {
                try (PreparedStatement upsert = connection.prepareStatement(
                    "INSERT OR REPLACE INTO trader_trip_before (identity_id, held) VALUES (?, ?)")) {
                    upsert.setString(1, row.identityId().toString());
                    upsert.setString(2, text(row.before().orElseThrow()));
                    upsert.executeUpdate();
                }
            }
        };
        if (durableLoad) {
            this.database.writeDurable(change);
            this.trips.put(row.identityId(), row);
        } else {
            this.database.write(change);
        }
    }

    /**
     * Forgets a trader's trip, which has ended.
     *
     * @param identityId the trader
     * @throws IOException when the row cannot be deleted; memory forgets it anyway
     */
    public void end(final UUID identityId) throws IOException {
        this.trips.remove(identityId);
        if (this.database == null) {
            return;
        }
        this.database.write(connection -> {
            for (String table : List.of("trader_trips", "trader_trip_before", "trader_trip_relief", "trader_trip_loading")) {
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + table + " WHERE identity_id = ?")) {
                    delete.setString(1, identityId.toString());
                    delete.executeUpdate();
                }
            }
        });
    }

    /**
     * Reads the day of game time a trader last set out (before 2026-11-13 the world's full-time day, which reads as
     * long past).
     *
     * @param identityId the trader
     * @return the day, empty when it has never set out
     */
    public Optional<Long> lastDay(final UUID identityId) {
        return Optional.ofNullable(this.days.get(identityId));
    }

    /**
     * Reads when the last relief trip for a village set out.
     *
     * @param villageKey the village relief went to
     * @return the world's game time then, empty when no relief trip has set out for it
     */
    public OptionalLong reliefSetOut(final String villageKey) {
        final Long gameTime = this.reliefSetOut.get(villageKey);
        return gameTime == null ? OptionalLong.empty() : OptionalLong.of(gameTime);
    }

    /**
     * Records that a relief trip set out for a village, replacing the time before.
     *
     * @param villageKey the village relief goes to
     * @param gameTime the world's game time now
     * @throws IOException when it cannot be written; memory keeps it anyway
     */
    public void reliefSetOut(final String villageKey, final long gameTime) throws IOException {
        this.reliefSetOut.put(villageKey, gameTime);
        if (this.database == null) {
            return;
        }
        this.database.write(connection -> {
            try (PreparedStatement upsert = connection.prepareStatement(
                "INSERT OR REPLACE INTO relief_set_out (village_key, game_time) VALUES (?, ?)")) {
                upsert.setString(1, villageKey);
                upsert.setLong(2, gameTime);
                upsert.executeUpdate();
            }
        });
    }

    /**
     * Reads when a village last sent relief.
     *
     * @param villageKey the supplier
     * @return the world's game time then, empty when it has sent none
     */
    public OptionalLong reliefSentFrom(final String villageKey) {
        final Long gameTime = this.reliefSentFrom.get(villageKey);
        return gameTime == null ? OptionalLong.empty() : OptionalLong.of(gameTime);
    }

    /**
     * Records that a village sent relief, replacing the time before.
     *
     * @param villageKey the supplier
     * @param gameTime the world's game time now
     * @throws IOException when it cannot be written; memory keeps it anyway
     */
    public void reliefSentFrom(final String villageKey, final long gameTime) throws IOException {
        this.reliefSentFrom.put(villageKey, gameTime);
        if (this.database == null) {
            return;
        }
        this.database.write(connection -> {
            try (PreparedStatement upsert = connection.prepareStatement(
                "INSERT OR REPLACE INTO relief_sent_from (village_key, game_time) VALUES (?, ?)")) {
                upsert.setString(1, villageKey);
                upsert.setLong(2, gameTime);
                upsert.executeUpdate();
            }
        });
    }

    /**
     * Records the day of game time a trader set out.
     *
     * @param identityId the trader
     * @param day the world's day number
     * @throws IOException when it cannot be written; memory keeps it anyway
     */
    public void day(final UUID identityId, final long day) throws IOException {
        this.days.put(identityId, day);
        if (this.database == null) {
            return;
        }
        this.database.write(connection -> {
            try (PreparedStatement upsert = connection.prepareStatement(
                "INSERT OR REPLACE INTO trader_days (identity_id, last_day) VALUES (?, ?)")) {
                upsert.setString(1, identityId.toString());
                upsert.setLong(2, day);
                upsert.executeUpdate();
            }
        });
    }

    private static String text(final Map<String, Integer> amounts) {
        final List<String> parts = new ArrayList<>();
        amounts.forEach((item, amount) -> parts.add(item + "=" + amount));
        return String.join(";", parts);
    }

    private static Map<String, Integer> amounts(final String text) {
        final Map<String, Integer> amounts = new LinkedHashMap<>();
        for (String part : text.split(";")) {
            if (!part.isBlank()) {
                // A part with no amount is a wanted item of a trip stored before amounts were kept: one of it.
                final int at = part.lastIndexOf('=');
                amounts.put(at < 0 ? part : part.substring(0, at), at < 0 ? 1 : Integer.parseInt(part.substring(at + 1)));
            }
        }
        return amounts;
    }

    /** Immutable terms of one source withdrawal, in the queue's original order. */
    public record LoadStep(UUID id, UUID world, BlockCoordinate chest, ItemKey item, int amount) {
        /** Requires an exact chest and a quantity supported by Core's keyed transfer. */
        public LoadStep {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(world, "world");
            Objects.requireNonNull(chest, "chest");
            Objects.requireNonNull(item, "item");
            if (amount < 1 || amount > 1024) throw new IllegalArgumentException("invalid trader loading amount");
        }
    }

    /**
     * One trader's trip under way, as stored.
     *
     * @param identityId the trader's character
     * @param visitId the trip's identity
     * @param actorId the trader's Core actor
     * @param homeVillage its own village
     * @param hostVillage the village it visits
     * @param phase the phase the runtime had reached, by its name
     * @param transitId Core's simulated-transit request while on the road
     * @param carried what it took to sell, item key to amount
     * @param wanted what it looks to buy, item key to amount
     * @param standIn whether an operator sent it though it is no merchant or trader
     * @param before what it held of its own before the trip, item key to amount; empty when that is not known
     * @param relief whether it carries relief to a village in need, a gift it sells nothing of
     * @param loading remaining original source withdrawals, first step first
     */
    public record Row(
        UUID identityId,
        UUID visitId,
        UUID actorId,
        String homeVillage,
        String hostVillage,
        String phase,
        Optional<UUID> transitId,
        Map<String, Integer> carried,
        Map<String, Integer> wanted,
        boolean standIn,
        Optional<Map<String, Integer>> before,
        boolean relief,
        List<LoadStep> loading
    ) {
        /** Preserves callers that have no durable loading steps. */
        public Row(
            final UUID identityId, final UUID visitId, final UUID actorId, final String homeVillage, final String hostVillage,
            final String phase, final Optional<UUID> transitId, final Map<String, Integer> carried, final Map<String, Integer> wanted,
            final boolean standIn, final Optional<Map<String, Integer>> before, final boolean relief
        ) {
            this(identityId, visitId, actorId, homeVillage, hostVillage, phase, transitId, carried, wanted, standIn, before,
                relief, List.of());
        }

        /** An ordinary trading trip. */
        public Row(
            final UUID identityId, final UUID visitId, final UUID actorId, final String homeVillage, final String hostVillage,
            final String phase, final Optional<UUID> transitId, final Map<String, Integer> carried, final Map<String, Integer> wanted,
            final boolean standIn, final Optional<Map<String, Integer>> before
        ) {
            this(identityId, visitId, actorId, homeVillage, hostVillage, phase, transitId, carried, wanted, standIn, before, false);
        }

        /** Validates and copies the components. */
        public Row {
            Objects.requireNonNull(identityId, "identityId");
            Objects.requireNonNull(visitId, "visitId");
            Objects.requireNonNull(actorId, "actorId");
            Objects.requireNonNull(homeVillage, "homeVillage");
            Objects.requireNonNull(hostVillage, "hostVillage");
            Objects.requireNonNull(phase, "phase");
            transitId = transitId == null ? Optional.empty() : transitId;
            carried = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(carried, "carried")));
            wanted = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(wanted, "wanted")));
            before = Objects.requireNonNull(before, "before").map(held -> java.util.Collections.unmodifiableMap(new LinkedHashMap<>(held)));
            loading = List.copyOf(loading);
            if (!loading.isEmpty() && (!phase.equals("LOADING")
                || loading.stream().map(LoadStep::id).distinct().count() != loading.size())) {
                throw new IllegalArgumentException("invalid trader loading queue");
            }
        }
    }
}
