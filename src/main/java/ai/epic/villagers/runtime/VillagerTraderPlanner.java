package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import java.util.function.ToIntFunction;
import org.bukkit.World;

/**
 * Decides a travelling trader's trip before it starts, for {@link VillagerTravellingTraders}: which
 * village it visits and what it takes there, from the rules of {@link VillagerTraderRule}.
 *
 * <p>Inputs are the latest resident capture (the villages observed and their residents), each
 * resident's unfilled wishes, both villages' storehouse chests read through
 * {@link VillagerStorehouse.ContentsReader} (empty where a chest is not loaded, which then leaves
 * nothing out of the load), the storehouse floor and the trade catalog's worth of an item. A host is
 * a village of the same world within reach (within {@link VillagerTraderRule#MAX_DISTANCE_BLOCKS}, or home's own nearest,
 * or one whose own nearest is home, however far) that has no visitor and that the day leaves time for;
 * the one whose residents' wishes home's chests serve to the greatest worth is chosen, the nearest
 * among equals; where home can serve no wish and looks to buy, the nearest host whose
 * residents can spare something looked for (each one's inventory is read through Core and weighed by
 * {@link VillagerNeedsPolicy#spare}, the trade rule's own measure), and nobody goes when every host
 * in reach was read to spare none of it. What lies over a storage cap at home is not kept back for the floor and goes first
 * among the surplus, and the line names it. {@link #plan} answers with the trip or with the sentence an operator reads for why
 * nobody goes and the kind of that reason ({@link Plan#reason}); {@link #prospect} words a plan as one line for {@code /epicaivillagers trader plan},
 * naming for each wish home brings nothing for why not ({@link VillagerTraderRule#unserved}).
 * Where anyone of a village is hungry its food wishes come first, in what home looks to buy and what a host is brought
 * ("A starving villager should value food over emeralds or other items in a trade or deal").
 * It keeps no state and starts nothing; the owner tells it which villages already have a visitor.
 * Server-thread only, since it reads the world's time and its chests.</p>
 */
final class VillagerTraderPlanner {
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerStorehouse.ContentsReader contents;
    private final ToIntFunction<ItemKey> floor;
    private final ToDoubleFunction<ItemKey> worth;
    private final Function<ActorId, ApiResult<List<VillagerWish>>> wishes;
    private final Function<String, String> labels;
    private final java.util.function.ToIntBiFunction<Map<ItemKey, Integer>, ItemKey> over;
    private final Function<ActorId, Optional<Map<ItemKey, Integer>>> carried;
    /** Whether a resident is hungry (food at six or less, or at the edge); nobody until the host says. */
    private java.util.function.Predicate<ActorId> hungry = actorId -> false;
    private Function<ActorId, Set<ItemKey>> reserved = actorId -> Set.of();

    /**
     * @param catalog villages' chests
     * @param contents reads a chest's contents
     * @param floor how many of an item a village keeps in its storehouse
     * @param worth an item's worth in the trade catalog, 0 when it prices none
     * @param wishes each resident's unfilled wishes
     * @param labels a village's name beside its key, for the lines
     * @param over how many of an item lie over its storage cap, given what a village's chests hold
     * @param carried what a resident carries, by item; empty when Core cannot say
     */
    VillagerTraderPlanner(
        final VillagerVillageFeatureCatalog catalog,
        final VillagerStorehouse.ContentsReader contents,
        final ToIntFunction<ItemKey> floor,
        final ToDoubleFunction<ItemKey> worth,
        final Function<ActorId, ApiResult<List<VillagerWish>>> wishes,
        final Function<String, String> labels,
        final java.util.function.ToIntBiFunction<Map<ItemKey, Integer>, ItemKey> over,
        final Function<ActorId, Optional<Map<ItemKey, Integer>>> carried
    ) {
        this.carried = Objects.requireNonNull(carried, "carried");
        this.over = Objects.requireNonNull(over, "over");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.contents = Objects.requireNonNull(contents, "contents");
        this.floor = Objects.requireNonNull(floor, "floor");
        this.worth = Objects.requireNonNull(worth, "worth");
        this.wishes = Objects.requireNonNull(wishes, "wishes");
        this.labels = Objects.requireNonNull(labels, "labels");
    }

    /** @param reserved items a resident holds for its own work under way, which a trade never sells */
    void reserved(final Function<ActorId, Set<ItemKey>> reserved) {
        this.reserved = Objects.requireNonNull(reserved, "reserved");
    }

