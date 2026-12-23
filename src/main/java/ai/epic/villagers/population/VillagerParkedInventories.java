package ai.epic.villagers.population;

import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.InventorySlotSnapshot;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemCosmetics;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemStackSnapshot;
import ai.epic.core.api.inventory.Loadout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.TreeMap;
import java.util.UUID;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * What each parked resident carried, kept on disk so an unpark gives it back (live 2026-11-11 on
 * the test server: six parks in a day left every village with nothing, since Core deletes an actor's
 * inventory with the actor and Villagers had saved none of it).
 *
 * <p>{@link VillagerResidentParking} {@link #keep}s a character's Core inventory snapshot before it
 * removes the actor, {@link #save}s the file ({@value #FILE_NAME}, written atomically) before the
 * first removal, and after the character's body is back asks for its {@link Entry#loadout}: the
 * equipment slot by slot and every carried stack as a minimum, which Core tops up and never
 * adds on top of, so giving it back twice duplicates nothing. Entries are keyed by the character's
 * identity, so a different character never inherits one; an entry is {@link #forget forgotten} once
 * Core accepts it. After {@link #MAX_ATTEMPTS} refusals ({@link #refused}), it remains
 * durable for reconciliation and automatic offers stop. A saved in-flight marker also
 * stops automatic replay after an interrupted Core call. Ordinary pending entries for departed
 * characters are retired by the parking manager. Health and hunger are kept beside it, in
 * {@link VillagerParkedBodies}.</p>
 *
 * <p>A stack comes back with what {@link ItemStackSnapshot} holds of it. Everything else is lost for good, such as the
 * enchantments stored in an enchanted book, what is inside a container and the text of a book, although Core calls such a
 * snapshot complete. A stack Core captured without its details comes back as plain items ({@link Entry#detailLost}).</p>
 *
 * <p>{@code VillagerTravellingTraders} keeps a second store of this kind for what each trader carried when it
 * last took the road ({@code trader-road-inventories.yml}). Parking reads the actual inventory first, including a
 * simulated actor's stored inventory. When Core cannot read a bodiless trader, its recorded departure inventory
 * remains available after a restart. Both stores run on the server thread.</p>
 */
public final class VillagerParkedInventories {
    /** File name inside the plugin data folder. */
    public static final String FILE_NAME = "parked-inventories.yml";
    static final int SCHEMA_VERSION = 1;
    /** How often a character's inventory is offered before it is held for reconciliation. */
    static final int MAX_ATTEMPTS = 2;

    private final Path path;
    private final Map<UUID, Entry> entries = new LinkedHashMap<>();

    private VillagerParkedInventories(final Path path) {
        this.path = path;
    }

    /** @return a store that keeps its entries in memory only and writes no file, for tests and a failed load */
    public static VillagerParkedInventories inMemory() {
        return new VillagerParkedInventories(null);
    }

    /**
     * Loads the kept inventories, none when the file does not exist yet.
     *
     * @param path the file
     * @return the store
     * @throws IOException when the file cannot be read or uses an unknown schema
     */
    public static VillagerParkedInventories load(final Path path) throws IOException {
        final VillagerParkedInventories store = new VillagerParkedInventories(java.util.Objects.requireNonNull(path, "path"));
        if (!Files.exists(path)) {
            return store;
        }
        final YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(path.toFile());
        } catch (InvalidConfigurationException malformed) {
            throw new IOException("Unreadable parked inventories " + path + ": " + malformed.getMessage(), malformed);
        }
        if (yaml.getInt("schema-version", SCHEMA_VERSION) != SCHEMA_VERSION) {
            throw new IOException("Parked inventories " + path + " use an unknown schema-version.");
        }
        final ConfigurationSection residents = yaml.getConfigurationSection("residents");
        if (residents != null) {
            for (String identity : residents.getKeys(false)) {
                final ConfigurationSection section = residents.getConfigurationSection(identity);
                try {
                    final Map<EquipmentSlot, ItemStackSnapshot> equipment = new EnumMap<>(EquipmentSlot.class);
                    final ConfigurationSection worn = section.getConfigurationSection("equipment");
                    if (worn != null) {
                        for (String slot : worn.getKeys(false)) {
                            equipment.put(EquipmentSlot.valueOf(slot), item(worn.getConfigurationSection(slot).getValues(false)));
                        }
                    }
                    final List<ItemStackSnapshot> carried = new ArrayList<>();
                    for (Map<?, ?> stack : section.getMapList("carried")) {
                        carried.add(item(stack));
                    }
                    store.entries.put(UUID.fromString(identity), new Entry(
                        section.getString("name", identity), equipment, carried, section.getBoolean("detail-lost"), section.getInt("attempts"),
                        section.getBoolean("applying")
                    ));
                } catch (RuntimeException malformed) {
                    throw new IOException("Parked inventories " + path + " hold an unreadable entry for " + identity + ".", malformed);
                }
            }
        }
        return store;
    }

    /**
     * Keeps what a character carries, replacing an earlier entry; a character that carries nothing
     * keeps no entry.
     *
     * @param identityId the character
     * @param name its name, for log lines
     * @param snapshot Core's inventory snapshot of its actor
     */
    public void keep(final UUID identityId, final String name, final InventorySnapshot snapshot) {
        boolean detailLost = !snapshot.detailsComplete();
        final Map<EquipmentSlot, ItemStackSnapshot> equipment = new EnumMap<>(EquipmentSlot.class);
        for (Map.Entry<EquipmentSlot, ItemStackSnapshot> worn : snapshot.equipment().entrySet()) {
            detailLost |= !worn.getValue().detailsComplete();
            equipment.put(worn.getKey(), plainUnlessComplete(worn.getValue()));
        }
        final List<ItemStackSnapshot> carried = new ArrayList<>();
        final List<ItemStackSnapshot> stored = snapshot.slots().stream().map(InventorySlotSnapshot::item).flatMap(Optional::stream).toList();
        if (stored.isEmpty() || stored.stream().anyMatch(stack -> !stack.detailsComplete())) {
            // Without the slots' details, the counts: Core includes every equipped slot in the totals.
            detailLost |= !stored.isEmpty();
            final Map<ItemKey, Integer> counts = new TreeMap<>(java.util.Comparator.comparing(ItemKey::value));
            counts.putAll(snapshot.aggregateCounts());
            snapshot.equipment().values().forEach(stack ->
                counts.computeIfPresent(stack.key(), (key, amount) -> amount - stack.amount()));
            counts.forEach((key, amount) -> {
                if (amount > 0) {
                    carried.add(plain(key, amount, 64));
                }
            });
        } else {
            carried.addAll(stored);
        }
        if (equipment.isEmpty() && carried.isEmpty()) {
            this.entries.remove(identityId);
        } else {
            this.entries.put(identityId, new Entry(name, equipment, carried, detailLost, 0, false));
        }
    }

    /**
     * Keeps an entry read elsewhere under a character, replacing an earlier one, with its refusals counted
     * afresh: what a trader on the road carried, as its road reading kept it.
     *
     * @param identityId the character
     * @param name its name, for log lines
     * @param entry what it carried
     */
    public void keep(final UUID identityId, final String name, final Entry entry) {
        this.entries.put(identityId, new Entry(name, entry.equipment(), entry.carried(), entry.detailLost(), 0, false));
    }

    /** @return the characters with a kept inventory, in the order kept */
    public List<UUID> identities() {
        return List.copyOf(this.entries.keySet());
    }

    /**
     * Reads a character's kept inventory.
     *
     * @param identityId the character
     * @return its entry, empty when none is kept
     */
    public Optional<Entry> entry(final UUID identityId) {
        return Optional.ofNullable(this.entries.get(identityId));
    }

    /**
     * Forgets a character's kept inventory.
     *
     * @param identityId the character
     * @return the entry forgotten, empty when none was kept
     */
    public Optional<Entry> forget(final UUID identityId) {
        return Optional.ofNullable(this.entries.remove(identityId));
    }

    /** Saves the replay barrier before a caller can apply the kit to a live body. */
    void beginApply(UUID identityId) throws IOException {
        final var entry = this.entry(identityId).orElseThrow();
        if (entry.applying()) throw new IllegalStateException("parked inventory already applying");
        this.entries.put(identityId, new Entry(entry.name(), entry.equipment(), entry.carried(), entry.detailLost(),
            entry.attempts(), true));
        this.save();
    }

    /**
     * Records that Core refused a character's inventory.
     *
     * @param identityId the character
     * @return true when it has now been refused {@link #MAX_ATTEMPTS} times and must be held for reconciliation
     */
    public boolean refused(final UUID identityId) {
        final Entry entry = this.entries.get(identityId);
        if (entry == null) {
            return false;
        }
        final Entry counted = new Entry(entry.name(), entry.equipment(), entry.carried(), entry.detailLost(), Math.min(MAX_ATTEMPTS, entry.attempts() + 1), false);
        this.entries.put(identityId, counted);
        return counted.attempts() >= MAX_ATTEMPTS;
    }

    /**
     * Writes the kept inventories, atomically where the file system allows.
     *
     * @throws IOException when the file cannot be written
     */
    public void save() throws IOException {
        if (this.path == null) {
            return;
        }
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("schema-version", SCHEMA_VERSION);
        for (Map.Entry<UUID, Entry> kept : this.entries.entrySet()) {
            final String base = "residents." + kept.getKey();
            final Entry entry = kept.getValue();
            yaml.set(base + ".name", entry.name());
            yaml.set(base + ".attempts", entry.attempts());
            yaml.set(base + ".applying", entry.applying());
            yaml.set(base + ".detail-lost", entry.detailLost());
            entry.equipment().forEach((slot, stack) -> yaml.createSection(base + ".equipment." + slot.name(), map(stack)));
            yaml.set(base + ".carried", entry.carried().stream().map(VillagerParkedInventories::map).toList());
        }
        final Path parent = this.path.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        final Path temporary = Files.createTempFile(parent, ".parked-inventories.", ".tmp");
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

    private static ItemStackSnapshot plainUnlessComplete(final ItemStackSnapshot stack) {
        return stack.detailsComplete() ? stack : plain(stack.key(), stack.amount(), stack.maxStackSize());
    }

    private static ItemStackSnapshot plain(final ItemKey key, final int amount, final int maxStackSize) {
        return new ItemStackSnapshot(key, amount, Math.max(amount, maxStackSize), OptionalInt.empty(), OptionalInt.empty(), false, Map.of(), true, Optional.empty(), Optional.empty(), Map.of());
    }

    private static Map<String, Object> map(final ItemStackSnapshot stack) {
        final Map<String, Object> map = new LinkedHashMap<>();
        map.put("key", stack.key().value());
        map.put("amount", stack.amount());
        map.put("max-stack", stack.maxStackSize());
        stack.damage().ifPresent(damage -> map.put("damage", damage));
        stack.maxDamage().ifPresent(damage -> map.put("max-damage", damage));
        if (stack.unbreakable()) {
            map.put("unbreakable", true);
        }
        if (!stack.enchantments().isEmpty()) {
            map.put("enchantments", new TreeMap<>(stack.enchantments()));
        }
        stack.potion().ifPresent(potion -> map.put("potion", potion));
        stack.customName().ifPresent(name -> map.put("custom-name", name));
        if (!stack.pluginData().isEmpty()) {
            map.put("plugin-data", new TreeMap<>(stack.pluginData()));
        }
        final ItemCosmetics cosmetics = stack.cosmetics();
        cosmetics.formattedName().ifPresent(name -> map.put("formatted-name", name));
        cosmetics.glintOverride().ifPresent(glint -> map.put("glint", glint));
        cosmetics.leatherRgb().ifPresent(rgb -> map.put("leather-rgb", rgb));
        cosmetics.trim().ifPresent(trim -> {
            map.put("trim-material", trim.material());
            map.put("trim-pattern", trim.pattern());
        });
        return map;
    }

    private static ItemStackSnapshot item(final Map<?, ?> map) {
        final Map<String, Integer> enchantments = new TreeMap<>();
        children(map.get("enchantments")).forEach((key, level) -> enchantments.put(key, ((Number) level).intValue()));
        final Map<String, String> pluginData = new TreeMap<>();
        children(map.get("plugin-data")).forEach((key, value) -> pluginData.put(key, String.valueOf(value)));
        return new ItemStackSnapshot(
            new ItemKey(String.valueOf(map.get("key")).toLowerCase(Locale.ROOT)),
            ((Number) map.get("amount")).intValue(),
            ((Number) map.get("max-stack")).intValue(),
            map.get("damage") instanceof Number damage ? OptionalInt.of(damage.intValue()) : OptionalInt.empty(),
            map.get("max-damage") instanceof Number damage ? OptionalInt.of(damage.intValue()) : OptionalInt.empty(),
            Boolean.TRUE.equals(map.get("unbreakable")),
            enchantments,
            true,
            Optional.ofNullable(map.get("potion")).map(String::valueOf),
            Optional.ofNullable(map.get("custom-name")).map(String::valueOf),
            pluginData,
            new ItemCosmetics(Optional.ofNullable((String) map.get("formatted-name")), Optional.ofNullable((Boolean) map.get("glint")),
                map.get("leather-rgb") instanceof Number rgb ? OptionalInt.of(rgb.intValue()) : OptionalInt.empty(),
                map.containsKey("trim-material") || map.containsKey("trim-pattern")
                    ? Optional.of(new ItemCosmetics.Trim((String) map.get("trim-material"), (String) map.get("trim-pattern")))
                    : Optional.empty())
        );
    }

    private static Map<String, Object> children(final Object value) {
        final Map<String, Object> children = new LinkedHashMap<>();
        if (value instanceof ConfigurationSection section) {
            children.putAll(section.getValues(false));
        } else if (value instanceof Map<?, ?> map) {
            map.forEach((key, child) -> children.put(String.valueOf(key), child));
        }
        return children;
    }

    /**
     * One character's kept inventory.
     *
     * @param name the character's name, for log lines
     * @param equipment what it wore and held, by slot
     * @param carried the stacks it carried besides
     * @param detailLost whether Core captured some of it without its details, so those items come
     *     back plain (undamaged, unenchanted)
     * @param attempts how often Core has refused it
     * @param applying a Core call reserved on disk without a proved terminal result
     */
    public record Entry(
        String name,
        Map<EquipmentSlot, ItemStackSnapshot> equipment,
        List<ItemStackSnapshot> carried,
        boolean detailLost,
        int attempts,
        boolean applying
    ) {
        /** Copies the components. */
        public Entry {
            equipment = Map.copyOf(equipment);
            carried = List.copyOf(carried);
        }

        /** @return the loadout that gives it back: exact equipment, carried stacks as minimums */
        public Loadout loadout() {
            return new Loadout(this.equipment, this.carried);
        }

        /**
         * @return what it holds, for a log line, such as {@code minecraft:bread x12, minecraft:iron_axe x1
         *     (damage 37/250)}; a worn or enchanted stack names its damage and enchantments
         */
        public String summary() {
            final Map<String, Integer> counts = new TreeMap<>();
            java.util.stream.Stream.concat(this.equipment.values().stream(), this.carried.stream())
                .forEach(stack -> counts.merge(stack.key().value(), stack.amount(), Integer::sum));
            final Map<String, String> wear = new TreeMap<>();
            java.util.stream.Stream.concat(this.equipment.values().stream(), this.carried.stream())
                .filter(stack -> stack.damage().isPresent() && stack.damage().getAsInt() > 0 || !stack.enchantments().isEmpty())
                .forEach(stack -> wear.merge(stack.key().value(),
                    (stack.damage().isPresent() && stack.damage().getAsInt() > 0
                        ? "damage " + stack.damage().getAsInt() + "/" + stack.maxDamage().orElse(0) : "")
                        + (stack.enchantments().isEmpty() ? "" : " " + new TreeMap<>(stack.enchantments())), (first, next) -> first + "; " + next));
            return counts.entrySet().stream().map(count -> count.getKey() + " x" + count.getValue()
                    + (wear.containsKey(count.getKey()) ? " (" + wear.get(count.getKey()).strip() + ")" : ""))
                .collect(java.util.stream.Collectors.joining(", "));
        }
    }
}
