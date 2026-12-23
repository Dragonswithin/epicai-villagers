package ai.epic.villagers.population;

import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.villagers.core.VillagerActorListing;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Reconciles active generated villages toward their uncapped physical HOME-bed capacity.
 *
 * <p>Each pass reads Core's complete Villagers actor listing, derives the villages with a
 * nearby player, and fills at most one missing bed, never one that is a player's respawn point
 * ({@link VillagerPlayerBedClaims}), nor one of a village an operator had forgotten ({@link VillagerForgottenVillages}), nor one a
 * resident without a bed may take ({@link VillagerLostBeds}), nor one whose resident is on the roster, whatever Core lists of it
 * ({@link VillagerPopulationSurvey}): the intent is persisted to
 * {@code population-provisions.yml}, submitted through {@link VillagerResidentProvisioner}, and
 * polled on later passes until Core reports the actor live; the resident is then recorded in
 * the {@link VillagerResidentRoster} and the intent removed. An intent whose bed has another resident by
 * then is dropped. An incomplete listing skips the
 * pass rather than treating an unknown registry as an empty village. Server-thread only.</p>
 */
public final class VillagerPopulationCoordinator {
    private static final double PLAYER_ACTIVATION_RADIUS_BLOCKS = 160.0D;

    /** Finds canonical loaded bed heads around a village center. */
    @FunctionalInterface
    interface BedFinder {
        List<Location> find(World world, Location center);
    }

    /** Supplies generated-village centers discovered from player-sent chunks. */
    interface VillageCenters {
        void start();

        void stop();

        List<Location> centers();
    }

    private final ActorService actors;
    private final VillagerResidentRoster roster;
    private final VillagerPopulationProvisionStore store;
    private final VillagerResidentProvisioner provisioner;
    private final VillagerPopulationIdentityPolicy identities;
    private final BedFinder beds;
    private final VillageCenters observations;
    private final Function<UUID, World> worldResolver;
    private final VillagerPopulationSurvey survey;
    private final VillagerReplacementStateView replacements;
    private final LongSupplier clock;
    private final Logger logger;
    private final Map<String, VillagerPopulationProvision> pending;
    private final Map<String, String> lastFailureByBed = new LinkedHashMap<>();
    private InFlight inFlight;
    private String lastTargetKey = "";

    /**
     * Wires the production coordinator from the plugin data folder and Core services.
     *
     * @param plugin owning plugin
     * @param api Core API
     * @param replacements death-replacement coordinator sharing bed reservations
     * @param roster durable resident roster
     * @param presentation character presentation and skin choice
     * @param forgotten the villages whose beds are never filled
     * @param lostBeds the residents without a bed, for whom free beds near them are kept
     * @return the coordinator
     * @throws IOException when persisted provisions are unreadable
     */
    public static VillagerPopulationCoordinator load(
        final JavaPlugin plugin,
        final EpicAiCoreApi api,
        final VillagerReplacementCoordinator replacements,
        final VillagerResidentRoster roster,
        final VillagerResidentPresentation presentation,
        final VillagerForgottenVillages forgotten,
        final VillagerLostBeds lostBeds
    ) throws IOException {
        final Path path = plugin.getDataFolder().toPath().resolve(
            VillagerPopulationProvisionStore.FILE_NAME
        );
        final VillagerPopulationProvisionStore store =
            new VillagerPopulationProvisionStore(path);
        return new VillagerPopulationCoordinator(
            api.actors(),
            VillagerReplacementStateView.of(replacements),
            roster,
            store,
            new VillagerResidentProvisioner(api.mannequins(), api.actors(), presentation),
            new VillagerPopulationIdentityPolicy(),
            lostBeds.keptForTheBedless(forgotten.without(VillagerPlayerBedClaims.paper().unclaimed(new VillagerPhysicalBedScanner()::findBedHeads))),
            new VillagerVillageObservationRegistry(plugin),
            Bukkit::getWorld,
            VillagerPopulationCoordinator::hasNearbyPlayer,
            System::currentTimeMillis,
            plugin.getLogger(),
            store.load()
        );
    }