    /**
     * Decides where a village's trader would go now and with what, without sending it: each other village in the
     * same world that has no visitor and that the day still leaves time for is weighed by what its residents wish
     * for and home's chests can spare ({@link VillagerTraderRule#servable}), and the best is chosen
     * ({@link VillagerTraderRule#choose}). A trip nobody would gain from is refused: nothing to take and nothing to
     * buy, nothing to give for what it looks to buy (barter only), or a host whose wishes were read and hold nothing
     * home can serve while home looks to buy nothing or no host's residents can spare any of it. Where no wish
     * can be served and home looks to buy, the nearest host whose residents can spare something looked for is chosen instead.
     *
     * @param home the trader's village
     * @param capture the latest capture
     * @param morningOnly whether the morning limit applies, which an operator's send ignores
     * @param taken villages a trader is in or on its way to
     * @return the trip, or the reason there is none
     */
    /** @param hungry whether a resident is hungry, so its village's food wishes come first in a trade */
    void hungry(final java.util.function.Predicate<ActorId> hungry) {
        this.hungry = Objects.requireNonNull(hungry, "hungry");
    }

    /** @return whether anyone of a village is hungry now */
    private boolean anyHungry(final VillagerResidentCapture capture, final String village) {
        return capture.residents().stream().anyMatch(view -> view.villageKey().equals(village) && this.hungry.test(view.actorId()));
    }

    /** @return the village of the same world nearest a village, by its middle, the lower key among equals */
    private static Optional<String> nearest(final VillagerResidentCapture capture, final VillagerResidentCapture.Village village) {
        return capture.villages().values().stream()
            .filter(other -> !other.key().equals(village.key()) && other.world().equals(village.world()))
            .min(java.util.Comparator.comparingDouble((VillagerResidentCapture.Village other) ->
                    Math.hypot(other.center().getX() - village.center().getX(), other.center().getZ() - village.center().getZ()))
                .thenComparing(VillagerResidentCapture.Village::key))
            .map(VillagerResidentCapture.Village::key);
    }

