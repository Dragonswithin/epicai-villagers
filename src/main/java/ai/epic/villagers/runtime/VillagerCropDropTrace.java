package ai.epic.villagers.runtime;

import java.util.List;
import java.util.logging.Logger;
import java.util.function.Predicate;
import org.bukkit.World;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.event.inventory.InventoryPickupItemEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Observes native pickup, merge and removal on the server thread for exact reserved farm drops
 * or beetroot near a private harvest. The runtime or arena owns the subscription lifetime
 * and matches logged UUIDs to Core receipts.
 * The trace only reads native events and does not change item custody.
 */
final class VillagerCropDropTrace implements Listener, AutoCloseable {
    private final Predicate<Item> watched;
    private final Logger logger;
    private final String label;

    VillagerCropDropTrace(JavaPlugin plugin, World world, List<VillagerFarmCell> cells) {
        this(plugin, privateItems(world, List.copyOf(cells)), plugin.getLogger(), "Private crop");
    }

    VillagerCropDropTrace(JavaPlugin plugin, Predicate<Item> watched, Logger logger, String label) {
        this.watched = watched;
        this.logger = logger;
        this.label = label;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void merged(ItemMergeEvent event) {
        if (watched.test(event.getEntity()) || watched.test(event.getTarget())) {
            logger.info(label + " merge source=" + describe(event.getEntity())
                + " target=" + describe(event.getTarget()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void entityPickup(EntityPickupItemEvent event) {
        if (watched.test(event.getItem())) {
            logger.info(label + " entity pickup collector=" + event.getEntity().getType()
                + "/" + event.getEntity().getUniqueId() + " remaining=" + event.getRemaining()
                + " item=" + describe(event.getItem()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void inventoryPickup(InventoryPickupItemEvent event) {
        if (watched.test(event.getItem())) {
            logger.info(label + " inventory pickup collector=" + event.getInventory().getType()
                + " item=" + describe(event.getItem()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    void removed(EntityRemoveEvent event) {
        if (event.getEntity() instanceof Item item && watched.test(item)) {
            logger.info(label + " removal cause=" + event.getCause() + " item=" + describe(item));
        }
    }

    private static Predicate<Item> privateItems(World world, List<VillagerFarmCell> cells) {
        return item -> nearCrop(world, cells, item);
    }

    private static boolean nearCrop(World world, List<VillagerFarmCell> cells, Item item) {
        if (!world.equals(item.getWorld())) return false;
        var material = item.getItemStack().getType();
        if (material != org.bukkit.Material.BEETROOT && material != org.bukkit.Material.BEETROOT_SEEDS) return false;
        var at = item.getLocation();
        return cells.stream().anyMatch(cell -> Math.abs(at.getBlockX() - cell.x()) <= 3
            && Math.abs(at.getBlockY() - cell.y()) <= 3 && Math.abs(at.getBlockZ() - cell.z()) <= 3);
    }

    private static String describe(Item item) {
        var at = item.getLocation();
        return item.getUniqueId() + "/" + item.getItemStack().getType() + "/" + item.getItemStack().getAmount()
            + " at=" + at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ();
    }

    @Override public void close() {
        HandlerList.unregisterAll(this);
    }
}
