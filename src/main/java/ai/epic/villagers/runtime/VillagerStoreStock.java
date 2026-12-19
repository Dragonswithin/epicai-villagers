package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import org.bukkit.World;

/**
 * What a village's storage chests can sell a player, and from which chest each line is fetched, for a
 * {@code SELL_FROM_STORE} request and the store's price list and quote (Villagers API 3.4).
 *
 * <p>The store sells only while every storage chest of the village can be read ({@code store_unread}; none at all,
 * {@code store_none}), and only what lies above what the village keeps ({@link #spare}): what its chests hold less
 * what residents on their way have claimed and what its residents' open needs still lack
 * ({@link VillagerStorehouse#forSale}); food, counted in loaves as relief counts it ({@link VillagerReliefRule}, wheat
 * at three a loaf), above {@link VillagerReliefRule#FOOD_KEPT_PER_RESIDENT} for each resident with what they carry, and
 * none while one of the village starves or is at the edge; seed above {@link VillagerReliefRule#SEED_KEPT} of a kind;
 * saplings above {@link VillagerReliefRule#SAPLINGS_KEPT} and logs above {@link VillagerReliefRule#LOGS_KEPT}, all kinds
 * together; and a hoe only while each of its farmers carries one. Lines asked together share those pools
 * ({@link #pools}, {@code store_short}). A line is fetched only from chests within twelve blocks of the village's height
 * ({@link VillagerFarmSites#MAX_CLIMB}, the maintainer's bound for every errand), nearest the seller first, a stack a transfer
 * ({@link #fetches}, {@code store_out_of_reach}). Reads chests through Paper in loaded chunks; server-thread only.</p>
 */
final class VillagerStoreStock {
    /** Refusal code of a sale beyond what the store spares. */
    static final String STORE_SHORT = "store_short";
    /** Refusal code while a storage chest of the village is not loaded. */
    static final String STORE_UNREAD = "store_unread";
    /** Refusal code for a village with no storage chest. */
    static final String STORE_NONE = "store_none";
    /** Refusal code of a sale whose goods lie only in chests outside the height band. */
    static final String STORE_OUT_OF_REACH = "store_out_of_reach";
    /** Items one transfer takes at most: a stack. */
    static final int MAX_PER_TRANSFER = 64;

    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerStorehouse.ContentsReader contents;
    private final VillagerChestReads chests;
    private final BiFunction<String, VillagerResidentCapture, VillagerReliefRule.Village> villages;
    private final BiFunction<VillagerResidentView, VillagerResidentCapture, Map<ItemKey, Integer>> aboveNeeds;

