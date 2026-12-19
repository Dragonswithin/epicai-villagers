package ai.epic.villagers.api;

/** What a wished item is for (since Villagers API 2.1). */
public enum VillagerWishPurpose {
    /** A guard's melee or ranged weapon, or a shield. */
    WEAPON,
    /** Ammunition for a ranged weapon. */
    AMMUNITION,
    /** Worn armour. */
    ARMOR,
    /** A working resident's tool: an axe, a hoe, a pickaxe or shears. */
    TOOL,
    /** A light to carry, such as a night guard's torch (since Villagers API 2.2). */
    LIGHT,
    /** Something to eat. */
    FOOD,
    /** Blocks or items the village needs for building or repair, such as ladders or planks. */
    BUILDING
}
