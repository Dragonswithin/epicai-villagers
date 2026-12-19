package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.role.VillagerLivestockKind;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * One village animal as {@link VillagerHerdSurvey} last read it.
 *
 * <p>An animal someone has named or leashed is a pet: it counts toward its herd but is never
 * sheared or fed, so it reads neither breedable nor shearable.</p>
 *
 * @param entityId the animal's entity UUID, the target Core's entity interactions name
 * @param kind its livestock kind
 * @param breedable whether it is an adult, not a pet, and able to fall in love now
 * @param shearable whether it is a sheep, not a pet, ready to be sheared
 * @param wool the wool item a shearing drops, for a sheep
 * @param x last read X
 * @param y last read Y, its feet
 * @param z last read Z
 * @param wet whether it stood in water when read
 * @param milkable whether it is an adult unowned cow that may be milked
 * @param stockable whether it is an actual adult unnamed mount; leash and ownership require separate native reads
 */
public record VillagerAnimal(
    UUID entityId,
    VillagerLivestockKind kind,
    boolean breedable,
    boolean shearable,
    Optional<ItemKey> wool,
    double x,
    double y,
    double z,
    boolean wet,
    boolean milkable,
    boolean stockable
) {
    /** Validates the identity and normalizes the wool. */
    public VillagerAnimal {
        Objects.requireNonNull(entityId, "entityId");
        Objects.requireNonNull(kind, "kind");
        wool = wool == null ? Optional.empty() : wool;
    }

    /**
     * Whether a keeper may go to it: dry, and within the twelve-block band of its village's height (Minds, as director,
     * 2026-11-15: no walking owner leaves the band; animals wander downhill to water).
     *
     * @param villageY the village centre's height, the mean height of its beds
     * @return whether it stands on dry ground within {@link ai.epic.villagers.farm.VillagerFarmSites#MAX_CLIMB} of it
     */
    public boolean withinBand(final double villageY) {
        return !this.wet && Math.abs(this.y - villageY) <= ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB;
    }

    /**
     * Squared horizontal distance to a point.
     *
     * @param pointX point X
     * @param pointZ point Z
     * @return squared distance in blocks
     */
    public double horizontalDistanceSquared(final double pointX, final double pointZ) {
        final double dx = this.x - pointX;
        final double dz = this.z - pointZ;
        return dx * dx + dz * dz;
    }
}
