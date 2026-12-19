package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.FakePerception;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerThreatWatch}: on-duty guards' entity sights yield the hostile mobs guards
 * are sent at and the players the village holds hostile, inside the defended area only, nearest
 * the center first; looks are paced and threats forgotten after the memory span; every awake
 * resident looks out too, and whoever sees a threat first, guard or villager, makes a sighting;
 * and a reported threat is remembered for the longer report span.
 */
final class VillagerThreatWatchTest {
    @Test
    void endermanSightNeedsActualFocusOnThisVillageAndCalmReleasesSightOnlyMemory() {
        var core = new VillagerCoreApiFixture();
        var world = new VillagerWorldFixture();
        var baker = VillagerResidentViews.view(world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        var neighbour = VillagerResidentViews.view(world, 12, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false);
        var capture = VillagerResidentViews.capture(1L, baker, neighbour);
        var watch = new VillagerThreatWatch(core.perception, (id, village) -> false);
        var mob = UUID.randomUUID();
        var visible = FakePerception.entity(mob, "minecraft:enderman", true, 9, 0);
        int tick = 1;
        for (var focus : List.of(
            java.util.Map.of("hostile", "true"), java.util.Map.of("hostile", "true", "enderman_focus", "none"),
            java.util.Map.of("hostile", "true", "enderman_focus", "other"),
            java.util.Map.of("hostile", "true", "enderman_focus", "visible_actor", "enderman_focus_actor", UUID.randomUUID().toString()),
            java.util.Map.of("hostile", "true", "enderman_focus", "observer", "enderman_focus_actor", baker.actorId().value().toString()),
            java.util.Map.of("hostile", "true", "enderman_focus", "visible_actor", "enderman_focus_actor", neighbour.actorId().value().toString()),
            java.util.Map.of("hostile", "true", "enderman_focus", "none"))) {
            core.perception.scenes.put(baker.actorId(), List.of(new ai.epic.core.api.perception.VisibleEntityFact(
                mob, visible.actorId(), visible.entityTypeKey(), visible.position(), visible.displayName(), focus, false)));
            watch.tick(tick, capture);
            boolean protector = java.util.Set.of(baker.actorId().value().toString(), neighbour.actorId().value().toString())
                .contains(focus.getOrDefault("enderman_focus_actor", ""));
            assertEquals(protector, !watch.threats(baker.villageKey(), baker.villageCenter()).isEmpty(), focus.toString());
            tick += VillagerThreatWatch.LOOK_PERIOD_TICKS;
        }
        watch.report(baker.villageKey(), mob, "minecraft:enderman", visible.position(), tick);
        watch.tick(tick, capture);
        assertEquals(1, watch.threats(baker.villageKey(), baker.villageCenter()).size(), "a fresh direct report retains its own lifetime");
    }

    @Test
    void collectsDefendedThreatsFromOnDutyGuardsAndForgetsThemLater() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentView sleeper = VillagerResidentViews.view(
            world, 12, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.SLEEPING, false
        );
        final UUID nearZombie = UUID.randomUUID();
        final UUID farZombie = UUID.randomUUID();
        final UUID outside = UUID.randomUUID();
        final UUID creeper = UUID.randomUUID();
        final UUID raider = UUID.randomUUID();
        final UUID friend = UUID.randomUUID();
        core.perception.scenes.put(guard.actorId(), List.of(
            FakePerception.entity(farZombie, "minecraft:zombie", true, 30.0D, 0.0D),
            FakePerception.entity(nearZombie, "minecraft:zombie", true, 9.0D, 0.0D),
            FakePerception.entity(outside, "minecraft:zombie", true, 80.0D, 0.0D),
            FakePerception.entity(creeper, "minecraft:creeper", true, 10.0D, 0.0D),
            FakePerception.entity(raider, "minecraft:player", false, 20.0D, 0.0D),
            FakePerception.entity(friend, "minecraft:player", false, 12.0D, 0.0D),
            FakePerception.entity(UUID.randomUUID(), "minecraft:cow", false, 5.0D, 0.0D)
        ));
        core.perception.scenes.put(sleeper.actorId(), List.of());
        final Set<UUID> hostilePlayers = Set.of(raider);
        final VillagerThreatWatch watch = new VillagerThreatWatch(
            core.perception, (player, village) -> hostilePlayers.contains(player) && village.equals("village-a")
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guard, sleeper);

        assertEquals(1, watch.tick(1L, capture));
        assertEquals(List.of(guard.actorId()), core.perception.entitySightReads);
        assertTrue(core.perception.sceneReads.isEmpty(), "lookouts do not enumerate surrounding blocks");
        assertEquals(3, watch.sightings().size());
        assertEquals(true, watch.sightings().stream().allMatch(VillagerThreatWatch.Sighting::byGuard));
        final List<VillagerDefenceAllocator.Threat> threats = watch.threats("village-a", guard.villageCenter());
        assertEquals(List.of(nearZombie, raider, farZombie), threats.stream().map(VillagerDefenceAllocator.Threat::entityId).toList());
        assertEquals(List.of(1, 2, 1), threats.stream().map(VillagerDefenceAllocator.Threat::guardsNeeded).toList());

        assertEquals(0, watch.tick(1L + VillagerThreatWatch.LOOK_PERIOD_TICKS - 1L, capture));
        core.perception.scenes.remove(guard.actorId());
        watch.tick(1L + VillagerThreatWatch.LOOK_PERIOD_TICKS, capture);
        assertTrue(watch.sightings().isEmpty(), "a native refusal cannot create a new sighting");
        assertEquals(3, watch.threats("village-a", guard.villageCenter()).size());
        watch.tick(2L + VillagerThreatWatch.MEMORY_TICKS, capture);
        assertEquals(List.of(), watch.threats("village-a", guard.villageCenter()));
    }

