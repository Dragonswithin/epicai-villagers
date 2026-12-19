package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementLeaving;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerTalkEndings} and the end notice in {@link VillagerEngagementRegistry}: a neighbour at
 * the edge of starving that no free resident can feed calls the one in a player's talk out after the grace, whether or not
 * the consumer speaks; a stock-up wish or a free giver calls nobody; an alarm ends a talk at once and the night after the
 * grace, each with notice; a talk lasts ten minutes from its start whatever its renewals, told so before; Villagers' own
 * holds get no notice; and one that left is held by no new talk for a minute.
 */
final class VillagerTalkEndingsTest {
    private static final PluginKey MINDS = new PluginKey("epicai-minds");
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView declan = VillagerResidentViews.view(this.world, 10, "guard", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView paige = VillagerResidentViews.view(this.world, 14, "baker", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView lucy = VillagerResidentViews.view(this.world, 18, "farmer", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.declan, this.paige, this.lucy);
    private final Map<ActorId, Map<ItemKey, Integer>> carried = new HashMap<>();
    private final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();
    private final VillagerTalkEndings calls = new VillagerTalkEndings(this.engagements,
        actorId -> this.carried.getOrDefault(actorId, Map.of()), Logger.getLogger("test"));

    VillagerTalkEndingsTest() {
        this.carried.put(this.paige.actorId(), Map.of(BREAD, 6));
        this.engagements.engage(new VillagerEngagementRequest(MINDS, this.paige.actorId(), "conversation", 2_400, Optional.empty()), 0L);
    }

    private Set<ActorId> held() {
        return this.engagements.activeActorIds();
    }

    @Test
    void typedFlightImmediatelyReleasesOnlyTheMatchingPlayersHoldAndKeepsItsReason() {
        final var core = new ai.epic.villagers.VillagerCoreApiFixture();
        final var episodes = new VillagerReflexEpisodes(actor -> capture.byActor(actor).isPresent());
        episodes.onFlight(calls::threatFlight);
        core.events.subscribe(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY,
            Set.of(ai.epic.core.api.event.CoreEventKind.STATE), episodes::onEvent);
        var talk = engagements.engage(new VillagerEngagementRequest(MINDS, paige.actorId(), "conversation", 2_400, Optional.empty()), 0L)
            .orElseThrow();
        var other = engagements.engage(new VillagerEngagementRequest(MINDS, lucy.actorId(), "invitation", 2_400, Optional.empty()), 0L)
            .orElseThrow();
        core.events.publish(ai.epic.core.api.event.CoreEventKind.STATE, paige.actorId(), "water", "reflex_started_breathing_recovery");
        assertTrue(engagements.activeFor(paige.actorId()).isPresent());
        var threat = java.util.UUID.randomUUID().toString();
        core.events.publish(ai.epic.core.api.event.CoreEventKind.STATE, paige.actorId(), threat, "reflex_started_threat_flight");
        var terminal = engagements.status(talk.engagementId()).orElseThrow();
        assertEquals(VillagerEngagementState.RELEASED, terminal.state());
        assertEquals("threat_flight", terminal.leaving().orElseThrow().reasonCode());
        assertEquals(0, terminal.leaving().orElseThrow().graceTicks());
        assertEquals(Optional.of(other), engagements.activeFor(lucy.actorId()));
        core.events.publish(ai.epic.core.api.event.CoreEventKind.STATE, paige.actorId(), threat, "reflex_started_threat_flight");
        assertEquals(terminal, engagements.status(talk.engagementId()).orElseThrow());
        assertTrue(engagements.leftReason(paige.actorId(), terminal.leaving().get().atTick() + 20).isPresent());
    }

    @Test
    void aNeighbourAtTheEdgeCallsTheOneInATalkOutAfterTheGraceWhetherOrNotTheConsumerSpeaks() {
        this.calls.tick(10L, this.capture, Set.of(), Set.of(this.declan.actorId()), this.held());
        final VillagerEngagementStatus marked = this.engagements.activeFor(this.paige.actorId()).orElseThrow();
        final VillagerEngagementLeaving notice = marked.leaving().orElseThrow();
        assertEquals(VillagerEngagementLeaving.FEEDS_NEIGHBOUR, notice.reasonCode());
        assertEquals(this.declan.resident().identityName(), notice.forName(), "the neighbour by its own name");
        assertEquals(VillagerEngagementRegistry.DEFAULT_GRACE_TICKS, notice.graceTicks());

        // The consumer renews its talk in the grace: it still ends when the notice says.
        this.engagements.engage(new VillagerEngagementRequest(MINDS, this.paige.actorId(), "conversation", 2_400, Optional.empty()), 50L);
        this.engagements.expire(10L + VillagerEngagementRegistry.DEFAULT_GRACE_TICKS - 1L);
        assertTrue(this.engagements.activeFor(this.paige.actorId()).isPresent(), "the hold stands through the grace");
        this.engagements.expire(10L + VillagerEngagementRegistry.DEFAULT_GRACE_TICKS);
        final VillagerEngagementStatus ended = this.engagements.status(marked.engagementId()).orElseThrow();
        assertEquals(VillagerEngagementState.RELEASED, ended.state(), "the consumer said nothing: it goes all the same");
        assertEquals(Optional.of(notice), ended.leaving(), "and says why");
        assertTrue(this.engagements.leftLately(this.paige.actorId(), 200L), "held by no new talk for a minute");
        assertFalse(this.engagements.leftLately(this.paige.actorId(), 10L + VillagerEngagementRegistry.DEFAULT_GRACE_TICKS
            + VillagerEngagementRegistry.AFTER_LEAVING_TICKS));
    }

    @Test
    void aStockUpWishOrOrdinaryHungerCallsNobody() {
        // Declan carries 4 food against a wanted 16 and is not at the edge.
        this.carried.put(this.declan.actorId(), Map.of(BREAD, 4));
        this.calls.tick(10L, this.capture, Set.of(), Set.of(), this.held());
        assertTrue(this.engagements.activeFor(this.paige.actorId()).orElseThrow().leaving().isEmpty());
        // At the edge, but carrying food it has not eaten yet.
        this.calls.tick(20L, this.capture, Set.of(), Set.of(this.declan.actorId()), this.held());
        assertTrue(this.engagements.activeFor(this.paige.actorId()).orElseThrow().leaving().isEmpty());
    }

    @Test
    void aFreeNeighbourWithFoodToSpareFeedsItAndNoTalkIsEnded() {
        this.carried.put(this.lucy.actorId(), Map.of(BREAD, 6));
        this.calls.tick(10L, this.capture, Set.of(), Set.of(this.declan.actorId()), this.held());
        assertTrue(this.engagements.activeFor(this.paige.actorId()).orElseThrow().leaving().isEmpty());
    }

    @Test
    void anAlarmEndsATalkAtOnceAndTheNightAfterTheGraceEachWithNotice() {
        final VillagerEngagementStatus talk = this.engagements.activeFor(this.paige.actorId()).orElseThrow();
        this.calls.tick(10L, this.capture, Set.of(this.paige.villageKey()), Set.of(), this.held());
        final VillagerEngagementStatus ended = this.engagements.status(talk.engagementId()).orElseThrow();
        assertEquals(VillagerEngagementState.RELEASED, ended.state(), "at once");
        assertEquals(VillagerTalkEndings.VILLAGE_ALARMED, ended.leaving().orElseThrow().reasonCode());

        final VillagerResidentView lucyAtNight = VillagerResidentViews.view(this.world, 18, "farmer", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.SLEEPING, false);
        this.world.time(18_000L);
        this.engagements.engage(new VillagerEngagementRequest(MINDS, lucyAtNight.actorId(), "conversation", 2_400, Optional.empty()), 20L);
        this.calls.tick(20L, VillagerResidentViews.capture(20L, lucyAtNight), Set.of(), Set.of(), this.held());
        assertEquals(VillagerTalkEndings.DAY_OVER, this.engagements.activeFor(lucyAtNight.actorId()).orElseThrow().leaving().orElseThrow()
            .reasonCode(), "its night: notice, and the hold stands through the grace");
    }

    @Test
    void returningHomeDoesNotEndAnAwakeTalkForAnyCivilianRhythm() {
        this.world.time(11_500L);
        for (VillagerScheduleKind schedule : java.util.List.of(VillagerScheduleKind.STANDARD,
            VillagerScheduleKind.EARLY_RISER, VillagerScheduleKind.NIGHT_OWL)) {
            final VillagerResidentView returning = VillagerResidentViews.view(this.world, 14, "baker", schedule,
                VillagerDailyPhase.RETURNING_HOME, false);
            this.calls.tick(20L, VillagerResidentViews.capture(20L, returning), Set.of(), Set.of(), this.held());
            assertTrue(this.engagements.activeFor(returning.actorId()).orElseThrow().leaving().isEmpty(),
                schedule + " is still awake, though a barricade's night has begun");
        }
    }

    @Test
    void aBedlessGuestGetsTheSameSleepNoticeAndGrace() {
        this.world.time(18_000L);
        final VillagerResidentView guest = VillagerResidentViews.withPhase(this.paige, VillagerDailyPhase.SLEEPING, false);
        this.calls.tick(20L, VillagerResidentViews.capture(20L, guest), Set.of(), Set.of(), this.held());
        final var notice = this.engagements.activeFor(guest.actorId()).orElseThrow().leaving().orElseThrow();
        assertEquals(VillagerTalkEndings.DAY_OVER, notice.reasonCode());
        assertEquals(240L, notice.graceTicks());
    }

    @Test
    void actualSleepGivesTheExistingGraceAndANightGuardsDaytimeSleepDoesToo() {
        this.world.time(12_500L);
        final VillagerResidentView sleeping = VillagerResidentViews.withPhase(this.paige, VillagerDailyPhase.SLEEPING, false);
        this.calls.tick(20L, VillagerResidentViews.capture(20L, sleeping), Set.of(), Set.of(), this.held());
        final VillagerEngagementStatus talk = this.engagements.activeFor(sleeping.actorId()).orElseThrow();
        assertEquals(VillagerTalkEndings.DAY_OVER, talk.leaving().orElseThrow().reasonCode());
        assertEquals(VillagerEngagementRegistry.DEFAULT_GRACE_TICKS, talk.leaving().orElseThrow().graceTicks());
        this.engagements.expire(20L + VillagerEngagementRegistry.DEFAULT_GRACE_TICKS - 1L);
        assertTrue(this.engagements.activeFor(sleeping.actorId()).isPresent());
        this.engagements.expire(20L + VillagerEngagementRegistry.DEFAULT_GRACE_TICKS);
        assertEquals(VillagerEngagementState.RELEASED, this.engagements.status(talk.engagementId()).orElseThrow().state());

        this.world.time(1_000L);
        final VillagerResidentView nightGuard = VillagerResidentViews.view(this.world, 18, "guard", VillagerScheduleKind.NIGHT_GUARD,
            VillagerDailyPhase.SLEEPING, false);
        this.engagements.engage(new VillagerEngagementRequest(MINDS, nightGuard.actorId(), "conversation", 2_400, Optional.empty()), 300L);
        this.calls.tick(300L, VillagerResidentViews.capture(300L, nightGuard), Set.of(), Set.of(), this.held());
        assertEquals(VillagerTalkEndings.DAY_OVER, this.engagements.activeFor(nightGuard.actorId()).orElseThrow().leaving().orElseThrow()
            .reasonCode(), "a night guard needs its sleep by day too");
    }

    @Test
    void aTalkLastsTenMinutesFromItsStartWhateverItsRenewalsAndIsToldSoBefore() {
        // "Talks should not be limited to 5 minutes change that to 10 with a natural finish".
        final VillagerEngagementStatus talk = this.engagements.activeFor(this.paige.actorId()).orElseThrow();
        final long bound = VillagerEngagementRegistry.DEFAULT_TALK_TICKS;
        this.engagements.engage(new VillagerEngagementRequest(MINDS, this.paige.actorId(), "conversation", 6_000, Optional.empty()), bound - 1_000L);
        assertEquals(bound, this.engagements.activeFor(this.paige.actorId()).orElseThrow().expiresTick(), "a renewal does not outlast the bound");
        this.engagements.expire(bound - VillagerEngagementRegistry.DEFAULT_GRACE_TICKS - 1L);
        assertTrue(this.engagements.activeFor(this.paige.actorId()).orElseThrow().leaving().isEmpty());
        this.engagements.expire(bound - VillagerEngagementRegistry.DEFAULT_GRACE_TICKS);
        assertEquals(VillagerEngagementRegistry.TALK_TIME_UP, this.engagements.activeFor(this.paige.actorId()).orElseThrow().leaving()
            .orElseThrow().reasonCode(), "told before its end");
        this.engagements.expire(bound);
        assertEquals(VillagerEngagementState.RELEASED, this.engagements.status(talk.engagementId()).orElseThrow().state());
        assertEquals(java.util.Optional.of(VillagerEngagementRegistry.TALK_TIME_UP), this.engagements.leftReason(this.paige.actorId(), bound + 10L));
    }

    @Test
    void villagersOwnHoldsGetNoNotice() {
        this.engagements.engage(new VillagerEngagementRequest(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY, this.lucy.actorId(),
            "encounter", 600, Optional.empty()), 0L);
        this.calls.tick(10L, this.capture, Set.of(this.lucy.villageKey()), Set.of(), this.held());
        this.engagements.expire(VillagerEngagementRegistry.DEFAULT_TALK_TICKS);
        assertTrue(this.engagements.activeFor(this.lucy.actorId()).map(hold -> hold.leaving().isEmpty()).orElse(true));
    }
}
