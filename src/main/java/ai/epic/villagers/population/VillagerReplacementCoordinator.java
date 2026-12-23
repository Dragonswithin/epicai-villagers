package ai.epic.villagers.population;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.core.api.actor.ActorSummary;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.mannequin.MannequinSpawnPlacement;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.core.VillagerActorListing;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.runtime.VillagerDeathPlaces;
import ai.epic.villagers.runtime.VillagerFeatureStandpointResolver;
import ai.epic.villagers.runtime.VillagerVillageClusterSupport;
import ai.epic.villagers.schedule.VillagerScheduleCatalog;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Captures durable death debt for Villagers residents and admits one replacement per village
 * night, at its dawn ({@link VillagerNightlyReplacementAdmission}); a bed passed over at a dawn whose
 * admission is spent records {@code replacement_night_admission_spent} as its last refusal. A resident
 * whose body Core lost is put back the same way, as itself ({@link #recordBodyMissing}).
 *
 * <p>Core publishes an {@code ACTOR_LIFECYCLE} event whose typed detail is an
 * {@code ActorLifecycle} {@code DIED} transition with the damage type's path the moment a
 * controlled mannequin dies; {@link #onLifecycleEvent} hands each one to
 * {@link #recordDeath}, which resolves the resident through the {@link VillagerResidentDirectory}
 * or, for a body not indexed yet, through the owner key Core still registers. The debt keeps the
 * bed slot, gender, profession, and rhythm and chooses a fresh name, except that a dead civilian
 * in a village short of guards ({@link VillagerGuardStaffing}, counting the other beds and the
 * roles their pending replacements take) is replaced by a guard on the next shift. When the debt
 * is recorded, the dead actor is removed with {@code actors().remove} at once (Minds, as director, 2026-11-14: a dead
 * actor left until its replacement came was reported body-missing at every start), and so is one reported body-missing
 * whose bed already waits for a new character; when the debt is eligible, any dead actor Core still registers is
 * removed again, the replacement's owner key is ensured through
 * {@link VillagerResidentProvisioner}, and the roster row is replaced once Core reports the new
 * body live. A bed buried deeper under its column's top block than
 * {@link VillagerPhysicalBedScanner#MAXIMUM_DEPTH_BLOCKS}, which population fill no longer counts
 * as a village bed, gets no replacement, nor does a bed of a village an operator had forgotten
 * ({@link #retireForgotten}, asked by {@link VillagerForgottenVillages}), nor a guest's place that stands for the bed
 * it did not have ({@link #guestSlots}), and nor does a bed that has become a player's respawn
 * point ({@link VillagerPlayerBedClaims}; no resident takes a player's bed): once
 * the dead body is removed, the debt and the roster row go, so the bed keeps no resident. None of that costs a living
 * character its row, whether it has a bed or a guest's synthetic slot: it keeps bed and goods until it is
 * back. When its place is buried, it is put back at a checked, dry surface stance in that loaded column and waits for one.
 * A player's claim holds its return until the respawn point moves and leaves a guest on its journey.
 * An observed death takes precedence over an earlier lost-body report for the same guest and withdraws its pending ensure. Each recorded death is reported to the
 * {@link VillagerResidentObserver} so the public event service can retire the identity. A village
 * the host calls alarmed ({@link #holdWhileAlarmed}) and a bed it calls unsafe
 * ({@link #holdUnsafePlaces}) get no replacement for the time being. At an otherwise open dawn,
 * an observed hostile at a loaded replacement bed also defers its request before the village
 * spends the night's admission, when {@link VillagerBedsideThreats} judges that it sees the bed or can walk to it
 * (a mob sealed in a cave below does not). A partial observation can identify a hostile but cannot clear
 * the host's own alarm or remembered danger. The operator's explicit forced pass bypasses
 * these ordinary admission checks.</p>
 *
 * <p>An existing debt is eligible even if its last resident died and no player loads the bed. If its
 * bed or the complete live hostile footprint is unavailable, one owner-bound non-generating Core
 * lease can prepare it. Each poll rechecks the current gates; a saved bed or partial empty
 * observation cannot admit a body. Failed sites rotate behind other debts. A successful lease
 * lasts through the Core ensure or its own hard expiry. Parking and shutdown release it.
 * The explicit forced operator recovery keeps its previous saved-bed path. Server-thread only.</p>
 */
public final class VillagerReplacementCoordinator {
    static final long DEATH_COOLDOWN_MILLIS = 60_000L;

    private final Logger logger;
    /** Told of each bed retired as no home that still stands, which goes on joining its village's beds. */
    private java.util.function.Consumer<ai.epic.villagers.subject.VillageBedOwnerKey> stillStanding = owner -> { };

    /**
     * @param standing told of each bed retired as no home that still stands, so it goes on joining its village's beds
     *     (villagers-review, 2026-11-15: a buried bed retired in the middle of a village must not split it)
     */
    public void stillStanding(final java.util.function.Consumer<ai.epic.villagers.subject.VillageBedOwnerKey> standing) {
        this.stillStanding = java.util.Objects.requireNonNull(standing, "standing");
    }
    private java.util.function.Predicate<ActorId> bodilessOnPurpose = actorId -> false;
    private final VillagerPlayerBedClaims claims;
    private final ActorService actors;
    private final VillagerResidentRoster roster;
    private final VillagerResidentDirectory directory;
    private final VillagerReplacementDebtStore store;
    private final VillagerResidentProvisioner provisioner;
    private final VillagerIdentityNameCatalog names;
    private final Function<UUID, World> worldResolver;
    private final LongSupplier clock;
    private java.util.function.ToLongFunction<World> worldTime = World::getFullTime;

    /** Selects the time source for this coordinator's own dawn admissions. */
    void worldTime(final java.util.function.ToLongFunction<World> time) {
        this.worldTime = java.util.Objects.requireNonNull(time);
    }
    private final VillagerResidentObserver observer;
    private final Map<String, VillagerReplacementDebt> debts;
    private java.util.function.Predicate<String> alarmed = village -> false;
    /** Current danger at a physical admission site, including a guest's actual surface stance. */
    @FunctionalInterface
    public interface UnsafePlace {
        /** @return whether the block in the given world is held by a remembered danger */
        boolean holds(UUID world, int x, int y, int z);
    }

    private UnsafePlace unsafePlace = (world, x, y, z) -> false;
    private java.util.function.Predicate<String> guestSlots = slot -> false;
    /** Whether a bed's house, by its village, is open to the outside with recorded blocks gone; empty answers no. */
    private java.util.function.BiPredicate<String, VillageBedOwnerKey> openHouse = (village, bed) -> false;
    /** A closed place in a village a replacement arrives at while its own house is open; none until the host says. */
    private java.util.function.Function<String, java.util.Optional<WorldPosition>> shelter = village -> java.util.Optional.empty();
    private final VillagerNightlyReplacementAdmission nightlyAdmission =
        new VillagerNightlyReplacementAdmission();
    private final Map<String, String> lastFailureByBed = new LinkedHashMap<>();
    private final VillagerUnloadedBedReads bedReads;
    private final PerceptionService perception;
    /** A current village raid veto before physical admission. Homes are needed only if a raid actually exists. */
    @FunctionalInterface
    public interface ReplacementRaid {
        boolean holds(String village, World world, java.util.function.Supplier<List<VillageBedOwnerKey>> homes);
    }

    private ReplacementRaid raid = (village, world, homes) -> false;
    private InFlight inFlight;
    private final Function<ai.epic.core.api.WorldPosition, VillagerReplacementFootprint> footprints;
    private final Map<String, Long> retryAfter = new LinkedHashMap<>();
    private String lastProbed;
    private String retainedBed;
    private VillagerReplacementFootprint retained;
    private long retainStarted;
    private boolean waitingForArea;
    private boolean openedThisPass;
    private boolean areaReadyThisPass;
    private static final long PREPARE_MILLIS = 20_000L;
    private static final long RETRY_MILLIS = 30_000L;

    /**
     * Wires the production coordinator.
     *
     * @param plugin owning plugin supplying the data folder and logger
     * @param api Core API
     * @param roster durable resident roster
     * @param directory live binding index refreshed by the runtime
     * @param observer told about each recorded death
     * @param presentation character presentation and skin choice
     * @return the coordinator
     * @throws IOException when persisted debts are unreadable
     */
    public static VillagerReplacementCoordinator load(
        final JavaPlugin plugin,
        final EpicAiCoreApi api,
        final VillagerResidentRoster roster,
        final VillagerResidentDirectory directory,
        final VillagerResidentObserver observer,
        final VillagerResidentPresentation presentation,
        final ai.epic.villagers.storage.VillagerDatabase database
    ) throws IOException {
        return load(plugin.getLogger(), api, api.actors(),
            new VillagerResidentProvisioner(api.mannequins(), api.actors(), presentation),
            roster, directory, observer, database);
    }

    /** Loads a coordinator with the caller's already-scoped actor services and database. */
    public static VillagerReplacementCoordinator load(
        final Logger logger, final EpicAiCoreApi api, final ActorService actors,
        final VillagerResidentProvisioner provisioner, final VillagerResidentRoster roster,
        final VillagerResidentDirectory directory, final VillagerResidentObserver observer,
        final ai.epic.villagers.storage.VillagerDatabase database
    ) throws IOException {
        final VillagerReplacementDebtStore store = new VillagerReplacementDebtStore(database);
        return new VillagerReplacementCoordinator(
            logger,
            actors,
            roster,
            directory,
            store,
            provisioner,
            new VillagerIdentityNameCatalog(),
            Bukkit::getWorld,
            System::currentTimeMillis,
            observer,
            VillagerPlayerBedClaims.paper(),
            api.survey(),
            api.perception(),
            store.load()
        );
    }

    VillagerReplacementCoordinator(
        final Logger logger,
        final ActorService actors,
        final VillagerResidentRoster roster,
        final VillagerResidentDirectory directory,
        final VillagerReplacementDebtStore store,
        final VillagerResidentProvisioner provisioner,
        final VillagerIdentityNameCatalog names,
        final Function<UUID, World> worldResolver,
        final LongSupplier clock,
        final VillagerResidentObserver observer,
        final VillagerPlayerBedClaims claims,
        final WorldSurveyService survey,
        final PerceptionService perception,
        final Map<String, VillagerReplacementDebt> debts
    ) {
        this.claims = java.util.Objects.requireNonNull(claims, "claims");
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
        this.actors = java.util.Objects.requireNonNull(actors, "actors");
        this.roster = java.util.Objects.requireNonNull(roster, "roster");
        this.directory = java.util.Objects.requireNonNull(directory, "directory");
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.provisioner = java.util.Objects.requireNonNull(provisioner, "provisioner");
        this.names = java.util.Objects.requireNonNull(names, "names");
        this.worldResolver = java.util.Objects.requireNonNull(worldResolver, "worldResolver");
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
        this.observer = java.util.Objects.requireNonNull(observer, "observer");
        this.debts = new LinkedHashMap<>(debts);
        this.bedReads = new VillagerUnloadedBedReads(survey, clock);
        this.footprints = center -> VillagerReplacementFootprint.at(survey, center);
        this.perception = java.util.Objects.requireNonNull(perception, "perception");
    }

    /** Forgets transient admission state; durable debts stay persisted. */
    public void stop() {
        this.closeFootprint();
        this.retryAfter.clear();
        this.lastProbed = null;
        this.nightlyAdmission.clear();
        this.lastFailureByBed.clear();
        this.bedReads.clear();
        this.inFlight = null;
    }

    /**
     * Gives up following the provision Core is running for this coordinator, for a park
     * ({@link VillagerResidentParking}); its durable intent stays and is submitted again once the
     * residents are back.
     *
     * @return the abandoned spawn request, for the caller to cancel
     */
    public Optional<ActorSpawnRequestId> suspend() {
        this.closeFootprint();
        this.retryAfter.clear();
        this.lastProbed = null;
        final Optional<ActorSpawnRequestId> abandoned =
            Optional.ofNullable(this.inFlight).map(InFlight::requestId);
        this.inFlight = null;
        return abandoned;
    }

    /**
     * Records a death or a lost body from Core's {@code ACTOR_LIFECYCLE} stream.
     *
     * @param event Core event; anything but a death ({@code ActorLifecycle} {@code DIED}) or a lost
     *     body ({@code BODY_MISSING}) is ignored
     */
    public void onLifecycleEvent(final CoreEvent event) {
        if (event.actorId().isPresent()
            && event.detail().orElse(null) instanceof CoreEventDetail.ActorLifecycle lifecycle) {
            switch (lifecycle.transition()) {
                case DIED -> this.recordDeath(event.actorId().orElseThrow(), lifecycle.damageTypeKey().orElse("unknown"),
                    lifecycle.killerEntityType());
                case BODY_MISSING -> this.recordBodyMissing(event.actorId().orElseThrow(), event.stableReference().orElse("its recorded position"));
                default -> { }
            }
        }
    }

    /**
     * Queues putting back, at its bed, a resident whose body Core could not find at startup
     * ({@code BODY_MISSING}, API 2.103; same identity, after the test server's unclean stop
     * left farmer 0b6b6c2c unbound). The debt keeps the character's identity, name, owner key and
     * rhythm ({@link VillagerReplacementDebt#restore}), is eligible at once, and follows a death's
     * replacement from there (a travelling trader on the road, bodiless by design, is left alone,
     * {@link #sparingBodiless}): the unbound actor is removed, a new body is ensured at the next dawn,
     * and it carries nothing, since the inventory was on the lost body. A body that binds again
     * first clears the debt. No death is reported. An actor Core has dropped altogether, as a trader's on the
     * road, is still found by the roster, which keeps its ID.
     *
     * @param actorId Core actor whose body is missing
     * @param reference Core's recorded position of the body, {@code world,x,y,z}
     * @return the queue outcome, or empty when the actor is not a Villagers resident
     */
    public Optional<QueueResult> recordBodyMissing(final ActorId actorId, final String reference) {
        final VillagerResident resident = this.directory.residentForActor(actorId)
            .or(() -> this.residentByOwnerKey(actorId))
            .or(() -> this.roster.all().stream().filter(recorded -> recorded.actorId().equals(actorId)).findFirst())
            .orElse(null);
        if (resident == null) {
            return Optional.empty();
        }
        final VillagerReplacementDebt death = this.debts.get(resident.bedSlotKey());
        if (death != null && !death.restore()) {
            // It died before, and a new character is pending for its bed: the old actor is removed, not put back
            // (Minds, as director, 2026-11-14: Victoria of 775 drowned on 2026-11-13 and her actor was reported
            // body-missing at every start since).
            this.removeDead(actorId, resident.identityName());
            return Optional.of(QueueResult.accepted("replacement_already_pending", death));
        }
        if (this.bodilessOnPurpose.test(actorId)) {
            // A travelling trader on the road has no body by design (Core's simulated transit): it is not lost.
            this.logger.info("Village NPC `" + resident.identityName() + "` has no body at " + reference
                + " because it is a trader on the road; it is not put back.");
            return Optional.empty();
        }
        final long now = this.clock.getAsLong();
        final QueueResult queued = this.enqueue(new VillagerReplacementDebt(
            resident.identityId(), resident.owner(), resident.scheduleKind(), resident.identityName(),
            resident.identityName(), now, now, false
        ));
        if ("replacement_queued".equals(queued.code())) {
            this.logger.info("Village NPC `" + resident.identityName() + "` has no body at " + reference
                + "; it is put back at bed " + resident.bedSlotKey() + ", carrying nothing.");
        } else if (!queued.accepted()) {
            this.logger.warning("Could not queue putting back village NPC `" + resident.identityName() + "`: "
                + queued.code() + " " + queued.message());
        }
        return Optional.of(queued);
    }

    /**
     * Queues putting back, as itself, a resident Core no longer has an actor for, such as a traveller lost at an unpark
     * or one {@link VillagerLostResidents} finds.
     *
     * @param resident the roster's resident
     * @param reference where it was lost, for the log
     * @return the queue outcome, or empty when a debt already waits for its slot
     */
    public Optional<QueueResult> putBack(final VillagerResident resident, final String reference) {
        if (this.debts.containsKey(resident.bedSlotKey())) {
            return Optional.empty();
        }
        final long now = this.clock.getAsLong();
        final QueueResult queued = this.enqueue(new VillagerReplacementDebt(
            resident.identityId(), resident.owner(), resident.scheduleKind(), resident.identityName(),
            resident.identityName(), now, now, false
        ));
        this.logger.info("Village NPC `" + resident.identityName() + "` has no actor in Core on " + reference
            + "; it is put back at its place " + resident.bedSlotKey() + ", carrying nothing (" + queued.code() + ").");
        return Optional.of(queued);
    }

    /**
     * Records a replacement debt for a Villagers resident whose body has just died.
     *
     * @param actorId Core actor whose body died
     * @param cause Core's damage type path, such as {@code mob_attack}
     * @return the queue outcome, or empty when the actor is not a Villagers resident
     */
    public Optional<QueueResult> recordDeath(final ActorId actorId, final String cause) {
        return this.recordDeath(actorId, cause, Optional.empty());
    }

    /**
     * @param openHouse whether a bed's house, by its village key, is open to the outside with recorded blocks gone: a
     *     replacement is not brought there until it is mended ("Hold until closed")
     */
    public void openHouse(final java.util.function.BiPredicate<String, VillageBedOwnerKey> openHouse) {
        this.openHouse = java.util.Objects.requireNonNull(openHouse, "openHouse");
    }

    /**
     * Sets where a replacement whose house is open arrives instead of its bed ("Hold until closed": "It
     * arrives as a bedless guest in a closed house, sleeping on a straw bed by your guest rule, and takes its own bed once
     * the house is repaired"). It keeps its own bed's slot; the night rhythm makes it a guest while the house is open.
     *
     * @param shelter a stance inside a closed building of a village, by its village key; empty holds the replacement
     */
    public void shelter(final java.util.function.Function<String, java.util.Optional<WorldPosition>> shelter) {
        this.shelter = java.util.Objects.requireNonNull(shelter, "shelter");
    }

    /**
     * As {@link #recordDeath(ActorId, String)}, the log naming what killed the resident: vanilla types a creeper's blast
     * {@code player_explosion}, as any explosion with an attacker (live 2026-12-01 on the test server, "That is clearly not
     * correct as no players have been online").
     *
     * @param actorId the dead actor
     * @param cause the killing damage type's path, as observers receive it
     * @param killer the killing entity's type key from Core (API 3.51), empty when no entity killed it
     * @return the queue result, or empty when the actor is no resident
     */
    public Optional<QueueResult> recordDeath(final ActorId actorId, final String cause, final Optional<String> killer) {
        final VillagerResident resident = this.directory.residentForActor(actorId)
            .or(() -> this.residentByOwnerKey(actorId))
            .orElse(null);
        if (resident == null) {
            return Optional.empty();
        }
        final QueueResult queued = this.queue(
            resident.owner(),
            resident.scheduleKind(),
            resident.identityName(),
            this.clock.getAsLong() + DEATH_COOLDOWN_MILLIS,
            this.guestSlots.test(resident.bedSlotKey())
        );
        if (queued.accepted()) {
            // The dead body's actor goes now, not when the replacement comes: an actor with no body is reported
            // body-missing at every start until then (Minds, as director, 2026-11-14).
            this.removeDead(actorId, resident.identityName());
        }
        if (queued.accepted() && "replacement_queued".equals(queued.code())) {
            this.observer.residentDied(resident, cause);
            this.logger.info(
                "Recorded nightly replacement for village NPC `" + resident.identityName()
                    + "` (died: " + cause + killer.map(type -> " by " + type).orElse("") + ") at bed " + resident.bedSlotKey()
                    + "; new identity `" + queued.debt().replacementName() + "` ("
                    + queued.debt().owner().professionId() + ") is pending."
            );
        } else if (!"replacement_already_pending".equals(queued.code())) {
            this.logger.warning(
                "Could not record village NPC death replacement: "
                    + queued.code() + " " + queued.message()
            );
        }
        return Optional.of(queued);
    }

    /**
     * Queues a replacement for a death Villagers did not observe, such as one while it was not
     * running.
     *
     * @param owner bed-slot owner key
     * @param schedule rhythm for the new character
     * @param deceasedName name to reserve away from the replacement
     * @return the queue outcome
     */
    public QueueResult queueRecovery(
        final VillageBedOwnerKey owner,
        final VillagerScheduleKind schedule,
        final String deceasedName
    ) {
        return this.queue(owner, schedule, deceasedName, this.clock.getAsLong(), false);
    }

    /** Removes a dead resident's Core actor; one Core no longer knows is already gone, and a failure is tried again at the debt. */
    private void removeDead(final ActorId actorId, final String name) {
        final ApiResult<ActorId> removed = this.actors.remove(VillagerOwnership.PLUGIN_KEY, actorId);
        if (removed.succeeded()) {
            this.logger.info("Village NPC `" + name + "` is dead: its Core actor " + actorId + " is removed.");
        } else if (removed.outcome() != ApiOutcome.NOT_FOUND) {
            this.logger.warning("Village NPC `" + name + "` is dead, but its Core actor " + actorId + " was not removed now: "
                + removed.code() + "; it is removed when its replacement comes.");
        }
    }

    /** @return one ordinary bounded reconciliation pass */
    public VillagerReplacementSummary tick() {
        return this.reconcile(false);
    }

    /**
     * Tells which residents have no body on purpose, so a {@code BODY_MISSING} for one is not taken
     * for a lost body: a travelling trader on the road (Villagers API 2.15).
     *
     * @param bodiless accepts an actor that is bodiless by design now
     */
    /** Identifies synthetic guest places. Death ends that place and a missing living guest keeps its own identity there. */
    public void guestSlots(final java.util.function.Predicate<String> guestSlots) {
        this.guestSlots = java.util.Objects.requireNonNull(guestSlots, "guestSlots");
    }

    public void sparingBodiless(final java.util.function.Predicate<ActorId> bodiless) {
        this.bodilessOnPurpose = java.util.Objects.requireNonNull(bodiless, "bodiless");
    }

    /**
     * Holds every replacement of a village while its alarm is up, a raid included, so no resident
     * appears in the middle of one (the maintainer, 2026-10-28; live, a replacement carpenter spawned at its bed
     * mid-raid and was killed two minutes later), or, as the host passes it, while it is night there
     * (live 2026-10-28: a replacement miner spawned at night in a home a zombie held and died in 20
     * seconds). An operator-forced pass is not held.
     *
     * @param alarmed whether a village's replacements wait now, by village key, read each pass
     */
    public void holdWhileAlarmed(final java.util.function.Predicate<String> alarmed) {
        this.alarmed = java.util.Objects.requireNonNull(alarmed, "alarmed");
    }

    /**
     * Holds the replacement at a bed the host calls unsafe now: one near a place where a mob killed a resident and
     * that no resident has since seen clear (the runtime's {@code VillagerDeathPlaces}; live 2026-11-12, a
     * replacement appeared by day in a house where a zombie stood and lived six seconds). An operator-forced pass
     * is not held.
     *
     * @param unsafePlace whether a bed or a guest's actual return site is unsafe, read each pass
     */
    public void holdUnsafePlaces(final UnsafePlace unsafePlace) {
        this.unsafePlace = java.util.Objects.requireNonNull(unsafePlace, "unsafePlace");
    }

    /** Supplies the current vanilla raid check for a candidate's village, independent of an awake roster. */
    public void holdDuringRaid(final ReplacementRaid raid) {
        this.raid = java.util.Objects.requireNonNull(raid);
    }

    /** Whether the host must poll this accepted operation between ordinary admission rounds. */
    public boolean preparingReplacement() {
        return this.retained != null || this.inFlight != null;
    }

    /** At empty-server rest, only poll an outstanding attempt or a durable debt due in a loaded world's dawn. */
    public void tickAtRest() {
        final long now = this.clock.getAsLong();
        if (this.inFlight != null || this.retained != null || this.debts.values().stream()
            .filter(debt -> now >= debt.eligibleAtMillis())
            .map(debt -> this.worldResolver.apply(debt.owner().worldUuid())).filter(java.util.Objects::nonNull)
            .anyMatch(world -> VillagerNightlyReplacementAdmission.dawn(this.worldTime.applyAsLong(world)))) {
            this.tick();
        }
    }

    /** @return one operator-forced pass ignoring cooldown and nightly admission */
    public VillagerReplacementSummary forceOne() {
        return this.reconcile(true);
    }

    /**
     * Reports whether a pending replacement will fill a bed under an owner key no roster row has
     * yet: a dead civilian's bed coming back as a guard. The reconciler must not adopt that body
     * while it is being provisioned; this coordinator records it once Core reports it live.
     *
     * @param owner the owner key a body registers under
     * @return true while a re-roled replacement for it is pending
     */
    public boolean replacing(final VillageBedOwnerKey owner) {
        final VillagerReplacementDebt debt = this.debts.get(owner.bedSlotKey());
        return debt != null && debt.owner().equals(owner) && !debt.deceasedOwner().equals(owner);
    }

    /**
     * Reports whether a new character is being put in a bed slot: a death replacement, not a restore
     * of the same character, whose Core ensure was submitted and that is not recorded yet. Its new
     * body may already be live under the dead character's roster row, so public reads answer
     * {@code resident_replacing} meanwhile (Villagers API 2.4.1).
     *
     * @param bedSlotKey the bed slot
     * @return true while the slot's replacement is completing
     */
    public boolean replacingCharacter(final String bedSlotKey) {
        final VillagerReplacementDebt debt = this.debts.get(bedSlotKey);
        return debt != null && debt.provisioningStarted() && !debt.restore();
    }

    /** @return number of unresolved debts */
    public int pendingCount() {
        return this.debts.size();
    }

    /** @return unresolved debts ordered by bed slot */
    public List<VillagerReplacementDebt> pendingDebts() {
        return this.debts.values().stream()
            .sorted(Comparator.comparing(VillagerReplacementDebt::bedSlotKey))
            .toList();
    }

    /** @param bedSlotKey a bed slot @return the replacement or put-back owed there, empty when none is */
    public Optional<VillagerReplacementDebt> debtAt(final String bedSlotKey) {
        return Optional.ofNullable(this.debts.get(bedSlotKey));
    }

    /** Last recorded admission refusal for the bed, if a check reached it this runtime. */
    public Optional<String> lastAdmissionRefusal(final String bedSlotKey) {
        return this.debts.containsKey(bedSlotKey)
            ? Optional.ofNullable(this.lastFailureByBed.get(bedSlotKey)) : Optional.empty();
    }

    /** @return deceased and replacement names still reserved by debts */
    public Set<String> reservedIdentityNames() {
        final Set<String> reserved = new HashSet<>();
        for (VillagerReplacementDebt debt : this.debts.values()) {
            reserved.add(debt.deceasedName());
            reserved.add(debt.replacementName());
        }
        reserved.removeIf(String::isBlank);
        return Set.copyOf(reserved);
    }

    private Optional<VillagerResident> residentByOwnerKey(final ActorId actorId) {
        return this.actors.snapshot(actorId).value()
            .flatMap(snapshot -> VillageBedOwnerKey.parse(snapshot.ownerKey()))
            .flatMap(this.roster::byOwner);
    }

    private QueueResult queue(
        final VillageBedOwnerKey owner,
        final VillagerScheduleKind schedule,
        final String deceasedName,
        final long eligibleAtMillis,
        final boolean observedGuestDeath
    ) {
        if (!VillagerSkinPolicy.supports(owner.professionId())) {
            return QueueResult.rejected(
                "unsupported_profession",
                "No Villagers skin policy exists for " + owner.professionId() + "."
            );
        }
        final VillagerReplacementDebt existing = this.debts.get(owner.bedSlotKey());
        if (existing != null && !(observedGuestDeath && existing.restore())) {
            return QueueResult.accepted("replacement_already_pending", existing);
        }
        final long now = this.clock.getAsLong();
        final UUID replacementId = UUID.randomUUID();
        final List<VillageBedOwnerKey> peers = VillagerGuardStaffing.villagePeers(owner, this.knownBeds());
        final VillageBedOwnerKey replacement = VillagerGuardStaffing.replacementFor(owner, peers);
        final VillagerScheduleKind replacementSchedule = replacement.equals(owner)
            ? schedule
            : VillagerScheduleCatalog.guardShiftForIndex(VillagerGuardStaffing.guards(peers));
        final Set<String> reserved = new HashSet<>(this.reservedIdentityNames());
        reserved.addAll(this.roster.identityNames());
        if (deceasedName != null && !deceasedName.isBlank()) {
            reserved.add(deceasedName);
        }
        final String replacementName;
        try {
            replacementName = this.names.select(
                replacement.genderId(), replacement.professionId(), replacementId, reserved
            );
        } catch (IllegalStateException failure) {
            return QueueResult.rejected("name_catalog_exhausted", failure.getMessage());
        }
        final VillagerReplacementDebt death = new VillagerReplacementDebt(
            replacementId, replacement, replacementSchedule, deceasedName, replacementName, now,
            Math.max(now, eligibleAtMillis), false, owner
        );
        if (existing == null) {
            return this.enqueue(death);
        }
        // A later real death supersedes the missing-body debt before another dawn or restart can act on it.
        if (!this.persistReplacement(death)) {
            return QueueResult.rejected("replacement_persistence_failed", "Could not record the guest's death over its put-back.");
        }
        if (this.inFlight != null && this.inFlight.debt().bedSlotKey().equals(owner.bedSlotKey())) {
            final var cancelled = this.provisioner.cancel(this.inFlight.requestId());
            if (!cancelled.succeeded() && cancelled.outcome() != ApiOutcome.NOT_FOUND && !"spawn_request_terminal".equals(cancelled.code())) {
                this.logger.warning("Could not cancel the dead guest's put-back: " + cancelled.code());
            }
            this.inFlight = null;
        }
        if (owner.bedSlotKey().equals(this.retainedBed)) {
            this.closeFootprint();
        }
        return QueueResult.accepted("replacement_queued", death);
    }

    /** Persists a new debt, unless its bed already has one. */
    private QueueResult enqueue(final VillagerReplacementDebt debt) {
        final VillagerReplacementDebt existing = this.debts.get(debt.bedSlotKey());
        if (existing != null) {
            return QueueResult.accepted("replacement_already_pending", existing);
        }
        final Map<String, VillagerReplacementDebt> updated = new LinkedHashMap<>(this.debts);
        updated.put(debt.bedSlotKey(), debt);
        try {
            this.store.save(updated.values());
        } catch (IOException failure) {
            return QueueResult.rejected("replacement_persistence_failed", failure.getMessage());
        }
        this.replaceDebts(updated);
        return QueueResult.accepted("replacement_queued", debt);
    }

    private VillagerReplacementSummary reconcile(final boolean forced) {
        this.waitingForArea = false;
        this.openedThisPass = false;
        this.areaReadyThisPass = false;
        try {
            return this.inFlight == null ? this.seek(forced) : this.pollInFlight();
        } finally {
            if (this.inFlight != null ? !this.inFlight.debt().bedSlotKey().equals(this.retainedBed) : !this.waitingForArea) {
                this.closeFootprint();
            }
        }
    }

    private VillagerReplacementSummary seek(final boolean forced) {
        final long now = this.clock.getAsLong();
        if (!forced && this.retained != null) {
            final var debt = this.debts.get(this.retainedBed);
            final World world = debt == null ? null : this.worldResolver.apply(debt.owner().worldUuid());
            if (world == null || !VillagerNightlyReplacementAdmission.dawn(this.worldTime.applyAsLong(world))
                || !this.prepare(debt, world, now)) {
                return VillagerReplacementSummary.idle(this.debts.size());
            }
        }
        final VillagerActorListing listing = VillagerActorListing.read(this.actors);
        if (!listing.complete()) {
            return VillagerReplacementSummary.failure(
                this.debts.size(),
                "actor_registry_unavailable",
                "Core actor listing is incomplete: " + listing.failureCode() + "."
            );
        }
        final Map<String, String> clusterKeys = this.clusterKeys(listing);
        for (VillagerReplacementDebt debt : this.searchOrder()) {
            if (!forced && this.retainedBed != null && !this.retainedBed.equals(debt.bedSlotKey())) {
                break;
            }
            if (!forced && now < debt.eligibleAtMillis()) {
                continue;
            }
            final World world = this.worldResolver.apply(debt.owner().worldUuid());
            if (world == null) {
                this.logFailureOnce(debt, "world_unavailable", "The bed's world is not loaded.");
                continue;
            }
            final String cluster = clusterKeys.getOrDefault(debt.bedSlotKey(), debt.bedSlotKey());
            final boolean loaded = world.isChunkLoaded(debt.owner().bedX() >> 4, debt.owner().bedZ() >> 4);
            final VillageBedOwnerKey owner = debt.owner();
            final boolean guestPlace = this.guestSlots.test(debt.bedSlotKey());
            if (guestPlace && !debt.restore()) {
                // A guest had no bed: nobody is made for the place it kept in its village.
                return this.retire(debt, "was a guest's place in its village and no bed");
            }
            // A guest that lost its body, as on the road to its new village, is put back at its place there as itself.
            if (!guestPlace && loaded && !VillagerBedBlocks.isBed(world.getBlockAt(
                debt.owner().bedX(), debt.owner().bedY(), debt.owner().bedZ()
            ).getType())) {
                this.logFailureOnce(debt, "replacement_bed_missing", "Replacement bed is not intact.");
                continue;
            }
            // in the question dialog: "Hold until closed": live on the test server twenty replacements were brought
            // to one bed in a house a creeper had opened, and each was killed there.
            WorldPosition sheltered = null;
            if (!guestPlace && this.openHouse.test(cluster, owner)) {
                sheltered = this.shelter.apply(cluster).orElse(null);
                if (sheltered == null) {
                    this.logFailureOnce(debt, "replacement_house_open", "Its house is open to the outside, with recorded blocks gone,"
                        + " and the village has no closed building to take it in; the replacement waits until it is mended.");
                    continue;
                }
            }
            if (!loaded) {
                if (forced) {
                    if (!this.unloadedBedStands(debt, cluster, clusterKeys, world, true)) {
                        continue;
                    }
                } else {
                    if (!this.nightlyAdmission.open(cluster, this.worldTime.applyAsLong(world))) {
                        this.admissionSpent(debt, this.worldTime.applyAsLong(world));
                    } else if (!this.safetyHolds(debt, cluster, owner.bedY())) {
                        if (this.claims.claimed(world, owner.bedX(), owner.bedY(), owner.bedZ())) {
                            if (debt.restore()) {
                                this.logFailureOnce(debt, "put_back_place_claimed", "It waits for a player's respawn point to clear.");
                            }
                        } else if (this.prepare(debt, world, now)) {
                            // Read bed geometry on the next pass, after proving it really became loaded.
                            this.waitingForArea = true;
                        }
                    }
                    continue;
                }
            }
            if (!this.removeDeceasedOfAnotherRole(debt)) {
                continue;
            }
            final ApiResult<ActorSnapshot> bound = this.actors.byOwnerKey(debt.owner().ownerKey());
            if (bound.succeeded()) {
                final ActorSnapshot snapshot = bound.value().orElseThrow();
                if (snapshot.bindingAvailable()) {
                    return debt.provisioningStarted()
                        ? this.complete(debt, snapshot.actorId())
                        : this.clearExternallyResolved(debt, snapshot.actorId());
                }
                final ApiResult<ActorId> removed = this.actors.remove(
                    VillagerOwnership.PLUGIN_KEY,
                    snapshot.actorId()
                );
                if (!removed.succeeded()) {
                    this.logFailureOnce(debt, "dead_actor_removal_failed", removed.message());
                    continue;
                }
            } else if (bound.outcome() != ApiOutcome.NOT_FOUND) {
                this.logFailureOnce(debt, bound.code(), bound.message());
                continue;
            }
            int admissionY = owner.bedY();
            // A replacement whose house is open arrives as a guest in a closed building, and keeps its own bed.
            WorldPosition guestSurface = sheltered;
            if (loaded && !VillagerPhysicalBedScanner.nearSurface(world, owner.bedX(), owner.bedY(), owner.bedZ())) {
                if (!debt.restore()) {
                    return this.retire(debt, "lies more than " + VillagerPhysicalBedScanner.MAXIMUM_DEPTH_BLOCKS
                        + " blocks under the surface, too deep for a village home");
                }
                // The slot keeps the destination centre's height even where its column rises above the village.
                admissionY = world.getHighestBlockYAt(owner.bedX(), owner.bedZ(), HeightMap.MOTION_BLOCKING_NO_LEAVES) + 1;
                final var stance = VillagerFeatureStandpointResolver.standable(world, owner.bedX(), admissionY, owner.bedZ());
                if (stance == null) {
                    this.logFailureOnce(debt, "put_back_ground_unavailable", "No dry grounded stance above its buried place.");
                    continue;
                }
                guestSurface = VillagerWorldPositions.of(stance);
            }
            if (loaded && !debt.restore() && !VillagerPhysicalBedScanner.roomAbove(
                world, debt.owner().bedX(), debt.owner().bedY(), debt.owner().bedZ()
            )) {
                // A new character is not given a bed no body can lie in; one put back keeps its own. The bed still stands, and
                // still joins its village's beds.
                final VillagerReplacementSummary retired = this.retire(debt, "has no room over it for a body to lie in");
                this.stillStanding.accept(debt.owner());
                return retired;
            }
            if (this.claimed(world, owner, admissionY, false)) {
                if (debt.restore()) {
                    this.logFailureOnce(debt, "put_back_place_claimed", "It waits for a player's respawn point to clear.");
                    continue;
                }
                return this.retire(debt, "is a player's respawn point");
            }
            final String conflict = conflictingBedOwner(debt, listing);
            if (conflict != null) {
                this.logFailureOnce(debt, "bed_owner_conflict", conflict);
                continue;
            }
            if (!forced) {
                final long fullTime = this.worldTime.applyAsLong(world);
                if (!this.nightlyAdmission.open(cluster, fullTime)) {
                    this.admissionSpent(debt, fullTime);
                    continue;
                }
                if (this.safetyHolds(debt, cluster, admissionY)) {
                    continue;
                }
                // A partially loaded bed can become visible while Core still holds a pending request.
                if (debt.bedSlotKey().equals(this.retainedBed) && !this.prepare(debt, world, now)) {
                    continue;
                }
                // Monsters are looked for where the body arrives: its bed, or the shelter while its house is open.
                final var at = sheltered != null ? sheltered : VillagerWorldPositions.blockCenter(world, owner.bedX(), admissionY, owner.bedZ());
                final var observation = this.perception.hostilesNear(VillagerBedsideThreats.readCenter(at),
                    VillagerDeathPlaces.HOLD_BLOCKS, VillagerBedsideThreats.READ_LIMIT);
                final var nearby = observation.value().orElse(null);
                final var holding = nearby == null ? java.util.Optional.<ai.epic.core.api.perception.HostileSighting>empty()
                    : VillagerBedsideThreats.holding(at, nearby);
                if (holding.isPresent()) {
                    this.logFailureOnce(debt, "replacement_hostile_near_bed", "Core sees "
                        + holding.orElseThrow().entityTypeKey() + " within 16 blocks of the bed that sees it or can walk to it;"
                        + " the village keeps its dawn admission.");
                    continue;
                }
                if (!observation.succeeded() || nearby == null) {
                    this.logFailureOnce(debt, "replacement_hostile_read_unavailable", observation.code());
                    continue;
                }
                if (!nearby.complete()) {
                    if (debt.bedSlotKey().equals(this.retainedBed) || this.prepare(debt, world, now)) {
                        this.waitingForArea = true;
                    }
                    continue;
                }
                if (this.raid.holds(cluster, world, () -> this.knownBeds().stream()
                    .filter(home -> home.worldUuid().equals(world.getUID()) && cluster.equals(clusterKeys.get(home.bedSlotKey()))).toList())) {
                    this.logFailureOnce(debt, "replacement_raid_in_village", "A native raid is still ongoing in this village.");
                    continue;
                }
                if (this.claimed(world, owner, admissionY, true)) {
                    if (debt.restore()) {
                        this.logFailureOnce(debt, "put_back_place_claimed", "It waits for a player's respawn point to clear.");
                        continue;
                    }
                    return this.retire(debt, "is a player's respawn point");
                }
                this.nightlyAdmission.tryAcquire(cluster, fullTime);
            }
            if (!loaded) {
                this.logger.info("Village replacement at bed " + debt.bedSlotKey() + ": its chunk is not loaded, so Core"
                    + " is asked for `" + debt.replacementName() + "` there with its own chunk tickets; the bed was read"
                    + " from Core without loading it.");
            }
            final VillagerReplacementDebt started = debt.beginProvisioning();
            if (!this.persistReplacement(started)) {
                return VillagerReplacementSummary.failure(
                    this.debts.size(),
                    "replacement_persistence_failed",
                    "Could not persist the provisioning boundary for " + debt.bedSlotKey()
                );
            }
            return this.begin(started, world, guestSurface);
        }
        return VillagerReplacementSummary.idle(this.debts.size());
    }

    /** One player respawn snapshot covers both the logical slot and the physical admission site. */
    private boolean claimed(final World world, final VillageBedOwnerKey owner, final int admissionY, final boolean refresh) {
        final boolean slotClaimed = refresh
            ? this.claims.claimedNow(world, owner.bedX(), owner.bedY(), owner.bedZ())
            : this.claims.claimed(world, owner.bedX(), owner.bedY(), owner.bedZ());
        return slotClaimed || (admissionY != owner.bedY() && this.claims.claimed(world, owner.bedX(), admissionY, owner.bedZ()));
    }

    /** Rotate failed cold beds behind the others; poll a live lease first so its owner can finish. */
    private List<VillagerReplacementDebt> searchOrder() {
        if (this.retainedBed != null && this.debts.containsKey(this.retainedBed)) {
            return List.of(this.debts.get(this.retainedBed));
        }
        final List<VillagerReplacementDebt> ordered = this.pendingDebts();
        if (this.lastProbed == null || ordered.size() < 2) {
            return ordered;
        }
        final List<VillagerReplacementDebt> rotated = new java.util.ArrayList<>(ordered.size());
        int pivot = 0;
        while (pivot < ordered.size() && ordered.get(pivot).bedSlotKey().compareTo(this.lastProbed) <= 0) {
            pivot++;
        }
        rotated.addAll(ordered.subList(pivot, ordered.size()));
        rotated.addAll(ordered.subList(0, pivot));
        return rotated;
    }

    /** Poll at most one temporary bed footprint globally; a rejected attempt cannot monopolize a dawn. */
    private boolean prepare(final VillagerReplacementDebt debt, final World world, final long now) {
        final String slot = debt.bedSlotKey();
        if (this.retained == null) {
            if (this.openedThisPass || now < this.retryAfter.getOrDefault(slot, Long.MIN_VALUE)) {
                return false;
            }
            this.openedThisPass = true;
            this.lastProbed = slot;
            this.retainStarted = now;
            this.retainedBed = slot;
            this.retained = this.footprints.apply(VillagerWorldPositions.blockCenter(world,
                debt.owner().bedX(), debt.owner().bedY(), debt.owner().bedZ()));
        }
        if (!slot.equals(this.retainedBed)) {
            return false;
        }
        if (this.areaReadyThisPass) {
            return true;
        }
        final var state = now < this.retainStarted || now - this.retainStarted >= PREPARE_MILLIS
            ? VillagerReplacementFootprint.State.UNAVAILABLE : this.retained.poll();
        if (state == VillagerReplacementFootprint.State.UNAVAILABLE) {
            this.logFailureOnce(debt, "replacement_footprint_unavailable", "Core could not prepare the existing bed area.");
            this.retryAfter.put(slot, now + RETRY_MILLIS);
            this.closeFootprint();
            return false;
        }
        if (state == VillagerReplacementFootprint.State.WAITING) {
            this.waitingForArea = true;
            return false;
        }
        this.areaReadyThisPass = true;
        return true;
    }

    private void closeFootprint() {
        if (this.retained != null) {
            this.retained.close();
            this.retained = null;
            this.retainedBed = null;
        }
        this.waitingForArea = false;
        this.areaReadyThisPass = false;
    }

    /**
     * Whether a bed whose chunk is not loaded may have its replacement now: only at its village's open dawn admission,
     * while the village has a living resident, and once Core has read the bed standing there without loading its
     * chunk. Each refusal is one line for the bed.
     */
    private boolean unloadedBedStands(
        final VillagerReplacementDebt debt,
        final String cluster,
        final Map<String, String> clusterKeys,
        final World world,
        final boolean forced
    ) {
        if (!forced && !this.nightlyAdmission.open(cluster, this.worldTime.applyAsLong(world))) {
            this.logFailureOnce(debt, "replacement_chunk_unloaded",
                "Its bed's chunk is not loaded; the bed is read and the body asked of Core at the village's dawn.");
            return false;
        }
        if (!this.villageHasLiving(debt, cluster, clusterKeys)) {
            this.logFailureOnce(debt, "replacement_village_empty",
                "Its bed's chunk is not loaded and its village has nobody living, so no body is asked for there.");
            return false;
        }
        final VillagerUnloadedBedReads.Answer bed = this.bedReads.bed(debt.owner());
        return switch (bed.verdict()) {
            case BED -> true;
            case READING -> false;
            case NOT_BED -> {
                this.logFailureOnce(debt, "replacement_bed_missing", "Core read the bed's cell: " + bed.detail() + ".");
                yield false;
            }
            case UNREAD -> {
                this.logFailureOnce(debt, "replacement_bed_unread", "Core could not read the bed without loading its"
                    + " chunk (" + bed.detail() + "), so no body is asked for where Core might make land.");
                yield false;
            }
            case REFUSED -> {
                this.logFailureOnce(debt, "replacement_bed_read_refused", bed.detail());
                yield false;
            }
        };
    }

    /** Whether another bed of the debt's village has a roster resident waiting for no replacement. */
    private boolean villageHasLiving(
        final VillagerReplacementDebt debt,
        final String cluster,
        final Map<String, String> clusterKeys
    ) {
        return this.roster.all().stream()
            .map(VillagerResident::bedSlotKey)
            .filter(slot -> !slot.equals(debt.bedSlotKey()) && !this.debts.containsKey(slot))
            .anyMatch(slot -> cluster.equals(clusterKeys.get(slot)));
    }

    /**
     * Every bed's character as it stands or will stand: each roster row, with a pending
     * replacement's owner key in place of the dead character's.
     */
    private List<VillageBedOwnerKey> knownBeds() {
        final Map<String, VillageBedOwnerKey> owners = new LinkedHashMap<>();
        this.roster.all().forEach(resident -> owners.put(resident.bedSlotKey(), resident.owner()));
        this.debts.values().forEach(debt -> owners.put(debt.bedSlotKey(), debt.owner()));
        return List.copyOf(owners.values());
    }

    /**
     * Removes the dead body of a re-roled bed, registered under the deceased's own owner key.
     *
     * @return false when this pass must skip the debt
     */
    private boolean removeDeceasedOfAnotherRole(final VillagerReplacementDebt debt) {
        if (debt.deceasedOwner().equals(debt.owner())) {
            return true;
        }
        final ApiResult<ActorSnapshot> deceased = this.actors.byOwnerKey(debt.deceasedOwner().ownerKey());
        if (deceased.outcome() == ApiOutcome.NOT_FOUND) {
            return true;
        }
        if (!deceased.succeeded()) {
            this.logFailureOnce(debt, deceased.code(), deceased.message());
            return false;
        }
        final ActorSnapshot body = deceased.value().orElseThrow();
        if (body.bindingAvailable()) {
            this.logFailureOnce(debt, "deceased_actor_live", "The replaced character's body is live again.");
            return false;
        }
        final ApiResult<ActorId> removed = this.actors.remove(VillagerOwnership.PLUGIN_KEY, body.actorId());
        if (!removed.succeeded()) {
            this.logFailureOnce(debt, "dead_actor_removal_failed", removed.message());
            return false;
        }
        return true;
    }

    private VillagerReplacementSummary begin(final VillagerReplacementDebt debt, final World world, final WorldPosition guestSurface) {
        final VillagerResidentProvisioner.Outcome outcome = guestSurface == null
            ? this.provisioner.begin(debt.owner(), debt.replacementName(), debt.replacementId(), world)
            : this.provisioner.beginAt(debt.owner(), debt.replacementName(), debt.replacementId(), guestSurface,
                MannequinSpawnPlacement.EXACT_STANCE, Optional.empty());
        return switch (outcome) {
            case VillagerResidentProvisioner.Pending pending -> {
                this.inFlight = new InFlight(debt, pending.requestId());
                yield VillagerReplacementSummary.submitted(this.debts.size(), debt.replacementName());
            }
            case VillagerResidentProvisioner.Ready ready -> this.complete(debt, ready.actorId());
            case VillagerResidentProvisioner.Failure failure -> {
                this.logFailureOnce(debt, failure.code(), failure.message());
                yield VillagerReplacementSummary.failure(
                    this.debts.size(), failure.code(), failure.message()
                );
            }
        };
    }

    private VillagerReplacementSummary pollInFlight() {
        final InFlight current = this.inFlight;
        final VillagerResidentProvisioner.Outcome outcome = this.provisioner.poll(
            current.requestId(),
            current.debt().owner()
        );
        return switch (outcome) {
            case VillagerResidentProvisioner.Pending ignored -> VillagerReplacementSummary.submitted(
                this.debts.size(), current.debt().replacementName()
            );
            case VillagerResidentProvisioner.Ready ready -> {
                this.inFlight = null;
                yield this.complete(current.debt(), ready.actorId());
            }
            case VillagerResidentProvisioner.Failure failure -> {
                this.inFlight = null;
                this.logFailureOnce(current.debt(), failure.code(), failure.message());
                yield VillagerReplacementSummary.failure(
                    this.debts.size(), failure.code(), failure.message()
                );
            }
        };
    }

    private VillagerReplacementSummary complete(
        final VillagerReplacementDebt debt,
        final ActorId actorId
    ) {
        try {
            if (!debt.restore()) {
                this.roster.put(debt.resident(this.clock.getAsLong()));
            }
        } catch (IOException failure) {
            this.logger.log(
                Level.SEVERE, "Could not record the replacement resident.", failure
            );
            return VillagerReplacementSummary.failure(
                this.debts.size(),
                "roster_persistence_failed",
                "Replacement is live, but the resident roster could not be written."
            );
        }
        if (!this.removeDebt(debt)) {
            return VillagerReplacementSummary.failure(
                this.debts.size(),
                "replacement_persistence_failed",
                "Replacement is live, but debt completion could not be persisted."
            );
        }
        this.lastFailureByBed.remove(debt.bedSlotKey());
        this.logger.info(debt.restore()
            ? "Put back village NPC `" + debt.replacementName() + "` at bed " + debt.bedSlotKey() + " actor=" + actorId + "."
            : "Completed village death replacement at bed " + debt.bedSlotKey()
                + ": `" + debt.deceasedName() + "` -> `" + debt.replacementName() + "` actor=" + actorId + ".");
        return VillagerReplacementSummary.spawned(this.debts.size(), actorId, debt.replacementName());
    }

    private Map<String, String> clusterKeys(final VillagerActorListing listing) {
        final List<VillageBedOwnerKey> owners = new ArrayList<>();
        for (ActorSummary summary : listing.actors()) {
            VillageBedOwnerKey.parse(summary.ownerKey()).ifPresent(owners::add);
        }
        this.debts.values().stream().map(VillagerReplacementDebt::owner).forEach(owners::add);
        this.roster.all().stream().map(VillagerResident::owner).forEach(owners::add);
        return VillagerVillageClusterSupport.clusterKeys(owners);
    }

    private static String conflictingBedOwner(
        final VillagerReplacementDebt debt,
        final VillagerActorListing listing
    ) {
        for (ActorSummary summary : listing.actors()) {
            final VillageBedOwnerKey owner = VillageBedOwnerKey.parse(summary.ownerKey())
                .orElse(null);
            if (owner != null
                && debt.bedSlotKey().equals(owner.bedSlotKey())
                && !debt.owner().equals(owner)
                && !debt.deceasedOwner().equals(owner)) {
                return "Another Villagers owner already reserves bed " + debt.bedSlotKey() + ".";
            }
        }
        return null;
    }

    private VillagerReplacementSummary clearExternallyResolved(
        final VillagerReplacementDebt debt,
        final ActorId actorId
    ) {
        if (!this.removeDebt(debt)) {
            return VillagerReplacementSummary.failure(
                this.debts.size(),
                "replacement_persistence_failed",
                "Could not clear an already-restored replacement debt."
            );
        }
        this.logger.info(
            "Cleared replacement debt for already-restored bed " + debt.bedSlotKey()
                + " actor=" + actorId + "."
        );
        return VillagerReplacementSummary.resolved(this.debts.size(), actorId);
    }

    /**
     * Ends every debt whose bed an operator's forgotten village holds, with the dead resident's roster row.
     *
     * @param forgotten whether a bed belongs to a forgotten village
     * @return how many debts were retired
     */
    public int retireForgotten(final java.util.function.Predicate<VillageBedOwnerKey> forgotten) {
        int retired = 0;
        for (VillagerReplacementDebt debt : this.pendingDebts()) {
            if (forgotten.test(debt.owner())) {
                this.retire(debt, "belongs to a village an operator had forgotten");
                retired++;
            }
        }
        return retired;
    }

    /** Clears a debt whose bed no resident may have, and the dead resident's roster entry. */
    private VillagerReplacementSummary retire(final VillagerReplacementDebt debt, final String why) {
        if (!this.removeDebt(debt)) {
            return VillagerReplacementSummary.failure(
                this.debts.size(),
                "replacement_persistence_failed",
                "Could not clear the replacement debt of a bed no resident may have."
            );
        }
        try {
            this.roster.remove(debt.bedSlotKey());
        } catch (IOException failure) {
            this.logger.log(Level.SEVERE, "Could not remove the resident of bed " + debt.bedSlotKey() + ".", failure);
            return VillagerReplacementSummary.failure(
                this.debts.size(), "roster_persistence_failed", "Could not remove the resident of a bed no resident may have."
            );
        }
        this.logger.info(
            "Bed " + debt.bedSlotKey() + " " + why + "; " + debt.deceasedName()
                + " is not replaced and the bed keeps no resident."
        );
        return VillagerReplacementSummary.retired(this.debts.size());
    }

    private boolean persistReplacement(final VillagerReplacementDebt replacement) {
        final Map<String, VillagerReplacementDebt> updated = new LinkedHashMap<>(this.debts);
        updated.put(replacement.bedSlotKey(), replacement);
        return this.persist(updated, "Could not persist village replacement provisioning state.");
    }

    private boolean removeDebt(final VillagerReplacementDebt debt) {
        final Map<String, VillagerReplacementDebt> updated = new LinkedHashMap<>(this.debts);
        updated.remove(debt.bedSlotKey());
        this.bedReads.forget(debt.bedSlotKey());
        return this.persist(updated, "Could not persist completed village replacement debt.");
    }

    private boolean persist(
        final Map<String, VillagerReplacementDebt> updated,
        final String failureMessage
    ) {
        try {
            this.store.save(updated.values());
        } catch (IOException failure) {
            this.logger.log(Level.SEVERE, failureMessage, failure);
            return false;
        }
        this.replaceDebts(updated);
        return true;
    }

    private void replaceDebts(final Map<String, VillagerReplacementDebt> updated) {
        this.debts.clear();
        this.debts.putAll(updated);
        this.retryAfter.keySet().retainAll(updated.keySet());
    }

    /**
     * Names the wait of a bed passed over at dawn because its village's one admission this night is already spent,
     * so its status row says why it waits (live 2026-11-28 on the test server: Frederick waited two dawns with no
     * reason shown). Outside the dawn window nothing is said: every bed simply waits for dawn.
     */
    private void admissionSpent(final VillagerReplacementDebt debt, final long fullTime) {
        if (VillagerNightlyReplacementAdmission.dawn(fullTime)) {
            this.logFailureOnce(debt, "replacement_night_admission_spent",
                "Its village's one replacement attempt this night is spent; it waits for the next dawn.");
        }
    }

    /** Records the existing dawn safety gate without scanning or changing the bed. */
    private boolean safetyHolds(final VillagerReplacementDebt debt, final String cluster, final int admissionY) {
        if (this.alarmed.test(cluster)) {
            this.logFailureOnce(debt, "replacement_village_alarmed", "The village is still under alarm.");
            return true;
        }
        final var owner = debt.owner();
        if (this.unsafePlace.holds(owner.worldUuid(), owner.bedX(), owner.bedY(), owner.bedZ())
            || (admissionY != owner.bedY() && this.unsafePlace.holds(owner.worldUuid(), owner.bedX(), admissionY, owner.bedZ()))) {
            this.logFailureOnce(debt, "replacement_unsafe_place", "The death-place watch has not cleared this bed.");
            return true;
        }
        return false;
    }

    private void logFailureOnce(
        final VillagerReplacementDebt debt,
        final String code,
        final String message
    ) {
        final String signature = code + ":" + message;
        if (signature.equals(this.lastFailureByBed.put(debt.bedSlotKey(), signature))) {
            return;
        }
        this.logger.warning(
            "Village replacement remains pending at bed " + debt.bedSlotKey()
                + ": " + code + " " + message
        );
    }

    private record InFlight(VillagerReplacementDebt debt, ActorSpawnRequestId requestId) {
    }

    /**
     * Outcome of recording a debt.
     *
     * @param accepted whether a debt now exists for the slot
     * @param code stable outcome code
     * @param message readable detail
     * @param debt the pending debt when accepted, otherwise null
     */
    public record QueueResult(
        boolean accepted,
        String code,
        String message,
        VillagerReplacementDebt debt
    ) {
        static QueueResult accepted(final String code, final VillagerReplacementDebt debt) {
            return new QueueResult(true, code, "queued", debt);
        }

        static QueueResult rejected(final String code, final String message) {
            return new QueueResult(false, code, message, null);
        }
    }
}
