package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.perception.EnvironmentSnapshot;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.WorldWeather;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.bukkit.Location;

/**
 * Sends residents home from a thunderstorm, or to their village's gather building from an attack on
 * the village, and keeps them there until it is over. Ordinary rain stops no work and sends nobody home (the maintainer,
 * 2026-11-29: "normal rain should not stop any work thunderstorm bring out the mobs that attack villagers so that
 * should stop work and send them home for safty").
 *
 * <p>Thunderstorm: Core reports, per actor, the world's weather ({@code perception().environment}:
 * {@code weather}, {@code THUNDER} for a thunderstorm); it attaches no shelter policy. Each pass this coordinator
 * reads at most {@link #READS_PER_PASS} active, off-duty residents in rotation, working or not, skipping
 * worlds whose latest read within {@link #WEATHER_MEMORY_TICKS} was no thunderstorm. Attack: every active,
 * off-duty resident of a village whose alarm is up ({@link VillagerVillageAlert}: a raid, or a
 * siege of several threats) is taken at once, working or not; the alarm wakes a sleeper of a
 * village that has a gather building, so it is taken too.</p>
 *
 * <p>A resident taken over has its itinerary or work preempted by the host, and on a later pass
 * walks to the stand point beside its own bed, which lies under its roof, or, taken by an alarm,
 * to its stance inside the gather building ({@link VillagerRallyPoints#stance}, the maintainer, 2026-10-21)
 * when assigned one. An alarm can redirect an existing storm shelter, including a resident already
 * at home. When the alarm ends, a resident still sheltering from the storm returns home. A change of
 * gather stance retires only this shelter's previous walk; at most
 * {@link #WALKS_PER_PASS} walks are submitted a pass. It stays there, counted as driven so no
 * visit or work is admitted, until its village's alarm is down and, if the storm sent it, a read
 * every {@link #WEATHER_MEMORY_TICKS} finds no thunderstorm; or until its phase leaves
 * {@code ACTIVE} (the daily rhythm then takes over), or another owner such as a conversation
 * hold or a reflex episode needs it (it is taken again once that ends, while the alarm is up).
 * Guards on duty, and guards called up, keep to their duty. Walk ends come from
 * {@link VillagerNavigationOutcomes}. A walk that fails with no way found and leaves its resident no nearer is reported
 * to {@link VillagerCutOff} as one to shelter and asked once more with water allowed, then dug out to the nearest ground
 * above it ({@link VillagerDigOutGoal}), from where the dry walk goes on; the next
 * such failure is said and backs the shelter walk off, and the resident shelters where it stands. Server-thread only.</p>
 */
public final class VillagerShelterCoordinator {
    static final int READS_PER_PASS = 8;
    static final long WEATHER_MEMORY_TICKS = 200L;
    static final int WALKS_PER_PASS = 8;

    private final PerceptionService perception;
    private final NavigationService navigation;
    private final VillagerNavigationOutcomes outcomes;
    private final VillagerVillageFeatureCatalog.StandpointResolver resolver;
    private final Function<ActorId, Optional<WorldPosition>> gatherStance;
    private final Map<ActorId, Shelter> sheltering = new HashMap<>();
    private final Map<UUID, Weather> weatherByWorld = new HashMap<>();
    private int cursor;

    /**
     * Creates the coordinator.
     *
     * @param perception Core perception service for the environment at each resident
     * @param navigation Core navigation service
     * @param outcomes request ends learned from Core events
     * @param resolver stand point resolver for the bed doorstep
     * @param gatherStance where an alarmed resident gathers inside its village's gather building
     */
    public VillagerShelterCoordinator(
        final PerceptionService perception,
        final NavigationService navigation,
        final VillagerNavigationOutcomes outcomes,
        final VillagerVillageFeatureCatalog.StandpointResolver resolver,
        final Function<ActorId, Optional<WorldPosition>> gatherStance
    ) {
        this.perception = java.util.Objects.requireNonNull(perception, "perception");
        this.navigation = java.util.Objects.requireNonNull(navigation, "navigation");
        this.outcomes = java.util.Objects.requireNonNull(outcomes, "outcomes");
        this.resolver = java.util.Objects.requireNonNull(resolver, "resolver");
        this.gatherStance = java.util.Objects.requireNonNull(gatherStance, "gatherStance");
    }