    @Test
    void everyAwakeResidentLooksOutCallsWhatItSeesFirstAndReportsAreKept() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 8, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView potter = VillagerResidentViews.view(
            world, 10, "potter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView weaver = VillagerResidentViews.view(
            world, 20, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView sleeper = VillagerResidentViews.view(
            world, 6, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.SLEEPING, false
        );
        final VillagerResidentView calledUp = VillagerResidentViews.view(
            world, 30, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final UUID zombie = UUID.randomUUID();
        core.perception.scenes.put(baker.actorId(), List.of(FakePerception.entity(zombie, "minecraft:zombie", true, 14.0D, 0.0D)));
        core.perception.scenes.put(potter.actorId(), List.of());
        core.perception.scenes.put(calledUp.actorId(), List.of());
        core.perception.scenes.put(weaver.actorId(), List.of());
        final VillagerThreatWatch watch = new VillagerThreatWatch(core.perception, (player, village) -> false);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, potter, weaver, sleeper, calledUp);

        assertEquals(4, watch.tick(1L, capture));
        assertEquals(
            Set.of(baker.actorId(), potter.actorId(), weaver.actorId(), calledUp.actorId()),
            Set.copyOf(core.perception.entitySightReads)
        );
        assertEquals(List.of(new VillagerThreatWatch.Sighting(baker.actorId(), zombie, "minecraft:zombie", false)), watch.sightings());
        assertEquals(List.of(zombie), watch.threats("village-a", baker.villageCenter()).stream()
            .map(VillagerDefenceAllocator.Threat::entityId).toList());

        core.perception.scenes.put(baker.actorId(), List.of());
        final UUID thief = UUID.randomUUID();
        watch.report("village-a", thief, "minecraft:player", VillagerCoreApiFixture.position(9.0D, 64.0D, 0.0D), 1L);
        watch.tick(2L + VillagerThreatWatch.MEMORY_TICKS, capture);
        assertEquals(List.of(thief), watch.threats("village-a", baker.villageCenter()).stream()
            .map(VillagerDefenceAllocator.Threat::entityId).toList());
        assertEquals(2, watch.threats("village-a", baker.villageCenter()).getFirst().guardsNeeded());
        watch.tick(2L + VillagerThreatWatch.REPORT_MEMORY_TICKS, capture);
        assertTrue(watch.threats("village-a", baker.villageCenter()).isEmpty());
    }
}
