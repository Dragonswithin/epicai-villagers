package ai.epic.villagers.api;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import java.util.UUID;

/**
 * Characters' friends and pastimes (since Villagers API 3.3): a consumer that gives characters a persona
 * (EpicAI-Minds) names, per character, up to {@link #MAX_FRIENDS} friends and up to {@link #MAX_PASTIMES} pastimes, and
 * Villagers alone decides when and whether a resident acts on them, with no call to the consumer per decision. In free
 * time, awake, fed, by day, off duty, in a village whose alarm is down and inside the twelve-block height band, a
 * resident may walk to a friend of its own village and stop with it as an ordinary encounter, or do one of its
 * pastimes. With nothing set, a resident behaves exactly as before, and nothing waits on the consumer.
 *
 * <p>Values are kept by character identity in Villagers' database, so they survive restarts. A replacement character is
 * a new identity and starts with none; a character's set is forgotten when it dies, is replaced or is removed, and a
 * friend that is no longer a recorded character is passed over when read. Only {@link #HOLDER} may set them in this
 * version. Server-thread only; off-thread calls return {@code UNAVAILABLE} ({@code server_thread_required}).</p>
 */
public interface VillagerRelationsService {
    /** The one plugin that may set relations in this version. */
    PluginKey HOLDER = new PluginKey("epicai-minds");
    /** Most friends a character may have. */
    int MAX_FRIENDS = 3;
    /** Most pastimes a character may have. */
    int MAX_PASTIMES = 2;
    /** Largest complete actual-met player set; larger/incomplete histories must be UNKNOWN, never truncated. */
    int MAX_MET_PLAYERS = 64;

    /**
     * Replaces one character's whole set.
     *
     * @param holder the plugin setting them, which must be {@link #HOLDER}
     * @param identityId the character
     * @param relations its friends and pastimes, built with {@link VillagerRelations#of}; {@link VillagerRelations#NONE}
     *     clears them
     * @return the stored relations; {@code UNAUTHORIZED} ({@code holder_not_allowed}) for another plugin,
     *     {@code NOT_FOUND} ({@code resident_not_found}) for a character not in the roster, {@code INVALID}
     *     ({@code friend_is_self}) for a character named as its own friend, {@code INVALID} ({@code friend_not_found})
     *     for a friend not in the roster, {@code INVALID} ({@code standing_is_self}) for a character in its own standing
     *     and ({@code friend_disliked}) for a friend it dislikes (since 3.8), or {@code UNAVAILABLE} ({@code relations_store_failed}) when the database
     *     refused the write
     */
    ApiResult<VillagerRelations> set(PluginKey holder, UUID identityId, VillagerRelations relations);

    /**
     * Reads one character's relations.
     *
     * @param identityId the character
     * @return its relations, {@link VillagerRelations#NONE} when none were set; {@code NOT_FOUND}
     *     ({@code resident_not_found}) for a character not in the roster
     */
    ApiResult<VillagerRelations> get(UUID identityId);
}
