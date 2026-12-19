package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.control.EngagementSnapshot;
import ai.epic.core.api.control.LookRequest;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.PerceptionSnapshot;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.core.api.trade.ExchangeParty;
import ai.epic.core.api.trade.ExchangePartyKind;
import ai.epic.core.api.trade.ExchangeRequest;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.core.api.trade.TradeService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerHireWork;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerRequestKind;
import ai.epic.villagers.api.VillagerRequestState;
import ai.epic.villagers.api.VillagerRequestStatus;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.behavior.VillagerThreatPolicy;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Carries out the live resident requests in {@link VillagerRequestRegistry} through EpicAI-Core,
 * as the residents' owner (Villagers API 2.3), and ends each one.
 *
 * <p>Each host pass, for every live request: it ends the request when a bound is crossed (its
 * {@code maxTicks}, {@code EXPIRED expired}; the resident gone or replaced,
 * {@code resident_not_observed} or {@code character_replaced}; its night come (awake, its walk home included, it goes
 * on: "Anything while awake"), {@code day_over}; called to guard duty, {@code called_to_duty}, unless it is a guard hired to guard; its village alarmed,
 * {@code village_alarmed}; and, for a request that stays with the player, the player offline, in
 * another world or more than {@link #PLAYER_LEASH_BLOCKS} away, {@code player_lost}); otherwise it
 * advances the request. A follow is one Core follow request on the player; come here walks to
 * where the player stands, again while the player has moved off (up to {@link #MAX_LEGS} walks);
 * go to walks once to the place {@link VillagerRequestPlaces} resolves, and lead walks there too, stopping for its
 * player as {@link VillagerLeadPace} says ({@code waiting_for_player}, then {@code player_left_behind}), and, led to a
 * resident that has walked on by the time it arrives, walks on to where that resident stands (up to {@link #MAX_LEGS}
 * walks); stay faces the player
 * through Core's directed look; give, take and trade are one Core exchange with the resident
 * walking to the player ({@code firstApproaches}); a sale from the village's store (API 3.4) first takes its goods out of the
 * chests ({@link VillagerStoreErrands}, {@code fetching_from_store}) and then makes that exchange.
 * A store buyer may wait within the ordinary leash of where they last met, or accompany the seller; the seller's own
 * fetch does not make that waiting player lost. Online/world and all other bounds still apply. Every request ends on
 * its own clock: nothing of it waits on what it owes. What a resident owes a player, or its store, is the ledger's
 * ({@link VillagerObligations}), written in the step of each event and never worked out from this owner's memory: before an
 * exchange in which the player hands goods over, rows pending in, tied to Core's exchange id ({@code ledgerFor}); before a
 * sale, a delivery or a hand-back, the rows going out; at each exchange's end Core's answer settles them; at a request's end
 * only what that end forfeits is closed ({@link VillagerObligations#ended}: a hire's served pay, the pay of a hire or the
 * price of a planting the player ended). What stays owed goes back by the desk, when the resident is free and fed. At a
 * park or a stop ({@link #stopAll}) an exchange under way is settled by its end read now or by Core's cancel; one Core still
 * commits keeps its rows pending, persisted, for the settler to judge by Core's answer later. A hire whose pay moved only
 * as it ended served no time, and the whole pay is owed back whoever ended it (Minds, as director, 2026-11-15).
 * Every request ends when its resident starves with no food carried or reaches the hunger edge ({@code hungry}), read from
 * the meal checks and the food bar, except that a hand-back of what it owes a player ends only at the edge, since what it
 * owes may be the only food it carries; an order to a crafter (API 3.5) goes through {@link VillagerCraftErrands}' stages, making the two
 * exchanges they ask for (the player's materials, then the delivery), and one that has
 * begun to use the player's materials is not ended by the day's end or a call to duty; a hire (API 3.6) takes its pay
 * and what a porter carries in one exchange, then follows the player as a follow does or guards it as a defence does,
 * ends at the hunger edge or out of its bounds as {@link VillagerHireRule} says, served to its time
 * {@code COMPLETED hire_served} (a guard by role past its day's end), its time kept on its pay's rows by the wall clock
 * ({@link VillagerObligations#hireStarted}, {@link VillagerObligations#hireSeen}); a planting (API 3.7) and a placing (API 3.9) for the player
 * go through their owners' stages as a craft order does through its own ({@link VillagerStagedErrands}); fight is Core's
 * directed fight
 * ({@code control().engage}) and ends when Core's fight does ({@code target_defeated} when the
 * target is dead or gone, else {@code fight_ended}); defend follows the player and, every
 * {@link #DEFEND_SCAN_TICKS}, sends the resident at the hostile mob it sees nearest the player
 * within {@link #DEFEND_RADIUS_BLOCKS}, since Core's actor defence defends actors only. Work is
 * started only outside Core's reflex episodes, which suspend it and always win; a navigation
 * refused {@code CONFLICT} (a preempted route still coasting) is tried again for up to
 * {@link #BUSY_LIMIT_TICKS} while the request reads {@code waiting_busy} ({@code resident_busy}
 * after, with Core's last refusal code logged), as is an exchange Core refuses so or ends for its pause
 * for server pressure, that while counted from the first such end; a follow
 * or defence whose Core follow ends is started again until it has ended {@link #MAX_LEGS} times; and
 * any other Core refusal or failure ends the request {@code FAILED} with Core's code. Where a walk goes, and the watch
 * over a go-to, lead or come-here walk Core sends no end for (a stall read from Core's own status, counted as arrived
 * when it came within reach of its goal, else {@code navigation_stalled}), are {@link VillagerRequestWalks}' (live
 * 2026-11-09/10 on the test server: a go-to home came within 3 blocks of its goal beside the bed, then Core walked it round the
 * house and its roof until it expired; Core has queued the routing defect).</p>
 *
 * <p>Ending a request cancels its navigation and exchange, ends its directed fight, and releases
 * its look. An exchange Core is already settling cannot be cancelled ({@code exchange_committing}):
 * the request stays {@code RUNNING} with that code and ends with the exchange's own result, or with
 * the asked end if the exchange is rejected. The host withholds every other owner from a requested
 * resident, so this is the only Villagers owner submitting work for it. Server-thread only.</p>
 *
 * <p>Size: this file is past the 800-line review point (about 1,130 lines with the hire and three staged kinds, 2026-11-15), and
 * the decision is to retain the request lifecycle here: the bounds, the per-kind dispatch, the one exchange step every
 * item request uses, and the one {@code finish} that every end goes through (cancels, the exchange still committing, a
 * put-back) belong together. Work that changes on its own is out: the walks' routes and stall watch
 * ({@link VillagerRequestWalks}), the lead's pacing ({@link VillagerLeadPace}), the store sale's chest work
 * ({@link VillagerStoreErrands}), the staged kinds' stages behind one interface ({@link VillagerStagedErrands}: craft orders,
 * plantings, placings) and the hire's rules ({@link VillagerHireRule}).</p>
 */
public final class VillagerRequestRunner {
    /** How far a player may get from a resident staying with it before the request ends, in blocks. */
    static final double PLAYER_LEASH_BLOCKS = 48.0D;
    /** How close to the player a come-here walk must end, or it walks again. */
    static final double COME_HERE_CLOSE_BLOCKS = 4.0D;
    /** Walks a come-here takes, and restarts a follow or defence gets, at most. */
    static final int MAX_LEGS = 3;
    /** Most times a lead's walk is aimed again at the one it leads to while that one moves. */
    static final int MAX_REAIMS = 8;
    /** How long a navigation or exchange Core refuses as busy is tried again, in ticks. */
    static final long BUSY_LIMIT_TICKS = 600L;
    /** How often a defender looks for mobs near the player, in ticks. */
    static final long DEFEND_SCAN_TICKS = 20L;
    /** How near the player a mob must be for a defender to go for it, in blocks. */
    static final double DEFEND_RADIUS_BLOCKS = 10.0D;
    /** How long an end waits for an exchange Core is settling before it is recorded anyway, in ticks. */
    static final long COMMIT_WAIT_TICKS = 600L;

    private static final Set<VillagerRequestKind> STAYS_WITH_PLAYER = EnumSet.of(
        VillagerRequestKind.FOLLOW, VillagerRequestKind.COME_HERE, VillagerRequestKind.DEFEND,
        VillagerRequestKind.GIVE, VillagerRequestKind.TAKE, VillagerRequestKind.TRADE, VillagerRequestKind.LEAD,
        VillagerRequestKind.SELL_FROM_STORE, VillagerRequestKind.CRAFT_TO_ORDER, VillagerRequestKind.HIRE, VillagerRequestKind.PLANT
    );

    private VillagerPlayerApprovals approvals;
    private final VillagerRequestRegistry registry;
    private final NavigationService navigation;
    private final VillagerNavigationOutcomes outcomes;
    private final TradeService trades;
    private final VillagerWorkOutcomes workOutcomes;
    private final ControlService control;
    private final PerceptionService perception;
    private final VillagerRequestWalks walks;
    private final Function<UUID, Optional<Location>> players;
    private final Predicate<UUID> alive;
    /** Gets a resident on its feet before a walk; true when it stands. */
    private Predicate<ActorId> standsUp = actorId -> true;
    /** The chest work of store sales; absent until the host composes the store, when a store sale fails at once. */
    private VillagerStoreErrands storeErrands;
    /** The stages of craft-to-order requests; absent until the host composes them, when such an order fails at once. */
    private VillagerCraftErrands craftErrands;
    /** The owners of staged requests by kind (craft orders, plantings, placings), as the host composes them. */
    private final Map<VillagerRequestKind, VillagerStagedErrands> stagedOwners = new java.util.EnumMap<>(VillagerRequestKind.class);
    /** The ledger of what residents owe players, written at each exchange, use and end; none until the desk sets it. */
    private VillagerObligations obligations;
    private VillagerCarriedBoatDispatch carriedNavigation;
    /** Whether a resident is at the hunger edge or starving, which ends its hire; nobody, until the host says. */
    private Predicate<ActorId> hungry = actorId -> false;
    /** What a character's body carries, nothing left out, for the ledger's settling by the pockets; nothing until set. */
    private Function<UUID, Optional<Map<ItemKey, Integer>>> bodyOf = identity -> Optional.empty();
    /**
     * Whether a resident starves with no food carried, or is at the edge of starving: every request of it ends, a request
     * being a favour and no food work (Minds, as director, 2026-11-15); nobody, until the desk says.
     */
    private Predicate<ActorId> starving = actorId -> false;
    /** Whether a resident is at the hunger edge, which ends even a hand-back of what it owes; nobody, until the desk says. */
    private Predicate<ActorId> atTheEdge = actorId -> false;
    private final Logger logger;
    private final Map<VillagerRequestId, Execution> executions = new HashMap<>();

    /**
     * Creates the runner.
     *
     * @param registry live requests
     * @param navigation Core navigation, for walks and follows
     * @param outcomes navigation ends from Core events
     * @param trades Core exchange, for item requests
     * @param workOutcomes exchange ends from Core events
     * @param control Core control, for looks and directed fights
     * @param perception Core perception, for a defender's scene
     * @param places go-to place resolution
     * @param players an online player's location by UUID
     * @param alive whether an entity is still alive and loaded
     * @param logger where each request's end is logged
     */
    public VillagerRequestRunner(
        final VillagerRequestRegistry registry,
        final NavigationService navigation,
        final VillagerNavigationOutcomes outcomes,
        final TradeService trades,
        final VillagerWorkOutcomes workOutcomes,
        final ControlService control,
        final PerceptionService perception,
        final VillagerRequestPlaces places,
        final Function<UUID, Optional<Location>> players,
        final Predicate<UUID> alive,
        final Logger logger
    ) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.trades = Objects.requireNonNull(trades, "trades");
        this.workOutcomes = Objects.requireNonNull(workOutcomes, "workOutcomes");
        this.control = Objects.requireNonNull(control, "control");
        this.perception = Objects.requireNonNull(perception, "perception");
        this.players = Objects.requireNonNull(players, "players");
        this.alive = Objects.requireNonNull(alive, "alive");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.walks = new VillagerRequestWalks(navigation, Objects.requireNonNull(places, "places"), logger);
    }

    void approvals(VillagerPlayerApprovals approvals){this.approvals=Objects.requireNonNull(approvals);}

    /** Composition-owned optional material producer; ordinary unkeyed requests remain unchanged. */
    void carriedNavigation(VillagerCarriedBoatDispatch dispatch){this.carriedNavigation=Objects.requireNonNull(dispatch);}

    /**
     * Settles the ledger, ends requests past their bounds and advances the rest.
     *
     * @param currentTick server tick
     * @param capture the residents now
     * @param alarmed villages whose alarm is up
     * @param reflexing residents in a Core reflex episode
     */
    public void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing
    ) {
        this.executions.keySet().removeIf(id -> this.registry.live(id).isEmpty());
        if (this.obligations != null) {
            // The ledger's settler runs every pass: each pending row judged only by Core's answer for its exchange.
            this.obligations.settle(this::settledByCore, this.bodyOf);
        }
        if (!capture.complete()) {
            return;
        }
        for (VillagerRequestRegistry.Entry entry : this.registry.liveEntries()) {
            final Execution execution = this.executions.computeIfAbsent(entry.status().requestId(), id -> new Execution());
            if (execution.pendingState != null) {
                this.settleCommitting(entry, execution, currentTick);
                continue;
            }
            final VillagerResidentView view = capture.byActor(entry.request().actorId()).orElse(null);
            final Optional<Ending> bound = this.bound(entry, view, alarmed, currentTick);
            if (bound.isPresent()) {
                this.finish(entry, execution, bound.orElseThrow().state(), bound.orElseThrow().code(), currentTick);
                continue;
            }
            this.advance(entry, execution, view, capture, reflexing, currentTick);
        }
    }

    /**
     * Ends a live request now and stops its Core work.
     *
     * @param requestId the request
     * @param state terminal state to record
     * @param code why it ends
     * @param currentTick server tick
     * @return the status after the call: terminal, or {@code RUNNING exchange_committing} while
     *     Core settles its exchange; empty for an unknown request
     */
    public Optional<VillagerRequestStatus> stop(
        final VillagerRequestId requestId,
        final VillagerRequestState state,
        final String code,
        final long currentTick
    ) {
        final VillagerRequestRegistry.Entry entry = this.registry.live(requestId).orElse(null);
        if (entry == null) {
            return this.registry.status(requestId);
        }
        final Execution execution = this.executions.computeIfAbsent(requestId, id -> new Execution());
        if (execution.pendingState != null) {
            return Optional.of(entry.status());
        }
        return Optional.of(this.finish(entry, execution, state, code, currentTick));
    }

    /**
     * Reports whether a live request's exchange is being settled and cannot be stopped.
     *
     * @param requestId the request
     * @return true while its end waits for the exchange
     */
    public boolean committing(final VillagerRequestId requestId) {
        final Execution execution = this.executions.get(requestId);
        return execution != null && execution.pendingState != null;
    }

    /**
     * Ends every live request for a park or shutdown, {@code FAILED villagers_paused}, or with the end it had already met.
     * An exchange under way is settled in the ledger by its end, read now or by Core's cancel; one Core still commits keeps
     * its ledger rows pending, persisted, for the settler to judge by Core's answer after the park or at the next start.
     * Nothing is worked out here of what is owed: the ledger already holds it.
     *
     * @param currentTick server tick
     * @param serverStops whether the server stops, rather than Villagers parking
     */
    public void stopAll(final long currentTick, final boolean serverStops) {
        for (VillagerRequestRegistry.Entry entry : this.registry.liveEntries()) {
            final VillagerRequestId requestId = entry.status().requestId();
            final Execution execution = this.executions.computeIfAbsent(requestId, id -> new Execution());
            if (execution.exchange != null) {
                Optional<Ending> end = this.exchangeEnd(execution.exchange);
                if(end.isEmpty()&&execution.pendingState==null) {
                    final var cancel=this.trades.cancel(VillagerOwnership.PLUGIN_KEY,execution.exchange);
                    if(cancel.outcome()!=ApiOutcome.CONFLICT&&(this.registry.authority(requestId).isEmpty()||cancel.succeeded())) {
                        end=Optional.of(new Ending(VillagerRequestState.FAILED,"exchange_cancelled"));
                    }
                }
                end.ifPresent(found -> this.ledgerSettled(execution.exchange, found.state() == VillagerRequestState.COMPLETED));
                if (end.isPresent() && end.orElseThrow().state() == VillagerRequestState.COMPLETED && execution.craftExchange != null
                    && !execution.craftExchange.last()) {
                    this.stagedOwners.get(entry.request().action().kind()).exchanged(requestId);
                }
                this.workOutcomes.forget(execution.exchange.value());
                execution.exchange = null;
            }
            final VillagerRequestState state = execution.pendingState == null ? VillagerRequestState.FAILED : execution.pendingState;
            final String code = execution.pendingState == null ? "villagers_paused" : execution.pendingCode;
            execution.pendingState = null;
            this.finish(entry, execution, state, code, currentTick);
            this.registry.live(requestId).ifPresent(live -> this.registry.end(requestId, VillagerRequestState.FAILED, "villagers_paused", currentTick));
        }
        this.executions.clear();
    }

    /**
     * What Core says of an exchange, for the ledger's settler (Core API 3.7, core-opus, 2026-11-15): moved when its status
     * or its ledger has it completed; not moved when rejected, or when neither its status nor its ledger knows it (an
     * intent Core removed at a stop); for review when Core cannot say; unknown while Core still works on it.
     */
    private VillagerObligations.Settled settledByCore(final ExchangeRequestId exchange) {
        final ApiResult<ai.epic.core.api.trade.ExchangeStatus> status = this.trades.status(exchange);
        if (status.value().isEmpty()) {
            if (status.outcome() != ApiOutcome.NOT_FOUND) {
                return VillagerObligations.Settled.UNKNOWN;
            }
            final ApiResult<ai.epic.core.api.trade.CompletedTradeRecord> ledger = this.trades.completed(exchange);
            return ledger.value().isPresent() ? VillagerObligations.Settled.MOVED
                : ledger.outcome() == ApiOutcome.NOT_FOUND ? VillagerObligations.Settled.NOT_MOVED
                : VillagerObligations.Settled.UNKNOWN;
        }
        return switch (status.value().orElseThrow().state()) {
            case COMPLETED -> VillagerObligations.Settled.MOVED;
            case REJECTED -> VillagerObligations.Settled.NOT_MOVED;
            case REVIEW_REQUIRED -> VillagerObligations.Settled.REVIEW;
            default -> VillagerObligations.Settled.UNKNOWN;
        };
    }

    /**
     * @param obligations the ledger of what residents owe players, written in the step of each exchange and end
     * @param bodyOf what a character's body carries now, nothing left out, for the ledger's settling by the pockets
     */
    void obligations(final VillagerObligations obligations, final Function<UUID, Optional<Map<ItemKey, Integer>>> bodyOf) {
        this.obligations = Objects.requireNonNull(obligations, "obligations");
        this.bodyOf = Objects.requireNonNull(bodyOf, "bodyOf");
    }

    /** Writes what an exchange does to the ledger before it is submitted; nothing for a trade the ledger has no part in. */
    @FunctionalInterface
    private interface LedgerWrite {
        void before(ExchangeRequestId exchange) throws java.io.IOException;
    }

    /** The ledger rows an exchange of this request writes before it is submitted. */
    private LedgerWrite ledgerFor(final VillagerRequestRegistry.Entry entry, final Execution execution) {
        if (this.obligations == null) {
            return exchange -> { };
        }
        final VillagerResidentRequest request = entry.request();
        final VillagerRequestId requestId = entry.status().requestId();
        return switch (request.action()) {
            case VillagerRequestAction.Hire hire -> exchange -> {
                final java.util.List<VillagerObligations.Line> lines = new java.util.ArrayList<>();
                hire.carry().forEach(line -> lines.add(new VillagerObligations.Line(line.item(), line.amount(), VillagerObligationStore.Purpose.LOAD)));
                hire.playerGives().forEach(line -> lines.add(new VillagerObligations.Line(line.item(), line.amount(), VillagerObligationStore.Purpose.PAY)));
                this.obligations.receiving(exchange, requestId, request.identityId(), request.playerId(), lines);
            };
            case VillagerRequestAction.SellFromStore sale -> exchange -> this.obligations.sending(exchange, requestId,
                Set.of(VillagerObligationStore.Purpose.STORE));
            case VillagerRequestAction.Give give -> exchange -> this.obligations.givingOut(
                request.identityId(), request.playerId(), give.items(), exchange);
            default -> {
                final VillagerStagedErrands.Next next = execution.craftExchange;
                if (next == null || next.exchange().isEmpty()) {
                    yield exchange -> { };
                }
                if (next.last()) {
                    yield exchange -> this.obligations.sending(exchange, requestId, Set.of(VillagerObligationStore.Purpose.MATERIAL,
                        VillagerObligationStore.Purpose.INTERMEDIATE, VillagerObligationStore.Purpose.STORE));
                }
                final java.util.List<VillagerObligations.Line> lines = next.exchange().orElseThrow().get(1).stream()
                    .map(line -> new VillagerObligations.Line(line.item(), line.amount(), purpose(request.action(), line.item()))).toList();
                yield exchange -> this.obligations.receiving(exchange, requestId, request.identityId(), request.playerId(), lines);
            }
        };
    }

    /** What a player's line in a staged request's exchange is to the ledger. */
    private static VillagerObligationStore.Purpose purpose(final VillagerRequestAction action, final ItemKey item) {
        return switch (action) {
            case VillagerRequestAction.Plant plant -> plant.item().equals(item) ? VillagerObligationStore.Purpose.SEED
                : VillagerObligationStore.Purpose.PRICE;
            case VillagerRequestAction.Place place -> VillagerObligationStore.Purpose.BLOCKS;
            default -> VillagerObligationStore.Purpose.MATERIAL;
        };
    }

    /** Settles an exchange's ledger rows by the end Core gave it here: moved when it completed, not moved otherwise. */
    private void ledgerSettled(final ExchangeRequestId exchange, final boolean moved) {
        if(this.approvals!=null){this.approvals.settled(exchange);}
        if (this.obligations != null) {
            this.obligations.settled(exchange, moved ? VillagerObligations.Settled.MOVED : VillagerObligations.Settled.NOT_MOVED, this.bodyOf);
        }
    }

    private Optional<Ending> bound(
        final VillagerRequestRegistry.Entry entry,
        final VillagerResidentView view,
        final Set<String> alarmed,
        final long currentTick
    ) {
        final VillagerResidentRequest request = entry.request();
        final Execution execution = this.executions.get(entry.status().requestId());
        final boolean hired = execution != null && execution.hiredSince >= 0L;
        if (currentTick >= entry.status().expiresTick()) {
            return Optional.of(hired ? new Ending(VillagerRequestState.COMPLETED, VillagerHireRule.HIRE_SERVED)
                : new Ending(VillagerRequestState.EXPIRED, "expired"));
        }
        final String failure;
        if (view == null) {
            failure = "resident_not_observed";
        } else if (!view.resident().identityId().equals(request.identityId())) {
            failure = "character_replaced";
        } else if (view.phase() == VillagerDailyPhase.SLEEPING && !this.committedOrder(entry)
            && !(hired && VillagerHireRule.guardByRole(view))) {
            failure = "day_over";
        } else if (view.onDuty() && !this.committedOrder(entry)
            // A guard hired to guard is at its work on its watch too.
            && !(request.action() instanceof VillagerRequestAction.Hire hire && hire.work() == VillagerHireWork.GUARD
                && VillagerHireRule.guardByRole(view))) {
            failure = "called_to_duty";
        } else if (alarmed.contains(view.villageKey())) {
            failure = "village_alarmed";
        } else if (this.atTheEdge.test(request.actorId())
            ? !(feeds(request.action()) && this.playerWithin(request.playerId(), view, FEED_REACH_BLOCKS).isPresent())
            : this.starving.test(request.actorId()) && !this.handingBack(entry) && !feeds(request.action())) {
            // A request is a favour, not food work: every kind ends when its resident starves with no food carried, and at the
            // edge (one at the edge does no work at all; Minds, as director, 2026-11-15), so a meal break never
            // meets a live request. One that carries food eats and goes on. A hand-back of what it owes a player goes on while
            // it starves short of the edge: what it owes may be the only food it carries (villagers-review on fbe5197, 6). A
            // request that feeds it (it takes food, or trades for food what is not food) goes on while it starves, and at the
            // edge only with its player within FEED_REACH_BLOCKS, so that it walks nowhere (Minds, as director, 2026-11-15).
            failure = VillagerHireRule.HUNGRY;
        } else if (STAYS_WITH_PLAYER.contains(request.action().kind())
            && !(request.action() instanceof VillagerRequestAction.SellFromStore
                ? execution != null && execution.storeCustomer.present(view.position(),this.players.apply(request.playerId()),PLAYER_LEASH_BLOCKS)
                : this.playerWithin(request.playerId(), view, PLAYER_LEASH_BLOCKS).isPresent())) {
            failure = "player_lost";
        } else {
            return Optional.empty();
        }
        return Optional.of(new Ending(VillagerRequestState.FAILED, failure));
    }

    /**
     * Whether a craft-to-order is using the player's materials, so that the village's own reasons (the day's end, a call
     * to duty) no longer end it; an alarm, the player leaving, its bound and the crafter's own failure still do.
     */
    private boolean committedOrder(final VillagerRequestRegistry.Entry entry) {
        return this.craftErrands != null && entry.request().action() instanceof VillagerRequestAction.CraftToOrder
            && this.craftErrands.committed(entry.status().requestId());
    }

    private void advance(
        final VillagerRequestRegistry.Entry entry,
        final Execution execution,
        final VillagerResidentView view,
        final VillagerResidentCapture capture,
        final Set<ActorId> reflexing,
        final long currentTick
    ) {
        final VillagerResidentRequest request = entry.request();
        switch (request.action()) {
            case VillagerRequestAction.Follow follow -> this.walk(entry, execution, view, capture, reflexing, currentTick);
            case VillagerRequestAction.ComeHere comeHere -> this.walk(entry, execution, view, capture, reflexing, currentTick);
            case VillagerRequestAction.GoTo goTo -> this.walk(entry, execution, view, capture, reflexing, currentTick);
            case VillagerRequestAction.Lead lead -> this.walk(entry, execution, view, capture, reflexing, currentTick);
            case VillagerRequestAction.Defend defend -> this.defend(entry, execution, view, capture, reflexing, currentTick);
            case VillagerRequestAction.Stay stay -> this.stay(entry, execution, reflexing);
            case VillagerRequestAction.Fight fight -> this.fight(entry, execution, fight.targetEntityId(), reflexing, currentTick);
            case VillagerRequestAction.Give give -> this.exchange(entry, execution, reflexing, currentTick);
            case VillagerRequestAction.Take take -> this.exchange(entry, execution, reflexing, currentTick);
            case VillagerRequestAction.Trade trade -> this.exchange(entry, execution, reflexing, currentTick);
            case VillagerRequestAction.SellFromStore sale -> this.sellFromStore(entry, execution, view, capture, sale, reflexing, currentTick);
            case VillagerRequestAction.CraftToOrder order -> this.staged(entry, execution, view, capture, reflexing, currentTick);
            case VillagerRequestAction.Hire hire -> this.hire(entry, execution, view, capture, hire, reflexing, currentTick);
            case VillagerRequestAction.Plant plant -> this.staged(entry, execution, view, capture, reflexing, currentTick);
            case VillagerRequestAction.Place place -> this.staged(entry, execution, view, capture, reflexing, currentTick);
        }
    }





    /** @param starving whether a resident starves with no food carried or is at the edge, from the meal checks and its food bar */
    void starving(final Predicate<ActorId> starving) {
        this.starving = Objects.requireNonNull(starving, "starving");
    }

    /** @param atTheEdge whether a resident is at the hunger edge, by the meal checks or its food bar */
    void atTheEdge(final Predicate<ActorId> atTheEdge) {
        this.atTheEdge = Objects.requireNonNull(atTheEdge, "atTheEdge");
    }

    /** Requests accepted as feeding a hungry resident, whose exchange Core is told not to count in its economy. */
    private final java.util.Set<VillagerRequestId> notCounted = new java.util.HashSet<>();

    /**
     * Marks an accepted request as feeding a hungry resident: its exchange is submitted to Core as not counted, since its
     * terms were judged with the starving premium, a need's, which never moves a value (Core API 3.10).
     *
     * @param requestId the request, as accepted
     */
    void notCounted(final VillagerRequestId requestId) {
        this.notCounted.add(requestId);
    }

    /** How near its player a resident at the hunger edge must stand for a request that feeds it to go on, in blocks. */
    static final double FEED_REACH_BLOCKS = 4.0D;

    /**
     * @param action a request's action
     * @return whether it feeds its resident: it only takes food, or trades for food what is not food (Minds, as director,
     *     2026-11-15, under the maintainer's "A starving villager should value food over emeralds or other items in a trade or deal")
     */
    static boolean feeds(final VillagerRequestAction action) {
        return switch (action) {
            case VillagerRequestAction.Take take -> !take.items().isEmpty()
                && take.items().stream().allMatch(line -> ai.epic.villagers.role.VillagerNeedsPolicy.FOODS.contains(line.item()));
            case VillagerRequestAction.Trade trade -> trade.playerGives().stream()
                .anyMatch(line -> ai.epic.villagers.role.VillagerNeedsPolicy.FOODS.contains(line.item()))
                && trade.residentGives().stream().noneMatch(line -> ai.epic.villagers.role.VillagerNeedsPolicy.FOODS.contains(line.item()));
            default -> false;
        };
    }

    /** @return whether a request is Villagers' own hand-back of what its resident owes a player */
    private boolean handingBack(final VillagerRequestRegistry.Entry entry) {
        return this.obligations != null && this.obligations.handBack(entry.status().requestId());
    }

    /** @param hungry whether a resident is at the hunger edge or starving, from the host's upkeep */
    void hungry(final Predicate<ActorId> hungry) {
        this.hungry = Objects.requireNonNull(hungry, "hungry");
    }

    /** @return what a walking request reads while it walks */
    private static String doing(final VillagerRequestAction action) {
        return switch (action) {
            case VillagerRequestAction.Follow follow -> "following";
            case VillagerRequestAction.Defend defend -> "defending";
            case VillagerRequestAction.Hire hire -> hire.work() == ai.epic.villagers.api.VillagerHireWork.GUARD ? "guarding" : "following";
            default -> "walking";
        };
    }

    /**
     * A hire ({@link VillagerHireRule}): one exchange takes the pay and what a porter carries, under the consent checked
     * when it was accepted; then the resident follows the player, guarding as a defence does, until its time, the
     * hunger edge, or its bounds end it.
     */
    private void hire(
        final VillagerRequestRegistry.Entry entry,
        final Execution execution,
        final VillagerResidentView view,
        final VillagerResidentCapture capture,
        final VillagerRequestAction.Hire hire,
        final Set<ActorId> reflexing,
        final long currentTick
    ) {
        if (execution.hiredSince < 0L) {
            this.exchangeStep(entry, execution, reflexing, currentTick, java.util.List.of(),
                    VillagerHireRule.merged(hire.carry(), hire.playerGives()), "taking_pay")
                .ifPresent(end -> {
                    if (end.state() == VillagerRequestState.COMPLETED) {
                        execution.hiredSince = currentTick;
                        this.ledger(entry, execution, () -> this.obligations.hireStarted(entry.status().requestId(),
                            Math.max(0L, entry.status().expiresTick() - currentTick) * 50L), currentTick);
                    } else {
                        this.finish(entry, execution, end.state(), end.code(), currentTick);
                    }
                });
            return;
        }
        this.ledger(entry, execution, () -> this.obligations.hireSeen(entry.status().requestId()), currentTick);
        final Optional<String> out = this.hungry.test(entry.request().actorId()) ? Optional.of(VillagerHireRule.HUNGRY)
            : VillagerHireRule.outOfBounds(view);
        if (out.isPresent()) {
            this.finish(entry, execution, VillagerRequestState.FAILED, out.orElseThrow(), currentTick);
        } else if (hire.work() == ai.epic.villagers.api.VillagerHireWork.GUARD) {
            this.defend(entry, execution, view, capture, reflexing, currentTick);
        } else {
            this.walk(entry, execution, view, capture, reflexing, currentTick);
        }
    }

    /** @param craftErrands the stages of craft-to-order requests, from the host once it composes them */
    void craftErrands(final VillagerCraftErrands craftErrands) {
        this.craftErrands = Objects.requireNonNull(craftErrands, "craftErrands");
        this.stagedOwners.put(VillagerRequestKind.CRAFT_TO_ORDER, craftErrands);
    }

    /** @param plantErrands the stages of plantings for players, from the host once it composes them */
    void plantErrands(final VillagerPlantErrands plantErrands) {
        this.stagedOwners.put(VillagerRequestKind.PLANT, Objects.requireNonNull(plantErrands, "plantErrands"));
    }

    /** @param placeErrands the stages of placings for players, from the host once it composes them */
    void placeErrands(final VillagerPlaceErrands placeErrands) {
        this.stagedOwners.put(VillagerRequestKind.PLACE, Objects.requireNonNull(placeErrands, "placeErrands"));
    }

    /**
     * Runs a staged request (a craft order, a planting or a placing): asks its owner what is next, makes the exchange it
     * asks for (under the consent checked when it was accepted) and tells it when one completed, and ends it when the owner
     * fails it, or when a last step completes (with or without an exchange). One whose owner the host has not composed
     * fails {@code <kind>_unavailable}.
     */
    private void staged(
        final VillagerRequestRegistry.Entry entry,
        final Execution execution,
        final VillagerResidentView view,
        final VillagerResidentCapture capture,
        final Set<ActorId> reflexing,
        final long currentTick
    ) {
        final VillagerStagedErrands owner = this.stagedOwners.get(entry.request().action().kind());
        if (owner == null) {
            this.finish(entry, execution, VillagerRequestState.FAILED, unavailable(entry.request().action().kind()), currentTick);
            return;
        }
        if(owner instanceof VillagerCraftErrands crafting) { crafting.request(entry.status().requestId(),entry.request()); }
        final VillagerStagedErrands.Next next = execution.exchange != null ? execution.craftExchange
            : owner.advance(entry.status().requestId(), view, capture, entry.request().action(), currentTick);
        if (next.failed()) {
            this.finish(entry, execution, VillagerRequestState.FAILED, next.code(), currentTick);
            return;
        }
        if (next.exchange().isEmpty()) {
            if (next.last()) {
                this.finish(entry, execution, VillagerRequestState.COMPLETED, next.code(), currentTick);
            } else {
                this.progress(entry, next.code());
            }
            return;
        }
        execution.craftExchange = next;
        this.exchangeStep(entry, execution, reflexing, currentTick, next.exchange().orElseThrow().get(0),
                next.exchange().orElseThrow().get(1), next.code())
            .ifPresent(end -> {
                execution.craftExchange = null;
                if (end.state() == VillagerRequestState.COMPLETED && !next.last()) {
                    owner.exchanged(entry.status().requestId());
                    this.staged(entry, execution, view, capture, reflexing, currentTick);
                } else {
                    this.finish(entry, execution, end.state(), end.code(), currentTick);
                }
            });
    }

    /** @return the failure code of a staged kind whose owner is not composed: {@code craft_unavailable} and the like */
    private static String unavailable(final VillagerRequestKind kind) {
        return switch (kind) {
            case CRAFT_TO_ORDER -> "craft_unavailable";
            case PLANT -> "plant_unavailable";
            default -> "place_unavailable";
        };
    }

    /** @param storeErrands the chest work of store sales, from the host once it composes the village's store */
    void storeErrands(final VillagerStoreErrands storeErrands) {
        this.storeErrands = Objects.requireNonNull(storeErrands, "storeErrands");
    }

    /**
     * A store sale: the goods are fetched from the village's chests first, under the consent checked when it was
     * accepted (the walk to the chests may outlast the consent's minute), then exchanged with the player as a trade is.
     */
    private void sellFromStore(
        final VillagerRequestRegistry.Entry entry,
        final Execution execution,
        final VillagerResidentView view,
        final VillagerResidentCapture capture,
        final VillagerRequestAction.SellFromStore sale,
        final Set<ActorId> reflexing,
        final long currentTick
    ) {
        if (execution.fetched) {
            this.exchange(entry, execution, reflexing, currentTick);
            return;
        }
        if (this.storeErrands == null) {
            this.finish(entry, execution, VillagerRequestState.FAILED, "store_unavailable", currentTick);
            return;
        }
        if (reflexing.contains(entry.request().actorId())) {
            this.progress(entry, "waiting_for_reflex");
            return;
        }
        final VillagerStoreErrands.Progress progress = this.storeErrands.fetch(entry.status().requestId(), view, capture, sale.storeGives(), currentTick);
        switch (progress.step()) {
            case WORKING -> this.progress(entry, progress.code());
            case DONE -> {
                execution.fetched = true;
                this.exchange(entry, execution, reflexing, currentTick);
            }
            case FAILED -> this.finish(entry, execution, VillagerRequestState.FAILED, progress.code(), currentTick);
        }
    }


    /** @param standsUp wakes a resident lying in a bed and says whether it stands, asked before each walk is submitted */
    void standUpFirst(final Predicate<ActorId> standsUp) {
        this.standsUp = Objects.requireNonNull(standsUp, "standsUp");
    }

    private void walk(
        final VillagerRequestRegistry.Entry entry,
        final Execution execution,
        final VillagerResidentView view,
        final VillagerResidentCapture capture,
        final Set<ActorId> reflexing,
        final long currentTick
    ) {
        final VillagerResidentRequest request = entry.request();
        final VillagerRequestKind kind = request.action().kind();
        final String doing = doing(request.action());
        if (kind == VillagerRequestKind.LEAD && !this.paced(entry, execution, view, currentTick)) {
            return;
        }
        if (execution.navigation == null) {
            if (reflexing.contains(request.actorId())) {
                this.progress(entry, "waiting_for_reflex");
                return;
            }
            if (!this.standsUp.test(request.actorId())) {
                // Lying in a bed: Core plans a walk from the top of it, so it is woken first.
                this.progress(entry, "getting_up");
                return;
            }
            final Optional<NavigationRequest> route = this.walks.route(request, view, capture,
                this.playerWithin(request.playerId(), view, PLAYER_LEASH_BLOCKS));
            if (route.isEmpty()) {
                this.finish(entry, execution, VillagerRequestState.FAILED,
                    VillagerRequestWalks.TO_A_PLACE.contains(kind) ? "place_unknown" : "player_lost", currentTick);
                return;
            }
            final ApiResult<NavigationRequestId> submitted = kind==VillagerRequestKind.GO_TO&&this.carriedNavigation!=null
                ?this.carriedNavigation.submit(entry.status().requestId(),view,route.orElseThrow(),entry.status().expiresTick()-currentTick)
                :this.navigation.submit(route.orElseThrow());
            if (submitted.value().isPresent()) {
                execution.navigation = submitted.value().orElseThrow();
                execution.watch.start(route.orElseThrow().target(), currentTick);
                execution.busySince = -1L;
                this.outcomes.watch(execution.navigation);
                this.progress(entry, doing);
            } else {
                this.refused(entry, execution, submitted, currentTick);
            }
            return;
        }
        final Optional<VillagerNavigationOutcomes.Outcome> ended = this.outcomes.outcome(execution.navigation);
        if (ended.isEmpty() && kind == VillagerRequestKind.LEAD && execution.reaims < MAX_REAIMS
            && this.walks.drifted(request, view, capture, execution.watch.goal)) {
            // The one it leads to has moved more than a few blocks: the walk is aimed at its stance again.
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, request.actorId(), execution.navigation);
            this.outcomes.forget(execution.navigation);
            execution.navigation = null;
            execution.watch.goal = null;
            execution.reaims++;
            this.logger.info("Request " + entry.status().requestId() + " lead: the one it leads to has moved; the walk is aimed at it again.");
            return;
        }
        final VillagerNavigationOutcomes.Outcome outcome = ended.orElseGet(() -> this.walks.stalled(entry, execution.navigation, execution.watch, view, currentTick));
        if (outcome == null) {
            return;
        }
        if (ended.isPresent() && outcome.state() == ai.epic.core.api.navigation.NavigationState.FAILED) {
            this.walks.coreFailed(entry, execution.navigation, execution.watch, view, outcome, currentTick);
        }
        this.outcomes.forget(execution.navigation);
        final ai.epic.core.api.WorldPosition reached = execution.watch.goal;
        execution.navigation = null;
        execution.watch.goal = null;
        execution.legs++;
        switch (kind) {
            case FOLLOW, DEFEND, HIRE -> {
                if (execution.legs >= MAX_LEGS) {
                    this.finish(entry, execution, VillagerRequestState.FAILED, code(outcome.code()), currentTick);
                }
            }
            case COME_HERE -> {
                if (!outcome.arrived()) {
                    this.finish(entry, execution, VillagerRequestState.FAILED, code(outcome.code()), currentTick);
                } else if (execution.legs >= MAX_LEGS
                    || this.playerWithin(request.playerId(), view, COME_HERE_CLOSE_BLOCKS).isPresent()) {
                    this.finish(entry, execution, VillagerRequestState.COMPLETED, "arrived", currentTick);
                }
            }
            case LEAD -> {
                if (outcome.arrived() && execution.legs < MAX_LEGS && this.walks.movedOn(request, view, capture, reached)) {
                    // A resident led to has walked on meanwhile: the lead goes on to where it stands now.
                    this.logger.info("Request " + entry.status().requestId() + " lead: the one it leads to has moved on; it walks on to it.");
                    return;
                }
                this.finish(entry, execution, outcome.arrived() ? VillagerRequestState.COMPLETED : VillagerRequestState.FAILED,
                    outcome.arrived() ? "arrived" : code(outcome.code()), currentTick);
            }
            default -> this.finish(entry, execution,
                outcome.arrived() ? VillagerRequestState.COMPLETED : VillagerRequestState.FAILED,
                outcome.arrived() ? "arrived" : code(outcome.code()), currentTick);
        }
    }

    /**
     * Keeps a leading resident with its player ({@link VillagerLeadPace}): stops its walk while the player falls behind,
     * waits, walks on once the player has caught up, and ends the lead {@code player_left_behind} after one stop has
     * waited too long. A player beyond the leash is the bound's to end.
     *
     * @return whether the walk may go on this pass
     */
    private boolean paced(
        final VillagerRequestRegistry.Entry entry, final Execution execution, final VillagerResidentView view, final long currentTick
    ) {
        final Optional<Location> player = this.playerWithin(entry.request().playerId(), view, PLAYER_LEASH_BLOCKS);
        if (player.isEmpty()) {
            return false;
        }
        final boolean stopped = execution.behindSince >= 0L;
        switch (VillagerLeadPace.step(!stopped, player.orElseThrow().distance(view.position()), execution.behindSince, currentTick)) {
            case WALK -> {
                if (stopped) {
                    this.logger.info("Request " + entry.status().requestId() + " lead: the player has caught up; it walks on.");
                }
                execution.behindSince = -1L;
                return true;
            }
            case STOP -> {
                if (execution.navigation != null) {
                    this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, entry.request().actorId(), execution.navigation);
                    this.outcomes.forget(execution.navigation);
                    execution.navigation = null;
                    execution.watch.goal = null;
                }
                execution.behindSince = currentTick;
                this.progress(entry, "waiting_for_player");
                this.logger.info(String.format(Locale.ROOT, "Request %s lead: the player is %.1f blocks behind; it stops and waits.",
                    entry.status().requestId(), player.orElseThrow().distance(view.position())));
                return false;
            }
            case WAIT -> {
                this.progress(entry, "waiting_for_player");
                return false;
            }
            default -> {
                this.finish(entry, execution, VillagerRequestState.FAILED, "player_left_behind", currentTick);
                return false;
            }
        }
    }

    private void defend(
        final VillagerRequestRegistry.Entry entry,
        final Execution execution,
        final VillagerResidentView view,
        final VillagerResidentCapture capture,
        final Set<ActorId> reflexing,
        final long currentTick
    ) {
        final ActorId actorId = entry.request().actorId();
        if (execution.fightTarget != null) {
            if (currentTick <= execution.engagedTick || this.fighting(actorId, execution.fightTarget)) {
                return;
            }
            execution.fightTarget = null;
            this.progress(entry, doing(entry.request().action()));
        }
        this.walk(entry, execution, view, capture, reflexing, currentTick);
        if (execution.navigation == null || currentTick < execution.nextScanTick || reflexing.contains(actorId)
            || !this.registry.live(entry.status().requestId()).isPresent()) {
            return;
        }
        execution.nextScanTick = currentTick + DEFEND_SCAN_TICKS;
        final Optional<UUID> threat = this.playerWithin(entry.request().playerId(), view, PLAYER_LEASH_BLOCKS)
            .flatMap(player -> this.threatNear(actorId, player));
        if (threat.isPresent() && this.control.engage(VillagerOwnership.PLUGIN_KEY, actorId, threat.orElseThrow()).succeeded()) {
            execution.fightTarget = threat.orElseThrow();
            execution.engagedTick = currentTick;
            this.progress(entry, "fighting");
        }
    }

    private Optional<UUID> threatNear(final ActorId actorId, final Location player) {
        final PerceptionSnapshot scene = this.perception.scene(actorId).value().orElse(null);
        if (scene == null) {
            return Optional.empty();
        }
        final double reach = DEFEND_RADIUS_BLOCKS * DEFEND_RADIUS_BLOCKS;
        return scene.entities().stream()
            .filter(fact -> fact.actorId().isEmpty() && !fact.spectator())
            .filter(fact -> Boolean.parseBoolean(fact.traits().get("living")))
            .filter(fact -> VillagerThreatPolicy.isThreat(fact, false, actorId::equals))
            .filter(fact -> fact.position().worldId().equals(player.getWorld().getUID()))
            .filter(fact -> distanceSquared(fact, player) <= reach)
            .min(Comparator.comparingDouble(fact -> distanceSquared(fact, player)))
            .map(VisibleEntityFact::entityId);
    }

    private void stay(final VillagerRequestRegistry.Entry entry, final Execution execution, final Set<ActorId> reflexing) {
        final VillagerResidentRequest request = entry.request();
        if (reflexing.contains(request.actorId())) {
            // Core's reflex takes the facing; the look is asked again once the episode is over.
            execution.looking = false;
            this.progress(entry, "waiting_for_reflex");
            return;
        }
        if (!execution.looking && this.players.apply(request.playerId()).isPresent()) {
            final ApiResult<ActorId> look = this.control.look(
                LookRequest.atEntity(VillagerOwnership.PLUGIN_KEY, request.actorId(), request.playerId())
            );
            execution.looking = look.succeeded() || look.outcome() == ApiOutcome.ACCEPTED;
        }
        this.progress(entry, "standing");
    }

    private void fight(
        final VillagerRequestRegistry.Entry entry,
        final Execution execution,
        final UUID target,
        final Set<ActorId> reflexing,
        final long currentTick
    ) {
        final ActorId actorId = entry.request().actorId();
        if (execution.fightTarget == null) {
            if (reflexing.contains(actorId)) {
                this.progress(entry, "waiting_for_reflex");
                return;
            }
            final ApiResult<ActorId> engaged = this.control.engage(VillagerOwnership.PLUGIN_KEY, actorId, target);
            if (!engaged.succeeded() && engaged.outcome() != ApiOutcome.ACCEPTED) {
                this.finish(entry, execution, VillagerRequestState.FAILED, code(engaged.code()), currentTick);
                return;
            }
            execution.fightTarget = target;
            execution.engagedTick = currentTick;
            this.progress(entry, "fighting");
            return;
        }
        if (currentTick <= execution.engagedTick || this.fighting(actorId, target)) {
            return;
        }
        execution.fightTarget = null;
        this.finish(entry, execution, VillagerRequestState.COMPLETED,
            this.alive.test(target) ? "fight_ended" : "target_defeated", currentTick);
    }

    /** Whether Core still reports the resident's directed fight on this target. */
    private boolean fighting(final ActorId actorId, final UUID target) {
        return this.control.engagement(VillagerOwnership.PLUGIN_KEY, actorId).value()
            .filter(EngagementSnapshot::directed)
            .map(snapshot -> snapshot.targetEntityId().equals(target))
            .orElse(false);
    }

    private void exchange(
        final VillagerRequestRegistry.Entry entry,
        final Execution execution,
        final Set<ActorId> reflexing,
        final long currentTick
    ) {
        final VillagerResidentRequest request = entry.request();
        this.exchangeStep(entry, execution, reflexing, currentTick, VillagerRequestPolicy.residentGives(request.action()),
                VillagerRequestPolicy.playerGives(request.action()), "exchanging")
            .ifPresent(end -> this.finish(entry, execution, end.state(), end.code(), currentTick));
    }

    /**
     * One Core exchange with the player, the resident walking to it: submitted on the first call, then followed.
     *
     * @return the exchange's end once Core ends it or refuses it for good, {@code FAILED resident_busy} once Core has
     *     kept refusing or pausing it past {@link #BUSY_LIMIT_TICKS}; empty while it runs or waits
     */
    private Optional<Ending> exchangeStep(
        final VillagerRequestRegistry.Entry entry,
        final Execution execution,
        final Set<ActorId> reflexing,
        final long currentTick,
        final java.util.List<ai.epic.core.api.trade.ExchangeLine> residentGives,
        final java.util.List<ai.epic.core.api.trade.ExchangeLine> playerGives,
        final String working
    ) {
        final VillagerResidentRequest request = entry.request();
        if (execution.exchange == null) {
            if (reflexing.contains(request.actorId())) {
                this.progress(entry, "waiting_for_reflex");
                return Optional.empty();
            }
            final var authority=this.registry.authority(entry.status().requestId());
            if(!playerGives.isEmpty()&&(authority.isEmpty()||this.approvals==null||!this.approvals.bound(authority.orElseThrow()))) {
                return Optional.of(new Ending(VillagerRequestState.FAILED,"player_approval_required"));
            }
            final ExchangeRequestId exchangeId = authority.isPresent()
                ?VillagerPlayerItemResults.operationId(authority.orElseThrow().offer(),working):new ExchangeRequestId(UUID.randomUUID());
            if(authority.isPresent()&&(this.approvals==null||!this.approvals.operation(authority.orElseThrow(),exchangeId,working,residentGives,playerGives))) {
                return Optional.of(new Ending(VillagerRequestState.FAILED,"approval_review_required"));
            }
            try {
                // The ledger is written before Core is given the exchange, so no goods move unrecorded.
                this.ledgerFor(entry, execution).before(exchangeId);
            } catch (java.io.IOException failure) {
                this.logger.warning("Request " + entry.status().requestId() + " was not written to the ledger (" + failure.getMessage()
                    + "); its exchange is not submitted.");
                return Optional.of(new Ending(VillagerRequestState.FAILED, "ledger_unavailable"));
            }
            // A hungry resident's trade for food is a need's: what it pays above food's worth moves no value in Core's
            // economy (Core API 3.10; villagers-review on the starving-trade design, 1: a need never moves a value).
            // Decided once, when the request was judged and accepted, so the terms and the mark never disagree (villagers-review
            // on f13c167: a resident that ate in between would have submitted premium terms as counted).
            final ai.epic.core.api.trade.ExchangeEconomy economy = this.notCounted.contains(entry.status().requestId())
                ? ai.epic.core.api.trade.ExchangeEconomy.NOT_COUNTED : ai.epic.core.api.trade.ExchangeEconomy.COUNTED;
            if(authority.isPresent()){execution.exchange=exchangeId;}
            final ApiResult<ExchangeRequestId> submitted;
            try { submitted = this.trades.exchange(new ExchangeRequest(
                exchangeId, VillagerOwnership.PLUGIN_KEY,
                new ExchangeParty(ExchangePartyKind.ACTOR, request.actorId().toString()),
                new ExchangeParty(ExchangePartyKind.PLAYER, request.playerId().toString()),
                residentGives, playerGives, true
            ), economy);
            }catch(RuntimeException unknown) {
                // Exact attempt is durable. Lost reply is never permission to make another exchange.
                if(authority.isPresent()){return Optional.of(new Ending(VillagerRequestState.FAILED,"approval_review_required"));}
                throw unknown;
            }
            if (submitted.value().isPresent()) {
                if(!submitted.value().orElseThrow().equals(exchangeId)) {return Optional.of(new Ending(VillagerRequestState.FAILED,"approval_review_required"));}
                execution.exchange = exchangeId;
                execution.busySince = -1L;
                this.workOutcomes.watch(exchangeId.value());
                this.registry.progress(entry.status().requestId(), working, Optional.of(exchangeId));
                return Optional.empty();
            }
            // Refused: nothing moved, and what the ledger wrote for it is settled so.
            this.ledgerSettled(exchangeId, false);
            if(authority.isPresent()) {
                if(!this.approvals.settled(exchangeId)){return Optional.of(new Ending(VillagerRequestState.FAILED,"approval_review_required"));}
                execution.exchange=null;
                return Optional.of(new Ending(VillagerRequestState.FAILED,code(submitted.code())));
            }
            return this.refusal(entry, execution, submitted, currentTick);
        }
        final Optional<Ending> ended = this.exchangeEnd(execution.exchange);
        if (ended.isEmpty()) {
            return Optional.empty();
        }
        final Ending end = ended.orElseThrow();
        this.workOutcomes.forget(execution.exchange.value());
        this.ledgerSettled(execution.exchange, end.state() == VillagerRequestState.COMPLETED);
        if(this.registry.authority(entry.status().requestId()).isPresent()) {
            if(this.approvals==null||!this.approvals.settled(execution.exchange)) {
                return Optional.of(new Ending(VillagerRequestState.FAILED,"approval_review_required"));
            }
            execution.exchange=null;
            return Optional.of(end); // a known refused stage does not mint a fresh material attempt
        }
        execution.exchange = null;
        if (end.state() == VillagerRequestState.FAILED && VillagerMutations.paused(end.code())) {
            // Core's second walk to the player met its pause for server pressure: the exchange is asked again
            // next pass, for the same while a refusal is, counted from the first such end, so a request always ends.
            if (execution.pausedSince < 0L) {
                execution.pausedSince = currentTick;
            }
            if (currentTick - execution.pausedSince <= BUSY_LIMIT_TICKS) {
                this.progress(entry, "waiting_busy");
                return Optional.empty();
            }
            this.logger.info("Request " + entry.status().requestId() + " gave up: Core kept ending its exchange " + end.code() + " for "
                + (currentTick - execution.pausedSince) + " ticks.");
            return Optional.of(new Ending(VillagerRequestState.FAILED, "resident_busy"));
        }
        execution.pausedSince = -1L;
        return Optional.of(end);
    }

    /** The exchange's end, from Core's event or, should that be missed, its status. */
    private Optional<Ending> exchangeEnd(final ExchangeRequestId exchangeId) {
        final Optional<VillagerWorkOutcomes.Outcome> event = this.workOutcomes.outcome(exchangeId.value())
            .filter(outcome -> !"not_watched".equals(outcome.code()));
        if (event.isPresent()) {
            return Optional.of(event.orElseThrow().completed()
                ? new Ending(VillagerRequestState.COMPLETED, "exchange_completed")
                : new Ending(VillagerRequestState.FAILED, code(event.orElseThrow().code())));
        }
        return this.trades.status(exchangeId).value().flatMap(status -> switch (status.state()) {
            case COMPLETED -> Optional.of(new Ending(VillagerRequestState.COMPLETED, "exchange_completed"));
            case REJECTED -> Optional.of(new Ending(VillagerRequestState.FAILED, code("exchange_failed_" + status.detailCode())));
            default -> Optional.empty();
        });
    }

    private void settleCommitting(final VillagerRequestRegistry.Entry entry, final Execution execution, final long currentTick) {
        final Optional<Ending> end = this.exchangeEnd(execution.exchange);
        if (end.isEmpty() && currentTick < execution.pendingSince + COMMIT_WAIT_TICKS) {
            return;
        }
        this.settle(entry, execution, end, currentTick);
    }

    /**
     * Ends a request whose exchange Core settled, or that waited it out, with the end it met: its ledger rows are settled
     * by the exchange's end when it is known, and left pending for the settler when not; a staged hand-over that completed
     * is told its owner.
     *
     * @param end the exchange's end, empty when it was waited out
     */
    private void settle(final VillagerRequestRegistry.Entry entry, final Execution execution, final Optional<Ending> end,
        final long currentTick) {
        final boolean completed = end.map(found -> found.state() == VillagerRequestState.COMPLETED).orElse(false);
        this.workOutcomes.forget(execution.exchange.value());
        end.ifPresent(found -> this.ledgerSettled(execution.exchange, completed));
        execution.exchange = null;
        final boolean dealDone = completed && (execution.craftExchange == null || execution.craftExchange.last())
            && !(entry.request().action() instanceof VillagerRequestAction.Hire && execution.hiredSince < 0L);
        if (completed && execution.craftExchange != null && !execution.craftExchange.last()) {
            this.stagedOwners.get(entry.request().action().kind()).exchanged(entry.status().requestId());
        }
        execution.craftExchange = null;
        final VillagerRequestState state = dealDone ? VillagerRequestState.COMPLETED : execution.pendingState;
        final String code = dealDone ? "exchange_completed" : execution.pendingCode;
        execution.pendingState = null;
        this.finish(entry, execution, state, code, currentTick);
    }

    /** A Core refusal: a busy body, or Core's pause for server pressure, is tried again for a while; anything else ends the request. */
    private void refused(
        final VillagerRequestRegistry.Entry entry,
        final Execution execution,
        final ApiResult<?> result,
        final long currentTick
    ) {
        this.refusal(entry, execution, result, currentTick)
            .ifPresent(end -> this.finish(entry, execution, end.state(), end.code(), currentTick));
    }

    /** The end a Core refusal brings, or empty while a busy body or Core's pause is tried again. */
    private Optional<Ending> refusal(
        final VillagerRequestRegistry.Entry entry,
        final Execution execution,
        final ApiResult<?> result,
        final long currentTick
    ) {
        if (result.outcome() != ApiOutcome.CONFLICT && !VillagerMutations.paused(result.code())) {
            return Optional.of(new Ending(VillagerRequestState.FAILED, code(result.code())));
        }
        if (execution.busySince < 0L) {
            execution.busySince = currentTick;
            this.progress(entry, "waiting_busy");
        } else if (currentTick - execution.busySince > BUSY_LIMIT_TICKS) {
            this.logger.info("Request " + entry.status().requestId() + " gave up: Core kept refusing it " + result.code() + " for "
                + (currentTick - execution.busySince) + " ticks.");
            return Optional.of(new Ending(VillagerRequestState.FAILED, "resident_busy"));
        }
        return Optional.empty();
    }

    /**
     * Stops the request's Core work and records its end, unless Core is settling its exchange. What the end forfeits is
     * closed in the ledger in one transaction ({@link VillagerObligations#ended}); what stays owed goes back by the ledger,
     * never from here.
     */
    private VillagerRequestStatus finish(
        final VillagerRequestRegistry.Entry entry,
        final Execution execution,
        final VillagerRequestState state,
        final String code,
        final long currentTick
    ) {
        final VillagerRequestId requestId = entry.status().requestId();
        final ActorId actorId = entry.request().actorId();
        if (execution.navigation != null) {
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, execution.navigation);
            this.outcomes.forget(execution.navigation);
            execution.navigation = null;
        }
        if(this.carriedNavigation!=null){this.carriedNavigation.end(requestId);}
        if (execution.looking) {
            this.control.releaseLook(VillagerOwnership.PLUGIN_KEY, actorId);
            execution.looking = false;
        }
        if (execution.fightTarget != null) {
            this.control.disengage(VillagerOwnership.PLUGIN_KEY, actorId);
            execution.fightTarget = null;
        }
        if (execution.exchange != null && execution.pendingState == null) {
            final ApiResult<?> cancelled = this.trades.cancel(VillagerOwnership.PLUGIN_KEY, execution.exchange);
            if (cancelled.outcome() == ApiOutcome.CONFLICT
                ||this.registry.authority(requestId).isPresent()&&!cancelled.succeeded()) {
                // Committing or already finished: the request ends with what the exchange did.
                execution.pendingState = state;
                execution.pendingCode = code;
                execution.pendingSince = currentTick;
                return this.registry.progress(requestId, "exchange_committing", Optional.empty()).orElseThrow();
            }
            // Cancelled: nothing moved.
            this.workOutcomes.forget(execution.exchange.value());
            this.ledgerSettled(execution.exchange, false);
            execution.exchange = null;
        }
        final VillagerRequestKind kind = entry.request().action().kind();
        if (this.obligations != null) {
            try {
                this.obligations.ended(requestId, kind, state == VillagerRequestState.COMPLETED, playerEnded(kind, code));
            } catch (java.io.IOException failure) {
                this.logger.warning("What request " + requestId + "'s end " + code + " forfeits was not closed in the ledger ("
                    + failure.getMessage() + "); it stays owed.");
            }
            if (this.obligations.handBack(requestId)) {
                this.obligations.handBackEnded(requestId);
            }
        }
        if (this.stagedOwners.containsKey(kind)) {
            this.stagedOwners.get(kind).forget(requestId, actorId);
        } else if (this.storeErrands != null && kind == VillagerRequestKind.SELL_FROM_STORE) {
            this.storeErrands.forget(requestId);
        }
        this.executions.remove(requestId);
        this.notCounted.remove(requestId);
        final VillagerRequestStatus ended = this.registry.end(requestId, state, code, currentTick).orElse(entry.status());
        this.logger.info("Request " + ended.kind().name().toLowerCase(Locale.ROOT) + " " + requestId + " for "
            + actorId + " by " + ended.holder().value() + " ended " + state + " " + code + ".");
        return ended;
    }

    /** Ends of the player's own doing, which forfeit a hire's unserved pay and a planting's price. */
    private static final Set<String> PLAYER_ENDS = Set.of("player_lost", "cancelled", "superseded", "consent_expired");

    /** @return whether the player ended a request of this kind by this end, which forfeits what the end rule says */
    private static boolean playerEnded(final VillagerRequestKind kind, final String code) {
        return kind == VillagerRequestKind.HIRE ? !VillagerHireRule.refundsPay(code) : PLAYER_ENDS.contains(code);
    }

    /** A ledger write a request's step makes. */
    @FunctionalInterface
    private interface LedgerStep {
        void run() throws java.io.IOException;
    }

    /** Makes a ledger write of a request's step; a failed write ends the request {@code ledger_unavailable}. */
    private void ledger(final VillagerRequestRegistry.Entry entry, final Execution execution, final LedgerStep step, final long currentTick) {
        if (this.obligations == null) {
            return;
        }
        try {
            step.run();
        } catch (java.io.IOException failure) {
            this.logger.warning("Request " + entry.status().requestId() + " was not written to the ledger (" + failure.getMessage() + ").");
            this.finish(entry, execution, VillagerRequestState.FAILED, "ledger_unavailable", currentTick);
        }
    }

    private void progress(final VillagerRequestRegistry.Entry entry, final String code) {
        if (entry.status().state() != VillagerRequestState.RUNNING || !entry.status().outcomeCode().equals(code)) {
            this.registry.progress(entry.status().requestId(), code, Optional.empty());
        }
    }

    /** The player's location when online in the resident's world within the distance. */
    private Optional<Location> playerWithin(final UUID playerId, final VillagerResidentView view, final double blocks) {
        if (view == null || view.position() == null) {
            return Optional.empty();
        }
        return this.players.apply(playerId)
            .filter(player -> view.world().equals(player.getWorld()))
            .filter(player -> player.distanceSquared(view.position()) <= blocks * blocks);
    }

    private static double distanceSquared(final VisibleEntityFact fact, final Location player) {
        final double dx = fact.position().x() - player.getX();
        final double dy = fact.position().y() - player.getY();
        final double dz = fact.position().z() - player.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    /**
     * Makes a Core code safe as an outcome code.
     *
     * @param raw Core's code
     * @return lowercase {@code [a-z0-9_]}, at most 128 characters
     */
    static String code(final String raw) {
        String safe = raw == null ? "" : raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_").replaceAll("^_+", "");
        if (safe.length() > 128) {
            safe = safe.substring(0, 128);
        }
        return safe.isEmpty() ? "core_refused" : safe;
    }

    /** How a request ends. */
    private record Ending(VillagerRequestState state, String code) {
    }

    /** One live request's Core work. */
    private static final class Execution {
        private NavigationRequestId navigation;
        private ExchangeRequestId exchange;
        private UUID fightTarget;
        private boolean looking;
        private int legs;
        /** Times a lead's walk was aimed again at the one it leads to, who had moved; at most {@link #MAX_REAIMS}. */
        private int reaims;
        /** The watch over its walk to a place or the player ({@link VillagerRequestWalks#stalled}). */
        private final VillagerRequestWalks.Watch watch = new VillagerRequestWalks.Watch();
        private long busySince = -1L;
        /** When a leading resident stopped for its player, or -1 while it is not stopped. */
        private long behindSince = -1L;
        /** When Core first ended this request's exchange for its pause; kept over each new asking. */
        private long pausedSince = -1L;
        private long engagedTick;
        private long nextScanTick;
        /** Whether a store sale's goods are all fetched and its exchange may start. */
        private boolean fetched;
        /** Request-local waiting origin; removed with this execution on every terminal end. */
        private final VillagerStoreCustomerWait storeCustomer=new VillagerStoreCustomerWait();
        /** When a hire's pay was taken and its time began, or -1 before then and after it ended. */
        private long hiredSince = -1L;
        /** The exchange a craft-to-order asked for while it runs, or null. */
        private VillagerStagedErrands.Next craftExchange;
        private VillagerRequestState pendingState;
        private String pendingCode;
        private long pendingSince;
    }
}
