package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.ToDoubleFunction;
import java.util.function.ToIntFunction;

/**
 * The rules of a travelling trader's trip (Villagers API 2.15; villagers who go
 * from village to village to trade, so a village gets what it cannot make), as pure functions for
 * {@link VillagerTravellingTraders}: who is a trader, whether a trip fits into the day, how long it
 * may stay, what it takes along and what it looks to buy.
 *
 * <p>A trader is a resident of one of the {@link #TRADER_ROLES}. The road is Core's simulated
 * transit, a straight line at two blocks a second ({@link #TICKS_PER_BLOCK}), so a trip's times
 * follow from the distance alone. A trader never travels at night and never stays the night by
 * plan: it sets out only between dawn and {@link #LEAVE_UNTIL_TICK} of the world's day, to a
 * village within {@link #MAX_DISTANCE_BLOCKS}, and only when the way out, at least
 * {@link #MIN_STAY_TICKS} there and the way back end {@link #HOME_ALLOWANCE_TICKS} before {@link #DUSK_TICK}; it
 * stays at most {@link #STAY_TICKS} and leaves the host by {@link #leaveHostBy}. Its own nearest village it may always
 * reach, however far ("Normal trade trips should be as long as needed to reach at least the next
 * nearest village"), and every village whose own nearest is the trader's ("Reverse reach"): such a
 * {@link #longRoad} is not bound to one day, as a relief trip is not; it sets out at the
 * hour that brings it there by day ({@link VillagerReliefRule#leavesNow}), stays {@link #STAY_TICKS}, and leaves at
 * the hour that brings it home by day, the night included where it must. It visits the village whose
 * residents' wishes its own chests serve best ({@link #choose}) and takes what they wish for first
 * ({@link #servable}; {@link #unserved} says why a wish is not served), then its village's surplus ({@link #load}): of each item the storehouse holds
 * beyond its floor, at most one stack, the largest surpluses first, {@link #MAX_STACKS} kinds at
 * most, nothing the host's own chests hold beyond the floor, and what lies over a storage cap at
 * home before the rest ("What is over a cap is still picked up and used first to
 * fill spent dirt pits and as a trader's surplus"). It looks to buy what residents at home lack and
 * their own chests cannot fill now ({@link #wanted}), raw goods included, whether or not somebody
 * at home could make it. The floor is half an item's storage cap, less for iron and string ({@link #keeps}). Bukkit-free.</p>
 */
public final class VillagerTraderRule {
    /** Roles whose residents travel to trade. */
    public static final Set<String> TRADER_ROLES = Set.of("merchant", "trader");
    /** How far the host village may lie, in blocks across. */
    public static final double MAX_DISTANCE_BLOCKS = 600.0D;
    /** Longest stay in the host village, in ticks (five minutes). */
    public static final long STAY_TICKS = 6_000L;
    /** Shortest stay a trip is worth making for, in ticks. */
    public static final long MIN_STAY_TICKS = 1_200L;
    /** Time a trip's plan leaves for loading at the home chests before the road, in ticks. */
    public static final long LOADING_ALLOWANCE_TICKS = 600L;
    /**
     * Time a trip's plan leaves between the end of the road home and dusk, in ticks: the road's own start and
     * setting down, the walk to the chest and the unloading (live 2026-11-11 on the test server: a trader that left its
     * host on the last tick was home 260 ticks after dusk and was chased from its chest by a monster).
     */
    public static final long HOME_ALLOWANCE_TICKS = 600L;
    /** The shortest stay a loaded trader still takes the road for, in ticks. */
    public static final long SHORTEST_STAY_TICKS = 200L;
    /** Ticks Core's simulated transit takes for a block: two blocks a second. */
    public static final long TICKS_PER_BLOCK = 10L;
    /** Day tick after which a trader no longer sets out. */
    public static final long LEAVE_UNTIL_TICK = 6_000L;
    /** Day tick by which a trader is to be home. */
    public static final long DUSK_TICK = 12_000L;
    /** Worlds days between one trader's departures. */
    public static final long DAYS_BETWEEN_TRIPS = 2L;
    /** Kinds of goods a trader takes along at most. */
    public static final int MAX_STACKS = 9;
    /** Items of one kind a trader takes along at most. */
    public static final int STACK = 64;

