package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.role.VillagerCraftingRecipes;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/** Checks a farmer's real cake bill and requires an observed, satisfied meal need for every
 * local resident before an optional cake starts or continues. The host supplies that meal
 * decision from {@link VillagerWishlists}; custom crafting sources retain their own wishes. */
final class VillagerFarmCakes {
    static final ItemKey CAKE=new ItemKey("minecraft:cake");
    private VillagerFarmCakes() { }

    /** Preserves the meaning of a supplied full wishlist, including extra food needs and unavailable reads. */
    static Predicate<ActorId> observedMeals(final Function<ActorId, ApiResult<List<VillagerWish>>> wishes) {
        return actor -> wishes.apply(actor).value().map(list -> !VillagerWishlists.hasFoodNeed(list)).orElse(false);
    }

    static boolean ready(final VillagerResidentView farmer, final VillagerResidentCapture capture,
        final Map<ItemKey,Integer> carried, final Predicate<ActorId> mealsCovered) {
        return carried.getOrDefault(CAKE,0)==0 && foodReady(farmer,capture,carried,mealsCovered)
            && VillagerCraftingRecipes.plan(CAKE,carried,true) instanceof VillagerCraftingRecipes.Craft;
    }

    static boolean foodReady(final VillagerResidentView farmer, final VillagerResidentCapture capture,
        final Map<ItemKey,Integer> carried, final Predicate<ActorId> mealsCovered) {
        if(farmer.onDuty()
            || VillagerNeedsPolicy.FOODS.stream().mapToInt(item->carried.getOrDefault(item,0)).sum()<VillagerNeedsPolicy.FOOD_NEEDED) { return false; }
        for(final var neighbour:capture.residents()) {
            if(!neighbour.villageKey().equals(farmer.villageKey())) { continue; }
            if (!mealsCovered.test(neighbour.actorId())) { return false; }
        }
        return true;
    }
}
