package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringReader;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerSkinCatalog}: the default build leaves every family
 * and gender unchanged, choices are stable and move little when a skin is added, and malformed entries are
 * refused.
 */
final class VillagerSkinCatalogTest {
    @Test
    void aMissingCatalogPreservesTheCurrentAppearance() throws Exception {
        var catalog = VillagerSkinCatalog.load(new ClassLoader(null) { });
        assertEquals(0, catalog.size());
        for (String family : VillagerSkinPolicy.families()) {
            for (String gender : Set.of("male", "female")) {
                assertTrue(catalog.choose(family, gender, UUID.randomUUID()).isEmpty());
            }
        }
    }

    @Test
    void choosesTheSameSkinForACharacterAndMovesFewWhenOneIsAdded() {
        final VillagerSkinCatalog three = VillagerSkinFixtures.catalog(
            "farmer:male:farmer-male-01", "farmer:male:farmer-male-02", "farmer:male:farmer-male-03"
        );
        final VillagerSkinCatalog four = VillagerSkinFixtures.catalog(
            "farmer:male:farmer-male-01", "farmer:male:farmer-male-02", "farmer:male:farmer-male-03",
            "farmer:male:farmer-male-04"
        );
        int moved = 0;
        for (int index = 0; index < 400; index++) {
            final UUID identity = new UUID(index, index * 31L);
            final String before = three.choose("farmer", "male", identity).orElseThrow().id();
            assertEquals(before, three.choose("farmer", "male", identity).orElseThrow().id());
            final String after = four.choose("farmer", "male", identity).orElseThrow().id();
            if (!before.equals(after)) {
                assertEquals("farmer-male-04", after);
                moved++;
            }
        }
        assertTrue(moved > 50 && moved < 150, "moved " + moved);
        assertTrue(three.choose("guard", "female", UUID.randomUUID()).isEmpty());
    }

    @Test
    void refusesMalformedEntries() {
        assertThrows(IllegalArgumentException.class, () -> VillagerSkinFixtures.catalog(
            "farmer:male:same-id", "miner:male:same-id"
        ));
        assertThrows(IllegalArgumentException.class, () -> VillagerSkinFixtures.catalog("wizard:male:wizard-01"));
        final String wrongHash = """
            skins:
              - id: farmer-male-01
                family: farmer
                gender: male
                model: classic
                mineskin: 'test'
                texture: '%s'
                value: '%s'
                signature: 'c2lnbmF0dXJl'
            """.formatted("a".repeat(64), VillagerSkinFixtures.value("b".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> VillagerSkinCatalog.parse(new StringReader(wrongHash)));
    }
}
