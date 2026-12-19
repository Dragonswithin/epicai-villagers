package ai.epic.villagers.farm;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Keeps every village's farm plots in the {@code farm_plots} table of {@link VillagerDatabase}:
 * where each plot is, its size and level, the crop it grows and whether it is built, so a restart
 * neither moves a plot nor forgets one beyond the farm survey's reach.
 *
 * <p>Each row is one plot of one village, read back in the order it was laid out. {@link #save}
 * replaces only the named village's rows. A row this build cannot read is an {@link IOException};
 * the owner then lays out plots again.</p>
 *
 * <p>The {@code farm_plot_waits} table keeps, for an unbuilt plot, how many server ticks its farmer
 * has waited for an item nobody brought and whether the plot is farmed dry ({@link Wait}), keyed by
 * the owner's plot key, so the wait outlasts a restart and a park ({@link #loadWaits},
 * {@link #saveWait}, {@link #forgetWait}). The {@code farm_water_places} table keeps, one a village,
 * what it knows of a place for its next plot at water ({@link WaterNote}): the place a whole read of
 * its ring found, that the read found none, or since when a plot due waits for that read, so the
 * answer outlasts a restart and is still known when a plot falls due with nobody near
 * ({@link #loadWaterNotes}, {@link #saveWaterNote}, {@link #forgetWaterNote}). The {@code farm_plot_frames} table keeps
 * the plain block a plot was framed with because its village had none of its own frame block and nobody brought any
 * ("Another plain block"), so a restart neither swaps it nor digs it out ({@link #loadFrames},
 * {@link #saveFrame}). The {@code farm_frame_waits} table keeps, one a village, the frame block its plot stepped aside
 * for and that plot's coordinates, so a restart neither repeats nor transfers the wait
 * (villagers-scout, 2026-11-14: Sandwall's starving farmer walked 112 blocks to its plot after the 03:30 restart;
 * {@link #loadFrameWaits}, {@link #saveFrameWait}, {@link #forgetFrameWait}). The {@code farm_plot_reframes} table
 * keeps the built plots a mob took a frame block of until each is framed again ("All the village
 * built"), so a restart does not forget the damage ({@link #loadReframes}, {@link #saveReframe},
 * {@link #forgetReframe}). Server-thread only.</p>
 */
public final class VillagerFarmPlotStore {
    /**
     * One plot.
     *
     * @param site where it lies, its level and size
     * @param crop the crop's block key, such as {@code minecraft:wheat}
     * @param built whether its frame, water and farmland are all in place
     */
    public record Plot(VillagerFarmSites.Site site, String crop, boolean built) {
        /** Requires the parts. */
        public Plot {
            Objects.requireNonNull(site, "site");
            Objects.requireNonNull(crop, "crop");
        }

        /** @return the plot, built */
        public Plot finished() {
            return new Plot(this.site, this.crop, true);
        }
    }

    private final VillagerDatabase database;

    /**
     * Creates the store.
     *
     * @param database the open database
     */
    public VillagerFarmPlotStore(final VillagerDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * Reads every stored plot.
     *
     * @return plots by village key
     * @throws IOException on an unreadable row
     */
    public Map<String, List<Plot>> load() throws IOException {
        return this.database.read(connection -> {
            final Map<String, List<Plot>> plots = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT village_key, min_x, min_z, level, size, crop, built FROM farm_plots ORDER BY rowid");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    final String key = row.getString("village_key");
                    try {
                        plots.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new Plot(
                            new VillagerFarmSites.Site(row.getInt("min_x"), row.getInt("min_z"), row.getInt("level"),
                                VillagerFarmLayout.Size.valueOf(row.getString("size"))),
                            row.getString("crop"), row.getBoolean("built")));
                    } catch (IllegalArgumentException malformed) {
                        throw new IOException("Malformed farm plot for village " + key + ".", malformed);
                    }
                }
            }
            return plots;
        });
    }

    /**
     * Replaces one village's stored plots.
     *
     * @param villageKey the village
     * @param plots its plots in order; empty to keep none
     * @throws IOException when the rows cannot be written; the village keeps its earlier rows
     */
    public void save(final String villageKey, final List<Plot> plots) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement clear = connection.prepareStatement("DELETE FROM farm_plots WHERE village_key = ?")) {
                clear.setString(1, villageKey);
                clear.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO farm_plots (village_key, min_x, min_z, level, size, crop, built) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                for (Plot plot : plots) {
                    insert.setString(1, villageKey);
                    insert.setInt(2, plot.site().minX());
                    insert.setInt(3, plot.site().minZ());
                    insert.setInt(4, plot.site().level());
                    insert.setString(5, plot.site().size().name());
                    insert.setString(6, plot.crop());
                    insert.setBoolean(7, plot.built());
                    insert.executeUpdate();
                }
            }
        });
    }

    /** What a village knows of a place for its next plot at water. */
    public enum WaterState {
        /** Its ring was read whole and this place found. */
        PLACE,
        /** Its ring was read whole and held no place. */
        NONE,
        /** A plot fell due before its ring was read whole; it waits for the read since {@link WaterNote#sinceFullTime}. */
        WAITING
    }

    /**
     * A village's note on its next plot at water.
     *
     * @param state what is known
     * @param site the plot it would be, a size at water; null unless {@link WaterState#PLACE}
     * @param cost the digging and filling its levelling takes
     * @param sinceFullTime the world's full time when a {@link WaterState#WAITING} village began to wait
     */
    public record WaterNote(WaterState state, VillagerFarmSites.Site site, int cost, long sinceFullTime) {
        /** @return a place found by a whole read */
        public static WaterNote place(final VillagerFarmSites.Site site, final int cost) {
            return new WaterNote(WaterState.PLACE, Objects.requireNonNull(site, "site"), cost, 0L);
        }

        /** @return a whole read that found none */
        public static WaterNote none() {
            return new WaterNote(WaterState.NONE, null, 0, 0L);
        }

        /** @return a wait for the whole read, begun at a world's full time */
        public static WaterNote waiting(final long sinceFullTime) {
            return new WaterNote(WaterState.WAITING, null, 0, sinceFullTime);
        }
    }

    /**
     * Reads every stored water note.
     *
     * @return notes by village key; a row this build cannot read is left out, and its ring is read again
     * @throws IOException when the table cannot be read
     */
    public Map<String, WaterNote> loadWaterNotes() throws IOException {
        return this.database.read(connection -> {
            final Map<String, WaterNote> notes = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT village_key, state, min_x, min_z, level, size, cost, since_full_time FROM farm_water_places");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    try {
                        final WaterState state = WaterState.valueOf(row.getString("state"));
                        notes.put(row.getString("village_key"), new WaterNote(state, state != WaterState.PLACE ? null
                            : new VillagerFarmSites.Site(row.getInt("min_x"), row.getInt("min_z"), row.getInt("level"),
                                VillagerFarmLayout.Size.valueOf(row.getString("size"))), row.getInt("cost"), row.getLong("since_full_time")));
                    } catch (IllegalArgumentException unknown) {
                        // A state or size this build does not know.
                    }
                }
            }
            return notes;
        });
    }

    /**
     * Stores a village's water note, replacing its row.
     *
     * @param villageKey the village
     * @param note the note
     * @throws IOException when the row cannot be written
     */
    public void saveWaterNote(final String villageKey, final WaterNote note) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT OR REPLACE INTO farm_water_places (village_key, state, min_x, min_z, level, size, cost, since_full_time) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                insert.setString(1, villageKey);
                insert.setString(2, note.state().name());
                insert.setInt(3, note.site() == null ? 0 : note.site().minX());
                insert.setInt(4, note.site() == null ? 0 : note.site().minZ());
                insert.setInt(5, note.site() == null ? 0 : note.site().level());
                insert.setString(6, note.site() == null ? "" : note.site().size().name());
                insert.setInt(7, note.cost());
                insert.setLong(8, note.sinceFullTime());
                insert.executeUpdate();
            }
        });
    }

    /**
     * Drops a village's water note.
     *
     * @param villageKey the village
     * @throws IOException when the row cannot be removed
     */
    public void forgetWaterNote(final String villageKey) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement clear = connection.prepareStatement("DELETE FROM farm_water_places WHERE village_key = ?")) {
                clear.setString(1, villageKey);
                clear.executeUpdate();
            }
        });
    }

    /**
     * What an unbuilt plot's wait has come to.
     *
     * @param waitedTicks server ticks its farmer has waited for an item so far
     * @param dry whether the plot is farmed dry, its channel tilled as soil
     */
    public record Wait(long waitedTicks, boolean dry) {
    }

    /**
     * Reads every stored wait.
     *
     * @return waits by plot key
     * @throws IOException when the table cannot be read
     */
    public Map<String, Wait> loadWaits() throws IOException {
        return this.database.read(connection -> {
            final Map<String, Wait> waits = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT plot_key, waited_ticks, dry FROM farm_plot_waits");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    waits.put(row.getString("plot_key"), new Wait(row.getLong("waited_ticks"), row.getBoolean("dry")));
                }
            }
            return waits;
        });
    }

    /**
     * Stores one plot's wait, replacing its row.
     *
     * @param plotKey the owner's plot key
     * @param wait what the wait has come to
     * @throws IOException when the row cannot be written
     */
    public void saveWait(final String plotKey, final Wait wait) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT OR REPLACE INTO farm_plot_waits (plot_key, waited_ticks, dry) VALUES (?, ?, ?)")) {
                insert.setString(1, plotKey);
                insert.setLong(2, wait.waitedTicks());
                insert.setBoolean(3, wait.dry());
                insert.executeUpdate();
            }
        });
    }

    /**
     * Reads every plot framed with another block than its village's: the frame block each was given instead, by plot key.
     *
     * @return frame block keys by plot key
     * @throws IOException when the table cannot be read
     */
    public Map<String, String> loadFrames() throws IOException {
        return this.database.read(connection -> {
            final Map<String, String> frames = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT plot_key, frame FROM farm_plot_frames");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    frames.put(row.getString("plot_key"), row.getString("frame"));
                }
            }
            return frames;
        });
    }

    /**
     * The frame item a plot lacked when its wait expired, with its local corner in its village.
     * Older village-wide waits have neither coordinate.
     * @param frame native block key
     * @param plotX plot corner X, or null for a legacy wait
     * @param plotZ plot corner Z, or null for a legacy wait
     */
    public record FrameWait(String frame, Integer plotX, Integer plotZ) {
        /** Requires a block key and a complete coordinate pair. */
        public FrameWait {
            Objects.requireNonNull(frame, "frame");
            if ((plotX == null) != (plotZ == null)) {
                throw new IllegalArgumentException("Incomplete farm frame wait coordinates");
            }
        }

        /**
         * @param site recorded plot site
         * @return whether this wait belongs to that corner
         */
        public boolean matches(final VillagerFarmSites.Site site) {
            return plotX != null && plotX == site.minX() && plotZ == site.minZ();
        }
    }

    /**
     * Reads every village's wait for a frame block it holds nowhere.
     *
     * @return the frame block each village's plot waits on, by village key
     * @throws IOException when the table cannot be read
     */
    public Map<String, String> loadFrameWaits() throws IOException {
        final Map<String, String> waits = new LinkedHashMap<>();
        this.loadFrameWaitRecords().forEach((village, wait) -> waits.put(village, wait.frame()));
        return waits;
    }

    /**
     * @return outstanding waits including original plot coordinates where recorded
     * @throws IOException when the table or an original coordinate pair cannot be read
     */
    public Map<String, FrameWait> loadFrameWaitRecords() throws IOException {
        return this.database.read(connection -> {
            final Map<String, FrameWait> waits = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT village_key, frame, plot_x, plot_z FROM farm_frame_waits");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    try {
                        waits.put(row.getString(1), new FrameWait(row.getString(2), (Integer) row.getObject(3), (Integer) row.getObject(4)));
                    } catch (IllegalArgumentException | ClassCastException malformed) {
                        throw new IOException("Malformed farm frame wait for " + row.getString(1), malformed);
                    }
                }
            }
            return waits;
        });
    }

    /**
     * Stores a village's wait for a frame block, replacing its row.
     *
     * @param villageKey the village
     * @param frame the frame block its plot waits on
     * @throws IOException when the row cannot be written
     */
    public void saveFrameWait(final String villageKey, final String frame) throws IOException {
        this.saveFrameWait(villageKey, new FrameWait(frame, null, null));
    }

    /**
     * Stores the village-level work hold and its originating plot together.
     * @param villageKey the village
     * @param wait missing material and original plot
     * @throws IOException when the row cannot be written
     */
    public void saveFrameWait(final String villageKey, final FrameWait wait) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT OR REPLACE INTO farm_frame_waits (village_key, frame, plot_x, plot_z) VALUES (?, ?, ?, ?)")) {
                insert.setString(1, villageKey);
                insert.setString(2, wait.frame());
                insert.setObject(3, wait.plotX());
                insert.setObject(4, wait.plotZ());
                insert.executeUpdate();
            }
        });
    }

    /**
     * Commits a replacement frame and releases the village's wait in one transaction.
     * @param villageKey village that recorded the shortage
     * @param plotKey the plot that exhausted its wait
     * @param frame the replacement block
     * @throws IOException when the transaction fails
     */
    public void resolveFrameWait(final String villageKey, final String plotKey, final String frame) throws IOException {
        this.database.write(connection -> {
            this.saveFrame(plotKey, frame);
            this.forgetFrameWait(villageKey);
        });
    }

    /**
     * Drops a village's wait for a frame block.
     *
     * @param villageKey the village
     * @throws IOException when the row cannot be removed
     */
    public void forgetFrameWait(final String villageKey) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement clear = connection.prepareStatement("DELETE FROM farm_frame_waits WHERE village_key = ?")) {
                clear.setString(1, villageKey);
                clear.executeUpdate();
            }
        });
    }

    /**
     * Stores the frame block a plot is given instead of its village's, replacing its row.
     *
     * @param plotKey the owner's plot key
     * @param frame the block key it is framed with
     * @throws IOException when the row cannot be written
     */
    public void saveFrame(final String plotKey, final String frame) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT OR REPLACE INTO farm_plot_frames (plot_key, frame) VALUES (?, ?)")) {
                insert.setString(1, plotKey);
                insert.setString(2, frame);
                insert.executeUpdate();
            }
        });
    }

    /**
     * Reads the built plots still to be framed again after a mob took a frame block of each.
     *
     * @return their plot keys
     * @throws IOException when the table cannot be read
     */
    public java.util.Set<String> loadReframes() throws IOException {
        return this.database.read(connection -> {
            final java.util.Set<String> plots = new java.util.LinkedHashSet<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT plot_key FROM farm_plot_reframes");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    plots.add(row.getString("plot_key"));
                }
            }
            return plots;
        });
    }

    /**
     * Keeps a built plot as one to frame again.
     *
     * @param plotKey the owner's plot key
     * @throws IOException when the row cannot be written
     */
    public void saveReframe(final String plotKey) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement insert = connection.prepareStatement("INSERT OR IGNORE INTO farm_plot_reframes (plot_key) VALUES (?)")) {
                insert.setString(1, plotKey);
                insert.executeUpdate();
            }
        });
    }

    /**
     * Drops a plot that is framed again.
     *
     * @param plotKey the owner's plot key
     * @throws IOException when the row cannot be removed
     */
    public void forgetReframe(final String plotKey) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement clear = connection.prepareStatement("DELETE FROM farm_plot_reframes WHERE plot_key = ?")) {
                clear.setString(1, plotKey);
                clear.executeUpdate();
            }
        });
    }

    /**
     * Drops one plot's wait.
     *
     * @param plotKey the owner's plot key
     * @throws IOException when the row cannot be removed
     */
    public void forgetWait(final String plotKey) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement clear = connection.prepareStatement("DELETE FROM farm_plot_waits WHERE plot_key = ?")) {
                clear.setString(1, plotKey);
                clear.executeUpdate();
            }
        });
    }
}
