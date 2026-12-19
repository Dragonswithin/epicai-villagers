package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.trade.ExchangeEconomy;
import ai.epic.core.api.trade.PlayerMerchantWindow;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.api.VillagerMerchantReceipt;
import ai.epic.villagers.api.VillagerTradeQuote;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Opens one judged personal sale or a funded, component-bound village store sale. The server-thread request desk supplies the
 * current parties, quote and original-price market treatment. Core installs the native
 * single-recipe window, checks a manual picker’s original hold at installation and result, suppresses vanilla settlement and reports the original result click,
 * physical bill and output. This owner recovers that claim from its original receipt, including
 * after restart. Core independently handles returned deposits, market evidence and completed
 * exchange history. This class never transfers items or creates replacement transactions.
 */
final class VillagerMerchantWindows {
    /** Live owner facts for one proposal, read again before the first physical setter. */
    record Judged(VillagerNativeWindowAuthority.Resident resident, VillagerTradeQuote quote, ExchangeEconomy economy) {}

    /** Real Core ingress and owner-scoped journal read, both completing on the server thread. */
    interface Native {
        CompletionStage<ApiResult<PlayerMerchantWindow.Receipt>> open(PlayerMerchantWindow.Offer offer,
            ExchangeEconomy economy, PlayerMerchantWindow.Authority policy);
        default CompletionStage<ApiResult<PlayerMerchantWindow.Receipt>> openStore(PlayerMerchantWindow.Offer offer,
                ExchangeEconomy economy, String component, PlayerMerchantWindow.Authority policy) {
            return CompletableFuture.completedFuture(ApiResult.failure(ApiOutcome.UNAVAILABLE,"store_window_unavailable",
                "A component-bound store window is unavailable."));
        }
        CompletionStage<ApiResult<PlayerMerchantWindow.Receipt>> receipt(UUID session);
    }

    private final VillagerPlayerItemAuthority authority;
    private final VillagerNativeWindowAuthority windows;
    private final Function<VillagerResidentRequest, Optional<Judged>> judge;
    private final Native core;
    private final VillagerRuntimeHost.WindowDelivery<VillagerMerchantReceipt> delivery;
    private final Supplier<Instant> clock;
    private final VillagerWindowReceipts<PlayerMerchantWindow.Receipt> receipts;
    private boolean active = true;

    VillagerMerchantWindows(VillagerPlayerItemAuthority authority, Function<VillagerResidentRequest, Optional<Judged>> judge,
                            Native core, Supplier<Instant> clock, VillagerRuntimeHost.WindowDelivery<VillagerMerchantReceipt> delivery) {
        this.authority = authority;
        this.windows = new VillagerNativeWindowAuthority(authority, clock);
        this.judge = judge;
        this.core = core;
        this.delivery = delivery;
        this.clock = clock;
        this.receipts = new VillagerWindowReceipts<>(authority, VillagerPlayerItemAuthority.Act.MERCHANT_RESULT,
            clock, core::receipt, this::reconcile);
    }

    boolean mayOpen(UUID character, UUID player) { return receipts.mayOpen(character, player); }

    CompletionStage<ApiResult<UUID>> open(VillagerResidentRequest request) {
        return open(request, () -> true);
    }

    CompletionStage<ApiResult<UUID>> open(VillagerResidentRequest request, java.util.function.BooleanSupplier visitCurrent) {
        if (!visitCurrent.getAsBoolean() || !(request.action() instanceof VillagerRequestAction.Trade) || !mayOpen(request.identityId(), request.playerId())) {
            return CompletableFuture.completedFuture(unavailable());
        }
        var current = judge.apply(request).orElse(null);
        if (current == null) { return CompletableFuture.completedFuture(unavailable()); }
        var verdict = VillagerMerchantTerms.judge(request, current.quote());
        if (verdict.recipe().isEmpty()) {
            return CompletableFuture.completedFuture(ApiResult.failure(ApiOutcome.CONFLICT, verdict.code(), "The resident declines these terms."));
        }
        final UUID session = UUID.randomUUID();
        final Instant expiry = clock.get().plusSeconds(VillagerRequestService.MAX_APPROVAL_SECONDS);
        final var resident = current.resident();
        try {
            if (windows.prepareMerchant(session, resident, request, current.quote(), expiry).isEmpty()) {
                return CompletableFuture.completedFuture(unavailable());
            }
        } catch (IOException unreadable) {
            return CompletableFuture.completedFuture(unavailable());
        }
        var recipe = verdict.recipe().orElseThrow();
        var offer = new PlayerMerchantWindow.Offer(VillagerOwnership.PLUGIN_KEY, session, resident.actor(), resident.character(),
            resident.body(), resident.world(), resident.worldKey(), request.playerId(), expiry,
            "Trade with resident", recipe.inputs(), recipe.output());
        return install(offer,request,current,Optional.empty(),() -> visitCurrent.getAsBoolean() ? judge.apply(request) : Optional.empty());
    }

