package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import java.util.Arrays;
import java.util.Optional;

/**
 * The trees Villagers foresters fell and replant, named by their Minecraft keys.
 *
 * <p>These keys identify stored ground hints and real seed kinds, not tree geometry or native ownership.
 * Core independently certifies every selected root and full component before felling.</p>
 */
public enum VillagerTreeKind {
    OAK("minecraft:oak_log", "minecraft:oak_sapling"),
    BIRCH("minecraft:birch_log", "minecraft:birch_sapling"),
    SPRUCE("minecraft:spruce_log", "minecraft:spruce_sapling"),
    JUNGLE("minecraft:jungle_log", "minecraft:jungle_sapling"),
    ACACIA("minecraft:acacia_log","minecraft:acacia_sapling"),
    DARK_OAK("minecraft:dark_oak_log","minecraft:dark_oak_sapling"),
    PALE_OAK("minecraft:pale_oak_log","minecraft:pale_oak_sapling"),
    CHERRY("minecraft:cherry_log","minecraft:cherry_sapling"),
    POPLAR("minecraft:poplar_log","minecraft:poplar_sapling"),
    MANGROVE("minecraft:mangrove_log","minecraft:mangrove_propagule"),
    CRIMSON("minecraft:crimson_stem","minecraft:crimson_fungus"),
    WARPED("minecraft:warped_stem","minecraft:warped_fungus");

    private final ItemKey log;
    private final ItemKey sapling;

    VillagerTreeKind(final String log, final String sapling) {
        this.log = new ItemKey(log);
        this.sapling = new ItemKey(sapling);
    }

    /** @return the log block key, which is also the item a broken log drops */
    public ItemKey log() {
        return this.log;
    }

    /** @return the sapling that grows this tree */
    public ItemKey sapling() {
        return this.sapling;
    }

    /**
     * Finds the tree a sapling grows.
     *
     * @param item carried item
     * @return the tree, or empty when the item is no supported sapling
     */
    public static Optional<VillagerTreeKind> forSapling(final ItemKey item) {
        return Arrays.stream(values()).filter(kind -> kind.sapling.equals(item)).findFirst();
    }
}
