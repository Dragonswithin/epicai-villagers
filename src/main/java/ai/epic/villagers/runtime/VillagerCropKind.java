package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The field crops Villagers farmers harvest and replant, named by their Minecraft keys.
 *
 * <p>Each crop grows on farmland as one block whose age reaches {@link #matureAge()}; breaking it
 * drops its {@link #produce()} items, and planting its {@link #seed()} on farmland (Core's
 * item-on-block parity table) starts it again. Bukkit-free: blocks and items are namespaced
 * keys as Core's world-action and inventory requests take them.</p>
 */
public enum VillagerCropKind {
    WHEAT("minecraft:wheat", "minecraft:wheat_seeds", 7, "minecraft:wheat", "minecraft:wheat_seeds"),
    CARROTS("minecraft:carrots", "minecraft:carrot", 7, "minecraft:carrot"),
    POTATOES("minecraft:potatoes", "minecraft:potato", 7, "minecraft:potato", "minecraft:poisonous_potato"),
    BEETROOTS("minecraft:beetroots", "minecraft:beetroot_seeds", 3, "minecraft:beetroot", "minecraft:beetroot_seeds");

    /** The block a planted seed lies on. */
    public static final String FARMLAND = "minecraft:farmland";
    /** The block trampled farmland turns into, which a hoe tills back into farmland. */
    public static final String TRAMPLED_SOIL = "minecraft:dirt";

    private final String blockKey;
    private final ItemKey seed;
    private final int matureAge;
    private final List<ItemKey> produce;

    VillagerCropKind(
        final String blockKey,
        final String seed,
        final int matureAge,
        final String... produce
    ) {
        this.blockKey = blockKey;
        this.seed = new ItemKey(seed);
        this.matureAge = matureAge;
        this.produce = Arrays.stream(produce).map(ItemKey::new).toList();
    }

    /** @return the crop block's namespaced key, such as {@code minecraft:wheat} */
    public String blockKey() {
        return this.blockKey;
    }

    /** @return the item planted on farmland to grow this crop */
    public ItemKey seed() {
        return this.seed;
    }

    /** @return the block age at which the crop is ripe */
    public int matureAge() {
        return this.matureAge;
    }

    /** @return the items a ripe crop drops, its seed among them */
    public List<ItemKey> produce() {
        return this.produce;
    }

    /**
     * Finds the crop grown by a block.
     *
     * @param blockKey namespaced block key
     * @return the crop, or empty for any other block
     */
    public static Optional<VillagerCropKind> forBlock(final String blockKey) {
        return Arrays.stream(values()).filter(kind -> kind.blockKey.equals(blockKey)).findFirst();
    }

    /**
     * Finds the crop a carried item plants.
     *
     * @param item carried item
     * @return the crop, or empty when the item plants none
     */
    public static Optional<VillagerCropKind> forSeed(final ItemKey item) {
        return Arrays.stream(values()).filter(kind -> kind.seed.equals(item)).findFirst();
    }
}
