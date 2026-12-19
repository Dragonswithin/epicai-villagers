package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * One private deed for items a player actually gave the original resident through a gift window.
 * The operation identifies the Core transfer across retries. The close event and session identify
 * its original authorization. Delivered counts are grouped by item for the recipient's memory.
 * Native components, undelivered items and any pending return stay in Core's custody record.
 *
 * @param operationId original physical transfer
 * @param sessionId original Villagers gift session
 * @param closeEventId original closing player's native act
 * @param playerId originating player
 * @param actorId receiving actor at acceptance
 * @param identityId receiving resident character at acceptance
 * @param bodyId bound physical body at acceptance
 * @param worldId original world
 * @param acceptedAt timestamp of the confirmed transfer
 * @param delivered quantities actually received by the resident
 */
public record VillagerGiftReceipt(UUID operationId, UUID sessionId, UUID closeEventId, UUID playerId,
                                ActorId actorId, UUID identityId, UUID bodyId, UUID worldId,
                                Instant acceptedAt, List<ExchangeLine> delivered) {
    /** Copies exact positive quantities in a stable order for replay and conflict checks. */
    public VillagerGiftReceipt {
        Objects.requireNonNull(operationId);
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(closeEventId);
        Objects.requireNonNull(playerId);
        Objects.requireNonNull(actorId);
        Objects.requireNonNull(identityId);
        Objects.requireNonNull(bodyId);
        Objects.requireNonNull(worldId);
        Objects.requireNonNull(acceptedAt);
        delivered = quantities(delivered);
    }

    static List<ExchangeLine> quantities(List<ExchangeLine> delivered) {
        final var totals = new TreeMap<ItemKey, Integer>(Comparator.comparing(ItemKey::value));
        for (ExchangeLine line : delivered) {
            if (line.amount() <= 0) {
                throw new IllegalArgumentException("A delivered gift quantity must be positive.");
            }
            totals.merge(line.item(), line.amount(), Math::addExact);
        }
        if (totals.isEmpty()) {
            throw new IllegalArgumentException("A gift deed requires delivered items.");
        }
        return totals.entrySet().stream().map(entry -> new ExchangeLine(entry.getKey(), entry.getValue())).toList();
    }
}
