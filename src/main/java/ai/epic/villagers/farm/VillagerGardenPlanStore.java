package ai.epic.villagers.farm;

import ai.epic.villagers.farm.VillagerGardenGround.Cell;
import ai.epic.villagers.farm.VillagerGardenGround.Placed;
import ai.epic.villagers.farm.VillagerGardenGround.Plan;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Keeps each village's garden plan in the {@code garden_plans} table of {@link VillagerDatabase}, so that a restart
 * does not cost a new read of the village's ground, which needs somebody standing by it (Minds, 2026-11-13: every
 * deploy cost a new read, and every read a stand above a village that could not afford one).
 *
 * <p>A row holds one village's {@link Plan} as text ({@link #encode}): its need, what waits and what is unmet, the
 * cells tilled by standing water, and each water cell with the cells it serves. A plan is what
 * {@code VillagerGardenGround.plan} made of one whole read; it is replaced when the ground is read again and never
 * edited. A row that does not decode is skipped. Server-thread only.</p>
 */
public final class VillagerGardenPlanStore {
    private final VillagerDatabase database;

    /**
     * Creates the store.
     *
     * @param database the open database
     */
    public VillagerGardenPlanStore(final VillagerDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * Reads every stored plan.
     *
     * @return each village's plan, by village key
     * @throws IOException on a failed read
     */
    public Map<String, Plan> load() throws IOException {
        return this.database.read(connection -> {
            final Map<String, Plan> plans = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT village_key, body FROM garden_plans ORDER BY village_key");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    try {
                        plans.put(row.getString("village_key"), decode(row.getString("body")));
                    } catch (IllegalArgumentException unreadable) {
                        // A row from a build that wrote another form: the ground is read again.
                    }
                }
            }
            return plans;
        });
    }

    /**
     * Writes one village's plan, replacing the one before.
     *
     * @param villageKey the village
     * @param plan its plan
     * @throws IOException when the row cannot be written
     */
    public void save(final String villageKey, final Plan plan) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("INSERT OR REPLACE INTO garden_plans (village_key, body) VALUES (?, ?)")) {
                statement.setString(1, villageKey);
                statement.setString(2, encode(plan));
                statement.executeUpdate();
            }
        });
    }

    /**
     * Writes a plan as one line: {@code need;waiting;unmet|x,y,z x,y,z|wx,wy,wz:x,y,z x,y,z|…}, the second part the
     * cells by standing water and each later part a water cell with the cells it serves.
     *
     * @param plan a plan
     * @return its text
     */
    public static String encode(final Plan plan) {
        final StringBuilder text = new StringBuilder(plan.need() + ";" + plan.waiting() + ";" + plan.unmet() + "|" + cells(plan.byWater()));
        for (Placed water : plan.waters()) {
            text.append('|').append(cell(water.cell())).append(':').append(cells(water.serves()));
        }
        return text.toString();
    }

    /**
     * Reads a plan back from {@link #encode}'s text.
     *
     * @param text a stored line
     * @return the plan
     * @throws IllegalArgumentException when the text is not a plan
     */
    public static Plan decode(final String text) {
        try {
            final String[] parts = text.split("\\|", -1);
            final String[] counts = parts[0].split(";");
            final List<Placed> waters = new ArrayList<>();
            for (int i = 2; i < parts.length; i++) {
                final String[] water = parts[i].split(":", -1);
                waters.add(new Placed(cell(water[0]), cells(water[1])));
            }
            return new Plan(Integer.parseInt(counts[0]), cells(parts[1]), List.copyOf(waters), Integer.parseInt(counts[1]), Integer.parseInt(counts[2]));
        } catch (RuntimeException malformed) {
            throw new IllegalArgumentException("not a garden plan: " + text, malformed);
        }
    }

    private static String cells(final List<Cell> cells) {
        return cells.stream().map(VillagerGardenPlanStore::cell).collect(Collectors.joining(" "));
    }

    private static String cell(final Cell cell) {
        return cell.x() + "," + cell.y() + "," + cell.z();
    }

    private static List<Cell> cells(final String text) {
        final List<Cell> cells = new ArrayList<>();
        for (String one : text.isBlank() ? new String[0] : text.trim().split(" ")) {
            cells.add(cell(one));
        }
        return List.copyOf(cells);
    }

    private static Cell cell(final String text) {
        final String[] parts = text.split(",");
        if (parts.length != 3) {
            throw new IllegalArgumentException("not a cell: " + text);
        }
        return new Cell(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
    }
}
