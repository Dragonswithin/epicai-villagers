package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.bukkit.Location;

/**
 * Drives each resident's Villagers-owned day: home at the return tick, bed at the sleep tick,
 * up at the wake tick.
 *
 * <p>On the transition into {@code RETURNING_HOME} the resident walks to the stand point beside
 * its own bed. Into {@code SLEEPING} an unfinished walk home is cancelled (Core refuses a bed
 * entry while another request drives the actor) and, unless its home still waits for its
 * barricade on Hard ({@link #shutFirst}: it walks home and the bed waits up to
 * {@link #BARRICADE_WAIT_TICKS}), {@link VillagerBedEntries} asks Core to
 * walk the resident onto its bed and lie it down; through the night it follows that entry and
 * returns a resident damage woke to bed once its reflex episode is over. Into {@code ACTIVE} the
 * resident drops an unfinished walk home and is stood up. Transitions that could not be applied
 * are retried on the next pass; walks home end through {@link VillagerNavigationOutcomes}, or a
 * conversation hold cancels one ({@link #preempt}) and it is sent again once the hold ends. A
 * resident missing from the capture (its body unbound, as in an unloaded chunk) has its day
 * forgotten, so the phase it returns in is applied afresh: a body back at night is entered into
 * its bed. A walk home that fails with no way found and leaves its resident no nearer is reported to
 * {@link VillagerCutOff} as a walk home, and asked once more with water allowed, so a body cut off across water swims
 * home (Minds, as director, 2026-11-15: Stonewatch's Patrick on a lakeshore strip), and if that fails too, it digs out
 * to the nearest ground above it ({@link VillagerDigOutGoal}; Valerie in the top of her own stair), from where the dry
 * walk home is asked again; the next such failure is said
 * and backs the walk home off, and while it waits no bed entry is asked or retried, its approach failing the same way.
 * At bedtime Core walks a body to its bed itself, so a bed entry that fails while the body stands more than
 * {@link #NEAR_BED_BLOCKS} from its bed counts as a failed walk home too ({@link VillagerCutOff#bedEntryFailed}), once
 * per failed entry, and leads to the same walk with water and dig out ("Dig out, natural ground";
 * Hope, sealed under Firholt on the test server, failed only bed entries). A
 * resident whose own bed is missing or obstructed, spends the night as a guest indoors in another house of its
 * village ({@link #guests}): its walk home goes there; an actual unoccupied temporary straw bed is entered
 * when available, without changing its permanent home. A guest without one waits indoors. A miner away on a mountain
 * trip ({@link #away}, {@code VillagerMountainIron}) is left out of the pass, as a resident missing from the capture is:
 * it walks neither home nor to bed, and the phase it is in once back is applied afresh.
 * Server-thread only.</p>
 */
public final class VillagerDailyRhythmCoordinator {
    private final NavigationService navigation;
    private final VillagerNavigationOutcomes outcomes;
    private final VillagerBedEntries beds;
    /** Tonight's failed bed entries already read as failed walks home, by resident. */
    private final Map<ActorId, Integer> countedBedFailures = new HashMap<>();
    /** How near its bed a body must stand for a failed bed entry to be no failed walk home, in blocks. */
    static final double NEAR_BED_BLOCKS = 8.0D;
    private final VillagerVillageFeatureCatalog.StandpointResolver resolver;
    private final Map<ActorId, VillagerDailyPhase> lastPhase = new HashMap<>();
    private final Map<ActorId, NavigationRequestId> homeTrips = new HashMap<>();
    /** Where each resident stood when its walk home was asked, for whether a failed one brought it nearer. */
    private final Map<ActorId, org.bukkit.Location> homeFrom = new HashMap<>();
    private VillagerCutOff cutOff = new VillagerCutOff(java.util.logging.Logger.getLogger(VillagerDailyRhythmCoordinator.class.getName()));

    /** Where a resident cut off from home digs out to; none set, a dig out has nowhere to go (tests only). */
    private VillagerDigOutGoal digOut;
    /** Residents whose walk home under way is a dig out to the ground above them, after which the dry walk goes on. */
    private final Set<ActorId> diggingOut = new HashSet<>();

    /** Whether a resident is away on a mountain trip ({@code VillagerMountainIron}); none until the host says. */
    private java.util.function.Predicate<ActorId> away = actorId -> false;

