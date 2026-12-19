package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeParty;
import ai.epic.core.api.trade.ExchangePartyKind;
import ai.epic.core.api.trade.ExchangeRequest;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.core.api.trade.ExchangeState;
import ai.epic.core.api.trade.TradeService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.role.VillagerDispositionEffects;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.bukkit.Location;

/**
 * Gives a completed plot step an immediate chance to receive exact pen materials on the server thread.
 * When a surplus holder is too far away, a recipient with pen work or a current fishing rod need
 * can walk to an existing village stand near that holder.
 * This owner holds only the recipient and releases its exact route on arrival, expiry, preemption or stop.
 * The ordinary exchange checks both residents and the actual goods again before transfer.
 * Fishing rod waits log a changed admission reason on the server thread.
 * Has residents hand what they can spare to a neighbour who needs it (residents
 * request the items they need from each other).
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS} at most one hand-over starts. Residents with a need
 * ({@link VillagerWishKind#NEED} in their wishlist, {@link VillagerWishlists}) are taken in turn;
 * each is awake, standing in a world, driven by no other owner, and of a village that is not
 * alarmed. For its needs in order, the free neighbour of its village nearest it that can spare an
 * accepted item ({@link VillagerNeedsPolicy#spare}, read from Core's inventory, less what the giver's
 * own needs accept, and none of what it holds for its own work under way, {@code reserved}; a
 * neighbour with no food at all gets any food above the giver's {@link VillagerNeedsPolicy#FOOD_NEEDED}; the giver's generosity
 * disposition then moves that amount, {@link VillagerDispositionEffects#neighbourShare}) gives as many as the
 * need misses, at most what it can spare, through Core's one-request hand-over
 * ({@code trades().exchange}, API 2.92, the giver walking to the receiver, nothing given back). The
 * giver's and the receiver's patrols or visits are ended first ({@code release}), so the receiver stands
 * still where the giver finds it. Both stay driven, and no routine walks them, until the exchange's
 * end comes from {@link VillagerWorkOutcomes} or Core's status ({@code trades().status}). At
 * {@link #EXCHANGE_TIMEOUT_TICKS} (a giver's walk across rough ground can take over a minute;
 * live 2026-10-23, giving up sooner resubmitted while the first walk still ran), the hand-over
 * is cancelled in Core so the giver stops walking ({@code trades().cancel}, API 2.95), and the receiver
 * then waits {@link #AFTER_GIFT_TICKS} so its wishlist catches up. An alarm in the village cancels
 * a hand-over under way at once, so a guard giving bread out by the fields walks to its post (live
 * 2026-10-28: a guard's hand-over held its navigation for 30 seconds of a raid), and a conversation
 * hold on either side also requests cancellation ({@link #preempt}). If Core refuses cancellation while committing,
 * both parties stay reserved until the original exchange ends. A refused hand-over leaves the
 * receiver alone for {@link #AFTER_REFUSAL_TICKS}, and one refused {@link #NO_STANDPOINT} names both parties to
 * {@link #onUnreachable}, since one may stand on a perch. Each hand-over's start and a
 * refusal are logged; a hand-over that ends before its timeout is reported to {@link #onHandedOver}, so the two
 * may stop and talk ({@link VillagerResidentEncounters}). Wants are not handed over, so residents do not pass spare food back and
 * forth; a want is bought from a neighbour instead ({@link VillagerNeighbourTrades}, API 2.13). One
 * want is handed over all the same, after every need: the planks for a resident's door, which a
 * crafter makes for that; the logs and dirt that also shut a door stay goods to
 * trade. So is the weapon or armour a crafter made on a guard's want, by that crafter to that guard and nobody else
 * ({@link #madeFor}; "Night guards first": "Gear made for a guard is handed to that guard").
 * A hand-over is started only between residents both within twelve blocks of their village's height and
 * within {@link #REACH_BLOCKS} of each other; otherwise it waits until they are. One at the edge of starving is handed food
 * and nothing else and gives nothing ({@link #foodOnlyFor}). One on a break for hunger short of the edge may be handed
 * any need, food first, since it stands where it is and the giver walks; it gives the material of another's food work
 * ({@link #foodWorkFor}), and anything at all to a neighbour already within {@link #NO_WALK_BLOCKS} of it, a hand-over
 * that costs it no walk (Minds, as director, 2026-11-14, by the purpose of the maintainer's "Stop and wait at the edge": nobody
 * works itself to death; Sandwall's crafter Raymond, on a hunger break, could not be handed the log of its miner's
 * pickaxe). A crafter's first-ranked need,
 * a hoe, pickaxe or furnace waiting on a log, may have a neighbour's barricade stock down to the one block that shuts its
 * door ({@link #firstNeeds}); when such a need, a need for a pickaxe, or a need for food finds no giver, one line says why, once while the
 * reason stays the same ({@code sayUnmet}). Server-thread only.</p>
 */
public final class VillagerGifts {
    static final long CHECK_PERIOD_TICKS = VillagerWorkRounds.PERIOD_TICKS;
    static final long EXCHANGE_TIMEOUT_TICKS = 6_000L;
    static final long AFTER_GIFT_TICKS = VillagerWishlists.REFRESH_TICKS;
    /** How long a receiver whose hand-over was refused waits before it is tried again. */
    static final long AFTER_REFUSAL_TICKS = 600L;
    /** Core's refusal of a hand-over for which no stance lets the giver reach the receiver. */
    private static final long PEN_TRIP_TIMEOUT_TICKS = 2_400L;
    static final String NO_STANDPOINT = "no_interaction_standpoint";
    /** How far a giver walks to a receiver, in blocks. */
    static final double REACH_BLOCKS = 48.0D;
    /** How near a giver on a hunger break must already stand to its receiver, in blocks: inside one house, no walk. */
    static final double NO_WALK_BLOCKS = 3.0D;
    /** Barricade blocks a giver keeps back from a neighbour's first-ranked need: the one that still shuts its door. */
    static final int BARRICADE_KEPT_FOR_A_FIRST_NEED = 1;