    Plan plan(final String home, final VillagerResidentCapture capture, final boolean morningOnly, final Set<String> taken) {
        final VillagerResidentCapture.Village own = capture.villages().get(home);
        if (own == null) {
            return Plan.refused(Plan.NO_VILLAGE_IN_REACH, "No trader sent: village " + this.labels.apply(home) + " is not observed now.");
        }
        final Map<String, Double> distances = new HashMap<>();
        for (VillagerResidentCapture.Village other : capture.villages().values()) {
            if (!other.key().equals(home) && other.world().equals(own.world())) {
                distances.put(other.key(), Math.hypot(other.center().getX() - own.center().getX(), other.center().getZ() - own.center().getZ()));
            }
        }
        // Every village within the usual reach, and always its own nearest, however far ("Normal trade
        // trips should be as long as needed to reach at least the next nearest village"), and every village whose own
        // nearest is this one ("Reverse reach"; Sandwall, with no trader, is nobody's nearest, and its
        // nearest, Hollowmead, 2,718 blocks off, is where its trade must come from).
        final Optional<String> nearestOfAll = distances.entrySet().stream()
            .min(Map.Entry.<String, Double>comparingByValue().thenComparing(Map.Entry::getKey)).map(Map.Entry::getKey);
        final Set<String> nearestTo = distances.keySet().stream()
            .filter(key -> nearest(capture, capture.villages().get(key)).filter(home::equals).isPresent())
            .collect(java.util.stream.Collectors.toSet());
        final List<String> inReach = distances.entrySet().stream()
            .filter(entry -> (entry.getValue() <= VillagerTraderRule.MAX_DISTANCE_BLOCKS || nearestOfAll.filter(entry.getKey()::equals).isPresent()
                    || nearestTo.contains(entry.getKey()))
                && !taken.contains(entry.getKey()))
            .sorted(Map.Entry.<String, Double>comparingByValue().thenComparing(Map.Entry::getKey)).map(Map.Entry::getKey).toList();
        if (inReach.isEmpty()) {
            return Plan.refused(Plan.NO_VILLAGE_IN_REACH, "No trader sent: " + (distances.isEmpty() ? "no other village is observed in this world now"
                : "no free village lies within " + (int) VillagerTraderRule.MAX_DISTANCE_BLOCKS + " blocks of " + this.labels.apply(home)
                    + ", and its nearest, " + distances.values().stream().mapToInt(Double::intValue).min().orElse(0)
                    + " blocks away, has a visitor") + ".");
        }
        final long dayTime = Math.floorMod(own.world().getTime(), 24_000L);
        final double nearest = distances.get(inReach.getFirst());
        final List<String> inTime = inReach.stream()
            .filter(key -> VillagerTraderRule.refusal(dayTime, distances.get(key), morningOnly).isEmpty()).toList();
        if (inTime.isEmpty()) {
            return Plan.refused(Plan.TIME_OF_DAY, "No trader sent: " + switch (VillagerTraderRule.refusal(dayTime, nearest, morningOnly).orElseThrow()) {
                case "night" -> "it is night";
                case "not_the_hour" -> "the road to its nearest village, " + (int) nearest
                    + " blocks, would not bring it there by day if it set out now";
                default -> "it is too late in the day to be back before dusk (" + (int) nearest + " blocks each way)";
            } + ".");
        }
        if (this.catalog.features(home, VillagerVillageFeatureKind.STORAGE).stream()
            .anyMatch(chest -> !this.contents.loaded(own.world(), chest.x(), chest.y(), chest.z()))) {
            // What it has to spare and what it lacks cannot be reckoned from chests not read.
            return Plan.refused(Plan.CHESTS_NOT_READ, "No trader sent: not all of its village's chests are loaded.");
        }
        // What the village's chests hold, and what its residents lack that those chests cannot fill.
        final Map<ItemKey, Integer> held = this.held(home, own.world());
        final List<VillagerWish> needs = new ArrayList<>();
        capture.residents().stream().filter(view -> view.villageKey().equals(home))
            .forEach(view -> needs.addAll(this.wishes.apply(view.actorId()).value().orElse(List.of())));
        final Map<ItemKey, Integer> wanted = VillagerTraderRule.wanted(needs, held, this.worth, this.anyHungry(capture, home));
        // What lies over a cap is not kept back: a wish is served from it though the rest is under the floor.
        final ToIntFunction<ItemKey> kept = item -> Math.min(this.floor.applyAsInt(item),
            held.getOrDefault(item, 0) - this.over.applyAsInt(held, item));
        final Map<String, Map<ItemKey, Integer>> hostHeld = new HashMap<>();
        final List<VillagerTraderRule.Prospect> prospects = new ArrayList<>();
        for (String key : inTime) {
            final List<VillagerWish> wished = new ArrayList<>();
            boolean read = false;
            for (VillagerResidentView view : capture.residents()) {
                if (view.villageKey().equals(key)) {
                    final Optional<List<VillagerWish>> found = this.wishes.apply(view.actorId()).value();
                    read |= found.isPresent();
                    wished.addAll(found.orElse(List.of()));
                }
            }
            hostHeld.put(key, this.held(key, own.world()));
            final Map<ItemKey, Integer> forWishes = VillagerTraderRule.servable(wished, held, hostHeld.get(key), kept, this.worth,
                this.anyHungry(capture, key));
            prospects.add(new VillagerTraderRule.Prospect(key, distances.get(key), forWishes,
                forWishes.entrySet().stream().mapToDouble(entry -> entry.getValue() * this.worth.applyAsDouble(entry.getKey())).sum(), read,
                VillagerTraderRule.unserved(wished, held, hostHeld.get(key), this.floor, this.worth, forWishes)));
        }
        final VillagerTraderRule.Prospect best = VillagerTraderRule.choose(prospects).orElseThrow();
        // Where home can serve no wish, the trip is for buying: the nearest host that holds something looked for, or
        // whose stock cannot be read; a host read to hold none of it is not worth the road.
        final Map<String, Optional<Map<ItemKey, Integer>>> offers = new HashMap<>();
        prospects.forEach(prospect -> offers.put(prospect.host(), this.offers(prospect.host(), wanted, capture)));
        final Optional<VillagerTraderRule.Prospect> seller = best.forWishes().isEmpty() && !wanted.isEmpty()
            ? prospects.stream().filter(prospect -> offers.get(prospect.host()).map(found -> !found.isEmpty()).orElse(true))
                .min(java.util.Comparator.comparing((VillagerTraderRule.Prospect prospect) -> offers.get(prospect.host()).isEmpty())
                    .thenComparingDouble(VillagerTraderRule.Prospect::distanceBlocks))
            : Optional.empty();
        final VillagerTraderRule.Prospect chosen = seller.orElse(best);
        final Map<ItemKey, Integer> load = VillagerTraderRule.load(chosen.forWishes(), held, hostHeld.get(chosen.host()), this.floor,
            item -> this.over.applyAsInt(held, item));
        final Map<ItemKey, Integer> overCap = new LinkedHashMap<>();
        load.keySet().stream().filter(item -> this.over.applyAsInt(held, item) > 0)
            .forEach(item -> overCap.put(item, this.over.applyAsInt(held, item)));
        final String others = prospects.stream().filter(prospect -> prospect != chosen)
            .map(prospect -> this.labels.apply(prospect.host()) + " " + (int) prospect.distanceBlocks() + " blocks "
                + (prospect.read() ? shown(prospect.forWishes()) + notServed(prospect) : "wishes not read")).toList().toString();
        if (load.isEmpty() && wanted.isEmpty()) {
            return Plan.refused(Plan.NOTHING_TO_CARRY, "No trader sent: village " + this.labels.apply(home)
                + " has nothing in its chests to give, and its residents lack nothing a trader could buy.");
        }
        if (load.isEmpty()) {
            // Barter only: with nothing to give it could pay for nothing.
            return Plan.refused(Plan.NOTHING_TO_CARRY, "No trader sent: village " + this.labels.apply(home) + " has nothing in its chests to give for what it looks to buy "
                + shown(wanted) + ".");
        }
        if (chosen.forWishes().isEmpty() && chosen.read() && wanted.isEmpty()) {
            return Plan.refused(Plan.NOTHING_WANTED, "No trader sent: no village in reach of " + this.labels.apply(home) + " wishes for anything its chests can spare, and "
                + "it looks to buy nothing (weighed: " + this.labels.apply(chosen.host()) + " " + (int) chosen.distanceBlocks() + " blocks {}" + notServed(chosen)
                + (prospects.size() > 1 ? ", " + others : "") + ").");
        }
        if (chosen.forWishes().isEmpty() && chosen.read() && seller.isEmpty()) {
            return Plan.refused(Plan.NOTHING_WANTED, "No trader sent: no village in reach of " + this.labels.apply(home) + " wishes for anything its chests can spare, and "
                + "no resident there can spare anything of what it looks to buy " + shown(wanted) + " (weighed: " + this.labels.apply(chosen.host()) + " "
                + (int) chosen.distanceBlocks() + " blocks {}" + notServed(chosen) + (prospects.size() > 1 ? ", " + others : "") + ").");
        }
        return new Plan(null, null, chosen, load, wanted, others, overCap, offers.get(chosen.host()));
    }

