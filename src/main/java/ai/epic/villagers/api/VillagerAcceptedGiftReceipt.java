package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.trade.ExchangeLine;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * A private receipt for goods physically received by the original resident. The source identifies
 * the native act that authorized the transfer. The same physical operation always has the same ID
 * and time, including when an offline consumer first reads it after a restart.
 * @param operationId original Core receipt identity
 * @param offerId original window session or accepted free gift offer
 * @param playerId originating player
 * @param actorId original actor
 * @param identityId receiving character
 * @param bodyId native body at acceptance
 * @param worldId original world
 * @param acceptedAt time of the physical transfer
 * @param delivered actual quantities transferred
 * @param source physical transfer mechanism
 * @param windowCloseEvent original native close for a window transfer
 * @param groundPickup original native pickup for an agreed throw
 */
public record VillagerAcceptedGiftReceipt(UUID operationId, UUID offerId, UUID playerId, ActorId actorId,
        UUID identityId, UUID bodyId, UUID worldId, Instant acceptedAt, List<ExchangeLine> delivered,
        Source source, Optional<UUID> windowCloseEvent, Optional<VillagerGroundPickup> groundPickup) {
    /** The physical evidence retained for a transfer. */
    public enum Source { WINDOW_CLOSE, AGREED_GROUND_PICKUP }

    /** Verifies that the original mechanism and transferred quantities match their evidence. */
    public VillagerAcceptedGiftReceipt {
        Objects.requireNonNull(operationId);
        Objects.requireNonNull(offerId);
        Objects.requireNonNull(playerId);
        Objects.requireNonNull(actorId);
        Objects.requireNonNull(identityId);
        Objects.requireNonNull(bodyId);
        Objects.requireNonNull(worldId);
        Objects.requireNonNull(acceptedAt);
        Objects.requireNonNull(source);
        Objects.requireNonNull(windowCloseEvent);
        Objects.requireNonNull(groundPickup);
        delivered = VillagerGiftReceipt.quantities(delivered);
        if (source == Source.WINDOW_CLOSE) {
            if (windowCloseEvent.isEmpty() || groundPickup.isPresent()) {
                throw new IllegalArgumentException("A window gift requires its own close event.");
            }
        } else {
            var pickup = groundPickup.orElseThrow();
            if (windowCloseEvent.isPresent() || !operationId.equals(pickup.receiptId())
                    || !delivered.equals(List.of(new ExchangeLine(pickup.item(),pickup.amount())))) {
                throw new IllegalArgumentException("The gift must match the original ground pickup.");
            }
        }
    }

    /** Preserves every historical window receipt field in the unified private feed. */
    public static VillagerAcceptedGiftReceipt window(VillagerGiftReceipt receipt) {
        return new VillagerAcceptedGiftReceipt(receipt.operationId(),receipt.sessionId(),receipt.playerId(),
            receipt.actorId(),receipt.identityId(),receipt.bodyId(),receipt.worldId(),receipt.acceptedAt(),
            receipt.delivered(),Source.WINDOW_CLOSE,Optional.of(receipt.closeEventId()),Optional.empty());
    }

    /** The original window receipt, available only for goods delivered through a native window. */
    public Optional<VillagerGiftReceipt> windowReceipt() {
        return windowCloseEvent.map(close -> new VillagerGiftReceipt(operationId,offerId,close,playerId,actorId,
            identityId,bodyId,worldId,acceptedAt,delivered));
    }
}
