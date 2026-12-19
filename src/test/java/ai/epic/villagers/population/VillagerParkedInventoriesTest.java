package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.InventorySlotSnapshot;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemStackSnapshot;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerParkedInventories}: a kept inventory survives the file with its
 * stacks' damage, enchantments, potion and name; stacks Core captured without details come back as
 * plain counts and are marked; an empty inventory keeps no entry; and an entry is dropped after its
 * second refusal.
 */
final class VillagerParkedInventoriesTest {
    private static final ItemStackSnapshot AXE = new ItemStackSnapshot(
        new ItemKey("minecraft:iron_axe"), 1, 1, OptionalInt.of(37), OptionalInt.of(250), false,
        Map.of("minecraft:efficiency", 2), true, Optional.empty(), Optional.of("Old Biter"), Map.of("epicai:mark", "kept")
    );
    private static final ItemStackSnapshot BREAD = new ItemStackSnapshot(
        new ItemKey("minecraft:bread"), 12, 64, OptionalInt.empty(), OptionalInt.empty(), false, Map.of(), true,
        Optional.empty(), Optional.empty(), Map.of()
    );

    @Test
    void keepsEveryDetailThroughTheFile(@TempDir final Path directory) throws IOException {
        final Path file = directory.resolve(VillagerParkedInventories.FILE_NAME);
        final UUID ada = UUID.randomUUID();
        final VillagerParkedInventories store = VillagerParkedInventories.load(file);
        store.keep(ada, "Ada", snapshot(List.of(BREAD), Map.of(EquipmentSlot.MAIN_HAND, AXE), Map.of(), true));
        store.keep(UUID.randomUUID(), "Rhys", snapshot(List.of(), Map.of(), Map.of(), true));
        store.save();

        final VillagerParkedInventories read = VillagerParkedInventories.load(file);
        assertEquals(List.of(ada), read.identities());
        final VillagerParkedInventories.Entry entry = read.entry(ada).orElseThrow();
        assertEquals(AXE, entry.loadout().equipment().get(EquipmentSlot.MAIN_HAND));
        assertEquals(List.of(BREAD), entry.loadout().minimumInventory());
        assertFalse(entry.detailLost());
        assertEquals("minecraft:bread x12, minecraft:iron_axe x1 (damage 37/250 {minecraft:efficiency=2})", entry.summary());
    }

    @Test
    void stacksWithoutDetailsComeBackAsPlainCounts(@TempDir final Path directory) throws IOException {
        final UUID ada = UUID.randomUUID();
        final VillagerParkedInventories store = VillagerParkedInventories.load(directory.resolve(VillagerParkedInventories.FILE_NAME));
        final ItemStackSnapshot vague = new ItemStackSnapshot(
            new ItemKey("minecraft:iron_axe"), 1, 1, OptionalInt.empty(), OptionalInt.empty(), false, Map.of(), false,
            Optional.empty(), Optional.empty(), Map.of()
        );
        store.keep(ada, "Ada", snapshot(List.of(vague), Map.of(),
            Map.of(new ItemKey("minecraft:iron_axe"), 1, new ItemKey("minecraft:bread"), 12), false));
        final VillagerParkedInventories.Entry entry = store.entry(ada).orElseThrow();
        assertTrue(entry.detailLost());
        assertEquals("minecraft:bread x12, minecraft:iron_axe x1", entry.summary());
        assertTrue(entry.carried().stream().allMatch(ItemStackSnapshot::detailsComplete));
    }

    @Test
    void anEntryIsDroppedAfterItsSecondRefusal(@TempDir final Path directory) throws IOException {
        final UUID ada = UUID.randomUUID();
        final VillagerParkedInventories store = VillagerParkedInventories.load(directory.resolve(VillagerParkedInventories.FILE_NAME));
        store.keep(ada, "Ada", snapshot(List.of(BREAD), Map.of(), Map.of(), true));
        assertFalse(store.refused(ada));
        store.save();
        final VillagerParkedInventories read = VillagerParkedInventories.load(directory.resolve(VillagerParkedInventories.FILE_NAME));
        assertTrue(read.refused(ada), "the count survives a restart");
        assertTrue(read.forget(ada).isPresent());
        assertFalse(read.refused(ada));
    }

    private static InventorySnapshot snapshot(
        final List<ItemStackSnapshot> stored,
        final Map<EquipmentSlot, ItemStackSnapshot> equipment,
        final Map<ItemKey, Integer> counts,
        final boolean complete
    ) {
        final List<InventorySlotSnapshot> slots = new java.util.ArrayList<>();
        for (int slot = 0; slot < stored.size(); slot++) {
            slots.add(new InventorySlotSnapshot(slot, Optional.of(stored.get(slot))));
        }
        return new InventorySnapshot(ActorId.random(), slots, equipment, counts, complete, 1L, Instant.now());
    }
}
