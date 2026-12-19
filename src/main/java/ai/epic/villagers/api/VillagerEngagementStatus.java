package ai.epic.villagers.api;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Immutable state of one conversation hold.
 *
 * <p>An active hold is {@link #effective()} once no Villagers task moves the resident any more.
 * Until then {@code pendingCode} says what it is finishing (since Villagers API 2.7); the stable
 * codes are listed in {@code docs/consumer-api.md}, "Conversation Holds". Since 2.8 a new hold's
 * code is read when it is accepted, so one on a resident nothing keeps is effective at once.</p>
 *
 * @param engagementId hold identity
 * @param actorId held resident
 * @param holder plugin that owns the hold
 * @param reasonCode reason the holder supplied
 * @param focusEntityId entity the resident faces while held, from the latest request (since
 *     Villagers API 1.1)
 * @param state current lifecycle state
 * @param startedTick server tick the hold began
 * @param expiresTick server tick at which the hold expires unless released first
 * @param pendingCode while the active hold is not yet effective, why (since 2.7); empty once it is,
 *     and on an ended hold
 * @param leaving the end notice Villagers gave the hold, while it stands and after it has ended (since 3.13)
 */
public record VillagerEngagementStatus(
    VillagerEngagementId engagementId,
    ActorId actorId,
    PluginKey holder,
    String reasonCode,
    Optional<UUID> focusEntityId,
    VillagerEngagementState state,
    long startedTick,
    long expiresTick,
    Optional<String> pendingCode,
    Optional<VillagerEngagementLeaving> leaving
) {
    /** Validates every component and the tick ordering. */
    public VillagerEngagementStatus {
        Objects.requireNonNull(engagementId, "engagementId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(holder, "holder");
        Objects.requireNonNull(reasonCode, "reasonCode");
        focusEntityId = focusEntityId == null ? Optional.empty() : focusEntityId;
        Objects.requireNonNull(state, "state");
        if (expiresTick < startedTick) {
            throw new IllegalArgumentException("An engagement cannot expire before it starts.");
        }
        pendingCode = pendingCode == null || state != VillagerEngagementState.ACTIVE ? Optional.empty() : pendingCode;
        leaving = leaving == null ? Optional.empty() : leaving;
    }

    /**
     * @param notice the end notice
     * @return this status with that notice
     */
    public VillagerEngagementStatus withLeaving(final VillagerEngagementLeaving notice) {
        return new VillagerEngagementStatus(this.engagementId, this.actorId, this.holder, this.reasonCode,
            this.focusEntityId, this.state, this.startedTick, this.expiresTick, this.pendingCode, Optional.of(notice));
    }

    /**
     * @param code why the hold is not yet effective, or empty when it is
     * @return this status with that pending code
     */
    public VillagerEngagementStatus withPending(final Optional<String> code) {
        return new VillagerEngagementStatus(this.engagementId, this.actorId, this.holder, this.reasonCode,
            this.focusEntityId, this.state, this.startedTick, this.expiresTick, code, this.leaving);
    }

    /** @return whether the hold is active and the resident has stopped for it (since 2.7) */
    public boolean effective() {
        return this.active() && this.pendingCode.isEmpty();
    }

    /** @return whether the hold is still withholding routes */
    public boolean active() {
        return this.state == VillagerEngagementState.ACTIVE;
    }
}
