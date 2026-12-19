package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.PlayerGiftWindow;
import ai.epic.villagers.api.VillagerGiftReceipt;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Joins actual Villagers one-use SQLite authority to Core's immutable gift interface, including cold original receipts. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerGiftWindowsTest {
    private final UUID player = UUID.randomUUID();
    private final UUID close = UUID.randomUUID();
    private final Instant accepted = Instant.parse("2026-11-18T12:34:50.651Z");
    private Instant clock = accepted.minusSeconds(7);
    private final VillagerNativeWindowAuthority.Resident resident = new VillagerNativeWindowAuthority.Resident(
        ActorId.random(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "minecraft:overworld");
    private final ItemKey apples = new ItemKey("minecraft:apple");
    private final List<VillagerGiftReceipt> deeds = new ArrayList<>();
    private final FakeWindow nativeWindow = new FakeWindow();
    private boolean available = true;

    /** Records original submissions and supplies separately driven opening and settlement observations. */
    private static final class FakeWindow implements VillagerGiftWindows.Native {
        PlayerGiftWindow.Offer offer;
        PlayerGiftWindow.Authority authority;
        final CompletableFuture<ApiResult<PlayerGiftWindow.Receipt>> installed = new CompletableFuture<>();
        PlayerGiftWindow.Receipt status;
        int opens;
        int reads;

        public CompletionStage<ApiResult<PlayerGiftWindow.Receipt>> open(PlayerGiftWindow.Offer offer, PlayerGiftWindow.Authority authority) {
            this.offer = offer;
            this.authority = authority;
            this.opens++;
            assertTrue(authority.current(offer));
            return installed;
        }

        public CompletionStage<ApiResult<PlayerGiftWindow.Receipt>> receipt(UUID session) {
            reads++;
            assertEquals(offer.session(), session);
            return CompletableFuture.completedFuture(ApiResult.success(status));
        }
    }

    private VillagerGiftWindows owner(VillagerDatabase db, VillagerGiftWindows.Delivery sink) {
        return new VillagerGiftWindows(new VillagerPlayerItemAuthority(db, () -> clock),
            (actor, character, giver) -> available && player.equals(giver) && resident.actor().equals(actor)
                && resident.character().equals(character) ? Optional.of(resident) : Optional.empty(),
            nativeWindow, () -> clock, sink);
    }

    private PlayerGiftWindow.Receipt openReceipt() {
        return new PlayerGiftWindow.Receipt(nativeWindow.offer, PlayerGiftWindow.State.OPEN, Optional.empty(),
            Optional.empty(), Optional.empty(), List.of());
    }

    private void open(VillagerGiftWindows owner) {
        var submitted = owner.open(resident.actor(), resident.character(), player).toCompletableFuture();
        assertFalse(submitted.isDone());
        assertFalse(owner.available(resident.actor(), resident.character(), player));
        assertTrue(nativeWindow.authority.current(nativeWindow.offer));
        nativeWindow.status = openReceipt();
        nativeWindow.installed.complete(ApiResult.success(nativeWindow.status));
        assertEquals(nativeWindow.offer.session(), submitted.join().value().orElseThrow());
        assertEquals(VillagerOwnership.PLUGIN_KEY, nativeWindow.offer.owner());
        assertTrue(deeds.isEmpty());
    }

    private PlayerGiftWindow.Receipt partial(UUID operation) {
        return new PlayerGiftWindow.Receipt(nativeWindow.offer, PlayerGiftWindow.State.RETURN_PENDING,
            Optional.of(operation), Optional.of(UUID.randomUUID()), Optional.of(accepted),
            List.of(new PlayerGiftWindow.Source(0, apples, "2".repeat(64), 5, 2, 1, 2),
                new PlayerGiftWindow.Source(1, apples, "3".repeat(64), 3, 1, 0, 2),
                new PlayerGiftWindow.Source(-1, apples, "1".repeat(64), 12, 0, 0, 12)));
    }

    @Test void retainsTheActualCloseAndPublishesOnlyConfirmedAcceptanceAfterRestart(VillagerDatabase db) {
        var owner = owner(db, deeds::add);
        open(owner);
        assertTrue(nativeWindow.authority.authorize(nativeWindow.offer, close));
        assertTrue(nativeWindow.authority.current(nativeWindow.offer), "Core rechecks current after consuming the act");
        assertFalse(nativeWindow.authority.authorize(nativeWindow.offer, close));
        assertFalse(nativeWindow.authority.authorize(nativeWindow.offer, UUID.randomUUID()));
        owner.close();
        clock = accepted.plusSeconds(3000);
        available = false;
        var recovered = owner(db, deeds::add);
        nativeWindow.status = partial(UUID.randomUUID());
        recovered.tick();
        assertTrue(deeds.isEmpty(), "another physical act must never publish");
        nativeWindow.status = partial(close);
        recovered.tick();
        var d = deeds.getFirst();
        assertEquals(List.of(new ExchangeLine(apples, 3)), d.delivered());
        assertEquals(close, d.operationId());
        assertEquals(nativeWindow.offer.session(), d.sessionId());
        assertEquals(player, d.playerId());
        assertEquals(resident.body(), d.bodyId());
        assertEquals(accepted, d.acceptedAt());
        recovered.tick();
        owner(db, deeds::add).tick();
        assertEquals(1, deeds.size());
        assertEquals(1, nativeWindow.opens);
        assertEquals(VillagerPlayerItemAuthority.State.RESOLVED,
            new VillagerPlayerItemAuthority(db, () -> clock).get(d.sessionId()).orElseThrow().state());
    }

    @Test void emptyOrMechanicalReturnCannotAuthorizeGift(VillagerDatabase db) {
        var owner = owner(db, deeds::add);
        open(owner);
        available = false;
        assertFalse(nativeWindow.authority.authorize(nativeWindow.offer, close));
        nativeWindow.status = new PlayerGiftWindow.Receipt(nativeWindow.offer, PlayerGiftWindow.State.SETTLED, Optional.of(close),
            Optional.empty(), Optional.empty(), List.of());
        owner.tick();
        available = true;
        assertTrue(owner.available(resident.actor(), resident.character(), player));
        assertTrue(deeds.isEmpty());
        assertFalse(nativeWindow.authority.current(nativeWindow.offer));
    }

    @Test void changingPartiesAndExpiryRevokeConsentAndReviewRemainsUnresolved(VillagerDatabase db) {
        var owner = owner(db, deeds::add);
        open(owner);
        var o = nativeWindow.offer;
        var changed = new PlayerGiftWindow.Offer(o.owner(), o.session(), o.actor(), o.character(), UUID.randomUUID(),
            o.world(), o.worldKey(), o.player(), o.expiresAt(), o.title());
        assertFalse(nativeWindow.authority.current(changed));
        assertFalse(nativeWindow.authority.authorize(changed, close));
        assertTrue(nativeWindow.authority.authorize(o, close));
        clock = o.expiresAt();
        assertFalse(nativeWindow.authority.current(o));
        nativeWindow.status = new PlayerGiftWindow.Receipt(o, PlayerGiftWindow.State.REVIEW, Optional.of(close), Optional.empty(), Optional.empty(), List.of());
        owner.tick();
        assertTrue(deeds.isEmpty());
        assertFalse(owner.available(resident.actor(), resident.character(), player));
    }

    @Test void failedPrivatePublicationRetriesOnlyTheOriginalReceipt(VillagerDatabase db) {
        int[] attempts = {0};
        var owner = owner(db, deed -> {
            if (++attempts[0] == 1) { throw new IOException("unconfirmed original journal"); }
            deeds.add(deed);
        });
        open(owner);
        assertTrue(nativeWindow.authority.authorize(nativeWindow.offer, close));
        nativeWindow.status = partial(close);
        owner.tick();
        assertTrue(deeds.isEmpty());
        owner.tick();
        owner.tick();
        assertEquals(1, nativeWindow.opens);
        assertEquals(1, deeds.size());
        assertEquals(2, attempts[0]);
    }

    @Test void fullyReturnedOriginalReleasesTheClaimWithoutAGiftDeed(VillagerDatabase db) {
        var owner = owner(db, deeds::add);
        open(owner);
        assertTrue(nativeWindow.authority.authorize(nativeWindow.offer, close));
        nativeWindow.status = new PlayerGiftWindow.Receipt(nativeWindow.offer, PlayerGiftWindow.State.SETTLED,
            Optional.of(close), Optional.empty(), Optional.empty(), List.of(
                new PlayerGiftWindow.Source(0, apples, "b".repeat(64), 3, 0, 3, 0)));
        owner.tick();
        assertTrue(deeds.isEmpty());
        assertTrue(owner.available(resident.actor(), resident.character(), player));
        assertEquals(VillagerPlayerItemAuthority.State.RESOLVED, new VillagerPlayerItemAuthority(db, () -> clock)
            .get(nativeWindow.offer.session()).orElseThrow().state());
    }

    @Test void queuedOrForeignWindowNeverReportsOpened(VillagerDatabase db) {
        var owner = owner(db, deeds::add);
        var submitted = owner.open(resident.actor(), resident.character(), player).toCompletableFuture();
        nativeWindow.installed.complete(ApiResult.accepted(openReceipt()));
        assertTrue(submitted.join().value().isEmpty());
        assertTrue(deeds.isEmpty());
        assertEquals(1, nativeWindow.opens);
    }
}
