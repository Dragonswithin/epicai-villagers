package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Reuses role reserves and current work wishes; keeps food available to the village before optional storage. */
final class VillagerPersonalStorageGoods {
    record Choice(ContainerTransferDirection direction, ItemKey item, int amount) { }
    private VillagerPersonalStorageGoods() { }

    static Optional<Choice> choose(String profession, Map<ItemKey, Integer> available,
                                  Map<ItemKey, Integer> personal, List<VillagerWish> wishes, boolean villageNeedsFood, Set<ItemKey> reserved) {
        for (var wish : wishes) {
            for (var item : wish.accepted()) {
                int amount = Math.min(wish.missing(), personal.getOrDefault(item, 0));
                if (amount > 0) return Optional.of(new Choice(ContainerTransferDirection.WITHDRAW, item, Math.min(64, amount)));
            }
        }
        return available.keySet().stream().sorted(Comparator.comparing(ItemKey::value))
            .filter(item -> !item.equals(VillagerPersonalStorageClaims.CHEST))
            .filter(item -> !reserved.contains(item))
            .filter(item -> !villageNeedsFood || !VillagerNeedsPolicy.FOODS.contains(item))
            .filter(item -> wishes.stream().noneMatch(wish -> wish.accepted().contains(item)))
            .map(item -> new Choice(ContainerTransferDirection.DEPOSIT, item,
                Math.min(64, VillagerNeedsPolicy.spare(profession, available, item))))
            .filter(choice -> choice.amount() > 0).findFirst();
    }
}
