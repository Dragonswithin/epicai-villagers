package ai.epic.villagers.api;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.PluginKey;
import java.util.List;
import java.util.UUID;

/**
 * Encounters between residents (since Villagers API 2.9; "Villagers will be
 * talking to each other as well as the players").
 *
 * <p>When two residents stop to talk is Villagers behavior: Villagers starts every encounter by its
 * own policy and no consumer can start one. Two awake, idle residents of one village who pass within
 * a few blocks of each other, meet at the well or the gather building, or have just finished a
 * hand-over may stop, the chance and the default length rising with the lower of their sociability
 * dispositions (none at 0.0). Villagers holds both itself, as it holds a greeting (holder
 * {@code epicai-villagers}, reason {@code encounter}, each focused on the other), so their routes
 * stop and Core turns each toward the other; when the encounter ends both go on with their day.
 * Residents under another plugin's hold, in bed, outside their active phase, on raid duty, in a
 * village whose alarm is up, in a reflex episode, carrying out a resident request or another
 * Villagers task are never chosen. Per-resident and per-pair waits and a per-village limit keep
 * encounters occasional. An encounter looks natural with no words; a consumer such as EpicAI-Minds
 * gives some of them dialogue.</p>
 *
 * <p>Any plugin's conversation hold ({@link VillagerEngagementService#engage}) or resident request on
 * either resident replaces Villagers' hold, as it replaces a greeting: the encounter then ends
 * {@link #END_ENGAGED} and the other resident is let go at once. An explicit player join
 * through the 6.5 lease API keeps both original holds and social encounter intact. Every call is server-thread only;
 * calls answer {@code UNAVAILABLE server_thread_required} off it, and {@code UNAVAILABLE} while the runtime is not
 * running ({@code villagers_runtime_not_started}). Encounters are not durable across restarts.</p>
 *
 * <p>Since 2.13 an encounter may also be a trade ({@link VillagerEncounterCause#TRADE}): a resident
 * walks to a neighbour to buy something it wishes for, the two stop, and Villagers decides by rule
 * whether a deal is struck and at what price, then moves the goods through Core. The encounter
 * carries the {@link VillagerDeal} ({@link VillagerEncounter#deal()}), {@link #deals} lists a
 * character's latest final deals, and {@link VillagerEncounterEventKind#DEAL} reports each one.</p>
 */
public interface VillagerEncounterService {
    /** The only plugin that may {@link #extend} an encounter in this version. */
    PluginKey HOLDER = VillagerDispositionService.HOLDER;
    /** Longest an encounter lasts from its start, extensions included, in server ticks. */
    int MAX_ENCOUNTER_TICKS = 600;
    /** Number of final deals kept per character for {@link #deals}. */
    int DEAL_HISTORY = 8;
    /** Number of past events retained for {@link #recent}. */
    int RECENT_EVENT_CAPACITY = 256;

    /** End reason: it ran its time. */
    String END_EXPIRED = "expired";
    /** End reason: another hold or a resident request took one of the two (a player's talk wins). */
    String END_ENGAGED = "engaged";
    /** End reason: Core's reflexes took one of the two (fleeing, fighting, escaping harm). */
    String END_REFLEX = "reflex";
    /** End reason: the village's alarm rose. */
    String END_ALARM = "alarm";
    /** End reason: one of the two went to bed or left its active phase. */
    String END_PHASE = "phase";
    /** End reason: one of the two is no longer in the world (unloaded, despawned, dead). */
    String END_GONE = "gone";
    /** End reason: Villagers' runtime stopped. */
    String END_STOPPED = "stopped";

    /** @return encounters under way, oldest first */
    ApiResult<List<VillagerEncounter>> current();

    /**
     * @param encounterId an encounter
     * @return it while under way, or {@code NOT_FOUND encounter_not_found}
     */
    ApiResult<VillagerEncounter> get(VillagerEncounterId encounterId);

    /**
     * Keeps an encounter going, so the residents have time to be heard.
     *
     * <p>The end moves {@code ticks} later, clamped to {@code startedTick + }{@link #MAX_ENCOUNTER_TICKS};
     * a clamped extension succeeds with the clamped end. Each extension that moves the end publishes
     * {@link VillagerEncounterEventKind#EXTENDED}.</p>
     *
     * @param holder the extending plugin, which must be {@link #HOLDER}
     * @param encounterId an encounter under way
     * @param ticks 1 to {@link #MAX_ENCOUNTER_TICKS}
     * @return the encounter with its new end; {@code UNAUTHORIZED holder_not_allowed},
     *     {@code INVALID extension_out_of_range}, or {@code NOT_FOUND encounter_not_found} once it has ended
     */
    ApiResult<VillagerEncounter> extend(PluginKey holder, VillagerEncounterId encounterId, int ticks);

    /**
     * Joins a real player's explicit interaction to a current social encounter. The caller must
     * verify a voluntary click and an ongoing spoken conversation. Both original residents must
     * remain active and within earshot. A trade encounter cannot be joined.
     * @param holder Minds' plugin key
     * @param encounterId original ongoing encounter
     * @param clicked resident the player explicitly approached
     * @param player current player
     * @param maxTicks requested idle lease, bounded by the configured maximum conversation duration
     * @return the current player-specific lease or a refusal
     */
    default ApiResult<VillagerEncounterJoin> join(PluginKey holder, VillagerEncounterId encounterId,
        ActorId clicked, UUID player, int maxTicks) {
        return joinUnavailable();
    }

    /** Reads the original player's live lease without extending it or taking either resident's hold. */
    default ApiResult<VillagerEncounterJoin> joinStatus(PluginKey holder, UUID joinId, UUID player) {
        return joinUnavailable();
    }

    /** Extends this original player's lease within the normal absolute conversation limit. */
    default ApiResult<VillagerEncounterJoin> renewJoin(PluginKey holder, UUID joinId, UUID player, int maxTicks) {
        return joinUnavailable();
    }

    /** Releases only the named player's lease. Other participants keep their own leases. */
    default ApiResult<VillagerEncounterJoin> leaveJoin(PluginKey holder, UUID joinId, UUID player) {
        return joinUnavailable();
    }

    private static ApiResult<VillagerEncounterJoin> joinUnavailable() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "encounter_join_unavailable", "This provider does not support encounter joins.");
    }

    /**
     * Reads a character's latest deals with other residents (since 2.13): final ones only
     * ({@link VillagerDealOutcome#STRUCK}, {@link VillagerDealOutcome#NO_DEAL},
     * {@link VillagerDealOutcome#FAILED}), as seller or buyer. Kept in memory for this server
     * process; a consumer stores what it wants kept.
     *
     * @param identityId the character
     * @return up to {@link #DEAL_HISTORY} deals, newest first; {@code INVALID identity_required}
     */
    ApiResult<List<VillagerDeal>> deals(UUID identityId);

    /**
     * Subscribes to every encounter event. Delivered on the server thread from inside the Villagers
     * pass; a listener exception is logged and does not stop other listeners.
     *
     * @param listener callback
     * @return the subscription; close it when the consumer disables
     */
    VillagerEventSubscription subscribe(VillagerEncounterListener listener);

    /**
     * Replays retained events, the last {@link #RECENT_EVENT_CAPACITY} of this process.
     *
     * @param afterSequenceExclusive last sequence the consumer already saw, or 0 for all retained
     * @param maxResults upper bound on the returned list, at least 1
     * @return events with a greater sequence, oldest first
     */
    List<VillagerEncounterEvent> recent(long afterSequenceExclusive, int maxResults);
}