    /**
     * Runs one pass.
     *
     * @param currentTick server tick
     * @param capture latest resident capture, with called-up guards on duty
     * @param withheld residents another owner needs now: a conversation hold, a reflex
     *     episode, a patrol, or the daily rhythm
     * @param working residents a farm, forest, or herd session drives; a thunderstorm and an alarm take them
     *     as they take anyone
     * @param alarmed villages whose alarm is up
     * @return the pass summary, naming residents whose itinerary or work the host must preempt
     */
    public ShelterSummary tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<ActorId> withheld,
        final Set<ActorId> working,
        final Set<String> alarmed
    ) {
        if (!capture.complete()) {
            return new ShelterSummary(Set.of(), 0, 0, 0);
        }
        int released = 0;
        for (Map.Entry<ActorId, Shelter> entry : Map.copyOf(this.sheltering).entrySet()) {
            final ActorId actorId = entry.getKey();
            final Shelter shelter = entry.getValue();
            final VillagerResidentView view = capture.byActor(actorId).orElse(null);
            if (view == null || view.phase() != VillagerDailyPhase.ACTIVE || view.onDuty()
                || withheld.contains(actorId) || this.over(view, shelter, alarmed, currentTick)) {
                this.release(actorId);
                released++;
            } else if (shelter.walk != null && this.outcomes.ended(shelter.walk)) {
                final java.util.Optional<VillagerNavigationOutcomes.Outcome> outcome = this.outcomes.outcome(shelter.walk);
                VillagerCutOff.Verdict verdict = VillagerCutOff.Verdict.NONE;
                final boolean dug = shelter.dugOut;
                shelter.dugOut = false;
                if (outcome.filter(VillagerNavigationOutcomes.Outcome::arrived).isPresent()) {
                    this.cutOff.clear(actorId, VillagerCutOff.Purpose.SHELTER);
                    if (dug) {
                        // Out on the ground above: the ordinary dry walk to shelter goes on from here.
                        verdict = VillagerCutOff.Verdict.DIG;
                    }
                } else if (shelter.from != null && outcome.filter(ended -> ended.state() == ai.epic.core.api.navigation.NavigationState.FAILED).isPresent()) {
                    final java.util.Optional<ai.epic.core.api.navigation.NavigationStatus> status = this.navigation.status(shelter.walk).value();
                    if (status.isPresent()) {
                        verdict = this.cutOff.failed(view.resident().identityName(), actorId, VillagerCutOff.Purpose.SHELTER, shelter.from,
                            status.orElseThrow(), currentTick);
                    }
                }
                this.outcomes.forget(shelter.walk);
                shelter.walk = null;
                // Cut off from shelter: asked once more with water, then with digging allowed (VillagerCutOff); otherwise
                // it shelters where it is.
                shelter.home = verdict != VillagerCutOff.Verdict.WADE && verdict != VillagerCutOff.Verdict.DIG;
            }
        }
        final Set<ActorId> takeovers = new HashSet<>();
        final int fromAttack = this.takeAlarmed(currentTick, capture, withheld, alarmed, takeovers);
        this.detectThunder(currentTick, capture, withheld, takeovers);
        int walks = 0;
        for (VillagerResidentView view : capture.residents()) {
            if (walks >= WALKS_PER_PASS) {
                break;
            }
            final Shelter shelter = this.sheltering.get(view.actorId());
            if (shelter == null || takeovers.contains(view.actorId())) {
                continue;
            }
            final WorldPosition gather = alarmed.contains(view.villageKey())
                ? this.gatherStance.apply(view.actorId()).orElse(null) : null;
            if (!Objects.equals(shelter.gather, gather) && !this.retarget(view.actorId(), shelter, gather)) {
                walks++;
                continue;
            }
            if (!shelter.home && shelter.walk == null) {
                this.walkHome(view, shelter, currentTick);
                walks++;
            }
        }
        return new ShelterSummary(Set.copyOf(takeovers), takeovers.size() - fromAttack, fromAttack, released);
    }

    /** @return residents sheltering from a thunderstorm or an attack, walking home or already there */
    public Set<ActorId> activeActorIds() {
        return Set.copyOf(this.sheltering.keySet());
    }

    /** Cancels unfinished walks home and forgets every shelter and weather reading. */
    public void stop() {
        Set.copyOf(this.sheltering.keySet()).forEach(this::release);
        this.weatherByWorld.clear();
        this.cursor = 0;
    }

    private int takeAlarmed(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<ActorId> withheld,
        final Set<String> alarmed,
        final Set<ActorId> takeovers
    ) {
        int taken = 0;
        for (VillagerResidentView view : capture.residents()) {
            if (alarmed.contains(view.villageKey()) && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty()
                && !withheld.contains(view.actorId()) && !this.sheltering.containsKey(view.actorId())) {
                final WorldPosition gather = this.gatherStance.apply(view.actorId()).orElse(null);
                this.sheltering.put(view.actorId(), new Shelter(currentTick, false, gather));
                takeovers.add(view.actorId());
                taken++;
            }
        }
        return taken;
    }

    /**
     * Takes residents of a world whose weather Core reads as a thunderstorm, working or not (ordinary
     * rain stops no work; a thunderstorm brings out the mobs that attack villagers, so it stops work and sends them home).
     */
    private void detectThunder(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<ActorId> withheld,
        final Set<ActorId> takeovers
    ) {
        final List<VillagerResidentView> candidates = capture.residents().stream()
            .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty())
            .filter(view -> !withheld.contains(view.actorId()))
            .filter(view -> !this.sheltering.containsKey(view.actorId()))
            .sorted(Comparator.comparing(view -> view.actorId().toString()))
            .toList();
        if (candidates.isEmpty()) {
            return;
        }
        int reads = 0;
        for (int offset = 0; offset < candidates.size() && reads < READS_PER_PASS; offset++) {
            final VillagerResidentView view = candidates.get((this.cursor + offset) % candidates.size());
            final Weather known = this.weatherByWorld.get(view.world().getUID());
            if (known != null && known.weather != WorldWeather.THUNDER
                && currentTick - known.tick < WEATHER_MEMORY_TICKS) {
                continue;
            }
            reads++;
            final EnvironmentSnapshot environment = this.read(view, currentTick);
            if (environment != null && environment.weather() == WorldWeather.THUNDER) {
                this.sheltering.put(view.actorId(), new Shelter(currentTick, true, null));
                takeovers.add(view.actorId());
            }
        }
        this.cursor = (this.cursor + Math.max(1, reads)) % candidates.size();
    }

    /** A shelter is over once the village's alarm is down and, for one a thunderstorm began, the thunder has stopped. */
    private boolean over(
        final VillagerResidentView view,
        final Shelter shelter,
        final Set<String> alarmed,
        final long currentTick
    ) {
        if (alarmed.contains(view.villageKey())) {
            return false;
        }
        if (!shelter.rain) {
            return true;
        }
        if (currentTick - shelter.checkedTick < WEATHER_MEMORY_TICKS) {
            return false;
        }
        shelter.checkedTick = currentTick;
        final EnvironmentSnapshot environment = this.read(view, currentTick);
        return environment != null && environment.weather() != WorldWeather.THUNDER;
    }

    private EnvironmentSnapshot read(final VillagerResidentView view, final long currentTick) {
        final EnvironmentSnapshot environment = this.perception.environment(view.actorId()).value()
            .orElse(null);
        if (environment != null) {
            this.weatherByWorld.put(view.world().getUID(), new Weather(environment.weather(), currentTick));
        }
        return environment;
    }

    /** @param cutOff the residents cut off from where their walks go, shared with the other owners */
    void cutOff(final VillagerCutOff cutOff) {
        this.cutOff = java.util.Objects.requireNonNull(cutOff, "cutOff");
    }

    private VillagerCutOff cutOff = new VillagerCutOff(java.util.logging.Logger.getLogger(VillagerShelterCoordinator.class.getName()));
    /** Where a resident cut off from shelter digs out to; none set, a dig out has nowhere to go (tests only). */
    private VillagerDigOutGoal digOut;

    /** @param digOut where a resident cut off from shelter digs out to */
    void digOut(final VillagerDigOutGoal digOut) {
        this.digOut = java.util.Objects.requireNonNull(digOut, "digOut");
    }

    /** Switches between the resident's doorstep and its assigned gather stance on the server thread. */
    private boolean retarget(final ActorId actorId, final Shelter shelter, final WorldPosition gather) {
        if (shelter.walk != null && !this.outcomes.ended(shelter.walk)) {
            final var cancellation = this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, shelter.walk);
            if (!cancellation.succeeded() && cancellation.outcome() != ApiOutcome.NOT_FOUND) {
                return false;
            }
        }
        this.outcomes.forget(shelter.walk);
        shelter.walk = null;
        shelter.gather = gather;
        shelter.dugOut = false;
        shelter.home = false;
        this.cutOff.clear(actorId, VillagerCutOff.Purpose.SHELTER);
        return true;
    }

    private void walkHome(final VillagerResidentView view, final Shelter shelter, final long currentTick) {
        final VillageBedOwnerKey owner = view.resident().owner();
        final Location doorstep = shelter.gather == null
            ? this.resolver.resolve(VillagerVillageFeatureKind.HOMESTEAD, view.world(), owner.bedX(), owner.bedY(), owner.bedZ())
            : new Location(view.world(), shelter.gather.x(), shelter.gather.y(), shelter.gather.z());
        if (doorstep == null || !this.cutOff.mayAsk(view.actorId(), VillagerCutOff.Purpose.SHELTER, currentTick)) {
            shelter.home = true;
            return;
        }
        final boolean dig = this.cutOff.digging(view.actorId(), VillagerCutOff.Purpose.SHELTER);
        final java.util.Optional<Location> out = !dig || view.position() == null || this.digOut == null ? java.util.Optional.empty()
            : this.digOut.find(view.world(), view.position(), doorstep);
        if (dig && out.isEmpty()) {
            this.cutOff.nowhereToDig(view.resident().identityName(), view.actorId(), VillagerCutOff.Purpose.SHELTER,
                view.position() == null ? doorstep : view.position(), currentTick);
            shelter.home = true;
            return;
        }
        final ApiResult<NavigationRequestId> result = this.navigation.submit(
            dig ? VillagerNavigationRequests.diggingOut(view.actorId(), owner.ownerKey(), out.orElseThrow(), java.time.Instant.now())
                : this.cutOff.wading(view.actorId(), VillagerCutOff.Purpose.SHELTER)
                ? VillagerNavigationRequests.wading(view.actorId(), doorstep, NavigationPriority.ROUTINE)
                : VillagerNavigationRequests.visit(view.actorId(), doorstep, NavigationPriority.ROUTINE)
        );
        if (result.outcome() == ApiOutcome.ACCEPTED || result.succeeded()) {
            shelter.walk = result.value().orElseThrow();
            shelter.from = view.position() == null ? null : view.position().clone();
            shelter.dugOut = dig;
            this.outcomes.watch(shelter.walk);
        } else if (result.outcome() != ApiOutcome.CONFLICT && !VillagerMutations.paused(result.code())) {
            // A busy body, or Core's pause for server pressure, is asked again; only another refusal settles it where it stands.
            shelter.home = true;
        }
    }

    private void release(final ActorId actorId) {
        final Shelter shelter = this.sheltering.remove(actorId);
        if (shelter != null && shelter.walk != null) {
            if (!this.outcomes.ended(shelter.walk)) {
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, shelter.walk);
            }
            this.outcomes.forget(shelter.walk);
        }
    }

    private static Set<ActorId> union(final Set<ActorId> first, final Set<ActorId> second) {
        final Set<ActorId> union = new HashSet<>(first);
        union.addAll(second);
        return union;
    }

    /** One resident's shelter. Rain tracks its original cause, while gather tracks its current destination. */
    private static final class Shelter {
        private final boolean rain;
        /** Null when the current destination is the homestead. */
        private WorldPosition gather;
        private NavigationRequestId walk;
        /** Where the body stood when its walk was asked, for whether a failed one brought it nearer. */
        private Location from;
        /** Whether its walk under way is a dig out to the ground above it, after which the dry walk goes on. */
        private boolean dugOut;
        private boolean home;
        private long checkedTick;

        private Shelter(final long startedTick, final boolean rain, final WorldPosition gather) {
            this.checkedTick = startedTick;
            this.rain = rain;
            this.gather = gather;
        }
    }

    private record Weather(WorldWeather weather, long tick) {
    }

    /**
     * One pass's outcome.
     *
     * @param takeovers residents taken this pass, whose itinerary or work the host preempts
     * @param fromRain shelters the rain started this pass
     * @param fromAttack shelters an alarm started this pass
     * @param released shelters ended this pass
     */
    public record ShelterSummary(Set<ActorId> takeovers, int fromRain, int fromAttack, int released) {
        /** @return whether anything changed this pass */
        public boolean changed() {
            return this.fromRain > 0 || this.fromAttack > 0 || this.released > 0;
        }
    }
}
