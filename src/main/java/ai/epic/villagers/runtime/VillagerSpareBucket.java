package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.ToIntBiFunction;

/**
 * Decides when a village keeps one spare bucket in its chests, for {@link VillagerCrafting}, which makes and stores
 * it (the maintainer through Minds, 2026-11-12: "Iron will be a great trade irem"; a village with no iron of its own buys its
 * bucket from one that has).
 *
 * <p>The keeper is the village's crafter of a crafting role other than the baker with the lowest actor id; a
 * village with only a stand-in crafter keeps no spare. While the village's chests hold no bucket, full or empty,
 * and hold the {@link #INGOTS} iron ingots for one or the keeper carries them, the keeper has a {@code NEED} for a
 * bucket ({@link #wish}), which it takes as its own crafting order like any neighbour's. Once it carries a bucket
 * and every neighbour's observed wishes show no bucket need (handovers fill needs first), the bucket is to be put
 * in a chest ({@link #stores}). From there the storehouse hands it to a farmer that needs it and a trader takes it
 * abroad, and the next is made. After a bucket was stored ({@link #stored}) the village is left alone for
 * {@link #AFTER_STORING_TICKS}, since the chests' count is read only every
 * {@code VillagerStorehouseStock.REFRESH_TICKS} and would show none for a moment.</p>
 *
 * <p>The need is one a trader may also fill abroad, as any need is. Reads only; state is the rest after a storing,
 * in memory. The host reports unread storage with a positive sentinel, which cannot satisfy the
 * empty-stock checks. Server-thread only.</p>
 */
final class VillagerSpareBucket {
    static final ItemKey BUCKET = new ItemKey("minecraft:bucket");
    static final ItemKey WATER_BUCKET = new ItemKey("minecraft:water_bucket");
    static final ItemKey IRON_INGOT = new ItemKey("minecraft:iron_ingot");
    /** Iron ingots one bucket takes. */
    static final int INGOTS = 3;
    /** How long a village is left alone after its spare bucket was put in a chest. */
    static final long AFTER_STORING_TICKS = 600L;

    private ToIntBiFunction<VillagerResidentView, ItemKey> stock = (view, item) -> 0;
    private final Map<String, Long> restUntil = new HashMap<>();

    /** @param stock how many of an item the chests of a resident's village hold */
    void stock(final ToIntBiFunction<VillagerResidentView, ItemKey> stock) {
        this.stock = Objects.requireNonNull(stock, "stock");
    }

    /**
     * Reports the keeper's need for the spare bucket.
     *
     * @param crafter a crafter
     * @param capture the capture every coordinator reads
     * @param carried what the crafter carries
     * @param currentTick server tick
     * @return the need, empty for anyone but the keeper, once it carries a bucket, and while the village has a bucket
     *     or no iron for one
     */
    Optional<VillagerWish> wish(
        final VillagerResidentView crafter,
        final VillagerResidentCapture capture,
        final Map<ItemKey, Integer> carried,
        final long currentTick
    ) {
        if (carried.getOrDefault(BUCKET, 0) > 0 || !this.lacking(crafter, capture, currentTick)
            || this.stock.applyAsInt(crafter, IRON_INGOT) < INGOTS - carried.getOrDefault(IRON_INGOT, 0)) {
            return Optional.empty();
        }
        return Optional.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(BUCKET), 1, 0,
            "a crafter keeps one spare bucket in its village's chests"));
    }

    /**
     * Whether the keeper puts the bucket it carries into a chest now.
     *
     * @param crafter a crafter
     * @param capture the capture every coordinator reads
     * @param carried what the crafter carries
     * @param wishes each resident's wishlist
     * @param currentTick server tick
     * @return true for the keeper of a village without a bucket in its chests that carries one no neighbour needs
     */
    boolean stores(
        final VillagerResidentView crafter,
        final VillagerResidentCapture capture,
        final Map<ItemKey, Integer> carried,
        final Function<ActorId, ApiResult<List<VillagerWish>>> wishes,
        final long currentTick
    ) {
        return carried.getOrDefault(BUCKET, 0) > 0 && this.lacking(crafter, capture, currentTick)
            && capture.residents().stream()
                .filter(view -> view.villageKey().equals(crafter.villageKey()) && !view.actorId().equals(crafter.actorId()))
                .allMatch(view -> wishes.apply(view.actorId()).value().map(observed -> observed.stream()
                    .noneMatch(wish -> wish.kind() == VillagerWishKind.NEED && wish.missing() > 0
                        && wish.accepted().contains(BUCKET))).orElse(false));
    }

    /** Leaves a village alone for {@link #AFTER_STORING_TICKS}: its spare bucket was just put in a chest. */
    void stored(final String villageKey, final long currentTick) {
        this.restUntil.put(villageKey, currentTick + AFTER_STORING_TICKS);
    }

    /** Forgets every rest. */
    void stop() {
        this.restUntil.clear();
    }

    /** Whether this crafter is its village's keeper and the village's chests hold no bucket. */
    private boolean lacking(final VillagerResidentView crafter, final VillagerResidentCapture capture, final long currentTick) {
        this.restUntil.values().removeIf(until -> until <= currentTick);
        return keeps(crafter) && !this.restUntil.containsKey(crafter.villageKey())
            && capture.residents().stream()
                .filter(view -> view.villageKey().equals(crafter.villageKey()) && keeps(view))
                .map(view -> view.actorId().toString()).min(String::compareTo)
                .filter(crafter.actorId().toString()::equals).isPresent()
            && this.stock.applyAsInt(crafter, BUCKET) == 0
            && this.stock.applyAsInt(crafter, WATER_BUCKET) == 0;
    }

    private static boolean keeps(final VillagerResidentView view) {
        return VillagerCraftingRules.CRAFTER_ROLES.contains(view.professionId()) && !VillagerCraftingRules.BAKER_ROLE.equals(view.professionId());
    }
}
