package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.role.VillagerRecipeBook;
import java.util.Set;
import java.util.function.ToIntFunction;
import java.util.stream.Stream;

/**
 * Says whether a village wants iron, the condition on which its quarry digs an iron branch ({@link VillagerIronBranch})
 * and its miner goes to a mountain tunnel ({@link VillagerMountainIron}; "Miners seek ore": "when the
 * village wants iron"): the village's chests hold no raw iron, iron ingot or iron ore, and some resident wishes for
 * either iron itself as a {@code NEED} (a smelter's input for an iron ingot order, a crafter's ingots for a bucket) or
 * goods the crafter makes from iron ingots ({@link VillagerRecipeBook}) as a {@code NEED} or a {@code WANT}: a weaver's
 * shears, a farmer's bucket, a guard's shield. A wish counts for goods only when every item it accepts is made from
 * iron, so a pickaxe wish that a stone one answers does not. A {@code WANT} for iron itself, such as a trade wish,
 * digs nothing.
 *
 * <p>Live 2026-12-01 on the test server: Wallbrook's mountain site was found, but its only iron need was the crafter's ingots for
 * a guard's shield, held for three seconds before that order was set aside, and no trip set out in 45 minutes; the
 * weaver's shears and the guard's shield were the wishes that lasted. The host feeds it the village's residents'
 * wishlists and its chest counts ({@link VillagerStorehouseStock#held}). Pure and Bukkit-free.</p>
 */
final class VillagerIronWant {
    /** The items that answer a need for iron, any one of which in the chests means the need is not the quarry's. */
    static final Set<ItemKey> IRON = Set.of(new ItemKey("minecraft:raw_iron"), new ItemKey("minecraft:iron_ingot"),
        new ItemKey("minecraft:iron_ore"), new ItemKey("minecraft:deepslate_iron_ore"));

    private VillagerIronWant() {
    }

    /**
     * Whether a village wants iron its chests do not hold.
     *
     * @param wishes the wishes of the village's residents
     * @param held how many of an item the village's chests hold
     * @return true when the chests hold no iron and a resident needs iron, or needs or wants goods made from it
     */
    static boolean wanted(final Stream<VillagerWish> wishes, final ToIntFunction<ItemKey> held) {
        return IRON.stream().allMatch(item -> held.applyAsInt(item) <= 0)
            && wishes.anyMatch(wish -> wish.kind() == VillagerWishKind.NEED && wish.accepted().stream().anyMatch(IRON::contains)
                || wish.accepted().stream().allMatch(VillagerRecipeBook::madeFromIron));
    }
}
