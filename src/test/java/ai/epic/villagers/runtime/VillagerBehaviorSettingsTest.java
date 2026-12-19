package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.epic.core.api.capability.MobTargeting;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerBehaviorSettings}: mobs hunt residents as players by default;
 * {@code residents.mob-targeting} reads {@code player} and {@code villager} in any case and
 * nothing else; and a mode other than those two is refused.
 */
final class VillagerBehaviorSettingsTest {
    @Test
    void mobTargetingDefaultsToPlayerAndReadsOnlyPlayerOrVillager() {
        assertEquals(MobTargeting.AS_PLAYER, VillagerBehaviorSettings.DEFAULTS.mobTargeting());
        assertEquals(Optional.of(MobTargeting.AS_PLAYER), VillagerBehaviorSettings.mobTargeting(" Player "));
        assertEquals(Optional.of(MobTargeting.AS_VILLAGER), VillagerBehaviorSettings.mobTargeting("villager"));
        assertEquals(Optional.empty(), VillagerBehaviorSettings.mobTargeting("ignored"));
        assertEquals(Optional.empty(), VillagerBehaviorSettings.mobTargeting(null));
        assertThrows(IllegalArgumentException.class, () -> new VillagerBehaviorSettings(100, false, MobTargeting.IGNORED));
    }
}
