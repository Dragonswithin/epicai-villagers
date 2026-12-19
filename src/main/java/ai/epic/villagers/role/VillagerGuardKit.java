package ai.epic.villagers.role;

import ai.epic.core.api.inventory.ItemKey;
import java.util.List;

/**
 * What a village guard fights and builds with. Villagers supplies none of it (
 * residents, guards included, start with nothing); a guard uses what it carries and wishes for
 * the rest ({@link VillagerNeedsPolicy}).
 *
 * <p>A guard fights with a sword and shield up close and takes a carried crossbow or bow into its
 * main hand at range, as a player swaps from the hotbar ({@code VillagerConductPolicy.weaponChoice}
 * lists {@link #CARRIED_WEAPONS} so Core picks the best one carried). On duty at night a guard
 * holds one of its {@link #LIGHTS} in its off hand, otherwise a carried shield, and it wears the
 * best armour it carries ({@code VillagerGuardGear}). A guard building
 * its village's ladder column places {@link #LADDER}s.</p>
 */
public final class VillagerGuardKit {
    /** Swords a guard may fight with, best first. */
    public static final List<ItemKey> SWORDS = keys(
        "minecraft:netherite_sword", "minecraft:diamond_sword", "minecraft:iron_sword",
        "minecraft:copper_sword", "minecraft:stone_sword", "minecraft:golden_sword", "minecraft:wooden_sword"
    );
    /** Ranged weapons a guard may shoot with, best first. */
    public static final List<ItemKey> RANGED_WEAPONS = keys("minecraft:crossbow", "minecraft:bow");
    /** Every weapon a guard may take in hand, swords first, best first. */
    public static final List<ItemKey> CARRIED_WEAPONS = concat(SWORDS, RANGED_WEAPONS);
    /** Lights a guard holds in its off hand at night, the one a village makes first. Core lights each (API 2.96). */
    public static final List<ItemKey> LIGHTS = keys(
        "minecraft:torch", "minecraft:lantern", "minecraft:soul_torch", "minecraft:soul_lantern"
    );
    /** The ladder a guard places up its village's gather building. */
    public static final String LADDER = "minecraft:ladder";

    private VillagerGuardKit() {
    }

    /**
     * Whether a guard is fit to stand night watch: it carries a sword and wears or carries at least
     * one piece of armour (a guard without both sleeps at home at night like a
     * civilian, since a village starts unarmed and must still live through its first zombie night).
     *
     * @param carried a guard's item counts, worn and held items included
     * @return true when it has a sword and some armour
     */
    public static boolean nightReady(final java.util.Map<ItemKey, Integer> carried) {
        return SWORDS.stream().anyMatch(sword -> carried.getOrDefault(sword, 0) > 0)
            && carried.entrySet().stream().anyMatch(entry -> entry.getValue() > 0
                && java.util.List.of("_helmet", "_chestplate", "_leggings", "_boots").stream()
                    .anyMatch(piece -> entry.getKey().value().endsWith(piece)));
    }

    /**
     * @param carried what a resident carries, Core's aggregate counts
     * @return whether it carries any of {@link #CARRIED_WEAPONS}
     */
    public static boolean armed(final java.util.Map<ItemKey, Integer> carried) {
        return CARRIED_WEAPONS.stream().anyMatch(weapon -> carried.getOrDefault(weapon, 0) > 0);
    }

    static List<ItemKey> keys(final String... keys) {
        return java.util.Arrays.stream(keys).map(ItemKey::new).toList();
    }

    static List<ItemKey> concat(final List<ItemKey> first, final List<ItemKey> second) {
        final List<ItemKey> both = new java.util.ArrayList<>(first);
        both.addAll(second);
        return List.copyOf(both);
    }
}
