package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerDisposition;
import ai.epic.villagers.api.VillagerDispositions;
import ai.epic.villagers.api.VillagerPriceList;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerResidentActivity;
import ai.epic.villagers.api.VillagerTradeQuote;
import ai.epic.villagers.role.VillagerDispositionEffects;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.bukkit.Location;

/**
 * The public request service's price reads (Villagers API 2.11 onward), behind one gate: the resident observed now and
 * the player online ({@link #priced}). It answers a trade's {@link #quote} and {@link #prices}, the village store's
 * ({@link #storeQuote}, {@link #storePrices}, since 3.4), a crafter's ({@link #craftQuote}, {@link #craftOffer}, since
 * 3.5), a hire's ({@link #hireQuote}, {@link #hireOffer}, since 3.6), a planting's ({@link #plantQuote}, since 3.7) and a
 * placing's ({@link #placeQuote}, since 3.9),
 * each by the rule its submission is judged by in {@link VillagerResidentRequests}, which shares {@link #trader} and
 * {@link #storeTrader} with it. Each read is one Core inventory read and Villagers' own arithmetic, needs no hold and
 * stores nothing, except that a planting's or placing's quote remembers the place the player showed
 * ({@link VillagerPlantPlaces}, {@link VillagerPlacePlaces}).
 * Server-thread only; the public service checks the thread and the holder.
 */
public final class VillagerRequestQuotes {
    private final VillagerActivityReporter activity;
    private final Supplier<VillagerResidentCapture> capture;
    private final Function<UUID, Optional<Location>> players;
    private final Function<UUID, VillagerDispositions> dispositions;
    private final VillagerTradeAppraiser appraiser;
    private final VillagerHirePrices hires;
    private final InventoryService inventory;
    /** Whether a resident is hungry, and whether anyone of a village is; nobody until the desk says. */
    private java.util.function.Predicate<ActorId> hungry = actorId -> false;
    private java.util.function.Predicate<String> villageHungry = village -> false;
    /** The village needs a resident buys for beyond its role's (the log trade); none until the host says. */
    private Function<VillagerResidentView, List<VillagerWish>> villageNeeds = view -> List.of();
    private final VillagerPlantPlaces plantPlaces;
    private final VillagerPlacePlaces placePlaces;
    private final LongSupplier serverTick;
    /** The village's store, once the host opens it; absent, its reads answer {@code store_unavailable}. */
    private VillagerStoreStock store;
    /** The order rule, once the host opens it; absent, its reads answer {@code craft_unavailable}. */
    private VillagerCraftOrders crafts;
    /** Whom each character likes and dislikes; nobody until the host says. */
    private VillagerStandings standings = VillagerStandings.NONE;

    /**
     * @param activity each resident's present activity, for the gate
     * @param capture the latest capture
     * @param players an online player's location
     * @param dispositions each character's dispositions, for its food floor and shrewdness
     * @param appraiser prices trades
     * @param hires prices hires
     * @param inventory Core inventory, for what a resident carries
     * @param plantPlaces where plantings go
     * @param placePlaces where placings go
     * @param serverTick current server tick
     */
    VillagerRequestQuotes(
        final VillagerActivityReporter activity, final Supplier<VillagerResidentCapture> capture,
        final Function<UUID, Optional<Location>> players, final Function<UUID, VillagerDispositions> dispositions,
        final VillagerTradeAppraiser appraiser, final VillagerHirePrices hires, final InventoryService inventory,
        final VillagerPlantPlaces plantPlaces, final VillagerPlacePlaces placePlaces, final LongSupplier serverTick
    ) {
        this.placePlaces = Objects.requireNonNull(placePlaces, "placePlaces");
        this.activity = Objects.requireNonNull(activity, "activity");
        this.capture = Objects.requireNonNull(capture, "capture");
        this.players = Objects.requireNonNull(players, "players");
        this.dispositions = Objects.requireNonNull(dispositions, "dispositions");
        this.appraiser = Objects.requireNonNull(appraiser, "appraiser");
        this.hires = Objects.requireNonNull(hires, "hires");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.plantPlaces = Objects.requireNonNull(plantPlaces, "plantPlaces");
        this.serverTick = Objects.requireNonNull(serverTick, "serverTick");
    }

