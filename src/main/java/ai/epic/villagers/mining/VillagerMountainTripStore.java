package ai.epic.villagers.mining;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Keeps each village's mountain iron work, its miner's trips to a tunnel dug into high ground ("High
 * ground, any biome", "Mountain first, y16 fallback", "Tunnel into the side"), in the {@code mountain_trips} table of
 * {@link VillagerDatabase}, one row a village, so a restart neither forgets the site, digs the tunnel again, nor loses
 * where its miner is in a trip: out on the way, at the tunnel by day, shut in for the night, on the way home or storing.
 *
 * <p>A row names the village's world, its present site (the stand outside the tunnel's mouth and the tunnel's direction;
 * none while no site is known), the game day of its last look for a site, the index of the tunnel's next cell of
 * {@link VillagerQuarryLayout#mountainTunnel}, whether that tunnel has ended, the trip's stage, whether the mouth stands
 * shut with blocks its miner placed, the miner's character identity, and the stands of the village's ended tunnels, which
 * a later look passes over. Its reader is {@code VillagerMountainIron}, which writes it on every change. The table is
 * created by {@link VillagerDatabase} without a schema bump, cleared with a reset world's villages
 * ({@code VillagerWorldReset}) and moved with a village's rows ({@code VillagerVillageKeyMigration}). Blocking database
 * work, on the server thread as the quarry's other writes are.</p>
 */
public final class VillagerMountainTripStore {
    /** How many ended tunnels a village keeps, newest last; an older one is forgotten. */
    public static final int SPENT_KEPT = 16;

    /** Where a miner's trip stands. */
    public enum Stage {
        /** No trip under way. */
        IDLE,
        /** Walking out to the tunnel's mouth. */
        OUT,
        /** At the tunnel by day, before its night there. */
        MINING,
        /** At the tunnel for the night: the mouth is shut once it can be, and the miner digs on inside. */
        NIGHT,
        /** Walking home with what it mined. */
        HOME,
        /** Home, while the quarry stores what it brought in the village's chests. */
        STORING
    }

    /**
     * A tunnel's site.
     *
     * @param standX the x of the stand outside the mouth
     * @param feetY the stand's feet height, which is the tunnel's
     * @param standZ the z of the stand outside the mouth
     * @param direction where the tunnel runs from the stand, 0 east, 1 south, 2 west, 3 north
     */
    public record Site(int standX, int feetY, int standZ, int direction) {
        /** Validates the direction. */
        public Site {
            if (direction < 0 || direction > 3) {
                throw new IllegalArgumentException("Invalid mountain tunnel direction");
            }
        }

        /** @return the tunnel's cells in digging order */
        public List<VillagerQuarryLayout.Cell> cells() {
            return VillagerQuarryLayout.mountainTunnel(this.standX, this.feetY, this.standZ, this.direction);
        }
    }

    /**
     * One village's mountain iron work.
     *
     * @param world the village's world
     * @param site the present site, empty while none is known
     * @param lookedDay the game day ({@code World.getGameTime() / 24000}) of the last look for a site, {@code -1} before any
     * @param next the index of the tunnel's next cell
     * @param ended whether the present site's tunnel has ended
     * @param stage the trip's stage
     * @param sealed whether the mouth stands shut with the miner's blocks
     * @param miner the character on the trip, empty while none is
     * @param spent the stands of the village's ended tunnels, oldest first, at most {@link #SPENT_KEPT}
     */
    public record Trip(UUID world, Optional<Site> site, long lookedDay, int next, boolean ended, Stage stage, boolean sealed,
        Optional<UUID> miner, List<Site> spent) {
        /** Validates and copies. */
        public Trip {
            Objects.requireNonNull(world, "world");
            Objects.requireNonNull(site, "site");
            Objects.requireNonNull(stage, "stage");
            Objects.requireNonNull(miner, "miner");
            spent = List.copyOf(spent);
            if (next < 0) {
                throw new IllegalArgumentException("Invalid mountain tunnel cursor");
            }
        }

        /**
         * @param world the village's world
         * @return a village's work before any look
         */
        public static Trip none(final UUID world) {
            return new Trip(world, Optional.empty(), -1L, 0, false, Stage.IDLE, false, Optional.empty(), List.of());
        }

        /** @return whether a site is known whose tunnel has not ended */
        public boolean digging() {
            return this.site.isPresent() && !this.ended;
        }

        /**
         * @param found the site a look found, or empty
         * @param day the look's game day
         * @return the work with that site, its tunnel begun afresh
         */
        public Trip looked(final Optional<Site> found, final long day) {
            return new Trip(this.world, found, day, 0, false, this.stage, this.sealed, this.miner, this.spent);
        }

        /**
         * @param cursor the index of the tunnel's next cell
         * @return the work with its cursor there
         */
        public Trip at(final int cursor) {
            return new Trip(this.world, this.site, this.lookedDay, cursor, this.ended, this.stage, this.sealed, this.miner, this.spent);
        }

        /** @return the work with its tunnel ended and its stand kept among the spent */
        public Trip tunnelEnded() {
            final List<Site> kept = new ArrayList<>(this.spent);
            this.site.ifPresent(kept::add);
            while (kept.size() > SPENT_KEPT) {
                kept.removeFirst();
            }
            return new Trip(this.world, this.site, this.lookedDay, this.next, true, this.stage, this.sealed, this.miner, kept);
        }

        /**
         * @param to the next stage
         * @param who the character on the trip, empty once it ends
         * @return the work at that stage
         */
        public Trip staged(final Stage to, final Optional<UUID> who) {
            return new Trip(this.world, this.site, this.lookedDay, this.next, this.ended, to, this.sealed, who, this.spent);
        }

        /**
         * @param shut whether the mouth stands shut
         * @return the work so
         */
        public Trip shut(final boolean shut) {
            return new Trip(this.world, this.site, this.lookedDay, this.next, this.ended, this.stage, shut, this.miner, this.spent);
        }
    }

    private final VillagerDatabase database;

    /**
     * Creates the store.
     *
     * @param database the plugin's database, whose open creates the table
     */
    public VillagerMountainTripStore(final VillagerDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * Reads every village's work.
     *
     * @return the work by village key
     * @throws IOException when the table cannot be read
     */
    public Map<String, Trip> load() throws IOException {
        return this.database.read(connection -> {
            final Map<String, Trip> trips = new LinkedHashMap<>();
            try (var statement = connection.prepareStatement("SELECT village_key, world_id, site_x, site_y, site_z, direction,"
                + " looked_day, next_cell, ended, stage, sealed, miner_id, spent FROM mountain_trips");
                var row = statement.executeQuery()) {
                while (row.next()) {
                    final int direction = row.getInt(6);
                    final Optional<Site> site = row.wasNull() ? Optional.empty()
                        : Optional.of(new Site(row.getInt(3), row.getInt(4), row.getInt(5), direction));
                    final String miner = row.getString(12);
                    trips.put(row.getString(1), new Trip(UUID.fromString(row.getString(2)), site, row.getLong(7), row.getInt(8),
                        row.getBoolean(9), Stage.valueOf(row.getString(10)), row.getBoolean(11),
                        miner == null ? Optional.empty() : Optional.of(UUID.fromString(miner)), spent(row.getString(13))));
                }
            }
            return trips;
        });
    }

    /**
     * Writes a village's work, replacing what it had.
     *
     * @param villageKey the village
     * @param trip its work
     * @throws IOException when the row cannot be written
     */
    public void save(final String villageKey, final Trip trip) throws IOException {
        this.database.write(connection -> {
            try (var statement = connection.prepareStatement("INSERT OR REPLACE INTO mountain_trips (village_key, world_id, site_x,"
                + " site_y, site_z, direction, looked_day, next_cell, ended, stage, sealed, miner_id, spent)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                statement.setString(1, villageKey);
                statement.setString(2, trip.world().toString());
                if (trip.site().isPresent()) {
                    final Site site = trip.site().orElseThrow();
                    statement.setInt(3, site.standX());
                    statement.setInt(4, site.feetY());
                    statement.setInt(5, site.standZ());
                    statement.setInt(6, site.direction());
                } else {
                    for (int column = 3; column <= 6; column++) {
                        statement.setNull(column, java.sql.Types.INTEGER);
                    }
                }
                statement.setLong(7, trip.lookedDay());
                statement.setInt(8, trip.next());
                statement.setBoolean(9, trip.ended());
                statement.setString(10, trip.stage().name());
                statement.setBoolean(11, trip.sealed());
                statement.setString(12, trip.miner().map(UUID::toString).orElse(null));
                statement.setString(13, String.join(";", trip.spent().stream()
                    .map(site -> site.standX() + "," + site.feetY() + "," + site.standZ() + "," + site.direction()).toList()));
                statement.executeUpdate();
            }
        });
    }

    private static List<Site> spent(final String text) {
        final List<Site> sites = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return sites;
        }
        for (String one : text.split(";")) {
            final String[] part = one.split(",");
            sites.add(new Site(Integer.parseInt(part[0]), Integer.parseInt(part[1]), Integer.parseInt(part[2]), Integer.parseInt(part[3])));
        }
        return sites;
    }
}
