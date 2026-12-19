package ai.epic.villagers.api;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
/** V-issued immutable commissioned-work offer; opening/presenting it moves nothing. */
public record VillagerPlayerOffer(UUID offerId,VillagerResidentRequest request,Instant expiresAt) {
    /** Requires the full exact action/price and original absolute expiry. */
    public VillagerPlayerOffer { Objects.requireNonNull(offerId);Objects.requireNonNull(request);Objects.requireNonNull(expiresAt); }
}
