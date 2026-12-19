package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerCallHome}: a starving resident far from its village's middle is
 * released and walked to it, one near home, one another owner drives and one of an alarmed village
 * are left, the way is walked in legs to the ground with a route that may swim, and a walk that
 * ended frees the resident and one that failed is asked again only later; and at rest a swimmer under another walk
 * is followed while it moves and that walk is cancelled once it stands still a minute.
 */
final class VillagerCallHomeTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final List<ActorId> released = new ArrayList<>();
    private final VillagerCallHome home = new VillagerCallHome(this.core.navigation, this.released::add,
        (world, x, z) -> x > 60 ? java.util.OptionalInt.of(70) : java.util.OptionalInt.empty(),
        view -> view.position().getBlockX() == 30 ? java.util.Optional.of(this.world.location(30.5D, 70.0D, 8.5D)) : java.util.Optional.empty(),
        Logger.getLogger("test"));

    private VillagerResidentView at(final int x) {
        final VillagerResidentView view = VillagerResidentViews.view(this.world, x, "mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        return new VillagerResidentView(view.resident(), view.snapshot(), view.world(), view.position(), view.phase(), view.onDuty(),
            "village", this.world.location(0.0D, 64.0D, 0.0D));
    }

    @Test
    void aStarvingResidentFarOutIsWalkedHomeAndOneNearHomeIsLeft() {
        final VillagerResidentView far = this.at(120);
        final VillagerResidentView near = this.at(20);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, far, near);
        this.home.tick(1L, capture, Set.of(far.actorId(), near.actorId()), Set.of(), Set.of());
        assertEquals(Set.of(far.actorId()), this.home.activeActorIds());
        assertEquals(List.of(far.actorId()), this.released);
        assertEquals(88.5D, this.core.navigation.submissions.getLast().target().x(), "one leg of 32 blocks toward home");
        assertEquals(70.0D, this.core.navigation.submissions.getLast().target().y(), "on the ground there");
        assertTrue(this.core.navigation.submissions.getLast().constraints().allowWater(), "open country, so it may swim");

        this.core.navigation.arrive(this.core.navigation.requestsFor(far.actorId()).getLast());
        final VillagerResidentView arrived = new VillagerResidentView(far.resident(), far.snapshot(), far.world(),
            this.world.location(5.5D, 64.0D, 0.5D), far.phase(), far.onDuty(), far.villageKey(), far.villageCenter());
        this.home.tick(2L, VillagerResidentViews.capture(2L, arrived, near), Set.of(far.actorId()), Set.of(), Set.of());
        assertTrue(this.home.activeActorIds().isEmpty());
        assertEquals(1, this.core.navigation.submissions.size());

        // A leg that arrived is followed at once by the next. Where the next leg's ground is not loaded no walk is
        // asked: not to the middle either (live 2026-11-13: a resident sent so across water drowned).
        final VillagerResidentView closer = new VillagerResidentView(far.resident(), far.snapshot(), far.world(),
            this.world.location(88.5D, 70.0D, 0.5D), far.phase(), far.onDuty(), far.villageKey(), far.villageCenter());
        this.home.tick(3L, VillagerResidentViews.capture(3L, closer), Set.of(far.actorId()), Set.of(), Set.of());
        assertEquals(1, this.core.navigation.submissions.size(), "the ground toward home is not loaded: it waits");
        assertTrue(this.home.activeActorIds().isEmpty());
        // Nor is the last leg asked while the middle itself is not loaded.
        final VillagerResidentView last = new VillagerResidentView(far.resident(), far.snapshot(), far.world(),
            this.world.location(50.5D, 70.0D, 0.5D), far.phase(), far.onDuty(), far.villageKey(), far.villageCenter());
        this.home.tick(3L + VillagerCallHome.RETRY_TICKS, VillagerResidentViews.capture(4L, last), Set.of(far.actorId()), Set.of(), Set.of());
        assertEquals(1, this.core.navigation.submissions.size(), "the middle is not loaded either");
    }

    @Test
    void atRestAResidentInTheWaterIsWalkedOnUntilItStandsOnDryGround() {
        final VillagerResidentView swimmer = this.at(120);
        final VillagerResidentView dry = this.at(110);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, swimmer, dry);
        // Nobody starves and nobody called it: it is in the water, and that is enough.
        this.home.seeSwimmersThrough(1L, capture, view -> view.actorId().equals(swimmer.actorId()));
        assertEquals(Set.of(swimmer.actorId()), this.home.activeActorIds(), "only the one in the water");
        assertEquals(88.5D, this.core.navigation.submissions.getLast().target().x(), "one leg toward home, to loaded ground");
        assertTrue(this.core.navigation.submissions.getLast().constraints().allowWater());

        // The leg fails with it still in the water: it is asked again, at rest, after a short wait.
        this.core.navigation.fail(this.core.navigation.requestsFor(swimmer.actorId()).getLast());
        this.home.seeSwimmersThrough(2L, capture, view -> view.actorId().equals(swimmer.actorId()));
        assertEquals(1, this.core.navigation.submissions.size());
        this.home.seeSwimmersThrough(2L + VillagerCallHome.REST_RETRY_TICKS, capture, view -> view.actorId().equals(swimmer.actorId()));
        assertEquals(2, this.core.navigation.submissions.size());

        // On dry ground it is left alone.
        this.core.navigation.arrive(this.core.navigation.requestsFor(swimmer.actorId()).getLast());
        this.home.seeSwimmersThrough(3L + 2 * VillagerCallHome.REST_RETRY_TICKS, capture, view -> false);
        this.home.seeSwimmersThrough(3L + 4 * VillagerCallHome.REST_RETRY_TICKS, capture, view -> false);
        assertEquals(2, this.core.navigation.submissions.size());
        assertTrue(this.home.activeActorIds().isEmpty());
    }

    @Test
    void atRestASwimmerUnderAnotherWalkIsFollowedWhileItMovesAndThatWalkCancelledOnceItStandsStill() {
        // Joren: a guard wading on its patrol walk. The call home asks nothing while the patrol moves him.
        final VillagerResidentView guard = this.at(120);
        final ai.epic.core.api.navigation.NavigationRequestId patrol = this.core.navigation.submit(VillagerNavigationRequests.visit(
            guard.actorId(), this.world.location(140.5D, 64.0D, 0.5D), ai.epic.core.api.navigation.NavigationPriority.ROUTINE)).value().orElseThrow();
        this.core.navigation.states.put(patrol, ai.epic.core.api.navigation.NavigationState.MOVING);
        this.home.activity(actorId -> java.util.Optional.of(new ai.epic.core.api.actor.ActorActivity(
            actorId, actorId.equals(guard.actorId()) ? java.util.Optional.of(patrol) : java.util.Optional.empty(),
            java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty(), false,
            java.util.Optional.empty(), false, java.util.Optional.empty(), Optional.empty(),
            Optional.empty(), Optional.empty(), java.util.List.of(), Optional.empty(), 1L,
            java.time.Instant.now()
        )));
        final java.util.function.Predicate<VillagerResidentView> wet = view -> true;
        this.home.seeSwimmersThrough(1L, VillagerResidentViews.capture(1L, guard), wet);
        // It moves on: still followed, a minute later too.
        final VillagerResidentView moved = this.at(117);
        final VillagerResidentView movedOn = new VillagerResidentView(guard.resident(), guard.snapshot(), moved.world(), moved.position(),
            guard.phase(), guard.onDuty(), "village", guard.villageCenter());
        this.home.seeSwimmersThrough(1L + VillagerCallHome.STILL_TICKS, VillagerResidentViews.capture(2L, movedOn), wet);
        assertEquals(1, this.core.navigation.submissions.size(), "nothing asked while the patrol moves it");
        assertTrue(this.core.navigation.cancelled.isEmpty());

        // Then it stands still a minute under that walk: the walk is cancelled as its owner, and the call home's own asked.
        this.home.seeSwimmersThrough(1L + 2L * VillagerCallHome.STILL_TICKS, VillagerResidentViews.capture(3L, movedOn), wet);
        assertEquals(List.of(patrol), this.core.navigation.cancelled);
        assertEquals(2, this.core.navigation.submissions.size());
        assertTrue(this.core.navigation.submissions.getLast().constraints().allowWater(), "its own walk on toward home");
    }

    @Test
    void aStarvingResidentDownItsQuarryGoesUpTheStairFirstHoweverNearTheVillage() {
        final VillagerResidentView miner = this.at(30);
        this.home.tick(1L, VillagerResidentViews.capture(1L, miner), Set.of(miner.actorId()), Set.of(), Set.of());
        assertEquals(8.5D, this.core.navigation.submissions.getLast().target().z(), "the stair step, not the village's middle");
        assertEquals(70.0D, this.core.navigation.submissions.getLast().target().y());

        // A leg that failed leaves it claimed, so no other owner walks it back down, and is asked again soon.
        this.core.navigation.fail(this.core.navigation.requestsFor(miner.actorId()).getLast());
        this.home.tick(2L, VillagerResidentViews.capture(2L, miner), Set.of(miner.actorId()), Set.of(), Set.of());
        assertEquals(Set.of(miner.actorId()), this.home.activeActorIds());
        this.home.tick(2L + VillagerCallHome.STAIR_RETRY_TICKS, VillagerResidentViews.capture(3L, miner), Set.of(miner.actorId()), Set.of(), Set.of());
        assertEquals(2, this.core.navigation.submissions.size());
        this.home.tick(3L + VillagerCallHome.STAIR_RETRY_TICKS, VillagerResidentViews.capture(4L, miner), Set.of(), Set.of(), Set.of());
        assertTrue(this.home.activeActorIds().isEmpty(), "no longer starving, so no longer claimed");
    }

    @Test
    void aBusyResidentAndAnAlarmedVillageGetNoWalkAndAFailedWalkWaits() {
        final VillagerResidentView far = this.at(120);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, far);
        this.home.tick(1L, capture, Set.of(far.actorId()), Set.of(), Set.of(far.actorId()));
        this.home.tick(1L, capture, Set.of(far.actorId()), Set.of("village"), Set.of());
        this.home.tick(1L, capture, Set.of(), Set.of(), Set.of());
        assertTrue(this.core.navigation.submissions.isEmpty());

        this.home.tick(1L, capture, Set.of(far.actorId()), Set.of(), Set.of());
        this.core.navigation.fail(this.core.navigation.requestsFor(far.actorId()).getLast());
        this.home.tick(2L, capture, Set.of(far.actorId()), Set.of(), Set.of());
        assertEquals(1, this.core.navigation.submissions.size(), "not asked again at once");
        this.home.tick(2L + VillagerCallHome.RETRY_TICKS, capture, Set.of(far.actorId()), Set.of(), Set.of());
        assertEquals(2, this.core.navigation.submissions.size());
        assertTrue(!this.core.navigation.submissions.getLast().constraints().allowBlockBreaking(), "it never digs its way");
    }

    @Test
    void aResidentStandsInWaterWhenWaterIsAtItsFeetOrJustBelow() {
        final VillagerResidentView view = VillagerResidentViews.view(
            this.world, 14, "farmer", ai.epic.villagers.api.VillagerScheduleKind.STANDARD, ai.epic.villagers.api.VillagerDailyPhase.ACTIVE, false);
        final org.bukkit.Location at = view.position();
        org.junit.jupiter.api.Assertions.assertFalse(VillagerCallHome.inWater(view));
        this.world.set(at.getBlockX(), at.getBlockY() - 1, at.getBlockZ(), org.bukkit.Material.WATER);
        org.junit.jupiter.api.Assertions.assertTrue(VillagerCallHome.inWater(view));
    }
}
