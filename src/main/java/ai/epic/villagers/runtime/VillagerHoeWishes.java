package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Has a village's stand-in farmer wish for a hoe whenever its village has ground to till and it carries none
 * (Minds, 2026-11-13: five of seven villages had no hoe, three of them with wood in hand). A resident of the crop
 * farmer role wishes for a hoe as its role's tool at all times ({@code VillagerNeedsPolicy}); a stand-in farmer
 * ({@link VillagerFarmWorkCoordinator#standInFarmer}) wished for one only while a plot step or a garden cell of
 * its own asked, and so never for trampled field cells, and not while it had no job on a plot.
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS} each village is looked at: it has ground to till when a field cell in a
 * loaded chunk lies bare where farmland was ({@link VillagerFarmWorkCoordinator#fieldCounts}), when a plot other
 * than a berry row is laid out and not built. A garden's cells are not looked at here: {@code VillagerGardenTilling}
 * wishes for their hoe itself. Then every
 * resident who farms for it, is of no crop farmer role and carries no hoe has the wish ({@link #wishes}), a
 * {@code NEED} for a tool with the same accepted hoes as a plot's and a garden's wish, so a crafter takes one order
 * for all three. It asks only; the crafter, the storehouse and a neighbour's hand-over fill it. Memory only.
 * Server-thread only.</p>
 */
final class VillagerHoeWishes {
    static final long CHECK_PERIOD_TICKS = 200L;

    private final VillagerFarmWorkCoordinator farms;
    private final VillagerFarmBuilding farmBuilding;
    private final Function<ActorId, Map<ItemKey, Integer>> carried;
    private final Set<ActorId> wishers = new HashSet<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner.
     *
     * @param farms the fields, for cells that lie bare
     * @param farmBuilding the plots, for one laid out and not built
     * @param carried what a resident carries; empty for one with no body to read
     */
    VillagerHoeWishes(
        final VillagerFarmWorkCoordinator farms,
        final VillagerFarmBuilding farmBuilding,
        final Function<ActorId, Map<ItemKey, Integer>> carried
    ) {
        this.farms = Objects.requireNonNull(farms, "farms");
        this.farmBuilding = Objects.requireNonNull(farmBuilding, "farmBuilding");
        this.carried = Objects.requireNonNull(carried, "carried");
    }

    /**
     * Looks at each village once a check is due.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     */
    void tick(final long currentTick, final VillagerResidentCapture capture) {
        if (!capture.complete() || currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        this.wishers.clear();
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            if (this.farms.fieldCounts(key, village.world()).trampled() == 0 && !this.farmBuilding.plotToTill(key)) {
                continue;
            }
            capture.residents().stream()
                .filter(view -> view.villageKey().equals(key) && !VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId())
                    && VillagerFarmWorkCoordinator.farms(view, capture))
                .filter(view -> {
                    final Map<ItemKey, Integer> held = this.carried.apply(view.actorId());
                    return VillagerFarmBuilding.HOES.stream().noneMatch(hoe -> held.getOrDefault(hoe, 0) > 0);
                })
                .forEach(view -> this.wishers.add(view.actorId()));
        }
    }

    /**
     * @param actorId a resident
     * @return its need for a hoe, empty for anyone but a stand-in farmer with ground to till and no hoe
     */
    List<VillagerWish> wishes(final ActorId actorId) {
        return this.wishers.contains(actorId)
            ? List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL, VillagerFarmBuilding.HOES, 1, 0,
                "whoever farms needs a hoe to till its village's ground"))
            : List.of();
    }

    /** Forgets every wish; the next check finds them again. */
    void stop() {
        this.wishers.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }
}
