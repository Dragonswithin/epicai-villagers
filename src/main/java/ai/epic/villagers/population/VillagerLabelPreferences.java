package ai.epic.villagers.population;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * The players who chose not to see residents' overhead labels, kept durably in
 * {@value #FILE_NAME}.
 *
 * <p>Used only when the operator turns per-player labels on; every player sees the labels
 * until they turn them off with {@code /epicaivillagers labels off}. The file holds a
 * {@code schema-version} and a {@code hidden} list of player UUIDs, written atomically (a
 * temporary file moved into place) on every change; an unparsable file, an unknown schema
 * version, or an unreadable entry fails the load rather than silently showing labels to someone
 * who hid them. Server-thread only.</p>
 */
public final class VillagerLabelPreferences {
    /** File name inside the plugin data folder. */
    public static final String FILE_NAME = "label-preferences.yml";
    static final int SCHEMA_VERSION = 1;

    private final Path path;
    private final Set<UUID> hidden;

    private VillagerLabelPreferences(final Path path, final Set<UUID> hidden) {
        this.path = path;
        this.hidden = new LinkedHashSet<>(hidden);
    }

    /**
     * Loads the preferences, empty when the file does not exist yet.
     *
     * @param path preferences file
     * @return the preferences
     * @throws IOException when the file cannot be read or parsed, names an unknown schema
     *     version, or holds a malformed UUID
     */
    public static VillagerLabelPreferences load(final Path path) throws IOException {
        if (!Files.exists(path)) {
            return new VillagerLabelPreferences(path, Set.of());
        }
        final YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(path.toFile());
        } catch (InvalidConfigurationException malformed) {
            throw new IOException("Unreadable label preferences " + path + ": " + malformed.getMessage(), malformed);
        }
        if (yaml.getInt("schema-version", SCHEMA_VERSION) != SCHEMA_VERSION) {
            throw new IOException("Label preferences " + path + " use an unknown schema-version.");
        }
        final Set<UUID> hidden = new LinkedHashSet<>();
        for (String value : yaml.getStringList("hidden")) {
            try {
                hidden.add(UUID.fromString(value));
            } catch (IllegalArgumentException malformed) {
                throw new IOException("Malformed player UUID `" + value + "` in " + path, malformed);
            }
        }
        return new VillagerLabelPreferences(path, hidden);
    }

    /** @return players who hid the labels */
    public Set<UUID> hidden() {
        return Set.copyOf(this.hidden);
    }

    /**
     * Records whether a player sees the labels.
     *
     * @param playerId player UUID
     * @param visible whether the player sees residents' labels
     * @return true when the preference changed
     * @throws IOException when the file cannot be written; the preference is then unchanged
     */
    public boolean setVisible(final UUID playerId, final boolean visible) throws IOException {
        final Set<UUID> updated = new LinkedHashSet<>(this.hidden);
        final boolean changed = visible ? updated.remove(playerId) : updated.add(playerId);
        if (!changed) {
            return false;
        }
        this.save(updated);
        this.hidden.clear();
        this.hidden.addAll(updated);
        return true;
    }

    private void save(final Set<UUID> updated) throws IOException {
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("schema-version", SCHEMA_VERSION);
        yaml.set("hidden", List.copyOf(updated.stream().map(UUID::toString).toList()));
        final Path parent = this.path.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        final Path temporary = Files.createTempFile(parent, ".label-preferences.", ".tmp");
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
