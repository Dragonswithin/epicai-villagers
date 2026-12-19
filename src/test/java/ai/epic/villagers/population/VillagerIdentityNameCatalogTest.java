package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerIdentityNameCatalog} determinism and reservations. */
final class VillagerIdentityNameCatalogTest {
    @Test
    void selectsDeterministicGenderedNamesAvoidingReservations() {
        final VillagerIdentityNameCatalog catalog = new VillagerIdentityNameCatalog();
        final UUID identity = UUID.fromString("00000000-0000-4000-8000-000000000042");

        final String first = catalog.select("female", "farmer", identity, Set.of());
        final String again = catalog.select("female", "farmer", identity, Set.of());
        final String avoided = catalog.select("female", "farmer", identity, Set.of(first.toLowerCase()));

        assertEquals(first, again);
        assertFalse(first.equals(avoided));
        assertTrue(catalog.select("male", "guard", identity, Set.of()).length() > 1);
    }
}
