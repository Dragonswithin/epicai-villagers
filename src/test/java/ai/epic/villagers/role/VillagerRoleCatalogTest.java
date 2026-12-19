package ai.epic.villagers.role;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerRoleCatalog} built-in roles. */
final class VillagerRoleCatalogTest {
    @Test
    void builtInRolesAreDistinctAndStable() {
        final List<VillagerRoleKey> roles = VillagerRoleCatalog.builtInRoles();

        assertEquals(4, roles.size());
        assertEquals(roles.size(), roles.stream().distinct().count());
        assertTrue(roles.contains(VillagerRoleCatalog.GUARD));
        assertEquals("forester", VillagerRoleCatalog.FORESTER.value());
    }
}
