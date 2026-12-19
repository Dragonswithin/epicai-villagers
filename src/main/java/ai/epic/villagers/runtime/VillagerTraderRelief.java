package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerVisitId;
import ai.epic.villagers.population.VillagerTraderTripStore;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Starts relief trips ("Let traders reach it"): for a village with no first step or no
 * way to wood ({@link VillagerReliefRule#served}) the nearest village that may give sends its trader, or
 * with none a resident standing in, whatever the distance, with a first step taken from its own chests
 * as a gift ({@link VillagerReliefRule#load}). Villages in need are served in
 * {@link VillagerReliefRule#order}: never served first, then the one whose last relief set out longest
 * ago, kept over a restart by {@link VillagerTraderTripStore#reliefSetOut}; a supplier that waits for
 * the hour that brings it there by day is not taken by a later one in the same look; and a supplier
 * sends one relief trip a day of game time, whoever goes ({@link #RELIEF_GAP_TICKS}, kept by
 * {@link VillagerTraderTripStore#reliefSentFrom}). When no village can give, one plain line a day says
 * why for each village asked.
 *
 * <p>The trip itself, once begun, is {@link VillagerTravellingTraders}' like any other: this owner
 * reads the trips under way and begins one only through the narrow {@link Trips} port, which puts the
 * trip among the trips, holds the trader and stores it. The villages' counts and the traders' natures
 * come from the host ({@link VillagerTravellingTraders.Relief}); without them no relief trip starts.
 * State lives in memory but for the store's two times; server-thread only.</p>
 */
final class VillagerTraderRelief {
    /** Game time a village waits after sending relief before it sends more: one Minecraft day. */
    static final long RELIEF_GAP_TICKS = 24_000L;
    /** Why a supplier that can give does not send relief yet: the road would not bring it there by day. */
    private static final String WAITS_FOR_THE_HOUR = "it waits for the hour that brings it there by day";

    /** What a relief trip needs of the trips owner. */
    interface Trips {
        /** @return the trips under way */
        Collection<VillagerTraderTrip> under();

        /** @return whether a resident is free, at home, on no trip and not just back from one, so it may go */
        boolean mayGo(VillagerResidentView view, Set<ActorId> reflexing, Set<ActorId> busy);

        /** @return whether a village holds its trips after a death on one */
        boolean held(String villageKey);

        /** @return what a resident carries now */
        Map<ItemKey, Integer> carried(ActorId actorId);

        /** Puts a new trip among the trips, holds its trader, keeps its departure day and stores it. */
        void begin(VillagerTraderTrip trip, VillagerResidentView trader, long currentTick);
    }

    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerStorehouse.ContentsReader contents;
    private final VillagerTraderTripStore store;
    private final Function<String, String> labels;
    private final Logger logger;
    private final Trips trips;
    /** The villages' counts and traders' natures for relief; null until the host supplies them, and then no relief trip starts. */
    private VillagerTravellingTraders.Relief relief;
    /** The world day on which a village in need was last told no village can supply it. */
    private final Map<String, Long> reliefSaid = new HashMap<>();

    /**
     * @param catalog villages' chests, from which a load is queued
     * @param contents reads a chest's contents
     * @param store when relief last set out for and from each village
     * @param labels a village's name beside its key, for log lines
     * @param logger where relief trips, and a village nobody can supply, are said
     * @param trips the trips owner's narrow port
     */
    VillagerTraderRelief(
        final VillagerVillageFeatureCatalog catalog,
        final VillagerStorehouse.ContentsReader contents,
        final VillagerTraderTripStore store,
        final Function<String, String> labels,
        final Logger logger,
        final Trips trips
    ) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.contents = Objects.requireNonNull(contents, "contents");
        this.store = Objects.requireNonNull(store, "store");
        this.labels = Objects.requireNonNull(labels, "labels");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.trips = Objects.requireNonNull(trips, "trips");
    }

    /** @param relief the villages' counts and the traders' natures; relief starts once given */
    void relief(final VillagerTravellingTraders.Relief relief) {
        this.relief = Objects.requireNonNull(relief, "relief");
    }

    /**
     * Starts at most one relief trip for each village served ({@link VillagerReliefRule#served}) that none is on
     * its way to: from the nearest village of its world that may give ({@link VillagerReliefRule#load}), by its
     * merchant or trader, or with none by one resident standing in, at the hour that brings it there by day. When
     * no village can give, one plain line a day names every village asked, nearest first, and why each cannot: what it
     * keeps, or what it has to give and what holds its trader. A village that could give and only waits ends the
     * asking: none farther is asked meanwhile. Villages are looked at in {@link VillagerReliefRule#order}, by when relief
     * last set out for each as the trip store keeps it, so that one village does not take every free trader by its key.
     * A supplier that can give one village but waits for the hour that brings it there by day is kept for that village
     * for the rest of the look (Minds, 2026-11-13): a village later in the order passes it, saying so, and asks farther.
     */
    void tick(
        final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> reflexing,
        final Set<ActorId> busy
    ) {
        if (this.relief == null) {
            return;
        }
        // Each village's counts are read once a look: they read pockets, chests and field cells.
        final Map<String, VillagerReliefRule.Village> facts = new HashMap<>();
        final Function<String, VillagerReliefRule.Village> read = key -> facts.computeIfAbsent(key, found -> this.relief.village(found, capture));
        final Map<String, VillagerResidentCapture.Village> villages = new HashMap<>();
        capture.villages().values().forEach(village -> villages.put(village.key(), village));
        // A supplier that can give but waits for the hour is kept, this look, for the village earlier in the order.
        final Map<String, String> waitedFor = new HashMap<>();
        for (String key : VillagerReliefRule.order(villages.keySet(), village -> {
            final java.util.OptionalLong then = this.store.reliefSetOut(village);
            return then.isEmpty() ? then
                : java.util.OptionalLong.of(Math.max(0L, villages.get(village).world().getGameTime() - then.getAsLong()));
        })) {
            final VillagerResidentCapture.Village needy = villages.get(key);
            if (this.trips.under().stream().anyMatch(trip -> trip.relief && trip.host.equals(needy.key()))) {
                continue;
            }
            final VillagerReliefRule.Village need = read.apply(needy.key());
            if (!VillagerReliefRule.served(need)) {
                this.reliefSaid.remove(needy.key());
                continue;
            }
            final long dayTime = Math.floorMod(needy.world().getTime(), 24_000L);
            // Every village asked, nearest first, with why it cannot give now (Minds, 2026-11-13: "the nearest has nothing"
            // is not "the one that has logs has its trader away").
            final List<String> asked = new ArrayList<>();
            boolean sent = false;
            for (VillagerResidentCapture.Village supplier : capture.villages().values().stream()
                .filter(other -> !other.key().equals(needy.key()) && other.world().equals(needy.world()))
                .sorted(java.util.Comparator.comparingDouble(other -> other.center().distanceSquared(needy.center()))).toList()) {
                final String name = this.labels.apply(supplier.key());
                final double distance = Math.hypot(supplier.center().getX() - needy.center().getX(), supplier.center().getZ() - needy.center().getZ());
                if (waitedFor.containsKey(supplier.key())) {
                    // Kept for a village before this one in the order; one farther may still give.
                    asked.add(name + " (" + (int) distance + " blocks): waits to serve " + this.labels.apply(waitedFor.get(supplier.key())) + " first");
                    continue;
                }
                final VillagerReliefRule.Village gives = read.apply(supplier.key());
                final Optional<VillagerResidentView> trader = this.reliefTrader(supplier.key(), capture, reflexing, busy);
                final Map<ItemKey, Integer> load = VillagerReliefRule.load(gives, need,
                    trader.map(view -> this.relief.generosity(view.resident().identityId())).orElse(1.0D));
                final String why = alarmed.contains(supplier.key()) ? "its alarm is up"
                    : this.trips.held(supplier.key()) ? "it holds its trips since a trader of its was killed on one"
                    : this.trips.under().stream().anyMatch(trip -> trip.home.equals(supplier.key())) ? "its trader is away"
                    : this.sentReliefToday(supplier) ? "it sent relief within the day"
                    : load.isEmpty() ? VillagerReliefRule.refusal(gives, need)
                    : trader.isEmpty() ? "nobody of it is free to go now"
                    : !VillagerReliefRule.leavesNow(dayTime, distance, VillagerTraderRule.LOADING_ALLOWANCE_TICKS)
                        ? WAITS_FOR_THE_HOUR : null;
                if (why == null) {
                    this.startRelief(trader.orElseThrow(), needy.key(), load, distance, need, currentTick);
                    try {
                        this.store.reliefSentFrom(supplier.key(), supplier.world().getGameTime());
                        this.store.reliefSetOut(needy.key(), needy.world().getGameTime());
                    } catch (IOException failure) {
                        this.logger.warning("When relief set out for " + this.labels.apply(needy.key()) + " was not kept ("
                            + failure.getMessage() + ").");
                    }
                    sent = true;
                    break;
                }
                asked.add(name + " (" + (int) distance + " blocks): " + (load.isEmpty() ? "keeps what it has, " + why
                    : "has " + VillagerTraderPlanner.shown(load) + " to give, but " + why));
                if (!load.isEmpty()) {
                    // It can give and will go when it may: nobody farther is asked meanwhile.
                    if (WAITS_FOR_THE_HOUR.equals(why)) {
                        waitedFor.put(supplier.key(), needy.key());
                    }
                    break;
                }
            }
            final long day = needy.world().getFullTime() / 24_000L;
            if (sent) {
                this.reliefSaid.remove(needy.key());
            } else if (!Long.valueOf(day).equals(this.reliefSaid.put(needy.key(), day))) {
                VillagerActivityLogger.plain(this.logger).info("No village can supply " + this.labels.apply(needy.key()) + " now ("
                    + VillagerReliefRule.reason(need) + "; " + VillagerReliefRule.stock(need) + "), asked nearest first: "
                    + (asked.isEmpty() ? "there is no other village in its world" : String.join("; ", asked)) + ".");
            }
        }
    }

    /**
     * Whether a village has sent relief within the last {@link #RELIEF_GAP_TICKS} of its world's game time, which
     * {@code /time set} does not move: one relief trip from a supplier a day, whoever goes (Minds, 2026-11-13: three
     * residents of Hollowmead were sent to Sandwall in one evening, the limit having been each trader's own).
     */
    private boolean sentReliefToday(final VillagerResidentCapture.Village supplier) {
        final java.util.OptionalLong sent = this.store.reliefSentFrom(supplier.key());
        return sent.isPresent() && supplier.world().getGameTime() - sent.getAsLong() < RELIEF_GAP_TICKS
            && supplier.world().getGameTime() >= sent.getAsLong();
    }

    /** A village's merchant or trader, else one resident to stand in, free, at home and not just back from a trip. */
    private Optional<VillagerResidentView> reliefTrader(
        final String villageKey, final VillagerResidentCapture capture, final Set<ActorId> reflexing, final Set<ActorId> busy
    ) {
        return capture.residents().stream()
            .filter(view -> view.villageKey().equals(villageKey) && !view.onDuty()
                && !ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isGuardRole(view.professionId())
                && !VillagerFarmWorkCoordinator.farms(view, capture))
            .filter(view -> this.trips.mayGo(view, reflexing, busy))
            .min(java.util.Comparator.comparing((VillagerResidentView view) -> !VillagerTraderRule.trader(view.professionId()))
                .thenComparing(view -> VillagerCraftingRules.CRAFTER_ROLES.contains(view.professionId()) || "miner".equals(view.professionId())
                    || VillagerCraftingRules.standInCrafter(view, capture) || VillagerQuarry.standInMiner(view, capture))
                .thenComparing(view -> view.actorId().toString()));
    }

    private void startRelief(
        final VillagerResidentView trader, final String host, final Map<ItemKey, Integer> load, final double distance,
        final VillagerReliefRule.Village need, final long currentTick
    ) {
        final String home = trader.villageKey();
        final String name = trader.resident().identityName();
        final boolean standIn = !VillagerTraderRule.trader(trader.professionId());
        final VillagerTraderTrip trip = new VillagerTraderTrip(VillagerVisitId.random(), trader.actorId(), trader.resident().identityId(), name, home,
            host, currentTick, standIn);
        trip.relief = true;
        trip.distance = distance;
        trip.before = this.trips.carried(trader.actorId());
        final List<VillagerVillageFeatureCatalog.Feature> chests = this.catalog.features(home, VillagerVillageFeatureKind.STORAGE);
        for (Map.Entry<ItemKey, Integer> take : load.entrySet()) {
            int left = take.getValue();
            for (VillagerVillageFeatureCatalog.Feature chest : chests) {
                final int there = Math.min(left, this.contents.contents(trader.world(), chest.x(), chest.y(), chest.z()).getOrDefault(take.getKey(), 0));
                if (there > 0) {
                    trip.queue.add(new VillagerTraderTrip.Step(chest, take.getKey(), there));
                    left -= there;
                }
            }
        }
        this.trips.begin(trip, trader, currentTick);
        VillagerActivityLogger.plain(this.logger).info("Trader " + name + " of " + this.labels.apply(home) + " sets out for " + this.labels.apply(host)
            + " (" + (int) distance + " blocks, about " + VillagerTraderRule.travelTicks(distance) + " ticks of road) with relief: takes "
            + VillagerTraderPlanner.shown(load) + " as a gift, keeping " + VillagerReliefRule.keptEach(need) + " loaves a resident at home; "
            + this.labels.apply(host) + " is served as " + VillagerReliefRule.reason(need)
            + (VillagerReliefRule.inNeed(need) ? ": " + need.hungry() + " of " + need.residents()
                + " residents starve or are at the edge, its chests hold no food and nothing grows" : "")
            + (VillagerReliefRule.woodless(need) ? ": it holds no log, plank or hoe and knows no tree to fell" : "")
            + (standIn ? "; it stands in, its village having no trader" : "") + ".");
    }
}
