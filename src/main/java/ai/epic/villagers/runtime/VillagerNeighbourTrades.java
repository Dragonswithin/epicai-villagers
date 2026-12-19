package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeParty;
import ai.epic.core.api.trade.ExchangePartyKind;
import ai.epic.core.api.trade.ExchangeRequest;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.core.api.trade.ExchangeState;
import ai.epic.core.api.trade.TradeService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerDeal;
import ai.epic.villagers.api.VillagerDealId;
import ai.epic.villagers.api.VillagerDealOutcome;
import ai.epic.villagers.api.VillagerDisposition;
import ai.epic.villagers.api.VillagerDispositions;
import ai.epic.villagers.api.VillagerEncounter;
import ai.epic.villagers.api.VillagerEncounterParty;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Has residents buy what they wish for from a neighbour, haggling by rule (Villagers API 2.13; the maintainer,
 * 2026-11-09: "we do need bargaining between residents and with players"). No model takes part: who
 * trades, at what price and whether a deal is struck is decided here and by
 * {@link VillagerNeighbourDealRule}; a consumer reads the deal afterwards and may voice it. What each resident
 * is as a trader and the offer one would make another are worked out by {@link VillagerNeighbourOffers}.
 *
 * <p>On the first complete pass every village with no trade under way may start one. Subsequent
 * ordinary searches use {@link VillagerNeighbourTradeRounds} to spread villages across the host
 * callbacks of each {@link #CHECK_PERIOD_TICKS}-tick period. Each due village reads current parties,
 * stock and holds after hand-overs. Pending trades still advance at every complete pass. A buyer
 * is a free resident past its {@link #TRADE_COOLDOWN_TICKS} with an unfilled wish; the seller is the
 * nearest free neighbour of its village, also past its cooldown and not within the pair's
 * {@link #NO_DEAL_PAIR_TICKS}, that can spare a catalog-priced item the wish accepts. A want is
 * always traded; a need only with a seller whose {@code GENEROSITY} is below neutral, since
 * {@link VillagerGifts} hands needs over for nothing and runs first. The buyer must be able to spare
 * something the seller values to pay with: goods one of the seller's wishes accepts, then emeralds,
 * then any other priced spare, in that order. Free means what the host passes as not {@code busy},
 * awake in its active day, off duty, no alarm, no reflex and under no hold. A resident at field work
 * proper ({@link VillagerInterruptibleWork#interruptible}) counts as free too (live 2026-11-11 on the test server: in a village of
 * farmers and a forester nobody was idle by day, so no trade could start): the buyer's session is ended when the
 * trade starts, the seller's only once
 * the buyer is within {@link #SELLER_STOP_BLOCKS} and the seller is at a point its work can be cut
 * short, and a buyer whose walk ends short of a seller that moved on walks once more, to where the seller stands
 * then, whether it has stopped or is still at its work farther off, though never onto a field; items a resident holds
 * for work under way ({@code reserved}) are neither sold nor paid. No walk starts, for a worker or an idle resident,
 * unless the search already finds a price for the pair and the lot: a lot without one cost both a walk and their wait
 * (live 2026-11-29 on the test server: nine deals not struck, all single-item lots). Each village search reads each
 * party once. The next search and the meeting read stock, wishes and price inputs afresh.</p>
 *
 * <p>The buyer's patrol or visit and the seller's are ended ({@code release}) and the buyer walks to
 * the seller through Core navigation. Once they stand within {@link #MEET_BLOCKS} the walk is
 * cancelled, both stop face to face in a {@code TRADE} encounter
 * ({@link VillagerResidentEncounters#startTrade}; the seller is {@code first}), and the outcome is
 * decided at once from what both carry and wish for then: the goods are as many as the wish misses
 * and the seller spares, fewer when only a smaller lot finds a price, paid in the first payment item
 * the rule agrees on. Without a price by then, the one the search found being gone, the deal is {@code NO_DEAL}
 * (final) and the pair waits {@link #NO_DEAL_PAIR_TICKS}. With one, a single Core exchange moves goods and payment
 * ({@code AGREED}); its end from {@link VillagerWorkOutcomes} or Core's status makes the deal
 * {@code STRUCK} or {@code FAILED} with Core's code, as does {@link #EXCHANGE_TIMEOUT_TICKS}
 * ({@code exchange_timed_out}). An exchange Core refuses or ends only for its pause for server pressure
 * ({@code VillagerMutations.paused}) is asked again every {@link #PAUSED_RETRY_TICKS} within that time; a
 * deal that still ends on the pause leaves its two free of the wait below. Every state goes on the encounter's record and to its event sink
 * ({@link VillagerResidentEncounters#deal}). Both wait {@link #TRADE_COOLDOWN_TICKS} after a
 * decided deal.</p>
 *
 * <p>A walk is given up when either resident stops being free, an alarm rises, the walk
 * fails or {@link #WALK_TIMEOUT_TICKS} pass; a buyer that did not reach its seller says how its walk ended by Core's
 * code and where both stand ({@link #apart}). {@link #preempt} ends a trade for a resident another
 * owner now has, such as a player's conversation hold: a walk is cancelled at once, an exchange is
 * cancelled in Core unless Core is committing it; the encounter's own holds are not such an owner.
 * A resident can buy a neighbour's need from a visitor when the beneficiary cannot reach a
 * payable deal. The ordinary offer terms still decide whether each buyer can pay.
 * A travelling trader in a host village trades as one of its residents ({@link #visitors}, API 2.15):
 * the deal carries the host village's key, and the trader's own wait between trades does not apply. From a visitor a
 * resident may also buy, at the same price and paying with its own spare, what a neighbour needs and cannot buy itself
 * now (busy, or nothing to pay with), and the hand-overs pass it on (Minds, as director, 2026-11-15: Sandwall's farmer
 * needed the dirt a visiting trader carried and had nothing it would take).
 * {@link #tradeNear} is the operator's lever for live proofs. Both residents are in
 * {@link #activeActorIds} while walking or exchanging, so no other owner drives them. Trades and
 * waits live in memory. Server-thread only.</p>
 */
public final class VillagerNeighbourTrades {
    /** How long a resident waits after a decided deal before it trades again, in ticks (ten minutes). */
    public static final long TRADE_COOLDOWN_TICKS = 12_000L;
    static final long CHECK_PERIOD_TICKS = 100L;
    /** How long a pair that found no price waits before trying again, in ticks. */
    static final long NO_DEAL_PAIR_TICKS = 24_000L;
    /** How near the buyer must come for the two to stop and deal, in blocks across. */
    static final double MEET_BLOCKS = 3.0D;
    static final double MEET_RISE = 2.0D;
    /** How near the buyer must be before a seller at field work is taken from it, in blocks. */
    static final double SELLER_STOP_BLOCKS = 8.0D;
    /** Walks a buyer takes to a seller that moved on with its work, at most. */
    static final int MAX_LEGS = 2;
    static final long WALK_TIMEOUT_TICKS = 1_200L;
    static final long EXCHANGE_TIMEOUT_TICKS = 600L;
    /** Ticks before an exchange Core refused or ended for its server-pressure pause is asked again. */
    static final long PAUSED_RETRY_TICKS = 40L;
    /** How long a buyer whose walk was refused or given up waits before it is tried again. */
    static final long AFTER_WALK_TICKS = 600L;
    /** How far from an operator the residents of {@link #tradeNear} may stand, in blocks. */
    static final double NEAR_OPERATOR_BLOCKS = 24.0D;
    static final ItemKey EMERALD = new ItemKey("minecraft:emerald");
    /** What {@link #tradeStage} gives the seller, and how many it then carries at least. */
    static final ItemKey STAGE_LOG = new ItemKey("minecraft:oak_log");
    static final int STAGE_LOGS = 8;
    /** What {@link #tradeStage} gives the buyer to pay with, and how many it then carries at least. */
    static final ItemKey STAGE_BREAD_ITEM = new ItemKey("minecraft:bread");
    static final int STAGE_BREAD = 32;
    /** How far from the operator {@code trade buyer} looks for a buyer, in blocks. */
    static final double BUYER_REACH_BLOCKS = 96.0D;
    private static final ArrivalEnvelope ARRIVAL = new ArrivalEnvelope(2.0D, 2.0D, true);

    private final NavigationService navigation;
    private final VillagerNavigationOutcomes walks;
    private final TradeService trades;
    private final VillagerWorkOutcomes exchanges;
    private final InventoryService inventory;
    private final Consumer<ActorId> release;
    /** What each resident is as a trader, and the offer one would make another. */
    private final VillagerNeighbourOffers offers;
    private final VillagerResidentEncounters encounters;
    private final VillagerEngagementRegistry engagements;
    private final Logger logger;
    private final Map<String, Trade> running = new LinkedHashMap<>();
    private VillagerInterruptibleWork work = VillagerInterruptibleWork.NONE;
    private final Map<ActorId, Long> restUntil = new HashMap<>();
    /** Travelling traders now in a host village (API 2.15), each with that village's key: its neighbours for a trade. */
    private java.util.function.Supplier<Map<ActorId, String>> visitors = Map::of;
    /** The reason of the hold a travelling trader is under, which is no other owner's hold. */
    private String visitorHold = "";
    private final Map<Set<ActorId>, Long> pairUntil = new HashMap<>();
    /** Whether a resident stands on a field cell; nobody does until the host says how to tell. */
    private java.util.function.Predicate<VillagerResidentView> onAField = view -> false;

    /** Whom each character likes and dislikes (API 3.8); nobody until the host says. */
    private VillagerStandings standings = VillagerStandings.NONE;

    /**
     * @param hungry whether a resident is hungry now (food at six or less, or at the edge)
     * @param villageHungry whether anyone of a village is hungry now
     */
    void hungry(final java.util.function.Predicate<ActorId> hungry, final java.util.function.Predicate<String> villageHungry) {
        this.offers.hungry(hungry, villageHungry);
    }

    /** @param standings whom each character likes and dislikes */
    void standings(final VillagerStandings standings) {
        this.standings = java.util.Objects.requireNonNull(standings, "standings");
        this.offers.standings(standings);
    }
    private final VillagerNeighbourTradeRounds rounds = new VillagerNeighbourTradeRounds();
    private int cursor;
    private int struck;
    private int refused;
    private int failed;

    /**
     * Creates the owner.
     *
     * @param navigation Core navigation, for the buyer's walk
     * @param walks navigation ends learned from Core events
     * @param trades Core trades, for the exchange
     * @param exchanges exchange ends learned from Core events
     * @param inventory Core inventory, for what each carries
     * @param wishes each resident's wishlist
     * @param reserved items a resident holds for its own work under way, never sold or paid
     * @param release ends a resident's patrol or feature visit before the walk
     * @param dispositions each character's dispositions, by identity
     * @param appraiser what things are worth
     * @param encounters where the two stop face to face and the deal is published
     * @param engagements conversation holds, which keep a resident from trading
     * @param logger the residents' activity log
     */
    public VillagerNeighbourTrades(
        final NavigationService navigation,
        final VillagerNavigationOutcomes walks,
        final TradeService trades,
        final VillagerWorkOutcomes exchanges,
        final InventoryService inventory,
        final Function<ActorId, ApiResult<List<VillagerWish>>> wishes,
        final Function<ActorId, Set<ItemKey>> reserved,
        final Consumer<ActorId> release,
        final Function<UUID, VillagerDispositions> dispositions,
        final VillagerTradeAppraiser appraiser,
        final VillagerResidentEncounters encounters,
        final VillagerEngagementRegistry engagements,
        final Logger logger
    ) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.walks = Objects.requireNonNull(walks, "walks");
        this.trades = Objects.requireNonNull(trades, "trades");
        this.exchanges = Objects.requireNonNull(exchanges, "exchanges");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.release = Objects.requireNonNull(release, "release");
        this.offers = new VillagerNeighbourOffers(inventory, wishes, reserved, dispositions, appraiser);
        this.encounters = Objects.requireNonNull(encounters, "encounters");
        this.engagements = Objects.requireNonNull(engagements, "engagements");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Advances the trades under way and, once a check is due, starts at most one per village.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param reflexing residents inside a Core reflex episode
     * @param busy residents a request or another owner drives now, not counting this owner's own
     * @return what was decided this pass, and the totals since the runtime started
     */
    public Summary tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing,
        final Set<ActorId> busy
    ) {
        return this.tick(currentTick, capture, alarmed, reflexing, busy, VillagerInterruptibleWork.NONE);
    }

    /**
     * As {@link #tick(long, VillagerResidentCapture, Set, Set, Set)}, with the residents at field
     * work a trade may take from it.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param reflexing residents inside a Core reflex episode
     * @param busy residents a request or another owner drives now, not counting this owner's own nor
     *     {@code work.interruptible()}
     * @param work who is at field work, and how a worker is taken from it
     * @return what was decided this pass, and the totals since the runtime started
     */
    public Summary tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing,
        final Set<ActorId> busy,
        final VillagerInterruptibleWork work
    ) {
        this.work = Objects.requireNonNull(work, "work");
        final int struckBefore = this.struck;
        final int refusedBefore = this.refused;
        final int failedBefore = this.failed;
        if (capture.complete()) {
            for (Trade trade : List.copyOf(this.running.values())) {
                if (trade.exchange == null && trade.pays == null) {
                    this.walk(trade, currentTick, capture, alarmed, reflexing);
                } else {
                    this.settle(trade, currentTick);
                }
            }
            this.restUntil.values().removeIf(until -> until <= currentTick);
            this.pairUntil.values().removeIf(until -> until <= currentTick);
            final List<String> due = this.rounds.due(currentTick, () -> {
                final var visitorsNow = this.visitors.get();
                return capture.residents().stream()
                    .map(view -> visitorsNow.getOrDefault(view.actorId(), view.villageKey())).distinct().sorted().toList();
            });
            if (!due.isEmpty()) {
                final Set<String> selected = Set.copyOf(due);
                final var currentHosts = this.visitors.get();
                final List<VillagerResidentView> free = this.free(capture, alarmed, reflexing, busy,
                    view -> selected.contains(currentHosts.getOrDefault(view.actorId(), view.villageKey()))).stream()
                    .filter(view -> !this.restUntil.containsKey(view.actorId()) || this.visitors.get().containsKey(view.actorId())).toList();
                final Set<String> freeVillages = new HashSet<>();
                free.forEach(view -> freeVillages.add(this.villageOf(view)));
                for (String village : due) {
                    if (freeVillages.contains(village) && !this.running.containsKey(village)) {
                        this.start(village, free, capture.residents(), currentTick, false);
                    }
                }
            }
        }
        return new Summary(this.struck - struckBefore, this.refused - refusedBefore, this.failed - failedBefore,
            this.struck, this.refused, this.failed);
    }

    /** @return residents walking to a trade or exchanging, whom every other owner leaves alone */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new HashSet<>();
        this.running.values().forEach(trade -> {
            if (!trade.sellerWorking) {
                active.add(trade.seller.actorId());
            }
            active.add(trade.buyer.actorId());
        });
        return Set.copyOf(active);
    }

    /** @return residents whose exchange Core is carrying out, whose facing waits for it */
    public Set<ActorId> exchangingActorIds() {
        final Set<ActorId> active = new HashSet<>();
        this.running.values().stream().filter(trade -> trade.exchange != null).forEach(trade -> {
            active.add(trade.seller.actorId());
            active.add(trade.buyer.actorId());
        });
        return Set.copyOf(active);
    }

    /**
     * Lets travelling traders trade in the village they visit (Villagers API 2.15): a visitor counts
     * as a resident of its host village for a trade, the hold its trip keeps it under is not another
     * owner's, and the wait between one resident's trades does not apply to it (the host residents'
     * does).
     *
     * @param visitors each trader now in a host village, with that village's key
     * @param holdReason the reason code of the hold Villagers keeps a trader under
     */
    java.util.Set<ItemKey> spareItems(VillagerResidentView resident) {
        return this.offers.spareItems(resident);
    }

    /** Read-only production forecast using exactly the ordinary current resident barter policy. */
    Optional<VillagerNeighbourOffers.Production> production(VillagerResidentView crafter,VillagerResidentView visitor,
        VillagerWish wish,ItemKey item,int maximum) {
        return this.offers.production(crafter,visitor,wish,item,maximum);
    }

    public void visitors(final java.util.function.Supplier<Map<ActorId, String>> visitors, final String holdReason) {
        this.visitors = Objects.requireNonNull(visitors, "visitors");
        this.visitorHold = Objects.requireNonNull(holdReason, "holdReason");
    }

    /** The village a resident trades in: its own, or for a visiting trader its host's. */
    /**
     * Keeps trades off the crops (Minds, 2026-11-13: a walk that is not field work gets no goal on farmland): a
     * seller standing on a field cell is not chosen, since the buyer walks to where the seller stands; it is chosen
     * again once it has stepped off.
     *
     * @param onAField whether a resident stands on a field cell
     */
    public void keepOffFields(final java.util.function.Predicate<VillagerResidentView> onAField) {
        this.onAField = Objects.requireNonNull(onAField, "onAField");
    }

    private String villageOf(final VillagerResidentView view) {
        return this.visitors.get().getOrDefault(view.actorId(), view.villageKey());
    }

    /** Whether a hold keeps a resident from trading: any but the one a visiting trader's own trip keeps it under. */
    private boolean held(final ActorId actorId) {
        return this.engagements.activeFor(actorId)
            .filter(hold -> !(this.visitors.get().containsKey(actorId) && hold.holder().equals(VillagerOwnership.PLUGIN_KEY)
                && hold.reasonCode().equals(this.visitorHold)))
            .isPresent();
    }

    /**
     * Ends a resident's trade because another owner, such as a player's conversation hold, now has
     * it. A walk is cancelled at once. An exchange is cancelled in Core and the deal ends
     * {@code FAILED cancelled}, unless Core is committing it ({@code CONFLICT}), when it finishes as
     * usual. The holds of the trade's own encounter are not another owner.
     *
     * @param actorId seller or buyer
     * @param currentTick server tick
     * @return true when a walk or an exchange was ended
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final Trade trade = this.running.values().stream()
            .filter(found -> found.seller.actorId().equals(actorId) || found.buyer.actorId().equals(actorId))
            .findFirst().orElse(null);
        if (trade == null || this.encounters.holds(actorId) || !this.held(actorId) && this.visitors.get().containsKey(actorId)) {
            return false;
        }
        if (trade.exchange == null && trade.pays == null) {
            this.giveUp(trade, "another owner has one of them", currentTick);
            return true;
        }
        if (trade.exchange != null && this.trades.cancel(VillagerOwnership.PLUGIN_KEY, new ExchangeRequestId(trade.exchange)).outcome() == ApiOutcome.CONFLICT) {
            return false;
        }
        this.finish(trade, VillagerDealOutcome.FAILED, "cancelled", currentTick);
        return true;
    }

    /**
     * Sets up one trade between two free residents near an operator, for a live proof: the pair
     * nearest it for whom the rule finds a price now, waits ignored, freeness not.
     *
     * @param at where the operator stands
     * @param currentTick server tick
     * @param capture the latest capture
     * @param alarmed villages whose alarm is up
     * @param reflexing residents inside a Core reflex episode
     * @param busy residents a request or another owner drives now
     * @return the operator's answer
     */
    public String tradeNear(
        final org.bukkit.Location at,
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing,
        final Set<ActorId> busy
    ) {
        return this.tradeNear(at, currentTick, capture, alarmed, reflexing, busy, Map.of());
    }

    /**
     * As {@link #tradeNear(org.bukkit.Location, long, VillagerResidentCapture, Set, Set, Set)}, naming
     * in a "No trade" answer what keeps the residents near the operator that are not free.
     *
     * @param at where the operator stands
     * @param currentTick server tick
     * @param capture the latest capture
     * @param alarmed villages whose alarm is up
     * @param reflexing residents inside a Core reflex episode
     * @param busy residents a request or another owner drives now
     * @param reasons what keeps a busy resident, in a few words, by actor
     * @return the operator's answer
     */
    public String tradeNear(
        final org.bukkit.Location at,
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing,
        final Set<ActorId> busy,
        final Map<ActorId, String> reasons
    ) {
        if (!capture.complete()) {
            return "No trade: Villagers has no complete view of the residents yet.";
        }
        final List<VillagerResidentView> near = this.free(capture, alarmed, reflexing, busy).stream()
            .filter(view -> Objects.equals(view.position().getWorld(), at.getWorld())
                && view.position().distanceSquared(at) <= NEAR_OPERATOR_BLOCKS * NEAR_OPERATOR_BLOCKS)
            .filter(view -> !this.running.containsKey(this.villageOf(view)))
            .sorted(Comparator.comparingDouble(view -> view.position().distanceSquared(at)))
            .toList();
        final Set<String> villages = new HashSet<>();
        for (VillagerResidentView view : near) {
            if (villages.add(this.villageOf(view))) {
                final Optional<Trade> started = this.start(this.villageOf(view), near, capture.residents(), currentTick, true);
                if (started.isPresent()) {
                    final Trade trade = started.orElseThrow();
                    return "Trade set up: " + trade.buyer.resident().identityName() + " walks to "
                        + trade.seller.resident().identityName() + " to buy " + trade.wish.preferred().value() + ".";
                }
            }
        }
        final long atWork = capture.residents().stream()
            .filter(view -> this.work.uninterruptible().contains(view.actorId()) && view.position() != null
                && Objects.equals(view.position().getWorld(), at.getWorld())
                && view.position().distanceSquared(at) <= NEAR_OPERATOR_BLOCKS * NEAR_OPERATOR_BLOCKS)
            .count();
        // Everyone else near: asleep, on duty, held, or kept by a task a trade does not interrupt.
        final Set<ActorId> counted = new HashSet<>();
        near.forEach(view -> counted.add(view.actorId()));
        final Map<String, Integer> kept = new java.util.TreeMap<>();
        for (VillagerResidentView view : capture.residents()) {
            if (counted.contains(view.actorId()) || this.work.uninterruptible().contains(view.actorId()) || view.position() == null
                || !Objects.equals(view.position().getWorld(), at.getWorld())
                || view.position().distanceSquared(at) > NEAR_OPERATOR_BLOCKS * NEAR_OPERATOR_BLOCKS) {
                continue;
            }
            kept.merge(view.phase() != VillagerDailyPhase.ACTIVE ? "its day being over" : view.onDuty() ? "guard duty"
                : this.engagements.activeFor(view.actorId()).isPresent() ? "a talk or an encounter"
                : this.activeActorIds().contains(view.actorId()) || this.running.containsKey(view.villageKey()) ? "a trade already under way"
                : reasons.getOrDefault(view.actorId(), "another task"), 1, Integer::sum);
        }
        final int others = kept.values().stream().mapToInt(Integer::intValue).sum();
        final String why = kept.entrySet().stream().max(Map.Entry.comparingByValue())
            .map(most -> ", " + others + " kept by something else, most often " + most.getKey() + " (" + most.getValue() + ")").orElse("");
        return "No trade: " + this.shortfall(near, atWork) + why + ".";
    }

    /**
     * Says which condition keeps the free residents near an operator from trading: how many are
     * free, how many of them wish for something, and, over buyer and seller pairs of one village,
     * how many sellers spare what the wish accepts, how many of those buyers have something to pay
     * with, and how many of those find a price.
     */
    private String shortfall(final List<VillagerResidentView> near, final long atWork) {
        int wishing = 0;
        int spared = 0;
        int payable = 0;
        int priced = 0;
        final Map<ActorId, VillagerNeighbourOffers.Side> sides = new HashMap<>();
        near.forEach(view -> sides.put(view.actorId(), this.offers.side(view)));
        for (VillagerResidentView buyer : near) {
            final VillagerNeighbourOffers.Side buying = sides.get(buyer.actorId());
            if (buying.wishes().isEmpty()) {
                continue;
            }
            wishing++;
            for (VillagerResidentView seller : near) {
                if (seller.actorId().equals(buyer.actorId()) || !this.villageOf(seller).equals(this.villageOf(buyer))) {
                    continue;
                }
                final VillagerNeighbourOffers.Side selling = sides.get(seller.actorId());
                final List<VillagerWish> sold = buying.wishes().stream()
                    .filter(wish -> wish.kind() != VillagerWishKind.NEED || selling.generosity() < VillagerDisposition.NEUTRAL)
                    .filter(wish -> wish.accepted().stream().anyMatch(item -> selling.spare().stream()
                        .anyMatch(line -> line.item().equals(item) && line.worth() > 0.0D)))
                    .toList();
                if (sold.isEmpty()) {
                    continue;
                }
                spared++;
                final List<VillagerNeighbourOffers.Offer> offers = sold.stream().flatMap(wish -> this.offers.offer(selling, buying, wish).stream()).toList();
                if (offers.isEmpty()) {
                    continue;
                }
                payable++;
                if (offers.stream().anyMatch(offer -> offer.terms().deal())) {
                    priced++;
                }
            }
        }
        return near.size() + " free residents within " + (int) NEAR_OPERATOR_BLOCKS + " blocks (" + atWork
            + " more at work and not at a safe point), " + wishing
            + " with a wish; of their buyer and seller pairs, " + spared + " have a seller with a spare the wish accepts, "
            + payable + " of those a buyer with something to pay, " + priced + " of those a price";
    }

    /** Checks a priced local exchange on the server thread without starting a trade. */
    boolean canBuyTool(final VillagerResidentView seller, final VillagerResidentView buyer, final VillagerWish wish) {
        if (!seller.world().equals(buyer.world()) || !this.villageOf(seller).equals(this.villageOf(buyer))
            || this.onAField.test(seller)) {
            return false;
        }
        final var selling = this.offers.side(seller);
        return (wish.kind() != VillagerWishKind.NEED || selling.generosity() < VillagerDisposition.NEUTRAL)
            && this.offers.offer(selling, this.offers.side(buyer), wish)
                .filter(offer -> offer.terms().deal()).isPresent();
    }

    /** Gives a resident at least so many of an item, for {@link #tradeStage}. */
    @FunctionalInterface
    public interface Stock {
        /** @return empty when given, or Core's refusal code */
        Optional<String> atLeast(ActorId actorId, ItemKey item, int amount);
    }

    /**
     * Gives the two free residents of one village nearest an operator what a trade needs, for a live
     * proof where nobody has a spare (the test server, 2026-11-11: five parks in a day had emptied every
     * inventory): the nearest that wishes for barricade blocks is the buyer and gets
     * {@link #STAGE_BREAD} bread to pay with, more than the food it keeps; the nearest other one is
     * the seller and gets {@link #STAGE_LOGS} oak logs, more than the blocks it keeps. Nothing is
     * started; {@link #tradeNear} then finds the pair. An operator lever only.
     *
     * @param at where the operator stands
     * @param capture the latest capture
     * @param alarmed villages whose alarm is up
     * @param reflexing residents inside a Core reflex episode
     * @param busy residents a request or another owner drives now
     * @param stock gives a resident items through Core as its owner
     * @return the operator's answer: what was given to whom, or why nothing was
     */
    public String tradeStage(
        final org.bukkit.Location at,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing,
        final Set<ActorId> busy,
        final Stock stock
    ) {
        return this.tradeStage(at, capture, alarmed, reflexing, busy, stock, false);
    }

    /**
     * As {@link #tradeStage(org.bukkit.Location, VillagerResidentCapture, Set, Set, Set, Stock)}; with
     * {@code buyerOnly} only the buyer is stocked, for a sale by a seller that is already there, such
     * as a visiting trader with logs (a staged neighbour with logs would compete with it).
     *
     * @param at where the operator stands
     * @param capture the latest capture
     * @param alarmed villages whose alarm is up
     * @param reflexing residents inside a Core reflex episode
     * @param busy residents a request or another owner drives now
     * @param stock gives a resident items through Core as its owner
     * @param buyerOnly whether to give no neighbour logs
     * @return the operator's answer
     */
    public String tradeStage(
        final org.bukkit.Location at,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing,
        final Set<ActorId> busy,
        final Stock stock,
        final boolean buyerOnly
    ) {
        if (!capture.complete()) {
            return "Nothing staged: Villagers has no complete view of the residents yet.";
        }
        // A lone buyer is looked for farther off: a trader stands at the well, and by day the village is at its work.
        final double reach = buyerOnly ? BUYER_REACH_BLOCKS : NEAR_OPERATOR_BLOCKS;
        final List<VillagerResidentView> near = this.free(capture, alarmed, reflexing, busy).stream()
            .filter(view -> Objects.equals(view.position().getWorld(), at.getWorld())
                && view.position().distanceSquared(at) <= reach * reach)
            .sorted(Comparator.comparingDouble(view -> view.position().distanceSquared(at)))
            .toList();
        for (VillagerResidentView buyer : near) {
            final boolean wishes = this.offers.side(buyer).wishes().stream()
                .anyMatch(wish -> wish.kind() == VillagerWishKind.WANT && wish.accepted().contains(STAGE_LOG));
            final Optional<VillagerResidentView> seller = near.stream()
                .filter(view -> !view.actorId().equals(buyer.actorId()) && view.villageKey().equals(buyer.villageKey())).findFirst();
            if (!wishes || seller.isEmpty() && !buyerOnly) {
                continue;
            }
            if (buyerOnly) {
                final Optional<String> refusedBuyer = stock.atLeast(buyer.actorId(), STAGE_BREAD_ITEM, STAGE_BREAD);
                if (refusedBuyer.isPresent()) {
                    return "Nothing staged: Core refused the items: " + refusedBuyer.orElseThrow() + ".";
                }
                this.logger.warning("Operator staged a buyer: " + buyer.resident().identityName() + " given bread.");
                return "Staged: " + buyer.resident().identityName() + " (buyer, wishes for barricade blocks, "
                    + (int) Math.sqrt(buyer.position().distanceSquared(at)) + " blocks from you) carries at least "
                    + STAGE_BREAD + " bread; no seller was stocked.";
            }
            final Optional<String> refused = stock.atLeast(seller.orElseThrow().actorId(), STAGE_LOG, STAGE_LOGS)
                .or(() -> stock.atLeast(buyer.actorId(), STAGE_BREAD_ITEM, STAGE_BREAD));
            if (refused.isPresent()) {
                return "Nothing staged: Core refused the items: " + refused.orElseThrow() + ".";
            }
            this.logger.warning("Operator staged a trade: " + seller.orElseThrow().resident().identityName() + " given oak logs, "
                + buyer.resident().identityName() + " given bread.");
            return "Staged: " + seller.orElseThrow().resident().identityName() + " (seller) carries at least " + STAGE_LOGS
                + " oak logs, " + buyer.resident().identityName() + " (buyer, wishes for barricade blocks) at least " + STAGE_BREAD
                + " bread. Run trade near.";
        }
        return buyerOnly
            ? "Nothing staged: of " + near.size() + " free residents within " + (int) reach + " blocks, none wishes for barricade blocks."
            : "Nothing staged: of " + near.size() + " free residents within " + (int) reach
                + " blocks, no two of one village include one that wishes for barricade blocks.";
    }

    /**
     * Forgets every trade and wait, cancelling walks and exchanges in Core; a deal already agreed
     * ends {@code FAILED stopped}.
     *
     * @param currentTick server tick
     */
    public void stop(final long currentTick) {
        for (Trade trade : List.copyOf(this.running.values())) {
            if (trade.exchange == null && trade.pays == null) {
                this.giveUp(trade, "Villagers stopped", currentTick);
            } else {
                // An agreed deal whose exchange waits out Core's pause has nothing in Core to cancel.
                if (trade.exchange != null) {
                    this.trades.cancel(VillagerOwnership.PLUGIN_KEY, new ExchangeRequestId(trade.exchange));
                }
                this.finish(trade, VillagerDealOutcome.FAILED, "stopped", currentTick);
            }
        }
        this.restUntil.clear();
        this.pairUntil.clear();
        this.rounds.clear();
    }

    private List<VillagerResidentView> free(
        final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> reflexing, final Set<ActorId> busy
    ) {
        return this.free(capture, alarmed, reflexing, busy, view -> true);
    }

    private List<VillagerResidentView> free(
        final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> reflexing,
        final Set<ActorId> busy, final java.util.function.Predicate<VillagerResidentView> selected
    ) {
        final Set<ActorId> own = this.activeActorIds();
        return capture.residents().stream()
            .filter(selected)
            .filter(view -> this.mayTrade(view, alarmed, reflexing))
            .filter(view -> !busy.contains(view.actorId()) && !own.contains(view.actorId()))
            .filter(view -> !this.held(view.actorId()))
            .sorted(Comparator.comparing(view -> view.actorId().toString()))
            .toList();
    }

    private boolean mayTrade(final VillagerResidentView view, final Set<String> alarmed, final Set<ActorId> reflexing) {
        return view.phase() == VillagerDailyPhase.ACTIVE && view.position() != null && !view.onDuty()
            && !alarmed.contains(this.villageOf(view)) && !reflexing.contains(view.actorId());
    }

    /**
     * Picks a village's buyer, seller and wish, and starts the buyer's walk. A buyer's own wishes come first; then, from a
     * visiting trader only, a neighbour's need the neighbour cannot buy itself now, being busy or having nothing the
     * trader takes ({@link #neighbourNeeds}).
     */
    private Optional<Trade> start(
        final String village, final List<VillagerResidentView> free, final List<VillagerResidentView> residents, final long currentTick,
        final boolean byOperator
    ) {
        final List<VillagerResidentView> villagers = free.stream().filter(view -> this.villageOf(view).equals(village)).toList();
        // No party or inventory changes until walkTo, which ends this search even on refusal.
        final Function<VillagerResidentView, VillagerNeighbourOffers.Side> side = this.offers.candidateSides();
        for (int tried = 0; tried < villagers.size(); tried++) {
            final VillagerResidentView buyer = villagers.get(byOperator ? tried : Math.floorMod(this.cursor++, villagers.size()));
            final VillagerNeighbourOffers.Side buying = side.apply(buyer);
            final List<VillagerResidentView> neighbours = villagers.stream()
                .filter(view -> !view.actorId().equals(buyer.actorId()) && view.world().equals(buyer.world()))
                .filter(view -> byOperator || !this.pairUntil.containsKey(Set.of(view.actorId(), buyer.actorId())))
                // The buyer walks to the seller: one standing on a field is not walked to, the crops would be trodden.
                .filter(view -> !this.onAField.test(view))
                // A seller that dislikes the buyer, or is disliked by it, is asked last: only while no other neighbour serves.
                .sorted(Comparator.comparing((VillagerResidentView view) -> this.standings.averse(view.resident().identityId(),
                        buyer.resident().identityId()))
                    .thenComparingDouble(view -> view.position().distanceSquared(buyer.position())))
                .toList();
            final List<VillagerWish> wished = new java.util.ArrayList<>(buying.wishes());
            final Map<VillagerWish, ActorId> forNeighbour = new HashMap<>();
            if (neighbours.stream().anyMatch(view -> this.visitors.get().containsKey(view.actorId()))
                && !this.visitors.get().containsKey(buyer.actorId())) {
                this.neighbourNeeds(village, buyer, residents, side).forEach((need, neighbour) -> {
                    if (wished.stream().noneMatch(own -> own.accepted().equals(need.accepted()))) {
                        wished.add(need);
                        forNeighbour.put(need, neighbour);
                    }
                });
            }
            for (VillagerWish wish : wished) {
                for (VillagerResidentView seller : neighbours) {
                    if (forNeighbour.containsKey(wish) && !this.visitors.get().containsKey(seller.actorId())) {
                        // A neighbour's need is bought only from a visitor: within the village it is handed over.
                        continue;
                    }
                    if (forNeighbour.containsKey(wish) && residents.stream()
                        .filter(view -> view.actorId().equals(forNeighbour.get(wish))).findFirst()
                        .filter(free::contains)
                        .flatMap(needer -> this.offers.offer(side.apply(seller), side.apply(needer), wish))
                        .filter(offer -> offer.terms().deal())
                        .isPresent()) {
                        // The one in need is free and can pay for it itself: its own turn buys it.
                        continue;
                    }
                    final VillagerNeighbourOffers.Side selling = side.apply(seller);
                    // A need is a neighbour's to give for nothing, unless one of the two is a visiting trader:
                    // hand-overs stay within a village, so a need is bought from or by a visitor.
                    final boolean visiting = this.visitors.get().containsKey(buyer.actorId()) || this.visitors.get().containsKey(seller.actorId());
                    if (wish.kind() == VillagerWishKind.NEED && selling.generosity() >= VillagerDisposition.NEUTRAL && !visiting) {
                        continue;
                    }
                    final Optional<VillagerNeighbourOffers.Offer> offer = this.offers.offer(selling, buying, wish);
                    // Nobody walks for a lot the search already found no price for, worker or idle (live 2026-11-29 on the test server:
                    // nine deals "not struck (price_too_low)", all single-item lots such as one wheat for sweet berries at floor 1
                    // and ceiling 0, each costing both a walk and their ten-minute wait and the pair a game day). A deal still
                    // ends NO_DEAL when the price is gone by the time the two meet.
                    if (offer.isEmpty() || !offer.orElseThrow().terms().deal()) {
                        continue;
                    }
                    final Optional<Trade> walking = this.walkTo(village, seller, buyer, wish, currentTick);
                    walking.ifPresent(trade -> trade.forNeighbour = forNeighbour.get(wish));
                    return walking;
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The needs of a village's residents other than a buyer, each with the one in need (Minds, as director, 2026-11-15: a
     * visiting trader stood five minutes in Sandwall with 44 dirt while its farmer needed 16 for a plot and carried nothing
     * the trader would take, and its carpenter, who carried 35 logs, did not ask). A resident who can pay buys such a need
     * from a visitor for its neighbour, at the same price, and the hand-overs pass it on ({@link VillagerGifts}): barter
     * only, nothing given by the trader.
     */
    private Map<VillagerWish, ActorId> neighbourNeeds(
        final String village, final VillagerResidentView buyer, final List<VillagerResidentView> residents,
        final Function<VillagerResidentView, VillagerNeighbourOffers.Side> side
    ) {
        final Map<VillagerWish, ActorId> needs = new java.util.LinkedHashMap<>();
        for (VillagerResidentView neighbour : residents) {
            if (neighbour.actorId().equals(buyer.actorId()) || !this.villageOf(neighbour).equals(village)
                || this.visitors.get().containsKey(neighbour.actorId())) {
                continue;
            }
            side.apply(neighbour).wishes().stream().filter(wish -> wish.kind() == VillagerWishKind.NEED)
                .forEach(wish -> needs.putIfAbsent(wish, neighbour.actorId()));
        }
        return needs;
    }

    private Optional<Trade> walkTo(
        final String village, final VillagerResidentView seller, final VillagerResidentView buyer, final VillagerWish wish, final long currentTick
    ) {
        // The buyer leaves its work now; a seller at work goes on until the buyer is near.
        final boolean sellerWorking = this.work.interruptible().contains(seller.actorId());
        if (this.work.interruptible().contains(buyer.actorId())) {
            this.work.leave().accept(buyer.actorId(), currentTick);
        }
        this.release.accept(buyer.actorId());
        if (!sellerWorking) {
            this.release.accept(seller.actorId());
        }
        final String what = buyer.resident().identityName() + " goes to " + seller.resident().identityName() + " to buy "
            + wish.preferred().value();
        // To the seller's grounded stance, never its live point (Minds, as director, 2026-11-15).
        final Optional<org.bukkit.Location> stance = VillagerBodyStance.of(seller.position());
        if (stance.isEmpty()) {
            this.restUntil.put(buyer.actorId(), currentTick + AFTER_WALK_TICKS);
            this.logger.info("Trade walk not asked: " + what + ": the seller stands over no floor at " + at(seller.position()) + ".");
            return Optional.empty();
        }
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(new NavigationRequest(
            VillagerOwnership.PLUGIN_KEY, buyer.actorId(), VillagerWorldPositions.of(stance.orElseThrow()),
            NavigationPriority.ROUTINE, NavigationMode.PHYSICAL, VillagerNavigationRequests.DRY_VILLAGE_ROUTE, ARRIVAL, GroundGait.WALK
        ));
        if (submitted.value().isEmpty()) {
            // The released patrol or visit may still be stopping in Core; the buyer is tried again later.
            this.restUntil.put(buyer.actorId(), currentTick + AFTER_WALK_TICKS);
            this.logger.info("Trade walk refused: " + what + ": " + submitted.code() + ".");
            return Optional.empty();
        }
        this.walks.watch(submitted.value().orElseThrow());
        final Trade trade = new Trade(village, seller, buyer, wish, submitted.value().orElseThrow(), currentTick);
        trade.sellerWorking = sellerWorking;
        this.running.put(village, trade);
        this.logger.info("Trade walk started: " + what + " (" + wish.reason() + ").");
        return Optional.of(trade);
    }

    /** Follows a buyer's walk: gives it up, or, once the two stand together, decides the deal. */
    private void walk(
        final Trade trade, final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> reflexing
    ) {
        final VillagerResidentView seller = capture.byActor(trade.seller.actorId()).orElse(null);
        final VillagerResidentView buyer = capture.byActor(trade.buyer.actorId()).orElse(null);
        if (seller == null || buyer == null || !this.mayTrade(seller, alarmed, reflexing) || !this.mayTrade(buyer, alarmed, reflexing)
            || this.held(seller.actorId()) || this.held(buyer.actorId())) {
            this.giveUp(trade, "one of them is no longer free", currentTick);
            return;
        }
        final double dx = seller.position().getX() - buyer.position().getX();
        final double dz = seller.position().getZ() - buyer.position().getZ();
        final boolean sameWorld = seller.world().equals(buyer.world());
        if (trade.sellerWorking && sameWorld && dx * dx + dz * dz <= SELLER_STOP_BLOCKS * SELLER_STOP_BLOCKS) {
            // The buyer is near: the seller stops at its next safe point; the buyer can stand a few seconds.
            if (this.work.interruptible().contains(seller.actorId())) {
                this.work.leave().accept(seller.actorId(), currentTick);
                this.release.accept(seller.actorId());
                trade.sellerWorking = false;
            } else if (!this.work.uninterruptible().contains(seller.actorId())) {
                this.release.accept(seller.actorId());
                trade.sellerWorking = false;
            }
        }
        final boolean together = sameWorld && dx * dx + dz * dz <= MEET_BLOCKS * MEET_BLOCKS
            && Math.abs(seller.position().getY() - buyer.position().getY()) <= MEET_RISE;
        // A seller still at its work is stopped only once the buyer is near. When the walk has ended and such a seller is
        // out of that range, having moved on with its work, the buyer walks once more to where it stands now, as to one that
        // has stopped, unless that is on a field, which no trade walks onto. Before, no second walk was asked while the
        // seller worked, and the buyer stood where its walk had ended until the walk's time was up (live 2026-11-29 on
        // the test server: twelve walks given up for not reaching the seller, four of them at the walk's full time).
        final boolean workingFarOff = trade.sellerWorking && sameWorld
            && dx * dx + dz * dz > SELLER_STOP_BLOCKS * SELLER_STOP_BLOCKS && !this.onAField.test(seller);
        if (together && !trade.sellerWorking) {
            this.endWalk(trade);
            this.decide(trade, seller, buyer, capture, currentTick);
        } else if (currentTick >= trade.startedTick + WALK_TIMEOUT_TICKS) {
            this.giveUp(trade, "the buyer did not reach the seller" + this.apart(trade, seller, buyer,
                "the walk's " + WALK_TIMEOUT_TICKS + " ticks are up"), currentTick);
        } else if (this.walks.outcome(trade.walk).isPresent() && (!trade.sellerWorking || workingFarOff) && !together) {
            // A seller that was at work has moved on since the walk began: one more walk to where it stands now.
            final Optional<org.bukkit.Location> stance = VillagerBodyStance.of(seller.position());
            final Optional<ApiResult<NavigationRequestId>> asked = trade.legs >= MAX_LEGS || stance.isEmpty() ? Optional.empty()
                : Optional.of(this.navigation.submit(new NavigationRequest(
                    VillagerOwnership.PLUGIN_KEY, buyer.actorId(), VillagerWorldPositions.of(stance.orElseThrow()),
                    NavigationPriority.ROUTINE, NavigationMode.PHYSICAL, VillagerNavigationRequests.DRY_VILLAGE_ROUTE, ARRIVAL, GroundGait.WALK
                )));
            final Optional<NavigationRequestId> again = asked.flatMap(ApiResult::value);
            if (asked.map(result -> VillagerMutations.paused(result.code())).orElse(false)) {
                // Core has paused its walks for server pressure: the walk is asked again next pass, until the walk's own time is up.
                return;
            }
            if (again.isEmpty()) {
                this.giveUp(trade, "the buyer did not reach the seller" + this.apart(trade, seller, buyer,
                    trade.legs >= MAX_LEGS ? "its " + MAX_LEGS + " walks are used up" : stance.isEmpty() ? "the seller stands over no floor"
                        : "Core refused another walk: " + asked.orElseThrow().code()), currentTick);
            } else {
                this.walks.forget(trade.walk);
                trade.walk = again.orElseThrow();
                trade.legs++;
                this.walks.watch(trade.walk);
            }
        }
    }

    /** Stops both face to face and decides the deal from what they carry and wish for now. */
    private void decide(
        final Trade trade, final VillagerResidentView seller, final VillagerResidentView buyer, final VillagerResidentCapture capture,
        final long currentTick
    ) {
        final VillagerNeighbourOffers.Side selling = this.offers.side(seller);
        final VillagerNeighbourOffers.Side buying = this.offers.side(buyer);
        // A neighbour's need bought for it is found again among that neighbour's wishes, not the buyer's.
        final List<VillagerWish> stillWished = trade.forNeighbour == null ? buying.wishes()
            : capture.byActor(trade.forNeighbour).map(needer -> this.offers.side(needer).wishes()).orElse(List.of());
        final Optional<VillagerWish> wish = stillWished.stream()
            .filter(found -> found.purpose() == trade.wish.purpose() && found.accepted().equals(trade.wish.accepted())).findFirst();
        final Optional<VillagerNeighbourOffers.Offer> offer = wish.flatMap(found -> this.offers.offer(selling, buying, found));
        this.running.remove(trade.village);
        if (offer.isEmpty()) {
            this.restUntil.put(buyer.actorId(), currentTick + AFTER_WALK_TICKS);
            this.logger.info("Trade dropped: " + buyer.resident().identityName() + " no longer wishes for it, or "
                + seller.resident().identityName() + " no longer spares it.");
            return;
        }
        // A visiting trader's own hold gives way to the encounter's; its trip takes it up again afterwards.
        for (VillagerResidentView party : List.of(seller, buyer)) {
            if (this.visitors.get().containsKey(party.actorId()) && !this.held(party.actorId())) {
                this.engagements.activeFor(party.actorId()).ifPresent(hold ->
                    this.engagements.end(hold.engagementId(), ai.epic.villagers.api.VillagerEngagementState.RELEASED));
            }
        }
        final ApiResult<VillagerEncounter> met = this.encounters.startTrade(seller, buyer, currentTick);
        if (met.value().isEmpty()) {
            this.restUntil.put(buyer.actorId(), currentTick + AFTER_WALK_TICKS);
            this.logger.info("Trade dropped: the two could not stop together (" + met.code() + ").");
            return;
        }
        final VillagerNeighbourOffers.Offer found = offer.orElseThrow();
        final VillagerNeighbourDealRule.Terms terms = found.terms();
        trade.encounter = met.value().orElseThrow();
        final List<ExchangeLine> pays = terms.deal() ? List.of(new ExchangeLine(found.payment(), terms.price()))
            : terms.buyerCeiling() > 0 ? List.of(new ExchangeLine(found.payment(), terms.buyerCeiling())) : List.of();
        this.restUntil.put(seller.actorId(), currentTick + TRADE_COOLDOWN_TICKS);
        this.restUntil.put(buyer.actorId(), currentTick + TRADE_COOLDOWN_TICKS);
        final VillagerDeal decided = new VillagerDeal(
            VillagerDealId.random(), trade.village, trade.encounter.encounterId(),
            new VillagerEncounterParty(seller.actorId(), seller.resident().identityId()),
            new VillagerEncounterParty(buyer.actorId(), buyer.resident().identityId()),
            List.of(found.goods()), pays, terms.deal() ? VillagerDealOutcome.AGREED : VillagerDealOutcome.NO_DEAL,
            terms.code(), terms.rounds(), terms.sellerFloor(), terms.buyerCeiling(), currentTick,
            terms.deal() ? Optional.empty() : Optional.of(currentTick)
        );
        final String what = seller.resident().identityName() + " " + found.goods().item().value() + " x" + found.goods().amount()
            + " for " + buyer.resident().identityName() + "'s "
            + found.payment().value() + " (floor " + terms.sellerFloor() + ", ceiling " + terms.buyerCeiling() + ")";
        if (!terms.deal()) {
            this.refused++;
            this.pairUntil.put(Set.of(seller.actorId(), buyer.actorId()), currentTick + NO_DEAL_PAIR_TICKS);
            trade.deal = decided;
            trade.encounter = this.encounters.deal(trade.encounter, decided);
            this.logger.info("Deal " + decided.dealId() + " not struck (" + terms.code() + "): " + what + ".");
            return;
        }
        trade.deal = decided;
        trade.encounter = this.encounters.deal(trade.encounter, decided);
        this.logger.info("Deal " + decided.dealId() + " agreed at " + terms.price() + ": " + what + ".");
        trade.pays = pays;
        trade.goods = List.of(found.goods());
        trade.exchangeTick = currentTick;
        this.running.put(trade.village, trade);
        this.exchange(trade, currentTick);
    }

    /**
     * Asks Core for an agreed deal's exchange. A refusal for Core's pause for server pressure is no failure of
     * the deal: it is asked again every {@link #PAUSED_RETRY_TICKS} until {@link #EXCHANGE_TIMEOUT_TICKS}
     * after the deal was agreed, and a deal that ends on the pause leaves its two free to trade again at once.
     */
    private void exchange(final Trade trade, final long currentTick) {
        final UUID request = UUID.randomUUID();
        final ApiResult<ExchangeRequestId> submitted = this.trades.exchange(new ExchangeRequest(
            new ExchangeRequestId(request), VillagerOwnership.PLUGIN_KEY,
            new ExchangeParty(ExchangePartyKind.ACTOR, trade.buyer.actorId().toString()),
            new ExchangeParty(ExchangePartyKind.ACTOR, trade.seller.actorId().toString()),
            trade.pays, trade.goods, true
        ));
        if (submitted.value().isPresent()) {
            trade.exchange = request;
            this.exchanges.watch(request);
        } else {
            this.exchangeFailed(trade, code(submitted.code()), currentTick);
        }
    }

    /** Ends the deal on a failed or refused exchange, unless Core's pause was the reason and time is left to ask again. */
    private void exchangeFailed(final Trade trade, final String code, final long currentTick) {
        if (trade.exchange != null) {
            this.exchanges.forget(trade.exchange);
            trade.exchange = null;
        }
        if (!VillagerMutations.paused(code)) {
            this.finish(trade, VillagerDealOutcome.FAILED, code, currentTick);
        } else if (currentTick >= trade.exchangeTick + EXCHANGE_TIMEOUT_TICKS) {
            this.restUntil.remove(trade.seller.actorId());
            this.restUntil.remove(trade.buyer.actorId());
            this.finish(trade, VillagerDealOutcome.FAILED, code, currentTick);
        } else {
            trade.retryTick = currentTick + PAUSED_RETRY_TICKS;
        }
    }

    /** Follows an agreed deal's exchange to its end. */
    private void settle(final Trade trade, final long currentTick) {
        if (trade.exchange == null) {
            // Core's pause refused or ended the exchange: it is asked again.
            if (currentTick >= trade.retryTick) {
                this.exchange(trade, currentTick);
            }
            return;
        }
        final Optional<VillagerWorkOutcomes.Outcome> outcome = this.exchanges.outcome(trade.exchange);
        if (outcome.isPresent() && outcome.orElseThrow().completed()) {
            this.finish(trade, VillagerDealOutcome.STRUCK, "struck", currentTick);
            return;
        }
        if (outcome.isPresent()) {
            this.exchangeFailed(trade, code(outcome.orElseThrow().code()), currentTick);
            return;
        }
        final Optional<ExchangeState> state = this.trades.status(new ExchangeRequestId(trade.exchange)).value()
            .map(status -> status.state()).filter(found -> found == ExchangeState.COMPLETED || found == ExchangeState.REJECTED);
        if (state.isPresent()) {
            final boolean completed = state.orElseThrow() == ExchangeState.COMPLETED;
            this.finish(trade, completed ? VillagerDealOutcome.STRUCK : VillagerDealOutcome.FAILED,
                completed ? "struck" : "exchange_rejected", currentTick);
        } else if (currentTick >= trade.exchangeTick + EXCHANGE_TIMEOUT_TICKS) {
            this.trades.cancel(VillagerOwnership.PLUGIN_KEY, new ExchangeRequestId(trade.exchange));
            this.finish(trade, VillagerDealOutcome.FAILED, "exchange_timed_out", currentTick);
        }
    }

    private void finish(final Trade trade, final VillagerDealOutcome outcome, final String code, final long currentTick) {
        if (trade.exchange != null) {
            this.exchanges.forget(trade.exchange);
        }
        this.running.remove(trade.village, trade);
        if (outcome == VillagerDealOutcome.STRUCK) {
            this.struck++;
        } else {
            this.failed++;
        }
        trade.deal = trade.deal.ended(outcome, code, currentTick);
        trade.encounter = this.encounters.deal(trade.encounter, trade.deal);
        this.logger.info("Deal " + trade.deal.dealId() + " " + (outcome == VillagerDealOutcome.STRUCK ? "struck" : "failed: " + code) + ".");
    }

    private void giveUp(final Trade trade, final String why, final long currentTick) {
        this.endWalk(trade);
        this.running.remove(trade.village, trade);
        this.restUntil.put(trade.buyer.actorId(), currentTick + AFTER_WALK_TICKS);
        this.logger.info("Trade walk given up: " + trade.buyer.resident().identityName() + " to "
            + trade.seller.resident().identityName() + ": " + why + ".");
    }

    /**
     * Says why a buyer that did not reach its seller is given up, for the line (live 2026-11-29 on the test server: twelve such
     * walks in two hours, none saying how the walk had ended or where the two stood): how the walk ended by Core's event
     * code and its status detail, with the request to find Core's own line by, or that it was still under way; and where
     * both stand, the seller's work and a field under it included, which keep it from being stopped or walked to.
     */
    private String apart(final Trade trade, final VillagerResidentView seller, final VillagerResidentView buyer, final String why) {
        final String walk = this.walks.outcome(trade.walk)
            .map(ended -> "ended " + ended.code() + this.navigation.status(trade.walk).value()
                .map(status -> ", Core's detail " + status.detailCode()).orElse(""))
            .orElse("was still under way");
        return " (" + why + "; walk " + trade.legs + " of " + MAX_LEGS + " " + walk + ", request " + trade.walk.value()
            + "; buyer at " + at(buyer.position()) + ", seller at " + at(seller.position())
            + (trade.sellerWorking ? ", still at its work" : "") + (this.onAField.test(seller) ? ", on a field" : "") + ")";
    }

    /** @return a body's place to the hundredth of a block, so that a body on a path, a slab or in water reads as such */
    private static String at(final org.bukkit.Location place) {
        return String.format(Locale.ROOT, "%.2f,%.2f,%.2f", place.getX(), place.getY(), place.getZ());
    }

    private void endWalk(final Trade trade) {
        if (this.walks.outcome(trade.walk).isEmpty()) {
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, trade.buyer.actorId(), trade.walk);
        }
        this.walks.forget(trade.walk);
    }

    private static String code(final String raw) {
        return raw == null || raw.isBlank() ? "exchange_failed" : raw.toLowerCase(Locale.ROOT);
    }

    /**
     * Deals decided in one pass and since the runtime started.
     *
     * @param struck deals struck this pass
     * @param refused deals not struck this pass
     * @param failed agreed deals whose exchange failed this pass
     * @param struckTotal deals struck since the runtime started
     * @param refusedTotal deals not struck since then
     * @param failedTotal failed exchanges since then
     */
    public record Summary(int struck, int refused, int failed, int struckTotal, int refusedTotal, int failedTotal) {
        /** No deal decided. */
        public static final Summary NONE = new Summary(0, 0, 0, 0, 0, 0);

        /** @return true when a deal was decided this pass */
        public boolean changed() {
            return this.struck + this.refused + this.failed > 0;
        }
    }

    /** One trade under way: the walk, then the encounter, the deal and its exchange. */
    private static final class Trade {
        private final String village;
        private final VillagerResidentView seller;
        private final VillagerResidentView buyer;
        private final VillagerWish wish;
        private NavigationRequestId walk;
        private int legs = 1;
        private boolean sellerWorking;
        private final long startedTick;
        private VillagerEncounter encounter;
        private VillagerDeal deal;
        private UUID exchange;
        /** When the deal was agreed, from which its exchange has {@link #EXCHANGE_TIMEOUT_TICKS}. */
        private long exchangeTick;
        /** What the buyer pays and the seller hands over, set once the deal is agreed. */
        private List<ExchangeLine> pays;
        private List<ExchangeLine> goods;
        private long retryTick;
        /** The neighbour whose need the buyer buys for it from a visiting trader, null for the buyer's own wish. */
        private ActorId forNeighbour;

        private Trade(
            final String village, final VillagerResidentView seller, final VillagerResidentView buyer, final VillagerWish wish,
            final NavigationRequestId walk, final long startedTick
        ) {
            this.village = village;
            this.seller = seller;
            this.buyer = buyer;
            this.wish = wish;
            this.walk = walk;
            this.startedTick = startedTick;
        }
    }
}
