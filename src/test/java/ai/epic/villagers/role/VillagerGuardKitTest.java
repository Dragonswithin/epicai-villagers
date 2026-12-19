package ai.epic.villagers.role;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerGuardKit#nightReady}: a night watch takes a sword and some armour. */
final class VillagerGuardKitTest {
    @Test
    void aGuardStandsNightWatchOnlyWithASwordAndSomeArmour() {
        assertFalse(VillagerGuardKit.nightReady(Map.of()), "an unarmed guard sleeps");
        assertFalse(VillagerGuardKit.nightReady(Map.of(new ItemKey("minecraft:wooden_sword"), 1)), "a sword alone is not enough");
        assertFalse(VillagerGuardKit.nightReady(Map.of(new ItemKey("minecraft:iron_helmet"), 1)), "armour alone is not enough");
        assertTrue(VillagerGuardKit.nightReady(Map.of(
            new ItemKey("minecraft:stone_sword"), 1, new ItemKey("minecraft:leather_boots"), 1)));
    }
}
