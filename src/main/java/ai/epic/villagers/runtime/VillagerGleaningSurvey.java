package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.perception.EntitySightSnapshot;
import ai.epic.core.api.perception.ObservationLimitation;
import ai.epic.core.api.perception.PerceptionService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import jdk.jfr.Category;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Takes at most two prospective loose-item observations on separate Paper ticks before
 * {@link VillagerGleaning} next arbitrates work. The original cursor and all claims stay with
 * that owner. Only a complete sight containing no item can discharge the same body's routine
 * search. A positive, changed, late or missing observation leaves the normal fresh search due.
 * All callbacks and their cancellation run on the server thread. Nothing is persisted.
 */
final class VillagerGleaningSurvey {
    private final VillagerSurveySchedule.Later later;
    private final LongSupplier clock;
    private final Predicate<VillagerResidentView> available;
    private final PerceptionService perception;
    private final List<Runnable> callbacks = new ArrayList<>(2);
    private final Map<ActorId, Slot> slots = new HashMap<>();
    private long due = Long.MIN_VALUE;

    /** One transient observation for the original resident, provider body and world. */
    private static final class Slot {
        final VillagerResidentView expected;
        String result = "not_observed";
        Slot(VillagerResidentView expected) { this.expected = expected; }
    }

    VillagerGleaningSurvey(VillagerSurveySchedule.Later later, LongSupplier clock,
                           Predicate<VillagerResidentView> available, PerceptionService perception) {
        this.later = later;
        this.clock = clock;
        this.available = available;
        this.perception = perception;
    }

    void prepare(long hostTick, long nextDue, List<VillagerResidentView> candidates, int nextCursor) {
        clear();
        due = nextDue;
        int count = Math.min(VillagerGleaning.SCENES_PER_PASS, candidates.size());
        for (int i = 0; i < count; i++) {
            var view = candidates.get(Math.floorMod(nextCursor + i, candidates.size()));
            var slot = new Slot(view);
            slots.put(view.actorId(), slot);
            long tick = nextDue - VillagerGleaning.SCENES_PER_PASS + i;
            callbacks.add(later.schedule(tick - hostTick, () -> observe(slot, tick, nextDue)));
        }
    }

    private void observe(Slot slot, long tick, long deadline) {
        var view = slot.expected;
        if (due != deadline || clock.getAsLong() != tick || slots.get(view.actorId()) != slot) return;
        if (!current(view)) return;
        var event = GleaningSurveyEvent.beginRead();
        try {
            var sight = perception.visibleEntities(view.actorId()).value();
            slot.result = sight.map(found -> result(view.actorId(), tick, deadline, found)).orElse("unavailable");
        } catch (RuntimeException unavailable) {
            // The ordinary due pass retries this read. An observation never owns a pickup.
            slot.result = "unavailable";
        } finally {
            GleaningSurveyEvent.record(event, "observed", slot.result, view, tick, deadline);
        }
    }

    private boolean current(VillagerResidentView view) {
        try {
            return available.test(view);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static String result(ActorId actor, long tick, long deadline, EntitySightSnapshot sight) {
        if (!sight.actorId().equals(actor) || sight.capturedTick() != tick || sight.staleAfterTick() < deadline
            || !sight.coverage().completeWithinBounds()
            || sight.coverage().horizontalRadiusBlocks() < VillagerGleaning.REACH_BLOCKS
            || sight.coverage().verticalRadiusBlocks() < VillagerGleaning.REACH_BLOCKS
            || sight.limitations().stream().anyMatch(limit -> limit != ObservationLimitation.NONE)) return "incomplete";
        return sight.entities().stream().anyMatch(f -> VillagerGleaning.ITEM_TYPE.equals(f.entityTypeKey())) ? "item" : "clear";
    }

    boolean clearAt(VillagerResidentView view, long tick) {
        Slot slot = slots.remove(view.actorId());
        String result = "unprepared";
        if (slot != null && tick == due) {
            var old = slot.expected;
            result = slot.result;
            if (result.equals("clear") && (!old.resident().identityId().equals(view.resident().identityId())
                    || !old.snapshot().providerKey().equals(view.snapshot().providerKey())
                    || old.world() != view.world() || !old.villageKey().equals(view.villageKey())
                    || !old.position().equals(view.position()) || !current(view))) result = "changed";
        }
        boolean clear = result.equals("clear");
        GleaningSurveyEvent.record(GleaningSurveyEvent.enabledEvent(), clear ? "used_clear" : "fallback", result, view, tick, tick);
        return clear;
    }

    void invalidate(ActorId actor) { slots.remove(actor); }

    void clear() {
        slots.clear();
        due = Long.MIN_VALUE;
        callbacks.forEach(Runnable::run);
        callbacks.clear();
    }

    /** Opt-in timing of an actual sight call, or an instantaneous host adoption/fallback marker. */
    @Name("ai.epic.villagers.GleaningSurvey")
    @Category({"EpicAI", "Villagers"})
    @Enabled(false)
    @StackTrace(false)
    static final class GleaningSurveyEvent extends Event {
        private static final EventType TYPE = EventType.getEventType(GleaningSurveyEvent.class);
        String stage;
        String result;
        String actor;
        long serverTick;
        long dueTick;

        static GleaningSurveyEvent enabledEvent() { return TYPE.isEnabled() ? new GleaningSurveyEvent() : null; }
        static GleaningSurveyEvent beginRead() {
            var event = enabledEvent();
            if (event != null) event.begin();
            return event;
        }
        static void record(GleaningSurveyEvent event, String stage, String result, VillagerResidentView view,
                           long tick, long due) {
            if (event == null) return;
            event.stage = stage;
            event.result = result;
            event.actor = view.actorId().toString();
            event.serverTick = tick;
            event.dueTick = due;
            event.commit();
        }
    }
}
