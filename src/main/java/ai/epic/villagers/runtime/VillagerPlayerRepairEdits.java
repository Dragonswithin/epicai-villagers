package ai.epic.villagers.runtime;

import java.util.Collection;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Door;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerInteractEvent;

/**
 * Gives a player's accepted build, dig, bucket or road-tool use precedence over village repairs.
 * Paper delivers these events on the server thread. The listener forwards individual world/block
 * coordinates inside an observed village or an existing repair footprint. {@link VillagerConstruction}
 * owns withdrawal of queued work and the durable edit record. A road tool reserves the surface on
 * an allowed use because the interaction precedes the native soil change.
 */
final class VillagerPlayerRepairEdits implements Listener {
    /** Tests previously known repair locations even while their village has no loaded residents. */
    @FunctionalInterface
    interface Interest {
        boolean contains(UUID world, int x, int y, int z);
    }

    /** Withdraws repair authority for one edited cell on the server thread. */
    @FunctionalInterface
    interface Edit {
        void record(UUID world, int x, int y, int z);
    }

    private final Supplier<Collection<VillagerResidentCapture.Village>> villages;
    private final Interest known;
    private final Edit edits;

    VillagerPlayerRepairEdits(Supplier<Collection<VillagerResidentCapture.Village>> villages,
                              Interest known, Edit edits) {
        this.villages = Objects.requireNonNull(villages);
        this.known = Objects.requireNonNull(known);
        this.edits = Objects.requireNonNull(edits);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        UUID world = block.getWorld().getUID();
        record(world, block.getX(), block.getY(), block.getZ());
        // Breaking either half also removes its matching counterpart through native physics.
        String kind = block.getType().name();
        if (!kind.endsWith("_DOOR") && !kind.endsWith("_BED")) return;
        var data = block.getBlockData();
        if (data instanceof Door door) {
            int dy = door.getHalf() == Bisected.Half.TOP ? -1 : 1;
            record(world, block.getX(), block.getY() + dy, block.getZ());
        } else if (data instanceof Bed bed) {
            BlockFace direction = bed.getPart() == Bed.Part.FOOT ? bed.getFacing() : bed.getFacing().getOppositeFace();
            record(world, block.getX() + direction.getModX(), block.getY(), block.getZ() + direction.getModZ());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (!event.canBuild()) return;
        if (event instanceof BlockMultiPlaceEvent multi) {
            for (var state : multi.getReplacedBlockStates()) {
                record(state.getWorld().getUID(), state.getX(), state.getY(), state.getZ());
            }
        } else {
            record(event.getBlockPlaced());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEmptyBucket(PlayerBucketEmptyEvent event) {
        record(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFillBucket(PlayerBucketFillEvent event) {
        record(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRoadTool(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.useItemInHand() == Event.Result.DENY
                || event.getBlockFace() == BlockFace.DOWN || event.getClickedBlock() == null) return;
        Material surface = event.getClickedBlock().getType();
        String tool = event.getMaterial().name();
        boolean editsSoil = switch (surface) {
            case GRASS_BLOCK, DIRT, COARSE_DIRT, ROOTED_DIRT -> tool.endsWith("_SHOVEL") || tool.endsWith("_HOE");
            case PODZOL, MYCELIUM -> tool.endsWith("_SHOVEL");
            case DIRT_PATH -> tool.endsWith("_HOE");
            default -> false;
        };
        if (editsSoil) record(event.getClickedBlock());
    }

    private void record(Block block) {
        record(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
    }

    private void record(UUID world, int x, int y, int z) {
        for (var village : villages.get()) {
            if (village.world().getUID().equals(world) && village.defendedArea().contains(x + 0.5, y, z + 0.5)) {
                edits.record(world, x, y, z);
                return;
            }
        }
        if (known.contains(world, x, y, z)) edits.record(world, x, y, z);
    }
}
