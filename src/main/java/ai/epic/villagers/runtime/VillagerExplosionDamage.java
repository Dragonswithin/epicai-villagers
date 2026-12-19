package ai.epic.villagers.runtime;

import ai.epic.villagers.plan.VillagerGroundBlocks;
import ai.epic.villagers.plan.VillagerGroundDamageStore;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.bukkit.ExplosionResult;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.TileState;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.Enderman;
import org.bukkit.entity.Zombie;
import org.bukkit.block.data.type.Bed;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.EntityBreakDoorEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;

/**
 * Observes the exact blocks lost to any destructive explosion or an Enderman pickup, and a door a zombie breaks
 * down. On the Paper server thread, MONITOR sees the uncancelled event's block list or original pickup or door block
 * before removal. An entity's blast is a creeper's or, for TNT, a fireball, a wither or any other, of cause
 * {@code EXPLOSION}, as is a bed or respawn anchor exploding ("Normal block breaking and placing from
 * players would not be allowed to change but if someone just blows up a village then they can rebuild it"). A
 * non-destructive blast (a wind charge), a door another mob breaks and Enderman placement grant no repair.
 * No world state is changed here. {@link VillagerGroundDamage} separately applies its ground
 * material, plan and protection rules. The plan owner receives each affected defended village's
 * exact pre-event cells once, including doors and paths. {@link VillagerRuntimeHost} owns registration.
 *
 * <p>"All the village built": "also record zombie-broken doors, built wall pieces, pen fences and
 * plot frames. Chests and beds stay out: their contents and owners cannot be put back." A zombie's
 * {@link EntityBreakDoorEvent} names one half of the door; that half goes to the plan owner of each village whose
 * defended area holds it, which claims both halves of a door it records. Every block of a blast or pickup, whether
 * or not it lies in the defended area (a wall, a pen and a farm plot may stand outside it), also goes once for each
 * observed village of that world to the owners of what its residents built, each of which knows its own cells.
 * Chests and every other block with a block entity but a bed are skipped as before. A bed is recorded with both its
 * halves, the other half taken with the one blown up, unoccupied, as the plan recorded it ("Village
 * rebuilds the bed": live on the test server a creeper blew up Wallbrook's miner in her bed and the bed, and her replacement
 * waited on it for hours).</p>
 */
public final class VillagerExplosionDamage implements Listener {
    private final VillagerGroundDamage damage;
    private final Supplier<Collection<VillagerResidentCapture.Village>> villages;
    private final Predicate<Block> groundMaterial;
    private final BiConsumer<String, List<VillagerVillagePlans.Missing>> planDamage;
    private final BiConsumer<String, VillagerVillagePlans.Missing> doorDamage;
    private final BiConsumer<VillagerResidentCapture.Village, List<VillagerVillagePlans.Missing>> builtDamage;

    /**
     * Creates the listener.
     *
     * @param damage the record of what was emptied
     * @param villages the villages now observed
     */
    public VillagerExplosionDamage(
        final VillagerGroundDamage damage, final Supplier<Collection<VillagerResidentCapture.Village>> villages
    ) {
        this(damage, villages, (key, blocks) -> { });
    }

    /**
     * @param damage ground damage journal
     * @param villages currently observed defended villages
     * @param planDamage receives original coordinates and state once per affected village
     */
    public VillagerExplosionDamage(
        final VillagerGroundDamage damage, final Supplier<Collection<VillagerResidentCapture.Village>> villages,
        final BiConsumer<String, List<VillagerVillagePlans.Missing>> planDamage
    ) {
        this(damage, villages, planDamage, VillagerExplosionDamage::groundMaterial);
    }

    /**
     * @param damage ground damage journal
     * @param villages currently observed defended villages
     * @param planDamage receives original coordinates and state once per affected village
     * @param doorDamage receives, for each village whose defended area holds it, the door half a zombie broke
     * @param builtDamage receives every original block of a blast or pickup once per observed village of its world
     */
    public VillagerExplosionDamage(
        final VillagerGroundDamage damage, final Supplier<Collection<VillagerResidentCapture.Village>> villages,
        final BiConsumer<String, List<VillagerVillagePlans.Missing>> planDamage,
        final BiConsumer<String, VillagerVillagePlans.Missing> doorDamage,
        final BiConsumer<VillagerResidentCapture.Village, List<VillagerVillagePlans.Missing>> builtDamage
    ) {
        this(damage, villages, planDamage, doorDamage, builtDamage, VillagerExplosionDamage::groundMaterial);
    }

    VillagerExplosionDamage(
        final VillagerGroundDamage damage, final Supplier<Collection<VillagerResidentCapture.Village>> villages,
        final BiConsumer<String, List<VillagerVillagePlans.Missing>> planDamage, final Predicate<Block> groundMaterial
    ) {
        this(damage, villages, planDamage, (key, half) -> { }, (village, blocks) -> { }, groundMaterial);
    }

    VillagerExplosionDamage(
        final VillagerGroundDamage damage, final Supplier<Collection<VillagerResidentCapture.Village>> villages,
        final BiConsumer<String, List<VillagerVillagePlans.Missing>> planDamage,
        final BiConsumer<String, VillagerVillagePlans.Missing> doorDamage,
        final BiConsumer<VillagerResidentCapture.Village, List<VillagerVillagePlans.Missing>> builtDamage,
        final Predicate<Block> groundMaterial
    ) {
        this.groundMaterial = Objects.requireNonNull(groundMaterial, "groundMaterial");
        this.planDamage = Objects.requireNonNull(planDamage, "planDamage");
        this.doorDamage = Objects.requireNonNull(doorDamage, "doorDamage");
        this.builtDamage = Objects.requireNonNull(builtDamage, "builtDamage");
        this.damage = Objects.requireNonNull(damage, "damage");
        this.villages = Objects.requireNonNull(villages, "villages");
    }

