package ai.epic.villagers.economy;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.role.VillagerCraftingRecipes;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.ToIntFunction;
import java.util.stream.Stream;

/**
 * How much of each kind of item a village keeps in its chests before its producers stop (the maintainer,
 * 2026-10-23: storage must not fill up with piles of items, so there are caps; producers pause at a
 * cap and start again once it falls to three quarters, with the large starting values).
 *
 * <p>Items are counted in groups, so every food together is one cap and every kind of stone another:
 * {@link #group} names an item's group (the item's own key when it belongs to none), and
 * {@link #cap} its cap, {@link #defaultCap()} for an item no group or override names. The
 * {@link #DEFAULTS} are the operator's starting values, each replaceable under
 * {@code storage.caps} in {@code config.yml} by group name or item key ({@link #with}). Whether a
 * village is at a cap is {@code VillagerStorehouseStock}'s to read, from its chests. For a choice
 * among several materials, {@link #surplusIn} groups one observed shelf once. Pure and
 * Bukkit-free; counts are items, not stacks.</p>
 *
 * @param caps cap by group name or item key, each at least 0
 * @param defaultCap cap of an item nothing names, at least 0
 */
public record VillagerStorageCaps(Map<String, Integer> caps, int defaultCap) {
    /** The group of every kind of stone a miner brings back. */
    public static final String STONE = "stone";
    /** The group of every food. */
    public static final String FOOD = "food";
    /** The group of every log. */
    public static final String LOGS = "logs";
    /** The group of every kind of planks. */
    public static final String PLANKS = "planks";

    private static final Map<String, List<String>> GROUPS = Map.of(
        STONE, List.of("minecraft:cobblestone", "minecraft:cobbled_deepslate", "minecraft:granite", "minecraft:diorite",
            "minecraft:andesite", "minecraft:tuff", "minecraft:calcite", "minecraft:sandstone", "minecraft:red_sandstone",
            "minecraft:dripstone_block", "minecraft:stone"),
        "dirt", List.of("minecraft:dirt", "minecraft:coarse_dirt", "minecraft:rooted_dirt"),
        "sand", List.of("minecraft:sand", "minecraft:red_sand"),
        "coal", List.of("minecraft:coal", "minecraft:charcoal")
    );

    /** The starting caps. */
    public static final VillagerStorageCaps DEFAULTS = new VillagerStorageCaps(defaults(), 64);

    /** Copies the map and validates the counts. */
    public VillagerStorageCaps {
        caps = Map.copyOf(Objects.requireNonNull(caps, "caps"));
        if (defaultCap < 0 || caps.values().stream().anyMatch(cap -> cap < 0)) {
            throw new IllegalArgumentException("A storage cap is at least 0.");
        }
    }

    /**
     * Names an item's group.
     *
     * @param item an item
     * @return {@link #FOOD}, {@link #LOGS}, {@link #PLANKS}, another group's name, or the item's key
     */
    public static String group(final ItemKey item) {
        if (VillagerNeedsPolicy.FOODS.contains(item)) {
            return FOOD;
        }
        if (VillagerCraftingRecipes.LOGS.contains(item)) {
            return LOGS;
        }
        if (item.value().startsWith("minecraft:") && item.value().endsWith("_planks")) {
            return PLANKS;
        }
        return GROUPS.entrySet().stream()
            .filter(entry -> entry.getValue().contains(item.value()))
            .map(Map.Entry::getKey)
            .findFirst()
            .orElse(item.value());
    }

    /**
     * Reports how many of an item lie over its cap: what its group holds beyond the cap, no more
     * than the item's own count. That stock is spent first, on filling spent dirt pits and as a
     * trader's surplus ("Caps stay. What is over a cap is still picked up and used
     * first to fill spent dirt pits and as a trader's surplus").
     *
     * @param held what a village's chests hold, by item
     * @param item an item
     * @return 0 when its group is at or under the cap
     */
    public int over(final Map<ItemKey, Integer> held, final ItemKey item) {
        final String group = group(item);
        final int total = held.entrySet().stream().filter(entry -> group(entry.getKey()).equals(group)).mapToInt(Map.Entry::getValue).sum();
        return this.surplus(held.getOrDefault(item, 0), total, group);
    }

    /**
     * Groups one observed inventory for repeated surplus queries using the same cap rules as {@link #over}.
     * Its per-item quantities and group totals belong to that observation even if the caller's map changes.
     *
     * @param held quantities in the complete source observation
     * @return the number of each item that this observation can spare above its group cap
     */
    public ToIntFunction<ItemKey> surplusIn(final Map<ItemKey, Integer> held) {
        final Map<ItemKey, Integer> quantities = new HashMap<>();
        final Map<String, Integer> totals = new HashMap<>();
        held.forEach((item, amount) -> {
            quantities.put(item, amount);
            totals.merge(group(item), amount, Integer::sum);
        });
        return item -> {
            final String group = group(item);
            return this.surplus(quantities.getOrDefault(item, 0), totals.getOrDefault(group, 0), group);
        };
    }

    private int surplus(final int quantity, final int groupTotal, final String group) {
        return Math.max(0, Math.min(quantity, groupTotal - this.caps.getOrDefault(group, this.defaultCap)));
    }

    /**
     * Reports an item's cap.
     *
     * @param item an item
     * @return its group's cap, or the default
     */
    public int cap(final ItemKey item) {
        return this.caps.getOrDefault(group(item), this.defaultCap);
    }

    /**
     * Replaces caps.
     *
     * @param overrides cap by group name or item key, as {@code storage.caps} names them
     * @param newDefault the new default, or empty to keep it
     * @return the caps with the overrides applied
     */
    public VillagerStorageCaps with(final Map<String, Integer> overrides, final Optional<Integer> newDefault) {
        final Map<String, Integer> merged = new LinkedHashMap<>(this.caps);
        merged.putAll(overrides);
        return new VillagerStorageCaps(merged, newDefault.orElse(this.defaultCap));
    }

    private static Map<String, Integer> defaults() {
        final Map<String, Integer> caps = new LinkedHashMap<>();
        caps.put(STONE, 1_024);
        caps.put("dirt", 128);
        caps.put("sand", 128);
        caps.put("minecraft:gravel", 128);
        caps.put(LOGS, 256);
        caps.put(PLANKS, 256);
        caps.put("coal", 128);
        caps.put(FOOD, 128);
        Stream.of("minecraft:raw_iron", "minecraft:raw_copper").forEach(item -> caps.put(item, 128));
        Stream.of("minecraft:raw_gold", "minecraft:redstone", "minecraft:lapis_lazuli").forEach(item -> caps.put(item, 64));
        Stream.of("minecraft:diamond", "minecraft:emerald").forEach(item -> caps.put(item, 32));
        return caps;
    }
}
