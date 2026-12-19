package ai.epic.villagers.api;

import java.util.Optional;
import ai.epic.core.api.ApiResult;

/**
 * Resident lifecycle event publication for memory and dialogue consumers, and, since 2.4, village
 * events (an alarm rising or ending, a surveyed feature added or lost).
 *
 * <p>Resident events are delivered synchronously on the server thread at the moment the roster or the
 * death replacement state changes; a listener must return quickly and must not call back into
 * Villagers mutation paths. A listener exception is logged and does not stop other listeners.
 * Resident history is durable confirmed evidence with explicit source, retention and unconfirmed
 * gaps. A subscription should wake a consumer's replay; commit its cursor only after every
 * recipient write is accepted or already stored. Village publications have a separate durable source and cursor.</p>
 */
public interface VillagerEventService {
    /** Resident stream retention/page bound, including explicit journal-gap positions. */
    int REPLAY_EVENT_CAPACITY = 256;
    /** Village stream retention/page bound, including explicit gap positions. */
    int VILLAGE_REPLAY_EVENT_CAPACITY = 256;
    /** Largest certified historical membership; larger or incomplete snapshots must be UNKNOWN. */
    int MAX_EVENT_MEMBERS = 1024;

    /**
     * Subscribes to every resident event.
     *
     * @param listener callback invoked on the server thread
     * @return the subscription; close it when the consumer disables
     */
    VillagerEventSubscription subscribe(VillagerResidentListener listener);

    /**
     * Replays retained events.
     *
     * @param after last fully acknowledged source/sequence, empty for retained history
     * @param maxResults maximum journal positions, 1..{@link #REPLAY_EVENT_CAPACITY}
     * @return confirmed immutable page; explicit gaps never mean no event, and UNAVAILABLE never
     *     authorizes clearing or advancing a cursor. Server-thread only.
     */
    ApiResult<VillagerResidentReplay> replay(Optional<VillagerEventCursor> after,int maxResults);

    /**
     * Subscribes to every village event (since 2.4): an alarm rising or ending, a surveyed feature
     * added or lost, as well as later event kinds. From API 6.9 the originating pass captures
     * the event and a later server tick invokes active listeners after background storage confirms
     * it. A listener may read the adopted replay cursor and must return quickly.
     *
     * @param listener callback invoked on the server thread
     * @return the subscription; close it when the consumer disables
     */
    VillagerEventSubscription subscribeVillages(VillagerVillageListener listener);

    /**
     * Replays confirmed village publication evidence with its own source/cursor, independently
     * of resident history. A successful page may declare historical loss; current uncertainty
     * returns UNAVAILABLE and never authorizes cursor advancement. Server-thread only.
     *
     * @param after last fully acknowledged village-stream cursor, empty for retained evidence
     * @param maxResults maximum journal positions, 1..256
     * @return confirmed immutable delivery evidence; Minds owns durable village memory/history
     */
    ApiResult<VillagerVillageReplay> replayVillages(Optional<VillagerEventCursor> after,int maxResults);

    /**
     * Reads private delivered-gift deeds for the authorized memory consumer on the server thread.
     * Each receipt identifies the original player and recipient. A global cursor also covers gifts
     * received while the consumer or player was offline. Advance it after recording all delivered
     * items by operation ID. SQL or source uncertainty leaves the last acknowledged cursor intact.
     *
     * @param holder the current memory consumer
     * @param after its last acknowledged source and sequence, or empty at first use
     * @param maxResults maximum journal positions in this page, 1 through 256
     * @return verified delivery evidence or a refusal
     */
    ApiResult<VillagerGiftReplay> replayGifts(ai.epic.core.api.PluginKey holder, Optional<VillagerEventCursor> after, int maxResults);

    /**
     * Reads window and agreed ground gifts from the same private ordered journal.
     * @param holder authorized private memory consumer
     * @param after last acknowledged source and sequence
     * @param maxResults maximum journal positions to examine, from 1 to 256
     * @return native delivery evidence and any gaps in the original source
     */
    ApiResult<VillagerAcceptedGiftReplay> replayAcceptedGifts(ai.epic.core.api.PluginKey holder,
        Optional<VillagerEventCursor> after, int maxResults);

    /**
     * Replays confirmed resident sales for Minds across all original parties, including offline
     * buyers. Gift and merchant cursors have distinct source identities.
     * @param holder authorized private memory consumer
     * @param after durable cursor for this merchant source, or empty to start
     * @param maxResults maximum entries including gap markers, from 1 to 256
     * @return the original two-sided physical receipts and the observed source coverage
     */
    ApiResult<VillagerMerchantReplay> replayMerchants(ai.epic.core.api.PluginKey holder, Optional<VillagerEventCursor> after, int maxResults);

}
