package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorActivity;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerRestWalkEnd} against Core fakes ("End all walks at rest"): a walking
 * resident is handed to every owner's preempt, and a walk no owner claimed is cancelled; a sleeper, a swimmer, an
 * exempt traveller and an idle resident are left alone; an unreadable activity is counted and never ends work.
 */
final class VillagerRestWalkEndTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Map<ActorId, ApiResult<ActorActivity>> activities = new HashMap<>();
    private final Set<ActorId> wet = new HashSet<>();
    private final Set<ActorId> exempt = new HashSet<>();
    private final List<Set<ActorId>> preempted = new ArrayList<>();

    private VillagerResidentView resident(final int bedX) {
        return VillagerResidentViews.view(this.world, bedX, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    }

    private NavigationRequestId walk(final VillagerResidentView view) {
        final var id = this.core.navigation.submit(VillagerNavigationRequests.visit(view.actorId(),
            this.world.location(view.position().getX() + 20.0D, 64.0D, 0.5D), NavigationPriority.ROUTINE)).value().orElseThrow();
        this.activities.put(view.actorId(), ApiResult.success(activity(view.actorId(), Optional.of(id), false)));
        return id;
    }

    private static ActorActivity activity(final ActorId actor, final Optional<NavigationRequestId> navigation, final boolean sleeping) {
        return new ActorActivity(actor, navigation, Optional.empty(), Optional.empty(), Optional.empty(), sleeping, Optional.empty(),
            false, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), List.of(), Optional.empty(), 0L, Instant.EPOCH);
    }

    private VillagerRestWalkEnd ender(final boolean ownersEndTheirWalks) {
        return new VillagerRestWalkEnd(
            actor -> this.activities.getOrDefault(actor, ApiResult.failure(ApiOutcome.UNAVAILABLE, "activity_unavailable", "test")),
            this.core.navigation, view -> this.wet.contains(view.actorId()), () -> Set.copyOf(this.exempt),
            (held, tick) -> {
                this.preempted.add(held);
                if (ownersEndTheirWalks) {
                    held.forEach(actor -> this.activities.put(actor, ApiResult.success(activity(actor, Optional.empty(), false))));
                }
            });
    }

    @Test
    void aWalkingResidentIsHandedToItsOwnersAndNothingElseIsCancelled() {
        // Live 2026-11-28 on the test server: Elena's plot walk ran on through a rest, with no owner timeout running.
        final var elena = this.resident(10);
        final var idle = this.resident(12);
        this.walk(elena);
        this.activities.put(idle.actorId(), ApiResult.success(activity(idle.actorId(), Optional.empty(), false)));

        final var result = this.ender(true).end(VillagerResidentViews.capture(1L, elena, idle), 1L);

        assertEquals(List.of(Set.of(elena.actorId())), this.preempted, "only the walking resident is handed over");
        assertEquals(new VillagerRestWalkEnd.Result(1, 0, 0), result);
        assertTrue(this.core.navigation.cancelled.isEmpty(), "its owner ended the walk itself");
    }

    @Test
    void aWalkNoOwnerClaimedIsCancelledThroughCore() {
        final var stray = this.resident(10);
        final var id = this.walk(stray);

        final var result = this.ender(false).end(VillagerResidentViews.capture(1L, stray), 1L);

        assertEquals(new VillagerRestWalkEnd.Result(1, 1, 0), result);
        assertEquals(List.of(id), this.core.navigation.cancelled);
    }

    @Test
    void sleepersSwimmersTravellersAndUnreadBodiesAreLeftAlone() {
        final var sleeper = this.resident(10);
        final var swimmer = this.resident(12);
        final var trader = this.resident(14);
        final var unread = this.resident(16);
        this.walk(swimmer);
        this.walk(trader);
        final var bed = this.core.navigation.submit(VillagerNavigationRequests.visit(sleeper.actorId(),
            this.world.location(30.5D, 64.0D, 0.5D), NavigationPriority.ROUTINE)).value().orElseThrow();
        this.activities.put(sleeper.actorId(), ApiResult.success(activity(sleeper.actorId(), Optional.of(bed), true)));
        this.wet.add(swimmer.actorId());
        this.exempt.add(trader.actorId());

        final var result = this.ender(false).end(VillagerResidentViews.capture(1L, sleeper, swimmer, trader, unread), 1L);

        assertEquals(new VillagerRestWalkEnd.Result(0, 0, 1), result, "the unread body is counted, not ended");
        assertTrue(this.preempted.isEmpty());
        assertTrue(this.core.navigation.cancelled.isEmpty());
    }
}
