package ai.epic.villagers.population;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.mannequin.MannequinBodyState;
import ai.epic.core.api.mannequin.MannequinEffect;
import ai.epic.core.api.state.ActorVitalsSnapshot;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Where each parked resident stood and how its body was, kept on disk so that an unpark puts it back
 * there and not at its bed (Minds, 2026-11-13: a park is to be neutral; the maintainer's rule that nothing stuck
 * gets away except through the world means a park may move nobody). The maintainer made one exception ("Home after an
 * hour"): one that could not return there for about an hour of tries comes home to its bed ({@link VillagerParkedReturns}).
 *
 * <p>{@link VillagerResidentParking} {@link #keep}s each character's place, and its health, hunger, fire, air and
 * status effects as Core reads them ({@link Vitals}), before it removes the actor, and {@link #save}s the file
 * ({@value #FILE_NAME}, written atomically) beside the kept inventories before the first removal.
 * {@link VillagerParkedReturns} makes the body, wherever it returns, with those vitals ({@link Vitals#bodyState}, Core API 2.119's
 * body state, given only to the ensure that makes the body; an entry without fire, air or effects is unreadable, none
 * having been kept before 2.119 on any server) and {@link #forget}s the entry once the body is
 * back or nobody waits for it any more. A return Core refuses keeps the entry for the next try. Entries are keyed by the
 * character's identity. Not thread-safe; used on the server thread.</p>
 */
public final class VillagerParkedBodies {
    /** File name inside the plugin data folder. */
    public static final String FILE_NAME = "parked-bodies.yml";
    static final int SCHEMA_VERSION = 1;

    private final Path path;
    private final Map<UUID, Body> entries = new LinkedHashMap<>();

    private VillagerParkedBodies(final Path path) {
        this.path = path;
    }

    /**
     * Loads the kept bodies, none when the file does not exist yet.
     *
     * @param path the file
     * @return the store
     * @throws IOException when the file cannot be read, uses an unknown schema or holds an unreadable entry
     */
    public static VillagerParkedBodies load(final Path path) throws IOException {
        final VillagerParkedBodies store = new VillagerParkedBodies(Objects.requireNonNull(path, "path"));
        if (!Files.exists(path)) {
            return store;
        }
        final YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(path.toFile());
        } catch (InvalidConfigurationException malformed) {
            throw new IOException("Unreadable parked bodies " + path + ": " + malformed.getMessage(), malformed);
        }
        if (yaml.getInt("schema-version", SCHEMA_VERSION) != SCHEMA_VERSION) {
            throw new IOException("Parked bodies " + path + " use an unknown schema-version.");
        }
        final ConfigurationSection residents = yaml.getConfigurationSection("residents");
        if (residents != null) {
            for (String identity : residents.getKeys(false)) {
                final ConfigurationSection section = residents.getConfigurationSection(identity);
                try {
                    final WorldPosition place = new WorldPosition(
                        UUID.fromString(Objects.requireNonNull(section.getString("world-id"), "world-id")),
                        Objects.requireNonNull(section.getString("world-key"), "world-key"),
                        section.getDouble("x"), section.getDouble("y"), section.getDouble("z"),
                        (float) section.getDouble("yaw"), (float) section.getDouble("pitch"));
                    final ConfigurationSection vitals = section.getConfigurationSection("vitals");
                    store.entries.put(UUID.fromString(identity), new Body(
                        section.getString("name", identity), place,
                        vitals == null ? Optional.empty() : Optional.of(new Vitals(
                            vitals.getDouble("health"), vitals.getDouble("maximum-health"), vitals.getDouble("absorption"),
                            vitals.getInt("food"), (float) vitals.getDouble("saturation"), (float) vitals.getDouble("exhaustion"),
                            required(vitals, "fire-ticks"), required(vitals, "air"), effects(vitals.getMapList("effects"))))
                    ));
                } catch (RuntimeException malformed) {
                    throw new IOException("Parked bodies " + path + " hold an unreadable entry for " + identity + ".", malformed);
                }
            }
        }
        return store;
    }

    /**
     * Keeps where a character stood and how its body was, replacing an earlier entry.
     *
     * @param identityId the character
     * @param body its place and vitals
     */
    public void keep(final UUID identityId, final Body body) {
        this.entries.put(Objects.requireNonNull(identityId, "identityId"), Objects.requireNonNull(body, "body"));
    }

    /** @return the characters with a kept body, in the order kept */
    public List<UUID> identities() {
        return List.copyOf(this.entries.keySet());
    }

    /**
     * Reads a character's kept body.
     *
     * @param identityId the character
     * @return its entry, empty when none is kept
     */
    public Optional<Body> entry(final UUID identityId) {
        return Optional.ofNullable(this.entries.get(identityId));
    }

    /**
     * Forgets a character's kept body.
     *
     * @param identityId the character
     * @return the entry forgotten, empty when none was kept
     */
    public Optional<Body> forget(final UUID identityId) {
        return Optional.ofNullable(this.entries.remove(identityId));
    }

    /**
     * Writes the kept bodies, atomically where the file system allows.
     *
     * @throws IOException when the file cannot be written
     */
    public void save() throws IOException {
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("schema-version", SCHEMA_VERSION);
        for (Map.Entry<UUID, Body> kept : this.entries.entrySet()) {
            final String base = "residents." + kept.getKey();
            final Body body = kept.getValue();
            yaml.set(base + ".name", body.name());
            yaml.set(base + ".world-id", body.place().worldId().toString());
            yaml.set(base + ".world-key", body.place().worldKey());
            yaml.set(base + ".x", body.place().x());
            yaml.set(base + ".y", body.place().y());
            yaml.set(base + ".z", body.place().z());
            yaml.set(base + ".yaw", (double) body.place().yaw());
            yaml.set(base + ".pitch", (double) body.place().pitch());
            body.vitals().ifPresent(vitals -> {
                yaml.set(base + ".vitals.health", vitals.health());
                yaml.set(base + ".vitals.maximum-health", vitals.maximumHealth());
                yaml.set(base + ".vitals.absorption", vitals.absorption());
                yaml.set(base + ".vitals.food", vitals.food());
                yaml.set(base + ".vitals.saturation", (double) vitals.saturation());
                yaml.set(base + ".vitals.exhaustion", (double) vitals.exhaustion());
                yaml.set(base + ".vitals.fire-ticks", vitals.fireTicks());
                yaml.set(base + ".vitals.air", vitals.air());
                yaml.set(base + ".vitals.effects", vitals.effects().stream().map(effect -> {
                    final Map<String, Object> written = new LinkedHashMap<>();
                    written.put("key", effect.key());
                    written.put("amplifier", effect.amplifier());
                    written.put("duration-ticks", effect.durationTicks());
                    written.put("ambient", effect.ambient());
                    return written;
                }).toList());
            });
        }
        final Path parent = this.path.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        final Path temporary = Files.createTempFile(parent, ".parked-bodies.", ".tmp");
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

    /** Reads kept effects back; an entry missing a value reads as Core would refuse it, and the unpark drops it. */
    /** An entry's whole number, which every entry since Core API 2.119 carries; one without it is unreadable. */
    private static int required(final ConfigurationSection vitals, final String key) {
        if (!vitals.isInt(key)) {
            throw new IllegalArgumentException("vitals lack " + key);
        }
        return vitals.getInt(key);
    }

    private static List<Effect> effects(final List<Map<?, ?>> kept) {
        return kept.stream().map(effect -> new Effect(String.valueOf(effect.get("key")),
            effect.get("amplifier") instanceof Number amplifier ? amplifier.intValue() : -1,
            effect.get("duration-ticks") instanceof Number duration ? duration.intValue() : 0,
            Boolean.TRUE.equals(effect.get("ambient")))).toList();
    }

    /**
     * One character's body as it was parked.
     *
     * @param name the character's name, for log lines
     * @param place where it stood, or for a trader on a simulated road where Core's road had it
     * @param vitals its health and hunger, empty when Core could not read them
     */
    public record Body(String name, WorldPosition place, Optional<Vitals> vitals) {
        /** Validates the components. */
        public Body {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(place, "place");
            vitals = vitals == null ? Optional.empty() : vitals;
        }
    }

    /**
     * One status effect a body had, as Core read it ({@code StatusEffectSnapshot}), in ticks.
     *
     * @param key the effect's namespaced key
     * @param amplifier its amplifier, 0 for level one
     * @param durationTicks ticks left, or {@link MannequinEffect#INFINITE} for an effect without end
     * @param ambient whether it came from a beacon or conduit
     */
    public record Effect(String key, int amplifier, int durationTicks, boolean ambient) {
        /** Validates the key's presence. */
        public Effect {
            Objects.requireNonNull(key, "key");
        }

        /**
         * Reads one of Core's effect snapshots: an effect without end, which Core gives as the longest duration
         * there is, and any too long for a tick count, as {@link MannequinEffect#INFINITE}.
         *
         * @param snapshot Core's reading
         * @return the effect in ticks
         */
        public static Effect of(final ai.epic.core.api.state.StatusEffectSnapshot snapshot) {
            final long ticks = snapshot.remaining().getSeconds() >= Long.MAX_VALUE / 1_000L ? Long.MAX_VALUE
                : snapshot.remaining().toMillis() / 50L;
            return new Effect(snapshot.effectKey(), snapshot.amplifier(),
                ticks > Integer.MAX_VALUE ? MannequinEffect.INFINITE : (int) ticks, snapshot.ambient());
        }

        /** @return the effect Core is given, empty when Core would refuse it */
        Optional<MannequinEffect> given() {
            final int duration = this.durationTicks == MannequinEffect.INFINITE ? MannequinEffect.INFINITE : Math.max(1, this.durationTicks);
            try {
                return Optional.of(new MannequinEffect(this.key, Math.max(0, Math.min(255, this.amplifier)), duration, this.ambient));
            } catch (IllegalArgumentException refused) {
                return Optional.empty();
            }
        }
    }

    /**
     * A body's health, hunger, fire, air and status effects as Core read them from its bound body or stored capsule.
     *
     * @param health health points
     * @param maximumHealth its maximum
     * @param absorption absorption points
     * @param food food level, 0 to 20
     * @param saturation saturation
     * @param exhaustion exhaustion
     * @param fireTicks ticks it still burned; Paper's negative count of a body not alight reads as 0
     * @param air its air in ticks
     * @param effects its status effects
     */
    public record Vitals(
        double health, double maximumHealth, double absorption, int food, float saturation, float exhaustion,
        int fireTicks, int air, List<Effect> effects
    ) {
        /** Copies the effects. */
        public Vitals {
            effects = List.copyOf(Objects.requireNonNull(effects, "effects"));
        }

        /** @param read the actor's live or stored vitals @return the values written to the existing parking schema */
        public static Vitals of(final ActorVitalsSnapshot read) {
            return new Vitals(read.health(), read.maximumHealth(), read.absorptionHealth(), read.foodLevel(),
                read.saturation(), read.exhaustion(), read.fireTicks(), read.airTicks(), read.effects().stream().map(Effect::of).toList());
        }

        /**
         * The least health a body is made with, for one parked at no health or with none Core could read as a number:
         * Core makes no body at 0, and a park is to heal nobody, so it comes back as near death as a body can live.
         */
        public static final double LEAST_HEALTH = 0.5D;

        /**
         * The body state Core is given at the unpark (Core API 2.119), each value brought within what Core accepts so
         * that no ensure fails for it: health at least {@link #LEAST_HEALTH}, absorption not below 0, food within 0 to
         * 20, saturation within 0 and the food level, exhaustion within 0 and 40, fire within 0 and
         * {@link MannequinBodyState#MAXIMUM_FIRE_TICKS}, air not below 0, and an effect's amplifier within 0 and 255 and
         * its duration at least one tick; an effect whose key Core would refuse is left off. A value that is no number
         * counts as the least it may be. {@link #adjusted} names every value changed.
         *
         * @return the state, which Core's constructor accepts
         */
        public MannequinBodyState bodyState() {
            final int foodLevel = Math.max(0, Math.min(MannequinBodyState.MAXIMUM_FOOD_LEVEL, this.food));
            return new MannequinBodyState(
                Double.isFinite(this.health) && this.health >= LEAST_HEALTH ? this.health : LEAST_HEALTH,
                Double.isFinite(this.absorption) && this.absorption > 0.0D ? this.absorption : 0.0D,
                foodLevel,
                Float.isFinite(this.saturation) ? Math.max(0.0F, Math.min(foodLevel, this.saturation)) : 0.0F,
                Float.isFinite(this.exhaustion) ? Math.max(0.0F, Math.min(MannequinBodyState.MAXIMUM_EXHAUSTION, this.exhaustion)) : 0.0F,
                Math.max(0, Math.min(MannequinBodyState.MAXIMUM_FIRE_TICKS, this.fireTicks)),
                Math.max(0, this.air),
                this.effects.stream().map(Effect::given).flatMap(Optional::stream).toList()
            );
        }

        /** @return the kept values {@link #bodyState} changed, as {@code name kept→given}, empty when none */
        public List<String> adjusted() {
            final MannequinBodyState given = this.bodyState();
            final List<String> changed = new java.util.ArrayList<>();
            if (Double.compare(given.health(), this.health) != 0) {
                changed.add("health " + this.health + "→" + given.health());
            }
            if (Double.compare(given.absorption(), this.absorption) != 0) {
                changed.add("absorption " + this.absorption + "→" + given.absorption());
            }
            if (given.foodLevel() != this.food) {
                changed.add("food " + this.food + "→" + given.foodLevel());
            }
            if (Float.compare(given.saturation(), this.saturation) != 0) {
                changed.add("saturation " + this.saturation + "→" + given.saturation());
            }
            if (Float.compare(given.exhaustion(), this.exhaustion) != 0) {
                changed.add("exhaustion " + this.exhaustion + "→" + given.exhaustion());
            }
            // A body not alight reads a negative count in Paper; given as 0, it is no change worth a line.
            if (given.fireTicks() != Math.max(0, this.fireTicks)) {
                changed.add("fire " + this.fireTicks + "→" + given.fireTicks());
            }
            if (given.remainingAir() != this.air) {
                changed.add("air " + this.air + "→" + given.remainingAir());
            }
            for (Effect effect : this.effects) {
                final Optional<MannequinEffect> offered = effect.given();
                if (offered.isEmpty()) {
                    changed.add("effect " + effect.key() + " left off");
                } else if (offered.orElseThrow().amplifier() != effect.amplifier() || offered.orElseThrow().durationTicks() != effect.durationTicks()) {
                    changed.add("effect " + effect.key() + " " + effect.amplifier() + "/" + effect.durationTicks() + "→"
                        + offered.orElseThrow().amplifier() + "/" + offered.orElseThrow().durationTicks());
                }
            }
            return changed;
        }

        /** @return the vitals for a log line */
        public String shown() {
            return "health " + Math.round(this.health * 10.0D) / 10.0D + "/" + Math.round(this.maximumHealth * 10.0D) / 10.0D
                + ", food " + this.food + ", saturation " + Math.round(this.saturation * 10.0F) / 10.0F
                + ", exhaustion " + Math.round(this.exhaustion * 100.0F) / 100.0F
                + (this.fireTicks > 0 ? ", burning " + this.fireTicks + " ticks" : "")
                + (this.air != MannequinBodyState.FULL_AIR ? ", air " + this.air : "")
                + (this.effects.isEmpty() ? "" : ", effects " + this.effects.stream()
                    .map(effect -> effect.key() + " " + effect.amplifier() + " " + (effect.durationTicks() == MannequinEffect.INFINITE
                        ? "without end" : effect.durationTicks() + " ticks")).toList());
        }
    }
}
