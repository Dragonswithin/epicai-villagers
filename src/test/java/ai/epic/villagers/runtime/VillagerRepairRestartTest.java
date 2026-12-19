package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.plan.VillagerGroundDamageStore;
import ai.epic.villagers.plan.VillagerVillagePlanStore;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Exercises the normal repair allocator over the same typed damage rows across two runtime owners.
 * The world game clock advances independently of the restarted duty clock. Fake Core publishes real
 * typed request ends, including while no village duties run. A cell Core refuses twice in a row keeps its
 * longer wait across the restart.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerRepairRestartTest {
    private static final String DIRT = "minecraft:dirt";
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView first = VillagerResidentViews.view(world, 10, "carpenter",
        VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView next = VillagerResidentViews.view(world, 12, "baker",
        VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final String village = first.villageKey();
    private VillagerDatabase database;
    private VillagerGroundDamage ground;
    private VillagerRepairs repairs;
    private static final VillagerVillagePlans.Cells AIR = new VillagerVillagePlans.Cells() {
        @Override public Optional<String> blockData(World world, int x, int y, int z) { return Optional.of("minecraft:air"); }
        @Override public boolean loaded(World world, int minX, int minZ, int maxX, int maxZ) { return true; }
    };

    @BeforeEach
    void start(VillagerDatabase database) {
        this.database = database;
        core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        core.inventory.carry(first.actorId(), DIRT, 2);
        core.inventory.carry(next.actorId(), DIRT, 2);
        open();
    }

    private void open() {
        Logger logger = Logger.getLogger("repair-restart");
        var plans = new VillagerVillagePlans(new VillagerVillagePlanStore(database), (w, x, z) -> List.of(), AIR,
            (w, x, y, z) -> false, logger);
        ground = new VillagerGroundDamage(new VillagerGroundDamageStore(database), plans::records, logger);
        repairs = new VillagerRepairs(core.worldActions, core.inventory, core.capabilities, core.workOutcomes(),
            plans, AIR, ignored -> { }, Instant::now, logger, ground);
    }

    private void damage(int x) {
        var villages = VillagerResidentViews.capture(1, first).villages().values();
        assertEquals(1, ground.mobRemoved(villages, world.worldId(),
            List.of(new VillagerGroundDamage.Removed(x, 63, 0, DIRT)), VillagerGroundDamageStore.Cause.ENDERMAN));
        repairs.damageFromMob(village);
    }

    private void tick(long localTick, long worldTick, VillagerResidentView builder) {
        world.gameTime(worldTick);
        repairs.tick(localTick, VillagerResidentViews.capture(localTick, builder), Set.of(), Map.of());
    }

    private void restart() {
        repairs.stop();
        core.workOutcomes().clear();
        open();
    }

    @Test
    void consumedTimeoutDefersOnlyItsOriginalAcrossRestartAndAnotherBuilderCanWorkNextDoor() {
        damage(10);
        damage(11);
        tick(100, 50_000, first);
        assertEquals(10, (int) Math.floor(core.worldActions.last().target().x()));
        world.gameTime(50_200);
        core.worldActions.fail("approach_timed_out");
        repairs.tick(302, VillagerResidentViews.capture(302, first), Set.of(village), Map.of());
        restart();
        tick(1, 50_500, next);
        assertEquals(2, core.worldActions.submissions.size());
        assertEquals(next.actorId(), core.worldActions.last().actorId());
        assertEquals(11, (int) Math.floor(core.worldActions.last().target().x()), "the neighbor's independent claim remains available");
        assertArrayEquals(new int[]{2, 1}, repairs.groundStatus(village));
        core.worldActions.complete();
        tick(50, 56_199, next);
        assertArrayEquals(new int[]{1, 0}, repairs.groundStatus(village));
        tick(90, 56_200, next);
        assertEquals(3, core.worldActions.submissions.size());
        assertEquals(10, (int) Math.floor(core.worldActions.last().target().x()));
    }

    @Test
    void timeoutDeliveredDuringSleepKeepsOnlyItsRemainingWorldTicksAcrossShutdown() {
        damage(10);
        tick(100, 50_000, first);
        world.gameTime(50_200);
        core.worldActions.fail("approach_timed_out");
        world.gameTime(54_000);
        restart();
        tick(1, 56_199, next);
        assertEquals(1, core.worldActions.submissions.size(), "the sleeping owner's buffered timeout was kept");
        assertEquals(1, ground.count(village));
        tick(41, 56_200, next);
        assertEquals(2, core.worldActions.submissions.size(), "shutdown did not restart a fresh 6,000-tick wait");
        assertEquals(next.actorId(), core.worldActions.last().actorId());
    }

    @Test
    void aCellRefusedTwiceInARowKeepsItsLongerWaitAcrossARestart() {
        core.worldActions.decide = request -> ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, "no_interaction_standpoint", "fixture");
        damage(10);
        tick(1, 50_000, first);
        assertEquals(1, core.worldActions.submissions.size());
        tick(41, 55_999, first);
        assertEquals(1, core.worldActions.submissions.size(), "refused once, the cell waits 6,000 world ticks");
        tick(81, 56_000, first);
        assertEquals(2, core.worldActions.submissions.size());
        restart();
        tick(1, 62_000, next);
        assertEquals(2, core.worldActions.submissions.size(), "the second refusal in a row doubled the wait, and the count was saved");
        assertArrayEquals(new int[]{1, 0}, repairs.groundStatus(village));
        tick(41, 67_999, next);
        assertEquals(2, core.worldActions.submissions.size());
        tick(81, 68_000, next);
        assertEquals(3, core.worldActions.submissions.size());
        assertEquals(next.actorId(), core.worldActions.last().actorId());
    }

    @Test
    void pressureDoesNotStartACellDelayAndALaterPlayerEditRetiresTheClaim() {
        damage(10);
        tick(1, 50_000, first);
        core.worldActions.fail("approach_refused_planning_paused_for_server_pressure");
        restart();
        tick(1, 50_001, next);
        assertEquals(2, core.worldActions.submissions.size());
        core.worldActions.fail("approach_timed_out");
        assertTrue(ground.playerEdited(world.worldId(), 10, 63, 0));
        restart();
        tick(1, 50_010, first);
        assertEquals(2, core.worldActions.submissions.size(), "a late action never recreates a revoked claim");
        assertEquals(0, ground.count(village));
        assertTrue(ground.playerProtected(world.worldId(), 10, 63, 0));
    }

    @Test
    void replacingTheOriginalClaimBeforeAStaleCompletionOrFailureCannotSettleOrDeferItsSuccessor() {
        damage(10);
        tick(1, 50_000, first);
        core.worldActions.complete();
        ground.withdraw(village, 10, 63, 0);
        damage(10);
        restart();
        tick(1, 50_050, next);
        assertEquals(2, core.worldActions.submissions.size(), "stale success preserved the new original");
        core.worldActions.fail("approach_timed_out");
        ground.withdraw(village, 10, 63, 0);
        damage(10);
        restart();
        tick(1, 50_100, first);
        assertEquals(3, core.worldActions.submissions.size(), "stale failure never delayed the successor");
        core.worldActions.complete();
        restart();
        assertEquals(0, ground.count(village), "a buffered commit settles its matching original");
    }
}
