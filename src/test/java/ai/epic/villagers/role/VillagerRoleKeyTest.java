package ai.epic.villagers.role;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerRoleKey} validation. */
final class VillagerRoleKeyTest {
    @Test
    void acceptsLowercaseSafeIdentifiers() {
        assertEquals("stone_mason", new VillagerRoleKey("stone_mason").value());
        assertEquals("guard.captain-2", new VillagerRoleKey("guard.captain-2").value());
    }

    @Test
    void rejectsUppercaseBlankAndOverlongValues() {
        assertThrows(IllegalArgumentException.class, () -> new VillagerRoleKey("Farmer"));
        assertThrows(IllegalArgumentException.class, () -> new VillagerRoleKey(""));
        assertThrows(IllegalArgumentException.class, () -> new VillagerRoleKey("-guard"));
        assertThrows(IllegalArgumentException.class, () -> new VillagerRoleKey("a".repeat(49)));
    }
}