    /** @param event a native entity explosion (a creeper's, TNT, a fireball, a wither), observed before destruction */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(final EntityExplodeEvent event) {
        if (!event.isCancelled() && destructive(event.getExplosionResult())) {
            this.note(event.blockList(), event.getEntity() instanceof Creeper
                ? VillagerGroundDamageStore.Cause.CREEPER : VillagerGroundDamageStore.Cause.EXPLOSION);
        }
    }

    /** @param event a native block explosion (a bed or respawn anchor used where it explodes), observed before destruction */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(final BlockExplodeEvent event) {
        if (!event.isCancelled() && destructive(event.getExplosionResult())) {
            this.note(event.blockList(), VillagerGroundDamageStore.Cause.EXPLOSION);
        }
    }

    /** @param event a native block change; only an Enderman taking a block leaves an eligible hole */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEndermanPickup(final EntityChangeBlockEvent event) {
        if (!event.isCancelled() && event.getEntity() instanceof Enderman && event.getTo() == Material.AIR) {
            this.note(List.of(event.getBlock()), VillagerGroundDamageStore.Cause.ENDERMAN);
        }
    }

    /**
     * @param event a mob breaking down a door, observed before the native removal of both halves; only a zombie's
     *     break is damage a village puts back (a husk, drowned and zombie villager are zombies)
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onZombieBreakDoor(final EntityBreakDoorEvent event) {
        if (event.isCancelled() || !(event.getEntity() instanceof Zombie)) {
            return;
        }
        final Block block = event.getBlock();
        final World world = block.getWorld();
        final int x = block.getX(), y = block.getY(), z = block.getZ();
        if (!world.isChunkLoaded(x >> 4, z >> 4) || block.isEmpty()) {
            return;
        }
        final VillagerVillagePlans.Missing half = new VillagerVillagePlans.Missing(x, y, z, block.getBlockData().getAsString());
        for (VillagerResidentCapture.Village village : this.villages.get()) {
            if (world.getUID().equals(village.world().getUID()) && village.defendedArea().contains(x + 0.5D, y, z + 0.5D)) {
                this.doorDamage.accept(village.key(), half);
            }
        }
    }

    private static boolean destructive(final ExplosionResult result) {
        return result == ExplosionResult.DESTROY || result == ExplosionResult.DESTROY_WITH_DECAY;
    }

    private void note(final List<Block> blocks, final VillagerGroundDamageStore.Cause cause) {
        if (blocks.isEmpty()) {
            return;
        }
        final Collection<VillagerResidentCapture.Village> observed = this.villages.get();
        if (observed.isEmpty()) {
            return;
        }
        final World world = blocks.getFirst().getWorld();
        final List<VillagerGroundDamage.Removed> ground = new ArrayList<>();
        final List<VillagerVillagePlans.Missing> original = new ArrayList<>();
        final java.util.Set<Block> seen = new java.util.HashSet<>();
        for (Block block : withBedHalves(blocks)) {
            final int x = block.getX(), y = block.getY(), z = block.getZ();
            if (!seen.add(block) || !world.getUID().equals(block.getWorld().getUID()) || !world.isChunkLoaded(x >> 4, z >> 4)
                || block.isEmpty() || block.getState(false) instanceof TileState && !(block.getBlockData() instanceof Bed)) {
                continue;
            }
            // A bed blown up while slept in is the bed the plan recorded, unoccupied.
            final String data = block.getBlockData() instanceof Bed
                ? block.getBlockData().getAsString().replace("occupied=true", "occupied=false") : block.getBlockData().getAsString();
            original.add(new VillagerVillagePlans.Missing(x, y, z, data));
            if (this.groundMaterial.test(block)) {
                ground.add(new VillagerGroundDamage.Removed(x, y, z, data));
            }
        }
        if (!ground.isEmpty()) {
            this.damage.mobRemoved(observed, world.getUID(), ground, cause);
        }
        final List<VillagerVillagePlans.Missing> built = List.copyOf(original);
        for (VillagerResidentCapture.Village village : observed) {
            if (world.getUID().equals(village.world().getUID())) {
                final VillagerDefendedArea area = village.defendedArea();
                final List<VillagerVillagePlans.Missing> local = original.stream()
                    .filter(block -> area.contains(block.x() + 0.5D, block.y(), block.z() + 0.5D)).toList();
                if (!local.isEmpty()) {
                    this.planDamage.accept(village.key(), local);
                }
                if (!original.isEmpty()) {
                    this.builtDamage.accept(village, built);
                }
            }
        }
    }

    /**
     * The blast's blocks, and the other half of each bed among them: the game removes a bed's other half with the one
     * blown up, and a repair rebuilds a bed whole or not at all.
     */
    private static List<Block> withBedHalves(final List<Block> blocks) {
        final List<Block> all = new ArrayList<>(blocks);
        for (Block block : blocks) {
            if (block.getBlockData() instanceof Bed bed) {
                final org.bukkit.block.BlockFace toOther = bed.getPart() == Bed.Part.HEAD ? bed.getFacing().getOppositeFace() : bed.getFacing();
                final Block other = block.getRelative(toOther);
                if (other.getBlockData() instanceof Bed) {
                    all.add(other);
                }
            }
        }
        return all;
    }

    /** Whether the ordinary terrain journal can mend this material as a full cube or dirt-like ground. */
    private static boolean groundMaterial(final Block block) {
        final Material type = block.getType();
        return type.isOccluding() || VillagerGroundBlocks.asDirt(type.getKey().toString());
    }
}
