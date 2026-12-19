package ai.epic.villagers.api;

import java.util.Objects;
import java.util.UUID;

/** A confirmed durable resident-event journal position; keep source and sequence together. */
public record VillagerEventCursor(UUID sourceId,long sequence) {
    /** Validates a stable source and a nonnegative committed position. */
    public VillagerEventCursor { Objects.requireNonNull(sourceId,"sourceId");if(sequence<0){throw new IllegalArgumentException("Negative resident cursor.");} }
}
