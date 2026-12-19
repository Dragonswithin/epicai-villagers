package ai.epic.villagers.api;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Village names and descriptions (since Villagers API 2.14), and the travelling traders in a
 * village (since 2.15, {@link #visitors}, {@link #visit}). (Names: on who names the
 * villages: "A model writes them"). A consumer such as EpicAI-Minds reads the plain facts Villagers
 * holds about a village ({@link #description}), has a model write a name that fits, and stores it
 * here once ({@link #setName}); Villagers keeps it and returns it on every village read
 * ({@link VillagerVillageSnapshot#name()}).
 *
 * <p>Only {@link #HOLDER} may set a name. A name is plain text of 1 to {@link #MAX_NAME_LENGTH}
 * characters after trimming, without control characters, line breaks or invisible formatting
 * characters. Villagers stores it by the
 * village's key in its database, so it survives restarts and parks, and drops it once no recorded
 * resident's bed belongs to that key any more. A village's key is the lowest bed-slot key among its
 * beds ({@link VillagerResidentProfile#villageKey()}), so it changes only if that bed's resident row
 * is removed for good or a bed with a lower key joins the village; the name then has to be set again
 * under the new key. Setting or clearing a name publishes {@link VillagerVillageEventKind#NAMED}.</p>
 *
 * <p>Server-thread only: every method answers {@code UNAVAILABLE} ({@code server_thread_required})
 * off it. A blank key is {@code INVALID} ({@code village_required}), and a key no recorded resident
 * lives under is {@code NOT_FOUND} ({@code village_not_found}).</p>
 */
public interface VillagerVillageService {
    /** The only plugin that may name a village: EpicAI-Minds. */
    PluginKey HOLDER = VillagerDispositionService.HOLDER;

    /** Longest name, in characters after trimming. */
    int MAX_NAME_LENGTH = 32;

    /**
     * Sets, replaces or clears a village's name.
     *
     * @param holder the plugin naming it, which must be {@link #HOLDER}
     * @param villageKey the village, as {@link VillagerResidentProfile#villageKey()}
     * @param name the name, or empty to clear it
     * @return the name now stored, empty after a clear; {@code INVALID}
     *     ({@code village_name_arguments_required}) for a null argument, {@code UNAUTHORIZED}
     *     ({@code holder_not_allowed}), {@code INVALID} ({@code name_out_of_range}) for a name that is
     *     blank, longer than {@link #MAX_NAME_LENGTH} or holds a control, line-break or formatting
     *     character, or
     *     {@code UNAVAILABLE} ({@code village_name_store_failed}) when it could not be stored, the
     *     earlier name then standing
     */
    ApiResult<Optional<String>> setName(PluginKey holder, String villageKey, Optional<String> name);

    /**
     * Reads a village's name.
     *
     * @param villageKey the village
     * @return its name, empty when none is set
     */
    ApiResult<Optional<String>> name(String villageKey);

    /**
     * Reads the plain facts Villagers holds about a village now, for a model to name it by or a
     * resident to speak of it. Nothing in it is written by a model.
     *
     * @param villageKey the village
     * @return the description; besides the failures above, {@code UNAVAILABLE}
     *     ({@code villagers_runtime_not_started}) before the runtime starts,
     *     {@code UNAVAILABLE} ({@code resident_capture_incomplete}) before its first complete pass,
     *     and {@code NOT_FOUND} ({@code village_not_found}) for a village none of whose residents is
     *     observed now
     */
    ApiResult<VillagerVillageDescription> description(String villageKey);

    /**
     * Lists the travelling traders from other villages that are in a village now (since 2.15).
     *
     * @param villageKey the host village
     * @return their trips, each in state {@link VillagerVisitState#VISITING}, oldest first; empty
     *     when none is there; {@code UNAVAILABLE} ({@code villagers_runtime_not_started}) before the
     *     runtime starts
     */
    ApiResult<List<VillagerVisit>> visitors(String villageKey);

    /**
     * Reads a trader's trip (since 2.15).
     *
     * @param identityId the trader's character
     * @return its trip under way, else its last trip since the server started; {@code INVALID}
     *     ({@code identity_required}) for null, {@code NOT_FOUND} ({@code visit_not_found}) when it
     *     has made none, {@code UNAVAILABLE} ({@code villagers_runtime_not_started}) before the
     *     runtime starts
     */
    ApiResult<VillagerVisit> visit(UUID identityId);
}