    /** Raw iron a village keeps back from its trader: three buckets' worth, for its own smelting. */
    public static final int RAW_IRON_KEPT = 9;
    /**
     * String a village keeps back from its trader: one fishing rod's worth (on how villages come by
     * string: "Both, plus trade from fishing junk": what a fishing village catches beyond its own rod goes to traders, so
     * that string spreads).
     */
    public static final int STRING_KEPT = 2;
    private static final Set<String> IRON_GOODS = Set.of("minecraft:iron_ingot", "minecraft:bucket");

    private VillagerTraderRule() {
    }

    /**
     * The storehouse floor of an item: how many a village keeps back from its trader. Half its storage cap, but
     * for iron less, so that it is traded at all ("Iron will be a great trade irem"; half the
     * caps kept 64 raw iron and 32 ingots or buckets back, more than a village's miners bring up in days): no
     * ingot or bucket in the chests is kept back, since a resident that needs one has taken it already, and
     * {@link #RAW_IRON_KEPT} raw iron at most.
     *
     * @param item the item
     * @param cap its storage cap
     * @return the floor
     */
    public static int keeps(final ItemKey item, final int cap) {
        if (IRON_GOODS.contains(item.value())) {
            return 0;
        }
        if (item.value().equals("minecraft:string")) {
            return Math.min(STRING_KEPT, cap / 2);
        }
        return item.value().equals("minecraft:raw_iron") ? Math.min(RAW_IRON_KEPT, cap / 2) : cap / 2;
    }

    /**
     * @param professionId a resident's role
     * @return whether residents of the role travel to trade
     */
    public static boolean trader(final String professionId) {
        return TRADER_ROLES.contains(professionId);
    }

    /**
     * @param distanceBlocks the distance between the villages
     * @return ticks the road takes one way
     */
    public static long travelTicks(final double distanceBlocks) {
        return (long) Math.ceil(distanceBlocks * TICKS_PER_BLOCK);
    }

    /**
     * @param distanceBlocks the distance between the villages
     * @return whether the road is longer than {@link #MAX_DISTANCE_BLOCKS}: a trip to the trader's nearest village, or to one
     *     whose own nearest is the trader's, only, not bound to one day
     */
    public static boolean longRoad(final double distanceBlocks) {
        return distanceBlocks > MAX_DISTANCE_BLOCKS;
    }

    /**
     * Says why a trader may not set out now.
     *
     * @param dayTime the world's time of day, 0 at dawn to 23,999
     * @param distanceBlocks the distance to the host village
     * @param morningOnly whether the morning limit applies, which an operator's send ignores
     * @return {@code night}, {@code too_late}, {@code not_the_hour} (a {@link #longRoad} that would not bring it there by
     *     day if it set out now, loading included), or empty when it may go
     */
    public static Optional<String> refusal(final long dayTime, final double distanceBlocks, final boolean morningOnly) {
        if (longRoad(distanceBlocks)) {
            return VillagerReliefRule.leavesNow(dayTime, distanceBlocks, LOADING_ALLOWANCE_TICKS) ? Optional.empty()
                : Optional.of("not_the_hour");
        }
        if (dayTime >= DUSK_TICK) {
            return Optional.of("night");
        }
        if (morningOnly && dayTime >= LEAVE_UNTIL_TICK
            || dayTime + LOADING_ALLOWANCE_TICKS + 2L * travelTicks(distanceBlocks) + MIN_STAY_TICKS + HOME_ALLOWANCE_TICKS > DUSK_TICK) {
            return Optional.of("too_late");
        }
        return Optional.empty();
    }

    /**
     * Says whether a loaded trader may still take the road. Setting out already left room for the
     * loading ({@link #LOADING_ALLOWANCE_TICKS}); once loaded it goes as long as the way there, a
     * stay of {@link #SHORTEST_STAY_TICKS} and the way back end {@link #HOME_ALLOWANCE_TICKS} before dusk, so a slow walk to the
     * chest shortens the stay and does not call the trip off (live 2026-11-11 on the test server: a trader
     * sent at day tick 1,020 finished loading at 1,460 and stayed home, 20 ticks too late).
     *
     * @param dayTime the world's time of day when loading ended
     * @param distanceBlocks the distance to the host village
     * @return true when it is too late to go
     */
    public static boolean tooLateForTheRoad(final long dayTime, final double distanceBlocks) {
        return dayTime >= DUSK_TICK || dayTime + 2L * travelTicks(distanceBlocks) + SHORTEST_STAY_TICKS + HOME_ALLOWANCE_TICKS > DUSK_TICK;
    }

