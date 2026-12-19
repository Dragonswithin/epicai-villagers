package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Keeps a village's crafter asking for the raw materials of its guards' gear that only a mob
 * drops, so they are gathered whenever they turn up (guards arm themselves from
 * what their village makes before a raid).
 *
 * <p>String, feathers and flint come from a spider, a chicken or gravel at any hour, and lie on the
 * ground only minutes, while a crafter's order for a bow or arrows waits on them only while it is
 * open ({@link VillagerCrafting}). So while a guard of the village wants a bow or crossbow, the
 * village's crafter of a crafting role (the first by actor id; a baker and a stand-in make no gear)
 * keeps a standing {@code NEED} for {@link #STRING_KEPT} string, and while a guard wants arrows,
 * for {@link #FEATHERS_KEPT} feathers and {@link #FLINT_KEPT} flint. A need is listed only while
 * the crafter carries fewer. {@link VillagerGleaning} has any resident of the village pick up
 * what a neighbour needs, and {@link VillagerGifts} hands it over. {@link #update} recomputes the
 * needs from the capture each crafting check; pure apart from the reads it is given.
 * Server-thread only.</p>
 */
final class VillagerGearMaterials {
    /** String a crafter keeps for a bow. */
    static final int STRING_KEPT = 3;
    /** Feathers a crafter keeps for arrows. */
    static final int FEATHERS_KEPT = 4;
    /** Flint a crafter keeps for arrows. */
    static final int FLINT_KEPT = 4;
    private static final ItemKey BOW = new ItemKey("minecraft:bow");
    private static final ItemKey ARROW = new ItemKey("minecraft:arrow");

    private Map<ActorId, List<VillagerWish>> needs = Map.of();

    /**
     * Recomputes each village crafter's standing needs.
     *
     * @param capture the resident capture
     * @param wishes each resident's wishlist
     * @param carried the selected crafter's available quantities, read only for a village whose guards request gear
     */
    void update(
        final VillagerResidentCapture capture,
        final Function<ActorId, ApiResult<List<VillagerWish>>> wishes,
        final Function<ActorId, Map<ItemKey, Integer>> carried
    ) {
        final Map<ActorId, List<VillagerWish>> next = new HashMap<>();
        for (String villageKey : capture.villages().keySet()) {
            final List<VillagerResidentView> village = capture.residents().stream()
                .filter(view -> view.villageKey().equals(villageKey))
                .toList();
            final Optional<VillagerResidentView> crafter = village.stream()
                .filter(view -> VillagerCraftingRules.CRAFTER_ROLES.contains(view.professionId())
                    && !VillagerCraftingRules.BAKER_ROLE.equals(view.professionId()))
                .min(Comparator.comparing(view -> view.actorId().toString()));
            if (crafter.isEmpty()) {
                continue;
            }
            boolean bow = false;
            boolean arrows = false;
            for (VillagerResidentView guard : village) {
                if (!VillagerRolePolicyCatalog.isGuardRole(guard.professionId())) {
                    continue;
                }
                for (VillagerWish wish : wishes.apply(guard.actorId()).value().orElse(List.of())) {
                    bow |= wish.purpose() == VillagerWishPurpose.WEAPON && wish.accepted().contains(BOW);
                    arrows |= wish.purpose() == VillagerWishPurpose.AMMUNITION && wish.accepted().contains(ARROW);
                }
            }
            if (!bow && !arrows) {
                continue;
            }
            final Map<ItemKey, Integer> held = carried.apply(crafter.orElseThrow().actorId());
            final List<VillagerWish> wanted = new ArrayList<>();
            if (bow) {
                need(wanted, held, "minecraft:string", STRING_KEPT, "a crafter keeps string for a guard's bow");
            }
            if (arrows) {
                need(wanted, held, "minecraft:feather", FEATHERS_KEPT, "a crafter keeps feathers for a guard's arrows");
                need(wanted, held, "minecraft:flint", FLINT_KEPT, "a crafter keeps flint for a guard's arrows");
            }
            if (!wanted.isEmpty()) {
                next.put(crafter.orElseThrow().actorId(), List.copyOf(wanted));
            }
        }
        this.needs = Map.copyOf(next);
    }

    /**
     * @param actorId a resident
     * @return its standing needs, empty unless it is a village's crafter whose guards want gear
     */
    List<VillagerWish> needs(final ActorId actorId) {
        return this.needs.getOrDefault(actorId, List.of());
    }

    /** Forgets every standing need. */
    void clear() {
        this.needs = Map.of();
    }

    private static void need(
        final List<VillagerWish> wanted,
        final Map<ItemKey, Integer> held,
        final String item,
        final int kept,
        final String reason
    ) {
        final ItemKey key = new ItemKey(item);
        final int carried = held.getOrDefault(key, 0);
        if (carried < kept) {
            wanted.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(key), kept, carried, reason));
        }
    }
}