    VillagerPopulationCoordinator(
        final ActorService actors,
        final VillagerReplacementStateView replacements,
        final VillagerResidentRoster roster,
        final VillagerPopulationProvisionStore store,
        final VillagerResidentProvisioner provisioner,
        final VillagerPopulationIdentityPolicy identities,
        final BedFinder beds,
        final VillageCenters observations,
        final Function<UUID, World> worldResolver,
        final Predicate<Location> activeCenter,
        final LongSupplier clock,
        final Logger logger,
        final Map<String, VillagerPopulationProvision> pending
    ) {
        this.actors = java.util.Objects.requireNonNull(actors, "actors");
        this.replacements = java.util.Objects.requireNonNull(replacements, "replacements");
        this.roster = java.util.Objects.requireNonNull(roster, "roster");
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.provisioner = java.util.Objects.requireNonNull(provisioner, "provisioner");
        this.identities = java.util.Objects.requireNonNull(identities, "identities");
        this.beds = java.util.Objects.requireNonNull(beds, "beds");
        this.observations = java.util.Objects.requireNonNull(observations, "observations");
        this.worldResolver = java.util.Objects.requireNonNull(worldResolver, "worldResolver");
        this.survey = new VillagerPopulationSurvey(
            replacements,
            observations,
            worldResolver,
            java.util.Objects.requireNonNull(activeCenter, "activeCenter")
        );
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
        this.pending = new LinkedHashMap<>(java.util.Objects.requireNonNull(pending, "pending"));
    }

    /** Starts village observation. */
    public void start() {
        this.observations.start();
    }

    /** Stops village observation; an in-flight Core request keeps draining in Core. */
    public void stop() {
        this.observations.stop();
        this.inFlight = null;
    }

    /**
     * Gives up following the provision Core is running for this coordinator, for a park
     * ({@link VillagerResidentParking}); its durable intent stays and is submitted again once the
     * residents are back.
     *
     * @return the abandoned spawn request, for the caller to cancel
     */
    public java.util.Optional<ActorSpawnRequestId> suspend() {
        final java.util.Optional<ActorSpawnRequestId> abandoned =
            java.util.Optional.ofNullable(this.inFlight).map(InFlight::requestId);
        this.inFlight = null;
        return abandoned;
    }

    /**
     * Reports whether population fill is still provisioning a bed's resident, which it records
     * in the roster itself once Core reports the body live.
     *
     * @param owner bed-slot owner key
     * @return true while a provision for that bed is pending
     */
    public boolean provisioning(final VillageBedOwnerKey owner) {
        return this.pending.containsKey(owner.bedSlotKey());
    }

    /** @return persisted provisions not yet confirmed live */
    public int pendingCount() {
        return this.pending.size();
    }

    /**
     * Runs one bounded reconciliation pass.
     *
     * @param admitProvision whether a new Core request may be submitted this pass
     * @return the pass summary
     */
    public PopulationSummary tick(final boolean admitProvision) {
        final VillagerActorListing listing = VillagerActorListing.read(this.actors);
        if (!listing.complete()) {
            return PopulationSummary.failure(
                0, 0, 0, 0, this.pending.size(),
                "actor_registry_unavailable",
                "Core actor listing is incomplete: " + listing.failureCode() + "."
            );
        }
        final List<VillageBedOwnerKey> owners = this.survey.villageOwners(
            listing.actors(),
            this.roster.all(),
            this.pending.values()
        );
        if (this.inFlight != null) {
            return this.pollInFlight();
        }
        if (!this.pending.isEmpty()) {
            final PopulationSummary retried = this.retryPending(admitProvision, owners);
            if (retried != null) {
                return retried;
            }
        }
        final List<VillagerPopulationSurvey.VillageTarget> targets =
            this.survey.activeTargets(owners);
        if (!admitProvision || targets.isEmpty()) {
            return PopulationSummary.idle(targets.size(), this.pending.size());
        }
        final VillagerPopulationSurvey.VillageTarget target = this.nextTarget(targets);
        final List<Location> eligibleBeds = this.beds.find(target.world(), target.center());
        final Set<String> reservedBeds = VillagerPopulationSurvey.reservedBedSlots(owners);
        final List<Location> missingBeds = eligibleBeds.stream()
            .filter(bed -> !reservedBeds.contains(VillagerPhysicalBedScanner.bedSlotKey(bed)))
            .toList();
        final int reserved = VillagerPopulationSurvey.reservedBedsIn(eligibleBeds, reservedBeds);
        if (missingBeds.isEmpty()) {
            return PopulationSummary.observed(
                targets.size(), eligibleBeds.size(), reserved, 0, this.pending.size()
            );
        }
        final VillagerPopulationProvision intent;
        try {
            intent = this.identities.plan(
                missingBeds.getFirst(),
                target.roster(),
                this.reservedNames(),
                this.clock.getAsLong()
            );
        } catch (IllegalStateException failure) {
            return PopulationSummary.failure(
                targets.size(), eligibleBeds.size(), reserved, missingBeds.size(),
                this.pending.size(), "name_catalog_exhausted", failure.getMessage()
            );
        }
        if (!this.persistAdded(intent)) {
            return PopulationSummary.failure(
                targets.size(), eligibleBeds.size(), reserved, missingBeds.size(),
                this.pending.size(), "population_persistence_failed",
                "Could not persist a new village population provision."
            );
        }
        return this.begin(
            intent, target.world(), targets.size(), eligibleBeds.size(), reserved,
            missingBeds.size()
        );
    }

