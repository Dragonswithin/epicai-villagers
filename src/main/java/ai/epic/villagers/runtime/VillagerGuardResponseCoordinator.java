package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.core.api.control.ControlService;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;

/**
 * Sends on-duty guards at their village's threats, and lets fighters collide.
 *
 * <p>A guard's own {@code GUARD} threat response (see {@code VillagerConductPolicy}) answers only
 * a hostile mob that sees or strikes it, never a player's strike. Every pass this coordinator gathers each village's threats,
 * most urgent first: the threat each resident fleeing or fighting names (its {@code threat_flight}
 * or {@code guard_engagement} episode, placed where that resident is; a cornered civilian fights
 * too), then those its lookouts see or its residents report ({@link VillagerThreatWatch}). A
 * threat a resident flees or fights counts only when the {@code answerable} test allows it: it must
 * stand inside the village's defended area ({@link VillagerDefendedArea}), where Core
 * keeps a guard's fight, so a resident fleeing a mob beyond it sends no guard Core would stop at
 * once ({@code left_area}), and a resident fleeing a player the village has not turned against
 * brings no guard. It
 * splits them among the village's on-duty guards ({@link VillagerDefenceAllocator}, within
 * {@link #RESPONSE_RADIUS_BLOCKS}): a guard already fighting a threat, or just sent at it, keeps
 * it, and a guard fleeing, escaping harm, eating its own
 * meal (Core's food-recovery reflex), or held for a conversation is not sent; a guard on a meal
 * break that has not started eating is. Each dispatch goes through {@code control().engage}; Core then
 * approaches and strikes as it does for the guard's own threat, suspending the guard's patrol
 * meanwhile, and ends the fight itself when the threat dies, leaves, or stays unseen. A dispatch
 * is remembered while its fight runs and forgotten once that fight ends; one whose fight never
 * shows within {@link #ENGAGE_GRACE_TICKS} (Core ended it at once, as for a target it cannot
 * reach) is forgotten too, and that guard is not sent at that threat again for
 * {@link #REFUSED_BACKOFF_TICKS}. At most {@link #MAX_DISPATCHES_PER_PASS} guards are sent a pass. Each village's threats and the guard
 * places they still need are reported ({@link Cover}), which {@link VillagerVillageAlert} reads
 * to raise the alarm and call up off-duty guards. Every resident is noncolliding except while it fights: the body collides
 * from a {@code guard_engagement} start to its end, so a fighter shoves and is shoved like a
 * villager. Server-thread only.</p>
 * Hunt-owned encounters remain visible for collision and guard allocation. Their original
 * engagement alone supplies no defence threat; independent sightings still do.
 */
public final class VillagerGuardResponseCoordinator {
    static final double RESPONSE_RADIUS_BLOCKS = 48.0D;
    static final long ENGAGE_GRACE_TICKS = 40L;
    static final long REFUSED_BACKOFF_TICKS = 200L;
    static final int MAX_DISPATCHES_PER_PASS = 4;

    private final ControlService control;
    private final ActorService actors;
    private final VillagerThreatWatch watch;
    private final BiPredicate<UUID, String> answerable;
    private final Map<ActorId, Dispatch> dispatches = new HashMap<>();
    private final Map<Refusal, Long> backoffUntil = new HashMap<>();
    private final Set<ActorId> colliding = new HashSet<>();
    private java.util.function.ToDoubleFunction<UUID> courage=identity->ai.epic.villagers.api.VillagerDisposition.NEUTRAL;

    /**
     * Creates the coordinator.
     *
     * @param control Core control service for directed engagements
     * @param actors Core actor service for per-actor collision
     * @param watch the threats guards see
     * @param answerable whether guards are sent at an entity a resident of a village (key) flees
     *     or fights: one inside that village's defended area that is a mob, or a player that
     *     village holds hostile
     */
    public VillagerGuardResponseCoordinator(
        final ControlService control,
        final ActorService actors,
        final VillagerThreatWatch watch,
        final BiPredicate<UUID, String> answerable
    ) {
        this.control = java.util.Objects.requireNonNull(control, "control");
        this.actors = java.util.Objects.requireNonNull(actors, "actors");
        this.watch = java.util.Objects.requireNonNull(watch, "watch");
        this.answerable = java.util.Objects.requireNonNull(answerable, "answerable");
    }

    void courage(final java.util.function.ToDoubleFunction<UUID> reader) { this.courage=java.util.Objects.requireNonNull(reader,"reader"); }

