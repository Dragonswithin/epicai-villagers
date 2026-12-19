package ai.epic.villagers.api;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;

/**
 * Bounded conversation holds that keep a resident where it stands while a consumer talks to it.
 *
 * <p>An engagement is Villagers intent, not Core control: while it is active, Villagers ends
 * whatever the resident is doing and submits no new route of any kind, including the walk home
 * and the walk into bed, which resume after the hold ends if the rhythm still calls for them;
 * waking at dawn is not withheld, and Core's survival reflexes still take the body. A task whose
 * current Core request Core is already settling (a pickup or chest transfer with hands on, an
 * exchange committing, a smelter's batch in the furnace) finishes that request first; until the resident has stopped, the hold's status is not
 * {@link VillagerEngagementStatus#effective() effective} and names what is pending (since 2.7). When the request names a focus entity, the resident faces it through
 * Core's directed look until the hold ends. Holds are bounded by
 * {@link #MAX_ENGAGEMENT_TICKS}, a consumer's talk by {@link #talkLimitTicks} from its start, and expire on their own, so a
 * consumer that crashes cannot
 * freeze a resident. One holder at a time: a second plugin's request is a conflict, while the
 * same holder's repeat request renews the existing hold; a greeting Villagers itself holds
 * after a player right-clicks the resident (since 1.2), or for an encounter with another
 * resident (since 2.9, {@link VillagerEncounterService}), is the exception, and any plugin's
 * request replaces it. Since 3.13 every end Villagers gives a consumer's talk of its own comes with an end notice
 * ({@link VillagerEngagementStatus#leaving()}, {@link VillagerEngagementLeaving}): its bound reached
 * ({@code talk_time_up}), a neighbour at the edge of starving that no free resident can feed ({@code feeds_neighbour}),
 * its actual sleep phase ({@code day_over}; since 3.16, never its walk home; since 3.17 guests without a bed receive it too;
 * a night guard sleeps by day), each with a grace in which the hold stands before it ends {@code RELEASED}, and its
 * village's alarm ({@code village_alarmed}), which ends it at once with the notice on the ended status. Server-thread
 * only; off-thread calls
 * return {@code UNAVAILABLE} ({@code server_thread_required}).</p>
 */
public interface VillagerEngagementService {
    /**
     * Longest hold a single request may ask for, in server ticks (thirty minutes, since 3.13; five before). A consumer's
     * talk is bound besides by the operator's {@code conversations.max-minutes} from its start, whatever its renewals
     * ({@link #talkLimitTicks}, ten minutes by default).
     */
    int MAX_ENGAGEMENT_TICKS = 36_000;

    /**
     * The longest a consumer's talk lasts from its start, whatever its renewals (since 3.13): the operator's
     * {@code conversations.max-minutes}. {@link VillagerEngagementLeaving#graceTicks()} before it the hold is given an end
     * notice, {@code talk_time_up}.
     *
     * @return the bound in ticks
     */
    default int talkLimitTicks() {
        return MAX_ENGAGEMENT_TICKS;
    }

    /**
     * Starts or renews a hold.
     *
     * @param request holder, resident, reason, and duration
     * @return {@code ACCEPTED} with a new id, {@code SUCCESS} with the existing id when the same
     *     holder renews, {@code CONFLICT} ({@code resident_engaged}) when another plugin's hold
     *     (not a Villagers greeting or encounter) owns the resident, {@code CONFLICT}
     *     ({@code resident_requested}, since 2.3) when another plugin has a live resident request
     *     on it ({@link VillagerRequestService}), {@code CONFLICT} ({@code resident_busy}, since
     *     2.6; since 2.7 only while a raid duty holds the resident: a guard post, ladder or doorway),
     *     {@code CONFLICT} with the notice's reason code (since 3.13) for a minute after the resident's talk ended on
     *     notice, {@code NOT_FOUND}
     *     ({@code resident_not_observed}) when the actor is not a currently observed resident,
     *     or {@code INVALID} for a bad duration
     */
    ApiResult<VillagerEngagementId> engage(VillagerEngagementRequest request);

    /**
     * Ends a hold early.
     *
     * @param holder the plugin that started the hold
     * @param engagementId hold identity
     * @return the terminal status; {@code SUCCESS} also for a hold that already ended,
     *     {@code UNAUTHORIZED} for another holder, {@code NOT_FOUND} for an unknown id
     */
    ApiResult<VillagerEngagementStatus> release(PluginKey holder, VillagerEngagementId engagementId);

    /**
     * Reads a hold's current state.
     *
     * @param engagementId hold identity
     * @return the status or {@code NOT_FOUND} once an ended hold has aged out
     */
    ApiResult<VillagerEngagementStatus> status(VillagerEngagementId engagementId);
}
