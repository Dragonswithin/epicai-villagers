package ai.epic.villagers.service;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerEventSubscription;
import ai.epic.villagers.api.VillagerPriceList;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerRequestListener;
import ai.epic.villagers.api.VillagerRequestOffer;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.api.VillagerRequestStatus;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.api.VillagerTradeQuote;
import ai.epic.villagers.runtime.VillagerRequestRegistry;
import ai.epic.villagers.runtime.VillagerResidentRequests;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Public resident request service (Villagers API 2.3): checks the thread, the arguments, and that
 * the runtime is running, then hands submissions, cancels and offers to the runtime's
 * {@link VillagerResidentRequests}, which judges and records them, and quotes and price lists to its
 * {@link ai.epic.villagers.runtime.VillagerRequestQuotes}, which judge by the same rules. Quotes and price lists
 * (since 2.11), the store's (since 3.4), a crafter's (since 3.5), a hire's (since 3.6), a planting's (since 3.7) and a placing's (since 3.9), are for {@link VillagerDispositionService#HOLDER} only
 * ({@code holder_not_allowed}).
 *
 * <p>A public trade quote passes through {@link VillagerQuoteRefusalLever}, an operator's test lever that changes
 * nothing unless the operator set it.</p>
 *
 * <p>Status reads and listener subscriptions go straight to the {@link VillagerRequestRegistry} the
 * plugin composes before the runtime host, so a consumer may subscribe as soon as the service is
 * registered. The runtime side is resolved on each call because the host is composed after this
 * service is registered and is absent while it failed to start.</p>
 */
public final class DefaultVillagerRequestService implements VillagerRequestService {
    private final VillagerRequestRegistry registry;
    private final Supplier<Optional<VillagerResidentRequests>> desk;
    private final BooleanSupplier serverThread;
    private final VillagerQuoteRefusalLever refusalLever;

    /**
     * Creates the service.
     *
     * @param registry request state shared with the runtime host
     * @param desk the runtime's request desk, empty until the host is running
     * @param serverThread reports whether the caller is on the server thread
     */
    public DefaultVillagerRequestService(
        final VillagerRequestRegistry registry,
        final Supplier<Optional<VillagerResidentRequests>> desk,
        final BooleanSupplier serverThread
    ) {
        this(registry, desk, serverThread, new VillagerQuoteRefusalLever());
    }

