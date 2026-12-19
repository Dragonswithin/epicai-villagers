package ai.epic.villagers.api;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import java.util.Map;
import java.util.UUID;

/**
 * Stored dispositions of characters (since Villagers API 2.5): a consumer that gives characters a
 * persona (EpicAI-Minds) maps it once to a few {@link VillagerDisposition} values, and Villagers keeps
 * them with the character and applies them in its own behavior, with no call to the consumer per
 * decision.
 *
 * <p>Values are kept by character identity in Villagers' database, so they survive restarts. A
 * replacement character is a new identity and starts neutral; a character's values are forgotten
 * when it dies, is replaced or is removed. Only {@link #HOLDER} may set them in this version.
 * Server-thread only; off-thread calls return {@code UNAVAILABLE} ({@code server_thread_required}).</p>
 */
public interface VillagerDispositionService {
    /** The one plugin that may set dispositions in this version. */
    PluginKey HOLDER = new PluginKey("epicai-minds");

    /**
     * Replaces one character's whole set of dispositions.
     *
     * @param holder the plugin setting them, which must be {@link #HOLDER}
     * @param identityId the character
     * @param values the values, each within 0.0 to 1.0; kinds left out read neutral, and an empty map
     *     clears the set
     * @return the stored dispositions; {@code UNAUTHORIZED} ({@code holder_not_allowed}) for another
     *     plugin, {@code NOT_FOUND} ({@code resident_not_found}) for a character not in the roster,
     *     {@code INVALID} ({@code disposition_out_of_range}) for a value outside 0.0 to 1.0, or
     *     {@code UNAVAILABLE} ({@code disposition_store_failed}) when the database refused the write
     */
    ApiResult<VillagerDispositions> set(PluginKey holder, UUID identityId, Map<VillagerDisposition, Double> values);

    /**
     * Reads one character's dispositions.
     *
     * @param identityId the character
     * @return its dispositions, neutral when none were set; {@code NOT_FOUND}
     *     ({@code resident_not_found}) for a character not in the roster
     */
    ApiResult<VillagerDispositions> get(UUID identityId);
}
