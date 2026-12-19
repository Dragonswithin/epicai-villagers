package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerSkinPolicy}: role to skin family mapping. */
final class VillagerSkinPolicyTest {
    @Test
    void mapsRolesToTheirSkinFamily() {
        assertEquals("farmer", VillagerSkinPolicy.familyFor("farmer"));
        assertEquals("guard", VillagerSkinPolicy.familyFor("watchman"));
        assertEquals("scholar-clergy", VillagerSkinPolicy.familyFor("priest"));
        assertEquals("maritime", VillagerSkinPolicy.familyFor("fisherman"));
        assertEquals(Set.of(
            "farmer", "maritime", "miner", "forester", "artisan", "merchant", "scholar-clergy", "civic", "guard"
        ), VillagerSkinPolicy.families());
    }

    @Test
    void unmappedRolesAreUnsupported() {
        assertFalse(VillagerSkinPolicy.supports("dragon_tamer"));
        assertFalse(VillagerSkinPolicy.supports(null));
    }
}
