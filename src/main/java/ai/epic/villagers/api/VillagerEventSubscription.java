package ai.epic.villagers.api;

import java.util.UUID;

/** One listener registration; closing it is idempotent and may happen from any thread. */
public interface VillagerEventSubscription extends AutoCloseable {
    /** @return subscription identity */
    UUID id();

    /** Stops delivery to the listener. */
    @Override
    void close();
}