    /**
     * @param away whether a resident is away on a mountain trip, which the rhythm sends neither home nor to bed (the maintainer,
     *     2026-11-30: "Mine underground safe over night and walk back home with what they got in the morning")
     */
    void away(final java.util.function.Predicate<ActorId> away) {
        this.away = java.util.Objects.requireNonNull(away, "away");
    }

    /** @param cutOff the residents cut off from where their walks go, shared with the other owners */
    void cutOff(final VillagerCutOff cutOff) {
        this.cutOff = java.util.Objects.requireNonNull(cutOff, "cutOff");
    }

    /**
     * Where a resident whose own bed is no home spends its night as a guest, indoors in another house of its village; empty
     * for one whose bed is a home (Minds, as director, 2026-11-15: the taiga village's miner Wesley had a bed in a room
     * worldgen filled with dirt, so every night his bed entry failed and he stood outside among monsters).
     */
    private java.util.function.Function<VillagerResidentView, java.util.List<GuestPlace>> guest = view -> java.util.List.of();
    private java.util.logging.Logger guestLog = java.util.logging.Logger.getLogger(VillagerDailyRhythmCoordinator.class.getName());
    /** Each resident's guest places, worked out once a pass (villagers-review on b3591cff: they read the world). */
    private final java.util.Map<ActorId, java.util.List<GuestPlace>> guestPlaces = new java.util.HashMap<>();
    /**
     * The groups of guest places each resident could not reach tonight, passed over for the next (live 2026-11-15,
     * b125579c: Wesley was cut off from the first, and backed off as from a home): a building's stances share one way in,
     * so one refused passes over them all.
     */
    private final java.util.Map<ActorId, Set<String>> guestRefused = new java.util.HashMap<>();
    /** The indoor fallback selected for each guest, including one already at the stance. */
    private final java.util.Map<ActorId, GuestPlace> guestWalk = new java.util.HashMap<>();
    /** Residents whose captured position reached the indoor fallback tonight. */
    private final Set<ActorId> guestSaid = new HashSet<>();
    /** Guests that have dug out once tonight, which dig out no more until morning (villagers-review on b3591cff). */
    private final Set<ActorId> guestDug = new HashSet<>();
    private java.util.function.Function<VillagerResidentView, VillagerNightHomes.Home> home =
        view -> this.placesOf(view).isEmpty() ? VillagerNightHomes.Home.USABLE : VillagerNightHomes.Home.NEEDS_GUEST;
    private final Map<ActorId, VillagerNightHomes.Home> homes = new HashMap<>();
    private final Set<ActorId> guestNights = new HashSet<>();

    /** Reads each permanent home once per pass so a mid-night loss, repair or reload is visible. */
    void nightHomes(java.util.function.Function<VillagerResidentView, VillagerNightHomes.Home> read) {
        this.home = java.util.Objects.requireNonNull(read);
    }

    VillagerNightHomes.Home homeOf(VillagerResidentView view) {
        return this.homes.computeIfAbsent(view.actorId(), ignored -> this.home.apply(view));
    }

    /**
     * One place a guest may spend its night.
     *
     * @param at the stand
     * @param group the places that share one way in, passed over together: a building's stances, or one bed's stand
     */
    record GuestPlace(Location at, String group) {
    }

    interface GuestSleep {
        Optional<ai.epic.core.api.WorldPosition> bed(VillagerResidentView guest, GuestPlace place);
        boolean claim(ActorId guest, ai.epic.core.api.WorldPosition bed);
        void retain(Set<ActorId> held);
    }
    private GuestSleep guestSleep = new GuestSleep() {
        @Override public Optional<ai.epic.core.api.WorldPosition> bed(final VillagerResidentView guest, final GuestPlace place) { return Optional.empty(); }
        @Override public boolean claim(final ActorId guest, final ai.epic.core.api.WorldPosition bed) { return false; }
        @Override public void retain(final Set<ActorId> held) { }
    };

    void guestSleep(final GuestSleep guestSleep) {
        this.guestSleep = java.util.Objects.requireNonNull(guestSleep, "guestSleep");
        this.beds.temporaryTargets(view -> this.guestPlace(view).flatMap(place -> this.guestSleep.bed(view, place))
            .filter(target -> this.guestSleep.claim(view.actorId(), target)));
    }

