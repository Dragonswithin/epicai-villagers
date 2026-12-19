package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.villagers.api.VillagerDailyPhase;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import jdk.jfr.Category;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Keeps storehouse wants behind ordinary village crafting after a start, park or wake. Only the first look is global.
 * While another owner holds an orderless maker, {@link VillagerCrafting} continues its ordinary home appointments.
 * A successful look belongs to the awake character in its original body and home. Departure, sleep or replacement
 * invalidates it. A later wake deadline delays release without reissuing work to homes already served.
 *
 * <p>Only the original global crafting clock may open the gate. A held maker has one minute from the first
 * global decision after the wake guard; an available newcomer or just-released maker still gets its own genuine
 * look before an expiring gate opens. No supply, job, or custody decision is made here. Server-thread memory only.</p>
 */
final class VillagerOrdersLook {
    static final long WAIT_TICKS = 1_200L;

    private record Member(String home, UUID character, ActorProviderKey body) {
        static Member of(VillagerResidentView view) {
            return new Member(view.villageKey(), view.resident().identityId(), view.snapshot().providerKey());
        }

        boolean matches(VillagerResidentView view) {
            return view != null && view.position() != null && view.phase() == VillagerDailyPhase.ACTIVE
                && home.equals(view.villageKey()) && character.equals(view.resident().identityId())
                && body.equals(view.snapshot().providerKey());
        }
    }

    private record LateLook(Member member, long tick) { }

    private final Map<ActorId, Member> seen = new HashMap<>();
    private final Set<ActorId> waiting = new HashSet<>();
    private final Map<ActorId, LateLook> lateLooks = new HashMap<>();
    private boolean taken;
    private boolean first = true;
    private long guardedThrough = Long.MIN_VALUE;
    private long since = Long.MIN_VALUE;

    /** A new real wake requires one full look on the existing global clock. */
    void await() {
        taken = false;
        first = true;
        guardedThrough = Long.MIN_VALUE;
        since = Long.MIN_VALUE;
        seen.clear();
        waiting.clear();
        lateLooks.clear();
    }

    /** An unchanged host wake guard neither resets service clocks nor restarts the one-minute wait. */
    void guardThrough(long until) {
        if (until <= guardedThrough) return;
        guardedThrough = until;
        since = Long.MIN_VALUE;
        taken = false;
    }

    boolean first() { return first; }
    boolean taken() { return taken; }

    void refresh(long tick, VillagerResidentCapture capture) {
        if (!taken) {
            seen.entrySet().removeIf(e -> !e.getValue().matches(capture.byActor(e.getKey()).orElse(null)));
            waiting.retainAll(seen.keySet());
        }
        lateLooks.entrySet().removeIf(e -> tick - e.getValue().tick() >= VillagerWorkRounds.PERIOD_TICKS
            || !e.getValue().member().matches(capture.byActor(e.getKey()).orElse(null)));
    }

    void startClock(long tick) {
        if (tick >= guardedThrough && since == Long.MIN_VALUE) since = tick;
    }

    /** Update missing or newly blocked makers at the original release edge using the current complete capture. */
    Set<ActorId> deadlineLooks(long tick, VillagerResidentCapture capture, Predicate<VillagerResidentView> maker,
                               Predicate<ActorId> heldWithoutOrder) {
        if (tick < guardedThrough) return Set.of();
        if (!expired(tick)) {
            // One known held maker already proves the gate cannot open on this edge. Its own due home
            // still runs, and membership is checked before any release or timeout.
            for (ActorId actor : waiting) {
                if (heldWithoutOrder.test(actor) && capture.byActor(actor).filter(maker).isPresent()) return Set.of();
            }
        }
        Set<ActorId> late = new HashSet<>();
        for (var view : capture.residents()) {
            if (view.phase() != VillagerDailyPhase.ACTIVE || view.position() == null) continue;
            var actor = view.actorId();
            boolean held = heldWithoutOrder.test(actor);
            if (seen.containsKey(actor) && !held && !waiting.contains(actor)) continue;
            if (!maker.test(view)) {
                waiting.remove(actor);
                seen.remove(actor);
                continue;
            }
            if (!seen.containsKey(actor)) {
                seen.put(actor, Member.of(view));
                waiting.add(actor);
            }
            if (held) waiting.add(actor);
            if (expired(tick) && waiting.contains(actor) && !held) late.add(actor);
        }
        return late;
    }

    /** The same per-maker branch that actually evaluates the original order reports whether another owner blocked it. */
    void inspected(VillagerResidentView view, boolean blocked) {
        if (taken || view.phase() != VillagerDailyPhase.ACTIVE || view.position() == null) return;
        var actor = view.actorId();
        seen.put(actor, Member.of(view));
        if (blocked) waiting.add(actor); else waiting.remove(actor);
    }

    void notMaker(ActorId actor) {
        if (!taken) {
            seen.remove(actor);
            waiting.remove(actor);
        }
    }

    boolean cooling(ActorId actor) { return lateLooks.containsKey(actor); }

    void extraServed(VillagerResidentView maker, long tick) {
        lateLooks.put(maker.actorId(), new LateLook(Member.of(maker), tick));
    }

    private boolean expired(long tick) {
        return since != Long.MIN_VALUE && tick - since >= WAIT_TICKS;
    }

    /** Called after dispatch. Storehouse runs earlier on the same pass. */
    void finish(long tick, boolean global, boolean full, int homes, int extra, boolean inspected) {
        if (taken) return;
        if (full) first = false;
        String reason = "awaiting_home";
        if (tick < guardedThrough) reason = "wake_guard";
        else if (global && !first) {
            if (waiting.isEmpty() || expired(tick)) {
                taken = true;
                reason = waiting.isEmpty() ? "ready" : "timeout";
            } else reason = "held_or_unseen";
        }
        BarrierEvent.record(tick, global, full, homes, extra, waiting.size(), inspected, reason);
        if (taken) {
            waiting.clear();
            seen.clear();
        }
    }

    /** One optional recording marker per complete callback while storehouse wants wait, including the opening callback. */
    @Name("ai.epic.villagers.CraftingOrdersBarrier")
    @Category({"EpicAI", "Villagers"})
    @Enabled(false)
    @StackTrace(false)
    static final class BarrierEvent extends Event {
        private static final EventType TYPE = EventType.getEventType(BarrierEvent.class);
        long serverTick;
        boolean globalLook;
        boolean genuineFullLook;
        int inspectedHomeCount;
        int extraMakerCount;
        int outstandingMakers;
        boolean inspected;
        String reason;

        static void record(long tick, boolean global, boolean full, int homes, int extra, int outstanding,
                           boolean inspected, String reason) {
            if (!TYPE.isEnabled()) return;
            var event = new BarrierEvent();
            event.serverTick = tick;
            event.globalLook = global;
            event.genuineFullLook = full;
            event.inspectedHomeCount = homes;
            event.extraMakerCount = extra;
            event.outstandingMakers = outstanding;
            event.inspected = inspected;
            event.reason = reason;
            event.commit();
        }
    }
}
