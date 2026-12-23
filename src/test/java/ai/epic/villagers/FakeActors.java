package ai.epic.villagers;

import static ai.epic.villagers.VillagerCoreApiFixture.failure;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorActivity;
import ai.epic.core.api.actor.ActorChunkResidencyPolicy;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorPage;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.actor.ActorSummary;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.core.api.actor.VillageHome;
import ai.epic.core.api.capability.ActorConduct;
import ai.epic.core.api.capability.ActorDamageability;
import ai.epic.core.api.capability.ActorDefence;
import ai.epic.core.api.capability.ActorHealing;
import ai.epic.core.api.capability.ActorReflexes;
import ai.epic.core.api.capability.ActorThreatResponse;
import ai.epic.core.api.capability.ActorVitality;
import ai.epic.core.api.capability.ActorWeaponChoice;
import ai.epic.core.api.capability.HungerMode;
import ai.epic.core.api.capability.MobTargeting;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Actor registry double keyed by stable actor id, part of {@link VillagerCoreApiFixture}.
 *
 * <p>Pages snapshots in id order (all of them, or those a plugin controls by owner namespace),
 * resolves by owner and provider key, and authorizes mutations by owner namespace as Core does. Residency changes rewrite the stored snapshot; conduct parts
 * are kept per actor and read back through {@link #conduct(ActorId)}, starting from
 * {@link ActorConduct#DEFAULT}, hunger mode and mob targeting included; defences are kept per actor
 * from {@link ActorDefence#NONE}, healings from {@link ActorHealing#NONE}, weapon choices from {@link ActorWeaponChoice#HELD},
 * and village homes and rally points from none; an actor in {@link #bedsClaimedElsewhere} is refused {@code bed_claimed}. Rekey, delegation, vitality, possessability, Core's
 * activity read, and the nearby-actor read are unsupported.</p>
 */
public final class FakeActors implements ActorService {
    public final TreeMap<ActorId, ActorSnapshot> snapshots = new TreeMap<>();
    public final List<ActorId> removed = new ArrayList<>();
    public final Map<ActorId, ActorChunkResidencyPolicy> residencyUpdates = new HashMap<>();
    public final Map<ActorId, ActorConduct> conducts = new HashMap<>();
    public final Map<ActorId, ActorDefence> defences = new HashMap<>();
    public final Map<ActorId, ActorHealing> healings = new HashMap<>();
    public final Map<ActorId, ActorWeaponChoice> weaponChoices = new HashMap<>();
    public final Map<ActorId, VillageHome> villageHomes = new HashMap<>();
    public final Map<ActorId, WorldPosition> rallyPoints = new HashMap<>();
    public final Set<ActorId> bedsClaimedElsewhere = new HashSet<>();
    public boolean listingFails;
    /** Refuses every read as Core does until its registry has loaded. */
    public boolean registryLoading;
    /** Makes {@link #rekey} fail, and the keys it gave. */
    public boolean rekeyFails;
    public final List<OwnerKey> rekeys = new ArrayList<>();
    /** Pages served by {@link #listControlled}. */
    public int controlledListings;

    public void register(final ActorSnapshot snapshot) {
        this.snapshots.put(snapshot.actorId(), snapshot);
    }

    @Override
    public ApiResult<ActorPage> list(final Optional<ActorId> afterExclusive, final int maxResults) {
        if (this.listingFails || this.registryLoading) {
            return failure(ApiOutcome.UNAVAILABLE, "actor_registry_not_ready", "initializing");
        }
        final List<ActorSummary> page = new ArrayList<>();
        boolean more = false;
        for (ActorSnapshot snapshot : afterExclusive
            .map(after -> this.snapshots.tailMap(after, false).values())
            .orElse(this.snapshots.values())) {
            if (page.size() == maxResults) {
                more = true;
                break;
            }
            page.add(summary(snapshot));
        }
        return ApiResult.success(new ActorPage(
            page, more ? Optional.of(page.getLast().actorId()) : Optional.empty()
        ));
    }

    @Override
    public ApiResult<ActorPage> listControlled(
        final PluginKey controller,
        final Optional<ActorId> afterExclusive,
        final int maxResults
    ) {
        if (this.listingFails || this.registryLoading) {
            return failure(ApiOutcome.UNAVAILABLE, "actor_registry_not_ready", "initializing");
        }
        this.controlledListings++;
        final List<ActorSummary> page = new ArrayList<>();
        boolean more = false;
        for (ActorSnapshot snapshot : afterExclusive
            .map(after -> this.snapshots.tailMap(after, false).values())
            .orElse(this.snapshots.values())) {
            if (!controller.value().equals(snapshot.ownerKey().namespace())) {
                continue;
            }
            if (page.size() == maxResults) {
                more = true;
                break;
            }
            page.add(summary(snapshot));
        }
        return ApiResult.success(new ActorPage(
            page, more ? Optional.of(page.getLast().actorId()) : Optional.empty()
        ));
    }

    @Override
    public ApiResult<List<ActorSummary>> near(final WorldPosition center, final double radiusBlocks, final int maxResults) {
        return failure(ApiOutcome.UNSUPPORTED, "near_unsupported", "fixture");
    }

    @Override
    public ApiResult<ActorSnapshot> snapshot(final ActorId actorId) {
        if (this.registryLoading) {
            return failure(ApiOutcome.UNAVAILABLE, "actor_registry_not_ready", "initializing");
        }
        final ActorSnapshot snapshot = this.snapshots.get(actorId);
        return snapshot == null
            ? failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered")
            : ApiResult.success(snapshot);
    }

    @Override
    public ApiResult<ActorSnapshot> byOwnerKey(final OwnerKey ownerKey) {
        if (this.registryLoading) {
            return failure(ApiOutcome.UNAVAILABLE, "actor_registry_not_ready", "initializing");
        }
        return this.snapshots.values().stream()
            .filter(snapshot -> snapshot.ownerKey().equals(ownerKey))
            .findFirst()
            .map(ApiResult::success)
            .orElseGet(() -> failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered"));
    }

    @Override
    public ApiResult<ActorSnapshot> byProviderKey(final ActorProviderKey providerKey) {
        return this.snapshots.values().stream()
            .filter(snapshot -> snapshot.providerKey().equals(providerKey))
            .findFirst()
            .map(ApiResult::success)
            .orElseGet(() -> failure(ApiOutcome.NOT_FOUND, "actor_not_found", "no actor is bound to the provider key"));
    }

    @Override
    public ApiResult<ActorId> rekey(final PluginKey submitter, final OwnerKey currentKey, final OwnerKey replacement) {
        // As Core: the same actor and body under an unused owner key.
        if (this.rekeyFails) {
            return failure(ApiOutcome.UNAVAILABLE, "rekey_unavailable", "fixture");
        }
        final ActorSnapshot current = this.snapshots.values().stream().filter(snapshot -> snapshot.ownerKey().equals(currentKey))
            .findFirst().orElse(null);
        if (current == null) {
            return failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered");
        }
        if (this.snapshots.values().stream().anyMatch(snapshot -> snapshot.ownerKey().equals(replacement))) {
            return failure(ApiOutcome.CONFLICT, "owner_key_in_use", "the replacement key is used");
        }
        this.snapshots.put(current.actorId(), new ActorSnapshot(current.actorId(), current.kind(), current.providerKey(), replacement,
            current.delegatedControllers(), current.lifecycleState(), current.physicalProfile(), current.capabilities(),
            current.chunkResidencyPolicy(), current.position(), current.bindingAvailable(), current.capturedAt()));
        this.rekeys.add(replacement);
        return ApiResult.success(current.actorId());
    }

    @Override
    public ApiResult<ActorId> delegate(final PluginKey submitter, final ActorId actorId, final PluginKey controller) {
        return failure(ApiOutcome.UNSUPPORTED, "delegate_unsupported", "fixture");
    }

    @Override
    public ApiResult<ActorId> revoke(final PluginKey submitter, final ActorId actorId, final PluginKey controller) {
        return failure(ApiOutcome.UNSUPPORTED, "revoke_unsupported", "fixture");
    }

    @Override
    public ApiResult<ActorId> setChunkResidencyPolicy(final PluginKey submitter, final ActorId actorId, final ActorChunkResidencyPolicy policy) {
        final ApiResult<ActorSnapshot> owned = this.owned(submitter, actorId);
        if (!owned.succeeded()) {
            return failure(owned.outcome(), owned.code(), owned.message());
        }
        final ActorSnapshot current = owned.value().orElseThrow();
        this.residencyUpdates.put(actorId, policy);
        this.snapshots.put(actorId, new ActorSnapshot(
            current.actorId(), current.kind(), current.providerKey(), current.ownerKey(),
            current.delegatedControllers(), current.lifecycleState(), current.physicalProfile(),
            current.capabilities(), policy, current.position(), current.bindingAvailable(),
            current.capturedAt()
        ));
        return ApiResult.success(actorId);
    }

    @Override
    public ApiResult<ActorId> setVitality(final PluginKey submitter, final ActorId actorId, final ActorVitality vitality) {
        return failure(ApiOutcome.UNSUPPORTED, "vitality_unsupported", "fixture");
    }

    @Override
    public ApiResult<ActorId> setReflexes(final PluginKey submitter, final ActorId actorId, final ActorReflexes reflexes) {
        return this.updateConduct(submitter, actorId, current -> new ActorConduct(
            current.collidable(), current.damageability(), reflexes, current.threatResponse(),
            current.hunger(), current.possessable(), current.mobTargeting()
        ));
    }

    @Override
    public ApiResult<ActorId> setThreatResponse(final PluginKey submitter, final ActorId actorId, final ActorThreatResponse threatResponse) {
        return this.updateConduct(submitter, actorId, current -> new ActorConduct(
            current.collidable(), current.damageability(), current.reflexes(), threatResponse,
            current.hunger(), current.possessable(), current.mobTargeting()
        ));
    }

    @Override
    public ApiResult<ActorId> setCollidable(final PluginKey submitter, final ActorId actorId, final boolean collidable) {
        return this.updateConduct(submitter, actorId, current -> new ActorConduct(
            collidable, current.damageability(), current.reflexes(), current.threatResponse(),
            current.hunger(), current.possessable(), current.mobTargeting()
        ));
    }

    @Override
    public ApiResult<ActorId> setDamageability(final PluginKey submitter, final ActorId actorId, final ActorDamageability damageability) {
        return this.updateConduct(submitter, actorId, current -> new ActorConduct(
            current.collidable(), damageability, current.reflexes(), current.threatResponse(),
            current.hunger(), current.possessable(), current.mobTargeting()
        ));
    }

    @Override
    public ApiResult<ActorConduct> conduct(final ActorId actorId) {
        if (!this.snapshots.containsKey(actorId)) {
            return failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered");
        }
        return ApiResult.success(this.conducts.getOrDefault(actorId, ActorConduct.DEFAULT));
    }

    @Override
    public ApiResult<ActorId> setHealing(final PluginKey submitter, final ActorId actorId, final ActorHealing healing) {
        final ApiResult<ActorSnapshot> owned = this.owned(submitter, actorId);
        if (!owned.succeeded()) {
            return failure(owned.outcome(), owned.code(), owned.message());
        }
        this.healings.put(actorId, healing);
        return ApiResult.success(actorId);
    }

    @Override
    public ApiResult<ActorHealing> healing(final ActorId actorId) {
        if (!this.snapshots.containsKey(actorId)) {
            return failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered");
        }
        return ApiResult.success(this.healings.getOrDefault(actorId, ActorHealing.NONE));
    }

    @Override
    public ApiResult<ActorId> setVillageHome(final PluginKey submitter, final ActorId actorId, final Optional<WorldPosition> bed) {
        final ApiResult<ActorSnapshot> owned = this.owned(submitter, actorId);
        if (!owned.succeeded()) {
            return failure(owned.outcome(), owned.code(), owned.message());
        }
        if (this.bedsClaimedElsewhere.contains(actorId)) {
            return failure(ApiOutcome.CONFLICT, "bed_claimed", "another holds the bed");
        }
        bed.ifPresentOrElse(
            position -> this.villageHomes.put(actorId, new VillageHome(position, true, true)),
            () -> this.villageHomes.remove(actorId)
        );
        return ApiResult.success(actorId);
    }

    @Override
    public ApiResult<Optional<VillageHome>> villageHome(final ActorId actorId) {
        if (!this.snapshots.containsKey(actorId)) {
            return failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered");
        }
        return ApiResult.success(Optional.ofNullable(this.villageHomes.get(actorId)));
    }

    @Override
    public ApiResult<ActorId> setRallyPoint(final PluginKey submitter, final ActorId actorId, final Optional<WorldPosition> point) {
        final ApiResult<ActorSnapshot> owned = this.owned(submitter, actorId);
        if (!owned.succeeded()) {
            return failure(owned.outcome(), owned.code(), owned.message());
        }
        point.ifPresentOrElse(position -> this.rallyPoints.put(actorId, position), () -> this.rallyPoints.remove(actorId));
        return ApiResult.success(actorId);
    }

    @Override
    public Optional<WorldPosition> rallyPoint(final ActorId actorId) {
        return Optional.ofNullable(this.rallyPoints.get(actorId));
    }

    @Override
    public ApiResult<ActorId> setPossessable(final PluginKey submitter, final ActorId actorId, final boolean possessable) {
        return failure(ApiOutcome.UNSUPPORTED, "possessable_unsupported", "fixture");
    }

    @Override
    public ApiResult<ActorId> setHungerMode(final PluginKey submitter, final ActorId actorId, final HungerMode hungerMode) {
        return this.updateConduct(submitter, actorId, current -> new ActorConduct(
            current.collidable(), current.damageability(), current.reflexes(), current.threatResponse(),
            hungerMode, current.possessable(), current.mobTargeting()
        ));
    }

    @Override
    public ApiResult<ActorId> setMobTargeting(final PluginKey submitter, final ActorId actorId, final MobTargeting mobTargeting) {
        return this.updateConduct(submitter, actorId, current -> new ActorConduct(
            current.collidable(), current.damageability(), current.reflexes(), current.threatResponse(),
            current.hunger(), current.possessable(), mobTargeting
        ));
    }

    @Override
    public ApiResult<ActorId> setDefence(final PluginKey submitter, final ActorId actorId, final ActorDefence defence) {
        final ApiResult<ActorSnapshot> owned = this.owned(submitter, actorId);
        if (!owned.succeeded()) {
            return failure(owned.outcome(), owned.code(), owned.message());
        }
        this.defences.put(actorId, defence);
        return ApiResult.success(actorId);
    }

    @Override
    public ApiResult<ActorDefence> defence(final ActorId actorId) {
        if (!this.snapshots.containsKey(actorId)) {
            return failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered");
        }
        return ApiResult.success(this.defences.getOrDefault(actorId, ActorDefence.NONE));
    }

    @Override
    public ApiResult<ActorId> setWeaponChoice(final PluginKey submitter, final ActorId actorId, final ActorWeaponChoice choice) {
        final ApiResult<ActorSnapshot> owned = this.owned(submitter, actorId);
        if (!owned.succeeded()) {
            return failure(owned.outcome(), owned.code(), owned.message());
        }
        this.weaponChoices.put(actorId, choice);
        return ApiResult.success(actorId);
    }

    @Override
    public ApiResult<ActorWeaponChoice> weaponChoice(final ActorId actorId) {
        if (!this.snapshots.containsKey(actorId)) {
            return failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered");
        }
        return ApiResult.success(this.weaponChoices.getOrDefault(actorId, ActorWeaponChoice.HELD));
    }

    @Override
    public ApiResult<ActorActivity> activity(final ActorId actorId) {
        return failure(ApiOutcome.UNSUPPORTED, "activity_unsupported", "fixture");
    }

    @Override
    public ApiResult<ActorId> remove(final PluginKey submitter, final ActorId actorId) {
        final ApiResult<ActorSnapshot> owned = this.owned(submitter, actorId);
        if (!owned.succeeded()) {
            return failure(owned.outcome(), owned.code(), owned.message());
        }
        this.snapshots.remove(actorId);
        this.conducts.remove(actorId);
        this.removed.add(actorId);
        return ApiResult.success(actorId);
    }

    private ApiResult<ActorId> updateConduct(
        final PluginKey submitter,
        final ActorId actorId,
        final java.util.function.UnaryOperator<ActorConduct> change
    ) {
        final ApiResult<ActorSnapshot> owned = this.owned(submitter, actorId);
        if (!owned.succeeded()) {
            return failure(owned.outcome(), owned.code(), owned.message());
        }
        this.conducts.put(actorId, change.apply(this.conducts.getOrDefault(actorId, ActorConduct.DEFAULT)));
        return ApiResult.success(actorId);
    }

    private ApiResult<ActorSnapshot> owned(final PluginKey submitter, final ActorId actorId) {
        final ActorSnapshot current = this.snapshots.get(actorId);
        if (current == null) {
            return failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered");
        }
        if (!submitter.value().equals(current.ownerKey().namespace())) {
            return failure(ApiOutcome.UNAUTHORIZED, "actor_unauthorized", "not the owner");
        }
        return ApiResult.success(current);
    }

    private static ActorSummary summary(final ActorSnapshot snapshot) {
        return new ActorSummary(
            snapshot.actorId(), snapshot.kind(), snapshot.ownerKey(),
            snapshot.lifecycleState(), snapshot.chunkResidencyPolicy(),
            snapshot.position(), snapshot.capturedAt()
        );
    }
}
