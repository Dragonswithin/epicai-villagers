package ai.epic.villagers.api;

/**
 * What a consumer may ask a resident to do through {@link VillagerRequestService} (since Villagers
 * API 2.3). Each kind has one {@link VillagerRequestAction} record carrying its arguments; the
 * operator enables kinds in Villagers' {@code requests.enabled-kinds}, and a disabled kind is
 * refused {@code kind_disabled}. {@link #TAKE}, {@link #FIGHT} and {@link #DEFEND} are disabled in
 * the bundled configuration. More kinds may come in a minor version, so a consumer's switch over this has a
 * default.
 */
public enum VillagerRequestKind {
    /** Follow the requesting player until the request ends. */
    FOLLOW,
    /** Stop where it stands and face the requesting player until the request ends. */
    STAY,
    /** Walk to the requesting player once. */
    COME_HERE,
    /** Walk once to a place Villagers resolves ({@link VillagerRequestPlace}). */
    GO_TO,
    /** Walk to the requesting player and hand it items. */
    GIVE,
    /** Walk to the requesting player and take items it consented to give. */
    TAKE,
    /** Walk to the requesting player and swap items both ways in one exchange. */
    TRADE,
    /** Fight one hostile mob the resident sees. */
    FIGHT,
    /** Follow the requesting player and fight hostile mobs that come near it. */
    DEFEND,
    /**
     * Lead the requesting player to a place Villagers resolves ({@link VillagerRequestPlace}): walk there, stopping
     * while the player falls behind and going on once it catches up, then wait there for it (since Villagers API 3.2).
     */
    LEAD,
    /**
     * Sell the requesting player goods its village's storage chests can spare, at the price Villagers sets: fetch them
     * from the chests, then walk to the player and swap them for what the player agreed to give (since Villagers API
     * 3.4).
     */
    SELL_FROM_STORE,
    /**
     * Have a crafter make the requesting player an item, from materials the player hands over first and the rest from
     * its own pockets and its village's store, and sell it to the player when made, at the price Villagers sets (since
     * Villagers API 3.5).
     */
    CRAFT_TO_ORDER,
    /**
     * Be hired by the requesting player for a time, paid at the start, to follow it and guard it or carry for it (since
     * Villagers API 3.6).
     */
    HIRE,
    /**
     * Plant a sapling or seed for the requesting player, its own or one its village's store sells it, on the block the
     * player looks at (since Villagers API 3.7).
     */
    PLANT,
    /**
     * Place blocks the requesting player hands over, its own, where the player looked when it was quoted: a few of one
     * kind in a short line, or one light (since Villagers API 3.9).
     */
    PLACE
}
