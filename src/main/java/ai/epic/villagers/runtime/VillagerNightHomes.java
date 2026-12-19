package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.control.BedSnapshot;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.population.VillagerBedBlocks;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.function.Function;
import org.bukkit.World;

/**
 * Recognizes the original permanent bed behind a resident's nightly home choice. A missing or
 * obstructed bed triggers the existing guest policy. An unloaded or unreadable surface defers
 * the decision. Reads use loaded blocks and Core's actual two-half geometry on the server thread.
 */
final class VillagerNightHomes {
    /** Physical availability of the original recorded bed head for tonight. */
    enum Home { USABLE, NEEDS_GUEST, UNKNOWN }

    private VillagerNightHomes() {}

    static Home read(World world, VillageBedOwnerKey owner, Function<WorldPosition, ApiResult<BedSnapshot>> read) {
        int x = owner.bedX(), y = owner.bedY(), z = owner.bedZ();
        if (world == null || !owner.worldUuid().equals(world.getUID()) || !world.isChunkLoaded(x >> 4, z >> 4)) {
            return Home.UNKNOWN;
        }
        if (!VillagerBedBlocks.isBed(world.getBlockAt(x, y, z).getType()) || !world.getBlockAt(x, y + 1, z).isPassable()) {
            return Home.NEEDS_GUEST;
        }
        var bed = read.apply(VillagerWorldPositions.blockCenter(world, x, y, z));
        if (bed.value().isEmpty()) {
            return bed.code().equals("bed_incomplete") || bed.code().equals("bed_not_found") ? Home.NEEDS_GUEST : Home.UNKNOWN;
        }
        var nativeBed = bed.value().get();
        var head = nativeBed.head();
        return VillagerBedBlocks.isBedKey(nativeBed.blockKey()) && head.worldId().equals(owner.worldUuid())
            && (int) Math.floor(head.x()) == x && (int) Math.floor(head.y()) == y && (int) Math.floor(head.z()) == z
            ? Home.USABLE : Home.NEEDS_GUEST;
    }
}
