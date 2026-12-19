package ai.epic.villagers.api;

/** Receives encounter events on the server thread (since Villagers API 2.9). */
@FunctionalInterface
public interface VillagerEncounterListener {
    /**
     * Called synchronously from inside the Villagers pass that started, extended or ended an
     * encounter; return quickly and do not call Villagers mutation paths from here.
     *
     * @param event what happened
     */
    void onEncounterEvent(VillagerEncounterEvent event);
}
