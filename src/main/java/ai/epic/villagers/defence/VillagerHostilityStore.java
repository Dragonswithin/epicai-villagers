package ai.epic.villagers.defence;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Keeps a {@link VillagerHostilityLedger} in {@value #FILE_NAME}, so warnings and hostility
 * survive a restart until the player is forgiven.
 *
 * <p>The file holds a {@code schema-version} and a {@code standings} list, each with the
 * {@code player} UUID, the {@code village} cluster key, the {@code warned-at} full time, the
 * {@code damage} the player's strikes did (absent means none) and, once hostile, the
 * {@code hostile-until} full time. It is written atomically (a temporary file
 * moved into place) after every change. An unparsable file, an unknown schema version, or a
 * malformed entry fails the load rather than quietly forgiving everyone. Server-thread only.</p>
 */
public final class VillagerHostilityStore {
    /** File name inside the plugin data folder. */
    public static final String FILE_NAME = "hostility.yml";
    static final int SCHEMA_VERSION = 1;

    private final Path path;

    /**
     * Creates the store.
     *
     * @param path the hostility file
     */
    public VillagerHostilityStore(final Path path) {
        this.path = java.util.Objects.requireNonNull(path, "path");
    }

    /**
     * Reads the ledger, empty when the file does not exist yet.
     *
     * @return the ledger
     * @throws IOException when the file cannot be read or parsed, names an unknown schema
     *     version, or holds a malformed entry
     */
    public VillagerHostilityLedger load() throws IOException {
        final VillagerHostilityLedger ledger = new VillagerHostilityLedger();
        if (!Files.exists(this.path)) {
            return ledger;
        }
        final YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(this.path.toFile());
        } catch (InvalidConfigurationException malformed) {
            throw new IOException("Unreadable hostility file " + this.path + ": " + malformed.getMessage(), malformed);
        }
        if (yaml.getInt("schema-version", SCHEMA_VERSION) != SCHEMA_VERSION) {
            throw new IOException("Hostility file " + this.path + " uses an unknown schema-version.");
        }
        for (Map<?, ?> entry : yaml.getMapList("standings")) {
            try {
                final UUID player = UUID.fromString(String.valueOf(entry.get("player")));
                final String village = String.valueOf(entry.get("village"));
                final long warnedAt = ((Number) entry.get("warned-at")).longValue();
                final Object damage = entry.get("damage");
                final Object until = entry.get("hostile-until");
                ledger.restore(
                    new VillagerHostilityLedger.Key(player, village),
                    new VillagerHostilityLedger.Standing(
                        warnedAt,
                        damage == null ? 0.0D : ((Number) damage).doubleValue(),
                        until == null ? OptionalLong.empty() : OptionalLong.of(((Number) until).longValue())
                    )
                );
            } catch (IllegalArgumentException | ClassCastException | NullPointerException malformed) {
                throw new IOException("Malformed hostility entry " + entry + " in " + this.path, malformed);
            }
        }
        return ledger;
    }

    /**
     * Writes the ledger.
     *
     * @param ledger the ledger to keep
     * @throws IOException when the file cannot be written
     */
    public void save(final VillagerHostilityLedger ledger) throws IOException {
        final List<Map<String, Object>> standings = new ArrayList<>();
        ledger.standings().forEach((key, standing) -> {
            final Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("player", key.player().toString());
            entry.put("village", key.villageKey());
            entry.put("warned-at", standing.warnedAt());
            if (standing.damage() > 0.0D) {
                entry.put("damage", standing.damage());
            }
            standing.hostileUntil().ifPresent(until -> entry.put("hostile-until", until));
            standings.add(entry);
        });
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("schema-version", SCHEMA_VERSION);
        yaml.set("standings", standings);
        final Path parent = this.path.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        final Path temporary = Files.createTempFile(parent, ".hostility.", ".tmp");
        try {
            Files.writeString(temporary, yaml.saveToString(), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, this.path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, this.path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
