package ai.epic.villagers.population;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.perception.HostileSighting;
import ai.epic.core.api.perception.HostilesNearby;
import java.util.Optional;

/**
 * Decides which hostile mobs near a replacement bed hold its dawn replacement back.
 *
 * <p>{@code VillagerReplacementCoordinator} defers a death replacement while a mob could kill the new
 * body as it appears (live 2026-11-12 on the test server: a zombie standing in a house killed a replacement six
 * seconds after it appeared). Core's {@code PerceptionService.hostilesNear} lists every hostile whose
 * feet lie within the read radius, including mobs sealed in caves under the village. On the test server on
 * 2026-11-28 a creeper 12 blocks under one Stonefield bed and a motionless skeleton 14 blocks under
 * another had held both replacements for days.</p>
 *
 * <p>The read is centred on the eye of a body standing at the bed ({@link #readCenter}), so Core's
 * {@link HostileSighting#seesCenter} (API 3.50) says whether the mob's own sight reaches that body.
 * A mob holds the bed when it sees that point, or when it stands within
 * {@link #WALKING_BAND_BLOCKS} vertically and {@link #WALKING_REACH_BLOCKS} horizontally of the bed's
 * feet: close enough to walk in through a door it cannot yet see through. A mob in a cave far below
 * with no sight of the bed does not hold it. The rule reads only the sightings it is given and
 * changes nothing. A partial read can still name a holding mob, but its silence proves nothing;
 * the caller keeps that coverage rule.</p>
 */
final class VillagerBedsideThreats {
    /** Eye height of a standing player-sized body above its feet, in blocks. */
    static final double EYE_HEIGHT_BLOCKS = 1.62D;
    /** Vertical distance from the bed's feet within which an unseeing mob still holds it, in blocks. */
    static final double WALKING_BAND_BLOCKS = 3.0D;
    /** Horizontal distance from the bed's feet within which an unseeing mob still holds it, in blocks. */
    static final double WALKING_REACH_BLOCKS = 8.0D;
    /** Sightings asked of Core per read, enough to find a holding mob among those that do not hold. */
    static final int READ_LIMIT = 16;

    private VillagerBedsideThreats() {
    }

    /**
     * The point Core's read is centred on: the eye of a body standing at the bed.
     *
     * @param bedFeet the bed's standing position, at its feet
     * @return the same column, raised by {@link #EYE_HEIGHT_BLOCKS}
     */
    static WorldPosition readCenter(final WorldPosition bedFeet) {
        return new WorldPosition(bedFeet.worldId(), bedFeet.worldKey(), bedFeet.x(), bedFeet.y() + EYE_HEIGHT_BLOCKS,
            bedFeet.z(), bedFeet.yaw(), bedFeet.pitch());
    }

    /**
     * The first sighting that holds the bed.
     *
     * @param bedFeet the bed's standing position, at its feet
     * @param nearby Core's read around {@link #readCenter}
     * @return the holding mob, or empty when every listed mob is sealed off from the bed
     */
    static Optional<HostileSighting> holding(final WorldPosition bedFeet, final HostilesNearby nearby) {
        return nearby.hostiles().stream().filter(sighting -> holds(bedFeet, sighting)).findFirst();
    }

    private static boolean holds(final WorldPosition bedFeet, final HostileSighting sighting) {
        if (sighting.seesCenter()) {
            return true;
        }
        final WorldPosition at = sighting.position();
        final double dx = at.x() - bedFeet.x();
        final double dz = at.z() - bedFeet.z();
        return Math.abs(at.y() - bedFeet.y()) <= WALKING_BAND_BLOCKS
            && dx * dx + dz * dz <= WALKING_REACH_BLOCKS * WALKING_REACH_BLOCKS;
    }
}
