package ai.epic.villagers.behavior;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.villagers.role.VillagerRoleKey;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable capability declaration for a Villagers-owned character behavior.
 *
 * @param role the role this behavior owns
 * @param requiredCoreCapabilities platform capabilities the behavior cannot run without
 */
public record VillagerBehaviorDefinition(
    VillagerRoleKey role,
    Set<ActorCapability> requiredCoreCapabilities
) implements VillagerBehavior {
    /** Validates and defensively copies the declaration. */
    public VillagerBehaviorDefinition {
        role = Objects.requireNonNull(role, "role");
        requiredCoreCapabilities = Set.copyOf(
            Objects.requireNonNull(requiredCoreCapabilities, "requiredCoreCapabilities")
        );
    }
}
