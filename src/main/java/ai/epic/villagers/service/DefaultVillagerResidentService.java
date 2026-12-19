package ai.epic.villagers.service;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.villagers.api.VillagerResidentActivity;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerResidentPolicyActivity;
import ai.epic.villagers.api.VillagerResidentService;
import ai.epic.villagers.api.VillagerVillageSnapshot;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.runtime.VillagerPublicViews;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Public resident service over the roster, Core's actor registry, and the runtime host's
 * activity reporter and wishlists.
 *
 * <p>Profiles are projected through {@link VillagerResidentProfiles} on each call; the entity
 * lookup asks Core which actor the Paper mannequin is bound to ({@code actors().byProviderKey}
 * with the {@code paper-mannequin} provider key Core documents) and maps its owner key to the
 * roster, so a resident is found from the moment its body is live. The
 * activity reporter, the wishlists and the village snapshots ({@link VillagerPublicViews}) are
 * supplied lazily because the runtime host that owns them starts after the service is registered;
 * until it exists, activity, wishlists and villages report {@code UNAVAILABLE}. A village's
 * homesteads are its recorded residents' profiles. Every method checks the server thread first: lookups throw
 * {@link IllegalStateException} off-thread, and activity, wishlists and villages return a typed failure.</p>
 */
public final class DefaultVillagerResidentService implements VillagerResidentService {
    private final VillagerResidentRoster roster;
    private final ActorService actors;
    private final VillagerResidentProfiles profiles;
    private final Supplier<Optional<VillagerPublicViews>> views;
    private final BooleanSupplier serverThread;

    /**
     * Creates the service.
     *
     * @param roster durable resident roster
     * @param actors Core actor service for the entity lookup
     * @param profiles profile projection
     * @param views the host's activity, wishlists and village snapshots once the host exists
     * @param serverThread reports whether the caller is on the server thread
     */
    public DefaultVillagerResidentService(
        final VillagerResidentRoster roster,
        final ActorService actors,
        final VillagerResidentProfiles profiles,
        final Supplier<Optional<VillagerPublicViews>> views,
        final BooleanSupplier serverThread
    ) {
        this.roster = java.util.Objects.requireNonNull(roster, "roster");
        this.actors = java.util.Objects.requireNonNull(actors, "actors");
        this.profiles = java.util.Objects.requireNonNull(profiles, "profiles");
        this.views = java.util.Objects.requireNonNull(views, "views");
        this.serverThread = java.util.Objects.requireNonNull(serverThread, "serverThread");
    }

    @Override
    public List<VillagerResidentProfile> residents() {
        this.requireServerThread();
        return this.profiles.all();
    }