    /**
     * @param guest every place a resident whose own bed is no home may spend its night, in the order to try them; empty for
     *     one whose bed is a home
     * @param logger where a guest night, and a guest place it could not reach, are said
     */
    void guests(final java.util.function.Function<VillagerResidentView, java.util.List<GuestPlace>> guest, final java.util.logging.Logger logger) {
        this.guest = java.util.Objects.requireNonNull(guest, "guest");
        this.guestLog = java.util.Objects.requireNonNull(logger, "logger");
    }

    private java.util.List<GuestPlace> placesOf(final VillagerResidentView view) {
        return this.guestPlaces.computeIfAbsent(view.actorId(), ignored -> this.guest.apply(view));
    }

    /** Whether its own bed is no home, so it is a guest at night. */
    private boolean guest(final VillagerResidentView view) {
        return homeOf(view) == VillagerNightHomes.Home.NEEDS_GUEST;
    }

    /** The first guest place it has not failed to reach tonight; empty when it is no guest or has reached none. */
    private Optional<GuestPlace> guestPlace(final VillagerResidentView view) {
        final Set<String> refused = this.guestRefused.getOrDefault(view.actorId(), Set.of());
        final java.util.List<GuestPlace> choices = this.placesOf(view).stream().filter(place -> !refused.contains(place.group())).toList();
        return choices.stream().filter(place -> this.guestSleep.bed(view, place).isPresent()).findFirst()
            .or(() -> choices.stream().findFirst());
    }

    /**
     * Passes over a guest place a guest could not reach tonight; @return whether another is left to try, its cut-off from
     * home then forgotten so the next is walked to afresh
     */
    private boolean passOver(final VillagerResidentView view, final GuestPlace place) {
        this.guestRefused.computeIfAbsent(view.actorId(), ignored -> new HashSet<>()).add(place.group());
        final Optional<GuestPlace> next = this.guestPlace(view);
        if (next.isEmpty()) {
            this.guestLog.info(view.resident().identityName() + " can reach none of its guest places tonight and stays where it stands.");
            return false;
        }
        this.cutOff.clear(view.actorId(), VillagerCutOff.Purpose.HOME);
        this.guestLog.info(view.resident().identityName() + " cannot reach its guest place at " + cell(place.at()) + " ("
            + place.group() + ") and tries the next, at " + cell(next.orElseThrow().at()) + ".");
        return true;
    }