    /**
     * Whether a resident stands within {@code VillagerFarmSites.MAX_CLIMB} blocks of its village's height: a hand-over
     * is between residents at home (live 2026-11-13: a farmer was walked forty-four blocks down a slope to a neighbour
     * at the dirt pit, with wheat for the neighbour's bread, and was shot there).
     */
    static boolean atHome(final VillagerResidentView view) {
        return view.position() != null
            && Math.abs(view.position().getY() - view.villageCenter().getY()) <= ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB;
    }

    private final TradeService trades;
    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final Function<ActorId, ApiResult<List<VillagerWish>>> wishes;
    private final Function<ActorId, java.util.Set<ItemKey>> reserved;
    private final Consumer<ActorId> release;
    private final java.util.function.ToDoubleFunction<ActorId> generosity;
    private final Logger logger;
    private final Map<UUID, Gift> gifts = new HashMap<>();
    private record PenTrip(ActorProviderKey body, NavigationRequestId request, long deadline) {}
    private final Map<ActorId, PenTrip> penTrips = new HashMap<>();
    private NavigationService penNavigation;
    private Function<String, List<Location>> penMeetingPlaces = village -> List.of();
    private final Map<ActorId, Long> restUntil = new HashMap<>();
    /** Why each crafter's first-ranked need last found no giver, said once while it stays the same. */
    private final Map<ActorId, String> unmetSaid = new HashMap<>();
    private final Map<ActorId, String> rodWaits = new HashMap<>();
    /** Whether a resident stands on a field cell; nobody does until the host says how to tell. */
    private java.util.function.Predicate<VillagerResidentView> onAField = view -> false;
    /** Whether a resident is on a break for hunger, eating, starving or at the edge. */
    private java.util.function.Predicate<ActorId> onAHungerBreak = actorId -> false;
    /** Whether a receiver's wish is a material of its first-ranked craft: a hoe, pickaxe or furnace. */
    private java.util.function.BiPredicate<ActorId, VillagerWish> firstNeed = (actorId, wish) -> false;
    /** Whether a resident is at the edge of starving, when it does no work at all. */
    private java.util.function.Predicate<ActorId> atTheEdge = actorId -> false;
    /** Whether a wish is for its resident's own food work: a farmer's hoe, the materials of a hoe or bread it makes. */
    private java.util.function.BiPredicate<ActorId, VillagerWish> foodWork = (actorId, wish) -> false;
    /** Whether a resident starves or is at the edge of starving. */
    private java.util.function.Predicate<ActorId> hungry = actorId -> false;
    /** Farmers at the edge of starving, by the resident standing in for them, who gives them its food first and whole. */
    private Map<ActorId, Set<ActorId>> fedFirst = Map.of();
    private java.util.function.BiConsumer<ActorId, ActorId> handedOver = (giver, receiver) -> { };
    /** Hears both parties of a hand-over Core refused for want of a stance from which one could reach the other. */
    private java.util.function.Consumer<ActorId> unreachable = actorId -> { };

    /** Identifies goods already made by a crafter for the recipient of a production order. */
    interface MadeFor {
        boolean matches(ActorId giver, ActorId receiver, ItemKey item);
    }

    private MadeFor madeFor = (giver, receiver, item) -> false;

    /** Connects the server-thread crafting order evidence for completed pickaxes, upgrades and a guard's gear. */
    void madeFor(final MadeFor source) {
        this.madeFor = Objects.requireNonNull(source, "source");
    }

    private MadeFor madeForAnother = (giver, receiver, item) -> false;

    /**
     * Connects whether a giver carries a workpiece it made for a resident other than the receiver asked about. A weapon
     * or piece of armour so made is no other guard's to be handed, need or want.
     */
    void madeForAnother(final MadeFor source) {
        this.madeForAnother = Objects.requireNonNull(source, "source");
    }

    /** Whether a wish is a guard's want for a weapon, ammunition or armour, which only the crafter that made it for that guard hands over. */
    private static boolean gearWant(final VillagerWish wish) {
        return wish.kind() == VillagerWishKind.WANT && VillagerCraftingRules.GUARD_GEAR.contains(wish.purpose());
    }

    /**
     * Whether a free resident carries gear it made for this receiver's want, by the crafters' order records alone, so a
     * guard's many wants cost no inventory read while nothing was made for them.
     */
    private boolean gearMadeFor(final VillagerResidentView receiver, final VillagerWish wish, final List<VillagerResidentView> free) {
        return gearWant(wish) && free.stream().anyMatch(giver -> wish.accepted().stream()
            .anyMatch(item -> this.madeFor.matches(giver.actorId(), receiver.actorId(), item)));
    }

    private java.util.function.Function<ActorId, String> navigationEvidence = actor -> "unavailable";

    /** Reads the live Core route identifier on the server thread after a movement refusal. */
    void navigationEvidence(final java.util.function.Function<ActorId, String> source) {
        this.navigationEvidence = Objects.requireNonNull(source, "source");
    }

    /** Whom each character likes and dislikes (API 3.8); nobody until the host says. */
    private VillagerStandings standings = VillagerStandings.NONE;

    /** @param standings whom each character likes and dislikes */
    void standings(final VillagerStandings standings) {
        this.standings = java.util.Objects.requireNonNull(standings, "standings");
    }
    final VillagerWorkRounds workRound = new VillagerWorkRounds(VillagerWorkRounds.Duty.GIFTS);
    private int cursor;