    @Override
    public ApiResult<ai.epic.villagers.api.VillagerHomeStorageObservation> homeStorage(ActorId actorId, UUID identityId) {
        if (!this.serverThread.getAsBoolean()) return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required", "Home storage must be read on the server thread.");
        if (actorId == null || identityId == null) return ApiResult.failure(ApiOutcome.INVALID, "resident_required", "Current actor and character identities are required.");
        var current = roster.all().stream().filter(resident -> resident.actorId().equals(actorId) && resident.identityId().equals(identityId)).findFirst();
        if (current.isEmpty()) return ApiResult.failure(ApiOutcome.NOT_FOUND, "resident_not_found", "The current resident actor and character do not match.");
        return views.get().map(host -> host.homeStorage().lastObserved(current.get())).orElseGet(() ->
            ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started", "The Villagers runtime has not started."));
    }

    @Override
    public List<VillagerResidentProfile> residentsOf(final String villageKey) {
        this.requireServerThread();
        if (villageKey == null || villageKey.isBlank()) {
            return List.of();
        }
        return this.profiles.all().stream()
            .filter(profile -> profile.villageKey().equals(villageKey))
            .toList();
    }

    @Override
    public Optional<VillagerResidentProfile> byActor(final ActorId actorId) {
        this.requireServerThread();
        if (actorId == null) {
            return Optional.empty();
        }
        return this.roster.all().stream()
            .filter(resident -> resident.actorId().equals(actorId))
            .findFirst()
            .map(this.profiles::of);
    }

    @Override
    public Optional<VillagerResidentProfile> byIdentity(final UUID identityId) {
        this.requireServerThread();
        if (identityId == null) {
            return Optional.empty();
        }
        return this.roster.all().stream()
            .filter(resident -> resident.identityId().equals(identityId))
            .findFirst()
            .map(this.profiles::of);
    }

    @Override
    public Optional<VillagerResidentProfile> byEntity(final UUID entityId) {
        this.requireServerThread();
        if (entityId == null) {
            return Optional.empty();
        }
        return this.actors.byProviderKey(
                new ActorProviderKey(VillagerResidentDirectory.PAPER_MANNEQUIN_PROVIDER, entityId.toString())
            ).value()
            .flatMap(snapshot -> VillageBedOwnerKey.parse(snapshot.ownerKey()))
            .flatMap(this.roster::byOwner)
            .map(this.profiles::of);
    }

    @Override
    public Optional<VillagerResidentProfile> byOwnerKey(final OwnerKey ownerKey) {
        this.requireServerThread();
        return VillageBedOwnerKey.parse(ownerKey)
            .flatMap(this.roster::byOwner)
            .map(this.profiles::of);
    }

    @Override
    public ApiResult<VillagerResidentActivity> activity(final ActorId actorId) {
        if (!this.serverThread.getAsBoolean()) {
            return ApiResult.failure(
                ApiOutcome.UNAVAILABLE,
                "server_thread_required",
                "Villagers resident activity must be read on the server thread."
            );
        }
        if (actorId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "actor_required", "An actor id is required.");
        }
        return this.views.get()
            .map(host -> host.activity().activity(actorId))
            .orElseGet(() -> ApiResult.failure(
                ApiOutcome.UNAVAILABLE,
                "villagers_runtime_not_started",
                "The Villagers runtime host has not started."
            ));
    }

    @Override
    public ApiResult<VillagerResidentPolicyActivity> policyActivity(final ActorId actorId) {
        if (!this.serverThread.getAsBoolean()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required",
                "Villagers policy activity must be read on the server thread.");
        }
        if (actorId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "actor_required", "An actor id is required.");
        }
        return this.views.get().map(host -> host.policyActivity().read(actorId))
            .orElseGet(() -> ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started",
                "The Villagers runtime host has not started."));
    }

    @Override
    public ApiResult<List<VillagerWish>> wishlist(final ActorId actorId) {
        if (!this.serverThread.getAsBoolean()) {
            return ApiResult.failure(
                ApiOutcome.UNAVAILABLE, "server_thread_required", "Villagers wishlists must be read on the server thread."
            );
        }
        if (actorId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "actor_required", "An actor id is required.");
        }
        return this.views.get()
            .map(host -> host.wishlists().wishes(actorId))
            .orElseGet(() -> ApiResult.failure(
                ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started", "The Villagers runtime host has not started."
            ));
    }

    @Override
    public ApiResult<VillagerVillageSnapshot> village(final String villageKey) {
        if (!this.serverThread.getAsBoolean()) {
            return ApiResult.failure(
                ApiOutcome.UNAVAILABLE, "server_thread_required", "Villagers villages must be read on the server thread."
            );
        }
        if (villageKey == null || villageKey.isBlank()) {
            return ApiResult.failure(ApiOutcome.INVALID, "village_required", "A village key is required.");
        }
        return this.views.get()
            .map(host -> host.villages().snapshot(villageKey, this.residentsOf(villageKey)))
            .orElseGet(() -> ApiResult.failure(
                ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started", "The Villagers runtime host has not started."
            ));
    }

    private void requireServerThread() {
        if (!this.serverThread.getAsBoolean()) {
            throw new IllegalStateException(
                "Villagers resident lookups must run on the server thread."
            );
        }
    }
}
