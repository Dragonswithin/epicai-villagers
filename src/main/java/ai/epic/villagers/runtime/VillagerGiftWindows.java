package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.PlayerGiftWindow;
import ai.epic.villagers.api.VillagerGiftReceipt;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/**
 * Owns Villagers' original gift offers and the private delivery deed derived from Core's
 * physical gift receipts. Core invokes current and authorize on the server thread and returns
 * its immutable results there. Status reads resume after startup from the shared durable
 * player-item authority. No world lookup or new transfer is required to recover a delivery.
 */
final class VillagerGiftWindows {
    /** Reads the present resident's standing and native parties for the two supported openers. */
    interface Parties {
        Optional<VillagerNativeWindowAuthority.Resident> current(ActorId actor, UUID character, UUID player);
    }

    /** Original physical window and receipt operations supplied by Core. */
    interface Native {
        CompletionStage<ApiResult<PlayerGiftWindow.Receipt>> open(PlayerGiftWindow.Offer offer, PlayerGiftWindow.Authority authority);
        CompletionStage<ApiResult<PlayerGiftWindow.Receipt>> receipt(UUID session);
    }

    /** Private journal writer installed by the plugin composition before it admits gifts. */
    interface Delivery { void append(VillagerGiftReceipt receipt) throws IOException; }

    private final VillagerPlayerItemAuthority authority;
    private final VillagerNativeWindowAuthority windows;
    private final Parties parties;
    private final Native core;
    private final Supplier<Instant> clock;
    private final Delivery delivery;
    private final VillagerWindowReceipts<PlayerGiftWindow.Receipt> receipts;
    private boolean active = true;

    VillagerGiftWindows(VillagerPlayerItemAuthority authority, Parties parties, Native core, Supplier<Instant> clock, Delivery delivery) {
        this.authority = authority;
        this.windows = new VillagerNativeWindowAuthority(authority, clock);
        this.parties = parties;
        this.core = core;
        this.clock = clock;
        this.delivery = delivery;
        this.receipts = new VillagerWindowReceipts<>(authority, VillagerPlayerItemAuthority.Act.GIFT_CLOSE,
            clock, core::receipt, this::reconcile);
    }

    boolean available(ActorId actor, UUID character, UUID player) {
        return eligible(actor, character, player).isPresent();
    }

    private Optional<VillagerNativeWindowAuthority.Resident> eligible(ActorId actor, UUID character, UUID player) {
        if (!active || !receipts.mayOpen(character, player)) {
            return Optional.empty();
        }
        return parties.current(actor, character, player);
    }

    CompletionStage<ApiResult<UUID>> open(ActorId actor, UUID character, UUID player) {
        var observed = eligible(actor, character, player);
        if (observed.isEmpty()) { return CompletableFuture.completedFuture(unavailable()); }
        var resident = observed.get();
        UUID session = UUID.randomUUID();
        Instant expires = clock.get().plusSeconds(VillagerRequestService.MAX_APPROVAL_SECONDS);
        if (!windows.prepareGift(session, resident, player, expires)) { return CompletableFuture.completedFuture(unavailable()); }
        var offer = new PlayerGiftWindow.Offer(VillagerOwnership.PLUGIN_KEY, session, actor, character, resident.body(),
            resident.world(), resident.worldKey(), player, expires, "Give items to resident");
        receipts.watch(session);
        var policy = new PlayerGiftWindow.Authority() {
            public boolean current(PlayerGiftWindow.Offer checked) {
                return active && checked.equals(offer) && clock.get().isBefore(expires)
                    && parties.current(actor, character, player).filter(resident::equals).isPresent()
                    && authority.get(session).filter(e -> e.state() == VillagerPlayerItemAuthority.State.OPEN
                        || e.state() == VillagerPlayerItemAuthority.State.CLAIMED).isPresent();
            }
            public boolean authorize(PlayerGiftWindow.Offer checked, UUID event) {
                return current(checked) && windows.giftClose(session, event, player, resident);
            }
        };
        try {
            return core.open(offer, policy).thenApply(result -> {
                if (active && result.outcome() == ApiOutcome.SUCCESS && result.value()
                    .filter(r -> r.offer().equals(offer) && r.state() == PlayerGiftWindow.State.OPEN).isPresent()) {
                    return ApiResult.success(session);
                }
                if (result.value().isEmpty()) {
                    // A refused open can invalidate only an untouched offer. A consumed act still needs its receipt.
                    if (active) { authority.abandonUnconsumed(session); }
                    return ApiResult.<UUID>failure(result.outcome(), result.code(), result.message());
                }
                return unavailable();
            });
        } catch (RuntimeException uncertain) {
            return CompletableFuture.completedFuture(unavailable());
        }
    }

    /** Polls original physical observations within the shared native-window budget. */
    void tick() { receipts.tick(); }

    private boolean reconcile(UUID session, PlayerGiftWindow.Receipt receipt) throws IOException {
        var entry = authority.get(session).orElse(null);
        if (entry == null) { return false; }
        var intent = entry.intent();
        var o = receipt.offer();
        var resident = new VillagerNativeWindowAuthority.Resident(o.actor(), o.character(), o.body(), o.world(), o.worldKey());
        if (!session.equals(o.session()) || !o.owner().equals(VillagerOwnership.PLUGIN_KEY) || !resident.matches(intent)
            || !o.player().equals(intent.player()) || !o.expiresAt().equals(intent.expiresAt())) { return false; }
        if (receipt.state() != PlayerGiftWindow.State.SETTLED && receipt.state() != PlayerGiftWindow.State.RETURN_PENDING) {
            return receipt.state() == PlayerGiftWindow.State.OPEN_REFUSED && authority.abandonUnconsumed(session);
        }
        var accepted = receipt.sources().stream().filter(s -> s.accepted() > 0)
            .map(s -> new ExchangeLine(s.item(), s.accepted())).toList();
        if (entry.state() == VillagerPlayerItemAuthority.State.OPEN) {
            return accepted.isEmpty() && authority.abandonUnconsumed(session);
        }
        if (receipt.operation().isEmpty() || entry.evidence().filter(e -> e.event().equals(receipt.operation().get())).isEmpty()) {
            return false;
        }
        UUID close = receipt.operation().get();
        if (!accepted.isEmpty()) {
            var deed = new VillagerGiftReceipt(close, session, close, o.player(), o.actor(), o.character(), o.body(), o.world(),
                receipt.settledAt().orElseThrow(), accepted);
            if (!windows.matchesGiftClose(deed)) { return false; }
            delivery.append(deed);
        }
        return authority.resolveWindow(session, VillagerPlayerItemAuthority.Act.GIFT_CLOSE, close);
    }

    void close() { active = false; receipts.close(); }

    private static ApiResult<UUID> unavailable() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "gift_window_unavailable", "The resident's gift window is unavailable.");
    }
}
