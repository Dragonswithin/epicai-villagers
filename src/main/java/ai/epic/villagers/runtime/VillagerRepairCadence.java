package ai.epic.villagers.runtime;

import java.util.HashMap;
import java.util.Map;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;

/** Server-thread retry times for villages with positively identified, outstanding mob damage.
 * An actual event wakes its village immediately. There is no census or routine village inspection.
 * A still-unfunded site may be reconsidered the next game day. Incomplete reads retain their wake. */
final class VillagerRepairCadence {
    static final long DAY = 24_000;
    private final Map<String, Long> due = new java.util.LinkedHashMap<>();
    private final Map<String, String> reasons = new HashMap<>();

    void damage(String key) {
        this.due.put(key, Long.MIN_VALUE);
        this.reasons.put(key, "mob_damage");
    }

    String reason(String key, long tick) {
        Long at = this.due.get(key);
        return at != null && tick >= at ? this.reasons.get(key) : null;
    }

    void forget(String key) {
        this.due.remove(key);
        this.reasons.remove(key);
    }

    void inspected(String key, long tick, String reason, boolean complete, boolean outstanding) {
        if (!outstanding) {
            this.due.remove(key);
            this.reasons.remove(key);
        } else {
            this.due.put(key, tick + (complete ? DAY : VillagerRepairs.CHECK_PERIOD_TICKS));
            this.reasons.put(key, complete ? "outstanding_mob_damage" : "unreadable_retry");
        }
        if (Inspection.TYPE.isEnabled()) {
            var event = new Inspection();
            event.villageKey = key;
            event.serverTick = tick;
            event.reason = reason;
            event.complete = complete;
            event.commit();
        }
    }

    /** Opt-in count of real reconciliation attempts, including temporarily unreadable cells. */
    @Name("ai.epic.villagers.RepairInspection")
    @jdk.jfr.Enabled(false)
    @jdk.jfr.StackTrace(false)
    static final class Inspection extends Event {
        static final EventType TYPE = EventType.getEventType(Inspection.class);
        String villageKey;
        long serverTick;
        String reason;
        boolean complete;
    }

    void clear() {
        this.due.clear();
        this.reasons.clear();
    }
}
