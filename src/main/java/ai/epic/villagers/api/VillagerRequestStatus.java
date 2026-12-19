package ai.epic.villagers.api;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.trade.ExchangeRequestId;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Immutable state of one resident request (since Villagers API 2.3).
 *
 * <p>{@link #outcomeCode()} is a stable lowercase code: while live it says what the resident is
 * doing ({@code accepted}, {@code walking}, {@code following}, {@code standing},
 * {@code exchanging}, {@code fighting}, {@code defending}, {@code waiting_for_reflex},
 * {@code exchange_committing}); once terminal it says why the request ended. The codes are listed
 * in {@code docs/consumer-api.md}; a Core code passes through unchanged where Core ended the work
 * (for example {@code exchange_failed_<detail>} from Core's exchange).</p>
 *
 * @param requestId request identity
 * @param holder the consumer plugin that asked
 * @param actorId the resident's Core actor
 * @param identityId the character the request was for
 * @param playerId the player the resident acts for
 * @param kind what was asked
 * @param state lifecycle state
 * @param outcomeCode what the resident is doing, or why the request ended
 * @param exchangeId Core's exchange request for an item request, once submitted
 * @param submittedTick server tick Villagers accepted the request
 * @param expiresTick server tick at which the request ends on its own
 * @param groundPickup original Core ground movement for a completed physical gift
 * @param endedTick server tick the request ended, empty while live
 */
public record VillagerRequestStatus(
    VillagerRequestId requestId,
    PluginKey holder,
    ActorId actorId,
    UUID identityId,
    UUID playerId,
    VillagerRequestKind kind,
    VillagerRequestState state,
    String outcomeCode,
    Optional<ExchangeRequestId> exchangeId,
    long submittedTick,
    long expiresTick,
    OptionalLong endedTick,
    Optional<VillagerGroundPickup> groundPickup
) {
    private static final Pattern CODE = Pattern.compile("[a-z0-9][a-z0-9_]{0,127}");

    /** Preserves the existing request constructor for navigation, work and inventory exchanges. */
    public VillagerRequestStatus(VillagerRequestId requestId, PluginKey holder, ActorId actorId, UUID identityId,
            UUID playerId, VillagerRequestKind kind, VillagerRequestState state, String outcomeCode,
            Optional<ExchangeRequestId> exchangeId, long submittedTick, long expiresTick, OptionalLong endedTick) {
        this(requestId, holder, actorId, identityId, playerId, kind, state, outcomeCode, exchangeId, submittedTick,
            expiresTick, endedTick, Optional.empty());
    }

    /** Validates every component and the tick ordering. */
    public VillagerRequestStatus {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(holder, "holder");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(identityId, "identityId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(state, "state");
        if (outcomeCode == null || !CODE.matcher(outcomeCode).matches()) {
            throw new IllegalArgumentException("An outcome code is 1-128 lowercase safe characters.");
        }
        exchangeId = exchangeId == null ? Optional.empty() : exchangeId;
        endedTick = endedTick == null ? OptionalLong.empty() : endedTick;
        Objects.requireNonNull(groundPickup, "groundPickup");
        if (groundPickup.isPresent() != "ground_gift_received".equals(outcomeCode)
            || (groundPickup.isPresent() && (kind != VillagerRequestKind.TAKE
                || state != VillagerRequestState.COMPLETED || exchangeId.isPresent()))) {
            throw new IllegalArgumentException("A completed ground gift requires its original pickup receipt.");
        }
        if (expiresTick < submittedTick) {
            throw new IllegalArgumentException("A request cannot expire before it was submitted.");
        }
        if (state.terminal() != endedTick.isPresent()) {
            throw new IllegalArgumentException("Exactly a terminal request carries its end tick.");
        }
    }

    /** @return whether the request is still live */
    public boolean live() {
        return !this.state.terminal();
    }
}
