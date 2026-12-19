package ai.epic.villagers.api;

import java.util.Objects;
import java.util.UUID;

/**
 * Identity of one trader's trip to another village (since Villagers API 2.15), as
 * {@link VillagerVisit} carries it.
 *
 * @param value random identity
 */
public record VillagerVisitId(UUID value) {
    /** Validates the identity. */
    public VillagerVisitId {
        Objects.requireNonNull(value, "value");
    }

    /** @return a fresh random identity */
    public static VillagerVisitId random() {
        return new VillagerVisitId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return this.value.toString();
    }
}
