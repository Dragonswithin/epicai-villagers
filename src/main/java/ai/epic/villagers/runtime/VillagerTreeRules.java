package ai.epic.villagers.runtime;

import ai.epic.villagers.plan.VillagerVillagePlan;
import java.util.Objects;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;

/** Planned building logs and player plantings that forestry must leave standing.
 * The production rule can identify a clear cut by its immutable plan and the append-only planting ledger.
 * Custom predicates have no change tracking and are evaluated directly on the server thread.
 * Replant permission is separately decided over the full persisted root bill and growth clearance. */
public final class VillagerTreeRules {
    static final VillagerTreeRules UNPROTECTED = new VillagerTreeRules((village, tree) -> false);
    private final BiPredicate<String, VillagerTree> spared;
    private final BooleanSupplier readable;
    private final VillagerVillagePlans plans;
    private final VillagerPlayerSaplings saplings;

    /** Immutable inputs for one checked original. Plan, ledger revision and intent use reference identity. */
    record Clear(VillagerTreeFellingIntent intent, VillagerVillagePlan plan, Object plantings) {}

    VillagerTreeRules(BiPredicate<String, VillagerTree> spared) {
        this(spared, () -> true);
    }

    VillagerTreeRules(BiPredicate<String, VillagerTree> spared, BooleanSupplier readable) {
        this(spared, readable, null, null);
    }

    private VillagerTreeRules(BiPredicate<String, VillagerTree> spared, BooleanSupplier readable,
                              VillagerVillagePlans plans, VillagerPlayerSaplings saplings) {
        this.plans = plans;
        this.saplings = saplings;
        this.spared = Objects.requireNonNull(spared);
        this.readable = Objects.requireNonNull(readable);
    }

    /** Joins the shared player-planting ledger with actual construction reservations.
     * An unreadable provenance store cannot certify a tree as free. */
    public static VillagerTreeRules forVillages(
        VillagerConstruction construction, VillagerPlayerSaplings saplings
    ) {
        return forPlans(construction.villagePlans(), saplings);
    }

    static VillagerTreeRules forPlans(VillagerVillagePlans plans, VillagerPlayerSaplings saplings) {
        return new VillagerTreeRules(
            (village, tree) -> plans.records(village, tree.x(), tree.baseY(), tree.z())
                || saplings.planted(tree.worldId(), tree),
            () -> saplings.readable() && plans.recordsReadable(), plans, saplings
        );
    }

    Clear inputs(VillagerTreeFellingIntent intent) {
        return plans == null ? null : new Clear(intent, plans.plan(intent.village()).orElse(null), saplings.revision());
    }

    boolean stillCurrent(Clear clear, VillagerTreeFellingIntent original) {
        return clear != null && clear.intent() == original && clear.plantings() == saplings.revision()
            && clear.plan() == plans.plan(original.village()).orElse(null);
    }

    boolean protectionReadable() {
        return this.readable.getAsBoolean();
    }

    /** Checks every observed component log, not just a root's first cell. */
    public boolean spared(String village, VillagerTree tree) {
        return this.spared.test(village, tree);
    }
}
