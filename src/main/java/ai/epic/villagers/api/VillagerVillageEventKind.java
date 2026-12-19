package ai.epic.villagers.api;

/**
 * What happened to a village (since Villagers API 2.4), carried by a {@link VillagerVillageEvent}.
 * A homestead arriving or going is a resident event instead: {@code RECORDED} when a new bed gets
 * its first resident, {@code REMOVED} when a bed's row goes without a successor.
 */
public enum VillagerVillageEventKind {
    /**
     * The village's alarm rose: three or more threats its residents see are inside it, as in a siege,
     * or a vanilla raid is under way in it. Its residents shelter and its guards take their posts.
     */
    ALARM_RAISED,
    /**
     * The village's alarm ended: the threats have been gone for a while, the raid is over, Villagers
     * stopped or parked its residents, or no resident of the village is observed any more.
     */
    ALARM_ENDED,
    /**
     * Villagers' survey found a feature it had not seen in the village before: a bell, a
     * workstation, or a chest or barrel ({@link VillagerVillageEvent#place()}).
     */
    FEATURE_ADDED,
    /**
     * A feature the survey had seen is gone: its block is loaded and no longer that feature
     * ({@link VillagerVillageEvent#place()} as it was last seen).
     */
    FEATURE_LOST,
    /**
     * A consumer set, replaced or cleared the village's name (since 2.14,
     * {@link VillagerVillageService#setName}); {@link VillagerVillageEvent#name()} is the name now
     * stored, empty after a clear.
     */
    NAMED,
    /**
     * A travelling trader from another village arrived in this village (since 2.15);
     * {@link VillagerVillageEvent#visit()} is its trip.
     */
    VISITOR_ARRIVED,
    /**
     * A travelling trader left this village for home, or its visit ended here another way (since
     * 2.15); {@link VillagerVillageEvent#visit()} is its trip as it then stood.
     */
    VISITOR_LEFT,
    /**
     * A resident of the village killed a hostile mob (since 3.10), a guard at its post or anyone sent to fight;
     * {@link VillagerVillageEvent#kill()} says who, what and where.
     */
    HOSTILE_KILLED
}
