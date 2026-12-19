package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerEngagementId;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Owns the bounded conversation and manual trade holds the runtime host honours. A player's
 * open trade reserves the resident independently of a conversation with the same player.
 * Closing either releases its own id. Both share route preemption and player-facing behavior.
 *
 * <p>One active hold per resident, keyed by actor; the same holder renews its hold in place,
 * a different holder is refused, except that any plugin's hold replaces a hold Villagers itself
 * holds (a greeting, {@link VillagerPlayerGreetings}, or an encounter, {@link VillagerResidentEncounters}),
 * which ends {@code RELEASED}. Holds expire by server tick in {@link #expire} and ended holds
 * are kept for {@link #ENDED_HISTORY} lookups before aging out. Pure state with no Core or
 * Bukkit calls; the host reads {@link #activeActorIds()} to withhold routes and preempt active
 * itineraries, patrols, and farm sessions, and {@link #activeEngagements()} to turn held
 * residents toward their focus entity; the public engagement service applies thread and
 * residency checks before calling in. A new hold starts pending {@link #STOPPING}; the engagement
 * service then records at once what will keep the resident ({@link #pending}), and each host pass
 * reports through {@link #settle} what every held resident is still finishing (Villagers API 2.7).
 * A renewal keeps the hold's current pending code. A hold given an end notice ({@link #leave}, Villagers API 3.13) keeps it
 * through renewals, ends {@code RELEASED} at its end tick in {@link #expire}, and its resident takes no new hold for
 * {@link #AFTER_LEAVING_TICKS} ({@link #leftLately}). Server-thread only.</p>
 */
public final class VillagerEngagementRegistry {
    static final int ENDED_HISTORY = 128;
    /** Pending code of a hold the host has not yet run a pass on (at most ten ticks). */
    public static final String STOPPING = "stopping";

    /** How long a resident that left a talk is held by no new talk, in ticks: a minute. */
    public static final long AFTER_LEAVING_TICKS = 1_200L;
    /**
     * The default grace a talk given notice still stands, so its consumer can have the resident say why: twelve seconds
     * (Minds, as director, 2026-11-15: of 784 replies on the test server the model answered in 2.7 s at p90, 5.7 s at p99 and
     * 10.6 s at most, so five seconds dropped about one goodbye in ten).
     */
    public static final long DEFAULT_GRACE_TICKS = 240L;
    /** The default longest talk, from its start whatever its renewals: ten minutes. */
    public static final long DEFAULT_TALK_TICKS = 12_000L;
    /** The bound reached: the notice's reason, given its grace before it. */
    public static final String TALK_TIME_UP = "talk_time_up";

    private final long talkTicks;
    private final long graceTicks;
    private final Map<ActorId, VillagerEngagementStatus> active = new HashMap<>();
    private final Map<ActorId, VillagerEngagementStatus> trades = new HashMap<>();
    /** Residents that left a talk, the reason, and until when no new hold is taken on them. */
    private final Map<ActorId, Left> leftUntil = new HashMap<>();

    private record Left(String reasonCode, long untilTick) {
    }

    /** A registry with the default longest talk and grace. */
    public VillagerEngagementRegistry() {
        this(DEFAULT_TALK_TICKS, DEFAULT_GRACE_TICKS);
    }

    /**
     * @param talkTicks the longest a consumer's talk lasts from its start, whatever its renewals
     *     ({@code conversations.max-minutes}); Villagers' own holds are not bound by it
     * @param graceTicks how long a talk given notice still stands ({@code conversations.leaving-grace-ticks})
     */
    public VillagerEngagementRegistry(final long talkTicks, final long graceTicks) {
        if (graceTicks < 1L || talkTicks < graceTicks + 1L || talkTicks > ai.epic.villagers.api.VillagerEngagementService.MAX_ENGAGEMENT_TICKS) {
            throw new IllegalArgumentException("A talk must last more than its grace and at most "
                + ai.epic.villagers.api.VillagerEngagementService.MAX_ENGAGEMENT_TICKS + " ticks.");
        }
        this.talkTicks = talkTicks;
        this.graceTicks = graceTicks;
    }

    /** @return how long a talk given notice still stands, in ticks */
    public long graceTicks() {
        return this.graceTicks;
    }

    /** @return the longest a consumer's talk lasts from its start, in ticks */
    public long talkTicks() {
        return this.talkTicks;
    }
    private final Map<VillagerEngagementId, ActorId> actorsById = new HashMap<>();
    private final LinkedHashMap<VillagerEngagementId, VillagerEngagementStatus> ended =
        new LinkedHashMap<>(16, 0.75F, false) {
            @Override
            protected boolean removeEldestEntry(
                final Map.Entry<VillagerEngagementId, VillagerEngagementStatus> eldest
            ) {
                return this.size() > ENDED_HISTORY;
            }
        };

    /** Reserves an admitted manual picker through the native result. Only the same player's chat or greeting may coexist. */
    Optional<VillagerEngagementId> beginTrade(ActorId actor, UUID player, int ticks, long now) {
        var focus = Optional.of(player);
        var talk = active.get(actor);
        if (leftLately(actor, now) || trades.containsKey(actor)
                || trades.values().stream().anyMatch(trade -> trade.focusEntityId().equals(focus))
                || (talk != null && (talk.leaving().isPresent() || !talk.focusEntityId().equals(focus)
                    || !(ai.epic.villagers.api.VillagerDispositionService.HOLDER.equals(talk.holder())
                        || (VillagerOwnership.PLUGIN_KEY.equals(talk.holder()) && VillagerPlayerGreetings.REASON.equals(talk.reasonCode())))))) {
            return Optional.empty();
        }
        var id = VillagerEngagementId.random();
        trades.put(actor, new VillagerEngagementStatus(id, actor, VillagerOwnership.PLUGIN_KEY, "player_trade", focus,
            VillagerEngagementState.ACTIVE, now, now + ticks, Optional.of(STOPPING), Optional.empty()));
        actorsById.put(id, actor);
        return Optional.of(id);
    }

    boolean tradeHeld(ActorId actor, UUID player, VillagerEngagementId id, long now) {
        var trade = trades.get(actor);
        return trade != null && trade.engagementId().equals(id) && trade.focusEntityId().equals(Optional.of(player))
            && now < trade.expiresTick();
    }

    boolean tradingWithAnother(ActorId actor, UUID player) {
        var trade = trades.get(actor);
        return trade != null && !trade.focusEntityId().equals(Optional.of(player));
    }

    /**
     * Starts a hold, or renews the holder's existing one.
     *
     * @param request hold request
     * @param currentTick server tick
     * @return the active status, or empty when another holder owns the resident
     */
    public Optional<VillagerEngagementStatus> engage(
        final VillagerEngagementRequest request,
        final long currentTick
    ) {
        var trade = trades.get(request.actorId());
        if (trade != null && !(ai.epic.villagers.api.VillagerDispositionService.HOLDER.equals(request.holder())
                && trade.focusEntityId().equals(request.focusEntityId()))) { return Optional.empty(); }
        VillagerEngagementStatus existing = this.active.get(request.actorId());
        if (existing != null && !existing.holder().equals(request.holder())) {
            if (!existing.holder().equals(VillagerOwnership.PLUGIN_KEY)) {
                return Optional.empty();
            }
            this.end(existing.engagementId(), VillagerEngagementState.RELEASED);
            existing = null;
        }
        final VillagerEngagementStatus status = new VillagerEngagementStatus(
            existing == null ? VillagerEngagementId.random() : existing.engagementId(),
            request.actorId(),
            request.holder(),
            request.reasonCode(),
            request.focusEntityId(),
            VillagerEngagementState.ACTIVE,
            existing == null ? currentTick : existing.startedTick(),
            // A renewal under an end notice still ends when the notice says, and no consumer's talk outlasts its bound.
            existing != null && existing.leaving().isPresent()
                ? Math.min(currentTick + request.maxTicks(), existing.leaving().orElseThrow().endsAtTick())
                : request.holder().equals(VillagerOwnership.PLUGIN_KEY) ? currentTick + request.maxTicks()
                : Math.min(currentTick + request.maxTicks(), (existing == null ? currentTick : existing.startedTick()) + this.talkTicks),
            existing == null ? Optional.of(STOPPING) : existing.pendingCode(),
            existing == null ? Optional.empty() : existing.leaving()
        );
        this.active.put(request.actorId(), status);
        this.actorsById.put(status.engagementId(), request.actorId());
        return Optional.of(status);
    }

    /**
     * Reports whether a hold is a renewal of an existing one for the same holder.
     *
     * @param request hold request
     * @return true when the holder already holds the resident
     */
    public boolean renews(final VillagerEngagementRequest request) {
        final VillagerEngagementStatus existing = this.active.get(request.actorId());
        return existing != null && existing.holder().equals(request.holder());
    }

    /**
     * Ends an active hold.
     *
     * @param engagementId hold identity
     * @param state terminal state to record
     * @return the terminal status, or empty when the hold is not active
     */
    public Optional<VillagerEngagementStatus> end(
        final VillagerEngagementId engagementId,
        final VillagerEngagementState state
    ) {
        final ActorId actorId = this.actorsById.remove(engagementId);
        if (actorId == null) {
            return Optional.empty();
        }
        var trade = trades.get(actorId);
        boolean endingTrade = trade != null && trade.engagementId().equals(engagementId);
        final VillagerEngagementStatus current = endingTrade ? trades.remove(actorId) : active.remove(actorId);
        if (!endingTrade && trade != null && current.leaving().isPresent()) {
            end(trade.engagementId(), VillagerEngagementState.RELEASED);
        }
        final VillagerEngagementStatus terminal = new VillagerEngagementStatus(
            current.engagementId(), current.actorId(), current.holder(), current.reasonCode(),
            current.focusEntityId(), state, current.startedTick(), current.expiresTick(), Optional.empty(), current.leaving()
        );
        current.leaving().ifPresent(notice -> this.leftUntil.put(actorId,
            new Left(notice.reasonCode(), Math.max(notice.endsAtTick(), notice.atTick()) + AFTER_LEAVING_TICKS)));
        this.ended.put(engagementId, terminal);
        return Optional.of(terminal);
    }

    /**
     * Expires every hold whose budget has elapsed.
     *
     * @param currentTick server tick
     * @return the number of holds expired
     */
    public int expire(final long currentTick) {
        int expired = 0;
        this.leftUntil.values().removeIf(left -> left.untilTick() <= currentTick);
        for (var trade : java.util.List.copyOf(trades.values())) {
            if (currentTick >= trade.expiresTick()) {
                end(trade.engagementId(), VillagerEngagementState.EXPIRED);
                expired++;
            }
        }
        for (VillagerEngagementStatus held : Map.copyOf(this.active).values()) {
            VillagerEngagementStatus status = held;
            // A consumer's talk near its bound is told so, its grace before the end ("a natural finish").
            final long bound = status.startedTick() + this.talkTicks;
            if (status.leaving().isEmpty() && !status.holder().equals(VillagerOwnership.PLUGIN_KEY) && currentTick >= bound - this.graceTicks) {
                status = this.leave(status.actorId(), new ai.epic.villagers.api.VillagerEngagementLeaving(TALK_TIME_UP, "", currentTick,
                    Math.max(currentTick, bound))).orElse(status);
            }
            if (status.leaving().filter(notice -> currentTick >= notice.endsAtTick()).isPresent()) {
                // Its grace is over: it goes, whether or not its holder spoke.
                this.end(status.engagementId(), VillagerEngagementState.RELEASED);
                continue;
            }
            if (currentTick >= status.expiresTick()) {
                this.end(status.engagementId(), VillagerEngagementState.EXPIRED);
                expired++;
            }
        }
        return expired;
    }

    /**
     * Looks up a hold, active or recently ended.
     *
     * @param engagementId hold identity
     * @return the status or empty when unknown or aged out
     */
    public Optional<VillagerEngagementStatus> status(final VillagerEngagementId engagementId) {
        final ActorId actorId = this.actorsById.get(engagementId);
        if (actorId != null) {
            var trade = trades.get(actorId);
            return trade != null && trade.engagementId().equals(engagementId) ? Optional.of(trade) : Optional.of(active.get(actorId));
        }
        return Optional.ofNullable(this.ended.get(engagementId));
    }

    /**
     * Looks up the active hold on a resident.
     *
     * @param actorId resident actor
     * @return the active status or empty
     */
    public Optional<VillagerEngagementStatus> activeFor(final ActorId actorId) {
        return Optional.ofNullable(this.active.getOrDefault(actorId, trades.get(actorId)));
    }

    /**
     * Records, after a host pass, what each held resident is still finishing.
     *
     * @param pending pending code by held resident; a held resident absent here is effective
     */
    public void settle(final Map<ActorId, String> pending) {
        trades.replaceAll((actorId, status) -> status.withPending(Optional.ofNullable(pending.get(actorId))));
        this.active.replaceAll((actorId, status) -> status.withPending(Optional.ofNullable(pending.get(actorId))));
    }

    /**
     * Records what one held resident is still finishing, as read when its hold began.
     *
     * @param actorId held resident
     * @param code why the hold is not yet effective, or empty when it is
     */
    public void pending(final ActorId actorId, final Optional<String> code) {
        this.active.computeIfPresent(actorId, (ignored, status) -> status.withPending(code));
    }

    /**
     * Gives an active hold its end notice, once: the hold stands until the notice's end tick, then ends {@code RELEASED}.
     *
     * @param actorId the held resident
     * @param notice the notice
     * @return the hold with its notice, or empty when the resident has no active hold or one already has a notice
     */
    public Optional<VillagerEngagementStatus> leave(final ActorId actorId, final ai.epic.villagers.api.VillagerEngagementLeaving notice) {
        final VillagerEngagementStatus current = this.active.get(actorId);
        if (current == null || current.leaving().isPresent()) {
            return Optional.empty();
        }
        final VillagerEngagementStatus marked = current.withLeaving(notice);
        this.active.put(actorId, marked);
        return Optional.of(marked);
    }

    /**
     * @param actorId a resident
     * @param currentTick server tick
     * @return whether it left a talk for a neighbour lately, so that no new hold is taken on it yet
     */
    public boolean leftLately(final ActorId actorId, final long currentTick) {
        return this.leftReason(actorId, currentTick).isPresent();
    }

    /**
     * @param actorId a resident
     * @param currentTick server tick
     * @return the reason its last talk ended on notice, while no new hold is taken on it, else empty
     */
    public Optional<String> leftReason(final ActorId actorId, final long currentTick) {
        return Optional.ofNullable(this.leftUntil.get(actorId)).filter(left -> currentTick < left.untilTick()).map(Left::reasonCode);
    }

    /** @return actors with an active hold */
    public Set<ActorId> activeActorIds() {
        if (trades.isEmpty()) { return Set.copyOf(active.keySet()); }
        var actors = new java.util.HashSet<>(active.keySet());
        actors.addAll(trades.keySet());
        return Set.copyOf(actors);
    }

    /** @return every active hold by resident */
    public Map<ActorId, VillagerEngagementStatus> activeEngagements() {
        if (trades.isEmpty()) { return Map.copyOf(active); }
        var facing = new HashMap<>(trades);
        facing.putAll(active);
        return Map.copyOf(facing);
    }

    /** Ends every active hold as expired and forgets history. */
    public void clear() {
        for (var trade : java.util.List.copyOf(trades.values())) { end(trade.engagementId(), VillagerEngagementState.EXPIRED); }
        for (VillagerEngagementStatus status : Map.copyOf(this.active).values()) {
            this.end(status.engagementId(), VillagerEngagementState.EXPIRED);
        }
        this.ended.clear();
        this.leftUntil.clear();
    }
}
