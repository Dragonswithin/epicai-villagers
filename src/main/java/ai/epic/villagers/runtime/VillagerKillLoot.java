package ai.epic.villagers.runtime;

import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Associates a resident's kill with Paper's subsequent drops from that exact mob on the
 * same server tick. The runtime host subscribes this owner to Core's synchronous events
 * and registers its Paper listeners. Paper copies captured death stacks before spawning
 * them, so each drop carries a temporary token between those callbacks. The token is
 * stripped at the beginning of the spawn event, before the item enters the world. Only {@link VillagerGleaning} decides which items
 * to pick up and Core retains authority over movement and inventory transfer.
 *
 * <p>All world access belongs to the server thread. The short-lived kill and spawn join
 * stays in memory. Placed drops carry the village and expiry on the item entity, separate
 * from the collectible stack. Paper saves that marker with the original entity. Expiry
 * uses world game ticks and survives an orderly restart. While it is active, the
 * listener keeps that drop separate from unmarked stacks and loot from other villages.
 * Paper can still merge stacks with the same active village or with neither marker active.
 * The original drop types, amounts and metadata are preserved.</p>
 */
final class VillagerKillLoot implements Listener {
    /** The village that earned the drop and the server tick it was generated. */
    private record Origin(String village, long tick) { }

    private final NamespacedKey sourceKey;
    private final Map<UUID, Origin> pending = new HashMap<>();
    private final Map<UUID, Origin> deaths = new HashMap<>();

    VillagerKillLoot(JavaPlugin plugin) {
        this(new NamespacedKey(plugin, "kill_loot_source"));
    }

    VillagerKillLoot(NamespacedKey sourceKey) {
        this.sourceKey = sourceKey;
    }

    void onKill(CoreEvent event, VillagerResidentCapture capture) {
        if (!VillagerResidentKills.CODE.equals(event.code())
                || !(event.detail().orElse(null) instanceof CoreEventDetail.ActorKill kill)) {
            return;
        }
        long tick = Bukkit.getCurrentTick();
        deaths.values().removeIf(death -> death.tick() != tick);
        event.actorId().flatMap(capture::byActor).ifPresent(resident ->
            deaths.put(kill.entityId(), new Origin(resident.villageKey(), tick)));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(EntityDeathEvent event) {
        Origin origin = deaths.remove(event.getEntity().getUniqueId());
        if (origin == null || origin.tick() != Bukkit.getCurrentTick()) return;
        for (var stack : event.getDrops()) {
            if (stack == null || stack.isEmpty()) continue;
            UUID token = UUID.randomUUID();
            if (stack.editPersistentDataContainer(pdc -> pdc.set(sourceKey, PersistentDataType.STRING, token.toString()))) {
                pending.put(token, origin);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onSpawn(ItemSpawnEvent event) {
        var item = event.getEntity();
        var stack = item.getItemStack();
        String token = stack.getPersistentDataContainer().get(sourceKey, PersistentDataType.STRING);
        if (token == null) return;

        stack.editPersistentDataContainer(pdc -> pdc.remove(sourceKey));
        item.setItemStack(stack);
        Origin origin;
        try {
            origin = pending.remove(UUID.fromString(token));
        } catch (IllegalArgumentException malformed) {
            return;
        }
        if (origin != null && origin.tick() == Bukkit.getCurrentTick()) {
            final long expires = item.getWorld().getGameTime() + VillagerGleaning.OUT_OF_REACH_TICKS;
            item.getPersistentDataContainer().set(sourceKey, PersistentDataType.STRING, expires + "\n" + origin.village());
        }
    }

    /** Keeps active kill loot separate where the merged stack could no longer be attributed. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMerge(ItemMergeEvent event) {
        if (!Objects.equals(this.villageOf(event.getEntity()), this.villageOf(event.getTarget()))) {
            event.setCancelled(true);
        }
    }

    boolean belongsTo(World world, UUID item, String village) {
        return world.getEntity(item) instanceof Item original && village.equals(this.villageOf(original));
    }

    private String villageOf(Item item) {
        return activeVillage(item.getPersistentDataContainer().get(sourceKey, PersistentDataType.STRING),
            item.getWorld().getGameTime());
    }

    /** Extracts an unexpired village from the marker attached to the original item entity. */
    static String activeVillage(String marker, long gameTick) {
        if (marker == null) return null;
        final int split = marker.indexOf('\n');
        if (split <= 0 || split == marker.length() - 1) return null;
        try {
            final long expiry = Long.parseLong(marker.substring(0, split));
            final long remaining = expiry - gameTick;
            return remaining > 0 && remaining <= VillagerGleaning.OUT_OF_REACH_TICKS
                ? marker.substring(split + 1) : null;
        } catch (NumberFormatException malformed) {
            return null;
        }
    }

    void prune(long tick) {
        deaths.values().removeIf(death -> death.tick() != tick);
        pending.values().removeIf(drop -> drop.tick() != tick);
    }

    void clear() {
        deaths.clear();
        pending.clear();
    }
}
