package ai.epic.villagers.runtime;

import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Assigns complete home villages to the four ten-tick appointments of {@link VillagerCrafting}.
 * A start or wake still gives the storehouse its original full orders look. After that look, the
 * first ordinary appointments fall 40, 50, 60 and 70 ticks later. Each served cohort then waits
 * forty ticks. A late server pass serves only the oldest due cohort, with no replay.
 *
 * <p>Only village keys and deadlines survive a call. New homes join the lightest slot using the
 * resident roles in the current capture; existing homes keep their slot. Actual makers, stand-ins,
 * jobs, alarms, physical stock and transfers are decided by the owner on the serving pass.
 * Server-thread only. Stop clears the appointments, and a new full look reanchors all deadlines.</p>
 */
final class VillagerCraftCohorts {
    private static final int SLOTS = 4;
    private static final long STEP = VillagerWorkRounds.PERIOD_TICKS / SLOTS;
    private final Map<String, Integer> slots = new HashMap<>();
    private final long[] next = new long[SLOTS];
    private long nextPass;

    Set<String> full(VillagerResidentCapture capture, long tick) {
        assign(capture);
        for (int slot = 0; slot < SLOTS; slot++) {
            next[slot] = tick + VillagerWorkRounds.PERIOD_TICKS + slot * STEP;
        }
        nextPass = tick + STEP;
        return capture.villages().keySet();
    }

    Set<String> due(VillagerResidentCapture capture, long tick) {
        if (tick < nextPass) return Set.of();
        assign(capture);
        int oldest = -1;
        for (int slot : slots.values()) {
            if (next[slot] <= tick && (oldest < 0 || next[slot] < next[oldest]
                || next[slot] == next[oldest] && slot < oldest)) oldest = slot;
        }
        if (oldest < 0) return Set.of();
        nextPass = tick + STEP;
        next[oldest] = tick + VillagerWorkRounds.PERIOD_TICKS;
        Set<String> homes = new HashSet<>();
        for (var entry : slots.entrySet()) {
            if (entry.getValue() == oldest) homes.add(entry.getKey());
        }
        return homes;
    }

    private void assign(VillagerResidentCapture capture) {
        Set<String> homes = capture.villages().keySet();
        if (slots.keySet().equals(homes)) return;
        slots.keySet().retainAll(homes);
        if (slots.size() == homes.size()) return;
        // Stand-ins still get a turn in their home's slot even where no one has a maker's role.
        Map<String, Integer> weights = new HashMap<>();
        for (var view : capture.residents()) {
            if (VillagerCraftingRules.CRAFTER_ROLES.contains(view.professionId())
                || VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId())) {
                weights.merge(view.villageKey(), 1, Integer::sum);
            }
        }
        int[] load = new int[SLOTS];
        slots.forEach((home, slot) -> load[slot] += weights.getOrDefault(home, 1));
        var newcomers = homes.stream().filter(home -> !slots.containsKey(home)).sorted(
            Comparator.<String>comparingInt(home -> weights.getOrDefault(home, 1)).reversed()
                .thenComparing(Comparator.naturalOrder())).toList();
        for (String home : newcomers) {
            int lightest = 0;
            for (int slot = 1; slot < SLOTS; slot++) {
                if (load[slot] < load[lightest]) lightest = slot;
            }
            slots.put(home, lightest);
            load[lightest] += weights.getOrDefault(home, 1);
        }
    }

    void clear() {
        slots.clear();
        Arrays.fill(next, 0L);
        nextPass = 0L;
    }
}
