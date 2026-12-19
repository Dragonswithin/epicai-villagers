package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.PerceptionSnapshot;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.PlayerGiftWindow;
import ai.epic.core.api.trade.PlayerMerchantWindow;
import ai.epic.core.api.trade.ExchangeEconomy;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerDispositions;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerRequestKind;
import ai.epic.villagers.api.VillagerRequestOffer;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.api.VillagerRequestState;
import ai.epic.villagers.api.VillagerRequestStatus;
import ai.epic.villagers.api.VillagerResidentActivity;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;

/**
 * The runtime side of the public request service (Villagers API 2.3): gathers the facts
 * {@link VillagerRequestPolicy} judges a request by, records accepted requests in
 * {@link VillagerRequestRegistry}, stops them through {@link VillagerRequestRunner}, and answers
 * what may be asked of a resident now. The direct player selector reads only stock the original resident can spare for its selected tender.
 *
 * <p>A submission is judged against the resident as the activity reporter sees it now (phase, duty,
 * bed, Core reflexes, conversation hold), the other Villagers work holding it that a request does not
 * interrupt, the latest capture with called-up guards on duty (its
 * village and position), the village alarm, the player's location, the resident's Core inventory
 * and role (and the character's generosity, for the food it keeps back) for what it would give, its Core scene for a fight's target, and
 * {@link VillagerRequestPlaces} for a go-to place, and for a trade the price
 * {@link VillagerTradeAppraiser} sets ({@code price_too_low}, since 2.11), and for a sale from the village's store (since
 * 3.4) what its chests spare and from which chests in reach ({@link VillagerStoreStock}) at that appraiser's price with
 * the store as the trader, and for an order to a crafter (since 3.5) whether it makes the item now, from what, and at
 * what price ({@link VillagerCraftOrders}), and for a hire (since 3.6) the work, its length and its wage
 * ({@link VillagerHireRule}, {@link VillagerHirePrices}), and for a planting (since 3.7) the block the player looks at
 * ({@link VillagerPlantRule}) and, for the store's sapling or seed, the store sale's rule. A funded native store sale goes through {@link VillagerStoreSaleDispatcher}, which tracks its
 * original physical chest receipts and keeps its cargo unavailable to unrelated resident work. The public price reads that
 * judge by the same rules are {@link VillagerRequestQuotes}' ({@link #quotes}), which shares the resident as the pricing
 * rule reads it. On acceptance the same holder's live request is
 * stopped {@code CANCELLED superseded}, a hold Villagers holds itself (a greeting or an encounter) is released, and the request is
 * recorded {@code ACCEPTED}; the runner starts its Core work on the next host pass. The holder's
 * own conversation hold is left in place. Server-thread only; the public service checks the
 * thread.</p>
 *
 * <p>What residents owe players and their villages' stores is the ledger's ({@link VillagerObligations}), which the runner
 * writes at each exchange, use and end. Every {@link #OWED_CHECK_TICKS}, of the residents free (awake in their day, off
 * duty, of a village not alarmed, driven by no owner but their starving) and not at the edge, one whose player is near is
 * given Villagers' own give request for what it owes that player, at most what it carries ({@link #handBack}): a starving
 * one too, since what it owes may be the only food it carries; and one driven by nobody and fed (neither starving nor on
 * a meal break) that owes its store has the store's goods put back in their chest ({@link VillagerStoreErrands#deposit}).</p>
 *
 * <p>Each kind's own rules live in their owners ({@link VillagerStoreStock}, {@link VillagerCraftOrders},
 * {@link VillagerHireRule}, {@link VillagerHirePrices}, {@link VillagerPlantRule}, {@link VillagerPlantPlaces}).</p>
 */
public final class VillagerResidentRequests {
    private VillagerPlayerApprovals approvals;
    private VillagerPlayerItemAuthority sharedAuthority;
    private VillagerGiftWindows giftWindows;
    private VillagerMerchantWindows merchantWindows;
    private VillagerGiftWindows.Parties nativeParties;
    private VillagerStoreSaleDispatcher storeSales;
    private final VillagerRequestRegistry registry;
    private final VillagerRequestRunner runner;
    private final VillagerRequestPolicy policy;
    private final VillagerRequestPlaces places;
    private final Supplier<VillagerResidentCapture> capture;
    private final VillagerActivityReporter activity;
    private final VillagerEngagementRegistry engagements;
    private final Supplier<Set<String>> alarmed;
    private final Supplier<Set<ActorId>> busy;
    /** The store's chest work, once the villages' stores are open; its put-backs owed after a hunger end go on here. */
    private VillagerStoreErrands storeErrands;
    /** The meal checks, once set: a resident owing the store goes back to it only fed. */
    private VillagerMealBreaks upkeep;
    /**
     * The residents other owners drive, leaving out those driven only by their starving, for hand-backs; none set means
     * {@link #busy}.
     */
    private Supplier<Set<ActorId>> busyButStarving;
    private final Function<UUID, VillagerDispositions> dispositions;
    private final VillagerTradeAppraiser appraiser;
    /** Prices hires (API 3.6) through the same appraiser. */
    private final VillagerHirePrices hires;
    /** The price reads, behind the same gate and by the same rules as the submissions here. */
    private final VillagerRequestQuotes quotes;
    /** Where a planting goes (API 3.7): the place the player showed at its quote, remembered for the consent window. */
    private final VillagerPlantPlaces plantPlaces = new VillagerPlantPlaces();
    /** Where a placing goes (API 3.9): the place the player showed at its quote, remembered for the consent window. */
    private final VillagerPlacePlaces placePlaces = new VillagerPlacePlaces();
    /** The stages of a placing, set by the host once composed; absent, a placing is refused. */
    private VillagerPlaceErrands placings;
    /** The stages of a planting, set by the host once composed; absent, a planting is refused. */
    private VillagerPlantErrands plants;
    /** What residents hold aside for players, handed back from here; none until the host sets it. */
    /** The ledger of what residents owe players; none until the host composes it. */
    private VillagerObligations obligations;
    /** The reads of a body, nothing left out, for hand-backs and deposits. */
    private VillagerObligationReads reads;
    private long nextOwedTick = Long.MIN_VALUE;
    /** How often hand-backs and deposits are looked for, in ticks. */
    static final long OWED_CHECK_TICKS = 100L;
    /** How long a hand-back request runs at most, in ticks. */
    static final int HAND_BACK_TICKS = 1_200;
    /** How near the resident a player must be for a hand-back, in blocks. */
    static final double HAND_BACK_REACH_BLOCKS = 24.0D;
    /** How near the resident's village's centre a player may be instead, in blocks. */
    static final double HAND_BACK_VILLAGE_BLOCKS = 48.0D;
    /** Whom each character likes and dislikes (API 3.8); nobody until the host sets it. */
    private VillagerStandings standings = VillagerStandings.NONE;
    private final InventoryService inventory;
    private final PerceptionService perception;
    /** What an online player carries, by item, or empty where it cannot be read. */
    private Function<UUID, Optional<Map<ItemKey, Integer>>> playerCarried = id -> Optional.empty();
    private final Function<UUID, Optional<Location>> players;
    /** Whether Core can show this player a native window; every player until the host supplies the game-mode read. */
    private java.util.function.Predicate<UUID> nativeWindowPlayer = id -> true;
    /** The village's store for sales from it (API 3.4), set by the host once composed; absent, a store sale is refused. */
    private VillagerStoreStock store;
    /** The rule of orders to crafters (API 3.5), set by the host once composed; absent, an order is refused. */
    private VillagerCraftOrders crafts;
    private final LongSupplier serverTick;
    private final Logger logger;

