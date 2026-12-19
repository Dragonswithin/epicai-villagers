package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import ai.epic.villagers.VillagerWorldFixture;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.ExplosionResult;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.TileState;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.Enderman;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Husk;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.Vindicator;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.EntityBreakDoorEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.junit.jupiter.api.Test;

/**
 * Passes Paper's actual events through the listener; only native material occlusion is supplied by the fixture, and a
 * chest and a bed read as the block-entity blocks they are, the bed's data a {@link Bed} with its other half beside it.
 */
final class VillagerExplosionDamageTest {
    @Test
    void onlyADestructiveBlastAndAnEndermanPickupPublishTheActualLoadedCells() {
        final var world = new VillagerWorldFixture();
        final var otherWorld = new VillagerWorldFixture(UUID.randomUUID());
        final var home = new VillagerResidentCapture.Village("local", world.world(), world.location(0,64,0), List.of());
        final var distant = new VillagerResidentCapture.Village("distant", world.world(), world.location(300,64,0), List.of());
        final var other = new VillagerResidentCapture.Village("other", otherWorld.world(), otherWorld.location(0,64,0), List.of());
        final var ground = new VillagerGroundDamage(null, (key,x,y,z) -> x == 1, Logger.getLogger("test"));
        final List<String> villages = new ArrayList<>();
        final List<List<VillagerVillagePlans.Missing>> originals = new ArrayList<>();
        final var listener = new VillagerExplosionDamage(ground, () -> List.of(home,distant,other),
            (key, cells) -> { villages.add(key); originals.add(cells); }, block -> block.getType() == Material.DIRT);
        final String doorState = "minecraft:oak_door[facing=north,half=lower,hinge=left,open=true,powered=false]";
        final var door = block(world, 1, Material.OAK_DOOR, doorState);
        final var dirt = block(world, 2, Material.DIRT, "minecraft:dirt");
        final var second = block(world, 3, Material.DIRT, "minecraft:dirt");
        final var air = block(world, 4, Material.AIR, "minecraft:air");
        final var chest = block(world, 5, Material.CHEST, "minecraft:chest");
        final var unloaded = block(world, 17, Material.DIRT, "minecraft:dirt");
        world.unloadedChunks.add("1,0");
        final List<Block> blast = List.of(door, dirt, air, chest, unloaded, block(world, 200, Material.DIRT, "minecraft:dirt"));
        final var creeper = entity(Creeper.class);
        final var enderman = entity(Enderman.class);
        final var cancelled = new EntityExplodeEvent(creeper, world.location(1,64,0), blast, 1, ExplosionResult.DESTROY);
        cancelled.setCancelled(true);
        listener.onEntityExplode(cancelled);
        listener.onEntityExplode(new EntityExplodeEvent(creeper, world.location(1,64,0), blast, 1, ExplosionResult.TRIGGER_BLOCK));
        listener.onEntityExplode(new EntityExplodeEvent(creeper, world.location(1,64,0), List.of(), 1, ExplosionResult.DESTROY));
        final var resultingAir = data(Material.AIR, "minecraft:air");
        final var cancelledPickup = new EntityChangeBlockEvent(enderman, second, resultingAir);
        cancelledPickup.setCancelled(true);
        listener.onEndermanPickup(cancelledPickup);
        listener.onEndermanPickup(new EntityChangeBlockEvent(enderman, air, data(Material.DIRT, "minecraft:dirt")));
        listener.onEndermanPickup(new EntityChangeBlockEvent(entity(Player.class), second, resultingAir));
        listener.onEndermanPickup(new EntityChangeBlockEvent(enderman, air, resultingAir));
        assertEquals(List.of(), villages);
        assertEquals(0, ground.count("local"));
        for (var method : VillagerExplosionDamage.class.getDeclaredMethods()) {
            if (method.isAnnotationPresent(EventHandler.class)) {
                assertFalse(method.getParameterTypes()[0].isAssignableFrom(BlockBreakEvent.class), "a player's breaking is never repaired");
            }
        }
        listener.onEntityExplode(new EntityExplodeEvent(creeper, world.location(1,64,0), blast, 1, ExplosionResult.DESTROY_WITH_DECAY));
        listener.onEndermanPickup(new EntityChangeBlockEvent(enderman, second, resultingAir));
        // "if someone just blows up a village then they can rebuild it": TNT is a blast like a creeper's.
        listener.onEntityExplode(new EntityExplodeEvent(entity(TNTPrimed.class), world.location(1,64,0), blast, 1, ExplosionResult.DESTROY));
        listener.onBlockExplode(new BlockExplodeEvent(air, air.getState(), blast, 1, ExplosionResult.DESTROY));
        assertEquals(List.of("local", "local", "local", "local"), villages);
        final var blasted = List.of(new VillagerVillagePlans.Missing(1,64,0,doorState), new VillagerVillagePlans.Missing(2,64,0,"minecraft:dirt"));
        assertEquals(List.of(blasted, List.of(new VillagerVillagePlans.Missing(3,64,0,"minecraft:dirt")), blasted, blasted), originals);
        assertEquals(2, ground.count("local"));
        assertEquals(0, ground.count("distant"));
        assertEquals(0, ground.count("other"));
    }

