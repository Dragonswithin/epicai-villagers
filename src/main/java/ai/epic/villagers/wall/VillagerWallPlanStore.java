package ai.epic.villagers.wall;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Keeps every village's finished wall plan in the {@code walls} table of {@link VillagerDatabase},
 * so a restart does not plan a wall again.
 *
 * <p>Each row holds the shape, the palette's five blocks, and one line per column,
 * {@code x,z,baseY,kind,light,fillBelow}. A row made under older {@link #RULES_VERSION} rules is
 * left out of {@link #load}, so that village plans again rather than keep an outdated wall. A
 * malformed row is an {@link IOException}. Server-thread only.</p>
 */
public final class VillagerWallPlanStore {
    /**
     * 3: plans made with the cliff-step rule, a gate kept on every built side, and deep water bent
     * around rather than filled; older plans are made again.
     */
    public static final int RULES_VERSION = 3;

    private final VillagerDatabase database;

    /**
     * Creates the store.
     *
     * @param database the open database
     */
    public VillagerWallPlanStore(final VillagerDatabase database) {
        this.database = java.util.Objects.requireNonNull(database, "database");
    }

    /**
     * Reads every stored plan made under the current rules.
     *
     * @return plans by village key
     * @throws IOException on a malformed row
     */
    public Map<String, VillagerWallPlan> load() throws IOException {
        return this.database.read(connection -> {
            final Map<String, VillagerWallPlan> plans = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT village_key, shape, base, top, gate, light, post, columns FROM walls WHERE rules_version = ?")) {
                statement.setInt(1, RULES_VERSION);
                try (ResultSet row = statement.executeQuery()) {
                    while (row.next()) {
                        final String key = row.getString("village_key");
                        try {
                            plans.put(key, new VillagerWallPlan(
                                VillagerWallShape.valueOf(row.getString("shape")),
                                new VillagerWallPalette(row.getString("base"), row.getString("top"), row.getString("gate"),
                                    row.getString("light"), row.getString("post")),
                                columns(row.getString("columns"))));
                        } catch (RuntimeException malformed) {
                            throw new IOException("Malformed wall plan for village " + key + ": " + malformed.getMessage(), malformed);
                        }
                    }
                }
            }
            return plans;
        });
    }

    /**
     * Writes one village's plan.
     *
     * @param villageKey the village
     * @param plan its plan
     * @throws IOException when the row cannot be written
     */
    public void save(final String villageKey, final VillagerWallPlan plan) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "INSERT OR REPLACE INTO walls (village_key, rules_version, shape, base, top, gate, light, post, columns)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                statement.setString(1, villageKey);
                statement.setInt(2, RULES_VERSION);
                statement.setString(3, plan.shape().name());
                statement.setString(4, plan.palette().base());
                statement.setString(5, plan.palette().top());
                statement.setString(6, plan.palette().gate());
                statement.setString(7, plan.palette().light());
                statement.setString(8, plan.palette().post());
                statement.setString(9, plan.columns().stream().map(VillagerWallPlanStore::line).collect(Collectors.joining("\n")));
                statement.executeUpdate();
            }
        });
    }

    /**
     * Writes a column as its line.
     *
     * @param column a column
     * @return {@code x,z,baseY,kind,light,fillBelow}
     */
    private static String line(final VillagerWallPlan.Column column) {
        return column.x() + "," + column.z() + "," + column.baseY() + "," + column.kind().name() + ","
            + column.light() + "," + column.fillBelow();
    }

    /**
     * Reads the column lines of a plan.
     *
     * @param lines the lines
     * @return the columns
     */
    public static List<VillagerWallPlan.Column> columns(final Iterable<String> lines) {
        final List<VillagerWallPlan.Column> columns = new ArrayList<>();
        for (String line : lines) {
            final String[] part = line.split(",");
            columns.add(new VillagerWallPlan.Column(
                Integer.parseInt(part[0]), Integer.parseInt(part[1]), Integer.parseInt(part[2]),
                VillagerWallPlan.Kind.valueOf(part[3]), Boolean.parseBoolean(part[4]), Integer.parseInt(part[5])
            ));
        }
        return columns;
    }

    private static List<VillagerWallPlan.Column> columns(final String text) {
        return columns(text.isEmpty() ? List.of() : List.of(text.split("\n")));
    }
}
