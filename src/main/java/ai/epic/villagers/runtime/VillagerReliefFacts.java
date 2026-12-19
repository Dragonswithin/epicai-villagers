package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/**
 * A village's counts for relief by trader ({@link VillagerReliefRule.Village}): who of it is hungry, what its chests and
 * its residents' pockets hold, what its fields grow and how many trees it knows to fell; and whether fresh food observations alone establish
 * that it is in famine ({@link #famine}), for the famine hunt. Reads the owners that know each count each time it is
 * asked. {@link #of} uses the current available material totals for each resident; {@link #famine} also verifies the
 * observed actor identity. The runtime host composes it and hands {@link #of} to the travelling traders. Server-thread only.
 *
 * <p>{@link #of} marks a village "not read" until its storage is catalogued and every chest of it read, and until its
 * trees were surveyed: {@link VillagerChestReads#whole} is true for a village with no catalogued chest, whose contents
 * are then empty, and the count of trees is zero before the first tree page, so at a start a village holding 250 logs
 * read as one with no wood, no hoe and no tree (live 2026-11-29 on the test server). A village not read is not judged for relief
 * ({@link VillagerReliefRule.Village#read}). {@link #famine} keeps its own rule, a village with no chest included.</p>
 */
final class VillagerReliefFacts {
    private final Supplier<Set<ActorId>> hungry;
    private final InventoryService inventory;
    private final VillagerChestReads chests;
    private final java.util.function.BiFunction<String, org.bukkit.World, VillagerFarmWorkCoordinator.FieldCounts> fields;
    private final ToIntFunction<String> trees;
    private final java.util.function.Predicate<String> treesSurveyed;

    /**
     * @param hungry the residents at the edge of starving or starving with nothing to eat
     * @param inventory Core inventory, for what residents carry
     * @param chests what a village's chests hold, and whether they were all read
     * @param fields a village's field counts in its world ({@link VillagerFarmWorkCoordinator#fieldCounts})
     * @param trees how many trees a village knows to fell
     * @param treesSurveyed whether a village's trees were surveyed yet; before that {@code trees} answers zero for "not
     *     read" ({@link VillagerForestWorkCoordinator#treesSurveyed})
     */
    VillagerReliefFacts(
        final Supplier<Set<ActorId>> hungry, final InventoryService inventory, final VillagerChestReads chests,
        final java.util.function.BiFunction<String, org.bukkit.World, VillagerFarmWorkCoordinator.FieldCounts> fields,
        final ToIntFunction<String> trees, final java.util.function.Predicate<String> treesSurveyed
    ) {
        this.hungry = Objects.requireNonNull(hungry, "hungry");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.chests = Objects.requireNonNull(chests, "chests");
        this.fields = Objects.requireNonNull(fields, "fields");
        this.trees = Objects.requireNonNull(trees, "trees");
        this.treesSurveyed = Objects.requireNonNull(treesSurveyed, "treesSurveyed");
    }

    /**
     * @param key village cluster key
     * @param capture the resident capture
     * @return the village's counts for relief by trader; its chests count as read only when at least one is catalogued
     *     and all are read, and its trees as read only once surveyed
     */
    VillagerReliefRule.Village of(final String key, final VillagerResidentCapture capture) {
        final Set<ActorId> hungryNow = new HashSet<>(this.hungry.get());
        final List<VillagerResidentView> residents = capture.residents().stream().filter(view -> view.villageKey().equals(key)).toList();
        int food = 0;
        int seed = 0;
        int wood = 0;
        int hoes = 0;
        boolean lackHoe = false;
        for (VillagerResidentView view : residents) {
            final Map<ItemKey, Integer> carries = this.inventory.aggregateCounts(view.actorId()).value().orElse(Map.of());
            food += VillagerNeedsPolicy.FOODS.stream().mapToInt(item -> carries.getOrDefault(item, 0)).sum();
            seed += carries.entrySet().stream().filter(entry -> VillagerReliefRule.seed(entry.getKey())).mapToInt(Map.Entry::getValue).sum();
            // Only wood a resident could spare counts: the planks it keeps to shut its door are not the village's wood (live
            // 2026-11-15: Sandwall, with no log for its carpenter's orders nor its miner's pickaxe, was told it lacked no wood).
            wood += spareWood(view.professionId(), carries);
            hoes += carries.entrySet().stream().filter(entry -> entry.getKey().value().endsWith("_hoe")).mapToInt(Map.Entry::getValue).sum();
            lackHoe |= VillagerFarmWorkCoordinator.farms(view, capture)
                && VillagerFarmBuilding.HOES.stream().noneMatch(hoe -> carries.getOrDefault(hoe, 0) > 0);
        }
        final VillagerResidentCapture.Village village = capture.villages().get(key);
        final VillagerFarmWorkCoordinator.FieldCounts fields = this.fields.apply(key, village == null ? null : village.world());
        // Not read, never empty: no chest catalogued yet is not "its chests hold nothing".
        final int[] unreadOfAll = this.chests.counts(key);
        return new VillagerReliefRule.Village(residents.size(), (int) residents.stream().filter(view -> hungryNow.contains(view.actorId())).count(),
            unreadOfAll[1] > 0 && unreadOfAll[0] == 0, this.chests.contents(key), food, seed, fields.sown() + fields.ripe(), lackHoe, wood, hoes,
            this.trees.applyAsInt(key), this.treesSurveyed.test(key));
    }

    /**
     * @param key village cluster key
     * @param capture the resident capture
     * @return whether the village is in famine: someone of it starves or is at the edge, its chests, all read, hold no
     *     food, and nobody carries any
     */
    boolean famine(final String key, final VillagerResidentCapture capture) {
        if (!capture.complete()) return false;
        final Set<ActorId> hungryNow = this.hungry.get();
        if (hungryNow.isEmpty()) return false;
        final var residents = capture.residents().stream().filter(view -> view.villageKey().equals(key)).toList();
        if (residents.stream().noneMatch(view -> hungryNow.contains(view.actorId()))) return false;
        for (var resident : residents) {
            final var pocket = this.inventory.snapshot(resident.actorId()).value();
            if (pocket.isEmpty() || !pocket.get().actorId().equals(resident.actorId())
                || hasFood(pocket.get().aggregateCounts())) return false;
        }
        return this.chests.ifRead(key, () -> !hasFood(this.chests.contents(key)));
    }

    /**
     * Of the logs and planks, only a member of the barricade family is kept for any role wish.
     * Each such key is limited separately by the same pocket's door reserve. Dirt can cover the
     * reserve and leave every carried plank available. A later look reads a new pocket.
     */
    static int spareWood(final String profession, final Map<ItemKey, Integer> carried) {
        int spare = 0;
        int doorLimit = -1;
        for (var entry : carried.entrySet()) {
            final ItemKey item = entry.getKey();
            final int amount = entry.getValue();
            if (amount == 0 || !VillagerReliefRule.wood(item)) {
                continue;
            }
            if (VillagerNeedsPolicy.BARRICADE_BLOCKS.contains(item)) {
                if (doorLimit < 0) {
                    doorLimit = VillagerNeedsPolicy.spareBarricadeLimit(profession, carried);
                }
                spare += Math.min(amount, doorLimit);
            } else {
                spare += amount;
            }
        }
        return spare;
    }

    private static boolean hasFood(Map<ItemKey, Integer> contents) {
        return VillagerNeedsPolicy.FOODS.stream().anyMatch(item -> contents.getOrDefault(item, 0) > 0);
    }
}