    /**
     * Creates the owner.
     *
     * @param trades Core trades, for the hand-over
     * @param inventory Core inventory, for what a giver carries
     * @param outcomes exchange ends learned from Core events
     * @param wishes each resident's wishlist
     * @param reserved items a resident holds for its own work under way (a farmer's plot blocks), never given
     * @param release ends a giver's or receiver's patrol or feature visit before the hand-over
     * @param generosity each giver's {@code GENEROSITY} disposition (Villagers API 2.5), 0.5 when none is set
     * @param logger plugin logger
     */
    public VillagerGifts(
        final TradeService trades,
        final InventoryService inventory,
        final VillagerWorkOutcomes outcomes,
        final Function<ActorId, ApiResult<List<VillagerWish>>> wishes,
        final Function<ActorId, java.util.Set<ItemKey>> reserved,
        final Consumer<ActorId> release,
        final java.util.function.ToDoubleFunction<ActorId> generosity,
        final Logger logger
    ) {
        this.trades = Objects.requireNonNull(trades, "trades");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.wishes = Objects.requireNonNull(wishes, "wishes");
        this.reserved = Objects.requireNonNull(reserved, "reserved");
        this.release = Objects.requireNonNull(release, "release");
        this.generosity = Objects.requireNonNull(generosity, "generosity");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Ends finished hand-overs and, once a check is due, starts at most one.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives now
     */
    public void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> busy
    ) {
        tick(currentTick, capture, alarmed, busy, Set.of(), actor -> List.of());
    }

    /** Uses the current walking stands of existing village meeting features. */
    void penRendezvous(NavigationService navigation, VillagerVillageFeatureCatalog catalog) {
        this.penNavigation = navigation;
        this.penMeetingPlaces = village -> Stream.of(VillagerVillageFeatureKind.MEETING_WELL, VillagerVillageFeatureKind.HOMESTEAD)
            .flatMap(kind -> catalog.features(village, kind).stream())
            .map(VillagerVillageFeatureCatalog.Feature::target).toList();
    }

    /** Gives a farmer whose plot step just finished a chance to receive its outstanding pen bill. */
    void tick(long currentTick, VillagerResidentCapture capture, Set<String> alarmed, Set<ActorId> busy,
              Set<ActorId> plotStepEnded, Function<ActorId, List<VillagerWish>> penMaterials) {
        tick(currentTick, capture, alarmed, busy, plotStepEnded, penMaterials, actor -> List.of());
    }