    /**
     * @param catalog the villages' features, their storage among them
     * @param contents the chest reader
     * @param chests whether a village's chests are all read
     * @param villages a village's relief counts ({@link VillagerReliefFacts#of})
     * @param aboveNeeds what a village's chests hold above claims and its residents' open needs
     *     ({@link VillagerStorehouse#forSale})
     */
    VillagerStoreStock(
        final VillagerVillageFeatureCatalog catalog,
        final VillagerStorehouse.ContentsReader contents,
        final VillagerChestReads chests,
        final BiFunction<String, VillagerResidentCapture, VillagerReliefRule.Village> villages,
        final BiFunction<VillagerResidentView, VillagerResidentCapture, Map<ItemKey, Integer>> aboveNeeds
    ) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.contents = Objects.requireNonNull(contents, "contents");
        this.chests = Objects.requireNonNull(chests, "chests");
        this.villages = Objects.requireNonNull(villages, "villages");
        this.aboveNeeds = Objects.requireNonNull(aboveNeeds, "aboveNeeds");
    }

    /**
     * What the store of a resident's village spares now.
     *
     * @param seller the resident who would sell
     * @param capture the resident capture
     * @return the reading, or why the store cannot be read
     */
    Reading read(final VillagerResidentView seller, final VillagerResidentCapture capture) {
        if (this.catalog.features(seller.villageKey(), VillagerVillageFeatureKind.STORAGE).isEmpty()) {
            return Reading.refused(new VillagerRequestPolicy.Refusal(ApiOutcome.NOT_FOUND, STORE_NONE, "The village has no storage chest."));
        }
        if (!this.chests.whole(seller.villageKey())) {
            return Reading.refused(new VillagerRequestPolicy.Refusal(ApiOutcome.UNAVAILABLE, STORE_UNREAD,
                "A storage chest of the village is not loaded, so what it holds is not known."));
        }
        final VillagerReliefRule.Village village = this.villages.apply(seller.villageKey(), capture);
        final Map<ItemKey, Integer> spare = spare(village, this.aboveNeeds.apply(seller, capture));
        return new Reading(Optional.empty(), spare, foodFloor(village, spare), Optional.of(village));
    }

    /**
     * Rejudges the still-owned result after a native withdrawal. The caller supplies the exact
     * component-confirmed cargo and the current needs computed with that cargo included before
     * allocation. The normal relief inventory view already excludes the seller's reserved cargo.
     * Ordinary chest counts and the public stock listing stay physical.
     */
    Reading withHeldCargo(VillagerResidentView seller, VillagerResidentCapture capture, ExchangeLine held,
                          java.util.function.Supplier<Map<ItemKey,Integer>> aboveNeedsWithCargo) {
        var ordinary = read(seller,capture);
        if (ordinary.refusal().isPresent()) { return ordinary; }
        var now = ordinary.village().orElseThrow();
        var owned = new HashMap<>(now.chests());
        owned.merge(held.item(),held.amount(),Math::addExact);
        var includingCargo = new VillagerReliefRule.Village(now.residents(),now.hungry(),now.chestsRead(),owned,
            now.carriedFood(),now.carriedSeed(),now.growing(),now.farmersLackHoe(),now.carriedWood(),now.carriedHoes(),now.trees(),
            now.treesRead());
        var available = spare(includingCargo,aboveNeedsWithCargo.get());
        return new Reading(Optional.empty(),available,foodFloor(includingCargo,available),Optional.of(includingCargo));
    }

    /**
     * The store's spare from a village's counts and what its chests hold above claims and needs.
     *
     * @param village the village's relief counts
     * @param aboveNeeds what its chests hold above claims and its residents' open needs
     * @return each item it may sell, at most what lies above its keep; items it keeps are left out
     */
    static Map<ItemKey, Integer> spare(final VillagerReliefRule.Village village, final Map<ItemKey, Integer> aboveNeeds) {
        final int loaves = village.hungry() > 0 ? 0 : village.spareLoaves(VillagerReliefRule.FOOD_KEPT_PER_RESIDENT);
        final int logs = pool(village.chests(), VillagerStoreStock::log) - VillagerReliefRule.LOGS_KEPT;
        final int saplings = pool(village.chests(), VillagerStoreStock::sapling) - VillagerReliefRule.SAPLINGS_KEPT;
        final Map<ItemKey, Integer> spare = new HashMap<>();
        for (Map.Entry<ItemKey, Integer> held : aboveNeeds.entrySet()) {
            final ItemKey item = held.getKey();
            final int amount;
            if (VillagerNeedsPolicy.FOODS.contains(item)) {
                amount = Math.min(held.getValue(), loaves);
            } else if (item.equals(VillagerReliefRule.WHEAT)) {
                amount = Math.min(held.getValue(), loaves * VillagerReliefRule.WHEAT_PER_LOAF);
            } else if (VillagerReliefRule.seed(item)) {
                amount = Math.min(held.getValue(), village.chests().getOrDefault(item, 0) - VillagerReliefRule.SEED_KEPT);
            } else if (log(item)) {
                amount = Math.min(held.getValue(), logs);
            } else if (sapling(item)) {
                amount = Math.min(held.getValue(), saplings);
            } else if (item.value().endsWith("_hoe")) {
                amount = village.farmersLackHoe() ? 0 : held.getValue();
            } else {
                amount = held.getValue();
            }
            if (amount > 0) {
                spare.put(item, amount);
            }
        }
        return Map.copyOf(spare);
    }

    /**
     * Checks the pools lines asked together share: food and wheat in loaves, logs, saplings.
     *
     * @param lines what the store would give
     * @param village the village's relief counts
     * @return {@link #STORE_SHORT}, or empty when the lines fit every pool
     */
    static Optional<VillagerRequestPolicy.Refusal> pools(final List<ExchangeLine> lines, final VillagerReliefRule.Village village) {
        final int loaves = village.hungry() > 0 ? 0 : village.spareLoaves(VillagerReliefRule.FOOD_KEPT_PER_RESIDENT);
        int food = 0;
        int wheat = 0;
        int logs = 0;
        int saplings = 0;
        for (ExchangeLine line : lines) {
            food += VillagerNeedsPolicy.FOODS.contains(line.item()) ? line.amount() : 0;
            wheat += line.item().equals(VillagerReliefRule.WHEAT) ? line.amount() : 0;
            logs += log(line.item()) ? line.amount() : 0;
            saplings += sapling(line.item()) ? line.amount() : 0;
        }
        final int wheatLoaves = (wheat + VillagerReliefRule.WHEAT_PER_LOAF - 1) / VillagerReliefRule.WHEAT_PER_LOAF;
        if (food + wheatLoaves > loaves
            || logs > pool(village.chests(), VillagerStoreStock::log) - VillagerReliefRule.LOGS_KEPT && logs > 0
            || saplings > pool(village.chests(), VillagerStoreStock::sapling) - VillagerReliefRule.SAPLINGS_KEPT && saplings > 0) {
            return Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.CONFLICT, STORE_SHORT,
                "The village keeps that much back of what it eats or grows."));
        }
        return Optional.empty();
    }

    /**
     * Checks the part still in the store just before a new native withdrawal. Earlier receipts
     * are already accounted to the resident. This reuses the same whole-village needs and
     * shared food, seed and wood keeps that admitted the original plan.
     */
    Optional<String> withdrawalRefusal(VillagerResidentView seller, VillagerResidentCapture capture,
                                       java.util.Collection<Fetch> pending) {
        if (!capture.complete() || capture.byActor(seller.actorId())
                .filter(view -> view.resident().identityId().equals(seller.resident().identityId())).isEmpty()) {
            return Optional.of(STORE_UNREAD);
        }
        final var current = read(seller, capture);
        if (current.refusal().isPresent()) { return current.refusal().map(VillagerRequestPolicy.Refusal::code); }
        var amounts = new HashMap<ItemKey, Integer>();
        for (Fetch planned : pending) { amounts.merge(planned.item(), planned.amount(), Math::addExact); }
        for (var requested : amounts.entrySet()) {
            if (current.spare().getOrDefault(requested.getKey(), 0) < requested.getValue()) {
                return Optional.of(STORE_SHORT);
            }
        }
        var lines = amounts.entrySet().stream().map(entry -> new ExchangeLine(entry.getKey(), entry.getValue())).toList();
        return pools(lines, current.village().orElseThrow()).map(VillagerRequestPolicy.Refusal::code);
    }

    /**
     * Plans where each line is fetched: from loaded chests of the village within the height band, nearest the seller
     * first, at most {@link #MAX_PER_TRANSFER} a transfer.
     *
     * @param seller the resident who would fetch
     * @param lines what the store gives
     * @return the transfers in order, or empty when those chests do not hold every line
     */
    Optional<List<Fetch>> fetches(final VillagerResidentView seller, final List<ExchangeLine> lines) {
        final World world = seller.world();
        final List<VillagerVillageFeatureCatalog.Feature> near = this.chestsInReach(seller);
        final Map<VillagerVillageFeatureCatalog.Feature, Map<ItemKey, Integer>> held = new HashMap<>();
        near.forEach(chest -> held.put(chest, new HashMap<>(this.contents.contents(world, chest.x(), chest.y(), chest.z()))));
        final List<Fetch> plan = new ArrayList<>();
        for (ExchangeLine line : lines) {
            int left = line.amount();
            for (VillagerVillageFeatureCatalog.Feature chest : near) {
                final Map<ItemKey, Integer> in = held.get(chest);
                while (left > 0 && in.getOrDefault(line.item(), 0) > 0) {
                    final int taken = Math.min(MAX_PER_TRANSFER, Math.min(left, in.get(line.item())));
                    plan.add(new Fetch(VillagerWorldPositions.blockCenter(world, chest.x(), chest.y(), chest.z()), line.item(), taken));
                    in.merge(line.item(), -taken, Integer::sum);
                    left -= taken;
                }
            }
            if (left > 0) {
                return Optional.empty();
            }
        }
        return Optional.of(List.copyOf(plan));
    }

    /** Price-list availability cannot exceed either existing global spare or actual eligible stock. */
    Map<ItemKey,Integer> fetchable(final VillagerResidentView seller, final Map<ItemKey,Integer> spare) {
        if (spare.isEmpty()) { return Map.of(); }
        final Map<ItemKey,Integer> available=new HashMap<>();
        for (var chest:this.chestsInReach(seller)) {
            final var held=this.contents.contents(seller.world(),chest.x(),chest.y(),chest.z());
            spare.forEach((item,limit)->{
                final int count=Math.max(0,held.getOrDefault(item,0));
                final int sum=(int)Math.min(Math.max(0,limit),(long)available.getOrDefault(item,0)+count);
                if (sum>0) { available.put(item,sum); }
            });
        }
        return Map.copyOf(available);
    }

    private List<VillagerVillageFeatureCatalog.Feature> chestsInReach(final VillagerResidentView seller) {
        final World world=seller.world();
        return this.catalog.features(seller.villageKey(), VillagerVillageFeatureKind.STORAGE)
            .stream()
            .filter(chest -> chest.worldId().equals(world.getUID()))
            .filter(chest -> Math.abs(chest.y() - seller.villageCenter().getBlockY()) <= VillagerFarmSites.MAX_CLIMB)
            .filter(chest -> this.contents.loaded(world, chest.x(), chest.y(), chest.z()))
            .sorted(Comparator.comparingDouble(chest -> seller.position() == null ? 0.0D : chest.target().distanceSquared(seller.position())))
            .toList();
    }

    /** At most five operator-only lines, four current container reads per page; no quote or work. */
    List<String> report(final VillagerResidentView seller, final ItemKey item, final int page, final long captureTick) {
        final var features=this.catalog.features(seller.villageKey(),VillagerVillageFeatureKind.STORAGE).stream()
            .sorted(Comparator.comparing((VillagerVillageFeatureCatalog.Feature chest)->chest.worldId().toString())
                .thenComparingInt(VillagerVillageFeatureCatalog.Feature::x).thenComparingInt(VillagerVillageFeatureCatalog.Feature::y)
                .thenComparingInt(VillagerVillageFeatureCatalog.Feature::z)).toList();
        final int pages=Math.max(1,(features.size()+3)/4);
        if (page<1 || page>pages) { return List.of("Store page must be 1.."+pages+"."); }
        final List<String> lines=new ArrayList<>();
        lines.add("Store village="+seller.villageKey()+" capture_tick="+captureTick+" mean_y="+seller.villageCenter().getY()
            +" fetch_reference_y="+seller.villageCenter().getBlockY()+" item="+item.value()+" chests="+features.size()+" page="+page+"/"+pages);
        for (var chest:features.stream().skip((long)(page-1)*4).limit(4).toList()) {
            final boolean same=chest.worldId().equals(seller.world().getUID());
            final boolean band=Math.abs(chest.y()-seller.villageCenter().getBlockY())<=VillagerFarmSites.MAX_CLIMB;
            String read="unknown",loaded="unknown";
            if (!same) { loaded="false"; read="wrong_world"; }
            else {
                try {
                    final boolean available=this.contents.loaded(seller.world(),chest.x(),chest.y(),chest.z());
                    loaded=Boolean.toString(available);
                    read=available ? Integer.toString(this.contents.contents(seller.world(),chest.x(),chest.y(),chest.z()).getOrDefault(item,0)) : "unread";
                } catch (RuntimeException failure) { read="read_failed"; }
            }
            lines.add("STORAGE world="+chest.worldId()+" cell="+chest.x()+"/"+chest.y()+"/"+chest.z()
                +" same_world="+same+" within_height="+band+" loaded="+loaded+" raw_count="+read);
        }
        return List.copyOf(lines);
    }

    /** The food a store keeps back, so that the appraiser's shared food rule leaves exactly the spare loaves. */
    static int foodFloor(final VillagerReliefRule.Village village, final Map<ItemKey, Integer> spare) {
        final int loaves = village.hungry() > 0 ? 0 : village.spareLoaves(VillagerReliefRule.FOOD_KEPT_PER_RESIDENT);
        final int listed = VillagerNeedsPolicy.FOODS.stream().mapToInt(item -> spare.getOrDefault(item, 0)).sum();
        return Math.max(0, listed - loaves);
    }

    private static int pool(final Map<ItemKey, Integer> chests, final java.util.function.Predicate<ItemKey> kind) {
        return chests.entrySet().stream().filter(entry -> kind.test(entry.getKey())).mapToInt(Map.Entry::getValue).sum();
    }

    private static boolean log(final ItemKey item) {
        return item.value().endsWith("_log");
    }

    private static boolean sapling(final ItemKey item) {
        return item.value().endsWith("_sapling");
    }

    /**
     * What a store spares now.
     *
     * @param refusal why it cannot be read now, or empty
     * @param spare each item it may sell
     * @param foodFloor the food it keeps back of {@code spare}, every kind together, as a trader's floor
     * @param village the village's relief counts, for {@link #pools}; empty with a refusal
     */
    record Reading(
        Optional<VillagerRequestPolicy.Refusal> refusal,
        Map<ItemKey, Integer> spare,
        int foodFloor,
        Optional<VillagerReliefRule.Village> village
    ) {
        /** Copies the spare. */
        Reading {
            Objects.requireNonNull(refusal, "refusal");
            spare = Map.copyOf(Objects.requireNonNull(spare, "spare"));
            Objects.requireNonNull(village, "village");
        }

        private static Reading refused(final VillagerRequestPolicy.Refusal refusal) {
            return new Reading(Optional.of(refusal), Map.of(), 0, Optional.empty());
        }
    }

    /**
     * One transfer out of a chest.
     *
     * @param chest the chest's block centre
     * @param item what is taken
     * @param amount how many, 1 to {@link #MAX_PER_TRANSFER}
     */
    record Fetch(WorldPosition chest, ItemKey item, int amount) {
        /** Validates the transfer. */
        Fetch {
            Objects.requireNonNull(chest, "chest");
            Objects.requireNonNull(item, "item");
            if (amount < 1 || amount > MAX_PER_TRANSFER) {
                throw new IllegalArgumentException("amount must be 1-" + MAX_PER_TRANSFER + ".");
            }
        }
    }
}
