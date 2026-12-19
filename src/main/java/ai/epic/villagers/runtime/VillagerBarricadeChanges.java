package ai.epic.villagers.runtime;

import java.util.Objects;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;

/**
 * Takes a barricade cell off the record the moment a player breaks or places a block in it (villagers-review on
 * 07bc8f02, the maintainer's rule on players' blocks: a player who breaks a village's barricade and puts the same block back between
 * two of {@link VillagerBarricadeLedger#sweep}'s reads would otherwise leave the record standing, and the morning break
 * would take the player's block unasked).
 *
 * <p>Both events are a player's: a resident's body is no player, so its own placing and breaking never come here. The
 * check is one lookup in the ledger's cells ({@link VillagerBarricadeLedger#changedByOther}); a cell on no record is left
 * alone. Listens at {@code MONITOR}, uncancelled events only. Server-thread only.</p>
 */
final class VillagerBarricadeChanges implements Listener {
    private final VillagerBarricadeLedger ledger;

    /** @param ledger what residents placed in doors and have not broken */
    VillagerBarricadeChanges(final VillagerBarricadeLedger ledger) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
    }

    /** @param event a player broke a block */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(final BlockBreakEvent event) {
        this.changed(event.getBlock());
    }

    /** @param event a player placed a block */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(final BlockPlaceEvent event) {
        this.changed(event.getBlockPlaced());
    }

    private void changed(final Block block) {
        this.ledger.changedByOther(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ(), "a player");
    }
}
