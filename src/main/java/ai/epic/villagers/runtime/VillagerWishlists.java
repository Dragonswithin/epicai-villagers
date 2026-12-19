package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Keeps each resident's wishlist: what it wants and needs and does not carry (
 * residents start with nothing, ask each other for what they lack, and EpicAI-Minds reads the
 * list).
 *
 * <p>Every {@link #REFRESH_TICKS} each resident in the latest complete capture has its available
 * material counts read through {@link InventoryService#aggregateCounts} and its wishes worked out by
 * {@link VillagerNeedsPolicy} from its role and what it carries. A resident whose inventory
 * cannot be read keeps its previous list; one no longer captured is forgotten. A crafter's
 * materials for its order ({@code VillagerCrafting#wishes}) and a miner's torches for its stair
 * ({@code VillagerQuarry#wishes}), through {@code extras}, join its needs
 * when its list is read, so they show at once and leave with the order.
 * Surplus bread, guest beds and optional cakes read the personal food need from that same
 * refreshed list. Cakes require a positive observation for every resident in their village.
 * A busy baker checks the observed role wishes for hunger and a sheltering guard's first sword. Only
 * these role needs can affect that decision; work providers still supply the general wishlist.
 * When only a hoe, pickaxe or furnace could displace a craft order, the host omits work providers
 * whose wishes cannot match those needs. Ground repair reads only the role-owned barricade wish. {@link #wishes}
 * answers the public resident service ({@code VillagerResidentService.wishlist}). Lists live in
 * memory; a restart works them out again on the first refresh. Server-thread only.</p>
 */
public final class VillagerWishlists {
    static final long REFRESH_TICKS = 200L;

    private final InventoryService inventory;
    private final Predicate<ActorId> resident;
    private final BiFunction<ActorId, Boolean, List<VillagerWish>> extras;
    private final Map<ActorId, List<VillagerWish>> wishes = new HashMap<>();
    private long nextRefreshTick = Long.MIN_VALUE;
    private boolean refreshed;

    /**
     * Creates the owner.
     *
     * @param inventory Core inventory service for what each resident carries
     * @param resident whether an actor is a recorded Villagers resident
     */
    public VillagerWishlists(final InventoryService inventory, final Predicate<ActorId> resident) {
        this(inventory, resident, actorId -> List.of());
    }

    /**
     * Creates the owner with needs that come from outside the resident's role.
     *
     * @param inventory Core inventory service for what each resident carries
     * @param resident whether an actor is a recorded Villagers resident
     * @param extras further needs of a resident, such as a crafter's materials
     */
    public VillagerWishlists(
        final InventoryService inventory,
        final Predicate<ActorId> resident,
        final Function<ActorId, List<VillagerWish>> extras
    ) {
        this(inventory, resident, (actor, earlierOnly) -> extras.apply(actor));
        Objects.requireNonNull(extras, "extras");
    }

    /** The host can omit unrelated job wishes when the caller examines only its first three craft ranks. */
    VillagerWishlists(final InventoryService inventory, final Predicate<ActorId> resident,
                      final BiFunction<ActorId, Boolean, List<VillagerWish>> extras) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.resident = Objects.requireNonNull(resident, "resident");
        this.extras = Objects.requireNonNull(extras, "extras");
    }

    /**
     * Refreshes every captured resident's wishes once a refresh is due.
     *
     * @param currentTick server tick
     * @param capture the latest capture
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture) {
        if (!capture.complete() || currentTick < this.nextRefreshTick) {
            return;
        }
        this.nextRefreshTick = currentTick + REFRESH_TICKS;
        final Set<ActorId> captured = new HashSet<>();
        for (VillagerResidentView view : capture.residents()) {
            captured.add(view.actorId());
            this.inventory.aggregateCounts(view.actorId()).value()
                .ifPresent(carried -> this.wishes.put(
                    view.actorId(), VillagerNeedsPolicy.wishes(view.professionId(), carried)
                ));
        }
        this.wishes.keySet().retainAll(captured);
        this.refreshed = true;
    }

    /** The normal work providers report tools and materials. Only the role policy reports a need to eat. */
    boolean needsFood(final ActorId actorId) {
        return hasFoodNeed(this.wishes.getOrDefault(actorId, List.of()));
    }

    /** Cake requires an observed role list without a missing meal. The host's job suppliers
     * report material, tool and light requests, including edible items needed for building. */
    boolean foodNeedsCovered(final ActorId actorId) {
        final var observed = this.wishes.get(actorId);
        return observed != null && !hasFoodNeed(observed);
    }

    static boolean hasFoodNeed(final List<VillagerWish> wishes) {
        return wishes.stream().anyMatch(wish -> wish.kind() == VillagerWishKind.NEED
            && wish.purpose() == VillagerWishPurpose.FOOD && wish.missing() > 0);
    }

    /**
     * Reports a resident's wishes.
     *
     * @param actorId Core actor identity
     * @return its wishes, needs first; {@code NOT_FOUND} ({@code resident_not_found}) for a
     *     non-resident, or {@code UNAVAILABLE} before the first refresh
     *     ({@code resident_capture_incomplete}) or for a resident with no observed body
     *     ({@code resident_not_observed})
     */
    public ApiResult<List<VillagerWish>> wishes(final ActorId actorId) {
        return wishes(actorId, false);
    }

    /** Original ordered role wishes from the latest successful body observation, including food and guard weapons. */
    ApiResult<List<VillagerWish>> observedRoleWishes(final ActorId actorId) {
        final List<VillagerWish> found = this.wishes.get(actorId);
        return found == null ? this.unobserved(actorId) : ApiResult.success(found);
    }

    /** Candidates for the first three craft passes. Their original NEED order is preserved; the selector filters ranks. */
    ApiResult<List<VillagerWish>> earlierCraftNeeds(final ActorId actorId) {
        return wishes(actorId, true);
    }

    private ApiResult<List<VillagerWish>> wishes(final ActorId actorId, final boolean earlierOnly) {
        final List<VillagerWish> found = this.wishes.get(actorId);
        if (found != null) {
            final List<VillagerWish> extra = this.extras.apply(actorId, earlierOnly);
            if (extra.isEmpty()) {
                return ApiResult.success(found);
            }
            if (earlierOnly) {
                // The selector skips every WANT in these passes. Preserve the order among the NEEDs.
                final var candidates = new java.util.ArrayList<VillagerWish>(found.size() + extra.size());
                candidates.addAll(found);
                candidates.addAll(extra);
                return ApiResult.success(List.copyOf(candidates));
            }
            final List<VillagerWish> merged = new java.util.ArrayList<>();
            found.stream().filter(wish -> wish.kind() == ai.epic.villagers.api.VillagerWishKind.NEED).forEach(merged::add);
            merged.addAll(extra);
            found.stream().filter(wish -> wish.kind() != ai.epic.villagers.api.VillagerWishKind.NEED).forEach(merged::add);
            return ApiResult.success(List.copyOf(merged));
        }
        return this.unobserved(actorId);
    }

    private ApiResult<List<VillagerWish>> unobserved(final ActorId actorId) {
        if (!this.resident.test(actorId)) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "resident_not_found", "The actor is not a Villagers resident.");
        }
        return this.refreshed
            ? ApiResult.failure(ApiOutcome.UNAVAILABLE, "resident_not_observed", "The resident has no observed body.")
            : ApiResult.failure(ApiOutcome.UNAVAILABLE, "resident_capture_incomplete", "No wishlist refresh has run yet.");
    }

    /**
     * Sums this capture's actual village members' barricade wants. Only the role policy produces
     * this wish. Current job needs stay in the merged public wishlist, including ground repair's
     * own chest-dependent material demand. Missing or unobserved role lists contribute zero.
     */
    int missingDoorBlocks(final String village, final VillagerResidentCapture capture) {
        int missing = 0;
        for (VillagerResidentView view : capture.residents()) {
            if (village.equals(view.villageKey())) {
                for (VillagerWish wish : this.wishes.getOrDefault(view.actorId(), List.of())) {
                    if (VillagerNeedsPolicy.doorBlocks(wish)) missing += wish.missing();
                }
            }
        }
        return missing;
    }

    /** Forgets every list. */
    public void stop() {
        this.wishes.clear();
        this.nextRefreshTick = Long.MIN_VALUE;
        this.refreshed = false;
    }
}
