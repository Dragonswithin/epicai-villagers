package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.plan.VillagerGroundBlocks;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.function.ToIntBiFunction;
import java.util.function.ToIntFunction;

/**
 * One village's complete chest observation during a single server-thread repair decision.
 * The chest reader verifies that every catalogued chest is loaded before reading contents.
 * Carried material is added only to the carried-fill calculation. Its count never authorizes
 * a withdrawal. Each eligible block's cap uses the whole group, including goods that cannot
 * themselves fill the pit. Chest choices and quantity queries share the same complete shelf's group
 * totals. A carried-material check adds only the current carrier's goods to that calculation. The owner
 * discards this object after advancing work or settling a cell.
 */
final class VillagerPitFillStock implements VillagerGroundDamage.Fill {
    private final Supplier<Optional<Map<ItemKey,Integer>>> contents;
    private final ToIntBiFunction<Map<ItemKey,Integer>,ItemKey> over;
    private final Function<Map<ItemKey,Integer>,ToIntFunction<ItemKey>> groupShelf;
    private final IntSupplier kept;
    private Map<ItemKey,Integer> observed;
    private ToIntFunction<ItemKey> shelfSurplus;

    private VillagerPitFillStock(Supplier<Optional<Map<ItemKey,Integer>>> contents,
            ToIntBiFunction<Map<ItemKey,Integer>,ItemKey> over, Function<Map<ItemKey,Integer>,ToIntFunction<ItemKey>> groupShelf,
            IntSupplier kept) {
        this.contents = contents;
        this.over = over;
        this.groupShelf = groupShelf;
        this.kept = kept;
    }

    /** Uses the same all-loaded gate for chest selection, carried eligibility and quantity. */
    static VillagerPitFillStock observe(String village, VillagerChestReads chests,
            ToIntBiFunction<Map<ItemKey,Integer>,ItemKey> over, Function<Map<ItemKey,Integer>,ToIntFunction<ItemKey>> groupShelf,
            IntSupplier kept) {
        return new VillagerPitFillStock(() -> chests.ifRead(village,() -> Optional.of(chests.contents(village))),over,groupShelf,kept);
    }

    private Optional<Map<ItemKey,Integer>> read() {
        if (observed == null) contents.get().ifPresent(complete -> observed = Map.copyOf(complete));
        return Optional.ofNullable(observed);
    }

    @Override public Optional<String> chest() {
        return read().flatMap(stock -> VillagerGroundBlocks.fill(stock, surplus(stock), kept.getAsInt()));
    }

    private ToIntFunction<ItemKey> surplus(Map<ItemKey,Integer> shelf) {
        if (shelfSurplus == null) shelfSurplus = groupShelf.apply(shelf);
        return shelfSurplus;
    }

    @Override public Optional<String> carried(Map<ItemKey,Integer> carried) {
        return read().flatMap(stock -> {
            var combined = new HashMap<>(stock);
            carried.forEach((item,amount) -> combined.merge(item,amount,Integer::sum));
            int reserve = kept.getAsInt();
            return carried.keySet().stream()
                .filter(item -> available(combined,item,reserve) > 0)
                .sorted(Comparator.comparingInt((ItemKey item) -> carried.get(item)).reversed().thenComparing(ItemKey::value))
                .findFirst().map(ItemKey::value);
        });
    }

    @Override public int spare(ItemKey item) {
        return read().map(stock -> VillagerGroundBlocks.availableFill(item, stock.getOrDefault(item, 0),
            () -> surplus(stock).applyAsInt(item), kept.getAsInt())).orElse(0);
    }

    private int available(Map<ItemKey,Integer> stock,ItemKey item,int reserve) {
        return VillagerGroundBlocks.availableFill(item, stock.getOrDefault(item, 0), () -> over.applyAsInt(stock, item), reserve);
    }
}