    /**
     * Creates the desk.
     *
     * @param registry request state
     * @param runner stops requests and their Core work
     * @param policy Villagers' rules for accepting a request
     * @param places go-to place resolution and labels
     * @param capture the latest capture with called-up guards on duty
     * @param activity each resident's present activity
     * @param engagements conversation holds, to release a greeting or encounter
     * @param alarmed villages whose alarm is up
     * @param busy residents other Villagers work holds that a request does not interrupt
     * @param dispositions each character's dispositions, for how much food it keeps back and how hard
     *     it bargains
     * @param appraiser prices trades
     * @param inventory Core inventory, for what a resident would give
     * @param perception Core perception, for a fight's target
     * @param players an online player's location by UUID
     * @param serverTick current server tick
     * @param logger where accepted requests are logged
     */
    public VillagerResidentRequests(
        final VillagerRequestRegistry registry,
        final VillagerRequestRunner runner,
        final VillagerRequestPolicy policy,
        final VillagerRequestPlaces places,
        final Supplier<VillagerResidentCapture> capture,
        final VillagerActivityReporter activity,
        final VillagerEngagementRegistry engagements,
        final Supplier<Set<String>> alarmed,
        final Supplier<Set<ActorId>> busy,
        final Function<UUID, VillagerDispositions> dispositions,
        final VillagerTradeAppraiser appraiser,
        final InventoryService inventory,
        final PerceptionService perception,
        final Function<UUID, Optional<Location>> players,
        final LongSupplier serverTick,
        final Logger logger
    ) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.runner = Objects.requireNonNull(runner, "runner");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.places = Objects.requireNonNull(places, "places");
        this.capture = Objects.requireNonNull(capture, "capture");
        this.activity = Objects.requireNonNull(activity, "activity");
        this.engagements = Objects.requireNonNull(engagements, "engagements");
        this.alarmed = Objects.requireNonNull(alarmed, "alarmed");
        this.busy = Objects.requireNonNull(busy, "busy");
        this.dispositions = Objects.requireNonNull(dispositions, "dispositions");
        this.appraiser = Objects.requireNonNull(appraiser, "appraiser");
        // A guard is not hired when it is its village's last guard on watch no player has hired (Minds, as director).
        this.hires = new VillagerHirePrices(appraiser, view -> VillagerHireRule.lastOnWatch(view, capture.get(),
            actorId -> registry.liveFor(actorId).filter(entry -> entry.request().action() instanceof VillagerRequestAction.Hire).isPresent()));
        this.quotes = new VillagerRequestQuotes(activity, capture, players, dispositions, appraiser, this.hires, inventory, this.plantPlaces,
            this.placePlaces, serverTick);
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.perception = Objects.requireNonNull(perception, "perception");
        this.players = Objects.requireNonNull(players, "players");
        this.serverTick = Objects.requireNonNull(serverTick, "serverTick");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * @param playerCarried what an online player carries, by item, or empty where it cannot be read; a take or trade
     *     asking for more than that is refused {@code player_lacks_items}
     */
    public void playerCarried(final Function<UUID, Optional<Map<ItemKey, Integer>>> playerCarried) {
        this.playerCarried = Objects.requireNonNull(playerCarried, "playerCarried");
    }

    /**
     * @param nativeWindowPlayer whether an online player can be shown one of Core's native windows now. Core opens
     *     them only for a survival or adventure player, so a merchant or gift window is not offered to any other:
     *     on 2026-11-22 a creative buyer's order fetched its goods and then could not open.
     */
    public void nativeWindowPlayers(final java.util.function.Predicate<UUID> nativeWindowPlayer) {
        this.nativeWindowPlayer = Objects.requireNonNull(nativeWindowPlayer, "nativeWindowPlayer");
    }

    /**
     * Composes the desk and its runner on Paper: players are looked up online by UUID, and a
     * fight's target counts as alive while Paper has it loaded and not dead.
     *
     * @param api Core API
     * @param registry request state shared with the public service
     * @param settings the operator's enabled kinds
     * @param outcomes navigation ends from Core events
     * @param workOutcomes exchange ends from Core events
     * @param places go-to place resolution and labels
     * @param capture the latest capture with called-up guards on duty
     * @param activity each resident's present activity
     * @param engagements conversation holds
     * @param alarmed villages whose alarm is up
     * @param busy residents other Villagers work holds that a request does not interrupt
     * @param dispositions each character's dispositions
     * @param values what things are worth, read from Core's economy for each decision
     * @param logger where accepted and ended requests are logged
     * @return the desk
     */
    public static VillagerResidentRequests paper(
        final EpicAiCoreApi api,
        final VillagerRequestRegistry registry,
        final VillagerRequestSettings settings,
        final VillagerNavigationOutcomes outcomes,
        final VillagerWorkOutcomes workOutcomes,
        final VillagerRequestPlaces places,
        final Supplier<VillagerResidentCapture> capture,
        final VillagerActivityReporter activity,
        final VillagerEngagementRegistry engagements,
        final Supplier<Set<String>> alarmed,
        final Supplier<Set<ActorId>> busy,
        final Function<UUID, VillagerDispositions> dispositions,
        final ai.epic.villagers.economy.VillagerTradeValues values,
        final Logger logger
    ) {
        final Function<UUID, Optional<Location>> players = id -> Optional.ofNullable(Bukkit.getPlayer(id)).map(Player::getLocation);
        final VillagerRequestRunner runner = new VillagerRequestRunner(
            registry, api.navigation(), outcomes, api.trades(), workOutcomes, api.control(), api.perception(), places, players,
            id -> Optional.ofNullable(Bukkit.getEntity(id)).map(entity -> !entity.isDead()).orElse(false), logger
        );
        final VillagerResidentRequests desk = new VillagerResidentRequests(
            registry, runner, new VillagerRequestPolicy(settings), places, capture, activity, engagements, alarmed, busy,
            dispositions,
            new VillagerTradeAppraiser(values::now),
            api.inventory(), api.perception(), players, Bukkit::getCurrentTick, logger
        );
        desk.nativeWindowPlayers(id -> Optional.ofNullable(Bukkit.getPlayer(id)).map(Player::getGameMode)
            .filter(mode -> mode == org.bukkit.GameMode.SURVIVAL || mode == org.bukkit.GameMode.ADVENTURE).isPresent());
        // What an online player carries, read from Paper on the server thread at submit; Core reads no player's pockets.
        desk.playerCarried(id -> Optional.ofNullable(Bukkit.getPlayer(id)).map(player -> {
            final Map<ItemKey, Integer> counts = new java.util.HashMap<>();
            for (org.bukkit.inventory.ItemStack stack : player.getInventory().getContents()) {
                if (stack != null && !stack.getType().isAir()) {
                    counts.merge(new ItemKey(stack.getType().getKey().toString()), stack.getAmount(), Integer::sum);
                }
            }
            return Map.copyOf(counts);
        }));
        // The block a player looks at for a planting, and a block where it stands, read from Paper on the server thread.
        desk.plantPlaces.reads(id -> Optional.ofNullable(Bukkit.getPlayer(id))
                .map(player -> player.getTargetBlockExact(VillagerPlantRule.POINT_REACH_BLOCKS))
                .map(VillagerResidentRequests::pointed),
            (world, x, y, z) -> world.isChunkLoaded(x >> 4, z >> 4) ? Optional.of(pointed(world.getBlockAt(x, y, z))) : Optional.empty());
        // The block a player looks at for a placing and the way it faces, and any block's key where its chunk is loaded.
        desk.placePlaces.reads(id -> Optional.ofNullable(Bukkit.getPlayer(id)).flatMap(player ->
                Optional.ofNullable(player.getTargetBlockExact(VillagerPlantRule.POINT_REACH_BLOCKS)).map(block -> new VillagerPlaceRule.Looked(
                    block.getX(), block.getY(), block.getZ(), player.getFacing().getModX(), player.getFacing().getModZ()))),
            (world, x, y, z) -> world.isChunkLoaded(x >> 4, z >> 4)
                ? Optional.of(world.getBlockAt(x, y, z).getType().getKey().toString()) : Optional.empty());
        return desk;
    }

    /** Composes actual durable player authority. No consumer-supplied consent record exists. */
    void approvals(ai.epic.villagers.storage.VillagerDatabase database,ai.epic.core.api.actor.ActorService actors) {
        this.sharedAuthority = new VillagerPlayerItemAuthority(database, java.time.Instant::now);
        this.approvals=new VillagerPlayerApprovals(this.sharedAuthority,new VillagerPlayerItemResults(database),this.registry,this::approvalContext,
            request->VillagerRequestPolicy.playerCarries(request.action(),this.playerCarried.apply(request.playerId())),intent->{
                var current=this.capture.get().byActor(intent.actor());
                var read=actors.snapshot(intent.actor());
                if(current.isEmpty()||!current.orElseThrow().resident().identityId().equals(intent.character())
                    ||read.value().isEmpty()||!read.succeeded()){return false;}
                var snapshot=read.value().orElseThrow();
                return snapshot.bindingAvailable()&&snapshot.ownerKey().namespace().equals(VillagerOwnership.PLUGIN_KEY.value())
                    &&VillagerResidentDirectory.providerEntityId(snapshot).equals(Optional.of(intent.body()))
                    &&snapshot.position().filter(position->position.worldId().equals(intent.world())&&position.worldKey().equals(intent.worldKey())).isPresent();
            },this::submitAccepted,java.time.Instant::now);
        this.runner.approvals(this.approvals);
        if(this.obligations!=null){this.obligations.uiRecovery(this.approvals.recovery());}
    }

