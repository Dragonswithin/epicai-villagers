package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEncounter;
import ai.epic.villagers.api.VillagerEncounterCause;
import ai.epic.villagers.api.VillagerEncounterService;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerResidentEncounters}: two free neighbours stop facing each other under
 * Villagers' own holds, for longer the more sociable the less sociable of them is; nobody busy, on
 * duty, in an alarmed village or with no sociability stops; a hand-over's pair stops a little further
 * apart as {@code HAND_OVER}; where a player hears, a pair stops further apart and more readily; an
 * operator's {@code meet} starts one at once between free residents near each other, past waits and
 * chance, naming what keeps one that is not free, and {@code meet near} finds the pair nearest the
 * operator, keeps looking until its time is up, and answers once; an extension is clamped; and another plugin's hold, the clock, a reflex or bedtime end an
 * encounter, letting the other resident go and making both wait.
 */
final class VillagerResidentEncountersTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = this.view(4);
    private final VillagerResidentView mason = this.view(6);
    private final VillagerResidentView farmer = this.view(30);
    private final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();
    private final Map<ActorId, Double> sociability = new HashMap<>();
    private final Map<ActorId, UUID> bodies = new HashMap<>();
    private final List<String> events = new ArrayList<>();
    private boolean atWell;
    private boolean heard;
    private double roll;
    private final VillagerResidentEncounters encounters = new VillagerResidentEncounters(
        this.engagements, actorId -> this.sociability.getOrDefault(actorId, 0.5D),
        view -> Optional.ofNullable(this.bodies.get(view.actorId())), (village, point) -> this.atWell,
        point -> this.heard, () -> this.roll, Logger.getLogger("test")
    );

    VillagerResidentEncountersTest() {
        for (VillagerResidentView view : List.of(this.baker, this.mason, this.farmer)) {
            this.bodies.put(view.actorId(), UUID.randomUUID());
        }
        this.encounters.onEvents((kind, encounter, reason) -> this.events.add(kind + reason.map(code -> " " + code).orElse("")));
    }

    @Test
    void twoNeighboursPassingStopFacingEachOtherUnderVillagersHolds() {
        assertEquals(1, this.tick(100L));
        final VillagerEncounter encounter = this.encounters.current().getFirst();
        assertEquals(VillagerEncounterCause.PASSING, encounter.cause());
        assertTrue(encounter.involves(this.baker.actorId()) && encounter.involves(this.mason.actorId()));
        assertEquals(this.baker.resident().identityId(), encounter.first().identityId());
        assertEquals(100L + VillagerResidentEncounters.MIN_TICKS + VillagerResidentEncounters.SPAN_TICKS / 2, encounter.endsTick());
        final VillagerEngagementStatus bakerHold = this.engagements.activeFor(this.baker.actorId()).orElseThrow();
        assertEquals(VillagerOwnership.PLUGIN_KEY, bakerHold.holder());
        assertEquals(VillagerResidentEncounters.REASON, bakerHold.reasonCode());
        assertEquals(Optional.of(this.bodies.get(this.mason.actorId())), bakerHold.focusEntityId());
        assertEquals(Optional.of(this.bodies.get(this.baker.actorId())),
            this.engagements.activeFor(this.mason.actorId()).orElseThrow().focusEntityId());
        assertTrue(this.engagements.activeFor(this.farmer.actorId()).isEmpty());
        assertEquals(List.of("STARTED"), this.events);
        assertEquals(Set.of(this.baker.actorId(), this.mason.actorId()), this.encounters.activeActorIds());
    }

    @Test
    void twoWhoDislikeEachOtherNeverMeet() {
        final UUID baker = this.baker.resident().identityId();
        final UUID mason = this.mason.resident().identityId();
        this.encounters.standings(new VillagerStandings(identity -> identity.equals(baker)
            ? ai.epic.villagers.api.VillagerRelations.of(List.of(), List.of(),
                new ai.epic.villagers.api.VillagerStanding(Set.of(), Set.of(mason), Set.of(), Set.of()))
            : ai.epic.villagers.api.VillagerRelations.NONE));
        assertEquals(0, this.tick(100L), "the baker dislikes the mason, the only one near it");
    }

    @Test
    void atAGatheringPlaceTheCauseSaysSo() {
        this.atWell = true;
        assertEquals(1, this.tick(100L));
        assertEquals(VillagerEncounterCause.AT_FEATURE, this.encounters.current().getFirst().cause());
    }

    @Test
    void nobodyBusyOnDutyAlarmedOrUnsociableStops() {
        assertEquals(0, this.encounters.tick(100L, this.capture(), Set.of(), Set.of(), Map.of(this.mason.actorId(), "meal")));
        assertEquals(0, this.encounters.tick(200L, this.capture(), Set.of("village-a"), Set.of(), Map.of()));
        assertEquals(0, this.encounters.tick(300L, VillagerResidentViews.capture(300L, this.baker,
            VillagerResidentViews.withPhase(this.mason, VillagerDailyPhase.ACTIVE, true)), Set.of(), Set.of(), Map.of()));
        assertEquals(0, this.encounters.tick(400L, this.capture(), Set.of(), Set.of(this.baker.actorId()), Map.of()));
        this.sociability.put(this.mason.actorId(), 0.0D);
        assertEquals(0, this.tick(500L));
        this.sociability.put(this.mason.actorId(), 0.5D);
        this.roll = VillagerResidentEncounters.CHANCE * 0.5D;
        assertEquals(0, this.tick(600L));
        this.roll = 0.0D;
        this.engagements.engage(new VillagerEngagementRequest(new PluginKey("epicai-minds"), this.mason.actorId(), "talk", 100), 700L);
        assertEquals(0, this.tick(700L));
    }

    @Test
    void aHandOversPairStopsFurtherApartAsAHandOver() {
        final VillagerResidentView giver = this.view(40);
        final VillagerResidentView receiver = this.view(45);
        this.bodies.put(giver.actorId(), UUID.randomUUID());
        this.bodies.put(receiver.actorId(), UUID.randomUUID());
        assertEquals(0, this.encounters.tick(100L, VillagerResidentViews.capture(100L, giver, receiver), Set.of(), Set.of(), Map.of()));
        this.encounters.handedOver(giver.actorId(), receiver.actorId(), 120L);
        assertEquals(1, this.encounters.tick(140L, VillagerResidentViews.capture(140L, giver, receiver), Set.of(), Set.of(), Map.of()));
        final VillagerEncounter encounter = this.encounters.current().getFirst();
        assertEquals(VillagerEncounterCause.HAND_OVER, encounter.cause());
        assertEquals(giver.actorId(), encounter.first().actorId());
    }

    @Test
    void aVisitorBesideTheOneItCameToSeeStopsWithItWithNoChanceDrawn() {
        // Villagers API 3.3: a resident that walked to a friend stops with it as an ordinary encounter.
        final VillagerResidentView visitor = this.view(40);
        final VillagerResidentView friend = this.view(45);
        this.bodies.put(visitor.actorId(), UUID.randomUUID());
        this.bodies.put(friend.actorId(), UUID.randomUUID());
        this.roll = 0.99D;
        assertEquals(0, this.encounters.tick(100L, VillagerResidentViews.capture(100L, visitor, friend), Set.of(), Set.of(), Map.of()));
        this.encounters.visited(visitor.actorId(), friend.actorId(), 120L);
        assertEquals(1, this.encounters.tick(140L, VillagerResidentViews.capture(140L, visitor, friend), Set.of(), Set.of(), Map.of()));
        assertEquals(visitor.actorId(), this.encounters.current().getFirst().first().actorId());
        assertEquals(VillagerEncounterCause.PASSING, this.encounters.current().getFirst().cause());
    }

    @Test
    void neitherAVisitNorAHandOversTalkStartsBetweenTwoWhoDislikeEachOther() {
        // villagers-review, 2026-11-15 (11): the visit and hand-over loops started encounters with no aversion check.
        final VillagerResidentView visitor = this.view(40);
        final VillagerResidentView friend = this.view(45);
        this.bodies.put(visitor.actorId(), UUID.randomUUID());
        this.bodies.put(friend.actorId(), UUID.randomUUID());
        final UUID disliked = visitor.resident().identityId();
        this.encounters.standings(new VillagerStandings(identity -> identity.equals(friend.resident().identityId())
            ? ai.epic.villagers.api.VillagerRelations.of(List.of(), List.of(),
                new ai.epic.villagers.api.VillagerStanding(Set.of(), Set.of(disliked), Set.of(), Set.of()))
            : ai.epic.villagers.api.VillagerRelations.NONE));
        this.encounters.visited(visitor.actorId(), friend.actorId(), 120L);
        assertEquals(0, this.encounters.tick(140L, VillagerResidentViews.capture(140L, visitor, friend), Set.of(), Set.of(), Map.of()),
            "the one visited dislikes the visitor");
        this.encounters.handedOver(visitor.actorId(), friend.actorId(), 160L);
        assertEquals(0, this.encounters.tick(180L, VillagerResidentViews.capture(180L, visitor, friend), Set.of(), Set.of(), Map.of()),
            "nor do they stop after a hand-over");
    }

    @Test
    void whereAPlayerHearsAPairStopsFurtherApartAndMoreReadily() {
        final VillagerResidentView left = this.view(50);
        final VillagerResidentView right = this.view(55);
        this.bodies.put(left.actorId(), UUID.randomUUID());
        this.bodies.put(right.actorId(), UUID.randomUUID());
        this.roll = VillagerResidentEncounters.CHANCE * 0.5D;
        assertEquals(0, this.encounters.tick(100L, VillagerResidentViews.capture(100L, left, right), Set.of(), Set.of(), Map.of()));
        this.heard = true;
        assertEquals(1, this.encounters.tick(140L, VillagerResidentViews.capture(140L, left, right), Set.of(), Set.of(), Map.of()));
    }

    @Test
    void anOperatorsMeetStartsOneAtOncePastWaitsAndChanceButNotForTheBusyOrFarApart() {
        this.roll = 0.99D;
        this.sociability.put(this.mason.actorId(), 0.0D);
        assertTrue(this.encounters.meet(this.baker, this.mason, 100L, Set.of(), Set.of(), Map.of(this.mason.actorId(), "meal")).message()
            .endsWith("is not free: busy with meal."));
        assertEquals("too_far_apart", this.encounters.meet(this.baker, this.farmer, 100L, Set.of(), Set.of(), Map.of()).code());
        assertEquals("same_resident", this.encounters.meet(this.baker, this.baker, 100L, Set.of(), Set.of(), Map.of()).code());
        final VillagerEncounter met = this.encounters.meet(this.baker, this.mason, 100L, Set.of(), Set.of(), Map.of()).value().orElseThrow();
        assertEquals(this.baker.actorId(), met.first().actorId());
        assertEquals(100L + VillagerResidentEncounters.MIN_TICKS, met.endsTick());
        assertEquals(List.of("STARTED"), this.events);
        assertEquals("not_free", this.encounters.meet(this.mason, this.baker, 110L, Set.of(), Set.of(), Map.of()).code());
    }

    @Test
    void meetNearStartsTheNearestFreePairOrKeepsLookingAndAnswersOnce() {
        final List<String> replies = new ArrayList<>();
        final org.bukkit.Location operator = this.world.location(5.0D, 64.0D, 0.5D);
        this.encounters.meetNear(() -> Optional.of(operator), 0L, replies::add, 100L, this.capture(100L), Set.of(), Set.of(), Map.of());
        assertEquals(1, replies.size());
        assertTrue(replies.getFirst().startsWith("Encounter ") && replies.getFirst().contains("started: "), replies.getFirst());
        assertEquals(Set.of(this.baker.actorId(), this.mason.actorId()), this.encounters.activeActorIds());

        this.encounters.stop(110L);
        replies.clear();
        final Map<ActorId, String> eating = Map.of(this.mason.actorId(), "meal");
        this.encounters.meetNear(() -> Optional.of(operator), 100L, replies::add, 200L, this.capture(200L), Set.of(), Set.of(), eating);
        assertTrue(replies.isEmpty());
        this.encounters.tick(240L, this.capture(240L), Set.of(), Set.of(), eating);
        assertTrue(replies.isEmpty());
        this.encounters.tick(250L, this.capture(250L), Set.of(), Set.of(), Map.of());
        assertEquals(1, replies.size());
        assertTrue(replies.getFirst().startsWith("Encounter "), replies.getFirst());

        this.encounters.stop(260L);
        replies.clear();
        this.encounters.meetNear(() -> Optional.of(operator), 40L, replies::add, 300L, this.capture(300L), Set.of(), Set.of(), eating);
        this.encounters.tick(340L, this.capture(340L), Set.of(), Set.of(), eating);
        assertEquals(List.of("No encounter: no two free residents within 16 blocks of each other and 24 of you within 2 seconds."), replies);
        replies.clear();
        this.encounters.meetNear(Optional::empty, 40L, replies::add, 400L, this.capture(400L), Set.of(), Set.of(), Map.of());
        assertEquals(List.of("No encounter: you left."), replies);
    }

    @Test
    void anExtensionMovesBothHoldsAndIsClampedToTheLongestEncounter() {
        this.tick(100L);
        final VillagerEncounter encounter = this.encounters.current().getFirst();
        final VillagerEncounter longer = this.encounters.extend(encounter.encounterId(), 200, 110L).orElseThrow();
        assertEquals(encounter.endsTick() + 200L, longer.endsTick());
        assertEquals(longer.endsTick(), this.engagements.activeFor(this.mason.actorId()).orElseThrow().expiresTick());
        final VillagerEncounter capped = this.encounters.extend(encounter.encounterId(), 600, 120L).orElseThrow();
        assertEquals(100L + VillagerEncounterService.MAX_ENCOUNTER_TICKS, capped.endsTick());
        assertEquals(List.of("STARTED", "EXTENDED", "EXTENDED"), this.events);
    }

    @Test
    void anotherPluginsHoldEndsItEngagedAndLetsTheOtherGoAndBothWait() {
        this.tick(100L);
        final VillagerEncounter encounter = this.encounters.current().getFirst();
        this.engagements.engage(new VillagerEngagementRequest(new PluginKey("epicai-minds"), this.baker.actorId(), "talk", 400), 120L);
        assertEquals(0, this.tick(130L));
        assertEquals(List.of("STARTED", "ENDED engaged"), this.events);
        assertTrue(this.engagements.activeFor(this.mason.actorId()).isEmpty());
        assertEquals("epicai-minds", this.engagements.activeFor(this.baker.actorId()).orElseThrow().holder().value());
        assertTrue(this.encounters.extend(encounter.encounterId(), 100, 135L).isEmpty());
        this.engagements.clear();
        assertEquals(0, this.tick(200L));
    }

    @Test
    void theClockEndsItExpired() {
        this.tick(100L);
        this.engagements.expire(this.encounters.current().getFirst().endsTick());
        this.tick(400L);
        assertEquals(List.of("STARTED", "ENDED expired"), this.events);
        assertTrue(this.encounters.current().isEmpty());
    }

    @Test
    void aReflexEndsItAndReleasesTheOther() {
        this.tick(100L);
        this.encounters.tick(110L, this.capture(110L), Set.of(), Set.of(this.mason.actorId()), Map.of());
        assertEquals("ENDED " + VillagerEncounterService.END_REFLEX, this.events.getLast());
        assertTrue(this.engagements.activeFor(this.baker.actorId()).isEmpty());
        assertTrue(this.engagements.activeFor(this.mason.actorId()).isEmpty());
    }

    @Test
    void bedtimeEndsItAndAStopEndsTheRest() {
        this.tick(100L);
        this.encounters.tick(110L, VillagerResidentViews.capture(110L, this.baker,
            VillagerResidentViews.withPhase(this.mason, VillagerDailyPhase.RETURNING_HOME, false), this.farmer), Set.of(), Set.of(), Map.of());
        assertEquals("ENDED " + VillagerEncounterService.END_PHASE, this.events.getLast());

        final VillagerResidentView neighbour = this.view(28);
        this.bodies.put(neighbour.actorId(), UUID.randomUUID());
        assertEquals(1, this.encounters.tick(200L, VillagerResidentViews.capture(200L, this.farmer, neighbour), Set.of(), Set.of(), Map.of()));
        this.encounters.stop(210L);
        assertEquals("ENDED " + VillagerEncounterService.END_STOPPED, this.events.getLast());
        assertTrue(this.engagements.activeFor(this.farmer.actorId()).isEmpty());
    }

    @Test
    void joiningAndSwitchingSpeakersKeepBothOriginalHoldsThroughReplyAndLeaveIndependently() {
        this.tick(100);
        final var original = this.encounters.current().getFirst();
        final var id = original.encounterId();
        final var first = this.engagements.activeFor(original.first().actorId()).orElseThrow();
        final var second = this.engagements.activeFor(original.second().actorId()).orElseThrow();
        final var participant = UUID.randomUUID();
        final var listener = UUID.randomUUID();
        this.encounters.guestPresence((pair, firstBody, secondBody, player) -> pair.equals(original)
            && this.bodies.get(pair.first().actorId()).equals(firstBody)
            && this.bodies.get(pair.second().actorId()).equals(secondBody));
        final var guests = this.encounters.guests();
        assertTrue(guests.join(id, this.farmer.actorId(), participant, 1200, 110).value().isEmpty());
        final var lease = guests.join(id, original.first().actorId(), participant, 1200, 110).value().orElseThrow();
        assertEquals(lease, guests.join(id, original.second().actorId(), participant, 50, 111).value().orElseThrow());
        final var other = guests.join(id, original.second().actorId(), listener, 1000, 111).value().orElseThrow();
        assertTrue(guests.leave(lease.joinId(), listener, 112).value().isEmpty());
        this.engagements.expire(801);
        this.tick(801);
        final var renewed = guests.status(lease.joinId(), participant, 1200, 805).value().orElseThrow();
        assertEquals(2005, renewed.expiresTick());
        assertEquals(original, renewed.encounter());
        assertEquals(Set.of(original.first().actorId(), original.second().actorId()), guests.actors());
        final String row = this.encounters.statusLines(id.toString(), 806).getFirst();
        assertTrue(row.contains("firstHold=" + first.engagementId() + " firstActive=true"));
        assertTrue(row.contains("secondHold=" + second.engagementId() + " secondActive=true"));
        assertTrue(row.endsWith("joined=2"));
        assertEquals(renewed, guests.status(lease.joinId(), participant, 0, 808).value().orElseThrow());
        assertTrue(guests.leave(lease.joinId(), participant, 809).succeeded());
        assertEquals(other.expiresTick(), this.engagements.activeFor(original.first().actorId()).orElseThrow().expiresTick());
        assertTrue(guests.status(lease.joinId(), participant, 1200, 810).value().isEmpty());
        assertTrue(guests.leave(other.joinId(), listener, 811).succeeded());
        assertTrue(this.encounters.get(id).isEmpty());
        assertTrue(this.engagements.activeFor(original.second().actorId()).isEmpty());
    }

    @Test
    void guestLosesOnlyItsSeatOnDistanceOrDisconnectAndCannotUndoAnOrdinaryInterruption() {
        this.tick(100);
        final var original = this.encounters.current().getFirst();
        final var id = original.encounterId();
        final UUID player = UUID.randomUUID();
        final var guests = this.encounters.guests();
        assertTrue(guests.join(id, this.baker.actorId(), player, 1200, 101).value().isEmpty());
        this.encounters.guestPresence((pair, first, second, actualPlayer) -> actualPlayer.equals(player));
        final var previous = guests.join(id, this.baker.actorId(), player, 1200, 102).value().orElseThrow();
        this.encounters.guestPresence((pair, first, second, actualPlayer) -> false);
        assertTrue(guests.status(previous.joinId(), player, 0, 104).value().isEmpty());
        assertEquals(original.endsTick(), this.engagements.activeFor(this.baker.actorId()).orElseThrow().expiresTick());
        this.encounters.guestPresence((pair, first, second, actualPlayer) -> true);
        final var current = guests.join(id, this.mason.actorId(), player, 1200, 106).value().orElseThrow();
        assertTrue(guests.leave(previous.joinId(), player, 107).value().isEmpty());
        final var foreign = this.engagements.engage(new VillagerEngagementRequest(new PluginKey("epicai-minds"),
            this.baker.actorId(), "talk", 100), 108).orElseThrow();
        assertTrue(guests.status(current.joinId(), player, 0, 109).value().isEmpty());
        this.tick(110);
        assertEquals(foreign, this.engagements.activeFor(this.baker.actorId()).orElseThrow());
        assertTrue(this.engagements.activeFor(this.mason.actorId()).isEmpty());
        assertTrue(this.encounters.get(id).isEmpty());
    }

    @Test
    void guestIdleAndAbsoluteExpiryDoNotReopenEitherResidentOrDefeatAnAlarm() {
        this.tick(100);
        final var original = this.encounters.current().getFirst();
        this.encounters.guestPresence((pair, first, second, player) -> true);
        final var guests = this.encounters.guests();
        final UUID player = UUID.randomUUID();
        final var first = guests.join(original.encounterId(), this.baker.actorId(), player, 10, 101).value().orElseThrow();
        assertTrue(guests.status(first.joinId(), player, 1200, 111).value().isEmpty());
        final var current = guests.join(original.encounterId(), this.baker.actorId(), player, 36000, 112).value().orElseThrow();
        assertEquals(100 + this.engagements.talkTicks(), current.expiresTick());
        assertEquals(current.expiresTick(), guests.status(current.joinId(), player, 36000, 117).value().orElseThrow().expiresTick());
        this.encounters.tick(120, this.capture(120), Set.of(original.villageKey()), Set.of(), Map.of());
        assertTrue(guests.status(current.joinId(), player, 0, 121).value().isEmpty());
        assertTrue(this.engagements.activeFor(this.baker.actorId()).isEmpty());
        assertTrue(this.engagements.activeFor(this.mason.actorId()).isEmpty());
    }

    @Test
    void anOngoingPrivateTradeIsIneligibleForSocialMembership() {
        final var trade = this.encounters.startTrade(this.baker, this.mason, 100).value().orElseThrow();
        this.encounters.guestPresence((pair, first, second, player) -> true);
        assertTrue(this.encounters.guests().join(trade.encounterId(), this.baker.actorId(),
            UUID.randomUUID(), 100, 101).value().isEmpty());
        assertTrue(this.encounters.statusLines(trade.encounterId().toString(), 101).getFirst().endsWith("joined=0"));
    }

    private int tick(final long tick) {
        return this.encounters.tick(tick, this.capture(tick), Set.of(), Set.of(), Map.of());
    }

    private VillagerResidentCapture capture() {
        return this.capture(0L);
    }

    private VillagerResidentCapture capture(final long tick) {
        return VillagerResidentViews.capture(tick, this.baker, this.mason, this.farmer);
    }

    private VillagerResidentView view(final int bedX) {
        return VillagerResidentViews.view(this.world, bedX, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    }
}