    /**
     * Creates the service with the operator's quote test lever the plugin's command sets.
     *
     * @param registry request state shared with the runtime host
     * @param desk the runtime's request desk, empty until the host is running
     * @param serverThread reports whether the caller is on the server thread
     * @param refusalLever the lever every public trade quote passes through
     */
    public DefaultVillagerRequestService(
        final VillagerRequestRegistry registry,
        final Supplier<Optional<VillagerResidentRequests>> desk,
        final BooleanSupplier serverThread,
        final VillagerQuoteRefusalLever refusalLever
    ) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.desk = Objects.requireNonNull(desk, "desk");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.refusalLever = Objects.requireNonNull(refusalLever, "refusalLever");
    }

    @Override
    public ApiResult<Boolean> giftAvailable(PluginKey holder, ActorId actor, UUID character, UUID player) {
        var desk = giftDesk(holder, actor, character, player);
        return desk.value().isEmpty() ? ApiResult.failure(desk.outcome(), desk.code(), desk.message())
            : ApiResult.success(desk.value().get().giftAvailable(actor, character, player));
    }

    @Override
    public java.util.concurrent.CompletionStage<ApiResult<UUID>> openGift(PluginKey holder, ActorId actor, UUID character, UUID player) {
        var desk = giftDesk(holder, actor, character, player);
        if (desk.value().isEmpty()) {
            return java.util.concurrent.CompletableFuture.completedFuture(ApiResult.failure(desk.outcome(), desk.code(), desk.message()));
        }
        return desk.value().get().openGift(actor, character, player);
    }

    @Override
    public java.util.concurrent.CompletionStage<ApiResult<UUID>> openMerchant(VillagerResidentRequest request) {
        if (request == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(
                ApiResult.failure(ApiOutcome.INVALID, "request_required", "An exact goods proposal is required."));
        }
        var ready = this.priced(request.holder(), ApiResult::success);
        if (ready.value().isEmpty()) {
            return java.util.concurrent.CompletableFuture.completedFuture(ApiResult.failure(ready.outcome(), ready.code(), ready.message()));
        }
        return ready.value().orElseThrow().openMerchant(request);
    }

    private ApiResult<VillagerResidentRequests> giftDesk(PluginKey holder, ActorId actor, UUID character, UUID player) {
        if (!serverThread.getAsBoolean()) { return offThread(); }
        if (!VillagerDispositionService.HOLDER.equals(holder)) {
            return ApiResult.failure(ApiOutcome.UNAUTHORIZED, "holder_not_allowed", "Only Minds may request a native gift window.");
        }
        if (actor == null || character == null || player == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "gift_parties_required", "Actor, character and player are required.");
        }
        return onDesk(ApiResult::success);
    }

    @Override
    public ApiResult<VillagerRequestId> submit(final VillagerResidentRequest request) {
        if (request == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "request_required", "A request is required.");
        }
        return this.onDesk(desk -> desk.submit(request));
    }

    @Override
    public ApiResult<ai.epic.villagers.api.VillagerPlayerOffer> prepareApproval(VillagerResidentRequest request) {
        if(request==null){return ApiResult.failure(ApiOutcome.INVALID,"request_required","An exact request is required.");}
        return this.priced(request.holder(),desk->desk.prepareApproval(request));
    }
    @Override
    public ApiResult<ai.epic.villagers.api.VillagerPlayerOffer> prepareGiftApproval(VillagerResidentRequest request) {
        if (request == null) { return ApiResult.failure(ApiOutcome.INVALID, "request_required", "An exact gift is required."); }
        return this.priced(request.holder(), desk -> desk.prepareGiftApproval(request));
    }

    @Override
    public ApiResult<Boolean> withdrawGiftApproval(PluginKey holder, UUID offerId, UUID playerId) {
        if (holder == null || offerId == null || playerId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "approval_arguments_required", "Original holder, offer and player are required.");
        }
        return this.priced(holder, desk -> desk.withdrawGiftApproval(holder, offerId, playerId));
    }

    @Override
    public ApiResult<ai.epic.villagers.api.VillagerPlayerApproval> decideApproval(PluginKey holder,UUID offer,UUID player,ai.epic.villagers.api.VillagerPlayerDecision decision) {
        if(holder==null||offer==null||player==null||decision==null){return ApiResult.failure(ApiOutcome.INVALID,"approval_arguments_required","Holder, offer, player and choice are required.");}
        return this.priced(holder,desk->desk.decideApproval(holder,offer,player,decision));
    }
    @Override
    public ApiResult<ai.epic.villagers.api.VillagerPlayerApproval> approval(PluginKey holder,UUID offer,UUID player) {
        if(holder==null||offer==null||player==null){return ApiResult.failure(ApiOutcome.INVALID,"approval_arguments_required","Holder, offer and player are required.");}
        return this.priced(holder,desk->desk.approval(holder,offer,player));
    }

    @Override
    public ApiResult<VillagerRequestStatus> status(final VillagerRequestId requestId) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (requestId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "request_id_required", "A request id is required.");
        }
        return this.registry.status(requestId)
            .map(ApiResult::success)
            .orElseGet(() -> ApiResult.failure(ApiOutcome.NOT_FOUND, "request_not_found", "No such request is known."));
    }

    @Override
    public ApiResult<VillagerRequestStatus> cancel(final PluginKey holder, final VillagerRequestId requestId) {
        if (holder == null || requestId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "cancel_arguments_required", "Holder and request id are required.");
        }
        return this.onDesk(desk -> desk.cancel(holder, requestId));
    }

    @Override
    public ApiResult<VillagerRequestOffer> offer(final PluginKey holder, final ActorId actorId, final UUID playerId) {
        if (holder == null || actorId == null || playerId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "offer_arguments_required", "Holder, actor and player are required.");
        }
        return this.onDesk(desk -> desk.offer(holder, actorId, playerId));
    }

    @Override
    public ApiResult<VillagerTradeQuote> quote(
        final PluginKey holder,
        final ActorId actorId,
        final UUID playerId,
        final List<ExchangeLine> residentGives,
        final List<ExchangeLine> playerGives
    ) {
        if (holder == null || actorId == null || playerId == null || residentGives == null || playerGives == null
            || residentGives.stream().anyMatch(Objects::isNull) || playerGives.stream().anyMatch(Objects::isNull)) {
            return ApiResult.failure(ApiOutcome.INVALID, "quote_arguments_required", "Holder, actor, player and both sides are required.");
        }
        if (residentGives.isEmpty() && playerGives.isEmpty()) {
            return ApiResult.failure(ApiOutcome.INVALID, "quote_lines_required", "A quote needs a line on at least one side.");
        }
        final ApiResult<VillagerTradeQuote> judged =
            this.priced(holder, desk -> desk.quotes().quote(actorId, playerId, List.copyOf(residentGives), List.copyOf(playerGives)));
        // An operator's test lever may turn this one public read into a refusal with counter-terms; nothing else reads it.
        return judged.succeeded() && judged.value().isPresent() ? ApiResult.success(this.refusalLever.apply(judged.value().orElseThrow())) : judged;
    }

    @Override
    public ApiResult<VillagerPriceList> prices(final PluginKey holder, final ActorId actorId, final UUID playerId, final ItemKey currency) {
        if (holder == null || actorId == null || playerId == null || currency == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "prices_arguments_required", "Holder, actor, player and currency are required.");
        }
        return this.priced(holder, desk -> desk.quotes().prices(actorId, playerId, currency));
    }

    @Override
    public ApiResult<VillagerPriceList> storePrices(
        final PluginKey holder, final ActorId actorId, final UUID playerId, final ItemKey currency
    ) {
        if (holder == null || actorId == null || playerId == null || currency == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "prices_arguments_required", "Holder, actor, player and currency are required.");
        }
        return this.priced(holder, desk -> desk.quotes().storePrices(actorId, playerId, currency));
    }

    @Override
    public ApiResult<VillagerTradeQuote> storeQuote(
        final PluginKey holder,
        final ActorId actorId,
        final UUID playerId,
        final List<ExchangeLine> storeGives,
        final List<ExchangeLine> playerGives
    ) {
        if (holder == null || actorId == null || playerId == null || storeGives == null || playerGives == null
            || storeGives.stream().anyMatch(Objects::isNull) || playerGives.stream().anyMatch(Objects::isNull)) {
            return ApiResult.failure(ApiOutcome.INVALID, "quote_arguments_required", "Holder, actor, player and both sides are required.");
        }
        if (storeGives.isEmpty() || playerGives.isEmpty()) {
            return ApiResult.failure(ApiOutcome.INVALID, "quote_lines_required", "A store quote needs a line on each side.");
        }
        return this.priced(holder, desk -> desk.quotes().storeQuote(actorId, playerId, List.copyOf(storeGives), List.copyOf(playerGives)));
    }

    @Override
    public ApiResult<ai.epic.villagers.api.VillagerCraftOffer> craftOffer(
        final PluginKey holder, final ActorId actorId, final UUID playerId, final ItemKey currency
    ) {
        if (holder == null || actorId == null || playerId == null || currency == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "prices_arguments_required", "Holder, actor, player and currency are required.");
        }
        return this.priced(holder, desk -> desk.quotes().craftOffer(actorId, playerId, currency));
    }

    @Override
    public ApiResult<VillagerTradeQuote> craftQuote(
        final PluginKey holder, final ActorId actorId, final UUID playerId, final ExchangeLine made, final List<ExchangeLine> playerGives
    ) {
        if (holder == null || actorId == null || playerId == null || made == null || playerGives == null
            || playerGives.stream().anyMatch(Objects::isNull)) {
            return ApiResult.failure(ApiOutcome.INVALID, "quote_arguments_required", "Holder, actor, player, item and the player's side are required.");
        }
        if (playerGives.isEmpty() || made.amount() > ai.epic.villagers.api.VillagerRequestAction.MAX_MADE) {
            return ApiResult.failure(ApiOutcome.INVALID, "quote_lines_required",
                "An order needs the player's side and at most " + ai.epic.villagers.api.VillagerRequestAction.MAX_MADE + " items made.");
        }
        return this.priced(holder, desk -> desk.quotes().craftQuote(actorId, playerId, made, List.copyOf(playerGives)));
    }

    @Override
    public ApiResult<ai.epic.villagers.api.VillagerHireOffer> hireOffer(
        final PluginKey holder, final ActorId actorId, final UUID playerId, final ItemKey currency
    ) {
        if (holder == null || actorId == null || playerId == null || currency == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "prices_arguments_required", "Holder, actor, player and currency are required.");
        }
        return this.priced(holder, desk -> desk.quotes().hireOffer(actorId, playerId, currency));
    }

    @Override
    public ApiResult<VillagerTradeQuote> hireQuote(
        final PluginKey holder, final ActorId actorId, final UUID playerId, final ai.epic.villagers.api.VillagerHireWork work,
        final int ticks, final List<ExchangeLine> playerGives
    ) {
        if (holder == null || actorId == null || playerId == null || work == null || playerGives == null
            || playerGives.stream().anyMatch(Objects::isNull)) {
            return ApiResult.failure(ApiOutcome.INVALID, "quote_arguments_required", "Holder, actor, player, work and pay are required.");
        }
        if (playerGives.isEmpty() || ticks < HIRE_MINUTE_TICKS || ticks > MAX_HIRE_TICKS || ticks % HIRE_MINUTE_TICKS != 0) {
            return ApiResult.failure(ApiOutcome.INVALID, "quote_lines_required",
                "A hire needs pay and a length of whole minutes up to " + MAX_HIRE_TICKS + " ticks.");
        }
        return this.priced(holder, desk -> desk.quotes().hireQuote(actorId, playerId, work, ticks, List.copyOf(playerGives)));
    }

    @Override
    public ApiResult<VillagerTradeQuote> plantQuote(
        final PluginKey holder, final ActorId actorId, final UUID playerId, final ItemKey item, final List<ExchangeLine> playerGives
    ) {
        if (holder == null || actorId == null || playerId == null || item == null || playerGives == null
            || playerGives.stream().anyMatch(Objects::isNull)) {
            return ApiResult.failure(ApiOutcome.INVALID, "quote_arguments_required", "Holder, actor, player, item and the player's side are required.");
        }
        if (playerGives.isEmpty()) {
            return ApiResult.failure(ApiOutcome.INVALID, "quote_lines_required", "A planting needs the player's item or a price.");
        }
        return this.priced(holder, desk -> desk.quotes().plantQuote(actorId, playerId, item, List.copyOf(playerGives)));
    }

    @Override
    public ApiResult<VillagerTradeQuote> placeQuote(final PluginKey holder, final ActorId actorId, final UUID playerId, final ExchangeLine blocks) {
        if (holder == null || actorId == null || playerId == null || blocks == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "quote_arguments_required", "Holder, actor, player and blocks are required.");
        }
        return this.priced(holder, desk -> desk.quotes().placeQuote(actorId, playerId, blocks));
    }

    @Override
    public VillagerEventSubscription subscribe(final VillagerRequestListener listener) {
        return this.registry.subscribe(listener);
    }

    private <T> ApiResult<T> priced(final PluginKey holder, final Function<VillagerResidentRequests, ApiResult<T>> call) {
        if (this.serverThread.getAsBoolean() && !VillagerDispositionService.HOLDER.equals(holder)) {
            return ApiResult.failure(ApiOutcome.UNAUTHORIZED, "holder_not_allowed",
                "Only " + VillagerDispositionService.HOLDER.value() + " may read prices.");
        }
        return this.onDesk(call);
    }

    private <T> ApiResult<T> onDesk(final Function<VillagerResidentRequests, ApiResult<T>> call) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        return this.desk.get().map(call).orElseGet(() -> ApiResult.failure(
            ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started", "The Villagers runtime is not running."
        ));
    }

    private static <T> ApiResult<T> offThread() {
        return ApiResult.failure(
            ApiOutcome.UNAVAILABLE, "server_thread_required", "Villagers requests must be made on the server thread."
        );
    }
}