    private PopulationSummary retryPending(
        final boolean admitProvision,
        final List<VillageBedOwnerKey> owners
    ) {
        if (!admitProvision) {
            return PopulationSummary.idle(0, this.pending.size());
        }
        for (VillagerPopulationProvision intent : List.copyOf(this.pending.values())) {
            if (this.takenByAnother(intent)) {
                continue;
            }
            final World world = this.worldResolver.apply(intent.owner().worldUuid());
            final String unavailable = unavailableReason(intent, world);
            if (unavailable != null) {
                this.logFailureOnce(intent, unavailable, "Population bed is not loaded and intact.");
                continue;
            }
            final String conflict = conflictingOwner(intent, owners);
            if (conflict != null) {
                this.logFailureOnce(intent, "bed_owner_conflict", conflict);
                continue;
            }
            return this.begin(intent, world, 0, 0, 0, 0);
        }
        return null;
    }

    /**
     * Drops an intent whose bed belongs to another resident. Its ensure could make a second character for the bed or, with the
     * same profession and gender and so the same owner key, take over that resident's body and row.
     */
    private boolean takenByAnother(final VillagerPopulationProvision intent) {
        final java.util.Optional<VillagerResident> resident = this.roster.byBedSlot(intent.bedSlotKey())
            .filter(recorded -> !recorded.identityId().equals(intent.identityId()));
        if (resident.isEmpty()) {
            return false;
        }
        if (this.persistRemoved(intent)) {
            this.lastFailureByBed.remove(intent.bedSlotKey());
            this.logger.info("Village population provision for bed " + intent.bedSlotKey() + " is dropped: the bed is "
                + resident.orElseThrow().identityName() + "'s, so `" + intent.identityName() + "` is not made.");
        }
        return true;
    }

    private PopulationSummary begin(
        final VillagerPopulationProvision intent,
        final World world,
        final int villages,
        final int eligibleBeds,
        final int reservedBeds,
        final int missingBeds
    ) {
        final VillagerResidentProvisioner.Outcome outcome = this.provisioner.begin(
            intent.owner(),
            intent.identityName(),
            intent.identityId(),
            world
        );
        return switch (outcome) {
            case VillagerResidentProvisioner.Pending pending -> {
                this.inFlight = new InFlight(intent, pending.requestId(), villages, eligibleBeds,
                    reservedBeds, missingBeds);
                yield PopulationSummary.submitted(
                    villages, eligibleBeds, reservedBeds, missingBeds, this.pending.size()
                );
            }
            case VillagerResidentProvisioner.Ready ready -> this.complete(
                intent, ready.actorId(), villages, eligibleBeds, reservedBeds, missingBeds
            );
            case VillagerResidentProvisioner.Failure failure -> {
                this.logFailureOnce(intent, failure.code(), failure.message());
                yield PopulationSummary.failure(
                    villages, eligibleBeds, reservedBeds, missingBeds, this.pending.size(),
                    failure.code(), failure.message()
                );
            }
        };
    }

