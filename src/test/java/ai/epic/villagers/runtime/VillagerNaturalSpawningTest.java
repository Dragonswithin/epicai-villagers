package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.world.NaturalSpawnArea;
import ai.epic.core.api.world.NaturalSpawnEpoch;
import ai.epic.core.api.world.NaturalSpawnService;
import ai.epic.core.api.world.NaturalSpawnStatus;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

final class VillagerNaturalSpawningTest {
    private static final WorldPosition CENTRE=new WorldPosition(UUID.randomUUID(),"minecraft:overworld",1.5,64,2.5,0,0);
    private final Service service=new Service();
    private final VillagerNaturalSpawning owner=new VillagerNaturalSpawning(this.service,Logger.getLogger("test"));

    private void awake(final long tick) { this.owner.tick(tick,false,false,true,()->Map.of("village",CENTRE)); }

    @Test
    void fullMembershipHeartbeatsWithNewSequencesAndNoBacklogAfterATickGap() {
        this.owner.tick(0,false,false,true,()->Map.of("b",CENTRE,"a",CENTRE));
        this.awake(1);
        assertEquals(1,this.service.updates.size());
        this.owner.tick(10,false,false,true,()->Map.of("b",CENTRE));
        this.owner.tick(10_000,false,false,true,()->Map.of("c",CENTRE));
        assertEquals(List.of(0L,1L,2L),this.service.sequences);
        assertEquals(List.of("a","b"),this.service.updates.getFirst().stream().map(NaturalSpawnArea::reference).toList());
        assertEquals(List.of(new NaturalSpawnArea("c",CENTRE)),this.service.active,"full replacement removes old villages");
        assertEquals(1,this.service.opens);
        assertEquals(VillagerOwnership.PLUGIN_KEY,this.service.current.owner());
    }

    @Test
    void parkRestIncompleteAndStopWithdrawBeforeAnySnapshotReadThenResumeImmediately() {
        for (int mode=0;mode<3;mode++) {
            this.awake(mode*20L);
            final var previous=this.service.current;
            this.owner.tick(mode*20L+1,mode==0,mode==1,mode!=2,()->{ throw new AssertionError("stopped capture read"); });
            assertTrue(this.service.active.isEmpty());
            this.awake(mode*20L+2);
            assertNotEquals(previous,this.service.current,"a later wake gets a fresh Core epoch");
        }
        this.owner.stop();
        final int closed=this.service.closes;
        this.owner.stop();
        assertEquals(closed,this.service.closes);
        assertTrue(this.service.active.isEmpty());
    }

    @Test
    void disabledCoreHasNoCaptureReadOrRepeatedOpenBurstAndNeedsNoVillagersSwitch() {
        this.service.disabled=true;
        final var reads=new AtomicInteger();
        this.owner.tick(0,false,false,true,()->{ reads.incrementAndGet(); return Map.of("village",CENTRE); });
        this.owner.tick(1,false,false,true,()->{ reads.incrementAndGet(); return Map.of(); });
        assertEquals(0,reads.get());
        assertEquals(1,this.service.opens);
        this.service.disabled=false;
        this.owner.tick(100,false,false,true,()->{ reads.incrementAndGet(); return Map.of("village",CENTRE); });
        assertEquals(1,reads.get());
        assertEquals(1,this.service.active.size());
    }

    @Test
    void refusedUpdateWithdrawsPriorAcceptedMembershipAndReopensWithoutReplayingIt() {
        this.awake(0);
        final var previous=this.service.current;
        this.service.refuseUpdate=true;
        this.awake(10);
        assertTrue(this.service.active.isEmpty(),"Core's atomic refusal alone would leave old influence active");
        assertEquals(1,this.service.closes);
        this.service.refuseUpdate=false;
        this.owner.tick(20,false,false,true,()->Map.of("replacement",CENTRE));
        assertNotEquals(previous,this.service.current);
        assertEquals(0L,this.service.sequences.getLast());
        assertEquals(List.of(new NaturalSpawnArea("replacement",CENTRE)),this.service.active);
    }

    @Test
    void unconfirmedCloseBlocksNewEpochsUpdatesAndCaptureReadsUntilConfirmed() {
        this.awake(0);
        this.service.refuseUpdate=true;
        this.service.refuseClose=true;
        this.awake(10);
        assertEquals(1,this.service.active.size(),"refused update and close preserve prior Core membership");
        final int updates=this.service.updates.size();
        this.owner.tick(11,false,false,true,()->{ throw new AssertionError("cannot replace while close unknown"); });
        assertEquals(1,this.service.opens);
        assertEquals(updates,this.service.updates.size());
        this.service.refuseClose=false;
        this.service.refuseUpdate=false;
        this.awake(20);
        assertEquals(2,this.service.opens);
        assertEquals(1,this.service.active.size());
    }

