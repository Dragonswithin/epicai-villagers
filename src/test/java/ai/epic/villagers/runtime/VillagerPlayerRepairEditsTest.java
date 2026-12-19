package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.villagers.VillagerWorldFixture;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.junit.jupiter.api.Test;

/** Exercises accepted player edits through Paper's normal event shapes at an observed village and an unloaded repair site. */
final class VillagerPlayerRepairEditsTest {
    private final VillagerWorldFixture fixture = new VillagerWorldFixture();
    private final Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
        new Class<?>[]{Player.class}, (instance, method, args) -> null);
    private final List<Cell> edits = new ArrayList<>();
    private final VillagerResidentCapture.Village village = new VillagerResidentCapture.Village(
        "home", fixture.world(), fixture.location(0,64,0), List.of());
    private final VillagerPlayerRepairEdits listener = new VillagerPlayerRepairEdits(() -> List.of(village),
        (world,x,y,z) -> world.equals(fixture.worldId()) && x == 200 && y == 65 && z == 0,
        (world,x,y,z) -> edits.add(new Cell(world,x,y,z)));

    /** The coordinates handed to the repair owner, including the original native world. */
    private record Cell(UUID world, int x, int y, int z) {}

    @Test
    void aPlayerDigAndEveryCellOfAnAcceptedPlacementReachTheOwner() {
        Block road = fixture.world().getBlockAt(2,64,0);
        fixture.set(2,64,0,Material.DIRT);
        listener.onBreak(new BlockBreakEvent(road,player));
        Block beyond = fixture.world().getBlockAt(200,64,0);
        Block above = fixture.world().getBlockAt(200,65,0);
        listener.onPlace(new BlockPlaceEvent(road,null,road,null,player,false,EquipmentSlot.HAND));
        listener.onPlace(new BlockMultiPlaceEvent(List.of(state(beyond),state(above)),road,null,player,true,EquipmentSlot.HAND));
        assertEquals(List.of(new Cell(fixture.worldId(),2,64,0),new Cell(fixture.worldId(),200,65,0)),edits);
    }

    @Test
    void resurfacingWithAShovelOrHoeReservesOnlyTheTouchedRoadCell() {
        Block road = fixture.world().getBlockAt(2,64,0);
        fixture.set(2,64,0,Material.DIRT);
        listener.onRoadTool(rightClick(road,Material.IRON_SHOVEL));
        fixture.set(2,64,0,Material.DIRT_PATH);
        PlayerInteractEvent denied = rightClick(road,Material.IRON_HOE);
        denied.setUseItemInHand(Event.Result.DENY);
        listener.onRoadTool(denied);
        listener.onRoadTool(rightClick(road,Material.IRON_HOE));
        listener.onRoadTool(rightClick(road,Material.COMPASS));
        Cell expected = new Cell(fixture.worldId(),2,64,0);
        assertEquals(List.of(expected, expected), edits);
    }

    private PlayerInteractEvent rightClick(Block block, Material tool) {
        return new PlayerInteractEvent(player,Action.RIGHT_CLICK_BLOCK,null,block,BlockFace.UP,EquipmentSlot.HAND) {
            @Override public Material getMaterial() { return tool; }
        };
    }

    private BlockState state(Block block) {
        return (BlockState) Proxy.newProxyInstance(BlockState.class.getClassLoader(),new Class<?>[]{BlockState.class},
            (instance, method, args) -> switch (method.getName()) {
                case "getBlock" -> block;
                case "getWorld" -> block.getWorld();
                case "getX" -> block.getX();
                case "getY" -> block.getY();
                case "getZ" -> block.getZ();
                default -> throw new AssertionError(method);
            });
    }
}