    private PopulationSummary pollInFlight() {
        final InFlight current = this.inFlight;
        final VillagerResidentProvisioner.Outcome outcome = this.provisioner.poll(
            current.requestId(),
            current.provision().owner()
        );
        return switch (outcome) {
            case VillagerResidentProvisioner.Pending ignored -> PopulationSummary.submitted(
                current.villages(), current.eligibleBeds(), current.reservedBeds(),
                current.missingBeds(), this.pending.size()
            );
            case VillagerResidentProvisioner.Ready ready -> {
                this.inFlight = null;
                yield this.complete(
                    current.provision(), ready.actorId(), current.villages(),
                    current.eligibleBeds(), current.reservedBeds(), current.missingBeds()
                );
            }
            case VillagerResidentProvisioner.Failure failure -> {
                this.inFlight = null;
                this.logFailureOnce(current.provision(), failure.code(), failure.message());
                yield PopulationSummary.failure(
                    current.villages(), current.eligibleBeds(), current.reservedBeds(),
                    current.missingBeds(), this.pending.size(), failure.code(), failure.message()
                );
            }
        };
    }

    private PopulationSummary complete(
        final VillagerPopulationProvision intent,
        final ActorId actorId,
        final int villages,
        final int eligibleBeds,
        final int reservedBeds,
        final int missingBeds
    ) {
        try {
            this.roster.put(intent.resident());
        } catch (IOException failure) {
            this.logger.warning(
                "Could not record village resident " + intent.identityName() + ": "
                    + failure.getMessage()
            );
            return PopulationSummary.failure(
                villages, eligibleBeds, reservedBeds, missingBeds, this.pending.size(),
                "roster_persistence_failed",
                "The NPC is live, but the resident roster could not be written."
            );
        }
        if (!this.persistRemoved(intent)) {
            return PopulationSummary.failure(
                villages, eligibleBeds, reservedBeds, missingBeds, this.pending.size(),
                "population_persistence_failed",
                "The NPC is live, but capacity-fill completion could not be persisted."
            );
        }
        this.lastFailureByBed.remove(intent.bedSlotKey());
        this.logger.info(
            "Filled eligible village bed " + intent.bedSlotKey() + " with "
                + intent.identityName() + " (" + intent.owner().professionId() + ") actor="
                + actorId + "; eligibleBeds=" + eligibleBeds + "."
        );
        return PopulationSummary.spawned(
            villages, eligibleBeds, reservedBeds, missingBeds, this.pending.size(),
            actorId, intent.identityName()
        );
    }

    private Set<String> reservedNames() {
        final Set<String> reserved = new HashSet<>(this.replacements.reservedIdentityNames());
        reserved.addAll(this.roster.identityNames());
        this.pending.values().stream()
            .map(VillagerPopulationProvision::identityName)
            .forEach(reserved::add);
        return reserved;
    }

    private boolean persistAdded(final VillagerPopulationProvision intent) {
        final Map<String, VillagerPopulationProvision> updated =
            new LinkedHashMap<>(this.pending);
        updated.put(intent.bedSlotKey(), intent);
        return this.persist(updated, "Could not persist village population intent.");
    }

    private boolean persistRemoved(final VillagerPopulationProvision intent) {
        final Map<String, VillagerPopulationProvision> updated =
            new LinkedHashMap<>(this.pending);
        updated.remove(intent.bedSlotKey());
        return this.persist(updated, "Could not persist village population completion.");
    }

    private boolean persist(
        final Map<String, VillagerPopulationProvision> updated,
        final String failureMessage
    ) {
        try {
            this.store.save(updated.values());
        } catch (IOException failure) {
            this.logger.warning(failureMessage + " " + failure.getMessage());
            return false;
        }
        this.pending.clear();
        this.pending.putAll(updated);
        return true;
    }

    private VillagerPopulationSurvey.VillageTarget nextTarget(
        final List<VillagerPopulationSurvey.VillageTarget> targets
    ) {
        final VillagerPopulationSurvey.VillageTarget selected = targets.stream()
            .filter(target -> target.key().compareTo(this.lastTargetKey) > 0)
            .findFirst()
            .orElse(targets.getFirst());
        this.lastTargetKey = selected.key();
        return selected;
    }

    private void logFailureOnce(
        final VillagerPopulationProvision intent,
        final String code,
        final String message
    ) {
        final String signature = code + ":" + message;
        if (signature.equals(this.lastFailureByBed.put(intent.bedSlotKey(), signature))) {
            return;
        }
        this.logger.warning(
            "Village population provision remains pending at bed " + intent.bedSlotKey()
                + ": " + code + " " + message
        );
    }