    /** @param store the village's store, once the host opens it */
    void store(final VillagerStoreStock store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    /** @param crafts the order rule, once the host opens it */
    void crafts(final VillagerCraftOrders crafts) {
        this.crafts = Objects.requireNonNull(crafts, "crafts");
    }

    /**
     * Prices a proposed exchange for a resident: the gate is the resident observed now and the
     * player online; the holder and arguments are checked by the public service.
     *
     * @param actorId the resident
     * @param playerId the player
     * @param residentGives what the resident would give
     * @param playerGives what the player would give
     * @return the quote, or the refusal
     */
    public ApiResult<VillagerTradeQuote> quote(
        final ActorId actorId,
        final UUID playerId,
        final List<ExchangeLine> residentGives,
        final List<ExchangeLine> playerGives
    ) {
        return this.priced(actorId, playerId, (view, trader) -> ApiResult.success(this.appraiser.quote(
            actorId, view.resident().identityId(), playerId, this.serverTick.getAsLong(), trader, residentGives, playerGives)));
    }

    /**
     * Reads what a resident would sell and buy now in one currency, behind the same gate as
     * {@link #quote}.
     *
     * @param actorId the resident
     * @param playerId the player
     * @param currency the item to price in
     * @return the price list, {@code INVALID currency_unpriced}, {@code UNAVAILABLE economy_unavailable} while Core's
     *     economy cannot be read, or the refusal
     */
    public ApiResult<VillagerPriceList> prices(final ActorId actorId, final UUID playerId, final ItemKey currency) {
        return this.priced(actorId, playerId, (view, trader) -> this.appraiser
            .prices(actorId, view.resident().identityId(), currency, trader)
            .map(ApiResult::success)
            .orElseGet(() -> this.appraiser.valuation().isEmpty()
                ? ApiResult.failure(ApiOutcome.UNAVAILABLE, ai.epic.villagers.economy.VillagerTradeValues.UNAVAILABLE,
                    "What things are worth cannot be read from EpicAI-Core's economy now.")
                : ApiResult.failure(ApiOutcome.INVALID, "currency_unpriced",
                    "EpicAI-Core's economy does not price " + currency.value() + ".")));
    }

    /**
     * Reads what a resident's village's store would sell now in one currency (API 3.4), behind the same gate as
     * {@link #quote}.
     *
     * @param actorId the resident who would sell
     * @param playerId the player
     * @param currency the item to price in
     * @return the store's price list, or the refusal ({@code store_unread}, {@code store_none}, those of {@link #prices})
     */
    public ApiResult<VillagerPriceList> storePrices(final ActorId actorId, final UUID playerId, final ItemKey currency) {
        return this.stored(actorId, playerId, (view, trader, village) -> {
            final var listing=VillagerStoreListing.project(this.store,view,trader,village);
            return this.appraiser.prices(actorId, view.resident().identityId(), currency, listing)
            .map(ApiResult::success)
            .orElseGet(() -> this.appraiser.valuation().isEmpty()
                ? ApiResult.failure(ApiOutcome.UNAVAILABLE, ai.epic.villagers.economy.VillagerTradeValues.UNAVAILABLE,
                    "What things are worth cannot be read from EpicAI-Core's economy now.")
                : ApiResult.failure(ApiOutcome.INVALID, "currency_unpriced",
                    "EpicAI-Core's economy does not price " + currency.value() + "."));
        });
    }

    /**
     * Prices a proposed sale from a resident's village's store (API 3.4), by the rule a store sale is judged by.
     *
     * @param actorId the resident who would sell
     * @param playerId the player
     * @param storeGives what the chests would give
     * @param playerGives what the player would give
     * @return the quote ({@code store_short} for a line beyond what the store spares), or the refusal
     */
    public ApiResult<VillagerTradeQuote> storeQuote(
        final ActorId actorId, final UUID playerId, final List<ExchangeLine> storeGives, final List<ExchangeLine> playerGives
    ) {
        return this.stored(actorId, playerId, (view, trader, village) -> {
            final VillagerTradeQuote quote = this.appraiser.quote(
                actorId, view.resident().identityId(), playerId, this.serverTick.getAsLong(), trader, storeGives, playerGives);
            final Optional<VillagerRequestPolicy.Refusal> pooled = VillagerStoreStock.pools(storeGives, village);
            final Optional<String> unavailable=pooled.map(VillagerRequestPolicy.Refusal::code)
                .or(()->quote.acceptable() && this.store.fetches(view,storeGives).isEmpty()
                    ? Optional.of(VillagerStoreStock.STORE_OUT_OF_REACH) : Optional.empty());
            if (quote.acceptable() && unavailable.isPresent()) {
                return ApiResult.success(new VillagerTradeQuote(quote.actorId(), quote.identityId(), quote.playerId(), quote.quotedTick(),
                    quote.residentLines(), quote.playerLines(), quote.gives(), quote.gets(), quote.ask(), false,
                    unavailable, Optional.empty(), Optional.empty(), quote.spare()));
            }
            return ApiResult.success(quote);
        });
    }

    /**
     * Reads this original store proposal after its physically matched result is in the seller's
     * custody. Re-reading fetchable chest stock here would reject its own last unit. New village
     * needs, hunger and market terms still apply. Only the original order's validated withdrawal
     * receipts may supply this private input.
     */
    ApiResult<VillagerTradeQuote> fundedStoreQuote(VillagerStoreSaleOrders.Plan plan, VillagerStorehouse storehouse,
            List<ai.epic.core.api.inventory.ExactContainerTransfer.Receipt> withdrawals) {
        var cargo = plan.cargo();
        var offer = cargo.offer();
        if (store == null || cargo.resultComponent(withdrawals).isEmpty()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE,"store_cargo_unconfirmed","The original store lot is unavailable.");
        }
        return priced(offer.actor(),offer.player(),(view,seller) -> {
            var current = capture.get();
            if (!current.complete() || !view.resident().identityId().equals(offer.character())
                    || !view.world().getUID().equals(offer.world())) {
                return ApiResult.failure(ApiOutcome.CONFLICT,"store_seller_changed","The original seller is unavailable.");
            }
            var reading = store.withHeldCargo(view,current,offer.output(),
                () -> storehouse.forSaleWithCargo(view,current,offer.output()));
            if (reading.refusal().isPresent()) {
                var refused = reading.refusal().orElseThrow();
                return ApiResult.failure(refused.outcome(),refused.code(),refused.message());
            }
            var quote = appraiser.quote(offer.actor(),offer.character(),offer.player(),serverTick.getAsLong(),
                storeTrader(seller,reading,view.villageKey()),List.of(offer.output()),offer.costs());
            return ApiResult.success(quote);
        });
    }