    @Test
    void onlyAZombiesDoorBreakPublishesTheBrokenHalfToTheVillageThatHoldsIt() {
        final var world = new VillagerWorldFixture();
        final var otherWorld = new VillagerWorldFixture(UUID.randomUUID());
        final var home = new VillagerResidentCapture.Village("local", world.world(), world.location(0,64,0), List.of());
        final var distant = new VillagerResidentCapture.Village("distant", world.world(), world.location(300,64,0), List.of());
        final var other = new VillagerResidentCapture.Village("other", otherWorld.world(), otherWorld.location(0,64,0), List.of());
        final var ground = new VillagerGroundDamage(null, (key,x,y,z) -> false, Logger.getLogger("test"));
        final List<String> plan = new ArrayList<>();
        final List<String> doors = new ArrayList<>();
        final List<String> built = new ArrayList<>();
        final var listener = new VillagerExplosionDamage(ground, () -> List.of(home,distant,other),
            (key, cells) -> plan.add(key), (key, half) -> doors.add(key + " " + half),
            (village, cells) -> built.add(village.key()), block -> true);
        final String upper = "minecraft:oak_door[facing=north,half=upper,hinge=left,open=false,powered=false]";
        final var door = block(world, 1, Material.OAK_DOOR, upper);
        final var air = data(Material.AIR, "minecraft:air");
        final var cancelled = new EntityBreakDoorEvent(entity(Zombie.class), door, air);
        cancelled.setCancelled(true);
        listener.onZombieBreakDoor(cancelled);
        listener.onZombieBreakDoor(new EntityBreakDoorEvent(entity(Vindicator.class), door, air));
        listener.onZombieBreakDoor(new EntityBreakDoorEvent(entity(Zombie.class), block(world, 200, Material.OAK_DOOR, upper), air));
        world.unloadedChunks.add("1,0");
        listener.onZombieBreakDoor(new EntityBreakDoorEvent(entity(Zombie.class), block(world, 17, Material.OAK_DOOR, upper), air));
        assertEquals(List.of(), doors, "a cancelled break, another mob's, one outside every village and an unloaded one");
        final var broken = new EntityBreakDoorEvent(entity(Zombie.class), door, air);
        listener.onZombieBreakDoor(broken);
        // Paper also delivers the subclass to the block-change handler, which must not take it for an Enderman pickup.
        listener.onEndermanPickup(broken);
        listener.onZombieBreakDoor(new EntityBreakDoorEvent(entity(Husk.class), door, air));
        final String half = "local " + new VillagerVillagePlans.Missing(1,64,0,upper);
        assertEquals(List.of(half, half), doors);
        assertEquals(List.of(), plan);
        assertEquals(List.of(), built);
        assertEquals(0, ground.count("local"));
    }

