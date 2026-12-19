package ai.epic.villagers.api;

/**
 * What happened to a resident identity: its lifecycle, and since Villagers API 3.1 its hunger. More kinds may come in
 * a minor version, so a consumer's switch over this has a default.
 */
public enum VillagerResidentEventKind {
    /** A new character was recorded for a bed slot by population fill or adoption. */
    RECORDED,
    /** The resident's body died and a replacement is queued; the identity is now terminal. */
    DIED,
    /** A new character took over the bed slot; the predecessor identity is retired. */
    REPLACED,
    /** The roster row was removed without a successor. */
    REMOVED,
    /**
     * The resident starves with no food carried and has stopped its work to get some; it may still do food work
     * (since Villagers API 3.1).
     */
    STARVING,
    /**
     * The resident's food is down to the edge of starving: it does no work at all, food work included, and waits for
     * food at home (since Villagers API 3.1).
     */
    AT_THE_EDGE,
    /** A resident that was starving or at the edge has eaten and its food bar is above starving again (since 3.1). */
    FED
}
