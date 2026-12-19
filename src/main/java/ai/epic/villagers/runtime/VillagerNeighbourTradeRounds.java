package ai.epic.villagers.runtime;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Assigns discretionary village searches to the ordinary ten-tick callbacks of {@link VillagerNeighbourTrades}.
 * Only village keys and due ticks survive a callback. The trade owner polls every live deal first and reads
 * current residents, visitors, holds, wishes and inventory when a village actually searches.
 *
 * <p>The first complete pass retains the immediate original look. Rephasing can delay the second look by up
 * to nine host passes. Established villages then search every hundred ticks on timely callbacks. A late
 * callback serves the oldest due villages first and never replays missed searches. Stop clears the schedule.
 * All access is confined to the server thread.</p>
 */
final class VillagerNeighbourTradeRounds {
    private static final int HOST_TICKS = 10;
    private static final long PERIOD = VillagerNeighbourTrades.CHECK_PERIOD_TICKS;
    private static final int SLOTS = Math.toIntExact(PERIOD / HOST_TICKS);
    private final Map<String,Long> dueByVillage = new HashMap<>();
    private long nextCensus = Long.MIN_VALUE;
    private long nextDue = Long.MIN_VALUE;

    /** On each census the supplier returns distinct current trade villages in the original sorted order. */
    List<String> due(long tick, Supplier<List<String>> currentVillages) {
        if (tick < this.nextDue && tick < this.nextCensus) return List.of();
        if (tick >= this.nextCensus) {
            boolean first = this.nextCensus == Long.MIN_VALUE;
            var villages = currentVillages.get();
            this.nextCensus = tick + PERIOD;
            this.dueByVillage.keySet().retainAll(villages);
            for (int i = 0; i < villages.size(); i++) {
                long firstDue = first ? tick + PERIOD + HOST_TICKS * ((long) i * SLOTS / villages.size()) : tick;
                this.dueByVillage.putIfAbsent(villages.get(i), firstDue);
            }
            if (first) {
                this.nextDue = this.nextCensus;
                return villages;
            }
        }
        var due = this.dueByVillage.entrySet().stream()
            .filter(home -> home.getValue() <= tick)
            .sorted(Map.Entry.<String,Long>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
            .limit(Math.ceilDiv(this.dueByVillage.size(), SLOTS)).map(Map.Entry::getKey).toList();
        for (String home : due) this.dueByVillage.put(home, tick + PERIOD);
        this.nextDue = this.dueByVillage.values().stream().min(Comparator.naturalOrder()).orElse(this.nextCensus);
        return due;
    }

    void clear() {
        this.dueByVillage.clear();
        this.nextCensus = Long.MIN_VALUE;
        this.nextDue = Long.MIN_VALUE;
    }
}
