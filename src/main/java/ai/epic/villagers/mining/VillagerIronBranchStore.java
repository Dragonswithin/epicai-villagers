package ai.epic.villagers.mining;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Keeps each village's iron branch, the tunnel its quarry digs on from a stair's bottom step while the village wants
 * iron ("Miners seek ore"), in the {@code quarry_branches} table of {@link VillagerDatabase}, one row
 * a village, so a restart neither starts the tunnel again nor forgets that it paused or ended.
 *
 * <p>A row names the quarry and stair it belongs to (the pit's middle and the stair's direction), the index of the
 * next cell of {@link VillagerQuarryLayout#ironTunnel}, whether the branch has ended, and the game day it paused on
 * ({@code -1} while it is dug). Its reader ({@code VillagerIronBranch}) uses a row only while the village's present
 * quarry has that pit and that stair direction; a row of an earlier stair is replaced when the next branch begins.
 * The table is created by {@link VillagerDatabase} without a schema bump, cleared with a reset world's villages
 * ({@code VillagerWorldReset}) and moved with a village's rows ({@code VillagerVillageKeyMigration}). Blocking
 * database work, on the server thread as the quarry's other writes are.</p>
 */
public final class VillagerIronBranchStore {
    /**
     * One village's iron branch.
     *
     * @param pitX the middle x of the pit whose stair it leaves
     * @param pitZ the middle z of that pit
     * @param direction the direction of that stair, which the tunnel runs on in, 0 east, 1 south, 2 west, 3 north
     * @param next the index of the next {@link VillagerQuarryLayout#ironTunnel} cell
     * @param ended whether the branch has ended for good
     * @param pausedDay the game day ({@code World.getGameTime() / 24000}) it paused on, {@code -1} while it is dug
     */
    public record Branch(int pitX, int pitZ, int direction, int next, boolean ended, long pausedDay) {
        /** Validates the stair direction and cursor. */
        public Branch {
            if (direction < 0 || direction > 3 || next < 0) {
                throw new IllegalArgumentException("Invalid iron branch");
            }
        }

        /** @return the branch with its next cell moved on */
        public Branch advanced() {
            return new Branch(this.pitX, this.pitZ, this.direction, this.next + 1, this.ended, this.pausedDay);
        }

        /**
         * @param cursor the index of the branch's next cell
         * @return the branch with its next cell there
         */
        public Branch at(final int cursor) {
            return new Branch(this.pitX, this.pitZ, this.direction, cursor, this.ended, this.pausedDay);
        }

        /** @return the branch ended for good */
        public Branch endedForGood() {
            return new Branch(this.pitX, this.pitZ, this.direction, this.next, true, this.pausedDay);
        }

        /**
         * @param day the game day it pauses on, or {@code -1} to resume it
         * @return the branch paused on that day, or dug again
         */
        public Branch pausedOn(final long day) {
            return new Branch(this.pitX, this.pitZ, this.direction, this.next, this.ended, day);
        }

        /** @return whether the branch is paused */
        public boolean paused() {
            return this.pausedDay >= 0L;
        }

        /**
         * @param quarry a village's present quarry
         * @return whether the branch leaves that quarry's present stair
         */
        public boolean of(final VillagerQuarryStore.Quarry quarry) {
            return quarry.x() == this.pitX && quarry.z() == this.pitZ && quarry.direction() == this.direction;
        }
    }

    private final VillagerDatabase database;

    /**
     * Creates the store.
     *
     * @param database the plugin's database, whose open creates the table
     */
    public VillagerIronBranchStore(final VillagerDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * Reads every village's branch.
     *
     * @return the branches by village key
     * @throws IOException when the table cannot be read
     */
    public Map<String, Branch> load() throws IOException {
        return this.database.read(connection -> {
            final Map<String, Branch> branches = new LinkedHashMap<>();
            try (var statement = connection.prepareStatement(
                "SELECT village_key, pit_x, pit_z, direction, next_cell, ended, paused_day FROM quarry_branches");
                var row = statement.executeQuery()) {
                while (row.next()) {
                    branches.put(row.getString(1), new Branch(row.getInt(2), row.getInt(3), row.getInt(4), row.getInt(5),
                        row.getBoolean(6), row.getLong(7)));
                }
            }
            return branches;
        });
    }

    /**
     * Writes a village's branch, replacing the one it had.
     *
     * @param villageKey the village
     * @param branch its branch
     * @throws IOException when the row cannot be written
     */
    public void save(final String villageKey, final Branch branch) throws IOException {
        this.database.write(connection -> {
            try (var statement = connection.prepareStatement(
                "INSERT OR REPLACE INTO quarry_branches (village_key, pit_x, pit_z, direction, next_cell, ended, paused_day)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                statement.setString(1, villageKey);
                statement.setInt(2, branch.pitX());
                statement.setInt(3, branch.pitZ());
                statement.setInt(4, branch.direction());
                statement.setInt(5, branch.next());
                statement.setBoolean(6, branch.ended());
                statement.setLong(7, branch.pausedDay());
                statement.executeUpdate();
            }
        });
    }
}