    /**
     * Runs one pass.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param episodes open reflex episodes by resident, oldest first
     * @param unavailable guards that may not be sent: held for a conversation, or held by their
     *     bed while a call-up stands them up
     * @return the pass summary
     */
    public ResponseSummary tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> episodes,
        final Set<ActorId> unavailable
    ) {
        final int collisionChanges = this.reconcileCollision(episodes);
        if (!capture.complete()) {
            return new ResponseSummary(0, collisionChanges, Map.of());
        }
        this.forgetEndedDispatches(currentTick, episodes);
        int dispatched = 0;
        final Map<String, Cover> cover = new HashMap<>();
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final List<VillagerDefenceAllocator.Threat> threats = this.threats(village, capture, episodes);
            if (threats.isEmpty()) {
                continue;
            }
            final VillagerDefenceAllocator.Allocation allocation = VillagerDefenceAllocator.allocate(
                threats, this.guards(village.key(), capture, episodes, unavailable), RESPONSE_RADIUS_BLOCKS
            );
            cover.put(village.key(), new Cover(threats.size(), allocation.uncovered()));
            for (Map.Entry<ActorId, UUID> dispatch : allocation.dispatch().entrySet()) {
                if (dispatched >= MAX_DISPATCHES_PER_PASS) {
                    break;
                }
                if (this.backoffUntil.containsKey(new Refusal(dispatch.getKey(), dispatch.getValue()))) {
                    continue;
                }
                final ApiResult<ActorId> engaged = this.control.engage(
                    VillagerOwnership.PLUGIN_KEY, dispatch.getKey(), dispatch.getValue()
                );
                if (engaged.succeeded() || engaged.outcome() == ApiOutcome.ACCEPTED) {
                    this.dispatches.put(dispatch.getKey(), new Dispatch(dispatch.getValue(), currentTick, false));
                    dispatched++;
                }
            }
        }
        return new ResponseSummary(dispatched, collisionChanges, Map.copyOf(cover));
    }

    /** Ends collision for every fighter it turned on and forgets dispatches. */
    public void stop() {
        for (ActorId actorId : Set.copyOf(this.colliding)) {
            this.actors.setCollidable(VillagerOwnership.PLUGIN_KEY, actorId, false);
        }
        this.colliding.clear();
        this.dispatches.clear();
        this.backoffUntil.clear();
    }

    /** @return guards directed at a threat whose fight is running or about to start */
    public Set<ActorId> dispatchedGuards() {
        return Set.copyOf(this.dispatches.keySet());
    }

    private java.util.function.BiPredicate<ActorId, VillagerReflexEpisodes.Episode> ignoredThreatEpisode =
        (actor, episode) -> false;

    /** Excludes a consumer-owned engagement from threat discovery while retaining its combat state. */
    void ignoreThreatEpisode(java.util.function.BiPredicate<ActorId, VillagerReflexEpisodes.Episode> ignored) {
        this.ignoredThreatEpisode = java.util.Objects.requireNonNull(ignored);
    }

    private List<VillagerDefenceAllocator.Threat> threats(
        final VillagerResidentCapture.Village village,
        final VillagerResidentCapture capture,
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> episodes
    ) {
        final Map<UUID, VillagerDefenceAllocator.Threat> threats = new LinkedHashMap<>();
        for (VillagerResidentView resident : capture.residents()) {
            if (!resident.villageKey().equals(village.key()) || resident.position() == null) {
                continue;
            }
            episodes.getOrDefault(resident.actorId(), List.of()).stream()
                .filter(episode -> episode.kind() == ReflexEpisodeKind.THREAT_FLIGHT
                    || episode.kind() == ReflexEpisodeKind.GUARD_ENGAGEMENT)
                .filter(episode -> !this.ignoredThreatEpisode.test(resident.actorId(), episode))
                .flatMap(episode -> episode.threatEntity().stream())
                .findFirst()
                .filter(threat -> this.answerable.test(threat, village.key()))
                .ifPresent(threat -> threats.putIfAbsent(threat, new VillagerDefenceAllocator.Threat(
                    threat, resident.position().getX(), resident.position().getY(), resident.position().getZ(), 1
                )));
        }
        for (VillagerDefenceAllocator.Threat seen : this.watch.threats(village.key(), village.center())) {
            final VillagerDefenceAllocator.Threat fled = threats.get(seen.entityId());
            threats.put(seen.entityId(), fled == null ? seen : new VillagerDefenceAllocator.Threat(
                fled.entityId(), fled.x(), fled.y(), fled.z(), Math.max(fled.guardsNeeded(), seen.guardsNeeded())
            ));
        }
        return new ArrayList<>(threats.values());
    }

    private List<VillagerDefenceAllocator.Guard> guards(
        final String villageKey,
        final VillagerResidentCapture capture,
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> episodes,
        final Set<ActorId> unavailable
    ) {
        final List<VillagerDefenceAllocator.Guard> guards = new ArrayList<>();
        for (VillagerResidentView view : capture.residents()) {
            if (!view.onDuty() || !view.villageKey().equals(villageKey) || view.position() == null) {
                continue;
            }
            final List<VillagerReflexEpisodes.Episode> open = episodes.get(view.actorId());
            Optional<UUID> fighting = fightTarget(open);
            final Dispatch remembered = this.dispatches.get(view.actorId());
            if (fighting.isEmpty() && remembered != null) {
                fighting = Optional.of(remembered.threat());
            }
            guards.add(new VillagerDefenceAllocator.Guard(
                view.actorId(), view.position().getX(), view.position().getY(), view.position().getZ(),
                fighting, open == null && !unavailable.contains(view.actorId()),this.courage.applyAsDouble(view.resident().identityId())
            ));
        }
        return guards;
    }

    private int reconcileCollision(final Map<ActorId, List<VillagerReflexEpisodes.Episode>> episodes) {
        int changes = 0;
        for (Map.Entry<ActorId, List<VillagerReflexEpisodes.Episode>> entry : episodes.entrySet()) {
            if (isFighting(entry.getValue()) && !this.colliding.contains(entry.getKey())
                && this.actors.setCollidable(VillagerOwnership.PLUGIN_KEY, entry.getKey(), true).succeeded()) {
                this.colliding.add(entry.getKey());
                changes++;
            }
        }
        for (ActorId actorId : Set.copyOf(this.colliding)) {
            if (isFighting(episodes.get(actorId))) {
                continue;
            }
            final ApiResult<ActorId> restored =
                this.actors.setCollidable(VillagerOwnership.PLUGIN_KEY, actorId, false);
            if (restored.succeeded() || restored.outcome() == ApiOutcome.NOT_FOUND) {
                this.colliding.remove(actorId);
                changes++;
            }
        }
        return changes;
    }

    private static Optional<UUID> fightTarget(final List<VillagerReflexEpisodes.Episode> episodes) {
        if (episodes == null) {
            return Optional.empty();
        }
        return episodes.stream()
            .filter(episode -> episode.kind() == ReflexEpisodeKind.GUARD_ENGAGEMENT)
            .flatMap(episode -> episode.threatEntity().stream())
            .findFirst();
    }

    private static boolean isFighting(final List<VillagerReflexEpisodes.Episode> episodes) {
        return episodes != null && episodes.stream()
            .anyMatch(episode -> episode.kind() == ReflexEpisodeKind.GUARD_ENGAGEMENT);
    }

    private void forgetEndedDispatches(
        final long currentTick,
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> episodes
    ) {
        for (Map.Entry<ActorId, Dispatch> entry : Map.copyOf(this.dispatches).entrySet()) {
            final Dispatch dispatch = entry.getValue();
            if (isFighting(episodes.get(entry.getKey()))) {
                if (!dispatch.engaged()) {
                    this.dispatches.put(entry.getKey(), new Dispatch(dispatch.threat(), dispatch.tick(), true));
                }
            } else if (dispatch.engaged() || currentTick - dispatch.tick() >= ENGAGE_GRACE_TICKS) {
                this.dispatches.remove(entry.getKey());
                if (!dispatch.engaged()) {
                    this.backoffUntil.put(new Refusal(entry.getKey(), dispatch.threat()), currentTick + REFUSED_BACKOFF_TICKS);
                }
            }
        }
        this.backoffUntil.values().removeIf(until -> currentTick >= until);
    }

    /** A guard sent at a threat, and whether its fight has been seen running. */
    private record Dispatch(UUID threat, long tick, boolean engaged) {
    }

    /** A guard Core would not keep fighting a threat. */
    private record Refusal(ActorId guard, UUID threat) {
    }

    /**
     * One village's threats in a pass.
     *
     * @param threats distinct threats found
     * @param uncovered guard places they still needed after the pass
     */
    public record Cover(int threats, int uncovered) {
        /** A village with no threat. */
        public static final Cover NONE = new Cover(0, 0);
    }

    /**
     * One pass's outcome.
     *
     * @param dispatched guards directed at a threat this pass
     * @param collisionChanges fighters whose collision was turned on or off this pass
     * @param villages threats and missing guard places by village key, for villages with a threat
     */
    public record ResponseSummary(int dispatched, int collisionChanges, Map<String, Cover> villages) {
        /** Copies the villages. */
        public ResponseSummary {
            villages = Map.copyOf(villages);
        }

        /** @return guard places every village's threats still needed after the pass */
        public int uncovered() {
            return this.villages.values().stream().mapToInt(Cover::uncovered).sum();
        }

        /** @return whether anything changed this pass */
        public boolean changed() {
            return this.dispatched > 0 || this.collisionChanges > 0;
        }
    }
}
