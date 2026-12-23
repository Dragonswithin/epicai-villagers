package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Says, village by village, where the food is and is not, for an operator ({@code /epicaivillagers plan}; Minds,
 * 2026-11-13: twenty-two of sixty-two residents at the edge of starving and nobody working): how many residents a
 * village has and how many of them farm, are held at the edge of starving or starve; the food they carry and the
 * food and wheat in its chests; how its field cells stand; its plots; what its farmers carry to farm with, with the
 * hoes in other pockets and how many residents craft tools for it; and the
 * one thing it lacks first to feed itself ({@link #lacks}), with, where that is an unbuilt plot, the frame block it holds
 * none of and whether it has a bucket or iron for one. {@link #count} counts one village into a {@link VillagerVillageFood},
 * which the AI tools' {@code village} operation reads as well, and {@link #line} words it for the operator.
 *
 * <p>It reads and changes nothing. Chests and field cells are read in loaded chunks only and the line says how
 * much was not read: a village nobody stands near shows its residents and what they carry, and little else. The
 * starving count is of the awake only, since a break for hunger is an awake resident's; the line says how many are
 * in their working hours (on duty or in their active phase), how many on their way home and how many bodies were read,
 * so a low count at dusk, at night or over unread bodies is not taken for a fed village (live 2026-11-13: "0 awake" at day
 * tick 10,600, every civilian on its way home). What a
 * village lacks is a reading of these counts in a fixed order, not a diagnosis: it names the first gap on the way
 * from ground to bread and says "not known" where the chunks that would tell are not loaded. Server-thread
 * only.</p>
 */
final class VillagerFoodReport {
    private static final ItemKey WHEAT = new ItemKey("minecraft:wheat");

    private final VillagerMealBreaks upkeep;
    private final VillagerFarmWorkCoordinator farms;
    private final VillagerFarmBuilding farmBuilding;
    private final Function<String, VillagerChestReads.Stock> stock;
    private final Function<ActorId, java.util.Optional<Map<ItemKey, Integer>>> carried;

    /**
     * Creates the report.
     *
     * @param upkeep who is at the edge of starving and who starves
     * @param farms the fields
     * @param farmBuilding the plots
     * @param stock a village's chests, how many are not loaded and what the loaded ones hold ({@link VillagerChestReads#stock})
     * @param carried what a resident carries; empty for one whose body Core cannot read now
     */
    VillagerFoodReport(
        final VillagerMealBreaks upkeep,
        final VillagerFarmWorkCoordinator farms,
        final VillagerFarmBuilding farmBuilding,
        final Function<String, VillagerChestReads.Stock> stock,
        final Function<ActorId, java.util.Optional<Map<ItemKey, Integer>>> carried
    ) {
        this.upkeep = Objects.requireNonNull(upkeep, "upkeep");
        this.farms = Objects.requireNonNull(farms, "farms");
        this.farmBuilding = Objects.requireNonNull(farmBuilding, "farmBuilding");
        this.stock = Objects.requireNonNull(stock, "stock");
        this.carried = Objects.requireNonNull(carried, "carried");
    }

    /**
     * What {@link #lacks} goes by.
     *
     * @param farmers residents who farm for it
     * @param chestsRead whether every chest of it was read
     * @param chestFood food items in its read chests
     * @param carriedFood food items its residents carry
     * @param fields how its field cells stand
     * @param plots plots laid out
     * @param plotsBuilt plots built
     * @param hoes hoes its farmers carry or its read chests hold
     * @param seeds seed items its farmers carry or its read chests hold
     * @param wood logs, planks and sticks its residents carry or its read chests hold
     * @param fitFarmers its farmers not at the edge of starving, who may work
     * @param hoesElsewhere hoes in the pockets of its residents who do not farm
     * @param frameWait the operator's line when its plots wait for a frame block, empty otherwise
     * @param waterMeans whether it has a bucket or iron for one, or a chest not read that may
     */
    record Means(
        int farmers, boolean chestsRead, int chestFood, int carriedFood, VillagerFarmWorkCoordinator.FieldCounts fields, int plots,
        int plotsBuilt, int hoes, int seeds, int wood, int fitFarmers, int hoesElsewhere, Optional<String> frameWait, boolean waterMeans
    ) {
    }

    /** What a village carries water to a plot with, or makes the bucket of: a bucket, filled or not, or iron. */
    static final Set<String> WATER_MEANS = Set.of("minecraft:bucket", "minecraft:water_bucket", "minecraft:iron_ingot",
        "minecraft:raw_iron", "minecraft:iron_ore", "minecraft:deepslate_iron_ore", "minecraft:iron_block", "minecraft:raw_iron_block");

    /**
     * Names the first thing a village lacks on the way from ground to bread: a farmer, then ground (no field cell
     * near its height and no plot), then, where its fields were read, seed for cells that wait for it, a hoe for
     * trampled cells or an unbuilt plot (a hoe in a neighbour's pocket is one to hand over, not one to make; and wood,
     * when it has none to make one of), then hands for cells open with seed to sow, before time for sown ones (Minds'
     * scout, 2026-11-13: Fallowmere read "time" with 8 cells open, 18 seed and its only farmer at the edge).
     *
     * @param means the village's counts
     * @return the gap, in a few words
     */
    static String lacks(final Means means) {
        final VillagerFarmWorkCoordinator.FieldCounts fields = means.fields();
        if (means.farmers() == 0) {
            return "a farmer";
        }
        if (fields.near() == 0 && means.plots() == 0) {
            return means.seeds() == 0 ? "ground and seed: no field near its height, no plot laid out, no seed for one"
                : "ground: no field near its height and no plot laid out yet";
        }
        if (fields.cells() > 0 && fields.loaded() == 0) {
            return "not known: none of its field cells is loaded";
        }
        if (fields.ripe() > 0) {
            return "hands: " + fields.ripe() + " ripe cells wait to be harvested";
        }
        final boolean needsHoe = fields.trampled() > 0 || means.plots() > means.plotsBuilt();
        if (needsHoe && means.hoes() == 0) {
            return means.hoesElsewhere() > 0 ? "a hoe handed to its farmer: " + means.hoesElsewhere()
                + " in the pockets of residents who do not farm"
                : means.wood() == 0 && means.chestsRead() ? "wood for a hoe" : "a hoe";
        }
        if (fields.open() > 0 && means.seeds() == 0) {
            return "seed: " + fields.open() + " cells lie open";
        }
        if (fields.open() > 0) {
            return "hands: " + fields.open() + " cells lie open with seed to sow"
                + (means.fitFarmers() == 0 ? ", and every farmer is at the edge of starving" : "");
        }
        if (fields.sown() > 0) {
            return "time: " + fields.sown() + " cells are sown and none is ripe";
        }
        if (means.plots() > means.plotsBuilt()) {
            // Said plainly what the plots wait on beyond hands (Minds, 2026-11-14, as director, of Sandwall): a frame block
            // held nowhere, and water nobody can carry, a plot that needs it then being farmed dry.
            return "a built plot: " + (means.plots() - means.plotsBuilt()) + " laid out and not finished"
                + means.frameWait().map(frame -> "; they wait for a frame block, its own or a plain one, which it holds none of").orElse("")
                + (means.waterMeans() ? "" : "; it holds no bucket and no iron for one, so a plot that needs water is farmed dry");
        }
        return "nothing these counts show";
    }

    /**
     * @param capture the resident capture
     * @return one line a village, by village key
     */
    List<String> lines(final VillagerResidentCapture capture) {
        return capture.villages().values().stream().sorted(Comparator.comparing(VillagerResidentCapture.Village::key))
            .map(village -> line(village.key(), this.count(capture, village, this.stock(village.key())))).toList();
    }

    /**
     * @param villageKey village cluster key
     * @return its chests and what the loaded ones hold, for {@link #count}
     */
    VillagerChestReads.Stock stock(final String villageKey) {
        return this.stock.apply(villageKey);
    }

    /**
     * Counts what one village has to feed itself with.
     *
     * @param capture the resident capture
     * @param village a village of it
     * @param chests its chests, as {@link #stock} read them
     * @return the counts, and what it lacks first by them
     */
    VillagerVillageFood count(
        final VillagerResidentCapture capture, final VillagerResidentCapture.Village village, final VillagerChestReads.Stock chests
    ) {
        final Set<ActorId> edge = this.upkeep.atTheEdgeActorIds();
        final Set<ActorId> starving = this.upkeep.starvingActorIds();
        final String key = village.key();
        final List<VillagerResidentView> residents = capture.residents().stream().filter(view -> view.villageKey().equals(key)).toList();
        final List<VillagerResidentView> farmers = residents.stream().filter(view -> VillagerFarmWorkCoordinator.farms(view, capture)).toList();
        final Map<ItemKey, Integer> held = chests.contents();
        int carriedFood = 0;
        int unread = 0;
        int wood = count(held, VillagerFoodReport::wood);
        for (VillagerResidentView view : residents) {
            final java.util.Optional<Map<ItemKey, Integer>> read = this.carried.apply(view.actorId());
            final Map<ItemKey, Integer> carries = read.orElse(Map.of());
            unread += read.isEmpty() ? 1 : 0;
            carriedFood += VillagerNeedsPolicy.FOODS.stream().mapToInt(item -> carries.getOrDefault(item, 0)).sum();
            wood += count(carries, VillagerFoodReport::wood);
        }
        int hoes = count(held, item -> item.value().endsWith("_hoe"));
        int hoesElsewhere = 0;
        int crafters = 0;
        for (VillagerResidentView view : residents) {
            crafters += VillagerCraftingRules.CRAFTER_ROLES.contains(view.professionId()) && !VillagerCraftingRules.BAKER_ROLE.equals(view.professionId())
                || VillagerCraftingRules.standInCrafter(view, capture) ? 1 : 0;
            if (!VillagerFarmWorkCoordinator.farms(view, capture)) {
                hoesElsewhere += count(this.carried.apply(view.actorId()).orElse(Map.of()), item -> item.value().endsWith("_hoe"));
            }
        }
        int seeds = count(held, VillagerFoodReport::seed);
        for (VillagerResidentView farmer : farmers) {
            final Map<ItemKey, Integer> carries = this.carried.apply(farmer.actorId()).orElse(Map.of());
            hoes += count(carries, item -> item.value().endsWith("_hoe"));
            seeds += count(carries, VillagerFoodReport::seed);
        }
        final int chestFood = VillagerNeedsPolicy.FOODS.stream().mapToInt(item -> held.getOrDefault(item, 0)).sum();
        final VillagerFarmWorkCoordinator.FieldCounts fields = this.farms.fieldCounts(key, village.world());
        final int[] plots = this.farmBuilding.plotCounts(key);
        final boolean waterMeans = WATER_MEANS.stream().anyMatch(item -> held.getOrDefault(new ItemKey(item), 0) > 0)
            || residents.stream().anyMatch(view -> this.carried.apply(view.actorId()).orElse(Map.of()).entrySet().stream()
                .anyMatch(entry -> entry.getValue() > 0 && WATER_MEANS.contains(entry.getKey().value())))
            || chests.unread() > 0;
        final Means means = new Means(farmers.size(), chests.unread() == 0, chestFood, carriedFood, fields, plots[0], plots[1], hoes, seeds, wood,
            (int) farmers.stream().filter(farmer -> !edge.contains(farmer.actorId())).count(), hoesElsewhere,
            this.farmBuilding.frameWait(key), waterMeans);
        return new VillagerVillageFood(
            residents.size(),
            (int) residents.stream().filter(view -> view.onDuty() || view.phase() == ai.epic.villagers.api.VillagerDailyPhase.ACTIVE).count(),
            (int) residents.stream()
                .filter(view -> !view.onDuty() && view.phase() == ai.epic.villagers.api.VillagerDailyPhase.RETURNING_HOME).count(),
            residents.size() - unread,
            farmers.size(),
            (int) residents.stream().filter(view -> edge.contains(view.actorId())).count(),
            (int) residents.stream().filter(view -> starving.contains(view.actorId())).count(),
            carriedFood, chestFood, held.getOrDefault(WHEAT, 0), chests.chests(), chests.unread(), fields, plots[0], plots[1],
            hoes, hoesElsewhere, crafters, seeds, wood, lacks(means)
        );
    }

    /**
     * Words one village's counts for the operator.
     *
     * @param key village cluster key
     * @param food its counts
     * @return its line
     */
    static String line(final String key, final VillagerVillageFood food) {
        final int unread = food.residents() - food.bodiesRead();
        final VillagerFarmWorkCoordinator.FieldCounts fields = food.fields();
        return key + " food: " + food.residents() + " residents (" + food.working() + " in their working hours, " + food.homeward()
            + " on their way home, " + food.bodiesRead()
            + " bodies read), " + food.farmers() + " who farm, "
            + food.atTheEdge() + " at the edge of starving, asleep or awake, "
            + food.starving()
            + " of the awake starving with no food; they carry " + food.carriedFood() + " food"
            + (unread > 0 ? " (" + unread + " not known: no body to read)" : "") + "; chests hold "
            + food.chestFood() + " food and " + food.chestWheat() + " wheat"
            + (food.chestsUnread() > 0 ? " in the " + (food.chests() - food.chestsUnread()) + " of " + food.chests() + " chests read"
                : " in " + food.chests() + " chests")
            + "; fields " + fields.cells() + " cells, " + fields.near() + " near its height, of " + fields.loaded() + " loaded: "
            + fields.sown() + " sown, " + fields.ripe() + " ripe, " + fields.open() + " open, " + fields.trampled() + " bare (trodden or dried); plots "
            + food.plots() + " laid out, " + food.plotsBuilt() + " built; to farm with: " + food.hoes() + " hoes"
            + (food.hoesElsewhere() > 0 ? " (and " + food.hoesElsewhere() + " in the pockets of residents who do not farm)" : "") + ", "
            + food.crafters()
            + " who craft, " + food.seeds() + " seed, " + food.wood()
            + " wood; lacks first: " + food.lacksFirst() + ".";
    }

    private static boolean seed(final ItemKey item) {
        return VillagerCropKind.forSeed(item).isPresent();
    }

    private static boolean wood(final ItemKey item) {
        final String name = item.value();
        return name.endsWith("_log") || name.endsWith("_planks") || name.equals("minecraft:stick");
    }

    private static int count(final Map<ItemKey, Integer> items, final java.util.function.Predicate<ItemKey> kind) {
        return items.entrySet().stream().filter(entry -> kind.test(entry.getKey())).mapToInt(Map.Entry::getValue).sum();
    }
}
