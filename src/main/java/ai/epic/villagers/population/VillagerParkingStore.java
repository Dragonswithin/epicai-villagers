package ai.epic.villagers.population;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * What {@link VillagerResidentParking#FILE_NAME} holds: whether residents live in Core, and which of them an unpark could
 * not bring back yet, with how often that failed, why, and when it is tried again.
 *
 * <p>{@link VillagerResidentParking} moves the {@link #state}; {@link VillagerParkedReturns} counts the failed returns
 * ({@link #failed}) and forgets a resident that is no longer waited for ({@link #forget}). Both are in one file, written
 * atomically ({@link #save}), so no crash can record a finished restore without the residents it left out. The count goes
 * on over another park: everyone is away then, and the unpark asks for each at once, whatever its pause.</p>
 *
 * <p>Entries are keyed by the character's identity. The pause before the next try is {@link #FIRST_PAUSE_MILLIS} after the
 * first failure, doubles with each further one and is never longer than {@link #LONGEST_PAUSE_MILLIS}. It is wall-clock time,
 * so a restart neither forgets it nor starts it over, and a clock set back holds nobody longer than the longest pause
 * ({@link Missing#due}). A file without missing residents, as every one before they were kept, reads as nobody missing. One
 * with an unknown schema or state, or with an unreadable entry, fails the load. Not thread-safe; used on the server
 * thread.</p>
 */
final class VillagerParkingStore {
    static final int SCHEMA_VERSION = 1;
    /** Milliseconds between the first failed return and the next try. */
    static final long FIRST_PAUSE_MILLIS = 30_000L;
    /** The longest pause between two tries, in milliseconds. */
    static final long LONGEST_PAUSE_MILLIS = 600_000L;

    private final Path path;
    private final Map<UUID, Missing> missing = new LinkedHashMap<>();
    private VillagerResidentParking.State state = VillagerResidentParking.State.ACTIVE;
    private boolean changed;

    private VillagerParkingStore(final Path path) {
        this.path = path;
    }

    /**
     * Loads the parking state, {@code ACTIVE} with nobody missing when the file does not exist yet.
     *
     * @param path the file
     * @return the store
     * @throws IOException when the file cannot be read, names an unknown schema or state, or holds an unreadable entry
     */
    static VillagerParkingStore load(final Path path) throws IOException {
        final VillagerParkingStore store = new VillagerParkingStore(Objects.requireNonNull(path, "path"));
        if (!Files.exists(path)) {
            return store;
        }
        final YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(path.toFile());
        } catch (InvalidConfigurationException malformed) {
            throw new IOException("Unreadable parking state " + path + ": " + malformed.getMessage(), malformed);
        }
        if (yaml.getInt("schema-version", SCHEMA_VERSION) != SCHEMA_VERSION) {
            throw new IOException("Parking state " + path + " uses an unknown schema-version.");
        }
        try {
            store.state = VillagerResidentParking.State.valueOf(yaml.getString("state", "active").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new IOException("Parking state " + path + " names an unknown state.", unknown);
        }
        final ConfigurationSection residents = yaml.getConfigurationSection("missing");
        if (residents != null) {
            for (String identity : residents.getKeys(false)) {
                final ConfigurationSection entry = residents.getConfigurationSection(identity);
                try {
                    store.missing.put(UUID.fromString(identity), new Missing(entry.getString("name", identity),
                        (int) number(entry, "failures"), entry.getString("refusal"), number(entry, "since-millis"),
                        number(entry, "next-try-millis")));
                } catch (RuntimeException malformed) {
                    throw new IOException("Parking state " + path + " holds an unreadable entry for " + identity + ".", malformed);
                }
            }
        }
        return store;
    }

    private static long number(final ConfigurationSection entry, final String key) {
        if (entry.get(key) instanceof Number number) {
            return number.longValue();
        }
        throw new IllegalArgumentException("the entry lacks " + key);
    }

    /** @return whether residents live in Core, as last saved */
    VillagerResidentParking.State state() {
        return this.state;
    }

    /** @return the residents still missing by identity, in the order they were first missed; while parked, those missing before */
    Map<UUID, Missing> missing() {
        return new LinkedHashMap<>(this.missing);
    }

    /**
     * @param identityId a character
     * @return its entry, empty when it is not missing
     */
    Optional<Missing> missing(final UUID identityId) {
        return Optional.ofNullable(this.missing.get(identityId));
    }

    /**
     * Counts one failed return and sets when the next try comes. Kept in memory until {@link #save} or {@link #saveChanges}.
     *
     * @param identityId the character
     * @param name its name, for the operator
     * @param refusal the code of what refused it
     * @param now the wall-clock time
     * @return the entry as it stands now
     */
    Missing failed(final UUID identityId, final String name, final String refusal, final long now) {
        final Missing before = this.missing.get(identityId);
        final int failures = before == null ? 1 : before.failures() + 1;
        return this.put(identityId, new Missing(name, failures, refusal, before == null ? now : before.sinceMillis(), now + pause(failures)));
    }

    /**
     * Counts a character as missing of which no failed return is on record, so that it is tried at once.
     *
     * @param identityId the character
     * @param name its name, for the operator
     * @param reason the code to show until a try fails
     * @param now the wall-clock time
     * @return its entry
     */
    Missing expect(final UUID identityId, final String name, final String reason, final long now) {
        return this.put(identityId, new Missing(name, 0, reason, now, now));
    }

    private Missing put(final UUID identityId, final Missing entry) {
        this.missing.put(identityId, entry);
        this.changed = true;
        return entry;
    }

    /** @param identityId a character that is back, or that nobody waits for any more */
    void forget(final UUID identityId) {
        this.changed |= this.missing.remove(identityId) != null;
    }

    private static long pause(final int failures) {
        // Five doublings already pass the longest pause; the bound keeps the shift from running over.
        return Math.min(LONGEST_PAUSE_MILLIS, FIRST_PAUSE_MILLIS << Math.min(failures - 1, 5));
    }

    /** Writes the missing residents when they changed since the last write. */
    void saveChanges() throws IOException {
        if (this.changed) {
            this.save(this.state);
        }
    }

    /**
     * Writes a state with the residents missing in it, atomically where the file system allows.
     *
     * @param next the state to record
     * @throws IOException when the file cannot be written; the state and the missing stay as they were
     */
    void save(final VillagerResidentParking.State next) throws IOException {
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("schema-version", SCHEMA_VERSION);
        yaml.set("state", next.name().toLowerCase(Locale.ROOT));
        this.missing.forEach((identityId, entry) -> {
            final String base = "missing." + identityId;
            yaml.set(base + ".name", entry.name());
            yaml.set(base + ".failures", entry.failures());
            yaml.set(base + ".refusal", entry.refusal());
            yaml.set(base + ".since-millis", entry.sinceMillis());
            yaml.set(base + ".next-try-millis", entry.nextTryMillis());
        });
        final Path parent = this.path.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        final Path temporary = Files.createTempFile(parent, ".parking.", ".tmp");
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
        this.state = next;
        this.changed = false;
    }

    /**
     * One resident an unpark could not bring back yet.
     *
     * @param name the character's name, for the operator
     * @param failures how many tries failed; 0 before the first of one that was not on record
     * @param refusal the code of what refused the last try
     * @param sinceMillis when it was first missed, in milliseconds since the epoch
     * @param nextTryMillis when it is tried next, in milliseconds since the epoch
     */
    record Missing(String name, int failures, String refusal, long sinceMillis, long nextTryMillis) {
        /** Validates the components. */
        Missing {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(refusal, "refusal");
            if (failures < 0) {
                throw new IllegalArgumentException("Failed returns cannot be fewer than none.");
            }
        }

        /** @param now the wall-clock time @return milliseconds until the next try, 0 when it is due */
        long waitMillis(final long now) {
            final long left = this.nextTryMillis - now;
            // A clock set back would hold the resident for as long as it was set back.
            return left > LONGEST_PAUSE_MILLIS ? 0L : Math.max(0L, left);
        }

        /** @param now the wall-clock time @return whether the next try is due */
        boolean due(final long now) {
            return this.waitMillis(now) == 0L;
        }
    }
}
