package ai.epic.villagers.api;

import java.util.Objects;
import java.util.UUID;

/**
 * Identity of one conversation hold.
 *
 * @param value random identity
 */
public record VillagerEngagementId(UUID value) {
    /** Validates the identity. */
    public VillagerEngagementId {
        Objects.requireNonNull(value, "value");
    }

    /** @return a fresh random identity */
    public static VillagerEngagementId random() {
        return new VillagerEngagementId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return this.value.toString();
    }
}
