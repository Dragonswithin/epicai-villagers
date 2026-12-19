package ai.epic.villagers.api;

import ai.epic.core.api.WorldPosition;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * What Villagers knows of one village now (since Villagers API 2.4), read through
 * {@link VillagerResidentService#village}: its extent, the places in it, and whether its alarm is
 * up. A consumer such as EpicAI-Minds uses it to scope what a resident of the village may know,
 * for example whether a place is "in town".
 *
 * <p>The extent is the area the village's guards defend: a cylinder around {@link #center()} at
 * least 48 blocks in radius and 24 blocks up and down, grown so every resident's bed lies 8 blocks
 * inside ({@link #contains}). The center is shared by every resident and comes from the latest
 * reconciliation, which runs every 40 ticks; features come from Villagers' own survey, refreshed
 * about once a minute per village, so a newly placed workstation may be missing for a while. Homesteads list
 * every recorded resident of the village, its body loaded or not.</p>
 *
 * @param villageKey the village's key, as {@link VillagerResidentProfile#villageKey()}
 * @param center the village center
 * @param radiusBlocks horizontal radius of the village's extent from the center
 * @param heightBlocks vertical reach of the extent above and below the center
 * @param alarmed whether the village's alarm is up now (a siege or raid it is hiding from)
 * @param places surveyed features first (bell, workstations, storage), then homesteads
 * @param gatherBuilding the middle of the building the village gathers in under an alarm, if one
 *     was chosen
 * @param capturedTick server tick of the reconciliation behind the center and extent
 * @param name the name a consumer stored for the village ({@link VillagerVillageService#setName},
 *     since 2.14), empty when none is set
 */
public record VillagerVillageSnapshot(
    String villageKey,
    WorldPosition center,
    double radiusBlocks,
    double heightBlocks,
    boolean alarmed,
    List<VillagerVillagePlace> places,
    Optional<WorldPosition> gatherBuilding,
    long capturedTick,
    Optional<String> name
) {
    /** Copies the places and validates the components. */
    public VillagerVillageSnapshot {
        Objects.requireNonNull(villageKey, "villageKey");
        Objects.requireNonNull(center, "center");
        if (!(radiusBlocks > 0.0D) || !(heightBlocks > 0.0D)) {
            throw new IllegalArgumentException("A village extent needs a positive radius and height.");
        }
        places = List.copyOf(Objects.requireNonNull(places, "places"));
        gatherBuilding = gatherBuilding == null ? Optional.empty() : gatherBuilding;
        name = name == null ? Optional.empty() : name;
    }

    /**
     * A snapshot of a village without a name, the form before 2.14.
     *
     * @param villageKey the village's key
     * @param center the village center
     * @param radiusBlocks horizontal radius of the extent
     * @param heightBlocks vertical reach of the extent
     * @param alarmed whether the alarm is up
     * @param places features, then homesteads
     * @param gatherBuilding the gather building's middle, if chosen
     * @param capturedTick server tick of the reconciliation
     */
    public VillagerVillageSnapshot(
        final String villageKey,
        final WorldPosition center,
        final double radiusBlocks,
        final double heightBlocks,
        final boolean alarmed,
        final List<VillagerVillagePlace> places,
        final Optional<WorldPosition> gatherBuilding,
        final long capturedTick
    ) {
        this(villageKey, center, radiusBlocks, heightBlocks, alarmed, places, gatherBuilding, capturedTick, Optional.empty());
    }

    /**
     * Reports whether a position lies in the village.
     *
     * @param position any position
     * @return true in the center's world, within the radius horizontally and the height vertically
     */
    public boolean contains(final WorldPosition position) {
        if (position == null || !position.worldId().equals(this.center.worldId())) {
            return false;
        }
        final double dx = position.x() - this.center.x();
        final double dz = position.z() - this.center.z();
        return dx * dx + dz * dz <= this.radiusBlocks * this.radiusBlocks
            && Math.abs(position.y() - this.center.y()) <= this.heightBlocks;
    }
}
