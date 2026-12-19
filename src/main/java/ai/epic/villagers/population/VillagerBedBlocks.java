package ai.epic.villagers.population;

import org.bukkit.Material;

/**
 * Recognises permanent-home coloured beds, excluding native single-use straw guest beds.
 *
 * <p>Bukkit's {@code Tag.BEDS} needs a running server to initialise, which keeps the population
 * and replacement coordinators out of unit tests. Enumerating vanilla's sixteen colours keeps
 * the home reservation contract independent of other native bed-like items.</p>
 */
public final class VillagerBedBlocks {
    private static final java.util.Set<String> PERMANENT = java.util.stream.Stream.of(
        "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray", "light_gray", "cyan", "purple",
        "blue", "brown", "green", "red", "black").map(colour -> "minecraft:"+colour+"_bed").collect(java.util.stream.Collectors.toUnmodifiableSet());

    private VillagerBedBlocks() {
    }

    /**
     * Reports whether a material is a bed.
     *
     * @param material block material, possibly null
     * @return true for every vanilla bed colour
     */
    public static boolean isBed(final Material material) {
        return material != null && isBedKey("minecraft:"+material.name().toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * Reports whether a vanilla block key names a bed.
     *
     * @param blockKey namespaced block type, such as {@code minecraft:red_bed}, possibly null
     * @return true for every vanilla bed colour
     */
    public static boolean isBedKey(final String blockKey) {
        return blockKey != null && PERMANENT.contains(blockKey);
    }
}
