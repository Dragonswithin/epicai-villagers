package ai.epic.villagers.role;

import ai.epic.core.api.inventory.ItemKey;

/**
 * The tools working residents use: a forester's axe, a crop farmer's hoe, a miner's pickaxe and a
 * shepherd's or weaver's shears.
 *
 * <p>Villagers supplies no tool (residents start with nothing). A resident works
 * with a carried tool ({@link #matches}), taken in hand with {@code inventory().selectHeldItem};
 * one that carries none wishes for one ({@code VillagerNeedsPolicy}), accepting its whole
 * {@link #family} and naming {@link #preferred} first, the version a village can make from its own
 * stone; a crafter may make the wooden one before the village has stone
 * ({@code VillagerCraftingRecipes}). Of several it keeps the best ({@link #bestFirst}) and spares the lesser.
 * Villagers never touches the inventory itself.</p>
 */
public enum VillagerWorkTool {
    /** Fells logs; any {@code minecraft:*_axe} counts. */
    AXE("minecraft:stone_axe", "_axe"),
    /** Tills trampled farmland; any {@code minecraft:*_hoe} counts. */
    HOE("minecraft:stone_hoe", "_hoe"),
    /** Digs stone; any {@code minecraft:*_pickaxe} counts. */
    PICKAXE("minecraft:stone_pickaxe", "_pickaxe"),
    /** Shears sheep; only {@code minecraft:shears} counts. */
    SHEARS("minecraft:shears", null);

    private final ItemKey preferred;
    private final String suffix;

    VillagerWorkTool(final String preferred, final String suffix) {
        this.preferred = new ItemKey(preferred);
        this.suffix = suffix;
    }

    /** @return the tool a resident asks for when it carries none */
    public ItemKey preferred() {
        return this.preferred;
    }

    /** @return every vanilla version of the tool, stone first, then copper, wood and the remaining tiers */
    public java.util.List<ItemKey> family() {
        if (this.suffix == null) {
            return java.util.List.of(this.preferred);
        }
        return java.util.stream.Stream.of("stone", "copper", "wooden", "iron", "golden", "diamond", "netherite")
            .map(tier -> new ItemKey("minecraft:" + tier + this.suffix))
            .toList();
    }

    /**
     * @return every vanilla version of the tool, best first, in the order of {@link VillagerGuardKit#SWORDS}: what a
     *     resident with more than one keeps, so that the lesser one is what it spares
     */
    public java.util.List<ItemKey> bestFirst() {
        if (this.suffix == null) {
            return java.util.List.of(this.preferred);
        }
        return java.util.stream.Stream.of("netherite", "diamond", "iron", "copper", "stone", "golden", "wooden")
            .map(tier -> new ItemKey("minecraft:" + tier + this.suffix))
            .toList();
    }

    /**
     * Reports whether a carried item serves as this tool.
     *
     * @param item carried item, possibly null
     * @return true for the tool's family of vanilla items
     */
    public boolean matches(final ItemKey item) {
        if (item == null) {
            return false;
        }
        return this.suffix == null
            ? this.preferred.equals(item)
            : item.value().startsWith("minecraft:") && item.value().endsWith(this.suffix);
    }
}
