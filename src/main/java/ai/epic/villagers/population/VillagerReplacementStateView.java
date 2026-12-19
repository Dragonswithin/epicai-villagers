package ai.epic.villagers.population;

import java.util.List;
import java.util.Set;

/** Narrow read boundary shared by death replacement and capacity reconciliation. */
interface VillagerReplacementStateView {
    /** @return unresolved debts ordered by bed slot */
    List<VillagerReplacementDebt> pendingDebts();

    /** @return deceased and replacement names still reserved by pending debts */
    Set<String> reservedIdentityNames();

    /**
     * Adapts the replacement coordinator.
     *
     * @param replacements live coordinator
     * @return the read view
     */
    static VillagerReplacementStateView of(
        final VillagerReplacementCoordinator replacements
    ) {
        return new VillagerReplacementStateView() {
            @Override
            public List<VillagerReplacementDebt> pendingDebts() {
                return replacements.pendingDebts();
            }

            @Override
            public Set<String> reservedIdentityNames() {
                return replacements.reservedIdentityNames();
            }
        };
    }
}