    /**
     * @param distanceBlocks the distance between the villages
     * @return the day tick by which a trader must leave the host to be home and unloaded before dusk
     */
    public static long leaveHostBy(final double distanceBlocks) {
        return DUSK_TICK - HOME_ALLOWANCE_TICKS - travelTicks(distanceBlocks);
    }

    /**
     * @param arrivalDayTime the world's time of day at arrival
     * @param distanceBlocks the distance between the villages
     * @return how long it stays, at most {@link #STAY_TICKS} and none when it arrived too late
     */
    public static long stayTicks(final long arrivalDayTime, final double distanceBlocks) {
        return Math.max(0L, Math.min(STAY_TICKS, leaveHostBy(distanceBlocks) - arrivalDayTime));
    }

    /**
     * Picks what a trader takes from its village's storehouse.
     *
     * @param held what the village's chests hold, by item
     * @param floor how many of an item the village keeps
     * @return item to amount, the largest surpluses first
     */
    public static Map<ItemKey, Integer> surplus(final Map<ItemKey, Integer> held, final ToIntFunction<ItemKey> floor) {
        final Map<ItemKey, Integer> taken = new LinkedHashMap<>();
        held.entrySet().stream()
            .map(entry -> Map.entry(entry.getKey(), Math.min(STACK, entry.getValue() - floor.applyAsInt(entry.getKey()))))
            .filter(entry -> entry.getValue() > 0)
            .sorted(Map.Entry.<ItemKey, Integer>comparingByValue().reversed().thenComparing(entry -> entry.getKey().value()))
            .limit(MAX_STACKS)
            .forEach(entry -> taken.put(entry.getKey(), entry.getValue()));
        return taken;
    }

    /**
     * Lists what a trader looks to buy for its village ("Every unfilled need the
     * village's own chests cannot fill now, raw goods included, needs before wants"). The wishes are
     * taken in that order, food wants last, and each draws on what the chests hold of its accepted
     * items; what a wish still misses after that is looked for, as the first of its accepted items
     * the catalog prices, since nothing else can be bought. Whether somebody at home could make
     * the item is not asked. A food so named stands for any food: {@code VillagerTraderPlanner} weighs
     * a host by every food its residents can spare and {@code VillagerTravellingTraders.shopping}
     * buys whichever it finds.
     *
     * @param wishes the unfilled needs and wants of the village's residents
     * @param homeHeld what the village's chests hold, by item
     * @param worth an item's catalog worth, 0 when it has none
     * @param foodFirst whether anyone of the village is hungry: then every food wish comes first ("A
     *     starving villager should value food over emeralds or other items in a trade or deal")
     * @return item to amount, in the order met, a stack of a kind and {@link #MAX_STACKS} kinds at most
     */
    public static Map<ItemKey, Integer> wanted(
        final Collection<VillagerWish> wishes, final Map<ItemKey, Integer> homeHeld, final ToDoubleFunction<ItemKey> worth,
        final boolean foodFirst
    ) {
        final List<VillagerWish> ordered = new ArrayList<>(wishes);
        ordered.sort(Comparator.comparingInt(wish -> foodFirst && wish.purpose() == VillagerWishPurpose.FOOD ? -1
            : wish.kind() == VillagerWishKind.NEED ? 0 : wish.purpose() == VillagerWishPurpose.FOOD ? 2 : 1));
        final Map<ItemKey, Integer> left = new LinkedHashMap<>(homeHeld);
        final Map<ItemKey, Integer> wanted = new LinkedHashMap<>();
        for (VillagerWish wish : ordered) {
            int missing = wish.missing();
            for (ItemKey item : wish.accepted()) {
                final int drawn = Math.min(missing, left.getOrDefault(item, 0));
                left.merge(item, -drawn, Integer::sum);
                missing -= drawn;
            }
            final Optional<ItemKey> priced = wish.accepted().stream().filter(item -> worth.applyAsDouble(item) > 0.0D).findFirst();
            if (missing > 0 && priced.isPresent() && (wanted.containsKey(priced.orElseThrow()) || wanted.size() < MAX_STACKS)) {
                wanted.merge(priced.orElseThrow(), missing, (had, more) -> Math.min(STACK, had + more));
                wanted.computeIfPresent(priced.orElseThrow(), (item, amount) -> Math.min(STACK, amount));
            }
        }
        return wanted;
    }

