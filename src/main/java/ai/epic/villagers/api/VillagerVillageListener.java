package ai.epic.villagers.api;

/** Receives the confirmed historical village event on a later server tick after its journal write. */
@FunctionalInterface
public interface VillagerVillageListener {
    /**
     * Handles one event.
     *
     * @param event the village event
     */
    void onVillageEvent(VillagerVillageEvent event);
}
