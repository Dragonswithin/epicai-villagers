package ai.epic.villagers.population;

import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Atomically persists incomplete capacity-fill transactions for restart-safe retry.
 *
 * <p>A provision is written before Core is asked to spawn and removed only after the resident
 * is recorded in the roster, so a crash between the two re-submits the same idempotent request
 * on the next start. Writes go to a temp file then an atomic move; load fails closed on a
 * schema mismatch or malformed row.</p>
 */
final class VillagerPopulationProvisionStore {
    static final String FILE_NAME = "population-provisions.yml";
    private static final int SCHEMA_VERSION = 1;

    private final Path path;

    VillagerPopulationProvisionStore(final Path path) {
        this.path = java.util.Objects.requireNonNull(path, "path");
    }

    /**
     * Loads pending provisions keyed by bed slot.
     *
     * @return mutable map, empty when the file does not exist
     * @throws IOException on unreadable or malformed content
     */
    Map<String, VillagerPopulationProvision> load() throws IOException {
        if (!Files.exists(this.path)) {
            return new LinkedHashMap<>();
        }
        final YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(this.path.toFile());
        } catch (InvalidConfigurationException failure) {
            throw new IOException(
                "Invalid population-provision YAML: " + failure.getMessage(),
                failure
            );
        }
        final int schema = yaml.getInt("schema-version", 0);
        if (schema != SCHEMA_VERSION) {
            throw new IOException("Unsupported population-provision schema version: " + schema);
        }
        final Map<String, VillagerPopulationProvision> provisions = new LinkedHashMap<>();
        for (Map<?, ?> row : yaml.getMapList("provisions")) {
            final VillagerPopulationProvision provision = decode(row);
            if (provisions.putIfAbsent(provision.bedSlotKey(), provision) != null) {
                throw new IOException(
                    "Duplicate population provision for bed slot " + provision.bedSlotKey()
                );
            }
        }
        return provisions;
    }

    /**
     * Replaces the persisted set.
     *
     * @param provisions complete pending set
     * @throws IOException when the file cannot be written
     */
    void save(final Collection<VillagerPopulationProvision> provisions) throws IOException {
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("schema-version", SCHEMA_VERSION);
        yaml.set("provisions", provisions.stream()
            .sorted(java.util.Comparator.comparing(VillagerPopulationProvision::bedSlotKey))
            .map(VillagerPopulationProvisionStore::encode)
            .toList());
        final Path parent = this.path.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        final Path temporary = Files.createTempFile(
            parent,
            ".population-provisions.",
            ".tmp"
        );
        try {
            Files.writeString(temporary, yaml.saveToString(), StandardCharsets.UTF_8);
            try {
                Files.move(
                    temporary,
                    this.path,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                );
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(
                    temporary,
                    this.path,
                    StandardCopyOption.REPLACE_EXISTING
                );
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Map<String, Object> encode(final VillagerPopulationProvision provision) {
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("identity-id", provision.identityId().toString());
        row.put("world-id", provision.owner().worldUuid().toString());
        row.put("bed-x", provision.owner().bedX());
        row.put("bed-y", provision.owner().bedY());
        row.put("bed-z", provision.owner().bedZ());
        row.put("profession", provision.owner().professionId());
        row.put("gender", provision.owner().genderId());
        row.put("schedule", provision.scheduleKind().name());
        row.put("identity-name", provision.identityName());
        row.put("created-at-millis", provision.createdAtMillis());
        return row;
    }

    private static VillagerPopulationProvision decode(final Map<?, ?> row) throws IOException {
        try {
            final VillageBedOwnerKey owner = new VillageBedOwnerKey(
                UUID.fromString(requiredString(row, "world-id")),
                requiredInt(row, "bed-x"),
                requiredInt(row, "bed-y"),
                requiredInt(row, "bed-z"),
                requiredString(row, "profession"),
                requiredString(row, "gender")
            );
            return new VillagerPopulationProvision(
                UUID.fromString(requiredString(row, "identity-id")),
                owner,
                VillagerScheduleKind.parse(requiredString(row, "schedule")),
                requiredString(row, "identity-name"),
                requiredLong(row, "created-at-millis")
            );
        } catch (IllegalArgumentException failure) {
            throw new IOException(
                "Invalid population-provision row: " + failure.getMessage(),
                failure
            );
        }
    }

    private static String requiredString(final Map<?, ?> row, final String key) {
        final Object value = row.get(key);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalArgumentException("Missing " + key);
        }
        return value.toString();
    }

    private static int requiredInt(final Map<?, ?> row, final String key) {
        if (!(row.get(key) instanceof Number number)) {
            throw new IllegalArgumentException("Missing numeric " + key);
        }
        return number.intValue();
    }

    private static long requiredLong(final Map<?, ?> row, final String key) {
        if (!(row.get(key) instanceof Number number)) {
            throw new IllegalArgumentException("Missing numeric " + key);
        }
        return number.longValue();
    }
}