    /**
     * A stand indoors beside a bed: the nearest cell within two blocks across and one up or down of the bed's head where a
     * body stands on solid ground with room for its head and a roof within {@link #ROOF_BLOCKS} over it (live 2026-11-15,
     * b125579c: the stand Core's homestead resolver gave by a neighbour's bed was out on a bank, no shelter for a guest).
     *
     * @param world the bed's world; a cell in a chunk not loaded is passed over
     * @param x the bed head's x
     * @param y its y
     * @param z its z
     * @return the stand, at the cell's centre; empty when none is indoors
     */
    static Optional<Location> indoorsBeside(final org.bukkit.World world, final int x, final int y, final int z) {
        Location best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = -1; dy <= 1; dy++) {
                    final int distance = dx * dx + dz * dz + dy * dy;
                    if ((dx != 0 || dz != 0) && distance < bestDistance && indoors(world, x + dx, y + dy, z + dz)) {
                        best = new Location(world, x + dx + 0.5D, y + dy, z + dz + 0.5D);
                        bestDistance = distance;
                    }
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /** How far over a guest's head a roof is looked for, in blocks. */
    static final int ROOF_BLOCKS = 5;

    private static boolean indoors(final org.bukkit.World world, final int x, final int y, final int z) {
        // A cell over a chunk's edge is read only while that chunk is loaded: a read would load it on the server thread.
        if (!world.isChunkLoaded(x >> 4, z >> 4)) {
            return false;
        }
        final org.bukkit.block.Block floor = world.getBlockAt(x, y - 1, z);
        if (floor.isPassable() || VillagerDestinationFloors.forbidden(floor.getType().getKey().toString())
            || floor.getType().name().contains("WATER") || floor.getType().name().contains("LAVA")
            || floor.getType().name().endsWith("_BED") || !world.getBlockAt(x, y, z).isPassable()
            || !world.getBlockAt(x, y + 1, z).isPassable()) {
            return false;
        }
        for (int up = 2; up <= ROOF_BLOCKS + 1; up++) {
            if (!world.getBlockAt(x, y + up, z).isPassable()) {
                return true;
            }
        }
        return false;
    }

    private static String cell(final Location place) {
        return place.getBlockX() + "," + place.getBlockY() + "," + place.getBlockZ();
    }

    /** @param digOut where a resident cut off from home digs out to */
    void digOut(final VillagerDigOutGoal digOut) {
        this.digOut = java.util.Objects.requireNonNull(digOut, "digOut");
    }
    /** When each resident's bed was first held back for its barricade, this night. */
    private final Map<ActorId, Long> heldBack = new HashMap<>();
    private java.util.function.Predicate<VillagerResidentView> shutFirst = view -> false;

    /** Ticks a resident's bed waits for its home's barricade at most. */
    static final long BARRICADE_WAIT_TICKS = 1_200L;

    /**
     * Holds a resident out of bed while its home waits for its barricade, at most
     * {@link #BARRICADE_WAIT_TICKS}, walking it home meanwhile.
     *
     * @param shutFirst whether a resident should barricade its home before it lies down
     */
    public void shutFirst(final java.util.function.Predicate<VillagerResidentView> shutFirst) {
        this.shutFirst = java.util.Objects.requireNonNull(shutFirst, "shutFirst");
    }

    /**
     * Creates the coordinator.
     *
     * @param navigation Core navigation service
     * @param outcomes request ends learned from Core events
     * @param beds bed entry and wake owner
     * @param resolver stand point resolver for the bed doorstep
     */
    public VillagerDailyRhythmCoordinator(
        final NavigationService navigation,
        final VillagerNavigationOutcomes outcomes,
        final VillagerBedEntries beds,
        final VillagerVillageFeatureCatalog.StandpointResolver resolver
    ) {
        this.navigation = java.util.Objects.requireNonNull(navigation, "navigation");
        this.outcomes = java.util.Objects.requireNonNull(outcomes, "outcomes");
        this.beds = java.util.Objects.requireNonNull(beds, "beds");
        this.resolver = java.util.Objects.requireNonNull(resolver, "resolver");
    }

    /**
     * Runs one pass.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param busy actors another coordinator or a conversation hold currently drives
     * @param inEpisode actors Core's reflexes currently have
     * @return the pass summary
     */
    public RhythmSummary tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<ActorId> busy,
        final Set<ActorId> inEpisode
    ) {
        this.guestPlaces.clear();
        this.homes.clear();
        if (!capture.complete()) {
            return new RhythmSummary(this.homeTrips.size(), 0, 0, 0, true);
        }
        this.beds.beginPass();
        int homeTripsStarted = 0;
        int bedEntries = 0;
        int wakes = 0;
        final Set<ActorId> wade = new HashSet<>();
        this.homeTrips.entrySet().removeIf(entry -> {
            if (!this.outcomes.ended(entry.getValue())) {
                return false;
            }
            final ActorId actorId = entry.getKey();
            final Optional<VillagerNavigationOutcomes.Outcome> outcome = this.outcomes.outcome(entry.getValue());
            final boolean dug = this.diggingOut.remove(actorId);
            if (outcome.filter(VillagerNavigationOutcomes.Outcome::arrived).isPresent()) {
                this.cutOff.clear(actorId, VillagerCutOff.Purpose.HOME);
                if (dug) {
                    // Out on the ground above: the ordinary dry walk takes it home from here.
                    wade.add(actorId);
                }
            } else if (outcome.filter(ended -> ended.state() == NavigationState.FAILED).isPresent() && this.homeFrom.containsKey(actorId)) {
                final Optional<ai.epic.core.api.navigation.NavigationStatus> status = this.navigation.status(entry.getValue()).value();
                final VillagerCutOff.Verdict verdict = status.isEmpty() ? VillagerCutOff.Verdict.NONE : this.cutOff.failed(
                    capture.byActor(actorId).map(view -> view.resident().identityName()).orElse(actorId.toString()), actorId,
                    VillagerCutOff.Purpose.HOME, this.homeFrom.get(actorId), status.orElseThrow(), currentTick);
                if (verdict == VillagerCutOff.Verdict.WADE || verdict == VillagerCutOff.Verdict.DIG) {
                    wade.add(actorId);
                } else if (verdict == VillagerCutOff.Verdict.BACK_OFF && this.guestWalk.containsKey(actorId)
                    && capture.byActor(actorId).filter(view -> this.passOver(view, this.guestWalk.get(actorId))).isPresent()) {
                    // A guest cut off from one guest place tries the next at once; only one cut off from them all backs off.
                    wade.add(actorId);
                }
            }
            this.homeFrom.remove(actorId);
            this.outcomes.forget(entry.getValue());
            return true;
        });
        // Cut off on its way home: the same walk once more with water, then a dig out to the ground above, then the dry walk
        // home again from there, while it still goes home.
        for (ActorId actorId : wade) {
            // A resident cut off at bedtime is already in its sleeping phase when its walk with water fails: it still
            // digs out (live 2026-11-28 on the test server: Hope was asked the walk with water and then nothing).
            capture.byActor(actorId).filter(view -> view.phase() == VillagerDailyPhase.RETURNING_HOME
                    || view.phase() == VillagerDailyPhase.SLEEPING
                        && (this.guest(view) || this.cutOff.digging(actorId, VillagerCutOff.Purpose.HOME)))
                .ifPresent(view -> this.walkHome(view, busy, currentTick));
        }
        final Set<ActorId> seen = new HashSet<>();
        for (VillagerResidentView view : capture.residents()) {
            final ActorId actorId = view.actorId();
            if (this.away.test(actorId)) {
                // Away on a mountain trip, it spends the night in its tunnel: no walk home or bed tonight, and its day is
                // applied afresh once it is back, as for a resident missing from the capture.
                this.dropWalkHome(actorId);
                continue;
            }
            seen.add(actorId);
            final VillagerDailyPhase phase = view.phase();
            if (phase != VillagerDailyPhase.ACTIVE && homeOf(view) == VillagerNightHomes.Home.UNKNOWN) {
                continue;
            }
            boolean guest = phase == VillagerDailyPhase.SLEEPING && guest(view);
            if (guest) {
                this.guestNights.add(actorId);
                this.beds.forgetUnusablePermanent(actorId);
            } else if (this.guestNights.contains(actorId) && !this.beds.holdsBody(actorId)) {
                this.guestNights.remove(actorId);
                this.lastPhase.remove(actorId);
            }
            if (phase != this.lastPhase.get(actorId)) {
                final boolean applied = switch (phase) {
                    case RETURNING_HOME -> this.walkHome(view, busy, currentTick);
                    case SLEEPING -> this.enterBed(view, busy, currentTick);
                    case ACTIVE -> this.rise(view, currentTick);
                };
                if (applied) {
                    this.lastPhase.put(actorId, phase);
                    switch (phase) {
                        case RETURNING_HOME -> homeTripsStarted++;
                        case SLEEPING -> bedEntries += this.beds.holdsBody(actorId) ? 1 : 0;
                        case ACTIVE -> wakes++;
                    }
                }
            } else if (phase == VillagerDailyPhase.SLEEPING) {
                // A bed entry's retry waits while its resident is cut off from home and backing off.
                if (this.guest(view) && !this.beds.hasNight(actorId)) {
                    this.enterGuest(view, busy, currentTick);
                } else if (!this.bedEntryCutOff(view, busy, currentTick)) {
                    this.beds.advance(view, currentTick, !busy.contains(actorId) && !inEpisode.contains(actorId)
                        && this.cutOff.mayAsk(actorId, VillagerCutOff.Purpose.HOME, currentTick));
                }
            }
        }
        this.guestNights.retainAll(seen);
        this.guestWalk.keySet().retainAll(seen);
        this.guestSaid.retainAll(seen);
        this.lastPhase.keySet().retainAll(seen);
        this.heldBack.keySet().retainAll(seen);
        this.beds.retainAll(seen);
        this.guestSleep.retain(this.beds.heldBodies());
        this.homeTrips.keySet().removeIf(actorId -> {
            if (seen.contains(actorId)) {
                return false;
            }
            this.outcomes.forget(this.homeTrips.get(actorId));
            return true;
        });
        this.homeFrom.keySet().retainAll(this.homeTrips.keySet());
        this.diggingOut.retainAll(this.homeTrips.keySet());
        return new RhythmSummary(this.homeTrips.size(), homeTripsStarted, bedEntries, wakes, false);
    }

