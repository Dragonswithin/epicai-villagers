package ai.epic.villagers.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiVersion;
import ai.epic.core.api.capability.ActorCapability;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerCoreContract}: API generation and required capability checks. */
final class VillagerCoreContractTest {
    @Test
    void acceptsTheUsedMinimumAndNewerCompatibleCompiledGenerations() {
        assertTrue(VillagerCoreContract.incompatibility(ApiVersion.CURRENT).isEmpty());
        assertEquals(new ApiVersion(3, 52), VillagerCoreContract.REQUIRED_API);
        assertTrue(ApiVersion.CURRENT.supports(VillagerCoreContract.REQUIRED_API));
        assertTrue(VillagerCoreContract.incompatibility(VillagerCoreContract.REQUIRED_API).isEmpty());
        final ApiVersion pinned = VillagerCoreContract.REQUIRED_API;
        assertTrue(VillagerCoreContract.incompatibility(new ApiVersion(pinned.major(), pinned.minor() + 1)).isEmpty());
        if (pinned.minor() > 0) {
            assertTrue(VillagerCoreContract.incompatibility(new ApiVersion(pinned.major(), pinned.minor() - 1)).isPresent());
        }
        assertTrue(VillagerCoreContract.incompatibility(new ApiVersion(pinned.major() - 1, 122)).isPresent(), "an older major");
        assertTrue(VillagerCoreContract.incompatibility(new ApiVersion(pinned.major() + 1, 0)).isPresent(), "a newer major");
        assertTrue(VillagerCoreContract.incompatibility(null).isPresent());
    }

    @Test
    void reportsOnlyTheRequiredCapabilitiesThePlatformLacks() {
        assertEquals(
            Set.of(ActorCapability.INVENTORY),
            VillagerCoreContract.missingCapabilities(Set.of(
                ActorCapability.LOCAL_NAVIGATION,
                ActorCapability.PHYSICAL_STATE
            ))
        );
        assertTrue(VillagerCoreContract.missingCapabilities(
            VillagerCoreContract.REQUIRED_CAPABILITIES
        ).isEmpty());
    }
}
