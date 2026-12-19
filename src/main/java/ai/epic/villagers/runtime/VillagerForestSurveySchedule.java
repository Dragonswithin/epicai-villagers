package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.ObjLongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.bukkit.World;

/**
 * Schedules one topology page and the routine replant-clearance observations requested by
 * the preceding forest pass. All reads and cancellations run on the server thread. The next
 * due pass alone consumes an observation for its exact original and live world. Four small
 * batches rotate across excess demand; every unprepared original keeps its usual host check.
 * No callback submits forest work, changes a resident, or persists a planting decision.
 */
final class VillagerForestSurveySchedule {
    private static final int BATCHES = 4;
    private static final int PER_BATCH = 4;
    private record Slot(VillagerTreeFellingIntent intent, World world, boolean originalBody) {}
    private record Observed(Slot slot, VillagerTreeReplantPolicy.Decision decision) {}

    private final VillagerSurveySchedule.Later later;
    private final LongSupplier clock;
    private final Predicate<World> current;
    private final VillagerTreeSurvey topology;
    private final Function<VillagerTreeFellingIntent,VillagerTreeReplantPolicy.Decision> scope;
    private final ObjLongConsumer<VillagerTreeFellingIntent> plantCells;
    private final Map<UUID, Slot> requested = new LinkedHashMap<>();
    private final Map<UUID, Observed> observed = new HashMap<>();
    private final Set<ActorId> preempted = new HashSet<>();
    private final List<Runnable> callbacks = new ArrayList<>();
    private long due = Long.MIN_VALUE;
    private int cursor;
    private World pageWorld;
    private final Map<String, World> hostWorlds = new HashMap<>();

    VillagerForestSurveySchedule(VillagerSurveySchedule.Later later, LongSupplier clock, Predicate<World> current,
                                 VillagerTreeSurvey topology,
                                 Function<VillagerTreeFellingIntent,VillagerTreeReplantPolicy.Decision> scope,
                                 ObjLongConsumer<VillagerTreeFellingIntent> plantCells) {
        this.later = later;
        this.clock = clock;
        this.current = current;
        this.topology = topology;
        this.scope = scope;
        this.plantCells = plantCells;
    }

    void begin(long tick, VillagerResidentCapture capture) {
        cancelCallbacks();
        hostWorlds.clear();
        if (capture.complete()) for (var resident : capture.residents())
            hostWorlds.putIfAbsent(resident.villageKey(), resident.world());
        if (tick != due || !capture.complete()) {
            observed.clear();
            topology.discardPage();
        }
        if (!topology.adoptPage((v, id) -> pageWorld != null && world(v, id) == pageWorld)) topology.tick(tick);
        pageWorld = null;
        preempted.clear();
    }

    private World world(String key, UUID id) {
        var source = hostWorlds.get(key);
        return source != null && source.getUID().equals(id) && current.test(source) ? source : null;
    }

    void request(VillagerTreeFellingIntent intent, boolean originalBody) {
        var source = world(intent.village(), intent.topology().world());
        if (source != null) requested.put(intent.task(), new Slot(intent, source, originalBody));
    }

    VillagerTreeReplantPolicy.Decision take(long tick, VillagerTreeFellingIntent intent) {
        var value = observed.remove(intent.task());
        if (tick != due || value == null || value.slot.intent != intent
            || world(intent.village(), intent.topology().world()) != value.slot.world) return null;
        return value.decision;
    }

    void schedule(long tick, VillagerResidentCapture capture) {
        observed.clear();
        if (!capture.complete()) { suspend(); return; }
        due = tick + VillagerRuntimeHost.PERIOD_TICKS;
        long deadline = due;
        if (topology.hasPage()) callbacks.add(later.schedule(5,
            () -> observeTopology(tick + 5, deadline)));

        var eligible = List.copyOf(requested.values());
        requested.clear();
        if (eligible.isEmpty()) { cursor = 0; return; }
        int first = Math.floorMod(cursor, eligible.size());
        int count = Math.min(eligible.size(), BATCHES * PER_BATCH);
        for (int band = 0; band < Math.min(BATCHES, count); band++) {
            var batch = new ArrayList<Slot>(PER_BATCH);
            for (int i = band; i < count; i += BATCHES) batch.add(eligible.get((first + i) % eligible.size()));
            long offset = 2L * (band + 1);
            callbacks.add(later.schedule(offset, () -> observeReplants(tick + offset, deadline, batch)));
        }
        cursor = (first + count) % eligible.size();
    }

    private void observeTopology(long tick, long deadline) {
        if (due == deadline && clock.getAsLong() == tick)
            topology.preparePage(tick, (v, id) -> {
                pageWorld = world(v, id);
                return pageWorld != null;
            });
    }

    private void observeReplants(long tick, long deadline, List<Slot> batch) {
        if (due != deadline || clock.getAsLong() != tick) return;
        for (var slot : batch) {
            if (preempted.contains(slot.intent.actor()) || !current.test(slot.world)) continue;
            try {
                var decision = scope.apply(slot.intent);
                if (due != deadline || preempted.contains(slot.intent.actor()) || !current.test(slot.world)) continue;
                if (decision == VillagerTreeReplantPolicy.Decision.ALLOW && slot.originalBody)
                    plantCells.accept(slot.intent, deadline);
                if (decision != null && due == deadline && !preempted.contains(slot.intent.actor()))
                    observed.put(slot.intent.task(), new Observed(slot, decision));
            } catch (RuntimeException unavailable) { /* The due pass uses its normal fresh read. */ }
        }
    }

    void preempt(ActorId actor) {
        preempted.add(actor);
        requested.values().removeIf(slot -> slot.intent.actor().equals(actor));
        observed.values().removeIf(value -> value.slot.intent.actor().equals(actor));
    }

    void suspend() {
        due = Long.MIN_VALUE;
        cancelCallbacks();
        requested.clear();
        observed.clear();
        preempted.clear();
        hostWorlds.clear();
        topology.discardPage();
        pageWorld = null;
    }

    private void cancelCallbacks() {
        callbacks.forEach(Runnable::run);
        callbacks.clear();
    }
}