    /**
     * @return what of the wanted items a host's residents can spare, by item (any food where a food is wanted), as the trade rule counts it
     *     ({@code VillagerNeighbourTrades}: what one carries beyond what its role keeps by
     *     {@link VillagerNeedsPolicy#spare}, food of every kind together no more than {@link VillagerNeedsPolicy#spareFood},
     *     and nothing held for its own work under way); a trader buys from residents only, so the host's chests do not count. Empty when no resident's inventory could be read, so nothing is known
     */
    private Optional<Map<ItemKey, Integer>> offers(final String host, final Map<ItemKey, Integer> wanted, final VillagerResidentCapture capture) {
        final Map<ItemKey, Integer> stock = new LinkedHashMap<>();
        boolean read = false;
        for (VillagerResidentView view : capture.residents()) {
            if (view.villageKey().equals(host)) {
                final Optional<Map<ItemKey, Integer>> carries = this.carried.apply(view.actorId());
                read |= carries.isPresent();
                final Set<ItemKey> kept = this.reserved.apply(view.actorId());
                int food = carries.map(held -> VillagerNeedsPolicy.spareFood(view.professionId(), held)).orElse(0);
                // A food looked for stands for any food, so every food a resident can spare counts, under its own name.
                final java.util.LinkedHashSet<ItemKey> looked = new java.util.LinkedHashSet<>(wanted.keySet());
                if (wanted.keySet().stream().anyMatch(VillagerNeedsPolicy.FOODS::contains)) {
                    looked.addAll(VillagerNeedsPolicy.FOODS);
                }
                for (ItemKey item : looked) {
                    int spare = kept.contains(item) ? 0 : carries.map(held -> VillagerNeedsPolicy.spare(view.professionId(), held, item)).orElse(0);
                    if (VillagerNeedsPolicy.FOODS.contains(item)) {
                        spare = Math.min(spare, food);
                        food -= spare;
                    }
                    if (spare > 0) {
                        stock.merge(item, spare, Integer::sum);
                    }
                }
            }
        }
        return read ? Optional.of(stock) : Optional.empty();
    }

    /** @return what a village's chests hold, by item; empty where they are not loaded */
    private Map<ItemKey, Integer> held(final String village, final World world) {
        final Map<ItemKey, Integer> held = new LinkedHashMap<>();
        for (VillagerVillageFeatureCatalog.Feature chest : this.catalog.features(village, VillagerVillageFeatureKind.STORAGE)) {
            this.contents.contents(world, chest.x(), chest.y(), chest.z()).forEach((item, amount) -> held.merge(item, amount, Integer::sum));
        }
        return held;
    }

