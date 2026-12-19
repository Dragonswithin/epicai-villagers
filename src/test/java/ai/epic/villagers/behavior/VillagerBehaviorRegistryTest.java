package ai.epic.villagers.behavior;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.villagers.role.VillagerRoleCatalog;
import ai.epic.villagers.role.VillagerRoleKey;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerBehaviorRegistry} registration and capability gaps. */
final class VillagerBehaviorRegistryTest {
    @Test
    void builtInsRegisterEveryCatalogRoleOnce() {
        final VillagerBehaviorRegistry registry = VillagerBehaviorRegistry.builtIns();

        assertEquals(VillagerRoleCatalog.builtInRoles().size(), registry.behaviors().size());
        assertTrue(registry.behavior(VillagerRoleCatalog.GUARD).isPresent());
        assertTrue(registry.behavior(new VillagerRoleKey("innkeeper")).isEmpty());
    }

    @Test
    void duplicateRolesAreRejected() {
        final VillagerBehaviorDefinition first = new VillagerBehaviorDefinition(
            VillagerRoleCatalog.FARMER, Set.of(ActorCapability.LOCAL_NAVIGATION)
        );
        assertThrows(IllegalArgumentException.class, () ->
            new VillagerBehaviorRegistry(List.of(first, first))
        );
    }

    @Test
    void missingCapabilitiesAreOnlyTheRequiredOnesThePlatformLacks() {
        final VillagerBehaviorRegistry registry = VillagerBehaviorRegistry.builtIns();

        assertEquals(
            Set.of(ActorCapability.INVENTORY),
            registry.missingCoreCapabilities(Set.of(
                ActorCapability.LOCAL_NAVIGATION, ActorCapability.PHYSICAL_STATE
            ))
        );
        assertTrue(registry.missingCoreCapabilities(Set.of(
            ActorCapability.LOCAL_NAVIGATION,
            ActorCapability.PHYSICAL_STATE,
            ActorCapability.INVENTORY,
            ActorCapability.HUNGER
        )).isEmpty());
    }
}
