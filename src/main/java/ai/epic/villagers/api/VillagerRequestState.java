package ai.epic.villagers.api;

/**
 * Lifecycle of one resident request (since Villagers API 2.3). {@link #ACCEPTED} and
 * {@link #RUNNING} are live; every other state is terminal and carries the outcome code that
 * says why.
 */
public enum VillagerRequestState {
    /** Villagers accepted the request and has not yet started Core work for it. */
    ACCEPTED,
    /** Core work for the request is under way, or the resident is standing as asked. */
    RUNNING,
    /** The request did what it asked: arrived, exchanged, or its fight ended. */
    COMPLETED,
    /** The request could not be carried out; the outcome code says why. */
    FAILED,
    /** The holder cancelled it, or its own next request superseded it. */
    CANCELLED,
    /** It reached its {@code maxTicks}; the normal end of a follow, stay or defend. */
    EXPIRED;

    /** @return whether the request has ended */
    public boolean terminal() {
        return this != ACCEPTED && this != RUNNING;
    }
}
