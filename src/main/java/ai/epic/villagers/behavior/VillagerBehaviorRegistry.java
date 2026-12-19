package ai.epic.villagers.behavior;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.role.VillagerRoleCatalog;
import ai.epic.villagers.role.VillagerRoleKey;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Owns the unique role-to-behavior registrations used by the behavior-pack host and the
 * startup check that the running Core platform can serve every registered behavior.
 */
public final class VillagerBehaviorRegistry {
    private final Map<VillagerRoleKey, VillagerBehavior> behaviors;

    /**
     * Indexes behaviors by role.
     *
     * @param behaviors registrations with distinct roles
     * @throws IllegalArgumentException when two behaviors claim one role
     */
    public VillagerBehaviorRegistry(final Collection<? extends VillagerBehavior> behaviors) {
        final Map<VillagerRoleKey, VillagerBehavior> indexed = new LinkedHashMap<>();
        for (VillagerBehavior behavior : behaviors) {
            final VillagerBehavior previous = indexed.putIfAbsent(behavior.role(), behavior);
            if (previous != null) {
                throw new IllegalArgumentException(
                    "Duplicate villager behavior role: " + behavior.role().value()
                );
            }
        }
        this.behaviors = Map.copyOf(indexed);
    }

    /** @return the built-in role behaviors from {@link VillagerRoleCatalog} */
    public static VillagerBehaviorRegistry builtIns() {
        return new VillagerBehaviorRegistry(
            VillagerRoleCatalog.builtInRoles().stream()
                .map(role -> new VillagerBehaviorDefinition(
                    role,
                    VillagerRolePolicyCatalog.plan(role, VillagerScheduleKind.STANDARD)
                        .requiredCapabilities()
                ))
                .toList()
        );
    }

    /** @return every registered behavior in registration order */
    public Collection<VillagerBehavior> behaviors() {
        return this.behaviors.values();
    }

    /**
     * Looks up the behavior for a role.
     *
     * @param role role key
     * @return the behavior or empty when none is registered
     */
    public Optional<VillagerBehavior> behavior(final VillagerRoleKey role) {
        return Optional.ofNullable(this.behaviors.get(role));
    }

    /** @return the union of every behavior's required platform capabilities */
    public Set<ActorCapability> requiredCoreCapabilities() {
        final EnumSet<ActorCapability> union = EnumSet.noneOf(ActorCapability.class);
        this.behaviors.values().forEach(behavior ->
            union.addAll(behavior.requiredCoreCapabilities())
        );
        return Set.copyOf(union);
    }

    /**
     * Lists required capabilities the platform does not implement.
     *
     * @param platformCapabilities capabilities Core reports for this build
     * @return missing capabilities, empty when every behavior can run
     */
    public Set<ActorCapability> missingCoreCapabilities(
        final Set<ActorCapability> platformCapabilities
    ) {
        final EnumSet<ActorCapability> missing = EnumSet.noneOf(ActorCapability.class);
        missing.addAll(this.requiredCoreCapabilities());
        missing.removeAll(platformCapabilities == null ? Set.of() : platformCapabilities);
        return Set.copyOf(missing);
    }
}
