package ai.epic.villagers.api;

import java.util.Objects;
import java.util.UUID;

/**
 * Identity of one deal between two residents (since Villagers API 2.13), as {@link VillagerDeal}
 * carries it.
 *
 * @param value random identity
 */
public record VillagerDealId(UUID value) {
    /** Validates the identity. */
    public VillagerDealId {
        Objects.requireNonNull(value, "value");
    }

    /** @return a fresh random identity */
    public static VillagerDealId random() {
        return new VillagerDealId(UUID.randomUUID());
    }

    @Override
    public String toString() {
        return this.value.toString();
    }
}
