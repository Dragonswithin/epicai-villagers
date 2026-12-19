package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Item;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.junit.jupiter.api.Test;

/** Checks persisted kill markers and their native merge decisions without a running server. */
final class VillagerKillLootTest {
    @Test
    void onlyAnActiveMarkerRetainsItsVillageAcrossReload() {
        final String marker = "10000\nworld:4:64:8";
        assertEquals("world:4:64:8", VillagerKillLoot.activeVillage(marker, 4000));
        assertEquals("world:4:64:8", VillagerKillLoot.activeVillage(marker, 9999));
        assertNull(VillagerKillLoot.activeVillage(marker, 3999));
        assertNull(VillagerKillLoot.activeVillage(marker, 10000));
        assertNull(VillagerKillLoot.activeVillage("10000\n", 9999));
        assertNull(VillagerKillLoot.activeVillage("wheat\nworld:4:64:8", 9999));
        assertNull(VillagerKillLoot.activeVillage(null, 9999));
    }

    @Test
    void aMergeCannotHideAnOriginalKillDropInsideAnUnattributedStack() {
        final var key = new NamespacedKey("epicai-villagers", "kill_loot_source");
        final var owner = new VillagerKillLoot(key);
        final var original = item(key, "10000\nfirholt");
        final var ordinary = item(key, null);
        final var intoOrdinary = new ItemMergeEvent(original, ordinary);
        owner.onMerge(intoOrdinary);
        assertTrue(intoOrdinary.isCancelled());
        final var intoOriginal = new ItemMergeEvent(ordinary, original);
        owner.onMerge(intoOriginal);
        assertTrue(intoOriginal.isCancelled());
        final var fromAnotherVillage = new ItemMergeEvent(original, item(key, "10000\nstonefield"));
        owner.onMerge(fromAnotherVillage);
        assertTrue(fromAnotherVillage.isCancelled());
        final var sameVillage = new ItemMergeEvent(original, item(key, "10000\nfirholt"));
        owner.onMerge(sameVillage);
        assertFalse(sameVillage.isCancelled());
        final var expired = new ItemMergeEvent(item(key, "4000\nfirholt"), ordinary);
        owner.onMerge(expired);
        assertFalse(expired.isCancelled());
    }

    private static Item item(NamespacedKey key, String marker) {
        final Map<NamespacedKey, String> tags = new HashMap<>();
        if (marker != null) tags.put(key, marker);
        final var pdc = (PersistentDataContainer) Proxy.newProxyInstance(
            PersistentDataContainer.class.getClassLoader(), new Class<?>[] {PersistentDataContainer.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "get" -> tags.get(args[0]);
                case "remove" -> tags.remove(args[0]);
                default -> throw new AssertionError(method.getName());
            });
        final var world = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[] {World.class},
            (proxy, method, args) -> {
                if (method.getName().equals("getGameTime")) return 4_000L;
                throw new AssertionError(method.getName());
            });
        return (Item) Proxy.newProxyInstance(Item.class.getClassLoader(), new Class<?>[] {Item.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getWorld" -> world;
                case "getPersistentDataContainer" -> pdc;
                default -> throw new AssertionError(method.getName());
            });
    }
}
