package ai.epic.villagers.population;

import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.Objects;
import java.util.UUID;

/**
 * Durable fail-closed intent to fill one eligible village bed with a new character.
 *
 * @param identityId Villagers character identity
 * @param owner bed-slot owner key the character will hold
 * @param scheduleKind named rhythm
 * @param identityName primary display name
 * @param createdAtMillis wall-clock creation time
 */
record VillagerPopulationProvision(
    UUID identityId,
    VillageBedOwnerKey owner,
    VillagerScheduleKind scheduleKind,
    String identityName,
    long createdAtMillis
) {
    /** Validates the identity fields. */
    VillagerPopulationProvision {
        Objects.requireNonNull(identityId, "identityId");
        Objects.requireNonNull(owner, "owner");
        scheduleKind = scheduleKind == null
            ? VillagerScheduleKind.STANDARD
            : scheduleKind;
        identityName = identityName == null ? "" : identityName.trim();
        if (identityName.isBlank()) {
            throw new IllegalArgumentException("A population identity name is required.");
        }
        if (createdAtMillis < 0L) {
            throw new IllegalArgumentException("Population creation time must be non-negative.");
        }
    }

    /** @return the bed-slot reservation key */
    String bedSlotKey() {
        return this.owner.bedSlotKey();
    }

    /** @return the resident this intent becomes once Core reports the actor live */
    VillagerResident resident() {
        return new VillagerResident(
            this.owner,
            this.identityId,
            this.identityName,
            this.scheduleKind,
            this.createdAtMillis
        );
    }
}
