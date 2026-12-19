package ai.epic.villagers.api;

import java.util.Objects;
import java.util.UUID;

/**
 * Identity of one resident request (since Villagers API 2.3), chosen by Villagers when it accepts
 * the request.
 *
 * @param value random identity
 */
public record VillagerRequestId(UUID value) {
    /** Validates the identity. */
    public VillagerRequestId {
        Objects.requireNonNull(value, "value");
    }

    /** @return a fresh random identity */
    public static VillagerRequestId random() {
        return new VillagerRequestId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return this.value.toString();
    }
}
