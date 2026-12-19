package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorChunkResidencyPolicy;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.actor.ActorSummary;
import ai.epic.core.api.capability.ActorConduct;
import ai.epic.core.api.capability.ActorThreatResponse;
import ai.epic.core.api.capability.ActorHealing;
import ai.epic.core.api.capability.ActorWeaponChoice;
import ai.epic.core.api.capability.HungerMode;
import ai.epic.core.api.capability.MobTargeting;
import ai.epic.core.api.mannequin.MannequinPresentation;
import ai.epic.core.api.mannequin.MannequinService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.behavior.VillagerConductPolicy;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerActorListing;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.population.VillagerResidentPresentation;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.schedule.VillagerScheduleCatalog;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Joins Core's registry with the Villagers roster once per reconciliation pass.
 *
 * <p>For every actor in the Villagers owner namespace the reconciler adopts an unknown bound
 * resident into the roster under the name Core reads back from its body
 * ({@code mannequins().presentation}), except one whose bed population fill is still recording
 * (its provision is pending), which population fill records itself under its own identity, or
 * whose bed a death replacement is filling under a new role, which that replacement records, or whose bed belongs to a
 * village an operator had forgotten ({@link #ignoring}), which is skipped altogether; an unbound body has no presentation to read and may be
 * dead, unloaded, or suspended, so it is only counted. It refreshes the
 * {@link VillagerResidentDirectory}, releases a Core hold that {@link VillagerBedEntries} does
 * not own (the hold Core leaves when a route arrives, fails, or pauses at a goal, or a body
 * Paper saved lying in bed before a restart), selects
 * {@code CORE_TICKETS} residency so the resident keeps ticking in its village, applies the
 * roster presentation once per process for each character the body carries (a death
 * replacement of the same role reuses the actor, and its new name is applied anew), the role's
 * conduct ({@link VillagerConductPolicy}: threat response,
 * hunger mode, paused while the villages rest ({@link #pauseHunger}), mob targeting (the operator's {@code residents.mob-targeting}), weapon choice, emergency healing, collision off) once per process
 * for each character the body carries (live 2026-10-28: a replacement guard's new body had no
 * emergency healing because the reused actor was marked done), and computes the daily phase from the bed world's time:
 * a night guard without a sword and armour keeps a civilian's hours, and an unarmed guard shelters
 * in bed, off duty, while no one else in its village carries a weapon it could be handed (both
 * the maintainer, 2026-10-28), each change of shelter logged. The result is a
 * {@link VillagerResidentCapture} the behavior coordinators read, holding only residents with a
 * live body; each one's village key and center come from every recorded bed
 * ({@link VillagerVillageClusterSupport}), so they stay the same while a neighbour is dead or unloaded. Nothing here submits
 * movement. The roster's temporary seller remains in the directory and keeps its resolved duty
 * phase for player interactions. Its booth is excluded from the village work capture and key memory. Server-thread only.</p>
 */
public final class VillagerResidentReconciler {
    private VillagerResidentView visitingSeller;
    private VillagerResidentCapture lastDuty, lastInteractions;

    /** Returns the usual reconciled duty capture plus the currently enrolled visiting seller, for
     * player requests, activity and physical hunger checks. No autonomous planner receives this view. */
    VillagerResidentCapture interactions(VillagerResidentCapture duty) {
        if (!duty.complete() || visitingSeller==null || !roster.visitingSeller(visitingSeller.resident())) return duty;
        if (lastDuty!=duty) {
            var members = new ArrayList<>(duty.residents());
            members.add(visitingSeller);
            lastInteractions = new VillagerResidentCapture(members,true,duty.capturedTick());
            lastDuty=duty;
        }
        return lastInteractions;
    }

    /** Residents an operator limited to swords for a test ({@code /villagers melee}); the reconciler keeps it so. */
    private final Set<ActorId> meleeOnly = new java.util.HashSet<>();

    /**
     * Limits a resident's weapon choice to swords, or gives its usual choice back, from the next pass.
     *
     * @param actorId the resident
     * @param on true for swords only
     */
    public void meleeOnly(final ActorId actorId, final boolean on) {
        if (on) {
            this.meleeOnly.add(actorId);
        } else {
            this.meleeOnly.remove(actorId);
        }
        // Conduct is applied once per actor; clearing the mark applies the changed weapons on the next pass.
        this.conductApplied.remove(actorId);
    }

    /**
     * Pauses or resumes every resident's hunger. Paused, the conduct applied takes Core's
     * {@code HungerMode.STATIC}: food and saturation stay where they are, so the body neither eats,
     * heals from food nor starves; resumed, it takes its role's mode again. while
     * the villages rest ({@link VillagerEmptyServerRest}) farmers do not farm, so residents who
     * went on eating would empty the village's food, and guard Graham, short of food, starved 87
     * minutes into a rest. A change marks every resident's conduct for the next pass.
     *
     * @param paused whether hunger is paused
     * @return whether this changed it, so the caller can reconcile at once
     */
    public boolean pauseHunger(final boolean paused) {
        if (this.hungerPaused == paused) {
            return false;
        }
        this.hungerPaused = paused;
        this.conductApplied.clear();
        return true;
    }

    private final ActorService actors;
    private final MannequinService mannequins;
    private final VillagerResidentPresentation presentation;
    private final VillagerBedEntries beds;
    private final VillagerResidentRoster roster;
    private final VillagerResidentDirectory directory;
    private final Function<UUID, World> worldResolver;
    private final LongSupplier clock;
    private final Logger logger;
    /** Beds that still stand but are no home, which join their village's beds as any bed does. */
    private VillagerStandingBeds standing;

    /** @param beds beds that still stand but are no home, which go on joining their village's beds */
    void chainWith(final VillagerStandingBeds beds) {
        this.standing = beds;
    }
    private final Predicate<VillageBedOwnerKey> provisioning;
    private Predicate<VillageBedOwnerKey> forgotten = owner -> false;
    private final MobTargeting mobTargeting;
    private final Predicate<ActorId> nightReady;
    /** Whether a resident carries a weapon a guard may fight with. */
    private final Predicate<ActorId> armed;
    /** Guards sheltering at home, unarmed, as last reported. */
    private final java.util.Set<ActorId> sheltering = new java.util.HashSet<>();
    private final Map<ActorId, UUID> presentationApplied = new HashMap<>();

    /** @return the guards sheltering at home unarmed, in bed and off duty, as of the last capture */
    public java.util.Set<ActorId> shelteringUnarmed() {
        return java.util.Set.copyOf(this.sheltering);
    }

    /** The character each body's conduct was applied for; a replacement's new body starts from Core defaults. */
    private final Map<ActorId, UUID> conductApplied = new HashMap<>();
    /** Whether residents' hunger is paused while the villages rest. */
    private boolean hungerPaused;

    /**
     * Creates the reconciler.
     *
     * @param actors Core actor service
     * @param mannequins Core mannequin service for presentation reads and sync
     * @param presentation character presentation and skin choice
     * @param beds bed entries, which own the holds of residents in bed and release stray ones
     * @param roster durable resident roster
     * @param directory live binding index to refresh
     * @param worldResolver loaded-world lookup
     * @param clock wall-clock millis
     * @param logger plugin logger
     * @param provisioning owner keys whose resident population fill or a re-roled death
     *     replacement is still recording
     * @param mobTargeting how mobs treat residents, which every resident is brought to
     */
    public VillagerResidentReconciler(
        final ActorService actors,
        final MannequinService mannequins,
        final VillagerResidentPresentation presentation,
        final VillagerBedEntries beds,
        final VillagerResidentRoster roster,
        final VillagerResidentDirectory directory,
        final Function<UUID, World> worldResolver,
        final LongSupplier clock,
        final Logger logger,
        final Predicate<VillageBedOwnerKey> provisioning,
        final MobTargeting mobTargeting
    ) {
        this(actors, mannequins, presentation, beds, roster, directory, worldResolver, clock, logger, provisioning, mobTargeting,
            actorId -> true, actorId -> true);
    }

    /**
     * Creates the reconciler with the tests of whether a night guard is fit for its watch and a guard is armed.
     *
     * @param nightReady whether a night guard carries a sword and some armour; one that does not
     *     follows the standard schedule and sleeps at night
     * @param armed whether a resident carries a weapon a guard may fight with; an unarmed guard
     *     shelters at home while no one else in its village carries one it could be given
     */
    public VillagerResidentReconciler(
        final ActorService actors,
        final MannequinService mannequins,
        final VillagerResidentPresentation presentation,
        final VillagerBedEntries beds,
        final VillagerResidentRoster roster,
        final VillagerResidentDirectory directory,
        final Function<UUID, World> worldResolver,
        final LongSupplier clock,
        final Logger logger,
        final Predicate<VillageBedOwnerKey> provisioning,
        final MobTargeting mobTargeting,
        final Predicate<ActorId> nightReady,
        final Predicate<ActorId> armed
    ) {
        this.nightReady = java.util.Objects.requireNonNull(nightReady, "nightReady");
        this.armed = java.util.Objects.requireNonNull(armed, "armed");
        this.actors = java.util.Objects.requireNonNull(actors, "actors");
        this.mannequins = java.util.Objects.requireNonNull(mannequins, "mannequins");
        this.presentation = java.util.Objects.requireNonNull(presentation, "presentation");
        this.beds = java.util.Objects.requireNonNull(beds, "beds");
        this.roster = java.util.Objects.requireNonNull(roster, "roster");
        this.directory = java.util.Objects.requireNonNull(directory, "directory");
        this.worldResolver = java.util.Objects.requireNonNull(worldResolver, "worldResolver");
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
        this.provisioning = java.util.Objects.requireNonNull(provisioning, "provisioning");
        this.mobTargeting = java.util.Objects.requireNonNull(mobTargeting, "mobTargeting");
    }

    /**
     * Runs one pass.
     *
     * @param currentTick server tick
     * @return the capture and its summary
     */
    public Result reconcile(final long currentTick) {
        final VillagerActorListing listing = VillagerActorListing.read(this.actors);
        if (!listing.complete()) {
            return new Result(
                VillagerResidentCapture.incomplete(currentTick),
                ReconciliationSummary.incomplete(listing.failureCode())
            );
        }
        int managed = 0;
        int unbound = 0;
        int adopted = 0;
        int released = 0;
        int residencyUpdated = 0;
        int presentationUpdated = 0;
        int deferred = 0;
        final List<VillagerResidentDirectory.LiveResident> live = new ArrayList<>();
        final List<Seed> seeds = new ArrayList<>();
        for (ActorSummary summary : listing.actors()) {
            final VillageBedOwnerKey owner = VillageBedOwnerKey.parse(summary.ownerKey())
                .orElse(null);
            if (owner == null || this.forgotten.test(owner)) {
                // An actor of a forgotten village's bed is never adopted; VillagerForgottenVillages removes it.
                continue;
            }
            managed++;
            final ApiResult<ActorSnapshot> snapshotResult = this.actors.snapshot(summary.actorId());
            if (!snapshotResult.succeeded()) {
                deferred++;
                continue;
            }
            final ActorSnapshot snapshot = snapshotResult.value().orElseThrow();
            VillagerResident resident = this.roster.byOwner(owner).orElse(null);
            if (resident != null && !resident.actorId().equals(snapshot.actorId())) {
                // Core made a new actor under this owner key (an unpark of a resident that had changed beds): the roster follows.
                try {
                    this.roster.body(resident.bedSlotKey(), snapshot.actorId());
                    resident = this.roster.byOwner(owner).orElse(resident);
                } catch (java.io.IOException failure) {
                    this.logger.warning("Could not record the new actor of " + resident.identityName() + ": " + failure.getMessage());
                }
            }
            if (resident != null) {
                live.add(new VillagerResidentDirectory.LiveResident(resident, snapshot));
            }
            if (!snapshot.bindingAvailable()) {
                unbound++;
                continue;
            }
            if (resident == null && this.provisioning.test(owner)) {
                continue;
            }
            if (resident == null) {
                resident = this.adopt(owner, snapshot);
                if (resident == null) {
                    deferred++;
                    continue;
                }
                adopted++;
                live.add(new VillagerResidentDirectory.LiveResident(resident, snapshot));
            }
            if (snapshot.lifecycleState() == ActorLifecycleState.HELD
                && !this.beds.holdsBody(snapshot.actorId())) {
                if (this.beds.releaseStrayHold(snapshot.actorId())) {
                    released++;
                } else {
                    deferred++;
                }
            }
            if (snapshot.chunkResidencyPolicy() != ActorChunkResidencyPolicy.CORE_TICKETS) {
                if (this.actors.setChunkResidencyPolicy(
                    VillagerOwnership.PLUGIN_KEY,
                    snapshot.actorId(),
                    ActorChunkResidencyPolicy.CORE_TICKETS
                ).succeeded()) {
                    residencyUpdated++;
                } else {
                    deferred++;
                }
            }
            if (!resident.identityId().equals(this.presentationApplied.get(snapshot.actorId()))) {
                if (this.applyPresentation(resident)) {
                    this.presentationApplied.put(snapshot.actorId(), resident.identityId());
                    presentationUpdated++;
                } else {
                    deferred++;
                }
            }
            if (!resident.identityId().equals(this.conductApplied.get(snapshot.actorId()))) {
                if (this.applyConduct(snapshot.actorId(), owner.professionId())) {
                    this.conductApplied.put(snapshot.actorId(), resident.identityId());
                } else {
                    deferred++;
                }
            }
            final World world = this.worldResolver.apply(owner.worldUuid());
            if (world == null) {
                deferred++;
                continue;
            }
            final Location position = snapshot.position()
                .filter(current -> current.worldId().equals(world.getUID()))
                .flatMap(current -> VillagerWorldPositions.toLocation(current, this.worldResolver))
                .orElse(null);
            seeds.add(new Seed(resident, snapshot, world, position));
        }
        this.directory.refresh(live);
        final Set<ActorId> liveIds = live.stream()
            .map(entry -> entry.snapshot().actorId())
            .collect(java.util.stream.Collectors.toSet());
        this.presentationApplied.keySet().retainAll(liveIds);
        this.conductApplied.keySet().retainAll(liveIds);
        return new Result(
            new VillagerResidentCapture(this.views(seeds), true, currentTick),
            new ReconciliationSummary(
                managed, unbound, adopted, released, residencyUpdated, presentationUpdated,
                deferred, true, "ok"
            )
        );
    }

    /**
     * Builds the views. Village keys and centers come from every recorded bed, not only the live
     * bodies, so a village keeps its key while a resident is dead, unloaded, or being replaced (live
     * 2026-10-21, raid 8: each death re-keyed village B and reset its alarm, posts, and gather building);
     * village keys also count the beds that stand but are no home ({@link VillagerStandingBeds}).
     */
    private List<VillagerResidentView> views(final List<Seed> seeds) {
        visitingSeller=null;
        lastDuty=null;
        lastInteractions=null;
        final List<VillagerResident> household = this.roster.all().stream()
            .filter(resident -> !roster.visitingSeller(resident))
            .toList();
        final List<VillageBedOwnerKey> recorded = household.stream().map(VillagerResident::owner).toList();
        final Map<ActorId, Location> centers = VillagerVillageClusterSupport.centers(
            household.stream()
                .map(resident -> {
                    // The resident's own actor: one that changed beds no longer has the id its bed derives.
                    final World world = this.worldResolver.apply(resident.owner().worldUuid());
                    return world == null ? null : new VillagerVillageClusterSupport.Member(resident.actorId(), resident.owner(), world);
                })
                .filter(java.util.Objects::nonNull)
                .toList()
        );
        // A bed still standing that no resident may have is part of the place: it keeps joining its village's beds, and only
        // a bed that is gone may split a village (villagers-review, 2026-11-15).
        final List<VillageBedOwnerKey> chained = new ArrayList<>(recorded);
        if (this.standing != null) {
            chained.addAll(this.standing.chaining(recorded, this.worldResolver));
        }
        final Map<String, String> villageKeys = VillagerVillageClusterSupport.recordClusterKeys(chained);
        // Villages where someone other than a guard carries a weapon a guard could be handed.
        final java.util.Set<String> weaponAtHand = new java.util.HashSet<>();
        for (Seed seed : seeds) {
            if (!VillagerRolePolicyCatalog.isGuardRole(seed.resident().owner().professionId()) && this.armed.test(seed.snapshot().actorId())) {
                weaponAtHand.add(villageKeys.getOrDefault(seed.resident().bedSlotKey(), seed.resident().bedSlotKey()));
            }
        }
        final java.util.Set<ActorId> shelteringNow = new java.util.HashSet<>();
        final List<VillagerResidentView> views = new ArrayList<>();
        for (Seed seed : seeds) {
            final String villageKey = villageKeys.getOrDefault(seed.resident().bedSlotKey(), seed.resident().bedSlotKey());
            // An unarmed guard shelters at home, in bed and off duty, until its village has made it a
            // weapon (guards stay unarmed, but a new one shelters indoors until its village
            // makes it a weapon; live, each unarmed guard at village B was shot within a minute). It wakes
            // once someone in its village carries a weapon, so the hand-over can reach it.
            final boolean shelters = VillagerRolePolicyCatalog.isGuardRole(seed.resident().owner().professionId())
                && !this.armed.test(seed.snapshot().actorId()) && !weaponAtHand.contains(villageKey);
            if (shelters) {
                shelteringNow.add(seed.snapshot().actorId());
            }
            // A night guard without a sword and armour keeps a civilian's hours and sleeps at night.
            final VillagerScheduleKind schedule = seed.resident().scheduleKind() == VillagerScheduleKind.NIGHT_GUARD
                && !this.nightReady.test(seed.snapshot().actorId()) ? VillagerScheduleKind.STANDARD : seed.resident().scheduleKind();
            final VillagerDailyPhase phase = shelters ? VillagerDailyPhase.SLEEPING : VillagerScheduleCatalog
                .window(schedule)
                .phase(seed.world().getTime());
            final boolean onDuty = !shelters && VillagerRolePolicyCatalog.isGuardRole(
                seed.resident().owner().professionId()
            ) && schedule != VillagerScheduleKind.STANDARD && VillagerScheduleCatalog.onGuardDuty(
                schedule, seed.world().getTime()
            );
            var view = new VillagerResidentView(
                seed.resident(),
                seed.snapshot(),
                seed.world(),
                seed.position(),
                phase,
                onDuty,
                villageKey,
                centers.getOrDefault(seed.snapshot().actorId(), seed.world().getBlockAt(
                    seed.resident().owner().bedX(), seed.resident().owner().bedY(), seed.resident().owner().bedZ()
                ).getLocation())
            );
            if (roster.visitingSeller(seed.resident())) visitingSeller=view;
            else views.add(view);
        }
        for (Seed seed : seeds) {
            final ActorId actorId = seed.snapshot().actorId();
            if (shelteringNow.contains(actorId) && this.sheltering.add(actorId)) {
                this.logger.info("Guard " + seed.resident().identityName() + " shelters at home until its village makes it a weapon.");
            } else if (!shelteringNow.contains(actorId) && this.sheltering.remove(actorId)) {
                this.logger.info("Guard " + seed.resident().identityName() + " leaves its shelter: "
                    + (this.armed.test(actorId) ? "it is armed." : "a weapon is at hand in its village."));
            }
        }
        return views;
    }

    /** Sets which beds belong to villages an operator had forgotten; their actors are neither counted nor adopted. */
    public void ignoring(final Predicate<VillageBedOwnerKey> forgotten) {
        this.forgotten = java.util.Objects.requireNonNull(forgotten, "forgotten");
    }

    private VillagerResident adopt(final VillageBedOwnerKey owner, final ActorSnapshot snapshot) {
        final String name = this.mannequins.presentation(owner.ownerKey()).value()
            .map(MannequinPresentation::displayName)
            .filter(value -> !value.isBlank())
            .orElse("Resident");
        final VillagerResident resident = new VillagerResident(
            owner,
            UUID.randomUUID(),
            name,
            VillagerScheduleCatalog.defaultKind(
                snapshot.actorId().value(), owner.professionId(), "", List.of()
            ),
            this.clock.getAsLong(),
            // The actor Core lists, which a body that changed beds keeps under its new key.
            snapshot.actorId()
        );
        try {
            this.roster.put(resident);
        } catch (IOException failure) {
            this.logger.warning(
                "Could not adopt Villagers actor " + snapshot.actorId() + " into the roster: "
                    + failure.getMessage()
            );
            return null;
        }
        this.logger.info(
            "Adopted unrecorded Villagers actor " + snapshot.actorId() + " at bed "
                + owner.bedSlotKey() + " as `" + name + "`."
        );
        return resident;
    }

    /**
     * Brings a resident's conduct to its role's policy once per character a body carries: the threat response
     * (its reaction, whether player strikes are answered, and whether it fights cornered),
     * hunger mode, mob targeting, weapon choice and emergency healing, which residents spawned
     * before a policy change lack, and
     * collision off, because a body Villagers made collide for a fight keeps that flag through a
     * restart that interrupted the fight.
     */
    private boolean applyConduct(final ActorId actorId, final String professionId) {
        final ApiResult<ActorConduct> current = this.actors.conduct(actorId);
        if (!current.succeeded()) {
            return false;
        }
        final ActorConduct conduct = current.value().orElseThrow();
        final ActorThreatResponse wanted = VillagerConductPolicy.threatResponse(professionId);
        if ((conduct.threatResponse().reaction() != wanted.reaction()
            || !conduct.threatResponse().refuges().equals(wanted.refuges())
            || conduct.threatResponse().answerPlayerStrikes() != wanted.answerPlayerStrikes()
            || conduct.threatResponse().fightsWhenCornered() != wanted.fightsWhenCornered())
            && !this.actors.setThreatResponse(VillagerOwnership.PLUGIN_KEY, actorId, wanted).succeeded()) {
            return false;
        }
        final HungerMode hunger = this.hungerPaused ? HungerMode.STATIC : VillagerConductPolicy.hungerMode(professionId);
        if (conduct.hunger() != hunger
            && !this.actors.setHungerMode(VillagerOwnership.PLUGIN_KEY, actorId, hunger).succeeded()) {
            return false;
        }
        final MobTargeting targeting = this.mobTargeting;
        if (conduct.mobTargeting() != targeting
            && !this.actors.setMobTargeting(VillagerOwnership.PLUGIN_KEY, actorId, targeting).succeeded()) {
            return false;
        }
        final ActorWeaponChoice weapons = this.meleeOnly.contains(actorId)
            ? ActorWeaponChoice.HELD.withCarriedWeapons(ai.epic.villagers.role.VillagerGuardKit.SWORDS.stream()
                .map(ai.epic.core.api.inventory.ItemSpec::of).toList())
            : VillagerConductPolicy.weaponChoice(professionId);
        final ApiResult<ActorWeaponChoice> currentWeapons = this.actors.weaponChoice(actorId);
        if (!currentWeapons.succeeded()) {
            return false;
        }
        if (!currentWeapons.value().orElseThrow().equals(weapons)
            && !this.actors.setWeaponChoice(VillagerOwnership.PLUGIN_KEY, actorId, weapons).succeeded()) {
            return false;
        }
        final ActorHealing healing = VillagerConductPolicy.healing(professionId);
        final ApiResult<ActorHealing> currentHealing = this.actors.healing(actorId);
        if (!currentHealing.succeeded()) {
            return false;
        }
        if (!currentHealing.value().orElseThrow().equals(healing)
            && !this.actors.setHealing(VillagerOwnership.PLUGIN_KEY, actorId, healing).succeeded()) {
            return false;
        }
        return !conduct.collidable()
            || this.actors.setCollidable(VillagerOwnership.PLUGIN_KEY, actorId, false).succeeded();
    }

    private boolean applyPresentation(final VillagerResident resident) {
        return this.mannequins.updatePresentation(
            VillagerOwnership.PLUGIN_KEY,
            resident.owner().ownerKey(),
            this.presentation.of(resident)
        ).succeeded();
    }

    private record Seed(
        VillagerResident resident,
        ActorSnapshot snapshot,
        World world,
        Location position
    ) {
    }

    /**
     * One pass's capture and summary.
     *
     * @param capture resident views for the behavior coordinators
     * @param summary counts for logging
     */
    public record Result(VillagerResidentCapture capture, ReconciliationSummary summary) {
    }

    /**
     * Counts from one pass.
     *
     * @param managed Villagers-owned actors seen
     * @param unbound actors with no live body (dead, unloaded, or simulated)
     * @param adopted actors recorded into the roster this pass
     * @param released stray durable holds released
     * @param residencyUpdated actors switched to {@code CORE_TICKETS}
     * @param presentationUpdated presentations applied
     * @param deferred steps that failed and will retry
     * @param listingComplete whether Core's registry listing completed
     * @param code {@code ok} or the listing failure code
     */
    public record ReconciliationSummary(
        int managed,
        int unbound,
        int adopted,
        int released,
        int residencyUpdated,
        int presentationUpdated,
        int deferred,
        boolean listingComplete,
        String code
    ) {
        static ReconciliationSummary incomplete(final String code) {
            return new ReconciliationSummary(0, 0, 0, 0, 0, 0, 0, false, code);
        }

        /** @return whether anything changed this pass */
        public boolean changed() {
            return this.adopted > 0 || this.released > 0 || this.residencyUpdated > 0
                || this.presentationUpdated > 0;
        }
    }
}
