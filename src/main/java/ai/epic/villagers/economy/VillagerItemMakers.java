package ai.epic.villagers.economy;

import ai.epic.core.api.inventory.ItemKey;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Which roles make which item, for the own-make share of a resident's trade price ({@code VillagerTradeAppraiser}):
 * the bundled table {@value #RESOURCE}, one row an item, {@code MATERIAL,role|role}. It is the third column of the
 * trade catalog Villagers carried before Core owned what things are worth (Core's {@code economy-service.md},
 * section 10): which role makes what is Villagers' own knowledge, not a price, so it stays here while every value moved
 * to Core's catalog.
 *
 * <p>Read once at enable; a missing, empty or malformed table refuses the plugin's start, as the old catalog did.
 * Immutable and thread-safe once loaded. Bukkit-free: a material name becomes the item key {@code minecraft:<name>}.</p>
 */
public final class VillagerItemMakers {
    /** The bundled table. */
    public static final String RESOURCE = "trading/item-makers.csv";
    private static final String HEADER = "material,source_roles";

    private final Map<ItemKey, Set<String>> makers;

    private VillagerItemMakers(final Map<ItemKey, Set<String>> makers) {
        this.makers = Map.copyOf(makers);
    }

    /**
     * Loads the bundled table.
     *
     * @param classLoader the plugin's class loader
     * @return the table
     * @throws IOException when it is missing, empty or malformed
     */
    public static VillagerItemMakers load(final ClassLoader classLoader) throws IOException {
        final InputStream input = classLoader.getResourceAsStream(RESOURCE);
        if (input == null) {
            throw new IOException("Missing bundled makers table: " + RESOURCE);
        }
        try (input) {
            return load(input);
        }
    }

    /**
     * Reads a table.
     *
     * @param input the table's text, UTF-8
     * @return the table
     * @throws IOException when it is empty or malformed
     */
    public static VillagerItemMakers load(final InputStream input) throws IOException {
        final Map<ItemKey, Set<String>> makers = new LinkedHashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            final String header = reader.readLine();
            if (!HEADER.equals(header)) {
                throw new IOException("Unexpected makers table header: " + header);
            }
            String line;
            int lineNumber = 1;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (line.isBlank()) {
                    continue;
                }
                final String[] columns = line.split(",", -1);
                if (columns.length != 2) {
                    throw new IOException("Expected two makers table columns at line " + lineNumber);
                }
                final ItemKey item;
                try {
                    item = new ItemKey("minecraft:" + columns[0].trim().toLowerCase(Locale.ROOT));
                } catch (IllegalArgumentException failure) {
                    throw new IOException("Invalid material at line " + lineNumber + ": " + columns[0], failure);
                }
                final Set<String> roles = new TreeSet<>();
                for (String role : columns[1].split("\\|")) {
                    if (!role.isBlank()) {
                        roles.add(role.trim().toLowerCase(Locale.ROOT));
                    }
                }
                if (roles.isEmpty() || makers.putIfAbsent(item, Set.copyOf(roles)) != null) {
                    throw new IOException("Empty or duplicate makers table row at line " + lineNumber + ": " + columns[0]);
                }
            }
        }
        if (makers.isEmpty()) {
            throw new IOException("Makers table cannot be empty");
        }
        return new VillagerItemMakers(makers);
    }

    /**
     * A table built in code, for tests.
     *
     * @param makers roles by item
     * @return the table
     */
    public static VillagerItemMakers of(final Map<ItemKey, Set<String>> makers) {
        return new VillagerItemMakers(Objects.requireNonNull(makers, "makers"));
    }

    /**
     * @param item an item
     * @return the roles that make it, empty when none is listed
     */
    public Set<String> of(final ItemKey item) {
        return this.makers.getOrDefault(item, Set.of());
    }

    /** @return how many items the table lists */
    public int size() {
        return this.makers.size();
    }
}
