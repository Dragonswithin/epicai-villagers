package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * The rules of relief by trader (of a village with no wood, seed, field or food: "Let traders reach
 * it"): which village has no first step, what a village may give without going below what its own people hold,
 * and when a trip of more than a day may leave. {@code VillagerTravellingTraders} applies them; nothing here reads
 * the world.
 *
 * <p>A village is in need ({@link #inNeed}) when a resident of it starves or is at the edge, its chests, all read,
 * hold no food and not a loaf's worth of wheat, and no cell of its fields is sown or ripe. A village with no way to wood ({@link #woodless}: no
 * log, plank or hoe in its chests, whatever its residents carry, and no tree its foresters may fell) is served too, whatever it grows, with logs
 * (above {@link #LOGS_KEPT} kept, at most {@link #LOGS_GIVEN}) and a hoe first, seed only if it has none, and food
 * only if it is also in need. A supplier ({@link #load}) has nobody starving or at the
 * edge and its chests all read, and gives only what lies above what it keeps: food above
 * {@link #FOOD_KEPT_PER_RESIDENT} a resident, or {@link #FOOD_KEPT_FOR_THE_STARVING} when the village asking has one
 * starving or at the edge ({@link #keptEach}), counting what its residents carry and its chests' wheat as the loaves it
 * bakes into ({@link #WHEAT_PER_LOAF} a loaf; Minds, as director, 2026-11-15), food first and then wheat for the rest,
 * which the village in need bakes itself; seed above {@link #SEED_KEPT} of
 * a kind; saplings above {@link #SAPLINGS_KEPT}; and a hoe from its chests only when each of its own farmers
 * carries one. The load is a first step, in this order within {@link VillagerTraderRule#MAX_STACKS} kinds of at
 * most {@link VillagerTraderRule#STACK}: the seed kind it has most to spare of, logs, a hoe, saplings (at most
 * {@link #SAPLINGS_GIVEN}), then food. Only what the village lacks now goes (Minds, 2026-11-13, after Sandwall was
 * sent seed and logs three times while its chest held both): seed only if it holds none, logs only if it holds no
 * log or plank, a hoe only if it holds none, saplings only if its chests hold none; food while it is in need. The
 * trader's generosity scales every amount but the hoe between half and the whole ({@link #share}). With no seed to spare nothing goes, unless the village in need holds seed already:
 * bread alone is a week and then the same again. It is a gift: nothing is asked back.</p>
 *
 * <p>A village is judged only once it is read ({@link Village#read}): its storage catalogued and every chest of it
 * read, and its trees surveyed. Until then it is "not read", neither in need nor without wood, and nothing is said of
 * it (live 2026-11-29 on the test server: at every start both villages were said to have no wood and no hoe, one with about 250
 * logs in its chests, since no chest was catalogued yet and no tree page read). {@link #refusal} names only what a load
 * for the village asking could hold: food only for one in need.</p>
 *
 * <p>The road is not bound to one day ({@link #leavesNow}): Core's simulated road has no body where no player
 * watches, so a trip leaves when it would arrive by day. Villages are looked at in {@link #order}: never served
 * first, then the one served longest ago.</p>
 */
final class VillagerReliefRule {
    /** Food items a supplier keeps for each of its residents, pockets and chests together. */
    static final int FOOD_KEPT_PER_RESIDENT = VillagerNeedsPolicy.FOOD_WANTED;
    /**
     * What a supplier keeps a resident when the village asking has one starving or at the edge: half the ordinary keep
     * (Minds, as director, 2026-11-15: a village with 100 loaves for 8 people spared nothing while another starved; the maintainer's
     * own the same day: "8 when the asker is starving").
     */
    static final int FOOD_KEPT_FOR_THE_STARVING = FOOD_KEPT_PER_RESIDENT / 2;
    /** Wheat, which a village with a baker or a farmer bakes into bread, counted as food at {@link #WHEAT_PER_LOAF} a loaf. */
    static final ItemKey WHEAT = new ItemKey("minecraft:wheat");
    /** How much wheat makes one loaf of bread. */
    static final int WHEAT_PER_LOAF = 3;
    /** Seed items of one kind a supplier keeps in its chests. */
    static final int SEED_KEPT = 32;
    /** Saplings a supplier keeps in its chests. */
    static final int SAPLINGS_KEPT = 8;
    /** Logs a supplier keeps in its chests. */
    static final int LOGS_KEPT = 64;
    /** Logs a relief trip takes at most: a table, a hoe and a pickaxe's worth and some over. */
    static final int LOGS_GIVEN = 16;
    /** Saplings a relief trip takes at most. */
    static final int SAPLINGS_GIVEN = 8;
    /** Day tick by which a relief trader is to arrive, at either end: mid-afternoon. */
    static final long ARRIVE_BY_TICK = 9_000L;

    private VillagerReliefRule() {
    }

    /**
     * What is known of a village for relief.
     *
     * @param residents how many residents it has
     * @param hungry how many of them starve or are at the edge
     * @param chestsRead whether its storage is catalogued and every chest of it was read
     * @param chests what its chests hold
     * @param carriedFood food items its residents carry
     * @param carriedSeed seed items its residents carry
     * @param growing field cells of it sown or ripe, in loaded chunks
     * @param farmersLackHoe whether one who farms for it carries no hoe
     * @param carriedWood logs and planks its residents carry beyond what each keeps (the planks that shut its door)
     * @param carriedHoes hoes its residents carry
     * @param trees fellable trees its foresters know
     * @param treesRead whether its trees were surveyed, so that {@code trees} is a count; before that none is known,
     *     which is not "no tree"
     */
    record Village(
        int residents, int hungry, boolean chestsRead, Map<ItemKey, Integer> chests, int carriedFood, int carriedSeed, int growing,
        boolean farmersLackHoe, int carriedWood, int carriedHoes, int trees, boolean treesRead
    ) {
        /** A village that is not without a way to wood: it knows a tree to fell. */
        Village(
            final int residents, final int hungry, final boolean chestsRead, final Map<ItemKey, Integer> chests, final int carriedFood,
            final int carriedSeed, final int growing, final boolean farmersLackHoe
        ) {
            this(residents, hungry, chestsRead, chests, carriedFood, carriedSeed, growing, farmersLackHoe, 0, 0, 1);
        }

        /** A village whose trees were surveyed. */
        Village(
            final int residents, final int hungry, final boolean chestsRead, final Map<ItemKey, Integer> chests, final int carriedFood,
            final int carriedSeed, final int growing, final boolean farmersLackHoe, final int carriedWood, final int carriedHoes,
            final int trees
        ) {
            this(residents, hungry, chestsRead, chests, carriedFood, carriedSeed, growing, farmersLackHoe, carriedWood, carriedHoes, trees, true);
        }

        Village {
            chests = Map.copyOf(chests);
        }

        /**
         * @return whether the village can be judged for relief: its chests read and its trees surveyed. One not read is
         *     neither {@link VillagerReliefRule#inNeed} nor {@link VillagerReliefRule#woodless}
         */
        boolean read() {
            return this.chestsRead && this.treesRead;
        }

        private int chestFood() {
            return VillagerNeedsPolicy.FOODS.stream().mapToInt(item -> this.chests.getOrDefault(item, 0)).sum();
        }

        /** @return its chests' food counting wheat as the loaves it bakes into, three wheat a loaf */
        private int chestLoaves() {
            return this.chestFood() + this.chests.getOrDefault(WHEAT, 0) / WHEAT_PER_LOAF;
        }

        /**
         * @param keptEach the loaves it keeps a resident
         * @return the loaves it may give: its chests' food and wheat, counted in loaves, above what keeps every resident to
         *     {@code keptEach}, counting what its residents carry; no more than its chests hold
         */
        int spareLoaves(final int keptEach) {
            return Math.max(0, Math.min(this.chestLoaves(), this.chestLoaves() + this.carriedFood - this.residents * keptEach));
        }

        private int seed() {
            return this.carriedSeed + this.chests.entrySet().stream().filter(entry -> VillagerReliefRule.seed(entry.getKey()))
                .mapToInt(Map.Entry::getValue).sum();
        }

        /** @return whether it holds a log or plank, carried or in its chests */
        private boolean holdsWood() {
            return this.carriedWood > 0 || this.chests.keySet().stream().anyMatch(VillagerReliefRule::wood);
        }

        /** @return whether it holds a hoe, carried or in its chests */
        private boolean holdsHoe() {
            return this.carriedHoes > 0 || this.chests.keySet().stream().anyMatch(item -> item.value().endsWith("_hoe"));
        }

        /** @return whether its chests hold a sapling */
        private boolean holdsSapling() {
            return this.chests.keySet().stream().anyMatch(item -> item.value().endsWith("_sapling"));
        }
    }

    /**
     * What a village served holds already and what of a relief load it lacks, for the line that says no relief comes
     * (Minds, 2026-11-13: Sandwall was sent seed and logs three times while its chest held both).
     *
     * @param village the village served
     * @return such as {@code holds seed and wood; lacks a hoe and food}
     */
    static String stock(final Village village) {
        final List<String> holds = new ArrayList<>();
        final List<String> lacks = new ArrayList<>();
        (village.seed() > 0 ? holds : lacks).add("seed");
        (village.holdsWood() ? holds : lacks).add("wood");
        (village.holdsHoe() ? holds : lacks).add("a hoe");
        (village.holdsSapling() ? holds : lacks).add("saplings");
        if (inNeed(village)) {
            lacks.add("food");
        }
        return (holds.isEmpty() ? "holds none of it" : "holds " + String.join(", ", holds)) + "; lacks "
            + (lacks.isEmpty() ? "nothing relief carries" : String.join(", ", lacks));
    }

    /** @return whether a village, read ({@link Village#read}), has no first step: hungry, no food in its chests, nothing sown or ripe */
    static boolean inNeed(final Village village) {
        return village.hungry() > 0 && village.read() && village.chestLoaves() == 0 && village.growing() == 0;
    }

    /**
     * @return whether a village has no way to wood (Minds, 2026-11-13): no log or plank and no hoe in its chests, all
     *     read, and, its trees surveyed, no tree its foresters may fell, whatever it grows. What its residents carry is not counted (Minds, as
     *     director, 2026-11-14: Sandwall's relief logs went into its residents' door stock, two blocks each, and that
     *     stock then marked it as having wood, so no more came while its pickaxe waited on a log)
     */
    static boolean woodless(final Village village) {
        return village.read() && village.trees() == 0
            && village.chests().keySet().stream().noneMatch(item -> wood(item) || item.value().endsWith("_hoe"));
    }

    /** @return whether relief goes to a village: it is {@link #inNeed} or {@link #woodless} */
    static boolean served(final Village village) {
        return inNeed(village) || woodless(village);
    }

    /** @return why a village is served, for the line */
    static String reason(final Village village) {
        return inNeed(village) ? (woodless(village) ? "in need, and with no wood and no hoe" : "in need") : "no wood and no hoe";
    }

    /**
     * What a supplier's trader takes for a village in need.
     *
     * @param supplier the village that would give
     * @param needy the village in need
     * @param generosity the trader's generosity, 0 to 1
     * @return the load in the order it is taken; empty when the supplier may give nothing, with {@link #refusal} saying why
     */
    static Map<ItemKey, Integer> load(final Village supplier, final Village needy, final double generosity) {
        final Map<ItemKey, Integer> load = new LinkedHashMap<>();
        if (supplier.hungry() > 0 || !supplier.chestsRead()) {
            return load;
        }
        final boolean hungry = inNeed(needy);
        final boolean woodless = woodless(needy);
        final Map<ItemKey, Integer> logs = new LinkedHashMap<>();
        int logsLeft = share(Math.min(LOGS_GIVEN, supplier.chests().entrySet().stream().filter(entry -> entry.getKey().value().endsWith("_log"))
            .mapToInt(Map.Entry::getValue).sum() - LOGS_KEPT), generosity);
        for (Map.Entry<ItemKey, Integer> entry : sorted(supplier.chests())) {
            if (logsLeft > 0 && entry.getKey().value().endsWith("_log")) {
                final int taken = Math.min(logsLeft, entry.getValue());
                logs.put(entry.getKey(), taken);
                logsLeft -= taken;
            }
        }
        final Optional<ItemKey> hoe = supplier.farmersLackHoe() ? Optional.empty() : supplier.chests().keySet().stream()
            .filter(item -> item.value().endsWith("_hoe")).min(Comparator.comparing(ItemKey::value));
        final Optional<Map.Entry<ItemKey, Integer>> seed = supplier.chests().entrySet().stream()
            .filter(entry -> seed(entry.getKey()) && entry.getValue() > SEED_KEPT)
            .max(Comparator.comparingInt((Map.Entry<ItemKey, Integer> entry) -> entry.getValue()).thenComparing(entry -> entry.getKey().value()));
        if (hungry && !woodless && seed.isEmpty() && needy.seed() == 0) {
            // Bread alone is a week and then the same again.
            return load;
        }
        if (woodless && logs.isEmpty() && hoe.isEmpty() && !hungry) {
            // Neither wood nor a hoe to give: nothing it carries would be the village's way to wood.
            return load;
        }
        // A village with no way to wood gets its logs and a hoe first; one only in need its seed first.
        if (woodless) {
            load.putAll(logs);
            // A hoe a farmer of it already carries is not sent again.
            if (!needy.holdsHoe()) {
                hoe.ifPresent(item -> load.put(item, 1));
            }
        }
        // Only what it lacks now: an earlier relief's seed, logs, hoe or saplings in its chest are not sent again.
        if (needy.seed() == 0) {
            seed.ifPresent(entry -> load.put(entry.getKey(), share(Math.min(VillagerTraderRule.STACK, entry.getValue() - SEED_KEPT), generosity)));
        }
        if (!woodless) {
            if (!needy.holdsWood()) {
                logs.forEach(load::putIfAbsent);
            }
            if (!needy.holdsHoe()) {
                hoe.ifPresent(item -> load.put(item, 1));
            }
        }
        int saplings = needy.holdsSapling() ? 0 : SAPLINGS_GIVEN;
        final int saplingsSpare = supplier.chests().entrySet().stream().filter(entry -> entry.getKey().value().endsWith("_sapling"))
            .mapToInt(Map.Entry::getValue).sum() - SAPLINGS_KEPT;
        saplings = share(Math.min(saplings, saplingsSpare), generosity);
        for (Map.Entry<ItemKey, Integer> entry : sorted(supplier.chests())) {
            if (saplings > 0 && entry.getKey().value().endsWith("_sapling") && load.size() < VillagerTraderRule.MAX_STACKS) {
                final int taken = Math.min(saplings, entry.getValue());
                load.put(entry.getKey(), taken);
                saplings -= taken;
            }
        }
        // Food only for a village in need by the first rule: food first, then wheat for the loaves still to give, which
        // the village in need bakes itself (Minds, as director, 2026-11-15: Greenhollow held 206 wheat and counted no food).
        int food = !hungry ? 0 : share(supplier.spareLoaves(keptEach(needy)), generosity);
        for (ItemKey item : VillagerNeedsPolicy.FOODS) {
            final int taken = Math.min(Math.min(food, supplier.chests().getOrDefault(item, 0)), VillagerTraderRule.STACK);
            if (taken > 0 && !load.containsKey(item) && load.size() < VillagerTraderRule.MAX_STACKS) {
                load.put(item, taken);
                food -= taken;
            }
        }
        final int wheat = Math.min(Math.min(food * WHEAT_PER_LOAF, supplier.chests().getOrDefault(WHEAT, 0)), VillagerTraderRule.STACK);
        if (wheat >= WHEAT_PER_LOAF && !load.containsKey(WHEAT) && load.size() < VillagerTraderRule.MAX_STACKS) {
            load.put(WHEAT, wheat - wheat % WHEAT_PER_LOAF);
        }
        load.values().removeIf(amount -> amount <= 0);
        return load;
    }

    /**
     * Says why a supplier gives nothing, or how little it has above what it keeps, for the line that says no relief
     * comes. Only what a load for the village asking could hold is named: food only for a village in need, logs for one
     * without wood whatever its residents carry (live 2026-11-29 on the test server: "0 food above the 16 a resident it keeps" was
     * all that was said to a village asking for wood alone, to which no food goes).
     *
     * @param supplier the village asked
     * @param needy the village in need
     * @return the reason, in a few words
     */
    static String refusal(final Village supplier, final Village needy) {
        if (supplier.hungry() > 0) {
            return supplier.hungry() + " of its own starve or are at the edge";
        }
        if (!supplier.chestsRead()) {
            return "its chests are not all read";
        }
        final int food = supplier.spareLoaves(keptEach(needy));
        final int seed = supplier.chests().entrySet().stream().filter(entry -> seed(entry.getKey()))
            .mapToInt(entry -> Math.max(0, entry.getValue() - SEED_KEPT)).max().orElse(0);
        final int logs = Math.max(0, supplier.chests().entrySet().stream().filter(entry -> entry.getKey().value().endsWith("_log"))
            .mapToInt(Map.Entry::getValue).sum() - LOGS_KEPT);
        final List<String> parts = new ArrayList<>();
        if (inNeed(needy)) {
            parts.add(food + " food above the " + keptEach(needy) + " a resident it keeps");
        }
        if (needy.seed() == 0) {
            parts.add(seed > 0 ? seed + " seed to spare" : "no seed to spare");
        }
        if (woodless(needy) || !needy.holdsWood()) {
            parts.add(logs > 0 ? logs + " logs to spare" : "no log to spare");
        }
        if (!needy.holdsHoe()) {
            parts.add(supplier.farmersLackHoe() || supplier.chests().keySet().stream().noneMatch(item -> item.value().endsWith("_hoe"))
                ? "no hoe to spare" : "a hoe to spare");
        }
        if (inNeed(needy) && !woodless(needy) && seed == 0 && needy.seed() == 0) {
            parts.add("and bread alone is not sent to a village with no seed");
        }
        return String.join(", ", parts);
    }

    /**
     * @param needy the village asking
     * @return the loaves a supplier keeps a resident for it: {@link #FOOD_KEPT_FOR_THE_STARVING} when one of it starves or
     *     is at the edge, else {@link #FOOD_KEPT_PER_RESIDENT}
     */
    static int keptEach(final Village needy) {
        return needy.hungry() > 0 ? FOOD_KEPT_FOR_THE_STARVING : FOOD_KEPT_PER_RESIDENT;
    }

    /** A part of an amount by the giver's generosity: half of it at 0, all of it at 1, never less than one of any. */
    static int share(final int amount, final double generosity) {
        return amount <= 0 ? 0 : Math.max(1, (int) Math.floor(amount * (0.5D + 0.5D * Math.max(0.0D, Math.min(1.0D, generosity)))));
    }

    /**
     * Whether a relief trader may take the road now so as to arrive by day: Core's simulated road has no body where
     * no player watches, so the night on it costs nothing, but the body is set down at the other end.
     *
     * @param dayTime the world's time of day now, 0 at dawn
     * @param distanceBlocks the road's length
     * @param allowanceTicks ticks to leave before the road begins, for loading
     * @return whether it would arrive between dawn and {@link #ARRIVE_BY_TICK}
     */
    static boolean leavesNow(final long dayTime, final double distanceBlocks, final long allowanceTicks) {
        return Math.floorMod(dayTime + allowanceTicks + VillagerTraderRule.travelTicks(distanceBlocks), 24_000L) < ARRIVE_BY_TICK;
    }

    /**
     * The order in which villages are looked at for relief (Minds, 2026-11-13), so that the first served is not
     * always the one whose key sorts first: a village no relief trip has set out for yet comes before one that has
     * had one; among those, the one whose last trip set out longest ago; the key breaks a tie.
     *
     * @param villages the villages' keys
     * @param setOutAgo world ticks since the last relief trip for a village set out; empty when none ever has
     * @return the keys in that order
     */
    static List<String> order(final Collection<String> villages, final Function<String, OptionalLong> setOutAgo) {
        final Map<String, OptionalLong> ago = new HashMap<>();
        villages.forEach(key -> ago.put(key, setOutAgo.apply(key)));
        return villages.stream()
            .sorted(Comparator.comparing((String key) -> ago.get(key).isPresent())
                .thenComparing(Comparator.comparingLong((String key) -> ago.get(key).orElse(0L)).reversed())
                .thenComparing(Comparator.naturalOrder()))
            .toList();
    }

    static boolean wood(final ItemKey item) {
        return item.value().endsWith("_log") || item.value().endsWith("_planks");
    }

    static boolean seed(final ItemKey item) {
        return VillagerCropKind.forSeed(item).isPresent();
    }

    private static List<Map.Entry<ItemKey, Integer>> sorted(final Map<ItemKey, Integer> items) {
        return items.entrySet().stream().sorted(Comparator.comparing(entry -> entry.getKey().value())).toList();
    }
}