    /**
     * Reads what a resident would make to a player's order now (API 3.5), behind the same gate as {@link #quote}.
     *
     * @param actorId the resident
     * @param playerId the player
     * @param currency the item to price in
     * @return the offer, or the refusal ({@code craft_unavailable}, those of {@link #prices})
     */
    public ApiResult<ai.epic.villagers.api.VillagerCraftOffer> craftOffer(final ActorId actorId, final UUID playerId, final ItemKey currency) {
        return this.priced(actorId, playerId, (view, trader) -> {
            if (this.crafts == null) {
                return ApiResult.failure(ApiOutcome.UNAVAILABLE, "craft_unavailable", "Crafters take no orders yet.");
            }
            return this.crafts.offer(view, view.resident().identityId(), this.capture.get(), currency, trader.shrewdness(), trader.toward(),
                    this.serverTick.getAsLong())
                .map(ApiResult::success)
                .orElseGet(() -> this.appraiser.valuation().isEmpty()
                    ? ApiResult.failure(ApiOutcome.UNAVAILABLE, ai.epic.villagers.economy.VillagerTradeValues.UNAVAILABLE,
                        "What things are worth cannot be read from EpicAI-Core's economy now.")
                    : ApiResult.failure(ApiOutcome.INVALID, "currency_unpriced",
                        "EpicAI-Core's economy does not price " + currency.value() + "."));
        });
    }

