package ai.epic.villagers.api;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import java.util.Set;
import java.util.UUID;

/**
 * A consumer's line said over a resident's head (since Villagers API 2.10;
 * residents' talk must "show up over the actors head as well as a chat line").
 *
 * <p>The line goes on the resident's EpicAI-Core overhead label, which Villagers owns, for the
 * given ticks; then the resident's usual name label comes back. A newer line replaces the one
 * showing. Saying a line changes no hold, route or facing: in an encounter Villagers already turns
 * the two toward each other. Villagers allows it only while the resident is in an encounter
 * ({@link VillagerEncounterService}) or under the caller's own conversation hold
 * ({@link VillagerEngagementService}), and never over a warning Villagers itself is showing above
 * that resident.</p>
 *
 * <p>Only the original captured UUID audience can see a consumer line. Core23 enforces a
 * default-hidden captured publication with an absolute host-UTC deadline, including late joins,
 * reconnects and restore. V retains exact body/world/revision for conditional cleanup; publication
 * acceptance is not proof any viewer rendered it. The line replaces the name until it ends.
 * Every call is server-thread only; calls answer {@code UNAVAILABLE server_thread_required}
 * off it and {@code UNAVAILABLE villagers_runtime_not_started} while the runtime is not running.</p>
 */
public interface VillagerSpeechService {
    /** The only plugin that may {@link #say} a line in this version. */
    PluginKey HOLDER = VillagerDispositionService.HOLDER;
    /** Longest line, in characters after runs of whitespace become one space (Core's label bound). */
    int MAX_TEXT_LENGTH = 128;
    /** Shortest time a line shows, in server ticks. */
    int MIN_TICKS = 20;
    /** Longest time a line shows, in server ticks. */
    int MAX_TICKS = 200;

    /**
     * Shows a line over a resident's head to the given players.
     *
     * <p>Refusals: {@code INVALID speech_arguments_required} (a null argument),
     * {@code UNAUTHORIZED holder_not_allowed}, {@code INVALID text_out_of_range} (blank, or longer than
     * {@link #MAX_TEXT_LENGTH}; Villagers does not shorten a line), {@code INVALID duration_out_of_range},
     * {@code INVALID audience_required} (empty), {@code INVALID audience_out_of_range} (null UUID or more than1024 viewers), {@code CONFLICT resident_not_in_talk} (in no
     * encounter and under no hold of the caller's), {@code CONFLICT villagers_line_showing} (a
     * Villagers warning is over that resident), and {@code UNAVAILABLE label_unavailable} when Core
     * could not put the label up (no live body).</p>
     *
     * @param holder the speaking plugin, which must be {@link #HOLDER}
     * @param actorId the resident
     * @param text plain text, 1 to {@link #MAX_TEXT_LENGTH} characters
     * @param ticks {@link #MIN_TICKS} to {@link #MAX_TICKS}
     * @param audience the players (by UUID) who may see the line, at least one
     * @return the server tick at which the line ends
     */
    ApiResult<Long> say(PluginKey holder, ActorId actorId, String text, int ticks, Set<UUID> audience);
}