    /**
     * Says where a village's trader would go now and what for, for an operator before a trip
     * ({@code /epicaivillagers trader plan}); nothing is sent. The morning limit is left out, as in an operator's send.
     *
     * @param villageKey the trader's village
     * @param capture the latest capture
     * @param taken villages a trader is in or on its way to
     * @return one line: the chosen host and what it lacks that home can serve, or why nobody would go
     */
    String prospect(final String villageKey, final VillagerResidentCapture capture, final Set<String> taken) {
        if (!capture.complete()) {
            return "No trader plan: Villagers has no complete view of the residents yet.";
        }
        final Plan plan = this.plan(villageKey, capture, false, taken);
        if (plan.refusal != null) {
            return plan.refusal.replaceFirst("^No trader sent", "No trader would go");
        }
        return "A trader of " + this.labels.apply(villageKey) + " would go to " + this.labels.apply(plan.chosen.host()) + " ("
            + (int) plan.chosen.distanceBlocks() + " blocks): its residents " + (plan.chosen.read()
                ? "lack " + shown(plan.chosen.forWishes()) + " that home can serve (catalog worth " + String.format(java.util.Locale.ROOT, "%.2f", plan.chosen.worth()) + ")"
                    + notServed(plan.chosen)
                : "have wishes Villagers cannot read now")
            + "; as surplus " + shown(plan.extra()) + plan.overCapClause() + "; it looks for " + shown(plan.wanted)
            + (plan.wanted.isEmpty() ? "" : plan.offers.map(found -> ", of which the host's residents can spare " + shown(found)).orElse(", and what the host's residents carry cannot be read"))
            + "; other villages in reach: " + plan.others + ".";
    }

    /** @return the wishes home brings nothing for and why, as a clause, or nothing when every wish is served */
    private static String notServed(final VillagerTraderRule.Prospect prospect) {
        return prospect.unserved().isEmpty() ? "" : ", not served " + prospect.unserved();
    }

    /** @return goods by item key in the key's order, as an operator's line shows them */
    static String shown(final Map<ItemKey, Integer> goods) {
        final Map<String, Integer> shown = new java.util.TreeMap<>();
        goods.forEach((item, amount) -> shown.put(item.value(), amount));
        return shown.toString();
    }

    /**
     * A decided trip, or the reason there is none: {@code refusal} is the sentence an operator reads, whose village
     * names, distances and goods change from one look to the next, and {@code reason} the kind of refusal, one of the
     * constants here, which stays the same while the cause does, so the owner can say a village's reason once per
     * change ({@link VillagerTraderWaits}). Both are null for a decided trip.
     */
    record Plan(
        String refusal, String reason, VillagerTraderRule.Prospect chosen, Map<ItemKey, Integer> load, Map<ItemKey, Integer> wanted,
        String others, Map<ItemKey, Integer> overCap, Optional<Map<ItemKey, Integer>> offers
    ) {
        /** The village or every other one is not observed, or the only ones in reach have a visitor. */
        static final String NO_VILLAGE_IN_REACH = "no_village_in_reach";
        /** Night, past the hour a trader leaves by, or not the hour that brings a long road there by day. */
        static final String TIME_OF_DAY = "time_of_day";
        /** A chest of the village is not loaded, so what it spares and lacks is not known. */
        static final String CHESTS_NOT_READ = "chests_not_read";
        /** Its chests hold nothing above the floor to take along. */
        static final String NOTHING_TO_CARRY = "nothing_to_carry";
        /** No village in reach wishes for what it could bring, and it buys nothing or nobody there spares what it looks for. */
        static final String NOTHING_WANTED = "nothing_wanted";

        static Plan refused(final String reason, final String why) {
            return new Plan(why, reason, null, Map.of(), Map.of(), "[]", Map.of(), Optional.empty());
        }

        /** @return which of the load lies over a storage cap at home and by how much, as a clause, or nothing */
        String overCapClause() {
            return this.overCap.isEmpty() ? "" : " (over a cap at home, so taken first: " + shown(this.overCap) + ")";
        }

        /** @return the load beyond what is taken for the host's wishes */
        Map<ItemKey, Integer> extra() {
            final Map<ItemKey, Integer> extra = new LinkedHashMap<>(this.load);
            extra.keySet().removeAll(this.chosen.forWishes().keySet());
            return extra;
        }
    }
}
