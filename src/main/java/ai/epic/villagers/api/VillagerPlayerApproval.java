package ai.epic.villagers.api;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
/** Same-offer decision/recovery evidence; request acceptance is not physical completion. */
public record VillagerPlayerApproval(UUID offerId,State state,Optional<VillagerRequestId> requestId,
    Optional<VillagerRequestStatus> requestStatus,String code) {
    /** Owner evidence lifecycle, not a model-selected outcome. */
    public enum State { OFFERED, SUBMITTED, DECLINED, EXPIRED, REFUSED, REVIEW_REQUIRED }
    /** Validates exact matching request identity when a status is known. */
    public VillagerPlayerApproval {
        Objects.requireNonNull(offerId);Objects.requireNonNull(state);Objects.requireNonNull(requestId);
        Objects.requireNonNull(requestStatus);Objects.requireNonNull(code);
        if(requestStatus.isPresent()&&!requestId.equals(requestStatus.map(VillagerRequestStatus::requestId))) {
            throw new IllegalArgumentException("Approval status must name its original request.");
        }
    }
}
