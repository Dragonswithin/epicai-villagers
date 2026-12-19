package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestPlace;
import ai.epic.villagers.api.VillagerRequestState;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGoalWaits}: a go-to that arrived leaves its resident held by
 * Villagers for two minutes; the asking player coming near turns it to the player and ends the wait
 * twenty seconds later; a failed go-to, another kind, an offline player, a reflex, an alarm or the
 * day's end leave or release it; and another plugin's hold replaces the wait for good.
 */
final class VillagerGoalWaitsTest {
    private static final PluginKey MINDS = new PluginKey("epicai-minds");

    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();
    private final VillagerRequestRegistry registry = new VillagerRequestRegistry(Logger.getLogger("test"));
    private final Map<UUID, Location> online = new HashMap<>();
    private final UUID player = UUID.randomUUID();
    private final VillagerGoalWaits waits =
        new VillagerGoalWaits(this.engagements, id -> Optional.ofNullable(this.online.get(id)));

    VillagerGoalWaitsTest() {
        this.registry.subscribe(this.waits::onRequestEnded);
        this.online.put(this.player, new Location(this.world.world(), 40.0D, 64.0D, 0.5D));
    }

    @Test
    void anArrivedGoToWaitsThenTurnsToThePlayerWhoComesNear() {
        this.end(new VillagerRequestAction.GoTo(new VillagerRequestPlace.Feature(VillagerVillageFeatureKind.MEETING_WELL)),
            VillagerRequestState.COMPLETED, "arrived", 10L);
        this.tick(10L, Set.of(), Set.of());
        final VillagerEngagementStatus wait = this.engagements.activeFor(this.baker.actorId()).orElseThrow();
        assertEquals(VillagerOwnership.PLUGIN_KEY, wait.holder());
        assertEquals(VillagerGoalWaits.REASON, wait.reasonCode());
        assertEquals(Optional.empty(), wait.focusEntityId());
        assertEquals(10L + VillagerGoalWaits.WAIT_TICKS, wait.expiresTick());

        this.tick(50L, Set.of(), Set.of());
        assertEquals(wait, this.engagements.activeFor(this.baker.actorId()).orElseThrow(), "a far player changes nothing");
        this.online.put(this.player, new Location(this.world.world(), 7.5D, 64.0D, 0.5D));
        this.tick(60L, Set.of(), Set.of());
        final VillagerEngagementStatus near = this.engagements.activeFor(this.baker.actorId()).orElseThrow();
        assertEquals(wait.engagementId(), near.engagementId());
        assertEquals(Optional.of(this.player), near.focusEntityId());
        assertEquals(60L + VillagerGoalWaits.NEAR_TICKS, near.expiresTick());
        this.tick(100L, Set.of(), Set.of());
        assertEquals(60L + VillagerGoalWaits.NEAR_TICKS, this.engagements.activeFor(this.baker.actorId()).orElseThrow().expiresTick(),
            "the twenty seconds run once");
    }

    @Test
    void onlyAnArrivedGoToWithItsPlayerOnlineWaits() {
        this.end(new VillagerRequestAction.GoTo(new VillagerRequestPlace.Feature(VillagerVillageFeatureKind.MEETING_WELL)),
            VillagerRequestState.FAILED, "navigation_stalled", 10L);
        this.tick(10L, Set.of(), Set.of());
        this.end(new VillagerRequestAction.ComeHere(), VillagerRequestState.COMPLETED, "arrived", 11L);
        this.tick(11L, Set.of(), Set.of());
        assertTrue(this.engagements.activeFor(this.baker.actorId()).isEmpty());

        this.online.clear();
        this.arrive(20L);
        this.tick(20L, Set.of(), Set.of());
        assertTrue(this.engagements.activeFor(this.baker.actorId()).isEmpty(), "nobody to wait for");
    }

    @Test
    void aReflexAnAlarmTheDaysEndOrThePlayerLeavingReleasesTheWait() {
        this.arrive(10L);
        this.tick(10L, Set.of(), Set.of());
        this.tick(20L, Set.of(), Set.of(this.baker.actorId()));
        assertTrue(this.engagements.activeFor(this.baker.actorId()).isEmpty(), "a reflex");

        this.arrive(30L);
        this.tick(30L, Set.of(), Set.of());
        this.tick(40L, Set.of(this.baker.villageKey()), Set.of());
        assertTrue(this.engagements.activeFor(this.baker.actorId()).isEmpty(), "an alarm");

        this.arrive(50L);
        this.tick(50L, Set.of(), Set.of());
        this.waits.tick(60L, VillagerResidentViews.capture(60L, VillagerResidentViews.view(
            this.world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.RETURNING_HOME, false)), Set.of(), Set.of(), Set.of());
        assertTrue(this.engagements.activeFor(this.baker.actorId()).isEmpty(), "the day's end, or the resident gone");

        this.arrive(70L);
        this.tick(70L, Set.of(), Set.of());
        this.online.clear();
        this.tick(80L, Set.of(), Set.of());
        assertTrue(this.engagements.activeFor(this.baker.actorId()).isEmpty(), "the player offline");
    }

    @Test
    void anotherPluginsHoldReplacesTheWaitForGood() {
        this.arrive(10L);
        this.tick(10L, Set.of(), Set.of());
        final VillagerEngagementStatus talk = this.engagements.engage(new VillagerEngagementRequest(
            MINDS, this.baker.actorId(), "player_dialogue", 200, Optional.of(this.player)), 20L).orElseThrow();
        this.online.put(this.player, new Location(this.world.world(), 5.5D, 64.0D, 0.5D));
        this.tick(30L, Set.of(), Set.of(this.baker.actorId()));
        assertEquals(talk, this.engagements.activeFor(this.baker.actorId()).orElseThrow(), "the talk is neither turned nor released");
    }

    private void arrive(final long tick) {
        this.end(new VillagerRequestAction.GoTo(new VillagerRequestPlace.Feature(VillagerVillageFeatureKind.MEETING_WELL)),
            VillagerRequestState.COMPLETED, "arrived_near", tick);
    }

    private void end(final VillagerRequestAction action, final VillagerRequestState state, final String code, final long tick) {
        final ActorId actorId = this.baker.actorId();
        this.registry.end(this.registry.accept(new VillagerResidentRequest(
            MINDS, actorId, this.baker.resident().identityId(), this.player, action, 6000), tick).requestId(), state, code, tick);
    }

    private void tick(final long tick, final Set<String> alarmed, final Set<ActorId> reflexing) {
        this.waits.tick(tick, VillagerResidentViews.capture(tick, this.baker), alarmed, reflexing, Set.of());
    }
}
