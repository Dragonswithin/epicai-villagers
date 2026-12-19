package ai.epic.villagers.runtime;

import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.util.Objects;
import java.util.UUID;

/**
 * One observed feature block, before its stand point is resolved.
 *
 * <p>Sightings come today from Villagers' own bounded Paper reads
 * ({@link VillagerVillageFeatureSurvey}); when Core's perception service lands they can also be
 * built from its visible block facts without changing the catalog.</p>
 *
 * @param kind feature kind
 * @param worldId world holding the block
 * @param x block X
 * @param y block Y
 * @param z block Z
 */
public record VillagerFeatureSighting(
    VillagerVillageFeatureKind kind,
    UUID worldId,
    int x,
    int y,
    int z
) {
    /** Validates the identity fields. */
    public VillagerFeatureSighting {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(worldId, "worldId");
    }

    /** @return stable catalog key {@code KIND:world:x:y:z} */
    public String key() {
        return this.kind.name() + ":" + this.worldId + ":" + this.x + ":" + this.y + ":" + this.z;
    }
}