    /** Installs one already authorized and fully funded store lot under its original persisted session. */
    CompletionStage<ApiResult<UUID>> openStore(VillagerStoreSaleOrders.Plan plan, String component,
                                                Supplier<Optional<Judged>> rejudge) throws IOException {
        var request = VillagerMerchantTerms.decode(plan.intent().exactTerms());
        var current = rejudge.get().orElse(null);
        if (current == null || plan.economy() != current.economy()
                || !current.resident().matches(plan.intent())
                || !VillagerMerchantTerms.JUDGED.equals(VillagerMerchantTerms.rejudge(plan.intent(),request,current.quote(),
                    current.resident().body(),current.resident().world(),current.resident().worldKey(),clock.get()))) {
            return CompletableFuture.completedFuture(unavailable());
        }
        return install(plan.cargo().offer(),request,current,Optional.of(component),rejudge);
    }

    private CompletionStage<ApiResult<UUID>> install(PlayerMerchantWindow.Offer offer, VillagerResidentRequest request,
            Judged current, Optional<String> component, Supplier<Optional<Judged>> rejudge) {
        var resident = current.resident();
        var session = offer.session();
        var expiry = offer.expiresAt();
        var policy = new PlayerMerchantWindow.Authority() {
            private Optional<Judged> fresh(PlayerMerchantWindow.Offer checked) {
                if (!active || !offer.equals(checked) || !clock.get().isBefore(expiry)) { return Optional.empty(); }
                var entry = authority.get(session).orElse(null);
                if (entry == null || (entry.state() != VillagerPlayerItemAuthority.State.OPEN
                        && entry.state() != VillagerPlayerItemAuthority.State.CLAIMED)) { return Optional.empty(); }
                var latest = rejudge.get().orElse(null);
                if (latest == null || !resident.equals(latest.resident()) || current.economy() != latest.economy()) {
                    return Optional.empty();
                }
                try {
                    return VillagerMerchantTerms.JUDGED.equals(VillagerMerchantTerms.rejudge(entry.intent(), request,
                        latest.quote(), resident.body(), resident.world(), resident.worldKey(), clock.get()))
                        ? Optional.of(latest) : Optional.empty();
                } catch (IOException unreadable) { return Optional.empty(); }
            }
            public boolean current(PlayerMerchantWindow.Offer checked) { return fresh(checked).isPresent(); }
            public boolean authorize(PlayerMerchantWindow.Offer checked, UUID take) {
                var latest = fresh(checked).orElse(null);
                if (latest == null) { return false; }
                try {
                    return windows.merchantResult(session, take, checked.player(), resident, request, latest.quote());
                } catch (IOException unreadable) { return false; }
            }
        };
        receipts.watch(session);
        try {
            var installed = component.isPresent() ? core.openStore(offer,current.economy(),component.get(),policy)
                : core.open(offer,current.economy(),policy);
            return installed.thenApply(result -> {
                if (active && result.outcome() == ApiOutcome.SUCCESS && result.value()
                    .filter(r -> r.offer().equals(offer) && r.state() == PlayerMerchantWindow.State.OPEN).isPresent()) {
                    return ApiResult.success(session);
                }
                if (active && !result.succeeded() && result.value().isEmpty()) {
                    authority.abandonUnconsumed(session);
                    return ApiResult.<UUID>failure(result.outcome(), result.code(), result.message());
                }
                return unavailable();
            });
        } catch (RuntimeException uncertain) {
            return CompletableFuture.completedFuture(unavailable());
        }
    }

    private boolean reconcile(UUID session, PlayerMerchantWindow.Receipt result) throws IOException {
        var entry = authority.get(session).orElse(null);
        if (entry == null) { return false; }
        var original = entry.intent();
        var offer = result.offer();
        var resident = new VillagerNativeWindowAuthority.Resident(offer.actor(), offer.character(), offer.body(),
            offer.world(), offer.worldKey());
        if (!session.equals(offer.session()) || !offer.owner().equals(VillagerOwnership.PLUGIN_KEY)
            || !resident.matches(original) || !offer.player().equals(original.player()) || !offer.expiresAt().equals(original.expiresAt())) {
            return false;
        }
        if (result.state() == PlayerMerchantWindow.State.CLOSED) { return authority.abandonUnconsumed(session); }
        if (result.state() != PlayerMerchantWindow.State.SETTLED || result.operation().isEmpty()) { return false; }
        var proposal = VillagerMerchantTerms.decode(original.exactTerms());
        var recipe = VillagerMerchantTerms.recipe(proposal);
        if (recipe.isEmpty() || !recipe.get().inputs().equals(offer.costs()) || !recipe.get().output().equals(offer.output())) {
            return false;
        }
        UUID take = result.operation().get();
        if (entry.evidence().filter(e -> e.act() == VillagerPlayerItemAuthority.Act.MERCHANT_RESULT
                && e.event().equals(take) && e.player().equals(offer.player())).isEmpty()) { return false; }
        // Persist the same positive two-sided facts independently from any later excess return.
        delivery.append(new VillagerMerchantReceipt(take, session, offer.player(), offer.actor(), offer.character(),
            offer.body(), offer.world(), result.settledAt().orElseThrow(), offer.costs(), offer.output(),
            proposal.action() instanceof VillagerRequestAction.SellFromStore ? VillagerMerchantReceipt.StockSource.VILLAGE_STORE
                : VillagerMerchantReceipt.StockSource.RESIDENT_CARRIED));
        return authority.resolveWindow(session, VillagerPlayerItemAuthority.Act.MERCHANT_RESULT, result.operation().get());
    }

    void tick() { receipts.tick(); }
    void close() { active = false; receipts.close(); }

    private static ApiResult<UUID> unavailable() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "merchant_unavailable", "The resident's merchant window is unavailable.");
    }
}
