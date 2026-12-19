package ai.epic.villagers.plan;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Keeps each village's plan as one gzip blob in the {@code village_plans} table of
 * {@link VillagerDatabase}, so the village keeps what it was built as across restarts and after its
 * blocks change.
 *
 * <p>A blob holds plain text: a schema line, the village key and world, then for each piece a
 * {@code piece} line (its box, whether it is tracked, and why not), a {@code palette} line of block
 * data strings separated by {@code |}, and a {@code cells} line of palette indexes run-length coded
 * as {@code index*count} words ({@code -1} for a cell left out). A plan is compact text because the
 * village reads and writes it whole. A malformed blob, or one of another schema, fails for that
 * village only; the owner then records it again. Server-thread only; a large village's plan is a
 * few hundred kilobytes before compression.</p>
 */
public final class VillagerVillagePlanStore {
    /** 2: pieces read to their inclusive max; plans of 1 missed each piece's last row and are recorded again. */
    static final String SCHEMA = "epicai-villagers-plan 2";

    private final VillagerDatabase database;

    /**
     * Creates the store.
     *
     * @param database the open database
     */
    public VillagerVillagePlanStore(final VillagerDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * Reads every stored plan, skipping and naming any that cannot be read.
     *
     * @param failures receives each unreadable village's key and why
     * @return plans by village key
     * @throws IOException when the table cannot be read
     */
    public Map<String, VillagerVillagePlan> load(final Map<String, String> failures) throws IOException {
        return this.database.read(connection -> {
            final Map<String, VillagerVillagePlan> plans = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT village_key, plan FROM village_plans");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    final String key = row.getString("village_key");
                    try {
                        plans.put(key, decode(row.getBytes("plan")));
                    } catch (IOException | RuntimeException failure) {
                        failures.put(key, String.valueOf(failure.getMessage()));
                    }
                }
            }
            return plans;
        });
    }

    /**
     * Writes one village's plan.
     *
     * @param plan the plan
     * @throws IOException when it cannot be written
     */
    public void save(final VillagerVillagePlan plan) throws IOException {
        final byte[] coded = encode(plan);
        this.database.write(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "INSERT OR REPLACE INTO village_plans (village_key, plan) VALUES (?, ?)")) {
                statement.setString(1, plan.villageKey());
                statement.setBytes(2, coded);
                statement.executeUpdate();
            }
        });
    }

    private static byte[] encode(final VillagerVillagePlan plan) throws IOException {
        final ByteArrayOutputStream coded = new ByteArrayOutputStream();
        try (BufferedWriter out = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(coded), StandardCharsets.UTF_8))) {
            out.write(SCHEMA + "\n" + plan.villageKey() + "\n" + plan.worldId() + "\n");
            for (VillagerVillagePlan.Piece piece : plan.pieces()) {
                out.write("piece " + piece.minX() + " " + piece.minY() + " " + piece.minZ() + " " + piece.maxX() + " "
                    + piece.maxY() + " " + piece.maxZ() + " " + piece.tracked() + " " + piece.reason().replace('\n', ' ') + "\n");
                out.write("palette " + String.join("|", piece.palette()) + "\n");
                out.write("cells " + runs(piece.cells()) + "\n");
            }
        }
        return coded.toByteArray();
    }

    /**
     * Reads a plan written by {@link #save} or kept in a {@code .plan.gz} file of an older build.
     *
     * @param coded the gzip text
     * @return the plan
     * @throws IOException on another schema or malformed text
     */
    public static VillagerVillagePlan decode(final byte[] coded) throws IOException {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
            new GZIPInputStream(new ByteArrayInputStream(coded)), StandardCharsets.UTF_8))) {
            if (!SCHEMA.equals(in.readLine())) {
                throw new IOException("Unsupported plan schema.");
            }
            final String key = in.readLine();
            final UUID world = UUID.fromString(in.readLine());
            final List<VillagerVillagePlan.Piece> pieces = new ArrayList<>();
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                final String[] box = line.split(" ", 9);
                final String palette = in.readLine();
                final String cells = in.readLine();
                if (!"piece".equals(box[0]) || palette == null || cells == null || !palette.startsWith("palette ")
                    || !cells.startsWith("cells ")) {
                    throw new IOException("Malformed plan piece.");
                }
                final String paletteText = palette.substring("palette ".length());
                pieces.add(new VillagerVillagePlan.Piece(
                    Integer.parseInt(box[1]), Integer.parseInt(box[2]), Integer.parseInt(box[3]),
                    Integer.parseInt(box[4]), Integer.parseInt(box[5]), Integer.parseInt(box[6]),
                    paletteText.isEmpty() ? List.of() : List.of(paletteText.split("\\|")),
                    expand(cells.substring("cells ".length())), Boolean.parseBoolean(box[7]), box.length > 8 ? box[8] : ""
                ));
            }
            return new VillagerVillagePlan(key, world, pieces);
        }
    }

    /** Run-length codes cells as {@code index*count} words. */
    static String runs(final int[] cells) {
        final StringBuilder text = new StringBuilder();
        int index = 0;
        while (index < cells.length) {
            int end = index;
            while (end < cells.length && cells[end] == cells[index]) {
                end++;
            }
            if (!text.isEmpty()) {
                text.append(' ');
            }
            text.append(cells[index]).append('*').append(end - index);
            index = end;
        }
        return text.toString();
    }

    /** Reads run-length coded cells. */
    static int[] expand(final String text) {
        final List<int[]> runs = new ArrayList<>();
        int total = 0;
        for (String word : text.isEmpty() ? new String[0] : text.split(" ")) {
            final int star = word.indexOf('*');
            final int[] run = {Integer.parseInt(word.substring(0, star)), Integer.parseInt(word.substring(star + 1))};
            runs.add(run);
            total += run[1];
        }
        final int[] cells = new int[total];
        int at = 0;
        for (int[] run : runs) {
            java.util.Arrays.fill(cells, at, at + run[1], run[0]);
            at += run[1];
        }
        return cells;
    }
}
