package ai.epic.villagers.api;

import java.util.Objects;
import java.util.UUID;

/**
 * Identity of one encounter between two residents (since Villagers API 2.9), as
 * {@link VillagerEncounterService} reports it.
 *
 * @param value random identity
 */
public record VillagerEncounterId(UUID value) {
    /** Validates the identity. */
    public VillagerEncounterId {
        Objects.requireNonNull(value, "value");
    }

    /** @return a fresh random identity */
    public static VillagerEncounterId random() {
        return new VillagerEncounterId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return this.value.toString();
    }
}
