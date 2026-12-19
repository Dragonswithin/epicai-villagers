package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEncounter;
import ai.epic.villagers.api.VillagerEncounterCause;
import ai.epic.villagers.api.VillagerEncounterEventKind;
import ai.epic.villagers.api.VillagerEncounterId;
import ai.epic.villagers.api.VillagerEncounterParty;
import ai.epic.villagers.api.VillagerEncounterService;
import ai.epic.villagers.api.VillagerEngagementId;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Starts, keeps and ends encounters between residents: two residents of one village who stop and
 * face each other for a bounded time (Villagers API 2.9; "Villagers will be talking
 * to each other as well as the players"). When they stop is decided here; what they say is the
 * consumer's ({@code VillagerEncounterService}). An admitted player guest can keep that same social
 * encounter open through {@link VillagerEncounterGuests} without displacing either resident's native hold.
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS} {@link #tick} pairs the free residents of each village. A
 * resident is free when the capture has it awake in its active phase, off duty, in a village whose
 * alarm is down, outside a reflex episode, absent from the host's {@code busy} map (requests and
 * every owner's task), under no conversation hold and past its {@link #RESIDENT_WAIT_TICKS}. Pairs
 * that have just finished a hand-over ({@link #handedOver}, kept {@link #HAND_OVER_WINDOW_TICKS})
 * within {@link #HAND_OVER_BLOCKS} come first, as {@link VillagerEncounterCause#HAND_OVER}; then a resident that walked
 * to a friend or a neighbour to see it ({@link #visited}), as an ordinary encounter with no chance drawn; then any
 * two within {@link #MEET_BLOCKS} across and {@link #MEET_RISE} up or down, as
 * {@link VillagerEncounterCause#AT_FEATURE} when their midpoint is at a gathering place
 * ({@code atFeature}) or {@link VillagerEncounterCause#PASSING}. A pair not met in the last
 * {@link #PAIR_WAIT_TICKS} stops with a chance of {@link #CHANCE} times the lower of the two
 * sociability dispositions per check (twice that after a hand-over; never at 0.0), and stays {@link #MIN_TICKS} plus up to {@link #SPAN_TICKS} by
 * that sociability; at most {@link #MAX_PER_VILLAGE} encounters run per village. Residents talk to
 * each other to be heard, so where a player is near their midpoint ({@code heard})
 * a pair stops from up to {@link #HEARD_MEET_BLOCKS} apart, at {@link #HEARD_CHANCE_FACTOR} times
 * the chance.</p>
 *
 * <p>{@link #meet} is the operator's lever for live proofs: it starts an encounter at once between
 * two named residents who are free by the same rules and within {@link #OPERATOR_MEET_BLOCKS} of
 * each other across ({@link #OPERATOR_MEET_RISE} up or down) in one village, regardless of waits, the village limit, sociability and chance.
 * {@link #meetNear} does the same for the two free residents nearest an operator (within
 * {@link #NEAR_OPERATOR_BLOCKS}); one that finds no pair can keep looking on every later pass until
 * its deadline, at most {@link #MAX_NEAR_WAIT_TICKS}, and answers the operator once, by the reply it
 * was given. A refusal names what keeps a resident (its phase, duty, the alarm, a reflex, the owner
 * the host names in {@code busy}, or a hold).</p>
 *
 * <p>{@link #startTrade} starts a {@link VillagerEncounterCause#TRADE} encounter for two residents
 * {@code VillagerNeighbourTrades} brought together, and {@link #deal} puts that trade's deal on the
 * encounter's record and publishes it (API 2.13).</p>
 *
 * <p>An encounter is two conversation holds that Villagers holds itself
 * ({@link VillagerOwnership#PLUGIN_KEY}, reason {@link #REASON}), each focused on the other's body, so
 * the host's hold preemption stops both and {@link VillagerEngagementFacing} turns them to each
 * other. Each pass checks both holds: one that another plugin's hold or a resident request replaced,
 * or that a greeting renewed, ends the encounter {@code engaged}; one that expired ends it
 * {@code expired}; a reflex, the alarm, leaving the active phase, or a resident missing from a
 * complete capture end it with the matching code. The other hold, still Villagers', is then
 * released, and both wait {@link #RESIDENT_WAIT_TICKS} before another. {@link #extend} moves both holds' end, clamped to
 * {@link VillagerEncounterService#MAX_ENCOUNTER_TICKS} from the start. Each start, extension and end
 * and each deal goes to the sink ({@link #onEvents}); starts and ends also go to the activity log. Pure state over the registry, with no
 * Core calls; the random source and gathering-place test are passed in. Server-thread only.</p>
 */
public final class VillagerResidentEncounters {
    /** Reason code of the holds an encounter places. */
    public static final String REASON = "encounter";
    static final long CHECK_PERIOD_TICKS = 40L;
    static final double MEET_BLOCKS = 4.0D;
    static final double MEET_RISE = 2.0D;
    static final double HAND_OVER_BLOCKS = 6.0D;
    static final long HAND_OVER_WINDOW_TICKS = 200L;
    static final int MIN_TICKS = 100;
    static final int SPAN_TICKS = 140;
    static final double CHANCE = 0.5D;
    static final long RESIDENT_WAIT_TICKS = 2_400L;
    static final long PAIR_WAIT_TICKS = 12_000L;
    static final int MAX_PER_VILLAGE = 2;
    static final double HEARD_MEET_BLOCKS = 6.0D;
    static final double HEARD_CHANCE_FACTOR = 2.0D;
    static final double OPERATOR_MEET_BLOCKS = 16.0D;
    static final double OPERATOR_MEET_RISE = 4.0D;
    static final double NEAR_OPERATOR_BLOCKS = 24.0D;
    static final long MAX_NEAR_WAIT_TICKS = 6_000L;

    private final VillagerEngagementRegistry engagements;
    private final ToDoubleFunction<ActorId> sociability;
    private final Function<VillagerResidentView, Optional<UUID>> bodies;
    private final BiPredicate<String, Location> atFeature;
    private final Predicate<Location> heard;
    private final DoubleSupplier random;
    private final Logger activity;
    private final VillagerEncounterGuests guests = new VillagerEncounterGuests(this);
    private Presence presence = (pair, first, second, player) -> false;

    /** Verifies the named online player can currently hear both original resident bodies. */
    @FunctionalInterface
    interface Presence {
        boolean hears(VillagerEncounter pair, UUID firstBody, UUID secondBody, UUID player);
    }

    void guestPresence(final Presence presence) {
        this.presence = Objects.requireNonNull(presence);
    }

    /** Read-only operator snapshot of the original pair, both hold identities and live participant count. */
    public List<String> statusLines(final String id, final long now) {
        final List<String> rows = new ArrayList<>();
        for (final Running pair : this.running.values()) {
            final VillagerEncounter original = pair.encounter();
            if (!id.isEmpty() && !original.encounterId().toString().equalsIgnoreCase(id)) {
                continue;
            }
            rows.add("encounter=" + original.encounterId() + " cause=" + original.cause()
                + " first=" + original.first().actorId() + " firstHold=" + pair.firstHold()
                + " firstActive=" + this.originalActive(original.first().actorId(), pair.firstHold(), now)
                + " second=" + original.second().actorId() + " secondHold=" + pair.secondHold()
                + " secondActive=" + this.originalActive(original.second().actorId(), pair.secondHold(), now)
                + " joined=" + this.guests.count(original.encounterId(), now));
        }
        return rows.isEmpty() ? List.of("No matching active resident encounter.") : List.copyOf(rows);
    }

    private boolean originalActive(final ActorId actor, final VillagerEngagementId original, final long now) {
        return this.engagements.activeFor(actor).filter(hold -> hold.engagementId().equals(original)
            && REASON.equals(hold.reasonCode()) && now < hold.expiresTick() && hold.leaving().isEmpty()).isPresent();
    }

    /** The server-thread owner of opt-in player memberships; normal holds still interrupt encounters. */
    public VillagerEncounterGuests guests() {
        return this.guests;
    }

    long guestLimit() {
        return this.engagements.talkTicks();
    }

    VillagerEncounter forGuest(final VillagerEncounterId id, final UUID player, final long now) {
        final Running pair = this.running.get(id);
        if (pair == null || pair.encounter().cause() == VillagerEncounterCause.TRADE
            || now >= this.guests.heldUntil(pair.encounter()) || !this.ours(pair)) {
            return null;
        }
        for (final ActorId party : pair.holds().keySet()) {
            final VillagerEngagementStatus hold = this.engagements.activeFor(party).orElseThrow();
            if (now >= hold.expiresTick() || hold.leaving().isPresent()) {
                return null;
            }
        }
        return this.presence.hears(pair.encounter(), pair.secondFocus(), pair.firstFocus(), player) ? pair.encounter() : null;
    }

    private final Map<VillagerEncounterId, Running> running = new LinkedHashMap<>();
    private final Map<ActorId, Long> residentWaitUntil = new HashMap<>();
    private final Map<Set<ActorId>, Long> pairWaitUntil = new HashMap<>();
    private final Map<Set<ActorId>, HandOver> handOvers = new LinkedHashMap<>();
    /** Residents that walked to a friend or a neighbour to see it, met first like a hand-over (Villagers API 3.3). */
    private final Map<Set<ActorId>, HandOver> visits = new LinkedHashMap<>();
    private final List<NearMeet> nearMeets = new ArrayList<>();
    private Sink sink = (kind, encounter, reason) -> { };

    /** Whom each character likes and dislikes (API 3.8); nobody until the host says. */
    private VillagerStandings standings = VillagerStandings.NONE;

    /** @param standings whom each character likes and dislikes */
    void standings(final VillagerStandings standings) {
        this.standings = java.util.Objects.requireNonNull(standings, "standings");
    }
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner.
     *
     * @param engagements conversation holds, where each encounter's two holds live
     * @param sociability each resident's {@code SOCIABILITY} disposition, 0.5 when none is set
     * @param bodies a resident's body entity, which the other faces
     * @param atFeature whether a point of a village is at its meeting well or gather building
     * @param heard whether a player is near enough a point to hear residents talking there
     * @param random uniform values in [0, 1)
     * @param activity where starts and ends are logged
     */
    public VillagerResidentEncounters(
        final VillagerEngagementRegistry engagements,
        final ToDoubleFunction<ActorId> sociability,
        final Function<VillagerResidentView, Optional<UUID>> bodies,
        final BiPredicate<String, Location> atFeature,
        final Predicate<Location> heard,
        final DoubleSupplier random,
        final Logger activity
    ) {
        this.engagements = Objects.requireNonNull(engagements, "engagements");
        this.sociability = Objects.requireNonNull(sociability, "sociability");
        this.bodies = Objects.requireNonNull(bodies, "bodies");
        this.atFeature = Objects.requireNonNull(atFeature, "atFeature");
        this.heard = Objects.requireNonNull(heard, "heard");
        this.random = Objects.requireNonNull(random, "random");
        this.activity = Objects.requireNonNull(activity, "activity");
    }

    /** @param sink hears every start, extension and end */
    public void onEvents(final Sink sink) {
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Remembers a finished hand-over, so the two may stop and talk.
     *
     * @param giver the resident that gave
     * @param receiver the resident that received
     * @param currentTick server tick
     */
    public void handedOver(final ActorId giver, final ActorId receiver, final long currentTick) {
        this.handOvers.put(Set.of(giver, receiver), new HandOver(giver, receiver, currentTick));
    }

    /**
     * Notes that a resident has walked to a friend or a neighbour to see it ({@code VillagerLeisure}, Villagers API 3.3):
     * within {@link #HAND_OVER_WINDOW_TICKS}, while both are free and within {@link #HAND_OVER_BLOCKS}, the two stop as an
     * ordinary encounter, at a gathering place or passing, with no chance drawn, unless either's sociability is 0.0, the
     * pair met lately or the village has its limit running.
     *
     * @param visitor the resident that came, reported as {@code first}
     * @param visited the resident it came to see
     * @param currentTick server tick
     */
    public void visited(final ActorId visitor, final ActorId visited, final long currentTick) {
        this.visits.put(Set.of(visitor, visited), new HandOver(visitor, visited, currentTick));
    }

    /**
     * Ends encounters that are over, then, once a check is due, starts new ones.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param reflexing residents Core's reflexes have
     * @param busy residents a request or another Villagers owner drives, each with what drives it
     * @return encounters started
     */
    public int tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing,
        final Map<ActorId, String> busy
    ) {
        for (Running encounter : List.copyOf(this.running.values())) {
            this.endReason(encounter, currentTick, capture, alarmed, reflexing)
                .ifPresent(reason -> this.end(encounter, reason, currentTick));
        }
        this.guests.tick(currentTick);
        this.handOvers.values().removeIf(handOver -> currentTick - handOver.tick() > HAND_OVER_WINDOW_TICKS);
        this.visits.values().removeIf(visit -> currentTick - visit.tick() > HAND_OVER_WINDOW_TICKS);
        this.residentWaitUntil.values().removeIf(until -> until <= currentTick);
        this.pairWaitUntil.values().removeIf(until -> until <= currentTick);
        if (!capture.complete()) {
            return 0;
        }
        this.nearMeets(currentTick, capture, alarmed, reflexing, busy);
        if (currentTick < this.nextCheckTick) {
            return 0;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        final Map<ActorId, VillagerResidentView> free = new LinkedHashMap<>();
        capture.residents().stream()
            .filter(view -> this.notFree(view, alarmed, reflexing, busy).isEmpty())
            .filter(view -> !this.residentWaitUntil.containsKey(view.actorId()))
            .sorted(Comparator.comparing(view -> view.actorId().toString()))
            .forEach(view -> free.put(view.actorId(), view));
        int started = 0;
        for (HandOver handOver : List.copyOf(this.handOvers.values())) {
            final VillagerResidentView giver = free.get(handOver.giver());
            final VillagerResidentView receiver = free.get(handOver.receiver());
            // Two of whom either dislikes the other never meet, after a hand-over or a visit too (API 3.8; villagers-review,
            // 2026-11-15).
            if (giver != null && receiver != null && near(giver, receiver, HAND_OVER_BLOCKS, MEET_RISE)
                && !this.standings.averse(giver.resident().identityId(), receiver.resident().identityId())
                && this.start(giver, receiver, VillagerEncounterCause.HAND_OVER, this.heard.test(middle(giver, receiver)), false, currentTick)) {
                this.handOvers.remove(Set.of(handOver.giver(), handOver.receiver()));
                free.remove(handOver.giver());
                free.remove(handOver.receiver());
                started++;
            }
        }
        for (HandOver visit : List.copyOf(this.visits.values())) {
            final VillagerResidentView visitor = free.get(visit.giver());
            final VillagerResidentView visited = free.get(visit.receiver());
            final Set<ActorId> pair = Set.of(visit.giver(), visit.receiver());
            if (visitor != null && visited != null && near(visitor, visited, HAND_OVER_BLOCKS, MEET_RISE)
                && !this.standings.averse(visitor.resident().identityId(), visited.resident().identityId())
                && !this.pairWaitUntil.containsKey(pair) && !this.atLimit(visitor.villageKey()) && this.sociable(visitor, visited) > 0.0D
                && this.started(visitor, visited, this.cause(visitor.villageKey(), middle(visitor, visited)), false, currentTick).succeeded()) {
                this.visits.remove(pair);
                free.remove(visit.giver());
                free.remove(visit.receiver());
                started++;
            }
        }
        final List<VillagerResidentView> candidates = new ArrayList<>(free.values());
        for (int i = 0; i < candidates.size(); i++) {
            final VillagerResidentView first = candidates.get(i);
            if (!free.containsKey(first.actorId())) {
                continue;
            }
            // Friends and the liked first; two of whom either dislikes the other never meet (API 3.8).
            final List<VillagerResidentView> others = candidates.subList(i + 1, candidates.size()).stream()
                .filter(other -> !this.standings.averse(first.resident().identityId(), other.resident().identityId()))
                .sorted(java.util.Comparator.comparing((VillagerResidentView other) ->
                    !this.standings.fond(first.resident().identityId(), other.resident().identityId())))
                .toList();
            for (VillagerResidentView second : others) {
                if (!free.containsKey(second.actorId()) || !near(first, second, HEARD_MEET_BLOCKS, MEET_RISE)) {
                    continue;
                }
                final Location middle = middle(first, second);
                final boolean heardThere = this.heard.test(middle);
                if (!heardThere && !near(first, second, MEET_BLOCKS, MEET_RISE)) {
                    continue;
                }
                if (this.start(first, second, this.cause(first.villageKey(), middle), heardThere, false, currentTick)) {
                    free.remove(first.actorId());
                    free.remove(second.actorId());
                    started++;
                    break;
                }
            }
        }
        return started;
    }

    /**
     * Starts an encounter at once between two residents an operator named, for a live proof.
     *
     * @param first the resident that leads, reported as {@code first}
     * @param second the other resident
     * @param currentTick server tick
     * @param alarmed villages whose alarm is up
     * @param reflexing residents Core's reflexes have
     * @param busy residents a request or another Villagers owner drives, each with what drives it
     * @return the encounter; {@code INVALID same_resident}, {@code CONFLICT not_free} naming who is not and why,
     *     {@code CONFLICT too_far_apart} (another village, or beyond {@link #OPERATOR_MEET_BLOCKS} across or
     *     {@link #OPERATOR_MEET_RISE} up or down), or
     *     {@code UNAVAILABLE body_unknown} or {@code hold_refused}
     */
    public ApiResult<VillagerEncounter> meet(
        final VillagerResidentView first,
        final VillagerResidentView second,
        final long currentTick,
        final Set<String> alarmed,
        final Set<ActorId> reflexing,
        final Map<ActorId, String> busy
    ) {
        if (first.actorId().equals(second.actorId())) {
            return ApiResult.failure(ApiOutcome.INVALID, "same_resident", "Name two different residents.");
        }
        for (VillagerResidentView view : List.of(first, second)) {
            final Optional<String> why = this.notFree(view, alarmed, reflexing, busy);
            if (why.isPresent()) {
                return ApiResult.failure(ApiOutcome.CONFLICT, "not_free", view.resident().identityName() + " is not free: " + why.orElseThrow() + ".");
            }
        }
        if (!near(first, second, OPERATOR_MEET_BLOCKS, OPERATOR_MEET_RISE)) {
            return ApiResult.failure(ApiOutcome.CONFLICT, "too_far_apart", first.resident().identityName() + " and "
                + second.resident().identityName() + " are not within " + (int) OPERATOR_MEET_BLOCKS + " blocks across and "
                + (int) OPERATOR_MEET_RISE + " up or down in one village.");
        }
        final Location middle = middle(first, second);
        return this.started(first, second, this.cause(first.villageKey(), middle), true, currentTick);
    }

    /**
     * Starts an encounter between the two free residents nearest an operator, now or on a later pass.
     *
     * <p>A pair qualifies when both are free, each within {@link #NEAR_OPERATOR_BLOCKS} of the operator
     * in its world, and within {@link #OPERATOR_MEET_BLOCKS} across and {@link #OPERATOR_MEET_RISE} up
     * or down of each other in one village; the pair nearest the operator in sum is chosen, the nearer
     * one {@code first}. Without one, the search waits for later passes until {@code waitTicks} have
     * passed (clamped to {@link #MAX_NEAR_WAIT_TICKS}), or ends at once when {@code waitTicks} is 0.
     * {@code reply} hears exactly one line: the encounter started, no pair in time, the operator gone,
     * or Villagers stopping.</p>
     *
     * @param operator where the operator stands now, empty once it has gone
     * @param waitTicks how long to keep looking, in server ticks
     * @param reply the operator's answer
     * @param currentTick server tick
     * @param capture the latest capture
     * @param alarmed villages whose alarm is up
     * @param reflexing residents Core's reflexes have
     * @param busy residents a request or another Villagers owner drives, each with what drives it
     */
    public void meetNear(
        final Supplier<Optional<Location>> operator,
        final long waitTicks,
        final Consumer<String> reply,
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing,
        final Map<ActorId, String> busy
    ) {
        final long wait = Math.max(0L, Math.min(waitTicks, MAX_NEAR_WAIT_TICKS));
        this.nearMeets.add(new NearMeet(operator, currentTick + wait, wait, reply));
        if (capture.complete()) {
            this.nearMeets(currentTick, capture, alarmed, reflexing, busy);
        } else if (wait == 0L) {
            this.nearMeets.removeLast();
            reply.accept("No encounter: Villagers has no complete view of the residents yet.");
        }
    }

    /**
     * Moves an encounter's end later, clamped to {@link VillagerEncounterService#MAX_ENCOUNTER_TICKS}
     * from its start.
     *
     * @param encounterId an encounter under way
     * @param ticks how much later, at least 1
     * @param currentTick server tick
     * @return the encounter with its new end, or empty when it is not under way
     */
    public Optional<VillagerEncounter> extend(final VillagerEncounterId encounterId, final int ticks, final long currentTick) {
        final Running current = this.running.get(encounterId);
        if (current == null) {
            return Optional.empty();
        }
        final VillagerEncounter before = current.encounter();
        if (!this.ours(current)) {
            // A greeting or another plugin's hold has one of them; the next pass ends the encounter.
            return Optional.of(before);
        }
        final long end = Math.min(before.endsTick() + ticks, before.startedTick() + VillagerEncounterService.MAX_ENCOUNTER_TICKS);
        if (end == before.endsTick() || end <= currentTick) {
            return Optional.of(before);
        }
        final VillagerEncounter after = before.endingAt(end);
        this.running.put(encounterId, new Running(after, current.firstHold(), current.secondHold(), current.firstFocus(), current.secondFocus()));
        this.guestDeadline(encounterId, this.guests.heldUntil(after), currentTick);
        this.sink.encounter(VillagerEncounterEventKind.EXTENDED, after, Optional.empty());
        return Optional.of(after);
    }

    /** Retimes the two original holds together on the server thread after checking their identities. */
    VillagerEncounter guestDeadline(final VillagerEncounterId id, final long end, final long now) {
        final Running current = this.running.get(id);
        if (current == null || !this.ours(current)) {
            return null;
        }
        if (end <= now) {
            this.end(current, VillagerEncounterService.END_EXPIRED, now);
            return null;
        }
        final VillagerEncounter original = current.encounter();
        if (this.engagements.activeFor(original.first().actorId()).orElseThrow().expiresTick() != end) {
            this.hold(original.first().actorId(), current.firstFocus(), end, now).orElseThrow();
        }
        if (this.engagements.activeFor(original.second().actorId()).orElseThrow().expiresTick() != end) {
            this.hold(original.second().actorId(), current.secondFocus(), end, now).orElseThrow();
        }
        return original;
    }

    /**
     * Starts an encounter between a seller and the buyer who came to it ({@link VillagerEncounterCause#TRADE},
     * API 2.13), for {@code VillagerNeighbourTrades}, which has already found both free and standing
     * together: only a hold on either, a missing body, or one already in an encounter keeps it from
     * starting; waits, the village limit, sociability and chance do not apply.
     *
     * @param seller the resident that sells, reported as {@code first}
     * @param buyer the resident that buys
     * @param currentTick server tick
     * @return the encounter; {@code CONFLICT not_free}, or {@code UNAVAILABLE body_unknown} or {@code hold_refused}
     */
    public ApiResult<VillagerEncounter> startTrade(final VillagerResidentView seller, final VillagerResidentView buyer, final long currentTick) {
        for (VillagerResidentView view : List.of(seller, buyer)) {
            if (this.engagements.activeFor(view.actorId()).isPresent()) {
                return ApiResult.failure(ApiOutcome.CONFLICT, "not_free", view.resident().identityName() + " is held.");
            }
        }
        return this.started(seller, buyer, VillagerEncounterCause.TRADE, false, currentTick);
    }

    /**
     * Records where a trade encounter's deal stands and publishes it ({@link VillagerEncounterEventKind#DEAL}).
     * While the encounter is under way its record carries the deal from then on; once it has ended,
     * the deal is published on {@code last}, the encounter as its owner last saw it.
     *
     * @param last the encounter as last returned to the deal's owner
     * @param deal the deal as it now stands
     * @return the encounter carrying the deal
     */
    public VillagerEncounter deal(final VillagerEncounter last, final ai.epic.villagers.api.VillagerDeal deal) {
        final Running current = this.running.get(last.encounterId());
        final VillagerEncounter carrying = (current == null ? last : current.encounter()).withDeal(deal);
        if (current != null) {
            this.running.put(last.encounterId(), new Running(carrying, current.firstHold(), current.secondHold(),
                current.firstFocus(), current.secondFocus()));
        }
        this.sink.encounter(VillagerEncounterEventKind.DEAL, carrying, Optional.empty());
        return carrying;
    }

    /**
     * @param actorId a resident
     * @return true while it stands in an encounter under this owner's own hold
     */
    public boolean holds(final ActorId actorId) {
        return this.running.values().stream().anyMatch(encounter -> encounter.encounter().involves(actorId) && this.ours(encounter));
    }

    /** @return encounters under way, oldest first */
    public List<VillagerEncounter> current() {
        return this.running.values().stream().map(Running::encounter).toList();
    }

    /**
     * @param encounterId an encounter
     * @return it while under way
     */
    public Optional<VillagerEncounter> get(final VillagerEncounterId encounterId) {
        return Optional.ofNullable(this.running.get(encounterId)).map(Running::encounter);
    }

    /** @return residents in an encounter */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> actors = new HashSet<>();
        this.running.values().forEach(encounter -> {
            actors.add(encounter.encounter().first().actorId());
            actors.add(encounter.encounter().second().actorId());
        });
        return Set.copyOf(actors);
    }

    /**
     * Ends every encounter, releasing its holds, and forgets the waits.
     *
     * @param currentTick server tick
     */
    public void stop(final long currentTick) {
        List.copyOf(this.nearMeets).forEach(near -> near.reply().accept("No encounter: Villagers stopped."));
        this.nearMeets.clear();
        List.copyOf(this.running.values()).forEach(encounter -> this.end(encounter, VillagerEncounterService.END_STOPPED, currentTick));
        this.residentWaitUntil.clear();
        this.pairWaitUntil.clear();
        this.handOvers.clear();
        this.visits.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /** Starts a pair the policy chose, when the pair wait, the village limit and the chance allow. */
    private boolean start(
        final VillagerResidentView first,
        final VillagerResidentView second,
        final VillagerEncounterCause cause,
        final boolean heardThere,
        final boolean byOperator,
        final long currentTick
    ) {
        final Set<ActorId> pair = Set.of(first.actorId(), second.actorId());
        if (this.pairWaitUntil.containsKey(pair) || this.atLimit(first.villageKey())) {
            return false;
        }
        final double sociable = this.sociable(first, second);
        final double chance = CHANCE * sociable * (cause == VillagerEncounterCause.HAND_OVER ? 2.0D : 1.0D)
            * (heardThere ? HEARD_CHANCE_FACTOR : 1.0D);
        if (sociable <= 0.0D || this.random.getAsDouble() >= chance) {
            return false;
        }
        return this.started(first, second, cause, byOperator, currentTick).succeeded();
    }

    /** Holds both residents and records the encounter, with no policy check left. */
    private ApiResult<VillagerEncounter> started(
        final VillagerResidentView first,
        final VillagerResidentView second,
        final VillagerEncounterCause cause,
        final boolean byOperator,
        final long currentTick
    ) {
        final Set<ActorId> pair = Set.of(first.actorId(), second.actorId());
        final Optional<UUID> firstBody = this.bodies.apply(first);
        final Optional<UUID> secondBody = this.bodies.apply(second);
        if (firstBody.isEmpty() || secondBody.isEmpty()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "body_unknown", "A body is not bound.");
        }
        final long end = currentTick + MIN_TICKS + Math.round(SPAN_TICKS * Math.min(1.0D, this.sociable(first, second)));
        final Optional<VillagerEngagementStatus> firstHold = this.hold(first.actorId(), secondBody.orElseThrow(), end, currentTick);
        if (firstHold.isEmpty()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "hold_refused", "The hold was refused.");
        }
        final Optional<VillagerEngagementStatus> secondHold = this.hold(second.actorId(), firstBody.orElseThrow(), end, currentTick);
        if (secondHold.isEmpty()) {
            this.engagements.end(firstHold.orElseThrow().engagementId(), VillagerEngagementState.RELEASED);
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "hold_refused", "The hold was refused.");
        }
        final VillagerEncounter encounter = new VillagerEncounter(VillagerEncounterId.random(), first.villageKey(),
            new VillagerEncounterParty(first.actorId(), first.resident().identityId()),
            new VillagerEncounterParty(second.actorId(), second.resident().identityId()), cause, currentTick, end);
        this.running.put(encounter.encounterId(), new Running(encounter, firstHold.orElseThrow().engagementId(),
            secondHold.orElseThrow().engagementId(), secondBody.orElseThrow(), firstBody.orElseThrow()));
        this.pairWaitUntil.put(pair, currentTick + PAIR_WAIT_TICKS);
        this.activity.info("Encounter " + encounter.encounterId() + ": " + first.resident().identityName() + " and "
            + second.resident().identityName() + " stop to talk (" + cause.name().toLowerCase(java.util.Locale.ROOT)
            + ", " + (end - currentTick) + " ticks" + (byOperator ? ", by an operator" : "") + ").");
        this.sink.encounter(VillagerEncounterEventKind.STARTED, encounter, Optional.empty());
        return ApiResult.success(encounter);
    }

    /** What keeps a resident from an encounter, or empty when it is free (waits aside). */
    private Optional<String> notFree(
        final VillagerResidentView view, final Set<String> alarmed, final Set<ActorId> reflexing, final Map<ActorId, String> busy
    ) {
        if (view.phase() != VillagerDailyPhase.ACTIVE) {
            return Optional.of("its day is at " + view.phase().name().toLowerCase(java.util.Locale.ROOT).replace('_', ' '));
        }
        if (view.position() == null) {
            return Optional.of("its body is not in the world");
        }
        if (view.onDuty()) {
            return Optional.of("on duty");
        }
        if (alarmed.contains(view.villageKey())) {
            return Optional.of("its village's alarm is up");
        }
        if (reflexing.contains(view.actorId())) {
            return Optional.of("in a reflex (fleeing, fighting or escaping harm)");
        }
        if (busy.containsKey(view.actorId())) {
            return Optional.of("busy with " + busy.get(view.actorId()));
        }
        return this.engagements.activeFor(view.actorId())
            .map(hold -> "held by " + hold.holder().value() + " (" + hold.reasonCode() + ")");
    }

    /** Answers the operators whose pair is found, whose operator went, or whose time ran out. */
    private void nearMeets(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing,
        final Map<ActorId, String> busy
    ) {
        for (NearMeet near : List.copyOf(this.nearMeets)) {
            final Optional<Location> at = near.operator().get();
            if (at.isEmpty()) {
                this.nearMeets.remove(near);
                near.reply().accept("No encounter: you left.");
                continue;
            }
            final Optional<ApiResult<VillagerEncounter>> met = this.nearestPair(at.orElseThrow(), capture, alarmed, reflexing, busy)
                .map(pair -> this.started(pair.getFirst(), pair.getLast(), this.cause(pair.getFirst().villageKey(),
                    middle(pair.getFirst(), pair.getLast())), true, currentTick))
                .filter(ApiResult::succeeded);
            if (met.isPresent()) {
                this.nearMeets.remove(near);
                near.reply().accept(described(met.orElseThrow().value().orElseThrow(), capture));
            } else if (currentTick >= near.untilTick()) {
                this.nearMeets.remove(near);
                near.reply().accept("No encounter: no two free residents within " + (int) OPERATOR_MEET_BLOCKS
                    + " blocks of each other and " + (int) NEAR_OPERATOR_BLOCKS + " of you"
                    + (near.waitTicks() > 0L ? " within " + near.waitTicks() / 20L + " seconds." : "."));
            }
        }
    }

    /** The two free residents near {@code at} who may meet, the nearer first, nearest in sum. */
    private Optional<List<VillagerResidentView>> nearestPair(
        final Location at,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing,
        final Map<ActorId, String> busy
    ) {
        final List<VillagerResidentView> near = capture.residents().stream()
            .filter(view -> view.position() != null && Objects.equals(view.position().getWorld(), at.getWorld())
                && view.position().distanceSquared(at) <= NEAR_OPERATOR_BLOCKS * NEAR_OPERATOR_BLOCKS)
            .filter(view -> this.notFree(view, alarmed, reflexing, busy).isEmpty())
            .sorted(Comparator.comparingDouble(view -> view.position().distanceSquared(at)))
            .toList();
        List<VillagerResidentView> best = null;
        double bestDistance = Double.MAX_VALUE;
        for (int i = 0; i < near.size(); i++) {
            for (int j = i + 1; j < near.size(); j++) {
                final double distance = near.get(i).position().distance(at) + near.get(j).position().distance(at);
                if (distance < bestDistance && near(near.get(i), near.get(j), OPERATOR_MEET_BLOCKS, OPERATOR_MEET_RISE)) {
                    best = List.of(near.get(i), near.get(j));
                    bestDistance = distance;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /** The operator's line for an encounter that started. */
    static String described(final VillagerEncounter encounter, final VillagerResidentCapture capture) {
        final java.util.function.Function<ActorId, String> name = actorId -> capture.byActor(actorId)
            .map(view -> view.resident().identityName()).orElse(actorId.toString());
        return "Encounter " + encounter.encounterId() + " started: " + name.apply(encounter.first().actorId()) + " and "
            + name.apply(encounter.second().actorId()) + " (" + encounter.cause().name().toLowerCase(java.util.Locale.ROOT)
            + ", " + (encounter.endsTick() - encounter.startedTick()) + " ticks).";
    }

    private double sociable(final VillagerResidentView first, final VillagerResidentView second) {
        return Math.min(this.sociability.applyAsDouble(first.actorId()), this.sociability.applyAsDouble(second.actorId()));
    }

    private VillagerEncounterCause cause(final String villageKey, final Location middle) {
        return this.atFeature.test(villageKey, middle) ? VillagerEncounterCause.AT_FEATURE : VillagerEncounterCause.PASSING;
    }

    private static Location middle(final VillagerResidentView first, final VillagerResidentView second) {
        return first.position().clone().add(second.position()).multiply(0.5D);
    }

    /** Holds or re-holds one resident until {@code end}, facing {@code focus}; empty when another plugin holds it. */
    private Optional<VillagerEngagementStatus> hold(final ActorId actorId, final UUID focus, final long end, final long currentTick) {
        return this.engagements.engage(new VillagerEngagementRequest(
            VillagerOwnership.PLUGIN_KEY, actorId, REASON, (int) (end - currentTick), Optional.of(focus)
        ), currentTick);
    }

    /** Whether both residents are still under this encounter's own holds. */
    private boolean ours(final Running encounter) {
        return encounter.holds().entrySet().stream().allMatch(party -> this.engagements.activeFor(party.getKey())
            .filter(hold -> hold.engagementId().equals(party.getValue()) && REASON.equals(hold.reasonCode())).isPresent());
    }

    private boolean atLimit(final String villageKey) {
        return this.running.values().stream().filter(encounter -> encounter.encounter().villageKey().equals(villageKey)).count()
            >= MAX_PER_VILLAGE;
    }

    private Optional<String> endReason(
        final Running encounter,
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing
    ) {
        for (Map.Entry<ActorId, VillagerEngagementId> party : encounter.holds().entrySet()) {
            final Optional<VillagerEngagementStatus> hold = this.engagements.activeFor(party.getKey());
            if (hold.isEmpty() || !hold.orElseThrow().engagementId().equals(party.getValue()) || !REASON.equals(hold.orElseThrow().reasonCode())) {
                final boolean expired = hold.isEmpty() && this.engagements.status(party.getValue())
                    .map(status -> status.state() == VillagerEngagementState.EXPIRED).orElse(false);
                return Optional.of(expired ? VillagerEncounterService.END_EXPIRED : VillagerEncounterService.END_ENGAGED);
            }
        }
        if (currentTick >= this.guests.heldUntil(encounter.encounter())) {
            return Optional.of(VillagerEncounterService.END_EXPIRED);
        }
        for (ActorId actorId : encounter.holds().keySet()) {
            if (reflexing.contains(actorId)) {
                return Optional.of(VillagerEncounterService.END_REFLEX);
            }
            final Optional<VillagerResidentView> view = capture.byActor(actorId);
            if (view.isEmpty()) {
                if (capture.complete()) {
                    return Optional.of(VillagerEncounterService.END_GONE);
                }
                continue;
            }
            if (alarmed.contains(view.orElseThrow().villageKey()) || view.orElseThrow().onDuty()) {
                return Optional.of(VillagerEncounterService.END_ALARM);
            }
            if (view.orElseThrow().phase() != VillagerDailyPhase.ACTIVE) {
                return Optional.of(VillagerEncounterService.END_PHASE);
            }
        }
        return Optional.empty();
    }

    private void end(final Running encounter, final String reason, final long currentTick) {
        this.running.remove(encounter.encounter().encounterId());
        this.guests.ended(encounter.encounter().encounterId());
        for (Map.Entry<ActorId, VillagerEngagementId> party : encounter.holds().entrySet()) {
            this.engagements.activeFor(party.getKey())
                .filter(hold -> hold.engagementId().equals(party.getValue()) && REASON.equals(hold.reasonCode()))
                .ifPresent(hold -> this.engagements.end(hold.engagementId(), VillagerEngagementState.RELEASED));
            this.residentWaitUntil.put(party.getKey(), currentTick + RESIDENT_WAIT_TICKS);
        }
        this.activity.info("Encounter " + encounter.encounter().encounterId() + " ended: " + reason + ".");
        this.sink.encounter(VillagerEncounterEventKind.ENDED, encounter.encounter(), Optional.of(reason));
    }

    private static boolean near(final VillagerResidentView first, final VillagerResidentView second, final double blocks, final double rise) {
        if (!first.villageKey().equals(second.villageKey()) || !first.world().equals(second.world())) {
            return false;
        }
        final Location a = first.position();
        final Location b = second.position();
        final double dx = a.getX() - b.getX();
        final double dz = a.getZ() - b.getZ();
        return dx * dx + dz * dz <= blocks * blocks && Math.abs(a.getY() - b.getY()) <= rise;
    }

    /** Hears what happens to encounters. */
    @FunctionalInterface
    public interface Sink {
        /**
         * @param kind what happened
         * @param encounter the encounter as it now stands
         * @param endReason the end code for {@link VillagerEncounterEventKind#ENDED}, else empty
         */
        void encounter(VillagerEncounterEventKind kind, VillagerEncounter encounter, Optional<String> endReason);
    }

    /** An encounter with each resident's hold and the body each faces. */
    private record Running(
        VillagerEncounter encounter,
        VillagerEngagementId firstHold,
        VillagerEngagementId secondHold,
        UUID firstFocus,
        UUID secondFocus
    ) {
        Map<ActorId, VillagerEngagementId> holds() {
            return Map.of(this.encounter.first().actorId(), this.firstHold, this.encounter.second().actorId(), this.secondHold);
        }
    }

    /** A finished hand-over: who gave, who received, when. */
    private record NearMeet(Supplier<Optional<Location>> operator, long untilTick, long waitTicks, Consumer<String> reply) {
    }

    private record HandOver(ActorId giver, ActorId receiver, long tick) {
    }
}