    @Test
    void missingEpochAfterCoreRestartIsClosedAndReopenedWithANewRuntime() {
        this.awake(0);
        final var previous=this.service.current;
        this.service.current=null;
        this.service.runtime=UUID.randomUUID();
        this.service.active=List.of();
        this.awake(10);
        this.awake(20);
        assertNotEquals(previous.runtime(),this.service.current.runtime());
        assertEquals(0L,this.service.sequences.getLast());
        assertEquals(1,this.service.active.size());
    }

    @Test
    void operatorStatusReadDoesNotRenewOrMutateAnEpochEvenWhenStatusIsUnavailable() {
        assertEquals(2,this.owner.report(1).size());
        assertEquals(0,this.service.opens);
        this.awake(0);
        final var current=this.service.current;
        final var lines=this.owner.report(1);
        assertEquals(3,lines.size());
        assertTrue(lines.get(1).contains("active_areas=1"));
        this.service.refuseRead=true;
        assertTrue(this.owner.report(1).get(1).contains("Core status unavailable"));
        assertEquals(current,this.service.current);
        assertEquals(1,this.service.updates.size());
        assertEquals(0,this.service.closes);
    }

    @Test
    void anchorReadPagesActualLastAcceptedWorldPositionsWithoutRenewalOrTruncationClaims() {
        this.owner.tick(0,false,false,true,()->Map.of("a",CENTRE,"b",CENTRE,"c",CENTRE));
        final var first=this.owner.report(1);
        final var second=this.owner.report(2);
        assertEquals(4,first.size());
        assertEquals(3,second.size());
        assertTrue(first.get(2).contains("last_accepted_area=a world="+CENTRE.worldId()));
        assertTrue(first.get(3).contains("last_accepted_area=b"));
        assertTrue(second.get(2).contains("last_accepted_area=c"));
        assertTrue(second.get(2).contains("centre=1.5/64.0/2.5"));
        assertEquals(1,this.owner.report(Integer.MAX_VALUE).size());
        assertEquals(1,this.service.updates.size(),"an anchor read never heartbeats or mutates influence");
    }

    @Test
    void failedSnapshotOrEmptyMembershipWithdrawsWithoutInventingInfluence() {
        this.awake(0);
        this.owner.tick(10,false,false,true,()->{ throw new IllegalStateException("fixture"); });
        assertTrue(this.service.active.isEmpty());
        this.awake(20);
        final int updates=this.service.updates.size();
        this.owner.tick(30,false,false,true,Map::of);
        assertEquals(updates,this.service.updates.size());
        assertTrue(this.service.active.isEmpty());
    }

    private static final class Service implements NaturalSpawnService {
        private UUID runtime=UUID.randomUUID();
        private NaturalSpawnEpoch current;
        private int opens,closes;
        private boolean disabled,refuseUpdate,refuseClose,refuseRead;
        private List<NaturalSpawnArea> active=List.of();
        private final List<List<NaturalSpawnArea>> updates=new ArrayList<>();
        private final List<Long> sequences=new ArrayList<>();

        @Override public ApiResult<NaturalSpawnEpoch> open(final PluginKey owner) {
            this.opens++;
            if (this.disabled) { return ApiResult.failure(ApiOutcome.UNAVAILABLE,"natural_spawning_disabled","fixture"); }
            if (this.current==null) { this.current=new NaturalSpawnEpoch(UUID.randomUUID(),this.runtime,owner); }
            return ApiResult.success(this.current);
        }

        @Override public ApiResult<NaturalSpawnStatus> update(final NaturalSpawnEpoch epoch,final long sequence,final List<NaturalSpawnArea> areas) {
            if (!epoch.equals(this.current)) { return ApiResult.failure(ApiOutcome.NOT_FOUND,"natural_spawn_epoch_missing","fixture"); }
            if (this.refuseUpdate) { return ApiResult.failure(ApiOutcome.UNAVAILABLE,"natural_spawn_world_unavailable","fixture"); }
            this.active=List.copyOf(areas);
            this.updates.add(this.active);
            this.sequences.add(sequence);
            return this.status(epoch);
        }

        @Override public ApiResult<NaturalSpawnStatus> status(final NaturalSpawnEpoch epoch) {
            if (this.refuseRead) { return ApiResult.failure(ApiOutcome.UNAVAILABLE,"fixture_status_unavailable","fixture"); }
            return ApiResult.success(new NaturalSpawnStatus(epoch,this.sequences.getLast(),1000,1040,this.active.size(),-1,0,0,"accepted"));
        }

        @Override public ApiResult<Boolean> close(final NaturalSpawnEpoch epoch) {
            this.closes++;
            if (this.refuseClose) { return ApiResult.failure(ApiOutcome.UNAVAILABLE,"fixture_close_unavailable","fixture"); }
            final boolean wasCurrent=epoch.equals(this.current);
            this.current=null;
            this.active=List.of();
            return ApiResult.success(wasCurrent);
        }
    }
}