    /** Fits fishing rod rendezvous around ordinary local handovers and existing pen work. */
    void tick(long currentTick, VillagerResidentCapture capture, Set<String> alarmed, Set<ActorId> busy,
              Set<ActorId> plotStepEnded, Function<ActorId, List<VillagerWish>> penMaterials,
              Function<ActorId, List<VillagerWish>> fishingRods) {
        if (!capture.complete()) {
            return;
        }
        for (Map.Entry<UUID, Gift> entry : Map.copyOf(this.gifts).entrySet()) {
            final boolean overtaken = capture.byActor(entry.getValue().receiver())
                .map(view -> alarmed.contains(view.villageKey())).orElse(false);
            final boolean timedOut = overtaken || currentTick >= entry.getValue().startedTick() + EXCHANGE_TIMEOUT_TICKS;
            final boolean ended = this.outcomes.outcome(entry.getKey()).isPresent() || this.ended(entry.getKey());
            if (!ended && timedOut && this.trades.cancel(VillagerOwnership.PLUGIN_KEY, new ExchangeRequestId(entry.getKey()))
                .outcome() == ai.epic.core.api.ApiOutcome.CONFLICT) {
                // Core can still be committing the same exchange. Keep both participants reserved.
                continue;
            }
            if (ended || timedOut) {
                this.outcomes.forget(entry.getKey());
                this.gifts.remove(entry.getKey());
                this.restUntil.put(entry.getValue().receiver(), currentTick + AFTER_GIFT_TICKS);
                if (!timedOut) {
                    this.handedOver.accept(entry.getValue().giver(), entry.getValue().receiver());
                }
            }
        }
        this.restUntil.values().removeIf(until -> until <= currentTick);
        final Set<ActorId> arrived = new HashSet<>();
        this.pollPenTrips(currentTick, capture, alarmed, busy,
            actor -> Stream.concat(penMaterials.apply(actor).stream(), fishingRods.apply(actor).stream()).toList(), arrived);
        final Set<ActorId> readyForPen = new HashSet<>(plotStepEnded);
        readyForPen.addAll(arrived);
        final boolean ordinaryDue = this.workRound.due(currentTick);
        if (!ordinaryDue && readyForPen.isEmpty()) return;
        final List<VillagerResidentView> free = capture.residents().stream()
            .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && view.position() != null)
            .filter(view -> !alarmed.contains(view.villageKey()))
            .filter(view -> !busy.contains(view.actorId()) && !this.activeActorIds().contains(view.actorId()))
            .sorted(Comparator.comparing(view -> view.actorId().toString()))
            .toList();
        final var rodRequests = ordinaryDue ? capture.residents().stream()
            .filter(view -> !fishingRods.apply(view.actorId()).isEmpty())
            .sorted(Comparator.comparing(view -> view.actorId().toString())).toList() : List.<VillagerResidentView>of();
        if (ordinaryDue) {
            this.rodWaits.keySet().retainAll(rodRequests.stream().map(VillagerResidentView::actorId).toList());
            for (var receiver : rodRequests) {
                if (!free.contains(receiver)) this.rodWait(receiver, "recipient asleep, busy or alarmed");
            }
        }
        if (ordinaryDue) for (var receiver : free) {
            if (this.fedFirst.values().stream().anyMatch(farmers -> farmers.contains(receiver.actorId()))
                && !this.restUntil.containsKey(receiver.actorId()) && this.start(receiver, free, currentTick)) {
                return;
            }
        }
        for (var receiver : free) {
            if ((!ordinaryDue && !readyForPen.contains(receiver.actorId())) || this.restUntil.containsKey(receiver.actorId())) continue;
            var pen = penMaterials.apply(receiver.actorId());
            if (pen.isEmpty()) continue;
            if (this.handOver(receiver, free, currentTick, pen)) return;
            if (!this.restUntil.containsKey(receiver.actorId()) && this.startPenTrip(receiver, free, pen, currentTick, false)) return;
        }
        for (var receiver : free) {
            if (arrived.contains(receiver.actorId()) && !this.restUntil.containsKey(receiver.actorId())
                && this.handOver(receiver, free, currentTick, fishingRods.apply(receiver.actorId()))) return;
        }
        if (!ordinaryDue) return;
        for (int tried = 0; tried < free.size(); tried++) {
            final VillagerResidentView receiver = free.get(Math.floorMod(this.cursor++, free.size()));
            if (this.restUntil.containsKey(receiver.actorId())) continue;
            if (this.start(receiver, free, currentTick)) return;
            if (arrived.contains(receiver.actorId()) || this.restUntil.containsKey(receiver.actorId())) continue;
            // Give a distant rod the same recipient turn as a local offer before moving the cursor.
            var rods = fishingRods.apply(receiver.actorId());
            if (!rods.isEmpty() && this.startPenTrip(receiver, free, rods, currentTick, true)) return;
        }
    }

    private void rodWait(VillagerResidentView receiver, String reason) {
        if (!reason.equals(this.rodWaits.put(receiver.actorId(),reason))) {
            this.logger.info(receiver.resident().identityName()+" waits for a fishing rod handover: "+reason+".");
        }
    }

    /** @param listener hears each hand-over that ended with the giver beside the receiver (not timed out), giver first */
    public void onHandedOver(final java.util.function.BiConsumer<ActorId, ActorId> listener) {
        this.handedOver = Objects.requireNonNull(listener, "listener");
    }

    /**
     * @param listener hears the giver and then the receiver of each hand-over Core refused {@code no_interaction_standpoint}:
     *     one of them may stand where nobody can reach it, a perch whose body asks for no walk of its own
     */
    public void onUnreachable(final java.util.function.Consumer<ActorId> listener) {
        this.unreachable = Objects.requireNonNull(listener, "listener");
    }

    /** @return residents giving or receiving */
    public Set<ActorId> activeActorIds() {
        final java.util.Set<ActorId> active = new java.util.HashSet<>(this.penTrips.keySet());
        this.gifts.values().forEach(gift -> {
            active.add(gift.giver());
            active.add(gift.receiver());
        });
        return Set.copyOf(active);
    }

    /**
     * Cancels the hand-over a resident gives or receives because a conversation hold now has it.
     * Core cancels an exchange that is still approaching; one already committing refuses
     * ({@code CONFLICT}), stays here and ends as usual, the resident staying active until then. The receiver waits
     * {@link #AFTER_GIFT_TICKS} before another, as after any hand-over.
     *
     * @param actorId giver or receiver
     * @param currentTick server tick
     * @return true when a hand-over was cancelled
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        boolean cancelled = this.cancelPenTrip(actorId);
        for (Map.Entry<UUID, Gift> entry : Map.copyOf(this.gifts).entrySet()) {
            final Gift gift = entry.getValue();
            if (!gift.giver().equals(actorId) && !gift.receiver().equals(actorId)) {
                continue;
            }
            // CONFLICT: committing or already over; it ends as usual on a later pass.
            if (this.trades.cancel(VillagerOwnership.PLUGIN_KEY, new ExchangeRequestId(entry.getKey())).outcome()
                == ai.epic.core.api.ApiOutcome.CONFLICT) {
                continue;
            }
            this.logger.info("Hand-over cut short for a conversation: request " + entry.getKey() + ".");
            this.outcomes.forget(entry.getKey());
            this.gifts.remove(entry.getKey());
            this.restUntil.put(gift.receiver(), currentTick + AFTER_GIFT_TICKS);
            cancelled = true;
        }
        return cancelled;
    }

    /** Forgets every hand-over; one already submitted finishes in Core. */
    /**
     * Tells the hand-overs who is on a break for hunger. The host lets such a resident through though it is on a
     * break, so that it can be handed what it needs, food first; at the edge it is handed food and nothing else and
     * gives nothing ({@link #foodWorkFor} says who is at the edge).
     *
     * @param onAHungerBreak whether a resident is eating, starving with nothing to eat, or at the edge of starving
     */
    public void foodOnlyFor(final java.util.function.Predicate<ActorId> onAHungerBreak) {
        this.onAHungerBreak = Objects.requireNonNull(onAHungerBreak, "onAHungerBreak");
    }

    /**
     * Lets food work through a hunger break short of the edge, as the storehouse does (Minds' scout, 2026-11-13: in
     * Fallowmere, every resident starving, Warren's bread waited on one wheat all night while Alice carried wheat, since
     * a receiver on a hunger break was handed food only and a giver on one gave nothing). Short of the edge, one on a
     * hunger break may hand the material of another's food work to it. One at the edge is still handed food and nothing
     * else, and gives nothing.
     *
     * @param atTheEdge whether a resident is at the edge of starving
     * @param foodWork whether a wish is for its resident's own food work
     */
    public void foodWorkFor(
        final java.util.function.Predicate<ActorId> atTheEdge, final java.util.function.BiPredicate<ActorId, VillagerWish> foodWork
    ) {
        this.atTheEdge = Objects.requireNonNull(atTheEdge, "atTheEdge");
        this.foodWork = Objects.requireNonNull(foodWork, "foodWork");
    }

    /**
     * Lets a crafter's first-ranked need have a neighbour's barricade stock down to {@link #BARRICADE_KEPT_FOR_A_FIRST_NEED}
     * block (Minds, 2026-11-14, as director: Sandwall's pickaxe for its miner waited on one log while all 21 of its wood lay
     * in pockets as barricade stock, two blocks a resident, which a hand-over never offered).
     *
     * @param firstNeed whether a receiver's wish is a material of its hoe, pickaxe or furnace order
     */
    public void firstNeeds(final java.util.function.BiPredicate<ActorId, VillagerWish> firstNeed) {
        this.firstNeed = Objects.requireNonNull(firstNeed, "firstNeed");
    }

    /** Whether a receiver's need is its own food work, which a hunger break short of the edge lets through. */
    private boolean foodWorkOf(final ActorId receiver, final VillagerWish need) {
        return !this.atTheEdge.test(receiver) && this.foodWork.test(receiver, need);
    }

    /**
     * Keeps hand-overs off the crops (Minds, 2026-11-13: a walk that is not field work gets no goal on farmland): a
     * receiver standing on a field cell is given nothing until it has stepped off, since Core walks the giver to it.
     * The one exception is food for a receiver who starves or is at the edge, which is never held for a field: a life
     * comes before a crop cell.
     *
     * @param onAField whether a resident stands on a field cell
     * @param hungry whether a resident starves or is at the edge of starving
     */
    public void keepOffFields(final java.util.function.Predicate<VillagerResidentView> onAField, final java.util.function.Predicate<ActorId> hungry) {
        this.onAField = Objects.requireNonNull(onAField, "onAField");
        this.hungry = Objects.requireNonNull(hungry, "hungry");
    }

    /**
     * Tells the hand-overs which farmers at the edge of starving a stand-in feeds (Minds, 2026-11-13: the stand-in's
     * first loaf goes to a farmer at the edge, so that the stand-in ends soonest). Such a farmer is looked at before
     * anyone's turn each check, and its stand-in gives it every food item it carries, keeping none for itself and
     * whatever its generosity; every other bound of a hand-over holds.
     *
     * @param fedFirst the farmers at the edge, by the resident standing in for them
     */
    public void feedFirst(final Map<ActorId, Set<ActorId>> fedFirst) {
        this.fedFirst = Map.copyOf(fedFirst);
    }

    public void stop() {
        for (var actor : List.copyOf(this.penTrips.keySet())) this.cancelPenTrip(actor);
        this.gifts.keySet().forEach(this.outcomes::forget);
        this.gifts.clear();
        this.restUntil.clear();
        this.unmetSaid.clear();
        this.rodWaits.clear();
        this.workRound.reset();
    }

    private boolean startPenTrip(VillagerResidentView receiver, List<VillagerResidentView> free,
                                 List<VillagerWish> pen, long tick, boolean rod) {
        if (this.penNavigation == null || !atHome(receiver) || this.onAHungerBreak.test(receiver.actorId())
            || this.atTheEdge.test(receiver.actorId()) || !receiver.snapshot().bindingAvailable()) {
            if (rod) this.rodWait(receiver,"recipient cannot start a meeting walk");
            return false;
        }
        var carriers = free.stream().filter(giver -> !giver.actorId().equals(receiver.actorId())
            && giver.villageKey().equals(receiver.villageKey()) && giver.world().equals(receiver.world())
            && atHome(giver) && !this.onAHungerBreak.test(giver.actorId())
            && !this.atTheEdge.test(giver.actorId())).filter(giver -> {
                var carried = this.inventory.snapshot(giver.actorId()).value().filter(InventorySnapshot::detailsComplete)
                    .map(InventorySnapshot::aggregateCounts).orElse(Map.of());
                var own = this.wishes.apply(giver.actorId()).value().orElse(List.of());
                var held = this.reserved.apply(giver.actorId());
                return pen.stream().anyMatch(wish -> wish.missing() > 0 && wish.accepted().stream()
                    .anyMatch(item -> !held.contains(item) && spare(giver, carried, own, item, wish, receiver.actorId()) > 0));
            }).toList();
        if (carriers.isEmpty()) {
            if (rod) this.rodWait(receiver,"no free neighbour with a verified spare rod");
            return false;
        }
        var meeting = this.penMeetingPlaces.apply(receiver.villageKey()).stream()
            .filter(place -> place.getWorld().equals(receiver.world()))
            .filter(place -> Math.abs(place.getY() - receiver.villageCenter().getY()) <= ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB)
            .filter(place -> receiver.position().distanceSquared(place) > NO_WALK_BLOCKS * NO_WALK_BLOCKS)
            .filter(place -> carriers.stream().anyMatch(giver -> giver.position().distanceSquared(place)
                <= (REACH_BLOCKS - 2) * (REACH_BLOCKS - 2)))
            .min(Comparator.comparingDouble(place -> receiver.position().distanceSquared(place)));
        if (meeting.isEmpty()) {
            if (rod) this.rodWait(receiver,"no eligible village meeting stand near "+carriers.stream()
                .map(view -> view.resident().identityName()).sorted().toList());
            return false;
        }
        var place = meeting.orElseThrow();
        this.release.accept(receiver.actorId());
        var route = this.penNavigation.submit(VillagerNavigationRequests.visit(receiver.actorId(), place, NavigationPriority.ROUTINE));
        if (route.value().isEmpty()) {
            if (rod) this.rodWait(receiver,"meeting walk refused: "+route.code());
            this.restUntil.put(receiver.actorId(), tick + AFTER_REFUSAL_TICKS);
            return false;
        }
        var request = route.value().orElseThrow();
        this.penTrips.put(receiver.actorId(), new PenTrip(receiver.snapshot().providerKey(), request, tick + PEN_TRIP_TIMEOUT_TICKS));
        this.logger.info("Pen handover walk started for " + receiver.resident().identityName() + " to "
            + place.getBlockX() + "," + place.getBlockY() + "," + place.getBlockZ() + " (request " + request.value() + ").");
        return true;
    }

    private void pollPenTrips(long tick, VillagerResidentCapture capture, Set<String> alarmed, Set<ActorId> busy,
                              Function<ActorId, List<VillagerWish>> penMaterials, Set<ActorId> ready) {
        for (var entry : Map.copyOf(this.penTrips).entrySet()) {
            var actor = entry.getKey();
            var trip = entry.getValue();
            var receiver = capture.byActor(actor).orElse(null);
            if (receiver == null || !receiver.snapshot().bindingAvailable() || !receiver.snapshot().providerKey().equals(trip.body())
                || receiver.phase() != VillagerDailyPhase.ACTIVE || alarmed.contains(receiver.villageKey()) || busy.contains(actor)
                || this.atTheEdge.test(actor) || this.onAHungerBreak.test(actor) || penMaterials.apply(actor).isEmpty()
                || tick >= trip.deadline()) {
                this.cancelPenTrip(actor);
                this.restUntil.put(actor, tick + AFTER_REFUSAL_TICKS);
                continue;
            }
            var status = this.penNavigation.status(trip.request()).value()
                .filter(read -> read.actorId().equals(actor) && read.requestId().equals(trip.request()));
            if (status.isEmpty()) continue;
            switch (status.orElseThrow().state()) {
                case ARRIVED -> {
                    this.penTrips.remove(actor);
                    ready.add(actor);
                    this.logger.info("Pen handover walk arrived for " + receiver.resident().identityName()
                        + " (request " + trip.request().value() + ").");
                }
                case FAILED, CANCELLED -> {
                    this.penTrips.remove(actor);
                    this.restUntil.put(actor, tick + AFTER_REFUSAL_TICKS);
                }
                default -> { }
            }
        }
    }

    private boolean cancelPenTrip(ActorId actor) {
        var trip = this.penTrips.remove(actor);
        if (trip == null) return false;
        this.penNavigation.cancel(VillagerOwnership.PLUGIN_KEY, actor, trip.request());
        return true;
    }

    /**
     * What a giver can spare of an item: nothing of a smelter's input to another smelter, else its role's spare less
     * what its own needs keep, so a farmer's
     * frame logs or a builder's blocks are not handed away and handed back (live 2026-10-28), then
     * moved by the giver's generosity ({@link VillagerDispositionEffects#neighbourShare}). A resident standing in
     * for a farmer at the edge of starving spares that farmer all the food it carries ({@link #feedFirst}).
     */
    /** Checks a possible tool gift on the server thread without moving either resident or reserving items. */
    boolean canGiveTool(final VillagerResidentView giver, final VillagerResidentView receiver, final VillagerWish wish) {
        if (wish.kind() != VillagerWishKind.NEED || !giver.world().equals(receiver.world())
            || !atHome(giver) || !atHome(receiver) || this.onAField.test(receiver)
            || giver.position().distanceSquared(receiver.position()) > REACH_BLOCKS * REACH_BLOCKS
            || this.onAHungerBreak.test(receiver.actorId()) && this.atTheEdge.test(receiver.actorId())
            || this.onAHungerBreak.test(giver.actorId()) && (this.atTheEdge.test(giver.actorId())
                || !this.foodWorkOf(receiver.actorId(), wish)
                    && giver.position().distanceSquared(receiver.position()) > NO_WALK_BLOCKS * NO_WALK_BLOCKS)) {
            return false;
        }
        final var carried = this.inventory.snapshot(giver.actorId()).value()
            .filter(InventorySnapshot::detailsComplete).map(InventorySnapshot::aggregateCounts).orElse(Map.of());
        final var own = this.wishes.apply(giver.actorId()).value().orElse(List.of());
        final var held = this.reserved.apply(giver.actorId());
        return wish.accepted().stream().anyMatch(item -> !held.contains(item)
            && this.spare(giver, carried, own, item, wish, receiver.actorId()) > 0);
    }

    private int spare(
        final VillagerResidentView giver,
        final Map<ItemKey, Integer> carried,
        final List<VillagerWish> own,
        final ItemKey item,
        final VillagerWish need,
        final ActorId receiver
    ) {
        if (VillagerSmelting.inputNeed(need) && VillagerSmelting.SMELTER_ROLES.contains(giver.professionId())) {
            // A smelter's input stays with the smelter that holds it: passing it to another smelter smelts nothing sooner.
            // Live 2026-12-01 on the test server: Stonefield's one raw iron went Eliza, Shane, Faye and back to Eliza in fifteen
            // minutes, each time an order that would have smelted it was set aside for a moment, and was never smelted.
            return 0;
        }
        if (VillagerNeedsPolicy.FOODS.contains(item) && this.fedFirst.getOrDefault(giver.actorId(), Set.of()).contains(receiver)) {
            // The stand-in's food is for the farmer it stands in for: nothing of it is kept back, whatever its nature.
            return carried.getOrDefault(item, 0);
        }
        final int kept = own.stream().filter(wish -> wish.kind() == VillagerWishKind.NEED && wish.accepted().contains(item))
            .mapToInt(VillagerWish::wanted).sum();
        // A neighbour with no food at all is fed from anything above a giver's own need, not only above
        // what it wants to keep (live 2026-10-28: residents starved beside neighbours carrying bread).
        final int roleSpare = need.purpose() == VillagerWishPurpose.FOOD && need.held() == 0
            && VillagerNeedsPolicy.FOODS.contains(item)
            ? Math.max(0, VillagerNeedsPolicy.FOODS.stream().mapToInt(food -> carried.getOrDefault(food, 0)).sum()
                - VillagerNeedsPolicy.FOOD_NEEDED)
            // A crafter's first-ranked need (a hoe, pickaxe or furnace waiting on a log) may have a neighbour's barricade
            // stock down to the one block that shuts its door: needs before wants (Minds, 2026-11-14, as director).
            : VillagerNeedsPolicy.spare(giver.professionId(), carried, item,
                this.firstNeed.test(receiver, need) ? BARRICADE_KEPT_FOR_A_FIRST_NEED : Integer.MAX_VALUE);
        final int held = carried.getOrDefault(item, 0);
        final int base = Math.max(0, Math.min(Math.min(roleSpare, held), held - kept));
        if (VillagerCraftingRules.GUARD_GEAR.contains(need.purpose()) && this.madeForAnother.matches(giver.actorId(), receiver, item)) {
            // Made for another guard: that guard's alone, so a village's first sword and armour reach its night watch
            // ("Night guards first") instead of the guard whose turn at the hand-overs comes first.
            return 0;
        }
        if (VillagerCraftingRules.copperUpgrade(need) || gearWant(need)) {
            return base > 0 && this.madeFor.matches(giver.actorId(), receiver, item) ? 1 : 0;
        }
        if (base > 0 && VillagerCraftingRules.pickaxe(need)
            && this.madeFor.matches(giver.actorId(), receiver, item)) {
            // The crafter already took this order for the recipient. Hand over one available workpiece.
            return 1;
        }
        final int share = VillagerDispositionEffects.neighbourShare(base, VillagerNeedsPolicy.FOODS.contains(item),
            VillagerNeedsPolicy.FOODS.stream().mapToInt(food -> carried.getOrDefault(food, 0)).sum(),
            this.generosity.applyAsDouble(giver.actorId()));
        return Math.max(0, Math.min(share, held - kept));
    }

    private boolean start(final VillagerResidentView receiver, final List<VillagerResidentView> free, final long currentTick) {
        if (this.handOver(receiver, free, currentTick, this.wishes.apply(receiver.actorId()).value().orElse(List.of()))) {
            this.unmetSaid.remove(receiver.actorId());
            return true;
        }
        this.sayUnmet(receiver, free);
        return false;
    }

    /**
     * Says once why a first-ranked craft material, required pickaxe, or food need found
     * no giver this look,
     * by the rule that turned each one away (villagers-scout, 2026-11-14: Sandwall's pickaxe order for its miner was
     * dropped three times with no hand-over and no line saying why).
     */
    private void sayUnmet(final VillagerResidentView receiver, final List<VillagerResidentView> free) {
        final List<VillagerWish> wishes = this.wishes.apply(receiver.actorId()).value().orElse(List.of());
        final Optional<VillagerWish> order = wishes.stream().filter(wish -> this.firstNeed.test(receiver.actorId(), wish)).findFirst();
        // A need for food is said too (live 2026-11-15, 09:14-09:44: 775's three guards carried no food for half an hour
        // beside a baker with twelve loaves to spare, and no line said why no hand-over started).
        final var food = wishes.stream()
            .filter(wish -> wish.kind() == VillagerWishKind.NEED && wish.purpose() == VillagerWishPurpose.FOOD).findFirst();
        final var first = order.or(() -> food).or(() -> wishes.stream()
            .filter(wish -> wish.kind() == VillagerWishKind.NEED && VillagerCraftingRules.pickaxe(wish)).findFirst());
        if (first.isEmpty()) {
            this.unmetSaid.remove(receiver.actorId());
            return;
        }
        final String why;
        if (this.onAHungerBreak.test(receiver.actorId()) && this.atTheEdge.test(receiver.actorId())) {
            why = "it is at the edge of starving, when it is handed food only";
        } else if (!atHome(receiver)) {
            why = "it stands more than " + ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB + " blocks from its village's height";
        } else if (this.onAField.test(receiver)) {
            why = "it stands on a field";
        } else {
            int away = 0;
            int breaking = 0;
            int none = 0;
            int others = 0;
            for (VillagerResidentView giver : free) {
                if (!giver.villageKey().equals(receiver.villageKey()) || giver.actorId().equals(receiver.actorId())) {
                    continue;
                }
                others++;
                if (!giver.world().equals(receiver.world()) || !atHome(giver)
                    || giver.position().distanceSquared(receiver.position()) > REACH_BLOCKS * REACH_BLOCKS) {
                    away++;
                } else if (this.onAHungerBreak.test(giver.actorId())) {
                    breaking++;
                } else {
                    none++;
                }
            }
            why = others + " neighbours awake and free: " + away + " away from home or beyond " + (int) REACH_BLOCKS + " blocks, "
                + breaking + " on a hunger break further than " + (int) NO_WALK_BLOCKS + " blocks, " + none + " with none of it to spare (or holding it for work under way);"
                + " the rest asleep or busy";
        }
        // Said once while its reason stays the same, whatever the counts (live 2026-11-14: Quentin's line, its counts
        // moving as neighbours walked about, was said every few seconds).
        final String reason = first.orElseThrow().accepted() + ":" + why.replaceAll("\\d+", "#");
        if (!reason.equals(this.unmetSaid.put(receiver.actorId(), reason))) {
            final String need = order.isPresent() ? "'s first need, " + first.orElseThrow().accepted() + " for its order,"
                : food.isPresent() ? "'s need for food" : "'s need for a pickaxe";
            this.logger.info(receiver.resident().identityName() + need + " finds no giver: " + why + ".");
        }
    }

    /** Ordinary nonfood workpiece delivery uses the same home, height, farmland and hunger boundaries as a gift. */
    boolean canHandOverWorkpiece(VillagerResidentView giver,VillagerResidentView receiver) {
        if (!atHome(giver) || !atHome(receiver) || this.onAField.test(receiver)
            || this.atTheEdge.test(giver.actorId()) || this.atTheEdge.test(receiver.actorId())) { return false; }
        double distance = giver.position().distanceSquared(receiver.position());
        return distance <= REACH_BLOCKS*REACH_BLOCKS
            && (!this.onAHungerBreak.test(giver.actorId()) || distance <= NO_WALK_BLOCKS*NO_WALK_BLOCKS);
    }

    private boolean handOver(final VillagerResidentView receiver, final List<VillagerResidentView> free, final long currentTick,
                             final List<VillagerWish> offered) {
        // Needs, then door planks and gear made for this recipient. The
        // logs and dirt that also shut a door stay goods neighbours trade.
        // A guard's wanted weapon or armour is such gear once a crafter made it for that guard (
        // "Night guards first"). Live 2026-11-29 on the test server: "iron_boots for Hazel", a night guard, waited out the
        // hand-over time in the crafter's pockets, went to a chest, and "Guard Ada puts on iron_boots", a day guard.
        // One at the edge is handed food and nothing else. One on a break for hunger short of it may be handed any need,
        // food first: it stands where it is, and Core walks the giver.
        final boolean onABreak = this.onAHungerBreak.test(receiver.actorId());
        final boolean foodOnly = onABreak && this.atTheEdge.test(receiver.actorId());
        final List<VillagerWish> needs = offered.stream()
            .filter(wish -> wish.kind() == VillagerWishKind.NEED || VillagerNeedsPolicy.doorBlocks(wish)
                || VillagerCraftingRules.copperUpgrade(wish) || this.gearMadeFor(receiver, wish, free))
            .filter(wish -> !foodOnly || wish.purpose() == VillagerWishPurpose.FOOD)
            .sorted(Comparator.comparing((VillagerWish wish) -> onABreak && wish.purpose() == VillagerWishPurpose.FOOD ? 0 : 1)
                .thenComparing(wish -> wish.kind() == VillagerWishKind.NEED ? 0 : 1))
            .toList();
        if (needs.isEmpty() || !atHome(receiver)) {
            // A receiver far above or below its village is not walked to: the hand-over waits until it is home.
            return false;
        }
        // Nor is one standing on a field walked to, where the giver would tread the crops: that waits until it steps
        // off. But food for one who starves or is at the edge is never held for a field: a life comes before a crop
        // cell (Minds, 2026-11-13).
        final boolean onAField = this.onAField.test(receiver);
        final boolean hungry = this.hungry.test(receiver.actorId());
        final List<VillagerResidentView> neighbours = free.stream()
            .filter(view -> view.villageKey().equals(receiver.villageKey()) && !view.actorId().equals(receiver.actorId()))
            .filter(view -> view.world().equals(receiver.world()))
            .filter(view -> atHome(view) && view.position().distanceSquared(receiver.position()) <= REACH_BLOCKS * REACH_BLOCKS)
            // A giver that dislikes the receiver gives last: only while no other neighbour can serve the need (API 3.8).
            .sorted(Comparator.comparing((VillagerResidentView view) -> this.standings.towardResident(view.resident().identityId(),
                    receiver.resident().identityId()) == VillagerStandings.Toward.DISLIKED)
                .thenComparingDouble(view -> view.position().distanceSquared(receiver.position())))
            .toList();
        for (VillagerWish need : needs) {
            if (onAField && !(hungry && need.purpose() == VillagerWishPurpose.FOOD)) {
                continue;
            }
            // A giver on a hunger break gives only short of the edge, and then only to food work or to a neighbour it already
            // stands beside: handing that over is food work, or costs it no walk.
            final boolean foodWorkNeed = this.foodWorkOf(receiver.actorId(), need) && need.purpose() != VillagerWishPurpose.FOOD;
            for (VillagerResidentView giver : neighbours) {
                if (this.onAHungerBreak.test(giver.actorId()) && (this.atTheEdge.test(giver.actorId())
                    || !foodWorkNeed && giver.position().distanceSquared(receiver.position()) > NO_WALK_BLOCKS * NO_WALK_BLOCKS)) {
                    continue;
                }
                final Map<ItemKey, Integer> carried = this.inventory.snapshot(giver.actorId()).value()
                    .map(InventorySnapshot::aggregateCounts).orElse(Map.of());
                final List<VillagerWish> own = this.wishes.apply(giver.actorId()).value().orElse(List.of());
                final java.util.Set<ItemKey> held = this.reserved.apply(giver.actorId());
                final boolean door = VillagerNeedsPolicy.doorBlocks(need);
                final Optional<ItemKey> item = need.accepted().stream()
                    .filter(key -> !door || key.value().endsWith("_planks"))
                    .filter(key -> !held.contains(key) && spare(giver, carried, own, key, need, receiver.actorId()) > 0)
                    .findFirst();
                if (item.isEmpty()) {
                    continue;
                }
                final int amount = Math.min(need.missing(), spare(giver, carried, own, item.orElseThrow(), need, receiver.actorId()));
                // The receiver stands still for the hand-over too: Core refuses one to a moving receiver
                // (API 2.99, receiver_moving), and a roaming receiver walked out of reach (live 2026-10-27).
                this.release.accept(giver.actorId());
                this.release.accept(receiver.actorId());
                final UUID request = UUID.randomUUID();
                final ApiResult<ExchangeRequestId> submitted = this.trades.exchange(new ExchangeRequest(
                    new ExchangeRequestId(request), VillagerOwnership.PLUGIN_KEY,
                    new ExchangeParty(ExchangePartyKind.ACTOR, giver.actorId().toString()),
                    new ExchangeParty(ExchangePartyKind.ACTOR, receiver.actorId().toString()),
                    List.of(new ExchangeLine(item.orElseThrow(), amount)), List.of(), true
                ));
                final String what = giver.resident().identityName() + " gives " + receiver.resident().identityName() + " "
                    + item.orElseThrow().value() + " x" + amount;
                if (submitted.value().isEmpty()) {
                    // Where each stood, so Core can tell what ruled out every stance (core-opus, 2026-11-15).
                    this.logger.info("Hand-over refused: " + what + ": " + submitted.code() + "; giver at "
                        + giver.position().getBlockX() + "," + giver.position().getBlockY() + "," + giver.position().getBlockZ() + ", receiver at "
                        + receiver.position().getBlockX() + "," + receiver.position().getBlockY() + "," + receiver.position().getBlockZ() + ".");
                    if ("receiver_moving".equals(submitted.code()) || "actor_navigation_active".equals(submitted.code())) {
                        this.logger.info("Hand-over navigation: giver=" + giver.actorId() + " route="
                            + this.navigationEvidence.apply(giver.actorId()) + ", receiver=" + receiver.actorId()
                            + " route=" + this.navigationEvidence.apply(receiver.actorId()) + ".");
                    }
                    this.restUntil.put(receiver.actorId(), currentTick + AFTER_REFUSAL_TICKS);
                    if (NO_STANDPOINT.equals(submitted.code())) {
                        this.unreachable.accept(giver.actorId());
                        this.unreachable.accept(receiver.actorId());
                    }
                    return false;
                }
                this.logger.info("Hand-over started: " + what + " (" + need.reason() + ", request " + request + ").");
                this.outcomes.watch(request);
                this.gifts.put(request, new Gift(giver.actorId(), receiver.actorId(), currentTick));
                return true;
            }
        }
        return false;
    }

    /** Whether Core reports a hand-over finished, in case its end event was missed. */
    private boolean ended(final UUID request) {
        return this.trades.status(new ExchangeRequestId(request)).value()
            .map(status -> status.state() == ExchangeState.COMPLETED || status.state() == ExchangeState.REJECTED)
            .orElse(false);
    }

    /** One hand-over in Core: who gives, who receives, and when it began. */
    private record Gift(ActorId giver, ActorId receiver, long startedTick) {
    }
}
