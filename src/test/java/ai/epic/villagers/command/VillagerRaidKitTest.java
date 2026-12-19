package ai.epic.villagers.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.ItemStackSnapshot;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerRaidKit}: the raid kit's exact equipment and minimum supplies, and a fixture supply that
 * tops up what a resident carries while passing back exactly what it wears, refusing an incomplete inventory read.
 */
final class VillagerRaidKitTest {
    @Test
    void armsAGuardForBothRangesAndForHealingMidFight() {
        assertEquals("minecraft:iron_sword", VillagerRaidKit.KIT.equipment().get(EquipmentSlot.MAIN_HAND).key().value());
        assertEquals("minecraft:shield", VillagerRaidKit.KIT.equipment().get(EquipmentSlot.OFF_HAND).key().value());
        assertEquals(6, VillagerRaidKit.KIT.equipment().size());

        final Map<String, Integer> supplies = VillagerRaidKit.KIT.minimumInventory().stream()
            .collect(Collectors.toMap(stack -> stack.key().value(), ItemStackSnapshot::amount));
        assertEquals(Map.of(
            "minecraft:crossbow", 1, "minecraft:arrow", 64, "minecraft:bread", 16,
            "minecraft:golden_apple", 4, "minecraft:splash_potion", 1
        ), supplies);
        assertTrue(VillagerRaidKit.KIT.minimumInventory().stream()
            .anyMatch(stack -> stack.potion().equals(Optional.of("minecraft:strong_healing"))));
    }

    @org.junit.jupiter.api.extension.ExtendWith(ai.epic.villagers.storage.VillagerTestDatabase.class)
    @Test
    void aFixtureSupplyTopsUpWhatItCarriesAndKeepsWhatItWears(final ai.epic.villagers.storage.VillagerDatabase database) throws Exception {
        final var core = new ai.epic.villagers.VillagerCoreApiFixture();
        final var owner = new ai.epic.villagers.subject.VillageBedOwnerKey(java.util.UUID.randomUUID(), 1, 64, 1, "carpenter", "male");
        core.actors.register(ai.epic.villagers.VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(), null, true, java.util.UUID.randomUUID()));
        final var roster = ai.epic.villagers.population.VillagerResidentRoster.load(database);
        roster.put(new ai.epic.villagers.population.VillagerResident(owner, java.util.UUID.randomUUID(), "Vance",
            ai.epic.villagers.api.VillagerScheduleKind.STANDARD, 0L));
        core.inventory.carry(owner.actorId(), "minecraft:leather", 1);
        core.inventory.worn.put(owner.actorId(), Map.of(EquipmentSlot.HEAD, new ai.epic.core.api.inventory.ItemKey("minecraft:leather_helmet")));
        final VillagerRaidKit kit = new VillagerRaidKit(core.mannequins, core.inventory, roster);
        final String prefix = owner.actorId().toString().substring(0, 8);

        final String line = kit.supply(prefix, "minecraft:leather", 2);
        assertTrue(line.startsWith("Fixture supply staged: Vance now carries at least 3 minecraft:leather"), line);
        final var loadout = core.mannequins.loadouts.get(owner.ownerKey());
        assertEquals(core.inventory.snapshot(owner.actorId()).value().orElseThrow().equipment(), loadout.equipment(), "what it wears is passed back");
        assertEquals(1, loadout.minimumInventory().size());
        assertEquals("minecraft:leather", loadout.minimumInventory().getFirst().key().value());
        assertEquals(3, loadout.minimumInventory().getFirst().amount());

        assertTrue(kit.supply(prefix, "minecraft:not_an_item", 1).startsWith("Supply refused"));
        assertTrue(kit.supply(prefix, "minecraft:leather", 0).startsWith("Supply refused"));
        core.inventory.detailsComplete = false;
        assertTrue(kit.supply(prefix, "minecraft:leather", 1).startsWith("Supply refused"));
    }
}
