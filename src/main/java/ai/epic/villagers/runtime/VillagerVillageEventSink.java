package ai.epic.villagers.runtime;

import ai.epic.villagers.api.VillagerVillagePlace;

/**
 * Where the runtime host sends what becomes the public village events (Villagers API 2.4): each
 * alarm rising or ending, from {@link VillagerVillageAlert}, and each surveyed feature added or lost,
 * from {@link VillagerFeatureChanges}, each travelling trader arriving in or leaving a village,
 * from {@link VillagerTravellingTraders}, and each hostile mob a resident killed, from {@link VillagerResidentKills}. The plugin points it at {@code VillagerResidentEventPublisher},
 * which numbers, retains and delivers the events. Called on the server thread from inside a host
 * pass; an implementation must return quickly.
 */
public interface VillagerVillageEventSink {
    /**
     * A village's alarm rose or ended.
     *
     * @param villageKey the village
     * @param raised true when the alarm rose
     * @param raid whether a vanilla raid raised it; false for an end
     */
    void alarm(String villageKey, boolean raised, boolean raid);

    /**
     * Villagers' survey found a feature new to the village, or one it had seen is gone.
     *
     * @param villageKey the village
     * @param place the feature as first seen, labeled
     * @param added true when found, false when gone
     */
    void feature(String villageKey, VillagerVillagePlace place, boolean added);

    /**
     * A travelling trader from another village arrived in a village, or left it (Villagers API 2.15).
     *
     * @param villageKey the host village
     * @param visit the trader's trip as it stands
     * @param arrived true when it arrived, false when it left
     */
    default void visitor(final String villageKey, final ai.epic.villagers.api.VillagerVisit visit, final boolean arrived) {
    }

    /**
     * A resident of a village killed a hostile mob (Villagers API 3.10, {@link VillagerResidentKills}).
     *
     * @param villageKey the resident's village
     * @param kill who killed what and where
     */
    default void kill(final String villageKey, final ai.epic.villagers.api.VillagerKill kill) {
    }
}
