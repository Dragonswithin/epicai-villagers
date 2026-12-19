package ai.epic.villagers.api;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.OwnerKey;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Read-only access to Villagers-owned character identity and live activity.
 *
 * <p>Profiles come from the durable resident roster, so they exist for every recorded
 * character whether or not its body is currently loaded. Activity comes from the latest
 * complete runtime reconciliation (at most 40 ticks old) and only for residents with a live
 * body in a loaded world. The entity lookup asks Core which actor the mannequin is bound to,
 * so a body resolves as soon as Core reports it live. Since 2.4 {@link #village} reads what
 * Villagers knows of a resident's village.</p>
 *
 * <p>All methods are server-thread only. A profile lookup from another thread throws
 * {@link IllegalStateException} rather than reading roster state concurrently; {@link #activity},
 * {@link #wishlist} and {@link #village} return {@code UNAVAILABLE} ({@code server_thread_required})
 * instead.</p>
 */
public interface VillagerResidentService {
    /** @return every recorded resident ordered by bed slot */
    List<VillagerResidentProfile> residents();

    /**
     * Lists the residents whose beds form one village.
     *
     * @param villageKey village key from {@link VillagerResidentProfile#villageKey()}
     * @return residents of that village ordered by bed slot, empty for an unknown key
     */
    List<VillagerResidentProfile> residentsOf(String villageKey);

    /**
     * Resolves the resident whose bed slot derives the given Core actor.
     *
     * @param actorId Core actor identity
     * @return the profile or empty when the actor is not a Villagers resident
     */
    Optional<VillagerResidentProfile> byActor(ActorId actorId);

    /**
     * Resolves a resident by its Villagers character identity.
     *
     * @param identityId character identity, which changes when a resident is replaced
     * @return the profile or empty when no living resident carries that identity
     */
    Optional<VillagerResidentProfile> byIdentity(UUID identityId);

    /**
     * Resolves the resident whose live body is the given Paper entity.
     *
     * @param entityId Paper entity UUID of a mannequin a player is looking at or interacting with
     * @return the profile, from the actor Core reports bound to that mannequin, or empty when it
     *     is not a Villagers resident's body
     */
    Optional<VillagerResidentProfile> byEntity(UUID entityId);

    /**
     * Resolves a resident by its Core owner key.
     *
     * @param ownerKey owner key in the {@code epicai-villagers} namespace
     * @return the profile or empty for another namespace or an unrecorded slot
     */
    Optional<VillagerResidentProfile> byOwnerKey(OwnerKey ownerKey);

    /**
     * Reports what a resident is doing right now.
     *
     * @param actorId Core actor identity
     * @return the activity, {@code NOT_FOUND} ({@code resident_not_found}) for a non-resident,
     *     or {@code UNAVAILABLE} when the runtime has no complete capture yet
     *     ({@code resident_capture_incomplete}), the resident has no observed body
     *     ({@code resident_not_observed}), or (since 2.4) a death replacement is completing in its
     *     bed slot, whose new body may be live while the profile lookups still name the dead
     *     character ({@code resident_replacing}, a few seconds at most)
     */
    ApiResult<VillagerResidentActivity> activity(ActorId actorId);

    /**
     * Reads recorded owner reservations from a completed policy pass (since5.1).
     * These are policy intentions, not native execution or an explanation of body pose/medium.
     * Each read validates current character/body/owner/world identity and a pass at most40ticks old.
     * Unknown targets remain absent. Resting, failed, stale or incomplete passes are unavailable.
     *
     * @param actorId Core actor identity
     * @return immutable policy evidence, NOT_FOUND for a non-resident, or UNAVAILABLE when
     *     policy/identity/body evidence cannot be confirmed; server-thread only
     */
    ApiResult<VillagerResidentPolicyActivity> policyActivity(ActorId actorId);

    /**
     * Reports what a resident wants and needs and does not carry (since 2.1): its role's tools or
     * weapons and food, needs first. Villagers supplies none of them; residents get them from each
     * other, and a consumer may offer them too.
     *
     * @param actorId Core actor identity
     * @return the wishes, refreshed every 200 ticks from Core's inventory; {@code NOT_FOUND}
     *     ({@code resident_not_found}) for a non-resident, or {@code UNAVAILABLE} before the first
     *     refresh ({@code resident_capture_incomplete}), for a resident with no observed body
     *     ({@code resident_not_observed}), or before the runtime starts
     *     ({@code villagers_runtime_not_started})
     */
    ApiResult<List<VillagerWish>> wishlist(ActorId actorId);

    /**
     * Reads the current character's last firsthand own-home storage observation (since 6.8).
     * A successful empty map is observed-empty. UNAVAILABLE means no trustworthy observation or
     * known ownership/home loss; NOT_FOUND means the current actor/character pair does not match.
     * This historical, timestamped lookup scans no container, grants no trade permission, and never
     * merges personal possessions with carried goods or shared supplies. Server-thread only.
     * @param actorId current Core actor
     * @param identityId current resident character incarnation
     * @return immutable historical observation, or typed unknown/unavailable evidence
     */
    ApiResult<VillagerHomeStorageObservation> homeStorage(ActorId actorId, UUID identityId);

    /**
     * Reads what Villagers knows of one village now (since 2.4): its center and extent, the
     * surveyed features and every recorded resident's homestead with plain labels and positions,
     * the gather building, and whether its alarm is up.
     *
     * @param villageKey the village, as {@link VillagerResidentProfile#villageKey()}
     * @return the snapshot; {@code NOT_FOUND} ({@code village_not_found}) when no observed resident
     *     lives in it, {@code INVALID} ({@code village_required}) for a blank key, or
     *     {@code UNAVAILABLE} before the first complete pass ({@code resident_capture_incomplete}),
     *     before the runtime starts ({@code villagers_runtime_not_started}), or off the server
     *     thread ({@code server_thread_required})
     */
    ApiResult<VillagerVillageSnapshot> village(String villageKey);
}