    @Test
    void everyBlockOfABlastButAChestGoesToTheBuiltOwnersOfEachVillageOfItsWorldABedWithBothHalves() {
        final var world = new VillagerWorldFixture();
        final var otherWorld = new VillagerWorldFixture(UUID.randomUUID());
        final var home = new VillagerResidentCapture.Village("local", world.world(), world.location(0,64,0), List.of());
        final var distant = new VillagerResidentCapture.Village("distant", world.world(), world.location(300,64,0), List.of());
        final var other = new VillagerResidentCapture.Village("other", otherWorld.world(), otherWorld.location(0,64,0), List.of());
        final var ground = new VillagerGroundDamage(null, (key,x,y,z) -> false, Logger.getLogger("test"));
        final List<String> plan = new ArrayList<>();
        final List<String> built = new ArrayList<>();
        final var listener = new VillagerExplosionDamage(ground, () -> List.of(home,distant,other),
            (key, cells) -> plan.add(key + " " + cells), (key, half) -> { throw new AssertionError(half); },
            (village, cells) -> built.add(village.key() + " " + cells), block -> false);
        final String fenceState = "minecraft:oak_fence[east=false,north=false,south=false,waterlogged=false,west=false]";
        // A wall, a pen and a farm plot may stand outside the defended area: 200 lies in neither village's.
        // Live 2026-12-01 on the test server: a creeper blew up Wallbrook's miner in her bed, and the bed with her. Only the head is in
        // the blast's list; the game takes the foot with it.
        final Block foot = bed(world, 7, "minecraft:red_bed[facing=west,occupied=true,part=foot]", null);
        final List<Block> blast = List.of(block(world, 1, Material.OAK_FENCE, fenceState), block(world, 4, Material.AIR, "minecraft:air"),
            block(world, 5, Material.CHEST, "minecraft:chest"), bed(world, 6, "minecraft:red_bed[facing=west,occupied=true,part=head]", foot),
            block(world, 200, Material.OAK_LOG, "minecraft:oak_log[axis=y]"));
        listener.onEntityExplode(new EntityExplodeEvent(entity(Creeper.class), world.location(1,64,0), blast, 1, ExplosionResult.DESTROY));
        final var fence = new VillagerVillagePlans.Missing(1,64,0,fenceState);
        final var head = new VillagerVillagePlans.Missing(6,64,0,"minecraft:red_bed[facing=west,occupied=false,part=head]");
        final var footCell = new VillagerVillagePlans.Missing(7,64,0,"minecraft:red_bed[facing=west,occupied=false,part=foot]");
        final var log = new VillagerVillagePlans.Missing(200,64,0,"minecraft:oak_log[axis=y]");
        assertEquals(List.of("local " + List.of(fence, head, log, footCell), "distant " + List.of(fence, head, log, footCell)), built,
            "no chest, no air, the bed whole and unoccupied; the same blocks for each village of the blast's world, wherever they lie");
        assertEquals(List.of("local " + List.of(fence, head, footCell)), plan, "the plan owner still gets only its defended area's");
    }

    private static Block block(VillagerWorldFixture world, int x, Material type, String state) {
        return proxy(Block.class, (self, method, args) -> switch (method.getName()) {
            case "getWorld" -> world.world();
            case "getX" -> x;
            case "getY" -> 64;
            case "getZ" -> 0;
            case "isEmpty" -> type == Material.AIR;
            case "getState" -> type == Material.CHEST || type == Material.RED_BED
                ? proxy(TileState.class, (p,m,a) -> { throw new AssertionError(m); }) : null;
            case "getType" -> type;
            case "getBlockData" -> data(type, state);
            case "hashCode" -> System.identityHashCode(self);
            case "equals" -> self == args[0];
            case "getLocation" -> world.location(x, 64, 0);
            default -> throw new AssertionError(method);
        });
    }

    /** A bed half: a block entity whose data is a {@link Bed} facing west, its other half {@code other} (east of a head). */
    private static Block bed(VillagerWorldFixture world, int x, String state, Block other) {
        final Bed data = proxy(Bed.class, (self, method, args) -> switch (method.getName()) {
            case "getMaterial" -> Material.RED_BED;
            case "getAsString" -> state;
            case "getPart" -> state.contains("part=head") ? Bed.Part.HEAD : Bed.Part.FOOT;
            case "getFacing" -> BlockFace.WEST;
            default -> throw new AssertionError(method);
        });
        return proxy(Block.class, (self, method, args) -> switch (method.getName()) {
            case "getWorld" -> world.world();
            case "getX" -> x;
            case "getY" -> 64;
            case "getZ" -> 0;
            case "isEmpty" -> false;
            case "getState" -> proxy(TileState.class, (p,m,a) -> { throw new AssertionError(m); });
            case "getType" -> Material.RED_BED;
            case "getBlockData" -> data;
            case "getRelative" -> {
                assertEquals(BlockFace.EAST, args[0], "a west-facing head's foot lies east");
                yield other;
            }
            case "hashCode" -> System.identityHashCode(self);
            case "equals" -> self == args[0];
            default -> throw new AssertionError(method);
        });
    }

    private static BlockData data(Material material, String state) {
        return proxy(BlockData.class, (self, method, args) -> switch (method.getName()) {
            case "getMaterial" -> material;
            case "getAsString" -> state;
            default -> throw new AssertionError(method);
        });
    }

    private static <T extends Entity> T entity(Class<T> type) {
        return proxy(type, (self, method, args) -> { throw new AssertionError(method); });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler calls) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, calls));
    }
}
