package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.capability.ActorDefence;
import ai.epic.core.api.capability.DefencePost;
import ai.epic.core.api.capability.DefendedArea;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGuardAreas}: every guard, on duty or asleep, defends its village
 * area, with no resident named defended; an unchanged defence is not sent again; a moved village center is
 * sent anew; other residents are left alone; a door post is sent with the area and dropped when
 * it ends; and a guard whose home lies far out defends an area that reaches it.
 */
final class VillagerGuardAreasTest {
    @Test
    void everyGuardDefendsItsVillageOnceAndAgainWhenTheCenterMoves() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView onDuty = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentView asleep = VillagerResidentViews.view(
            world, 12, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.SLEEPING, false
        );
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        core.actors.register(onDuty.snapshot());
        core.actors.register(asleep.snapshot());
        core.actors.register(baker.snapshot());
        final VillagerGuardAreas areas = new VillagerGuardAreas(core.actors);

        assertEquals(2, areas.tick(VillagerResidentViews.capture(1L, onDuty, asleep, baker), actorId -> Optional.empty()));
        final ActorDefence defence = core.actors.defences.get(onDuty.actorId());
        assertFalse(defence.ownersActors());
        assertTrue(defence.defendedActors().isEmpty());
        final DefendedArea area = defence.area().orElseThrow();
        assertEquals(VillagerDefendedArea.MINIMUM_RADIUS_BLOCKS, area.radius());
        assertEquals(8.0D, area.anchor().x());
        assertEquals(defence, core.actors.defences.get(asleep.actorId()));
        assertFalse(core.actors.defences.containsKey(baker.actorId()));

        assertEquals(0, areas.tick(VillagerResidentViews.capture(2L, onDuty, asleep, baker), actorId -> Optional.empty()));

        final org.bukkit.Location movedCenter = world.location(20.0D, 64.0D, 0.0D);
        final VillagerResidentView moved = new VillagerResidentView(
            onDuty.resident(), onDuty.snapshot(), onDuty.world(), onDuty.position(), onDuty.phase(), true,
            onDuty.villageKey(), movedCenter
        );
        final VillagerResidentView movedAsleep = new VillagerResidentView(
            asleep.resident(), asleep.snapshot(), asleep.world(), asleep.position(), asleep.phase(), false,
            asleep.villageKey(), movedCenter
        );
        assertEquals(2, areas.tick(VillagerResidentViews.capture(3L, moved, movedAsleep, baker), actorId -> Optional.empty()));
        assertEquals(20.0D, core.actors.defences.get(onDuty.actorId()).area().orElseThrow().anchor().x());
        assertEquals(20.0D, core.actors.defences.get(asleep.actorId()).area().orElseThrow().anchor().x());
    }

    @Test
    void aDoorPostIsSentWithTheAreaAndDroppedAgainWhenItEnds() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());
        final VillagerGuardAreas areas = new VillagerGuardAreas(core.actors);
        final DefencePost post = new DefencePost(
            List.of(VillagerCoreApiFixture.position(4.5D, 64.0D, 2.5D)), List.of(VillagerCoreApiFixture.position(4.0D, 64.0D, 0.0D))
        );

        assertEquals(1, areas.tick(VillagerResidentViews.capture(1L, guard), actorId -> Optional.of(post)));
        assertEquals(Optional.of(post), core.actors.defences.get(guard.actorId()).post());
        assertTrue(core.actors.defences.get(guard.actorId()).area().isPresent());
        assertEquals(0, areas.tick(VillagerResidentViews.capture(2L, guard), actorId -> Optional.of(post)));
        assertEquals(1, areas.tick(VillagerResidentViews.capture(3L, guard), actorId -> Optional.empty()));
        assertTrue(core.actors.defences.get(guard.actorId()).post().isEmpty());
    }

    @Test
    void aGuardWhoseHomeLiesFarFromTheCenterDefendsAnAreaThatReachesIt() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView farGuard = VillagerResidentViews.view(
            world, 61, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.SLEEPING, false
        );
        core.actors.register(farGuard.snapshot());

        assertEquals(1, new VillagerGuardAreas(core.actors).tick(VillagerResidentViews.capture(1L, farGuard), actorId -> Optional.empty()));
        final DefendedArea area = core.actors.defences.get(farGuard.actorId()).area().orElseThrow();
        assertEquals(Math.hypot(61.5D - 8.0D, 0.5D) + VillagerDefendedArea.HOME_MARGIN_BLOCKS, area.radius(), 1.0E-9D);
    }
}