    /** @param request exact owner request @return persisted owner offer */
    public ApiResult<ai.epic.villagers.api.VillagerPlayerOffer> prepareApproval(VillagerResidentRequest request) {
        return this.approvals==null?approvalUnavailable():this.approvals.prepare(request);
    }
    /** Prepares a voluntary item gift that either a chat choice or an original thrown stack can satisfy once. */
    public ApiResult<ai.epic.villagers.api.VillagerPlayerOffer> prepareGiftApproval(VillagerResidentRequest request) {
        return this.approvals == null ? approvalUnavailable() : this.approvals.prepareGift(request);
    }

    /** Withdraws an unclaimed ground offer when its authorized presenter closes or replaces it. */
    public ApiResult<Boolean> withdrawGiftApproval(PluginKey holder, UUID offerId, UUID playerId) {
        return approvals == null ? approvalUnavailable() : approvals.withdrawGift(holder,offerId,playerId);
    }

    Optional<VillagerNativeWindowAuthority.Resident> groundFinder(ActorId actor, UUID character, UUID player) {
        return nativeParties == null ? Optional.empty() : nativeParties.current(actor,character,player);
    }

    VillagerPlayerApprovals groundApprovals() { return approvals; }
    /** @param holder owner @param id original offer @param player authenticated player @param choice actual callback choice @return original result */
    public ApiResult<ai.epic.villagers.api.VillagerPlayerApproval> decideApproval(ai.epic.core.api.PluginKey holder,UUID id,UUID player,ai.epic.villagers.api.VillagerPlayerDecision choice) {
        return this.approvals==null?approvalUnavailable():this.approvals.decide(holder,id,player,choice);
    }
    /** @param holder owner @param id original offer @param player bound player @return read-only original approval evidence */
    public ApiResult<ai.epic.villagers.api.VillagerPlayerApproval> approval(ai.epic.core.api.PluginKey holder,UUID id,UUID player) {
        return this.approvals==null?approvalUnavailable():this.approvals.status(holder,id,player);
    }
    void installPlayerWindows(EpicAiCoreApi core, BooleanSupplier awake,
            Optional<VillagerRuntimeHost.WindowDelivery<ai.epic.villagers.api.VillagerGiftReceipt>> gifts,
            Optional<VillagerRuntimeHost.WindowDelivery<ai.epic.villagers.api.VillagerMerchantReceipt>> sales) {
        final var trades = core.trades();
        this.nativeParties = (actor, character, player) -> {
            if (!awake.getAsBoolean() || !this.nativeWindowPlayer.test(player)) { return Optional.empty(); }
            var activity = this.activity.activity(actor).value().orElse(null);
            var resident = this.capture.get().byActor(actor).orElse(null);
            var nativeBody = core.actors().snapshot(actor).value().orElse(null);
            var near = this.players.apply(player).orElse(null);
            if (activity == null || resident == null || nativeBody == null || near == null || near.getWorld() == null
                || !character.equals(activity.identityId()) || !character.equals(resident.resident().identityId())
                || !VillagerOwnership.owns(nativeBody.ownerKey()) || !nativeBody.bindingAvailable()
                || this.registry.liveFor(actor).isPresent() || engagements.tradingWithAnother(actor, player)
                || activity.engagement().filter(hold -> !hold.holder().equals(VillagerOwnership.PLUGIN_KEY)
                    && !hold.focusEntityId().equals(Optional.of(player))).isPresent()) { return Optional.empty(); }
            var pos = nativeBody.position().orElse(null);
            var body = VillagerResidentDirectory.providerEntityId(nativeBody);
            if (body.isEmpty() || !body.equals(VillagerResidentDirectory.providerEntityId(resident.snapshot())) || pos == null || !pos.worldId().equals(near.getWorld().getUID())
                || !pos.worldKey().equals(near.getWorld().getKey().toString())
                || near.distanceSquared(new Location(near.getWorld(), pos.x(), pos.y(), pos.z())) > 4.5D * 4.5D
                || this.policy.activityStanding(VillagerDispositionService.HOLDER, this.state(activity, resident),
                    VillagerRequestPolicy.PlayerReach.NEAR, false).isPresent()) { return Optional.empty(); }
            return Optional.of(new VillagerNativeWindowAuthority.Resident(actor, character, body.get(), pos.worldId(), pos.worldKey()));
        };
        this.giftWindows = gifts.map(delivery -> new VillagerGiftWindows(this.sharedAuthority, nativeParties, new VillagerGiftWindows.Native() {
            public CompletionStage<ApiResult<PlayerGiftWindow.Receipt>> open(
                    PlayerGiftWindow.Offer offer, PlayerGiftWindow.Authority policy) {
                return trades.openGift(offer, policy);
            }
            public CompletionStage<ApiResult<PlayerGiftWindow.Receipt>> receipt(UUID session) {
                return trades.giftReceipt(VillagerOwnership.PLUGIN_KEY, session);
            }
        }, java.time.Instant::now, delivery::append)).orElse(null);
        this.merchantWindows = sales.map(delivery -> new VillagerMerchantWindows(this.sharedAuthority, request -> {
            if (!(request.action() instanceof VillagerRequestAction.Trade trade)
                || !VillagerNativeWindowAuthority.merchantHolder(request)) { return Optional.empty(); }
            var parties = nativeParties.current(request.actorId(), request.identityId(), request.playerId()).orElse(null);
            var activity = this.activity.activity(request.actorId()).value().orElse(null);
            var view = this.capture.get().byActor(request.actorId()).orElse(null);
            if (parties == null || activity == null || view == null
                    || this.policy.standing(VillagerRequestKind.TRADE, tradeStandingHolder(activity, request.playerId(), request.holder()), this.state(activity, view, request),
                        this.submittedReach(request, view)).isPresent()) { return Optional.empty(); }
            var economy = VillagerRequestRunner.feeds(request.action()) && this.hungry(request.actorId())
                ? ExchangeEconomy.NOT_COUNTED : ExchangeEconomy.COUNTED;
            return this.quotes.quote(request.actorId(), request.playerId(), trade.residentGives(), trade.playerGives())
                .value().map(quote -> new VillagerMerchantWindows.Judged(parties, quote, economy));
        }, new VillagerMerchantWindows.Native() {
            public CompletionStage<ApiResult<PlayerMerchantWindow.Receipt>> open(PlayerMerchantWindow.Offer offer,
                    ExchangeEconomy economy, PlayerMerchantWindow.Authority policy) {
                return trades.openMerchant(offer, economy, policy);
            }
            public CompletionStage<ApiResult<PlayerMerchantWindow.Receipt>> openStore(PlayerMerchantWindow.Offer offer,
                    ExchangeEconomy economy, String component, PlayerMerchantWindow.Authority policy) {
                return trades.openMerchant(offer,economy,component,policy);
            }
            public CompletionStage<ApiResult<PlayerMerchantWindow.Receipt>> receipt(UUID session) {
                return trades.merchantReceipt(VillagerOwnership.PLUGIN_KEY, session);
            }
        }, java.time.Instant::now, delivery)).orElse(null);
    }

    /** Connects original store orders and the physical cargo reservations before public menu admission. */
    void installStoreWindows(EpicAiCoreApi core, BooleanSupplier awake,
            ai.epic.villagers.storage.VillagerDatabase database, VillagerStorehouse storehouse) {
        if (merchantWindows == null || store == null || obligations == null || sharedAuthority == null) { return; }
        var policy = new VillagerStoreMerchantPolicy(core, awake, capture, players, nativeParties, store, storehouse, quotes,
            view -> activity.activity(view.actorId()).value().filter(current -> this.policy.standing(
                VillagerRequestKind.SELL_FROM_STORE, VillagerDispositionService.HOLDER, state(current, view),
                VillagerRequestPolicy.PlayerReach.NEAR).isEmpty()).isPresent());
        try {
            storeSales = new VillagerStoreSaleDispatcher(new VillagerStoreSaleOrders(database), core.inventory(), core.trades(),
                sharedAuthority, merchantWindows, policy, java.time.Instant::now, logger);
            obligations.storeReserve(storeSales::reserved);
            storeSales.changes(obligations::storeReserveChanged);
            storeSales.identities().forEach(obligations::storeReserveChanged);
        } catch (java.io.IOException unreadable) {
            logger.warning("Village store sales unavailable: " + unreadable.getMessage());
        }
    }

