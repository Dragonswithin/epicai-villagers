package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerVillageAlert}: off-duty guards are called up one per missing
 * guard place, nearest first and not twice while the first is still arriving; a guard missing
 * from one capture keeps its call-up; the overlay shows them on duty, a guard whose shift ends
 * during an alarm from the overlay taken after that pass's update; they stand down after a quiet spell unless fighting; a crowd of seen
 * threats raises the alarm and calls up every off-duty guard; the alarm wakes sleepers only in
 * a village that has a gather building; a raid under way holds the alarm, with no threat
 * seen, until it ends; the alarm listener hears each rise and end once, a stop included; and an alarm is told with its
 * cause and how long it stands.
 */
final class VillagerVillageAlertTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = resident(4, "baker", VillagerScheduleKind.STANDARD, true);
    private final VillagerResidentView near = resident(10, "guard", VillagerScheduleKind.NIGHT_GUARD, false);
    private final VillagerResidentView onDuty = resident(12, "guard", VillagerScheduleKind.DAY_GUARD, true);
    private final VillagerResidentView far = resident(14, "guard", VillagerScheduleKind.NIGHT_GUARD, false);
    private final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker, this.near, this.onDuty, this.far);

    @Test
    void callsUpOneGuardPerMissingPlaceAndStandsThemDownWhenQuiet() {
        final VillagerVillageAlert alert = new VillagerVillageAlert();
        final Map<String, VillagerGuardResponseCoordinator.Cover> short1 = cover(1, 1);

        assertEquals(1, alert.update(1L, this.capture, short1, Map.of(), Set.of()).calledUp());
        assertEquals(Set.of(this.near.actorId()), alert.calledUp());
        final VillagerResidentView shown = alert.overlay(this.capture, village -> false).byActor(this.near.actorId()).orElseThrow();
        assertEquals(VillagerDailyPhase.ACTIVE, shown.phase());
        assertTrue(shown.onDuty());
        assertEquals(VillagerDailyPhase.SLEEPING, alert.overlay(this.capture, village -> false).byActor(this.far.actorId()).orElseThrow().phase());

        assertEquals(0, alert.update(2L, this.capture, short1, Map.of(), Set.of()).calledUp());
        final VillagerResidentCapture gap = VillagerResidentViews.capture(3L, this.baker, this.onDuty, this.far);
        alert.update(3L, gap, short1, Map.of(), Set.of());
        assertTrue(alert.calledUp().contains(this.near.actorId()));
        final long arrived = 1L + VillagerVillageAlert.ARRIVAL_TICKS;
        assertEquals(1, alert.update(arrived, this.capture, short1, Map.of(), Set.of()).calledUp());
        assertEquals(Set.of(this.near.actorId(), this.far.actorId()), alert.calledUp());
        assertTrue(alert.alarmedVillages().isEmpty());

        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> fighting = Map.of(
            this.near.actorId(),
            List.of(new VillagerReflexEpisodes.Episode(
                ReflexEpisodeKind.GUARD_ENGAGEMENT, Optional.of(UUID.randomUUID().toString()), arrived
            ))
        );
        final long quiet = arrived + VillagerVillageAlert.STAND_DOWN_TICKS;
        assertEquals(0, alert.update(quiet - 1L, this.capture, Map.of(), fighting, Set.of()).stoodDown());
        assertEquals(1, alert.update(quiet, this.capture, Map.of(), fighting, Set.of()).stoodDown());
        assertEquals(Set.of(this.near.actorId()), alert.calledUp());
        assertEquals(1, alert.update(quiet + 1L, this.capture, Map.of(), Map.of(), Set.of()).stoodDown());
        assertTrue(alert.calledUp().isEmpty());
        assertEquals(this.capture, alert.overlay(this.capture, village -> false));
    }

    @Test
    void aVillageAlarmedAtTheStopStartsAlarmedUntilALookFindsItClear() {
        // Minds, as director, 2026-11-15: Stonefield was alarmed at the 21:47:40 stop and came back unalarmed; Lina died
        // eight seconds after the start with the zombie still at her shelter.
        final VillagerVillageAlert alert = new VillagerVillageAlert();
        alert.carryOver(Set.of("village-a"));
        alert.update(1L, this.capture, Map.of(), Map.of(), Set.of());
        assertEquals(Set.of("village-a"), alert.alarmedVillages(), "alarmed from the first pass");
        alert.update(100L, this.capture, cover(1, 0), Map.of(), Set.of());
        final long looked = 1L + VillagerVillageAlert.RESTART_LOOK_TICKS + 50L;
        alert.update(looked, this.capture, cover(1, 0), Map.of(), Set.of());
        assertEquals(Set.of("village-a"), alert.alarmedVillages(), "one zombie still seen: alarmed still, though fewer than a siege");
        alert.update(looked + 10L, this.capture, Map.of(), Map.of(), Set.of());
        alert.update(looked + 10L + VillagerVillageAlert.ALARM_HOLD_TICKS, this.capture, Map.of(), Map.of(), Set.of());
        assertTrue(alert.alarmedVillages().isEmpty(), "a clear look, and the alarm falls as any does");
    }

    @Test
    void replacementUsesOriginalAlarmDeadlineWithoutAnotherResidentPass() {
        final VillagerVillageAlert alert = new VillagerVillageAlert();
        alert.update(100L, this.capture, cover(VillagerVillageAlert.ALARM_THREATS, 0), Map.of(), Set.of());
        final long deadline = 100L + VillagerVillageAlert.ALARM_HOLD_TICKS;
        assertTrue(alert.holdsReplacement("village-a", deadline - 1));
        assertTrue(alert.alarmedVillages().contains("village-a"), "the last published snapshot can outlive its evidence at rest");
        assertFalse(alert.holdsReplacement("village-a", deadline), "rest alone does not renew the original deadline");
        alert.update(200L, new VillagerResidentCapture(List.of(), true, 200L), Map.of(), Map.of(), Set.of());
        assertTrue(alert.holdsReplacement("village-a", deadline - 1), "losing the last body does not erase the safety interval");
        assertFalse(alert.holdsReplacement("village-a", deadline));
        alert.observedReplacementRaid("village-a", deadline + 1L);
        assertTrue(alert.holdsReplacement("village-a", deadline + VillagerVillageAlert.ALARM_HOLD_TICKS));
        assertFalse(alert.holdsReplacement("village-a", deadline + 1L + VillagerVillageAlert.ALARM_HOLD_TICKS));
        final var restart = new VillagerVillageAlert();
        restart.carryOver(Set.of("village-a"), 10L);
        assertTrue(restart.holdsReplacement("village-a", 10L));
        assertFalse(restart.holdsReplacement("village-a", 10L + VillagerVillageAlert.RESTART_LOOK_TICKS
            + VillagerVillageAlert.ALARM_HOLD_TICKS), "a carried alarm has a bounded look and hold even when the boot rests");
    }

    @Test
    void aCrowdOfSeenThreatsRaisesTheAlarmAndCallsUpEveryOffDutyGuard() {
        final VillagerVillageAlert alert = new VillagerVillageAlert();

        assertEquals(2, alert.update(1L, this.capture, cover(VillagerVillageAlert.ALARM_THREATS, 0), Map.of(), Set.of()).calledUp());
        assertEquals(Set.of("village-a"), alert.alarmedVillages());
        final long held = 1L + VillagerVillageAlert.ALARM_HOLD_TICKS;
        assertEquals(Optional.of(new VillagerVillageAlert.Alarm(false, VillagerVillageAlert.ALARM_HOLD_TICKS)), alert.alarm("village-a", 1L));
        assertEquals(Optional.empty(), alert.alarm("village-b", 1L));
        alert.update(held - 1L, this.capture, Map.of(), Map.of(), Set.of());
        assertEquals(Set.of("village-a"), alert.alarmedVillages());
        assertEquals(Optional.of(new VillagerVillageAlert.Alarm(false, 1L)), alert.alarm("village-a", held - 1L));
        assertEquals(Optional.of(new VillagerVillageAlert.Alarm(false, 0L)), alert.alarm("village-a", held + 5L), "up until an update lowers it");
        alert.update(held, this.capture, Map.of(), Map.of(), Set.of());
        assertTrue(alert.alarmedVillages().isEmpty());
        assertEquals(Optional.empty(), alert.alarm("village-a", held));
    }

    @Test
    void aRaidUnderWayHoldsTheAlarmWithNoThreatSeenUntilItEnds() {
        final VillagerVillageAlert alert = new VillagerVillageAlert();
        final long late = 10L * VillagerVillageAlert.ALARM_HOLD_TICKS;

        assertEquals(2, alert.update(1L, this.capture, Map.of(), Map.of(), Set.of("village-a")).calledUp());
        alert.update(late, this.capture, Map.of(), Map.of(), Set.of("village-a"));
        assertEquals(Set.of("village-a"), alert.alarmedVillages());
        assertTrue(alert.alarm("village-a", late).orElseThrow().raid());
        assertEquals(0, alert.update(late + 1L, this.capture, Map.of(), Map.of(), Set.of()).stoodDown());
        assertEquals(Set.of("village-a"), alert.alarmedVillages());
        alert.update(late + VillagerVillageAlert.ALARM_HOLD_TICKS, this.capture, Map.of(), Map.of(), Set.of());
        assertTrue(alert.alarmedVillages().isEmpty());
    }

    @Test
    void theAlarmListenerHearsEachRiseAndEndOnceAndAStopEndsWhatIsUp() {
        final VillagerVillageAlert alert = new VillagerVillageAlert();
        final List<String> heard = new java.util.ArrayList<>();
        alert.onAlarmChange((village, raised, raid) -> heard.add(village + (raised ? " raised" : " ended") + (raid ? " raid" : "")));

        alert.update(1L, this.capture, Map.of(), Map.of(), Set.of("village-a"));
        alert.update(2L, this.capture, Map.of(), Map.of(), Set.of("village-a"));
        alert.update(2L + VillagerVillageAlert.ALARM_HOLD_TICKS, this.capture, Map.of(), Map.of(), Set.of());
        assertEquals(List.of("village-a raised raid", "village-a ended"), heard);

        alert.update(10_000L, this.capture, cover(VillagerVillageAlert.ALARM_THREATS, 0), Map.of(), Set.of());
        alert.stop();
        assertEquals(List.of("village-a raised raid", "village-a ended", "village-a raised", "village-a ended"), heard);
    }

    @Test
    void aGuardWhoseShiftEndsDuringAnAlarmIsOnDutyInTheOverlayTakenAfterThatPassUpdate() {
        final VillagerVillageAlert alert = new VillagerVillageAlert();
        alert.update(1L, this.capture, cover(VillagerVillageAlert.ALARM_THREATS, 0), Map.of(), Set.of());
        final VillagerResidentView offShift = resident(12, "guard", VillagerScheduleKind.DAY_GUARD, false);
        final VillagerResidentCapture shiftEnd = VillagerResidentViews.capture(2L, this.baker, this.near, offShift, this.far);

        assertFalse(alert.overlay(shiftEnd, village -> true).byActor(offShift.actorId()).orElseThrow().onDuty());
        alert.update(2L, shiftEnd, Map.of(), Map.of(), Set.of());
        assertTrue(alert.overlay(shiftEnd, village -> true).byActor(offShift.actorId()).orElseThrow().onDuty());
    }

    @Test
    void aRaidWakesSleepersOnlyWhereTheVillageHasAGatherBuilding() {
        final VillagerVillageAlert alert = new VillagerVillageAlert();
        final VillagerResidentView sleeper = resident(6, "baker", VillagerScheduleKind.STANDARD, false);
        final VillagerResidentCapture night = VillagerResidentViews.capture(1L, sleeper, this.onDuty);
        alert.update(1L, night, cover(VillagerVillageAlert.ALARM_THREATS, 0), Map.of(), Set.of());
        assertEquals(VillagerDailyPhase.SLEEPING,
            alert.overlay(night, village -> true).byActor(sleeper.actorId()).orElseThrow().phase(),
            "a night's zombies leave the sleeper behind its home's barricade");

        alert.update(2L, night, Map.of(), Map.of(), Set.of("village-a"));
        final VillagerResidentView woken = alert.overlay(night, village -> true).byActor(sleeper.actorId()).orElseThrow();
        assertEquals(VillagerDailyPhase.ACTIVE, woken.phase());
        assertFalse(woken.onDuty());
        assertEquals(VillagerDailyPhase.SLEEPING,
            alert.overlay(night, village -> false).byActor(sleeper.actorId()).orElseThrow().phase());

        alert.update(3L, night, Map.of(), Map.of(), Set.of());
        assertEquals(VillagerDailyPhase.SLEEPING,
            alert.overlay(night, village -> true).byActor(sleeper.actorId()).orElseThrow().phase());
    }

    @Test
    void alarmCallsOnlyGuardsWithAReadableSwordAndArmour() {
        final VillagerVillageAlert alert = new VillagerVillageAlert();
        final var inventory = new ai.epic.villagers.VillagerCoreApiFixture().inventory;
        alert.callUpOnly(actor -> VillagerRuntimeHost.nightReady(inventory, actor));
        inventory.carry(this.near.actorId(), "minecraft:wooden_sword", 1);
        inventory.carry(this.far.actorId(), "minecraft:iron_boots", 1);
        final var attack = cover(VillagerVillageAlert.ALARM_THREATS, 0);
        assertEquals(0, alert.update(1L, this.capture, attack, Map.of(), Set.of()).calledUp());

        inventory.carry(this.near.actorId(), "minecraft:leather_helmet", 1);
        inventory.unreadable.add(this.near.actorId());
        inventory.carry(this.far.actorId(), "minecraft:stone_sword", 1);
        assertEquals(1, alert.update(2L, this.capture, attack, Map.of(), Set.of()).calledUp());
        assertEquals(Set.of(this.far.actorId()), alert.calledUp());
        inventory.unreadable.clear();
        assertEquals(1, alert.update(3L, this.capture, attack, Map.of(), Set.of()).calledUp());
        assertEquals(Set.of(this.near.actorId(), this.far.actorId()), alert.calledUp());
        assertFalse(inventory.aggregateReads.isEmpty());
        assertTrue(inventory.snapshotReads.isEmpty(), "calling guards to duty needs no slot or component reads");
    }

    private VillagerResidentView resident(
        final int bedX,
        final String profession,
        final VillagerScheduleKind schedule,
        final boolean active
    ) {
        return VillagerResidentViews.view(
            this.world, bedX, profession, schedule,
            active ? VillagerDailyPhase.ACTIVE : VillagerDailyPhase.SLEEPING,
            active && !"baker".equals(profession)
        );
    }

    private static Map<String, VillagerGuardResponseCoordinator.Cover> cover(final int threats, final int uncovered) {
        return Map.of("village-a", new VillagerGuardResponseCoordinator.Cover(threats, uncovered));
    }
}
