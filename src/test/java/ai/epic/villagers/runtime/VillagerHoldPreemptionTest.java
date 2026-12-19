package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerHoldPreemption}: every owner is asked to end every held resident's
 * task; the pending code is the first in order whose owner still has the resident, and a held
 * resident no owner has is left out (effective); one resident's code is read live for a new hold.
 */
final class VillagerHoldPreemptionTest {
    @Test
    void asksEveryOwnerAndNamesTheFirstTaskStillUnderWay() {
        final ActorId talker = ActorId.random();
        final ActorId carrier = ActorId.random();
        final ActorId fleeing = ActorId.random();
        final List<String> asked = new ArrayList<>();
        final Set<ActorId> chestTrip = new HashSet<>(Set.of(carrier, fleeing));
        final LinkedHashMap<String, Supplier<Set<ActorId>>> finishing = new LinkedHashMap<>();
        finishing.put(VillagerHoldPreemption.REFLEX, () -> Set.of(fleeing));
        finishing.put("finishing_chest_trip", () -> chestTrip);
        finishing.put(VillagerEngagementRegistry.STOPPING, Set::of);
        final VillagerHoldPreemption holds = new VillagerHoldPreemption(List.of(
            (actorId, tick) -> asked.add("roam " + (actorId.equals(talker) ? "talker" : "other") + " " + tick),
            (actorId, tick) -> false
        ), finishing);

        holds.preempt(Set.of(talker), 40L);
        assertEquals(List.of("roam talker 40"), asked);

        final Map<ActorId, String> pending = holds.pending(Set.of(talker, carrier, fleeing));
        assertEquals(Map.of(carrier, "finishing_chest_trip", fleeing, VillagerHoldPreemption.REFLEX), pending);

        assertTrue(holds.pendingFor(talker).isEmpty());
        assertEquals(java.util.Optional.of("finishing_chest_trip"), holds.pendingFor(carrier));
        chestTrip.add(talker);
        assertEquals(java.util.Optional.of("finishing_chest_trip"), holds.pendingFor(talker));
    }
}