    private boolean storePartiesAvailable(UUID character, UUID player) {
        return storeSales == null || storeSales.available(character, player);
    }

    /** Reads native gift eligibility for this live character and player. */
    public boolean giftAvailable(ActorId actor, UUID character, UUID player) {
        return giftWindows != null && storePartiesAvailable(character, player) && giftWindows.available(actor, character, player);
    }

    /** Opens one real window and reports only Core's installed menu result. */
    public CompletionStage<ApiResult<UUID>> openGift(ActorId actor, UUID character, UUID player) {
        return giftWindows == null || !storePartiesAvailable(character, player) ? CompletableFuture.completedFuture(approvalUnavailable())
            : giftWindows.open(actor, character, player);
    }

    // The same player's open conversation may coexist with their own manual trade.
    // nativeParties and the request registry still refuse a different player or a live request.
    private static PluginKey tradeStandingHolder(VillagerResidentActivity activity, UUID player, PluginKey holder) {
        if (!VillagerOwnership.PLUGIN_KEY.equals(holder)) { return holder; }
        return activity.engagement().filter(hold -> hold.focusEntityId().equals(Optional.of(player)))
            .map(VillagerEngagementStatus::holder).filter(VillagerDispositionService.HOLDER::equals).orElse(holder);
    }

    /** Server-thread hold for the current picker through its original native result. */
    Optional<ai.epic.villagers.api.VillagerEngagementId> beginDirectTrade(ActorId actor, UUID player) {
        return engagements.beginTrade(actor, player, VillagerRequestService.MAX_REQUEST_TICKS, serverTick.getAsLong());
    }

    void endDirectTrade(ai.epic.villagers.api.VillagerEngagementId hold) {
        engagements.end(hold, VillagerEngagementState.RELEASED);
    }

    boolean directTradeCurrent(ActorId actor, UUID character, UUID body, UUID player, ai.epic.villagers.api.VillagerEngagementId hold) {
        return engagements.tradeHeld(actor, player, hold, serverTick.getAsLong())
            && nativeParties.current(actor, character, player).filter(now -> now.body().equals(body)).isPresent();
    }

    CompletionStage<ApiResult<UUID>> openDirectMerchant(VillagerResidentRequest request, UUID body, ai.epic.villagers.api.VillagerEngagementId hold) {
        if (merchantWindows == null || !storePartiesAvailable(request.identityId(), request.playerId())
                || !directTradeCurrent(request.actorId(), request.identityId(), body, request.playerId(), hold)) {
            return CompletableFuture.completedFuture(approvalUnavailable());
        }
        return merchantWindows.open(request, () -> engagements.tradeHeld(request.actorId(), request.playerId(), hold, serverTick.getAsLong()));
    }

    Optional<List<VillagerTradeSelection.Stock>> directTradeStock(ActorId actor, UUID character, UUID body,
            UUID player, List<ExchangeLine> tender) {
        if (merchantWindows == null || !storePartiesAvailable(character, player)
                || !merchantWindows.mayOpen(character, player)
                || nativeParties.current(actor, character, player).filter(now -> now.body().equals(body)).isEmpty()) {
            return Optional.empty();
        }
        var current = activity.activity(actor).value().orElse(null);
        var view = capture.get().byActor(actor).orElse(null);
        if (current == null || view == null || policy.standing(VillagerRequestKind.TRADE,
                tradeStandingHolder(current, player, VillagerOwnership.PLUGIN_KEY), state(current, view), reach(player, view)).isPresent()) {
            return Optional.empty();
        }
        var trader = quotes.trader(actor, character, view, player);
        return appraiser.prices(actor, character, new ItemKey("minecraft:emerald"), trader)
            .map(prices -> VillagerTradeSelection.stock(trader, prices, tender, appraiser));
    }

    /** Returns the installed original merchant session for the exact owner-judged proposal. */
    public CompletionStage<ApiResult<UUID>> openMerchant(VillagerResidentRequest request) {
        if (merchantWindows == null || !storePartiesAvailable(request.identityId(), request.playerId())) {
            return CompletableFuture.completedFuture(approvalUnavailable());
        }
        if (!(request.action() instanceof VillagerRequestAction.SellFromStore sale)) { return merchantWindows.open(request); }
        if (storeSales == null || !VillagerDispositionService.HOLDER.equals(request.holder())
                || !merchantWindows.mayOpen(request.identityId(), request.playerId())) {
            return CompletableFuture.completedFuture(approvalUnavailable());
        }
        var parties = nativeParties.current(request.actorId(),request.identityId(),request.playerId()).orElse(null);
        var view = capture.get().byActor(request.actorId()).orElse(null);
        var current = activity.activity(request.actorId()).value().orElse(null);
        if (parties == null || current == null || view == null || policy.standing(VillagerRequestKind.SELL_FROM_STORE,
                request.holder(),state(current, view, request), submittedReach(request, view)).isPresent()) {
            return CompletableFuture.completedFuture(approvalUnavailable());
        }
        var quote = quotes.storeQuote(request.actorId(), request.playerId(), sale.storeGives(), sale.playerGives()).value();
        var chests = store.fetches(view, sale.storeGives());
        if (quote.isEmpty() || chests.isEmpty()) { return CompletableFuture.completedFuture(approvalUnavailable()); }
        try {
            var intent = VillagerMerchantTerms.intent(UUID.randomUUID(), request, quote.get(), parties.body(), parties.world(),
                parties.worldKey(), java.time.Instant.now().plusSeconds(ai.epic.villagers.api.VillagerRequestService.MAX_APPROVAL_SECONDS));
            if (intent.isPresent()) {
                return storeSales.start(VillagerStoreSaleOrders.Plan.of(intent.get(), ExchangeEconomy.COUNTED, chests.get()));
            }
        } catch (IllegalArgumentException | java.io.IOException unreadable) {
            logger.warning("Village store order declined: " + unreadable.getMessage());
        }
        return CompletableFuture.completedFuture(approvalUnavailable());
    }

    void pollPlayerWindows() {
        if (approvals != null) approvals.pollGround(inventory,serverTick);
        if (giftWindows != null) { giftWindows.tick(); }
        if (merchantWindows != null) { merchantWindows.tick(); }
    }
    void closeApprovals(){
        if (storeSales != null) { storeSales.close(); }
        if (giftWindows != null) { giftWindows.close(); }
        if (merchantWindows != null) { merchantWindows.close(); }
        if (approvals != null) { approvals.close(); }
    }
    private static <T> ApiResult<T> approvalUnavailable(){return ApiResult.failure(ApiOutcome.UNAVAILABLE,"approval_unavailable","Durable player authority is not available.");}