    /** Cancels unfinished walks home and forgets phase and bed state. */
    public void stop() {
        this.homeTrips.forEach((actorId, requestId) -> {
            if (!this.outcomes.ended(requestId)) {
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, requestId);
            }
            this.outcomes.forget(requestId);
        });
        this.homeTrips.clear();
        this.homeFrom.clear();
        this.diggingOut.clear();
        this.lastPhase.clear();
        this.guestNights.clear();
        this.guestWalk.clear();
        this.guestSaid.clear();
        this.homes.clear();
        this.heldBack.clear();
        this.beds.clear();
    }

    /** Last policy pass for one resident. Reads cached assignments only, without resolving new destinations. */
    String nightReport(ActorId actor, long tick) {
        var target = this.guestWalk.get(actor);
        return "rhythm_home=" + this.homes.getOrDefault(actor, VillagerNightHomes.Home.UNKNOWN)
            + " last_applied_phase=" + this.lastPhase.get(actor)
            + " guest_stance=" + (target == null ? "none" : cell(target.at()))
            + " home_trip=" + Optional.ofNullable(this.homeTrips.get(actor)).map(id -> id.value().toString()).orElse("none")
            + " home_backoff=" + !this.cutOff.mayAsk(actor, VillagerCutOff.Purpose.HOME, tick)
            + " " + this.beds.nightReport(actor);
    }

    /** Returns the active home route from the last server-thread pass. */
    NavigationRequestId homeTrip(ActorId actor) {
        return this.homeTrips.get(actor);
    }

    /** @return actors with an unfinished walk home or a bed approach Core is walking */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new HashSet<>(this.homeTrips.keySet());
        active.addAll(this.beds.approaching());
        return Set.copyOf(active);
    }

    /**
     * @return residents whose body their bed entry holds, walking to bed or lying in it, which
     *     must get no other route or fight until the rhythm has stood them up
     */
    public Set<ActorId> bedHeld() {
        return this.beds.heldBodies();
    }

    /**
     * Cancels a resident's unfinished walk home because a conversation hold now has it, and forgets
     * that it was sent, so the walk is submitted again on the first pass after the hold ends (a busy
     * resident is not sent). A bed entry is left alone: a resident walking to or lying in bed stays
     * {@link #bedHeld}.
     *
     * @param actorId resident actor
     * @return true when a walk home was cancelled
     */
    public boolean preempt(final ActorId actorId) {
        if (!this.dropWalkHome(actorId)) {
            return false;
        }
        this.lastPhase.remove(actorId);
        return true;
    }

    /** @return actors with an unfinished walk home */
    public Set<ActorId> walkingHome() {
        return Set.copyOf(this.homeTrips.keySet());
    }

    /**
     * Reports whether the resident is lying in its bed now.
     *
     * @param actorId resident actor
     * @return true while Core reports it asleep in its bed
     */
    public boolean inBed(final ActorId actorId) {
        return this.beds.asleep(actorId);
    }

    /**
     * Gets a resident out of its bed before a walk is asked of it ({@link VillagerBedEntries#standUp}).
     *
     * @param actorId resident actor
     * @return true when it is not lying down
     */
    public boolean standUp(final ActorId actorId) {
        return this.beds.standUp(actorId);
    }

    private boolean walkHome(final VillagerResidentView view, final Set<ActorId> busy, final long currentTick) {
        final ActorId actorId = view.actorId();
        if (busy.contains(actorId)) {
            return false;
        }
        if (!this.cutOff.mayAsk(actorId, VillagerCutOff.Purpose.HOME, currentTick)) {
            // Cut off from home and backing off: no walk this evening; the bed entry still comes at night.
            return true;
        }
        final VillageBedOwnerKey owner = view.resident().owner();
        // One whose own bed is no home walks to the house it is a guest in tonight.
        final boolean guest = this.guest(view);
        final Optional<GuestPlace> guestAt = guest ? this.guestPlace(view) : Optional.empty();
        if (guest && guestAt.isEmpty()) {
            // A guest that could reach none of its guest places stays where it stands tonight.
            this.guestWalk.remove(actorId);
            return true;
        }
        final Location doorstep = guestAt.map(GuestPlace::at).orElseGet(() -> this.resolver.resolve(
            VillagerVillageFeatureKind.HOMESTEAD, view.world(), owner.bedX(), owner.bedY(),
            owner.bedZ()
        ));
        if (doorstep == null) {
            return true;
        }
        if (guestAt.isPresent()) {
            this.guestWalk.put(actorId, guestAt.orElseThrow());
        } else {
            this.guestWalk.remove(actorId);
        }
        // A guest digs out once a night at most: the next refused way passes over its place instead.
        final boolean dig = this.cutOff.digging(actorId, VillagerCutOff.Purpose.HOME) && !(guestAt.isPresent() && this.guestDug.contains(actorId));
        if (guestAt.isPresent() && this.cutOff.digging(actorId, VillagerCutOff.Purpose.HOME) && !dig) {
            return this.passOver(view, guestAt.orElseThrow()) ? this.walkHome(view, busy, currentTick) : true;
        }
        final Optional<Location> out = !dig || view.position() == null || this.digOut == null ? Optional.empty()
            : this.digOut.find(view.world(), view.position(), doorstep);
        if (dig && out.isEmpty() && guestAt.isPresent() && this.passOver(view, guestAt.orElseThrow())) {
            return this.walkHome(view, busy, currentTick);
        }
        if (dig && out.isEmpty()) {
            this.cutOff.nowhereToDig(view.resident().identityName(), actorId, VillagerCutOff.Purpose.HOME,
                view.position() == null ? doorstep : view.position(), currentTick);
            return true;
        }
        final ApiResult<NavigationRequestId> result = this.navigation.submit(
            dig ? VillagerNavigationRequests.diggingOut(actorId, owner.ownerKey(), out.orElseThrow(), java.time.Instant.now())
                : guestAt.isPresent() ? VillagerNavigationRequests.indoorGuest(actorId, doorstep, this.cutOff.wading(actorId, VillagerCutOff.Purpose.HOME))
                : this.cutOff.wading(actorId, VillagerCutOff.Purpose.HOME)
                ? VillagerNavigationRequests.wading(actorId, doorstep, NavigationPriority.ROUTINE)
                : VillagerNavigationRequests.visit(actorId, doorstep, NavigationPriority.ROUTINE)
        );
        if (result.outcome() == ApiOutcome.ACCEPTED || result.succeeded()) {
            final NavigationRequestId requestId = result.value().orElseThrow();
            this.outcomes.watch(requestId);
            this.homeTrips.put(actorId, requestId);
            if (view.position() != null) {
                this.homeFrom.put(actorId, view.position().clone());
            }
            if (dig) {
                this.guestLog.info(view.resident().identityName() + " digs out toward the ground at " + cell(out.orElseThrow())
                    + " (request " + requestId.value() + ").");
                this.diggingOut.add(actorId);
                if (guestAt.isPresent()) {
                    this.guestDug.add(actorId);
                }
            }
            return true;
        }
        if (dig) {
            // Said because nothing else shows it (live 2026-11-29 on the test server: Hope was asked to dig out three times in one
            // dusk and no dig-out walk reached Core's log).
            this.guestLog.info(view.resident().identityName() + "'s dig out toward the ground at " + cell(out.orElseThrow())
                + " was refused: " + result.code() + ".");
        }
        // A busy body, or Core's pause for server pressure, is asked again; only another refusal settles the trip.
        return result.outcome() != ApiOutcome.CONFLICT && !VillagerMutations.paused(result.code());
    }

    private boolean enterBed(
        final VillagerResidentView view,
        final Set<ActorId> busy,
        final long currentTick
    ) {
        final ActorId actorId = view.actorId();
        if (busy.contains(actorId)) {
            return false;
        }
        final long since = this.heldBack.computeIfAbsent(actorId, ignored -> currentTick);
        if (currentTick - since < BARRICADE_WAIT_TICKS && this.shutFirst.test(view)) {
            // Home first, once, where the barricade owner shuts the door; the bed waits.
            if (since == currentTick && !this.homeTrips.containsKey(actorId)) {
                this.walkHome(view, busy, currentTick);
            }
            return false;
        }
        if (this.dropWalkHome(actorId)) {
            return false;
        }
        this.heldBack.remove(actorId);
        if (this.guest(view)) {
            return this.enterGuest(view, busy, currentTick);
        }
        if (!this.cutOff.mayAsk(actorId, VillagerCutOff.Purpose.HOME, currentTick)) {
            // Cut off from home and backing off: no bed entry tonight, whose approach would fail the same way and cost
            // the body a retreat's jumps for nothing (Minds, as director, 2026-11-15: Valerie, 144 jumps in her stair).
            return true;
        }
        return this.beds.enter(view, currentTick);
    }

    /**
     * Reads a bed entry that failed away from the bed as a failed walk home, once per failed entry, and asks the walk
     * home again with water or as a dig out when the cut-off rule says so ("Dig out, natural ground").
     *
     * @return true when this pass took the resident's turn
     */
    private boolean bedEntryCutOff(final VillagerResidentView view, final Set<ActorId> busy, final long currentTick) {
        final ActorId actorId = view.actorId();
        final int failed = this.beds.failedEntries(actorId);
        if (failed == 0 || failed <= this.countedBedFailures.getOrDefault(actorId, 0) || view.position() == null
            || busy.contains(actorId) || this.homeTrips.containsKey(actorId)) {
            return false;
        }
        this.countedBedFailures.put(actorId, failed);
        final VillageBedOwnerKey owner = view.resident().owner();
        final Location bed = new Location(view.world(), owner.bedX() + 0.5D, owner.bedY(), owner.bedZ() + 0.5D);
        if (view.position().getWorld() != view.world() || view.position().distance(bed) <= NEAR_BED_BLOCKS) {
            return false;
        }
        return switch (this.cutOff.bedEntryFailed(view.resident().identityName(), actorId, view.position(), bed, currentTick)) {
            case WADE, DIG -> {
                this.walkHome(view, busy, currentTick);
                yield true;
            }
            case BACK_OFF -> true;
            case NONE -> false;
        };
    }

    private boolean enterGuest(final VillagerResidentView view, final Set<ActorId> busy, final long tick) {
        if (busy.contains(view.actorId()) || !this.cutOff.mayAsk(view.actorId(), VillagerCutOff.Purpose.HOME, tick)) { return false; }
        final Optional<GuestPlace> place = this.guestPlace(view);
        final Optional<ai.epic.core.api.WorldPosition> target = place.flatMap(at -> this.guestSleep.bed(view, at));
        if (target.isPresent() && this.guestSleep.claim(view.actorId(), target.orElseThrow())) {
            if (this.dropWalkHome(view.actorId())) { return false; }
            return this.beds.enterTemporary(view, target.orElseThrow(), tick);
        }
        // No actual free straw surface: retain the indoor fallback, never invent a bed or refund materials.
        if (this.homeTrips.containsKey(view.actorId())) { return true; }
        final Location here = view.position();
        if (place.isPresent() && (here == null || !sameCell(here, place.get().at()))) {
            return this.walkHome(view, busy, tick);
        }
        if (place.isEmpty()) {
            this.guestWalk.remove(view.actorId());
            return true;
        }
        this.guestWalk.put(view.actorId(), place.orElseThrow());
        if (this.guestSaid.add(view.actorId())) {
            this.guestLog.info(view.resident().identityName() + " has reached the indoor guest stance at "
                + cell(place.orElseThrow().at()) + ".");
        }
        return true;
    }

    private static boolean sameCell(Location first, Location second) {
        return first.getWorld() == second.getWorld() && first.getBlockX() == second.getBlockX()
            && first.getBlockY() == second.getBlockY() && first.getBlockZ() == second.getBlockZ();
    }

    private boolean rise(final VillagerResidentView view, final long currentTick) {
        this.countedBedFailures.remove(view.actorId());
        this.heldBack.remove(view.actorId());
        this.guestRefused.remove(view.actorId());
        this.guestWalk.remove(view.actorId());
        this.guestSaid.remove(view.actorId());
        this.guestDug.remove(view.actorId());
        this.dropWalkHome(view.actorId());
        return this.beds.rise(view.actorId(), currentTick);
    }

    /** Cancels an unfinished walk home; returns whether one was still running. */
    private boolean dropWalkHome(final ActorId actorId) {
        final NavigationRequestId trip = this.homeTrips.remove(actorId);
        this.homeFrom.remove(actorId);
        this.diggingOut.remove(actorId);
        if (trip == null) {
            return false;
        }
        final boolean running = !this.outcomes.ended(trip);
        if (running) {
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, trip);
        }
        this.outcomes.forget(trip);
        return running;
    }

    /**
     * One pass's outcome.
     *
     * @param activeHomeTrips unfinished walks home after the pass
     * @param homeTripsStarted residents sent home this pass
     * @param bedEntries bed entries Core accepted this pass
     * @param wakes residents that rose this pass
     * @param skipped whether the pass skipped because the capture was incomplete
     */
    public record RhythmSummary(
        int activeHomeTrips,
        int homeTripsStarted,
        int bedEntries,
        int wakes,
        boolean skipped
    ) {
        /** @return whether anything changed this pass */
        public boolean changed() {
            return this.homeTripsStarted > 0 || this.bedEntries > 0 || this.wakes > 0;
        }
    }
}
