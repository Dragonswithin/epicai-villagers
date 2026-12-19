package ai.epic.villagers.api;

import java.util.Objects;
import java.util.UUID;

/**
 * Where a {@link VillagerRequestAction.GoTo} sends a resident (since Villagers API 2.3). A place
 * is always something Villagers resolves itself, never free coordinates; the places valid for a
 * resident now are listed, with plain labels, by {@link VillagerRequestService#offer}.
 */
public sealed interface VillagerRequestPlace {
    /**
     * The feature of one kind in the resident's own village nearest the resident, from Villagers'
     * feature survey: the meeting bell, a workstation, or a chest or barrel. {@code HOMESTEAD} is
     * not a place; name the resident ({@link Resident}) or the resident's own bed ({@link Home}).
     *
     * @param kind {@code MEETING_WELL}, {@code WORKSTATION} or {@code STORAGE}
     */
    record Feature(VillagerVillageFeatureKind kind) implements VillagerRequestPlace {
        /** Validates the kind. */
        public Feature {
            Objects.requireNonNull(kind, "kind");
            if (kind == VillagerVillageFeatureKind.HOMESTEAD) {
                throw new IllegalArgumentException("A homestead is named by its resident, not as a feature.");
            }
        }
    }

    /** The doorstep of the resident's own bed. */
    record Home() implements VillagerRequestPlace {
    }

    /**
     * Where another resident stands now, taken once when the walk starts.
     *
     * @param identityId the other resident's character identity
     */
    record Resident(UUID identityId) implements VillagerRequestPlace {
        /** Validates the identity. */
        public Resident {
            Objects.requireNonNull(identityId, "identityId");
        }
    }
}
