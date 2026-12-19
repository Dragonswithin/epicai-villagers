package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import java.lang.reflect.Proxy;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerBarricadeChanges}: a player's break or place in a barricade cell takes it off the record
 * at once, so the same block put back between two sweeps is the player's; a cell on no record is left alone.
 */
final class VillagerBarricadeChangesTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[] {Player.class},
        (proxy, method, arguments) -> switch (method.getName()) {
            case "getName" -> "Steve";
            case "hashCode" -> 1;
            case "equals" -> proxy == arguments[0];
            default -> null;
        });

    @Test
    void aPlayersBreakAndPlaceInABarricadeCellTakeItOffTheRecordAtOnce() {
        // villagers-review on 07bc8f02, the maintainer's rule on players' blocks.
        final VillagerBarricadeLedger ledger = new VillagerBarricadeLedger();
        final VillagerBarricadeChanges changes = new VillagerBarricadeChanges(ledger);
        final int[] cell = {5, 64, 5};
        this.world.set(5, 64, 5, Material.DIRT);
        ledger.placed(this.world.worldId(), cell, "minecraft:dirt");
        final Block block = this.world.world().getBlockAt(5, 64, 5);
        changes.onBreak(new BlockBreakEvent(block, this.player));
        assertFalse(ledger.holds(this.world.worldId(), cell, "minecraft:dirt"), "broken by a player: on record no more");

        ledger.placed(this.world.worldId(), cell, "minecraft:dirt");
        changes.onPlace(new BlockPlaceEvent(block, null, block, null, this.player, true, null));
        assertFalse(ledger.holds(this.world.worldId(), cell, "minecraft:dirt"), "a player's block put there is the player's");

        ledger.placed(this.world.worldId(), cell, "minecraft:dirt");
        changes.onBreak(new BlockBreakEvent(this.world.world().getBlockAt(6, 64, 5), this.player));
        assertTrue(ledger.holds(this.world.worldId(), cell, "minecraft:dirt"), "a cell beside it is no concern");
    }
}