    private static String unavailableReason(
        final VillagerPopulationProvision intent,
        final World world
    ) {
        if (world == null) {
            return "world_unavailable";
        }
        if (!world.isChunkLoaded(intent.owner().bedX() >> 4, intent.owner().bedZ() >> 4)) {
            return "population_chunk_unloaded";
        }
        return VillagerBedBlocks.isBed(world.getBlockAt(
            intent.owner().bedX(),
            intent.owner().bedY(),
            intent.owner().bedZ()
        ).getType()) ? null : "population_bed_missing";
    }

    private static String conflictingOwner(
        final VillagerPopulationProvision intent,
        final Collection<VillageBedOwnerKey> owners
    ) {
        for (VillageBedOwnerKey owner : owners) {
            if (intent.bedSlotKey().equals(owner.bedSlotKey())
                && !intent.owner().equals(owner)) {
                return "Another Villagers owner already reserves bed " + intent.bedSlotKey() + ".";
            }
        }
        return null;
    }

    private static boolean hasNearbyPlayer(final Location center) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.isOnline()
                && player.getWorld().getUID().equals(center.getWorld().getUID())
                && horizontalDistanceSquared(center, player.getLocation())
                    <= PLAYER_ACTIVATION_RADIUS_BLOCKS * PLAYER_ACTIVATION_RADIUS_BLOCKS) {
                return true;
            }
        }
        return false;
    }

    private static double horizontalDistanceSquared(
        final Location left,
        final Location right
    ) {
        final double dx = left.getX() - right.getX();
        final double dz = left.getZ() - right.getZ();
        return dx * dx + dz * dz;
    }

    private record InFlight(
        VillagerPopulationProvision provision,
        ActorSpawnRequestId requestId,
        int villages,
        int eligibleBeds,
        int reservedBeds,
        int missingBeds
    ) {
    }

    /**
     * One pass's outcome.
     *
     * @param activeVillages villages with a nearby player this pass
     * @param eligibleBeds loaded HOME beds found in the selected village
     * @param reservedBeds eligible beds already reserved
     * @param missingBeds eligible beds without a reservation
     * @param pendingProvisions persisted intents not yet live
     * @param attempted whether a provisioning step ran this pass
     * @param spawned whether a resident became live this pass
     * @param code stable summary code
     * @param message readable detail
     * @param actorId live actor when spawned, otherwise null
     * @param identityName live resident name when spawned, otherwise blank
     */
    public record PopulationSummary(
        int activeVillages,
        int eligibleBeds,
        int reservedBeds,
        int missingBeds,
        int pendingProvisions,
        int attempted,
        int spawned,
        String code,
        String message,
        ActorId actorId,
        String identityName
    ) {
        static PopulationSummary idle(final int villages, final int pending) {
            return new PopulationSummary(
                villages, 0, 0, 0, pending, 0, 0, "idle", "idle", null, ""
            );
        }

        static PopulationSummary observed(
            final int villages,
            final int eligible,
            final int reserved,
            final int missing,
            final int pending
        ) {
            return new PopulationSummary(
                villages, eligible, reserved, missing, pending, 0, 0,
                "population_observed", "observed", null, ""
            );
        }

        static PopulationSummary submitted(
            final int villages,
            final int eligible,
            final int reserved,
            final int missing,
            final int pending
        ) {
            return new PopulationSummary(
                villages, eligible, reserved, missing, pending, 1, 0,
                "population_provision_pending", "queued in Core", null, ""
            );
        }

        static PopulationSummary spawned(
            final int villages,
            final int eligible,
            final int reserved,
            final int missing,
            final int pending,
            final ActorId actorId,
            final String name
        ) {
            return new PopulationSummary(
                villages, eligible, reserved, missing, pending, 1, 1,
                "population_ready", "ready", actorId, name
            );
        }

        static PopulationSummary failure(
            final int villages,
            final int eligible,
            final int reserved,
            final int missing,
            final int pending,
            final String code,
            final String message
        ) {
            return new PopulationSummary(
                villages, eligible, reserved, missing, pending, 1, 0,
                code, message, null, ""
            );
        }
    }
}
