package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decides which seed a farmer plants and how much harvest it stores, from the counts Core
 * reports for its inventory.
 *
 * <p>A cell is replanted with the crop it just bore when the farmer carries that seed, and
 * otherwise with the seed it carries most. Harvest is stored once the surplus reaches
 * {@link #DEPOSIT_THRESHOLD}: every crop item above a {@link #SEED_RESERVE} of each item that is
 * also a seed (wheat seeds, carrots, potatoes, beetroot seeds), so the farmer keeps enough to
 * replant, and above a {@link #WHEAT_RESERVE} of wheat, so it can bake. Pure and Bukkit-free.</p>
 */
final class VillagerFarmProduce {
    /**
     * Surplus crop items a farmer carries before it walks to the village storage: a small field's
     * harvest, so the storehouse and the baker get wheat (64 kept it all in the farmer's pockets).
     */
    static final int DEPOSIT_THRESHOLD = 16;
    /** Items of each seed a farmer keeps when it stores its harvest. */
    static final int SEED_RESERVE = 32;
    /**
     * Wheat a farmer keeps when it stores its harvest, three loaves' worth: a village without a
     * baker has its crop farmer bake (live 2026-10-28: farmers stored all their wheat and then
     * wished for it back, and 122 bread orders were dropped for want of wheat).
     */
    static final int WHEAT_RESERVE = 9;
    private static final ItemKey WHEAT = new ItemKey("minecraft:wheat");

    private VillagerFarmProduce() {
    }

    /**
     * Chooses the seed for one open cell.
     *
     * @param previous the crop the cell bore this session, or null
     * @param counts carried items by key
     * @return the seed to hold and plant, or empty when the farmer carries none
     */
    static Optional<ItemKey> chooseSeed(final VillagerCropKind previous, final Map<ItemKey, Integer> counts) {
        if (previous != null && counts.getOrDefault(previous.seed(), 0) > 0) {
            return Optional.of(previous.seed());
        }
        return Arrays.stream(VillagerCropKind.values())
            .map(VillagerCropKind::seed)
            .filter(seed -> counts.getOrDefault(seed, 0) > 0)
            .max(Comparator.comparingInt(seed -> counts.getOrDefault(seed, 0)));
    }

    /**
     * Lists the carried crop items above the seed reserve.
     *
     * @param counts carried items by key
     * @return item to amount for every crop item with a surplus, in crop order
     */
    static Map<ItemKey, Integer> surplus(final Map<ItemKey, Integer> counts) {
        final Set<ItemKey> seeds = new HashSet<>();
        final Set<ItemKey> produce = new LinkedHashSet<>();
        for (VillagerCropKind crop : VillagerCropKind.values()) {
            seeds.add(crop.seed());
            produce.addAll(crop.produce());
        }
        final Map<ItemKey, Integer> surplus = new LinkedHashMap<>();
        for (ItemKey item : produce) {
            final int extra = counts.getOrDefault(item, 0)
                - (seeds.contains(item) ? SEED_RESERVE : WHEAT.equals(item) ? WHEAT_RESERVE : 0);
            if (extra > 0) {
                surplus.put(item, extra);
            }
        }
        return surplus;
    }

    /**
     * Reports whether the surplus is worth a walk to the storage.
     *
     * @param surplus result of {@link #surplus}
     * @return true once the total reaches {@link #DEPOSIT_THRESHOLD}
     */
    static boolean worthStoring(final Map<ItemKey, Integer> surplus) {
        return surplus.values().stream().mapToInt(Integer::intValue).sum() >= DEPOSIT_THRESHOLD;
    }
}
