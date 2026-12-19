package ai.epic.villagers.api;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * One request to hold a resident in place for a conversation.
 *
 * <p>When {@link #focusEntityId()} names a live entity (since Villagers API 1.1), the resident
 * turns to face it once its route has stopped and keeps facing it, following it as it moves,
 * until the hold ends; Core's survival reflexes still take the body when they must.</p>
 *
 * @param holder the consumer plugin that will release the hold
 * @param actorId Core actor identity of the resident
 * @param reasonCode stable lowercase code such as {@code player_dialogue}, 1..48 of
 *     {@code [a-z0-9][a-z0-9_-]*}, kept for operator diagnostics
 * @param maxTicks server ticks before the hold expires on its own, 1 to
 *     {@link VillagerEngagementService#MAX_ENGAGEMENT_TICKS}
 * @param focusEntityId the entity the resident faces while held, typically the speaking
 *     player; empty leaves the resident's facing alone
 */
public record VillagerEngagementRequest(
    PluginKey holder,
    ActorId actorId,
    String reasonCode,
    int maxTicks,
    Optional<UUID> focusEntityId
) {
    private static final Pattern REASON = Pattern.compile("[a-z0-9][a-z0-9_-]{0,47}");

    /**
     * A hold that leaves the resident's facing alone, as Villagers API 1.0 defined it.
     *
     * @param holder the consumer plugin that will release the hold
     * @param actorId Core actor identity of the resident
     * @param reasonCode stable lowercase reason code
     * @param maxTicks server ticks before the hold expires on its own
     */
    public VillagerEngagementRequest(
        final PluginKey holder,
        final ActorId actorId,
        final String reasonCode,
        final int maxTicks
    ) {
        this(holder, actorId, reasonCode, maxTicks, Optional.empty());
    }

    /** Validates every component. */
    public VillagerEngagementRequest {
        Objects.requireNonNull(holder, "holder");
        focusEntityId = focusEntityId == null ? Optional.empty() : focusEntityId;
        Objects.requireNonNull(actorId, "actorId");
        if (reasonCode == null || !REASON.matcher(reasonCode).matches()) {
            throw new IllegalArgumentException(
                "Engagement reason must be 1-48 lowercase safe characters."
            );
        }
        if (maxTicks < 1 || maxTicks > VillagerEngagementService.MAX_ENGAGEMENT_TICKS) {
            throw new IllegalArgumentException(
                "Engagement duration must be between 1 and "
                    + VillagerEngagementService.MAX_ENGAGEMENT_TICKS + " ticks."
            );
        }
    }
}
