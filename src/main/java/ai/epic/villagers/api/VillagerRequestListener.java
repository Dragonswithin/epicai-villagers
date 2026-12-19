package ai.epic.villagers.api;

/**
 * Receives each resident request's end on the server thread (since Villagers API 2.3), once per
 * request, with its terminal {@link VillagerRequestStatus}. Called from inside the Villagers pass
 * or service call that ended the request: return quickly and do not submit or cancel requests
 * from the callback; an exception is logged and other listeners still run.
 */
@FunctionalInterface
public interface VillagerRequestListener {
    /**
     * Handles one ended request.
     *
     * @param status the terminal status
     */
    void onRequestEnded(VillagerRequestStatus status);
}
