package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.trade.ExchangeLine;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * An actual resident sale to the original player, recoverable by the private Minds consumer.
 * All items and quantities come from one settled Core result take. Its separate mechanical
 * close and remaining or returned player deposits do not enter the paid bill.
 * @param operationId original Core physical result-take operation
 * @param sessionId original Villagers offer
 * @param playerId authenticated buyer
 * @param actorId original Core seller
 * @param identityId original resident character
 * @param bodyId native body at settlement
 * @param worldId native world of the original sale
 * @param settledAt Core's original confirmed settlement time
 * @param playerPaid exact native bill in displayed input slots
 * @param playerReceived single original result actually delivered
 * @param source owner of the goods sold, from the original Villagers proposal
 */
public record VillagerMerchantReceipt(UUID operationId, UUID sessionId, UUID playerId, ActorId actorId,
        UUID identityId, UUID bodyId, UUID worldId, Instant settledAt, List<ExchangeLine> playerPaid,
        ExchangeLine playerReceived, StockSource source) {
    /** Whose stock the result came from, as retained by the original owner of the sale. */
    public enum StockSource {
        /** The resident sold its own carried items. */ RESIDENT_CARRIED,
        /** The resident sold a confirmed lot withdrawn for the village. */ VILLAGE_STORE
    }

    /** Builds a personal-stock receipt using the API 6.3 binary signature. */
    public VillagerMerchantReceipt(UUID operationId, UUID sessionId, UUID playerId, ActorId actorId, UUID identityId,
            UUID bodyId, UUID worldId, Instant settledAt, List<ExchangeLine> playerPaid, ExchangeLine playerReceived) {
        this(operationId,sessionId,playerId,actorId,identityId,bodyId,worldId,settledAt,playerPaid,playerReceived,
            StockSource.RESIDENT_CARRIED);
    }

    /** Retains a bounded immutable one-recipe bill. */
    public VillagerMerchantReceipt {
        Objects.requireNonNull(operationId); Objects.requireNonNull(sessionId); Objects.requireNonNull(playerId);
        Objects.requireNonNull(actorId); Objects.requireNonNull(identityId); Objects.requireNonNull(bodyId);
        Objects.requireNonNull(worldId); Objects.requireNonNull(settledAt); Objects.requireNonNull(playerReceived); Objects.requireNonNull(source);
        playerPaid = List.copyOf(playerPaid);
        if (playerPaid.isEmpty() || playerPaid.size() > 2) { throw new IllegalArgumentException("Expected one native merchant bill."); }
    }
}
