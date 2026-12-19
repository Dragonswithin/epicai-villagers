package ai.epic.villagers.api;

import ai.epic.core.api.WorldPosition;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * One place in a village that Villagers knows of (since Villagers API 2.4), part of a
 * {@link VillagerVillageSnapshot}: a surveyed feature (the bell, a workstation, a chest or barrel)
 * or a resident's homestead.
 *
 * @param kind what the place is
 * @param position the feature block, or the bed of a homestead
 * @param label short plain English label for a language model, such as {@code "the village bell"},
 *     {@code "a smithing table"} or {@code "Ada's home"}, 1..64 characters
 * @param ownerIdentityId for a {@link VillagerVillageFeatureKind#HOMESTEAD}, the character whose
 *     home it is; empty for every other kind
 */
public record VillagerVillagePlace(
    VillagerVillageFeatureKind kind,
    WorldPosition position,
    String label,
    Optional<UUID> ownerIdentityId
) {
    /** Validates the components and the owner rule. */
    public VillagerVillagePlace {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(position, "position");
        if (label == null || label.isBlank() || label.length() > 64) {
            throw new IllegalArgumentException("A place label must be 1-64 characters.");
        }
        ownerIdentityId = ownerIdentityId == null ? Optional.empty() : ownerIdentityId;
        if ((kind == VillagerVillageFeatureKind.HOMESTEAD) != ownerIdentityId.isPresent()) {
            throw new IllegalArgumentException("Exactly a homestead names its owner.");
        }
    }
}