    /**
     * Prices a proposed order to a crafter (API 3.5), by the rule an order is judged by.
     *
     * @param actorId the resident
     * @param playerId the player
     * @param made the item and how many
     * @param playerGives what the player would give
     * @return the quote, or the refusal
     */
    public ApiResult<VillagerTradeQuote> craftQuote(
        final ActorId actorId, final UUID playerId, final ExchangeLine made, final List<ExchangeLine> playerGives
    ) {
        return this.priced(actorId, playerId, (view, trader) -> this.crafts == null
            ? ApiResult.failure(ApiOutcome.UNAVAILABLE, "craft_unavailable", "Crafters take no orders yet.")
            : ApiResult.success(this.crafts.judge(view, view.resident().identityId(), playerId, this.capture.get(), made, playerGives,
                trader.shrewdness(), trader.toward(), this.serverTick.getAsLong()).quote()));
    }

    /**
     * Reads what a resident would take to be hired now (API 3.6), behind the same gate as {@link #quote}.
     *
     * @param actorId the resident
     * @param playerId the player
     * @param currency the item to price in
     * @return the offer, {@code UNAVAILABLE hire_unpriced}, or the refusals of {@link #prices}
     */
    public ApiResult<ai.epic.villagers.api.VillagerHireOffer> hireOffer(final ActorId actorId, final UUID playerId, final ItemKey currency) {
        return this.priced(actorId, playerId, (view, trader) -> this.hires.offer(view, view.resident().identityId(), trader.carried(), currency,
                trader.shrewdness(), trader.toward(), view.world().getTime())
            .map(ApiResult::success)
            .orElseGet(() -> this.appraiser.valuation().filter(v -> v.priced(currency)).isPresent()
                ? ApiResult.failure(ApiOutcome.UNAVAILABLE, VillagerHireRule.HIRE_UNPRICED,
                    "EpicAI-Core's economy has no hire factors, so no hire is priced.")
                : this.appraiser.valuation().isEmpty()
                    ? ApiResult.failure(ApiOutcome.UNAVAILABLE, ai.epic.villagers.economy.VillagerTradeValues.UNAVAILABLE,
                        "What things are worth cannot be read from EpicAI-Core's economy now.")
                    : ApiResult.failure(ApiOutcome.INVALID, "currency_unpriced", "EpicAI-Core's economy does not price " + currency.value() + ".")));
    }

    /**
     * Prices a proposed hire (API 3.6), by the rule a hire is judged by.
     *
     * @param actorId the resident
     * @param playerId the player
     * @param work the work
     * @param ticks the hire's length
     * @param playerGives the pay
     * @return the quote, {@code UNAVAILABLE hire_unpriced}, or the refusal
     */
    public ApiResult<VillagerTradeQuote> hireQuote(
        final ActorId actorId, final UUID playerId, final ai.epic.villagers.api.VillagerHireWork work, final int ticks,
        final List<ExchangeLine> playerGives
    ) {
        return this.priced(actorId, playerId, (view, trader) -> this.hires.quote(view, view.resident().identityId(), playerId, trader.carried(),
                work, ticks, playerGives, trader.shrewdness(), trader.toward(), view.world().getTime(), this.serverTick.getAsLong())
            .map(ApiResult::success)
            .orElseGet(() -> ApiResult.failure(ApiOutcome.UNAVAILABLE, VillagerHireRule.HIRE_UNPRICED,
                "EpicAI-Core's economy has no hire factors, so no hire is priced.")));
    }

