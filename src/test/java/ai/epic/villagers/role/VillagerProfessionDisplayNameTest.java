package ai.epic.villagers.role;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerProfessionDisplayName} title-casing. */
final class VillagerProfessionDisplayNameTest {
    @Test
    void titleCasesEachUnderscoreSeparatedWord() {
        assertEquals("Stone Mason", VillagerProfessionDisplayName.displayName("stone_mason"));
        assertEquals("Guard", VillagerProfessionDisplayName.displayName(" GUARD "));
        assertThrows(IllegalArgumentException.class, () -> VillagerProfessionDisplayName.displayName(" "));
    }
}
