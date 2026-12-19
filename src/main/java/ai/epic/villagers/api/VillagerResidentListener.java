package ai.epic.villagers.api;

/** Receives resident lifecycle events on the server thread. */
@FunctionalInterface
public interface VillagerResidentListener {
    /**
     * Handles one event.
     *
     * @param event the lifecycle event
     */
    void onResidentEvent(VillagerResidentEvent event);
}