    /**
     * One village a trader could visit, and what it could bring there.
     *
     * @param host the village's key
     * @param distanceBlocks its distance from the trader's village
     * @param forWishes what home's chests can spare of the things the host's residents wish for, item
     *     to amount
     * @param worth what {@code forWishes} is worth in the trade catalog
     * @param read whether any of the host's residents' wishes could be read
     * @param unserved each wish home brings nothing for, with the reason ({@link #unserved})
     */
    public record Prospect(
        String host, double distanceBlocks, Map<ItemKey, Integer> forWishes, double worth, boolean read, List<String> unserved
    ) {
        /** Copies the goods and the reasons. */
        public Prospect {
            forWishes = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(forWishes));
            unserved = List.copyOf(unserved);
        }
    }

    /**
     * Says, for each of a host's wishes that {@link #servable} brings nothing for, why: the host's
     * own chests fill it, the catalog prices none of its items, or home holds no more of it than it
     * keeps. Wishes for the same item with the same reason are counted together.
     *
     * @param hostWishes the unfilled wishes of the host's residents
     * @param homeHeld what the home village's chests hold, by item
     * @param hostHeld what the host's chests hold, by item; empty when they cannot be read
     * @param floor how many of an item a village keeps
     * @param worth an item's catalog worth, 0 when it has none
     * @param served what {@link #servable} takes for the same wishes
     * @return one entry a wished item, as {@code item xN: reason}, in the order met
     */
    public static List<String> unserved(
        final Collection<VillagerWish> hostWishes, final Map<ItemKey, Integer> homeHeld, final Map<ItemKey, Integer> hostHeld,
        final ToIntFunction<ItemKey> floor, final ToDoubleFunction<ItemKey> worth, final Map<ItemKey, Integer> served
    ) {
        final Map<String, Integer> reasons = new LinkedHashMap<>();
        for (VillagerWish wish : hostWishes) {
            if (wish.accepted().stream().anyMatch(served::containsKey)) {
                continue;
            }
            final Optional<ItemKey> priced = wish.accepted().stream().filter(item -> worth.applyAsDouble(item) > 0.0D).findFirst();
            final ItemKey named = priced.orElse(wish.preferred());
            final String why = wish.accepted().stream().anyMatch(item -> hostHeld.getOrDefault(item, 0) > floor.applyAsInt(item))
                ? "the host's own chests hold it"
                : priced.isEmpty() ? "the catalog does not price it"
                : "home holds " + homeHeld.getOrDefault(named, 0) + " and keeps " + floor.applyAsInt(named);
            reasons.merge(named.value() + "|" + why, wish.missing(), Integer::sum);
        }
        return reasons.entrySet().stream().map(entry -> entry.getKey().substring(0, entry.getKey().indexOf('|')) + " x" + entry.getValue()
            + ": " + entry.getKey().substring(entry.getKey().indexOf('|') + 1)).toList();
    }

    /**
     * Picks what a trader's village can bring a host for its residents' unfilled wishes: for each
     * wish, needs first, the first accepted item the catalog prices that home holds beyond its
     * floor, as many as are missing, a stack of a kind and {@link #MAX_STACKS} kinds at most. A wish
     * the host's own chests can fill (an accepted item held there beyond the floor) is left to
     * them, and an item the catalog does not price is left out, since nobody can buy it.
     *
     * @param hostWishes the unfilled wishes of the host's residents
     * @param homeHeld what the home village's chests hold, by item
     * @param hostHeld what the host's chests hold, by item; empty when they cannot be read
     * @param floor how many of an item a village keeps, less whatever of it lies over its cap
     * @param worth an item's catalog worth, 0 when it has none
     * @param foodFirst whether anyone of the host is hungry: then its food wishes are served first
     * @return item to amount, in the order of the wishes
     */
    public static Map<ItemKey, Integer> servable(
        final Collection<VillagerWish> hostWishes, final Map<ItemKey, Integer> homeHeld, final Map<ItemKey, Integer> hostHeld,
        final ToIntFunction<ItemKey> floor, final ToDoubleFunction<ItemKey> worth, final boolean foodFirst
    ) {
        final Map<ItemKey, Integer> taken = new LinkedHashMap<>();
        final List<VillagerWish> ordered = new ArrayList<>(hostWishes);
        ordered.sort(Comparator.comparingInt(wish -> foodFirst && wish.purpose() == VillagerWishPurpose.FOOD ? -1
            : wish.kind() == VillagerWishKind.NEED ? 0 : 1));
        for (VillagerWish wish : ordered) {
            if (wish.accepted().stream().anyMatch(item -> hostHeld.getOrDefault(item, 0) > floor.applyAsInt(item))) {
                continue;
            }
            for (ItemKey item : wish.accepted()) {
                final int spare = Math.min(STACK, homeHeld.getOrDefault(item, 0) - floor.applyAsInt(item)) - taken.getOrDefault(item, 0);
                if (spare > 0 && worth.applyAsDouble(item) > 0.0D && (taken.containsKey(item) || taken.size() < MAX_STACKS)) {
                    taken.merge(item, Math.min(spare, wish.missing()), Integer::sum);
                    break;
                }
            }
        }
        return taken;
    }

    /**
     * Picks a trader's whole load: what the host's residents wish for first, then the village's
     * surplus ({@link #surplus}) of other things, leaving out what the host's own chests hold beyond
     * the floor, {@link #MAX_STACKS} kinds in all.
     *
     * @param forWishes what it takes for the host's wishes ({@link #servable})
     * @param homeHeld what the home village's chests hold, by item
     * @param hostHeld what the host's chests hold, by item; empty when they cannot be read
     * @param floor how many of an item a village keeps
     * @param over how many of an item at home lie over its cap; those kinds go first among the surplus
     * @return item to amount, the goods for wishes first
     */
    public static Map<ItemKey, Integer> load(
        final Map<ItemKey, Integer> forWishes, final Map<ItemKey, Integer> homeHeld, final Map<ItemKey, Integer> hostHeld,
        final ToIntFunction<ItemKey> floor, final ToIntFunction<ItemKey> over
    ) {
        final Map<ItemKey, Integer> taken = new LinkedHashMap<>(forWishes);
        final Map<ItemKey, Integer> rest = new LinkedHashMap<>(homeHeld);
        rest.keySet().removeIf(item -> taken.containsKey(item) || hostHeld.getOrDefault(item, 0) > floor.applyAsInt(item));
        // What lies over a cap is spent first, the most over first; then the plain surplus.
        final Map<ItemKey, Integer> first = new LinkedHashMap<>();
        rest.keySet().stream().filter(item -> over.applyAsInt(item) > 0)
            .sorted(Comparator.comparingInt((ItemKey item) -> -over.applyAsInt(item)).thenComparing(ItemKey::value))
            .forEach(item -> first.put(item, Math.min(STACK, Math.max(over.applyAsInt(item), rest.get(item) - floor.applyAsInt(item)))));
        rest.keySet().removeAll(first.keySet());
        first.putAll(surplus(rest, floor));
        for (Map.Entry<ItemKey, Integer> more : first.entrySet()) {
            if (taken.size() >= MAX_STACKS) {
                break;
            }
            taken.put(more.getKey(), more.getValue());
        }
        return taken;
    }

    /**
     * Picks the village a trader visits: the one whose wishes its village can serve to the greatest
     * catalog worth, the nearest among equals (so the nearest when none wishes for anything home has).
     *
     * @param prospects the villages it may reach now, none of them with a visitor
     * @return the chosen village, empty when there is none
     */
    public static Optional<Prospect> choose(final Collection<Prospect> prospects) {
        return prospects.stream().min(Comparator.comparingDouble((Prospect prospect) -> -prospect.worth())
            .thenComparingDouble(Prospect::distanceBlocks).thenComparing(Prospect::host));
    }
}
