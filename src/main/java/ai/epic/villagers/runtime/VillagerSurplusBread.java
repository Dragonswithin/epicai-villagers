package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.ToIntBiFunction;

/**
 * Decides when a village's baker bakes its spare wheat into bread for the village's chests, for {@link VillagerCrafting},
 * which bakes and stores it (Minds, as director, 2026-11-15: Greenhollow held 206 wheat while its baker baked only for
 * a resident's need, so a village could be hungry beside its own grain).
 *
 * <p>The baker is whoever bakes the village's bread ({@code VillagerCrafting} says who: its baker, else its farmer or that
 * farmer's stand-in). It bakes {@link #BATCH} loaves at most at a time, and only while nobody of its village has a food
 * need in its current personal wishlist (a need comes first, and is baked as an ordinary order), while the chests hold more wheat than
 * {@link #wheatKept} (a loaf's worth for every resident, kept for those ordinary orders), and while the chests have room
 * for bread under the storage cap ({@code VillagerStorehouseStock}). Bread it carries beyond its own keep of
 * {@link VillagerNeedsPolicy#FOOD_WANTED} goes into a chest ({@link #stores}). Only wheat the village holds is baked:
 * nothing is given. Reads only; no state. Server-thread only.</p>
 */
final class VillagerSurplusBread {
    static final ItemKey BREAD = new ItemKey("minecraft:bread");
    static final ItemKey WHEAT = VillagerReliefRule.WHEAT;
    /** Loaves one bake makes at most. */
    static final int BATCH = 4;

    private ToIntBiFunction<VillagerResidentView, ItemKey> stock = (view, item) -> 0;
    private Predicate<VillagerResidentView> breadRoom = view -> false;
    private Predicate<ActorId> needsFood = actor -> false;

    /** Installs the chest quantity and capacity reads and the current personal food veto together. */
    void supplies(final ToIntBiFunction<VillagerResidentView, ItemKey> stock,
                  final Predicate<VillagerResidentView> breadRoom, final Predicate<ActorId> needsFood) {
        this.stock = Objects.requireNonNull(stock, "stock");
        this.breadRoom = Objects.requireNonNull(breadRoom, "breadRoom");
        this.needsFood = Objects.requireNonNull(needsFood, "needsFood");
    }

    /**
     * @param residents how many residents a village has
     * @return the wheat its chests keep for its residents' ordinary bread orders: a loaf's worth each
     */
    static int wheatKept(final int residents) {
        return residents * VillagerReliefRule.WHEAT_PER_LOAF;
    }

    /**
     * How many loaves a baker bakes for its village's chests now.
     *
     * @param baker a resident that bakes its village's bread
     * @param capture the resident capture
     * @param carried what the baker carries
     * @return the loaves, empty while a food need waits, the wheat is at its keep, the chests are full or it carries enough
     */
    Optional<Integer> bake(
        final VillagerResidentView baker, final VillagerResidentCapture capture, final Map<ItemKey, Integer> carried
    ) {
        if (carried.getOrDefault(BREAD, 0) >= VillagerNeedsPolicy.FOOD_WANTED + BATCH || !this.breadRoom.test(baker)) {
            return Optional.empty();
        }
        final List<VillagerResidentView> village = capture.residents().stream()
            .filter(view -> view.villageKey().equals(baker.villageKey())).toList();
        final boolean needWaits = village.stream().anyMatch(view -> this.needsFood.test(view.actorId()));
        final int spare = this.stock.applyAsInt(baker, WHEAT) - wheatKept(village.size());
        if (needWaits || spare < VillagerReliefRule.WHEAT_PER_LOAF) {
            return Optional.empty();
        }
        return Optional.of(Math.min(BATCH, spare / VillagerReliefRule.WHEAT_PER_LOAF));
    }

    /**
     * @param baker a resident that bakes its village's bread
     * @param carried what it carries
     * @return whether it puts a loaf into a chest now: it carries more than its own keep and the chests have room
     */
    boolean stores(final VillagerResidentView baker, final Map<ItemKey, Integer> carried) {
        return carried.getOrDefault(BREAD, 0) > VillagerNeedsPolicy.FOOD_WANTED && this.breadRoom.test(baker);
    }
}