    /**
     * Judges a proposed planting (API 3.7) against the block the player looks at now, and remembers that place for a
     * submission within the consent window ({@link VillagerPlantPlaces}).
     *
     * @param actorId the resident
     * @param playerId the player
     * @param item the sapling or seed
     * @param playerGives the player's own item, or the price
     * @return the quote, or the refusal
     */
    public ApiResult<VillagerTradeQuote> plantQuote(
        final ActorId actorId, final UUID playerId, final ItemKey item, final List<ExchangeLine> playerGives
    ) {
        if (VillagerPlantRule.playersOwn(item, playerGives)) {
            return this.priced(actorId, playerId, (view, trader) -> ApiResult.success(this.placed(new VillagerTradeQuote(actorId,
                view.resident().identityId(), playerId, this.serverTick.getAsLong(), List.of(), List.of(), 0.0D, 0.0D, 0.0D, true,
                Optional.empty(), Optional.empty(), Optional.empty(), List.of()), view, playerId, item)));
        }
        final ApiResult<VillagerTradeQuote> priced = this.storeQuote(actorId, playerId, List.of(new ExchangeLine(item, 1)), playerGives);
        final Optional<VillagerResidentView> view = this.capture.get().byActor(actorId);
        return priced.value().isEmpty() || view.isEmpty() ? priced
            : ApiResult.success(this.placed(priced.value().orElseThrow(), view.orElseThrow(), playerId, item));
    }

    /** A planting's quote with the place judged first: a refused place refuses it, an accepted one leaves the price's answer. */
    private VillagerTradeQuote placed(final VillagerTradeQuote quote, final VillagerResidentView view, final UUID playerId, final ItemKey item) {
        final Optional<String> place = this.plantPlaces.quoted(view, playerId, item, this.serverTick.getAsLong())
            .map(VillagerRequestPolicy.Refusal::code);
        final Optional<String> refusal = place.or(quote::refusal);
        return new VillagerTradeQuote(quote.actorId(), quote.identityId(), quote.playerId(), quote.quotedTick(), quote.residentLines(),
            quote.playerLines(), quote.gives(), quote.gets(), quote.ask(), refusal.isEmpty(), refusal,
            place.isEmpty() ? quote.counterPlayerGives() : Optional.empty(), place.isEmpty() ? quote.counterResidentGives() : Optional.empty(),
            quote.spare());
    }

    /**
     * Judges a proposed placing (API 3.9) against the block the player looks at now and the way it faces, and remembers
     * that place for a submission within the consent window ({@link VillagerPlacePlaces}).
     *
     * @param actorId the resident
     * @param playerId the player
     * @param blocks the block and how many
     * @return the quote, giving and asking nothing, or the refusal
     */
    public ApiResult<VillagerTradeQuote> placeQuote(final ActorId actorId, final UUID playerId, final ExchangeLine blocks) {
        return this.priced(actorId, playerId, (view, trader) -> {
            final Optional<String> refusal = this.placePlaces.quoted(view, playerId, blocks.item(), blocks.amount(), this.serverTick.getAsLong())
                .map(VillagerRequestPolicy.Refusal::code);
            return ApiResult.success(new VillagerTradeQuote(actorId, view.resident().identityId(), playerId, this.serverTick.getAsLong(),
                List.of(), List.of(), 0.0D, 0.0D, 0.0D, refusal.isEmpty(), refusal, Optional.empty(), Optional.empty(), List.of()));
        });
    }

    /** The store of a resident's village as a trader, behind the gate of {@link #priced}. */
    private <T> ApiResult<T> stored(final ActorId actorId, final UUID playerId, final StoreRead<T> read) {
        return this.priced(actorId, playerId, (view, seller) -> {
            if (this.store == null) {
                return ApiResult.failure(ApiOutcome.UNAVAILABLE, "store_unavailable", "Villages' stores are not open yet.");
            }
            final VillagerStoreStock.Reading reading = this.store.read(view, this.capture.get());
            if (reading.refusal().isPresent()) {
                final VillagerRequestPolicy.Refusal refused = reading.refusal().orElseThrow();
                return ApiResult.failure(refused.outcome(), refused.code(), refused.message());
            }
            return read.apply(view, this.storeTrader(seller, reading, view.villageKey()), reading.village().orElseThrow());
        });
    }