    private ApiResult<VillagerPlayerApprovals.Context> approvalContext(VillagerResidentRequest request) {
        if(request.action() instanceof VillagerRequestAction.Trade||request.action() instanceof VillagerRequestAction.SellFromStore) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE,"merchant_unavailable","Immediate goods require the actual merchant window.");
        }
        final var current=this.activity.activity(request.actorId());
        final var view=this.capture.get().byActor(request.actorId()).orElse(null);
        if(current.value().isEmpty()||view==null||!current.value().orElseThrow().identityId().equals(request.identityId())) {
            return ApiResult.failure(ApiOutcome.CONFLICT,"identity_mismatch","The original resident is not observed.");
        }
        var refusal=this.policy.standing(request.action().kind(),request.holder(),this.state(current.value().orElseThrow(),view,request),this.submittedReach(request,view))
            .or(()->this.arguments(request,view));
        if(refusal.isPresent()){var no=refusal.orElseThrow();return ApiResult.failure(no.outcome(),no.code(),no.message());}
        final var body=VillagerResidentDirectory.providerEntityId(view.snapshot());
        final var position=view.snapshot().position();
        if(!view.snapshot().bindingAvailable()||body.isEmpty()||position.isEmpty()) {return approvalUnavailable();}
        final var at=position.orElseThrow();
        final List<ai.epic.core.api.WorldPosition> targets=new ArrayList<>();
        if(request.action() instanceof VillagerRequestAction.Plant plant) {
            var cell=this.plantPlaces.remembered(view,request.playerId(),plant.item(),this.serverTick.getAsLong()).place();
            if(cell.isEmpty()){return approvalUnavailable();}
            var point=cell.orElseThrow();targets.add(new ai.epic.core.api.WorldPosition(at.worldId(),at.worldKey(),point.x(),point.y(),point.z(),0,0));
        } else if(request.action() instanceof VillagerRequestAction.Place place) {
            for(var cell:this.placePlaces.remembered(view,request.playerId(),place.blocks().item(),place.blocks().amount(),this.serverTick.getAsLong()).cells()) {
                targets.add(new ai.epic.core.api.WorldPosition(at.worldId(),at.worldKey(),cell[0],cell[1],cell[2],0,0));
            }
        }
        try{return ApiResult.success(new VillagerPlayerApprovals.Context(new VillagerPlayerWorkTerms.Work(request,targets),body.orElseThrow(),at.worldId(),at.worldKey()));}
        catch(IllegalArgumentException unsupported){return ApiResult.failure(ApiOutcome.UNAVAILABLE,"merchant_unavailable","This action is not a commissioned-work chat approval.");}
    }

    /** @return where placings go, for the Paper reads and tests */
    VillagerPlacePlaces placePlaces() {
        return this.placePlaces;
    }

    /**
     * Opens placing for players (API 3.9).
     *
     * @param placings the stages of a placing, handed to the runner
     * @param keptClear the columns a village keeps clear of gardens ({@link VillagerKeepClear#ofGardens})
     */
    void placings(final VillagerPlaceErrands placings, final Function<String, java.util.function.BiPredicate<Integer, Integer>> keptClear) {
        this.placings = Objects.requireNonNull(placings, "placings");
        this.placePlaces.keptClear(keptClear);
        this.runner.placeErrands(placings);
    }

    private static VillagerPlantRule.Pointed pointed(final org.bukkit.block.Block block) {
        return new VillagerPlantRule.Pointed(block.getX(), block.getY(), block.getZ(), block.getType().getKey().toString(),
            block.getRelative(org.bukkit.block.BlockFace.UP).getType().getKey().toString());
    }

    /** @return the price reads the public service answers, behind the same gate and rules as the submissions */
    public VillagerRequestQuotes quotes() {
        return this.quotes;
    }

    /** @return where plantings go, for the Paper reads and tests */
    VillagerPlantPlaces plantPlaces() {
        return this.plantPlaces;
    }

    /**
     * Opens planting for players (API 3.7).
     *
     * @param plants the stages of a planting, handed to the runner
     * @param keptClear the columns a village keeps clear of gardens ({@link VillagerKeepClear#ofGardens})
     */
    void plants(final VillagerPlantErrands plants, final Function<String, java.util.function.BiPredicate<Integer, Integer>> keptClear) {
        this.plants = Objects.requireNonNull(plants, "plants");
        this.plantPlaces.keptClear(keptClear);
        this.runner.plantErrands(plants);
    }

    /**
     * Ends requests past a bound and advances the rest, through the runner.
     *
     * @param currentTick server tick
     * @param capture the capture with called-up guards on duty
     * @param alarmedVillages villages whose alarm is up
     * @param reflexing residents inside a Core reflex episode
     */
    public void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmedVillages,
        final Set<ActorId> reflexing
    ) {
        if (storeSales != null) { storeSales.tick(currentTick); }
        this.runner.tick(currentTick, capture, alarmedVillages, reflexing);
        if (this.obligations == null || this.reads == null || currentTick < this.nextOwedTick) {
            return;
        }
        this.nextOwedTick = currentTick + OWED_CHECK_TICKS;
        if (this.storeErrands != null) { this.storeErrands.pollDepositsAndAccounts(currentTick); }
        // What is owed to a player goes back from a resident free (awake in its day, off duty, of a village not alarmed, driven
        // by no owner but its starving) and not at the edge; the store's goods only from one driven by nobody and fed as well.
        // A hand-back does not wait on the resident being fed: one that owes a player bread and carries no food of its own
        // reads, rightly, as starving, and it hands the bread back rather than stand on its break where Core's reflex would
        // eat it; the reflex eats only from a body with no request (villagers-review on fbe5197, 6).
        final Set<ActorId> busyNow = this.busy.get();
        final Set<ActorId> busyButStarving = this.busyButStarving == null ? busyNow : this.busyButStarving.get();
        final Map<UUID, VillagerResidentView> free = new java.util.HashMap<>();
        final Map<UUID, VillagerResidentView> everyone = new java.util.HashMap<>();
        final Map<UUID, Map<ai.epic.core.api.inventory.ItemKey, Integer>> bodies = new java.util.HashMap<>();
        final Map<UUID, Map<ai.epic.core.api.inventory.ItemKey, Integer>> fed = new java.util.HashMap<>();
        for (VillagerResidentView view : capture.residents()) {
            final ActorId actorId = view.actorId();
            everyone.put(view.resident().identityId(), view);
            if (view.phase() == ai.epic.villagers.api.VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null
                && !alarmedVillages.contains(view.villageKey()) && !busyButStarving.contains(actorId) && this.registry.liveFor(actorId).isEmpty()
                && (this.storeErrands == null || !this.storeErrands.depositing(view.resident().identityId()))
                && !this.atTheEdge(actorId)) {
                this.reads.body(actorId).ifPresent(body -> {
                    free.put(view.resident().identityId(), view);
                    bodies.put(view.resident().identityId(), body);
                    if (!busyNow.contains(actorId) && (this.upkeep == null
                        || !this.upkeep.starvingActorIds().contains(actorId) && !this.upkeep.eatingActorIds().contains(actorId))) {
                        fed.put(view.resident().identityId(), body);
                    }
                });
            }
        }
        // Near is judged by where the player stands, whatever the resident is doing: the player who left lets a next approach be
        // offered again, and a failed hand-back is not offered again while the player stays (villagers-review on fbe5197, 2).
        // A food owed a player that the body no longer carries was eaten by Core's reflex: owed a game day, then it lapses.
        this.obligations.lapseEaten(bodies, Set.copyOf(ai.epic.villagers.role.VillagerNeedsPolicy.FOODS));
        for (VillagerObligations.Due due : this.obligations.due(bodies, (identity, player) -> this.near(everyone.get(identity), player))) {
            this.handBack(free.get(due.identityId()), due, currentTick);
        }
        if (this.storeErrands != null) {
            for (VillagerObligations.Deposit deposit : this.obligations.deposits(fed)) {
                if (!this.storeErrands.depositing(deposit.identityId())) {
                    this.storeErrands.deposit(deposit, free.get(deposit.identityId()).actorId(), currentTick);
                }
            }
        }
    }

    /**
     * @return whether a player is near enough a resident for a hand-back: near it, or near its village's centre, and within
     *     {@link ai.epic.villagers.farm.VillagerFarmSites#MAX_CLIMB} blocks of its village's height (its own, with no
     *     village), as every errand keeps (the maintainer, 2026-11-13; villagers-review on a9789e5)
     */
    private boolean near(final VillagerResidentView view, final UUID playerId) {
        // A view with neither village nor position is near nobody (villagers-review on 9f0e924: the desk reads every view).
        final org.bukkit.Location reference = view == null ? null : view.villageCenter() != null ? view.villageCenter() : view.position();
        if (reference == null) {
            return false;
        }
        return this.players.apply(playerId).filter(at -> at.getWorld().equals(view.world()))
            .filter(at -> Math.abs(at.getY() - reference.getY()) <= ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB)
            .filter(at -> view.position() != null && at.distance(view.position()) <= HAND_BACK_REACH_BLOCKS
                || view.villageCenter() != null && at.distance(view.villageCenter()) <= HAND_BACK_VILLAGE_BLOCKS).isPresent();
    }

    /**
     * Opens the ledger of what residents owe players to the requests: the runner writes it at each exchange, use and end,
     * and what is owed goes back by a Villagers give request when its player comes near, or into a chest for the store.
     *
     * @param obligations the ledger
     * @param reads the reads of a body, nothing left out
     * @param actorOf the actor a character has now, empty when it has none
     */
    void obligations(final VillagerObligations obligations, final VillagerObligationReads reads,
        final java.util.function.Function<UUID, Optional<ActorId>> actorOf) {
        this.obligations = Objects.requireNonNull(obligations, "obligations");
        if(this.approvals!=null){this.obligations.uiRecovery(this.approvals.recovery());}
        this.reads = Objects.requireNonNull(reads, "reads");
        obligations.live(requestId -> this.registry.live(requestId).isPresent());
        this.runner.obligations(obligations, identity -> actorOf.apply(identity).flatMap(reads::body));
    }

    /**
     * Starts a hand-back of what a resident owes a player as Villagers' own give request: it walks to the player as a give
     * does, the ledger marks its lines going out in its exchange (written before Core is given it), and Core's answer for
     * that exchange settles them.
     */
    private void handBack(final VillagerResidentView view, final VillagerObligations.Due due, final long currentTick) {
        final VillagerRequestStatus started = this.registry.accept(new VillagerResidentRequest(VillagerOwnership.PLUGIN_KEY, view.actorId(),
            view.resident().identityId(), due.playerId(), new VillagerRequestAction.Give(due.goods()), HAND_BACK_TICKS),
            currentTick);
        this.obligations.handing(started.requestId(), due);
        this.logger.info(view.resident().identityName() + " goes to hand " + due.goods() + " it owes back to player " + due.playerId() + ".");
    }

    /**
     * Opens the villages' stores to sales (API 3.4).
     *
     * @param store what a village's chests spare and where each line is fetched
     * @param errands the chest work of a sale, handed to the runner
     */
    void store(final VillagerStoreStock store, final VillagerStoreErrands errands) {
        this.store = Objects.requireNonNull(store, "store");
        this.quotes.store(store);
        this.runner.storeErrands(errands);
        this.storeErrands = errands;
    }

    /**
     * Opens crafters to players' orders (API 3.5).
     *
     * @param crafts the order rule
     * @param errands the stages of an order, handed to the runner
     */
    void crafts(final VillagerCraftOrders crafts, final VillagerCraftErrands errands) {
        this.crafts = Objects.requireNonNull(crafts, "crafts");
        this.quotes.crafts(crafts);
        this.runner.craftErrands(errands);
    }

    /** @param standings whom each character likes and dislikes, for favours to players and prices toward them (API 3.8) */
    void standings(final VillagerStandings standings) {
        this.standings = Objects.requireNonNull(standings, "standings");
        this.quotes.standings(standings);
    }

    /** @param needs the village needs a resident buys from a player beyond its role's ({@link VillagerRequestQuotes#villageNeeds}) */
    void villageNeeds(final Function<VillagerResidentView, List<VillagerWish>> needs) {
        this.quotes.villageNeeds(needs);
    }

    /**
     * Reads a requested resident's hunger from the meal checks, which check residents on requests too, and from its food bar:
     * starving or low on food ends its hire (API 3.6), and starving with no food carried, or at the edge, every request of
     * it ends, a request being a favour and no food work (Minds, as director, 2026-11-15; one at the edge
     * does no work at all and stays home), so a meal break never meets a live request.
     *
     * @param upkeep the meal checks
     */
    public void hunger(final VillagerMealBreaks upkeep) {
        this.upkeep = upkeep;
        this.runner.hungry(actorId -> upkeep.atTheEdgeActorIds().contains(actorId) || upkeep.starvingActorIds().contains(actorId)
            || upkeep.lowOnFood(actorId));
        this.runner.starving(actorId -> upkeep.starvingActorIds().contains(actorId) || upkeep.atTheEdgeActorIds().contains(actorId)
            || upkeep.atTheEdgeByFood(actorId));
        this.runner.atTheEdge(this::atTheEdge);
        // Hunger weighs in every trade ("A starving villager should value food over emeralds or other items in a
        // trade or deal"): hungry is food at six or less, or the edge.
        this.quotes.hungry(this::hungry, village -> this.capture.get().residents().stream()
            .anyMatch(view -> view.villageKey().equals(village) && this.hungry(view.actorId())));
    }

    /** @return whether a resident is hungry now: its food bar at six or less, or at the edge */
    boolean hungry(final ActorId actorId) {
        return this.upkeep != null && (this.upkeep.lowOnFood(actorId) || this.atTheEdge(actorId));
    }

    /**
     * @param busyButStarving the residents other owners drive, leaving out those held only because they starve with no food
     *     carried: one of those may still hand back what it owes a player
     */
    public void handBackBusy(final Supplier<Set<ActorId>> busyButStarving) {
        this.busyButStarving = Objects.requireNonNull(busyButStarving, "busyButStarving");
    }

    /** @return whether a resident is at the hunger edge, by the meal checks or its food bar: it does no work at all */
    private boolean atTheEdge(final ActorId actorId) {
        return this.upkeep != null && (this.upkeep.atTheEdgeActorIds().contains(actorId) || this.upkeep.atTheEdgeByFood(actorId));
    }

    /** @param standsUp wakes a resident lying in a bed before a request's walk is asked of it; true when it stands */
    void carriedNavigation(VillagerCarriedBoatDispatch dispatch){this.runner.carriedNavigation(dispatch);}

    public void standUpFirst(final java.util.function.Predicate<ActorId> standsUp) {
        this.runner.standUpFirst(standsUp);
    }

    /** @return residents a live request drives, which every other owner leaves alone */

    public Set<ActorId> activeActorIds() {
        if (this.storeErrands == null && storeSales == null) {
            return this.registry.activeActorIds();
        }
        // One putting the store's goods back is driven by this desk too.
        final Set<ActorId> active = new java.util.HashSet<>(this.registry.activeActorIds());
        if (storeErrands != null) { active.addAll(storeErrands.depositing()); }
        if (storeSales != null) { active.addAll(storeSales.working()); }
        return Set.copyOf(active);
    }

    /**
     * Ends every live request for a park or shutdown ({@link VillagerRequestRunner#stopAll}).
     *
     * @param currentTick server tick
     * @param serverStops whether the server stops, rather than Villagers parking
     */
    public void stopAll(final long currentTick, final boolean serverStops) {
        this.runner.stopAll(currentTick, serverStops);
        if (this.storeErrands != null) {
            // A deposit under way is cancelled; what Core moved is written, and the rest is put back after the park.
            this.storeErrands.stopDeposits();
        }
    }

    /**
     * Judges a request and accepts it or refuses it.
     *
     * @param request the consumer's request
     * @return {@code ACCEPTED} with its id, or the refusal
     */
    public ApiResult<VillagerRequestId> submit(final VillagerResidentRequest request) {
        if(!VillagerRequestPolicy.playerGives(request.action()).isEmpty()) {
            return ApiResult.failure(ApiOutcome.UNAUTHORIZED,"player_approval_required","Player-item costs require the owner-issued one-use approval.");
        }
        return this.submitAccepted(request,null);
    }

    private ApiResult<VillagerRequestId> submitAccepted(final VillagerResidentRequest request,final VillagerPlayerItemAuthority.Intent authority) {
        if(request.action() instanceof VillagerRequestAction.Trade||request.action() instanceof VillagerRequestAction.SellFromStore) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE,"merchant_unavailable","Immediate goods trades require the merchant window.");
        }
        final ApiResult<VillagerResidentActivity> current = this.activity.activity(request.actorId());
        final VillagerResidentView view = this.capture.get().byActor(request.actorId()).orElse(null);
        if (current.value().isEmpty() || view == null) {
            return ApiResult.failure(current.outcome() == ApiOutcome.SUCCESS ? ApiOutcome.UNAVAILABLE : current.outcome(),
                current.value().isEmpty() ? current.code() : "resident_not_observed", "The resident is not observed now.");
        }
        if (!current.value().orElseThrow().identityId().equals(request.identityId())) {
            return ApiResult.failure(ApiOutcome.CONFLICT, "identity_mismatch", "Another character now occupies the resident's actor.");
        }
        final long currentTick = this.serverTick.getAsLong();
        final Optional<VillagerRequestPolicy.Refusal> refusal = this.policy
            .standing(request.action().kind(), request.holder(), this.state(current.value().orElseThrow(), view, request),
                this.submittedReach(request, view))
            .or(() -> VillagerRequestPolicy.playerCarries(request.action(), this.playerCarried.apply(request.playerId())))
            .or(() -> this.arguments(request, view));
        if (refusal.isPresent()) {
            final VillagerRequestPolicy.Refusal refused = refusal.orElseThrow();
            return ApiResult.failure(refused.outcome(), refused.code(), refused.message());
        }
        this.registry.liveFor(request.actorId()).ifPresent(live ->
            this.runner.stop(live.status().requestId(), VillagerRequestState.CANCELLED, "superseded", currentTick));
        if (this.registry.liveFor(request.actorId()).isPresent()) {
            // Stopped, the old request may still be handing a player's things back or settling its exchange; the new one waits
            // for that (villagers-review, 2026-11-15: accepting beside it threw out of submit).
            return ApiResult.failure(ApiOutcome.CONFLICT, "request_committing", "The resident's last request is still being settled.");
        }
        this.engagements.activeFor(request.actorId())
            .filter(hold -> hold.holder().equals(VillagerOwnership.PLUGIN_KEY))
            .ifPresent(greeting -> this.engagements.end(greeting.engagementId(), VillagerEngagementState.RELEASED));
        final VillagerRequestId original=authority==null?VillagerRequestId.random():new VillagerRequestId(authority.offer());
        if(authority!=null) {
            if(this.approvals==null||!this.approvals.bound(authority)){return ApiResult.failure(ApiOutcome.CONFLICT,"offer_changed","Original approved body/world is unavailable.");}
            var prepared=new VillagerRequestStatus(original,request.holder(),request.actorId(),request.identityId(),request.playerId(),
                request.action().kind(),VillagerRequestState.ACCEPTED,"accepted",Optional.empty(),currentTick,currentTick+request.maxTicks(),java.util.OptionalLong.empty());
            if(!this.approvals.accepted(authority,prepared)){return ApiResult.failure(ApiOutcome.UNAVAILABLE,"approval_result_unavailable","Original acceptance could not be retained.");}
        }
        final VillagerRequestStatus accepted = this.registry.accept(request,currentTick,original,authority);
        if (VillagerRequestRunner.feeds(request.action()) && this.hungry(request.actorId())) {
            // Judged hungry, with the starving premium: its exchange is not counted in Core's economy (Core API 3.10).
            this.runner.notCounted(accepted.requestId());
        }
        if (request.action() instanceof VillagerRequestAction.Plant plant) {
            this.plantPlaces.remembered(view, request.playerId(), plant.item(), currentTick).place()
                .ifPresent(at -> this.plants.place(accepted.requestId(), at));
            this.plantPlaces.used(request.actorId(), request.playerId());
        }
        if (request.action() instanceof VillagerRequestAction.Place place) {
            this.placings.place(accepted.requestId(),
                this.placePlaces.remembered(view, request.playerId(), place.blocks().item(), place.blocks().amount(), currentTick).cells());
            this.placePlaces.used(request.actorId(), request.playerId());
        }
        this.logger.info("Request " + accepted.kind() + " " + accepted.requestId() + " accepted for "
            + view.resident().identityName() + " by " + request.holder().value() + ".");
        return ApiResult.accepted(accepted.requestId());
    }

    /**
     * Cancels a request for its holder.
     *
     * @param holder the plugin cancelling
     * @param requestId the request
     * @return the status after the call, or the refusal
     */
    public ApiResult<VillagerRequestStatus> cancel(final PluginKey holder, final VillagerRequestId requestId) {
        final VillagerRequestStatus current = this.registry.status(requestId).orElse(null);
        if (current == null) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "request_not_found", "No such request is known.");
        }
        if (!current.holder().equals(holder)) {
            return ApiResult.failure(ApiOutcome.UNAUTHORIZED, "request_not_held", "Another plugin holds this request.");
        }
        if (!current.live()) {
            return ApiResult.success(current);
        }
        return ApiResult.success(this.runner
            .stop(requestId, VillagerRequestState.CANCELLED, "cancelled", this.serverTick.getAsLong())
            .orElse(current));
    }

    /**
     * Reads what a holder may ask of a resident for a player now.
     *
     * @param holder the plugin that would ask
     * @param actorId the resident
     * @param playerId the player who would ask
     * @return the offer, or the activity failure for the actor
     */
    public ApiResult<VillagerRequestOffer> offer(final PluginKey holder, final ActorId actorId, final UUID playerId) {
        final ApiResult<VillagerResidentActivity> current = this.activity.activity(actorId);
        final VillagerResidentCapture latest = this.capture.get();
        final VillagerResidentView view = latest.byActor(actorId).orElse(null);
        if (current.value().isEmpty() || view == null) {
            return ApiResult.failure(current.outcome() == ApiOutcome.SUCCESS ? ApiOutcome.UNAVAILABLE : current.outcome(),
                current.value().isEmpty() ? current.code() : "resident_not_observed", "The resident is not observed now.");
        }
        final VillagerRequestPolicy.ResidentState state = this.state(current.value().orElseThrow(), view);
        final VillagerRequestPolicy.PlayerReach reach = this.reach(playerId, view);
        final List<VillagerRequestKind> available = new ArrayList<>();
        final Map<VillagerRequestKind, String> unavailable = new EnumMap<>(VillagerRequestKind.class);
        for (VillagerRequestKind kind : VillagerRequestKind.values()) {
            if ((kind == VillagerRequestKind.SELL_FROM_STORE || kind == VillagerRequestKind.TRADE)
                && (merchantWindows == null || !VillagerDispositionService.HOLDER.equals(holder)
                    || !storePartiesAvailable(view.resident().identityId(), playerId)
                    || (kind == VillagerRequestKind.SELL_FROM_STORE && (storeSales == null || store == null
                        || !sharedAuthority.mayStartStore(view.resident().identityId(), playerId)
                        || store.fetchable(view, store.read(view, latest).spare()).isEmpty()))
                    || !merchantWindows.mayOpen(view.resident().identityId(), playerId)
                    || nativeParties.current(actorId, view.resident().identityId(), playerId).isEmpty())) {
                unavailable.put(kind, "merchant_unavailable");
                continue;
            }
            this.policy.standing(kind, holder, state, reach).ifPresentOrElse(
                refusal -> unavailable.put(kind, refusal.code()), () -> available.add(kind));
        }
        return ApiResult.success(new VillagerRequestOffer(
            actorId, view.resident().identityId(), available, unavailable, this.places.options(view, latest),
            this.registry.liveFor(actorId).map(VillagerRequestRegistry.Entry::status)
        ));
    }

    /** Checks what the action itself needs: items carried and spared, a fair price, a seen target, a known place. */
    private Optional<VillagerRequestPolicy.Refusal> arguments(final VillagerResidentRequest request, final VillagerResidentView view) {
        // No gift and no favour to a player it dislikes (API 3.8): a give, or planting the player's own seed for nothing.
        final boolean favour = request.action() instanceof VillagerRequestAction.Give || request.action() instanceof VillagerRequestAction.Place
            || request.action() instanceof VillagerRequestAction.Plant plant && VillagerPlantRule.playersOwn(plant.item(), plant.playerGives());
        if (favour && this.standings.towardPlayer(request.identityId(), request.playerId()) == VillagerStandings.Toward.DISLIKED) {
            return Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.CONFLICT, "disliked", "The resident does no favour for this player."));
        }
        if (request.action() instanceof VillagerRequestAction.SellFromStore sale) {
            return this.storeSale(request, view, sale);
        }
        if (request.action() instanceof VillagerRequestAction.Plant plant) {
            if (this.plants == null) {
                return Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.UNAVAILABLE, "plant_unavailable", "Planting for players is not open yet."));
            }
            return this.plantPlaces.remembered(view, request.playerId(), plant.item(), this.serverTick.getAsLong()).refusal()
                .or(() -> VillagerPlantRule.playersOwn(plant.item(), plant.playerGives()) ? Optional.empty()
                    : this.storeSale(request, view, new VillagerRequestAction.SellFromStore(List.of(new ExchangeLine(plant.item(), 1)),
                        plant.playerGives())));
        }
        if (request.action() instanceof VillagerRequestAction.Place place) {
            if (this.placings == null) {
                return Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.UNAVAILABLE, "place_unavailable", "Placing for players is not open yet."));
            }
            return this.placePlaces.remembered(view, request.playerId(), place.blocks().item(), place.blocks().amount(),
                this.serverTick.getAsLong()).refusal();
        }
        if (request.action() instanceof VillagerRequestAction.Hire hire) {
            final VillagerTradeAppraiser.Trader trader = this.quotes.trader(request.actorId(), request.identityId(), view, request.playerId());
            return this.hires.quote(view, request.identityId(), request.playerId(), trader.carried(), hire.work(), request.maxTicks(),
                    hire.playerGives(), trader.shrewdness(), trader.toward(), view.world().getTime(), this.serverTick.getAsLong())
                .map(quote -> quote.refusal().map(code -> new VillagerRequestPolicy.Refusal(
                    code.equals("price_too_low") || code.equals(VillagerHireRule.HIRE_TOO_LONG) ? ApiOutcome.CONFLICT : ApiOutcome.INVALID,
                    code, "The resident does not take this hire now: " + code + ".")))
                .orElseGet(() -> Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.UNAVAILABLE, VillagerHireRule.HIRE_UNPRICED,
                    "EpicAI-Core's economy has no hire factors, so no hire is priced.")))
                .or(() -> VillagerHireRule.outOfBounds(view).map(code -> new VillagerRequestPolicy.Refusal(ApiOutcome.CONFLICT, code,
                    "The resident stands beyond its village's bounds.")));
        }
        if (request.action() instanceof VillagerRequestAction.CraftToOrder order) {
            if (this.crafts == null) {
                return Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.UNAVAILABLE, "craft_unavailable", "Crafters take no orders yet."));
            }
            final VillagerTradeAppraiser.Trader crafter = this.quotes.trader(request.actorId(), request.identityId(), view, request.playerId());
            return VillagerCraftOrders.refusal(this.crafts.judge(view, request.identityId(), request.playerId(), this.capture.get(),
                order.made(), order.playerGives(), crafter.shrewdness(), crafter.toward(), this.serverTick.getAsLong()));
        }
        if (request.action() instanceof VillagerRequestAction.Trade trade) {
            return this.appraiser.judge(
                this.quotes.trader(request.actorId(), request.identityId(), view, request.playerId()), trade.residentGives(), trade.playerGives());
        }
        final List<ExchangeLine> gives = VillagerRequestPolicy.residentGives(request.action());
        if (!gives.isEmpty()) {
            final VillagerTradeAppraiser.Trader trader = this.quotes.trader(request.actorId(), request.identityId(), view, request.playerId());
            return VillagerRequestPolicy.spares(gives, trader.carried(), trader.professionId(), trader.foodFloor());
        }
        return switch (request.action()) {
            case VillagerRequestAction.Fight fight -> VillagerRequestPolicy.fightTarget(
                fight.targetEntityId(),
                this.perception.scene(request.actorId()).value().map(PerceptionSnapshot::entities).orElse(List.<VisibleEntityFact>of())
            );
            case VillagerRequestAction.GoTo goTo -> this.places.resolve(goTo.place(), view, this.capture.get()).isPresent()
                ? Optional.empty()
                : Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.NOT_FOUND, "place_unknown",
                    "The place is not one the resident can be sent to now."));
            // A lead is a new errand, so it keeps the maintainer's height band (2026-11-13): never to a place more than twelve
            // blocks above or below the village's height.
            case VillagerRequestAction.Lead lead -> this.places.resolve(lead.place(), view, this.capture.get())
                .map(place -> Math.abs(place.getY() - view.villageCenter().getY()) <= ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB
                    ? Optional.<VillagerRequestPolicy.Refusal>empty()
                    : Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.INVALID, "place_out_of_reach",
                        "The place lies more than " + ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB
                            + " blocks above or below the village's height.")))
                .orElseGet(() -> Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.NOT_FOUND, "place_unknown",
                    "The place is not one the resident can be sent to now.")));
            default -> Optional.empty();
        };
    }

    /** Judges a store sale: the store read, every line within what it spares and its pools, the price, and chests in reach. */
    private Optional<VillagerRequestPolicy.Refusal> storeSale(
        final VillagerResidentRequest request, final VillagerResidentView view, final VillagerRequestAction.SellFromStore sale
    ) {
        if (this.store == null) {
            return Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.UNAVAILABLE, "store_unavailable", "Villages' stores are not open yet."));
        }
        final VillagerStoreStock.Reading reading = this.store.read(view, this.capture.get());
        if (reading.refusal().isPresent()) {
            return reading.refusal();
        }
        final VillagerTradeAppraiser.Trader store = this.quotes.storeTrader(this.quotes.trader(request.actorId(), request.identityId(), view,
            request.playerId()), reading, view.villageKey());
        return this.appraiser.judge(store, sale.storeGives(), sale.playerGives())
            .or(() -> VillagerStoreStock.pools(sale.storeGives(), reading.village().orElseThrow()))
            .or(() -> this.store.fetches(view, sale.storeGives()).isPresent()
                ? Optional.empty()
                : Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.CONFLICT, VillagerStoreStock.STORE_OUT_OF_REACH,
                    "The goods are not all available in loaded village chests within " + ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB
                        + " blocks above or below the village's height.")));
    }

    private VillagerRequestPolicy.ResidentState state(final VillagerResidentActivity current, final VillagerResidentView view) {
        return this.state(current, view, null);
    }

    /**
     * The resident's state for a request, or for no request in particular. A request that feeds it
     * ({@link VillagerRequestRunner#feeds}) finds it free though it starves, and at the edge only with its player within
     * {@link VillagerRequestRunner#FEED_REACH_BLOCKS} (Minds, as director, 2026-11-15).
     */
    private VillagerRequestPolicy.ResidentState state(final VillagerResidentActivity current, final VillagerResidentView view,
        final VillagerResidentRequest request) {
        final Optional<VillagerRequestRegistry.Entry> live = this.registry.liveFor(view.actorId());
        return new VillagerRequestPolicy.ResidentState(
            current.phase(), current.onDuty(), current.inBed(), current.occupation(),
            this.alarmed.get().contains(view.villageKey()),
            current.engagement().map(VillagerEngagementStatus::holder).filter(holder -> !holder.equals(VillagerOwnership.PLUGIN_KEY)),
            live.map(entry -> entry.status().holder()),
            live.map(entry -> entry.status().kind() == VillagerRequestKind.FIGHT
                || entry.status().kind() == VillagerRequestKind.DEFEND).orElse(false),
            live.map(entry -> this.runner.committing(entry.status().requestId())).orElse(false),
            this.busyFor(view, request)
        );
    }

    private boolean busyFor(final VillagerResidentView view, final VillagerResidentRequest request) {
        if (request == null || !VillagerRequestRunner.feeds(request.action())) {
            return this.busy.get().contains(view.actorId());
        }
        final boolean held = (this.busyButStarving == null ? this.busy : this.busyButStarving).get().contains(view.actorId());
        if (!this.atTheEdge(view.actorId())) {
            return held;
        }
        final double most = VillagerRequestRunner.FEED_REACH_BLOCKS;
        return held || this.players.apply(request.playerId()).filter(at -> at.getWorld() != null && at.getWorld().equals(view.world())
            && view.position() != null && at.distanceSquared(view.position()) <= most * most).isEmpty();
    }

    /**
     * Where the player is for a submission: as {@link #reach}, except that a {@code GO_TO} is also near when its player stands
     * within {@link VillagerRequestPolicy#GO_TO_PLACE_REACH_BLOCKS} of the resolved place (Minds as director, 2026-11-15: an
     * appointment, the player waiting at the meeting place while the resident is elsewhere in its village).
     */
    private VillagerRequestPolicy.PlayerReach submittedReach(final VillagerResidentRequest request, final VillagerResidentView view) {
        final VillagerRequestPolicy.PlayerReach reach = this.reach(request.playerId(), view);
        if (reach != VillagerRequestPolicy.PlayerReach.FAR || !(request.action() instanceof VillagerRequestAction.GoTo goTo)) {
            return reach;
        }
        final Optional<Location> player = this.players.apply(request.playerId());
        final double most = VillagerRequestPolicy.GO_TO_PLACE_REACH_BLOCKS;
        return this.places.resolve(goTo.place(), view, this.capture.get())
            .filter(place -> player.isPresent() && place.getWorld() != null && place.getWorld().equals(player.orElseThrow().getWorld())
                && place.distanceSquared(player.orElseThrow()) <= most * most)
            .map(place -> VillagerRequestPolicy.PlayerReach.NEAR).orElse(reach);
    }

    private VillagerRequestPolicy.PlayerReach reach(final UUID playerId, final VillagerResidentView view) {
        final Optional<Location> player = this.players.apply(playerId);
        if (player.isEmpty()) {
            return VillagerRequestPolicy.PlayerReach.OFFLINE;
        }
        final double reach = VillagerRequestPolicy.PLAYER_REACH_BLOCKS;
        return view.position() != null && view.world().equals(player.orElseThrow().getWorld())
            && player.orElseThrow().distanceSquared(view.position()) <= reach * reach
            ? VillagerRequestPolicy.PlayerReach.NEAR
            : VillagerRequestPolicy.PlayerReach.FAR;
    }
}
