package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Exercises capture-scoped actor and village membership through the same record methods the duty owners call. */
final class VillagerResidentCaptureTest {
    private static VillagerResidentView village(final VillagerResidentView view, final String key) {
        return new VillagerResidentView(view.resident(), view.snapshot(), view.world(), view.position(),
            view.phase(), view.onDuty(), key, view.villageCenter());
    }

    @Test
    void repeatedDutyLookupsOnSixtyOneResidentsReturnTheSameSixVillagesAndBodies() {
        final var world = new VillagerWorldFixture();
        final var residents = new ArrayList<VillagerResidentView>();
        final Map<String, List<VillageBedOwnerKey>> homes = new LinkedHashMap<>();
        for (int i = 0; i < 61; i++) {
            final var resident = village(VillagerResidentViews.view(world, i, "farmer", VillagerScheduleKind.STANDARD,
                VillagerDailyPhase.ACTIVE, false), "village-" + i % 6);
            residents.add(resident);
            homes.computeIfAbsent(resident.villageKey(), ignored -> new ArrayList<>()).add(resident.resident().owner());
        }
        final var ids = residents.stream().map(VillagerResidentView::actorId).toList();
        final var capture = new VillagerResidentCapture(residents, true, 99);
        final var missing = new ActorId(new UUID(0, 0));
        final List<String> order = List.copyOf(Map.copyOf(homes).keySet());
        final Set<VillagerResidentCapture.Village> returned = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int round = 0; round < 8; round++) {
            final var groups = capture.villages();
            assertEquals(order, List.copyOf(groups.keySet()));
            groups.forEach((key, group) -> assertEquals(homes.get(key), group.homesteads()));
            returned.addAll(groups.values());
            for (int i = 0; i < ids.size(); i++) {
                assertSame(residents.get(i), capture.byActor(ids.get(i)).orElseThrow());
            }
            assertTrue(capture.byActor(missing).isEmpty());
        }
        System.out.println("residents=61 villages=6 rounds=8 actor hits=488 actor misses=8 returned village objects="
            + returned.size());
        assertEquals(6, returned.size(), "each captured village needs one published group across all eight duty readers");
    }

    @Test
    void duplicateActorFirstWorldAndMutableCenterFollowOnlyTheirOriginalCapture() {
        final var firstWorld = new VillagerWorldFixture();
        final var otherWorld = new VillagerWorldFixture(new UUID(0, 42));
        final var first = VillagerResidentViews.view(firstWorld, 2, "farmer", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var replacement = VillagerResidentViews.view(otherWorld, 80, "miner", VillagerScheduleKind.NIGHT_OWL,
            VillagerDailyPhase.SLEEPING, false);
        final var duplicate = new VillagerResidentView(replacement.resident(), first.snapshot(), otherWorld.world(),
            replacement.position(), replacement.phase(), replacement.onDuty(), first.villageKey(), replacement.villageCenter());
        final var source = new ArrayList<>(List.of(first, duplicate, first));
        final var captured = new VillagerResidentCapture(source, true, 12);
        final var equal = new VillagerResidentCapture(source, true, 12);
        source.clear();
        final var group = captured.villages().get(first.villageKey());
        assertSame(first, captured.byActor(first.actorId()).orElseThrow());
        assertTrue(captured.byActor(null).isEmpty());
        assertSame(firstWorld.world(), group.world());
        assertSame(first.villageCenter(), group.center());
        assertEquals(List.of(first.resident().owner(), replacement.resident().owner(), first.resident().owner()), group.homesteads());
        assertThrows(UnsupportedOperationException.class, () -> group.homesteads().clear());
        assertThrows(UnsupportedOperationException.class, () -> captured.residents().clear());
        assertThrows(UnsupportedOperationException.class, () -> captured.villages().clear());
        final double originalRadius = group.defendedArea().radiusBlocks();
        group.center().setX(-200);
        assertEquals(-200.0, captured.villages().get(first.villageKey()).center().getX());
        assertTrue(captured.villages().get(first.villageKey()).defendedArea().radiusBlocks() > originalRadius);
        assertEquals(equal, captured);
        assertEquals(equal.hashCode(), captured.hashCode());
        assertEquals("VillagerResidentCapture[residents=" + captured.residents() + ", complete=true, capturedTick=12]",
            captured.toString());
        assertEquals(List.of("residents", "complete", "capturedTick"), Arrays.stream(VillagerResidentCapture.class.getRecordComponents())
            .map(component -> component.getName()).toList());

        final var next = new VillagerResidentCapture(List.of(duplicate), true, 12);
        assertSame(duplicate, next.byActor(first.actorId()).orElseThrow());
        assertSame(otherWorld.world(), next.villages().get(first.villageKey()).world());
        assertSame(replacement.villageCenter(), next.villages().get(first.villageKey()).center());
        assertEquals(List.of(replacement.resident().owner()), next.villages().get(first.villageKey()).homesteads());
        assertNotEquals(captured, next);
        final var newOwner = new VillagerResidentCapture(List.of(replacement), true, 12);
        assertTrue(newOwner.byActor(first.actorId()).isEmpty());
        assertSame(replacement, newOwner.byActor(replacement.actorId()).orElseThrow());
        final var partial = new VillagerResidentCapture(List.of(duplicate), false, 12);
        assertFalse(partial.complete());
        assertSame(duplicate, partial.byActor(first.actorId()).orElseThrow());
        assertNotEquals(next, partial);
        final var empty = VillagerResidentCapture.incomplete(12);
        assertTrue(empty.residents().isEmpty());
        assertTrue(empty.villages().isEmpty());
        assertTrue(empty.byActor(first.actorId()).isEmpty());
    }
}