    /**
     * The store as the pricing rule reads it: what it spares, at the seller's shrewdness; hungry while anyone of its village
     * is, so it sells no food then (Minds, as director, 2026-11-15, under the maintainer's "A starving villager should value food over
     * emeralds or other items in a trade or deal").
     */
    VillagerTradeAppraiser.Trader storeTrader(final VillagerTradeAppraiser.Trader seller, final VillagerStoreStock.Reading reading,
        final String village) {
        return new VillagerTradeAppraiser.Trader(seller.professionId(), reading.spare(), reading.foodFloor(), seller.shrewdness(),
            VillagerTradeAppraiser.Source.STORE, seller.toward(),
            this.villageHungry.test(village) ? VillagerTradeAppraiser.Hunger.KEEPS_FOOD : VillagerTradeAppraiser.Hunger.FED);
    }

    /**
     * @param hungry whether a resident is hungry now (food at six or less, or at the edge)
     * @param villageHungry whether anyone of a village is hungry now
     */
    void hungry(final java.util.function.Predicate<ActorId> hungry, final java.util.function.Predicate<String> villageHungry) {
        this.hungry = Objects.requireNonNull(hungry, "hungry");
        this.villageHungry = Objects.requireNonNull(villageHungry, "villageHungry");
    }

    /** A read of a village's store as a trader. */
    @FunctionalInterface
    private interface StoreRead<T> {
        ApiResult<T> apply(VillagerResidentView view, VillagerTradeAppraiser.Trader store, VillagerReliefRule.Village village);
    }

    private <T> ApiResult<T> priced(
        final ActorId actorId,
        final UUID playerId,
        final java.util.function.BiFunction<VillagerResidentView, VillagerTradeAppraiser.Trader, ApiResult<T>> read
    ) {
        final ApiResult<VillagerResidentActivity> current = this.activity.activity(actorId);
        final VillagerResidentView view = this.capture.get().byActor(actorId).orElse(null);
        if (current.value().isEmpty() || view == null) {
            return ApiResult.failure(current.outcome() == ApiOutcome.SUCCESS ? ApiOutcome.UNAVAILABLE : current.outcome(),
                current.value().isEmpty() ? current.code() : "resident_not_observed", "The resident is not observed now.");
        }
        if (this.players.apply(playerId).isEmpty()) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "player_not_online", "The player is not online.");
        }
        return read.apply(view, this.trader(view.actorId(), view.resident().identityId(), view, playerId));
    }

    /**
     * The resident as the pricing rule reads it toward a player: role, Core inventory, food floor, shrewdness, and how it
     * stands toward the player (API 3.8).
     */
    VillagerTradeAppraiser.Trader trader(final ActorId actorId, final UUID identityId, final VillagerResidentView view, final UUID playerId) {
        final VillagerDispositions character = this.dispositions.apply(identityId);
        return new VillagerTradeAppraiser.Trader(
            view.professionId(),
            this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of()),
            VillagerDispositionEffects.playerFoodFloor(character.value(VillagerDisposition.GENEROSITY)),
            character.value(VillagerDisposition.SHREWDNESS),
            VillagerTradeAppraiser.Source.POCKETS,
            this.standings.towardPlayer(identityId, playerId),
            // A hungry resident keeps its food and pays more for food; the trade is submitted to Core as not counted, so the
            // premium moves no value (Core API 3.10; villagers-review on the design, 1).
            this.hungry.test(actorId) ? VillagerTradeAppraiser.Hunger.PAYS_FOR_FOOD : VillagerTradeAppraiser.Hunger.FED
        ).buyingFor(this.villageNeeds.apply(view));
    }

    /**
     * @param needs the village needs a resident buys from a player beyond its role's, at the need factor: the logs its
     *     village waits on while it has no forester (the log trade with "Villages and players")
     */
    void villageNeeds(final Function<VillagerResidentView, List<VillagerWish>> needs) {
        this.villageNeeds = Objects.requireNonNull(needs, "needs");
    }

    /** @param standings whom each character likes and dislikes, which scales its ask toward a player (API 3.8) */
    void standings(final VillagerStandings standings) {
        this.standings = Objects.requireNonNull(standings, "standings");
    }
}
