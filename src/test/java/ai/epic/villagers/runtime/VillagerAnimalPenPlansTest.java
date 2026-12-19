package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(VillagerTestDatabase.class)
final class VillagerAnimalPenPlansTest {
    private final VillagerWorldFixture world=new VillagerWorldFixture();
    private final VillagerResidentView farmer=VillagerResidentViews.view(this.world,0,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    private int surfaceReads;
    private final VillagerAnimalPenSites sites=new VillagerAnimalPenSites(new VillagerQuarrySites.Ground() {
        @Override public Optional<Integer> surface(final World world,final int x,final int z) { surfaceReads++; return Optional.of(63); }
        @Override public Optional<String> key(final World world,final int x,final int y,final int z) {
            return Optional.of(y==63 ? "minecraft:grass_block" : "minecraft:air");
        }
    });

    @Test
    void actualReservationsSurviveRestartAndKeepPensAndTheirGateApproachesApart(final VillagerDatabase database) throws IOException {
        final var store=new VillagerAnimalPenStore(database);
        final var plans=new VillagerAnimalPenPlans(store,this.sites,key->(x,z)->false,village->"minecraft:plains",Logger.getLogger("test"));
        for (int tick=1;tick<=501;tick+=100) { plans.tick(tick,VillagerResidentViews.capture(tick,this.farmer)); }
        assertEquals(6,plans.all().size());
        assertEquals(6,new VillagerAnimalPenStore(database).load().size());
        final var builder=new VillagerAnimalPenBuilding(plans,this.sites,null,null,null,(world,x,y,z)->Optional.of("minecraft:air"),Set::of,actor->{},java.time.Instant::now,Logger.getLogger("test"));
        final var report=VillagerAnimalPenReport.lines(true,plans,builder,"village-a");
        assertEquals(7,report.size());assertTrue(report.stream().anyMatch(line->line.startsWith("minecraft:camel")));
        final Set<VillagerAnimalPenLayout.Column> reserved=new HashSet<>();
        for (var plan:plans.all()) {
            assertFalse(plan.built()); assertTrue(plan.work().isEmpty());
            for (var column:plan.site().footprint()) { assertTrue(reserved.add(column),"no overlapping pen land"); }
            for(var approach:plan.site().approaches(plan.wide())) { assertTrue(reserved.add(approach),"a pen does not block another's entrance"); }
        }
        final var restarted=new VillagerAnimalPenPlans(store,this.sites,key->(x,z)->false,village->"minecraft:plains",Logger.getLogger("test"));
        restarted.tick(601,VillagerResidentViews.capture(601,this.farmer));
        assertEquals(6,restarted.all().size(),"already reserved species do not create duplicate pens after restart");
    }

    @Test
    void aBlockedRegionCostsOnlyTwoBoundedCandidateReadsPerPass(final VillagerDatabase database) {
        final var plans=new VillagerAnimalPenPlans(new VillagerAnimalPenStore(database),this.sites,key->(x,z)->true,
            village->"minecraft:plains",Logger.getLogger("test"));
        plans.tick(1,VillagerResidentViews.capture(1,this.farmer));
        assertEquals(2,this.surfaceReads);
        assertTrue(plans.all().isEmpty());
        plans.tick(2,VillagerResidentViews.capture(2,this.farmer));
        assertEquals(2,this.surfaceReads,"no repeated full-region work between checks");
    }

    @Test
    void theExistingReportExplainsTheActualEmptyPlanDecisionWithoutSearchingAgain(final VillagerDatabase database) {
        final var reserved=new java.util.concurrent.atomic.AtomicBoolean(true);
        final var plans=new VillagerAnimalPenPlans(new VillagerAnimalPenStore(database),this.sites,key->(x,z)->reserved.get(),
            village->"minecraft:plains",Logger.getLogger("test"));
        plans.tick(1,VillagerResidentViews.capture(1,this.farmer));
        final var core=new ai.epic.villagers.VillagerCoreApiFixture();
        final var building=new VillagerAnimalPenBuilding(plans,this.sites,core.worldActions,core.inventory,core.capabilities,
            (world,x,y,z)->Optional.of("minecraft:air"),()->Set.of(this.farmer.resident().identityId()),actor->{},java.time.Instant::now,Logger.getLogger("test"));
        assertTrue(plans.all().isEmpty());
        final int reads=this.surfaceReads;
        reserved.set(false); // The read must still show the actual prior veto, not infer new eligibility.
        final var report=VillagerAnimalPenReport.lines(true,plans,building,"village-a");
        assertTrue(report.getFirst().contains("last_planning_check=tick=1"),report.toString());
        assertTrue(report.getFirst().contains("reserved_land"),report.toString());
        assertTrue(report.getFirst().contains("checked=2"),report.toString());
        assertEquals(reads,this.surfaceReads,"metadata read must never perform fresh siting or control");
        assertEquals(report,VillagerAnimalPenReport.lines(true,plans,building,"village-a"));
        assertTrue(core.worldActions.submissions.isEmpty());
        assertTrue(core.inventory.crafts.isEmpty());
        plans.tick(101,VillagerResidentViews.capture(101,this.farmer));
        assertTrue(plans.lastCheck("village-a").startsWith("tick=101 reserved id="));
        assertEquals(1,plans.all().size(),"only the next actual scheduler pass may reserve now-free land");
    }

    @Test
    void meanChunkUnloadedIsRecordedWithoutTerrainReads(final VillagerDatabase database) {
        final var plans=new VillagerAnimalPenPlans(new VillagerAnimalPenStore(database),this.sites,key->(x,z)->false,
            village->"minecraft:plains",Logger.getLogger("test"));
        this.world.unloadedChunks.add("0,0");
        plans.tick(1,VillagerResidentViews.capture(1,this.farmer));
        assertEquals("tick=1 mean_chunk_unloaded",plans.lastCheck("village-a"));
        assertEquals(0,this.surfaceReads);
        assertTrue(plans.all().isEmpty());
    }

    @Test
    void aFailedPlanWriteIsReportedWithoutClaimingAReservation(final VillagerDatabase database) throws IOException {
        database.write(connection->{try (var sql=connection.createStatement()) {
            sql.execute("CREATE TRIGGER reject_pen BEFORE INSERT ON animal_pens BEGIN SELECT RAISE(ABORT,'fixture'); END");
        }});
        final var plans=new VillagerAnimalPenPlans(new VillagerAnimalPenStore(database),this.sites,key->(x,z)->false,
            village->"minecraft:plains",Logger.getLogger("test"));
        plans.tick(1,VillagerResidentViews.capture(1,this.farmer));
        assertTrue(plans.lastCheck("village-a").startsWith("tick=1 plan_save_failed"));
        assertTrue(plans.all().isEmpty());
        assertTrue(new VillagerAnimalPenStore(database).load().isEmpty());
    }

    @Test
    void incompleteCaptureAndVillageWithoutFarmerClaimNoLandOrOtherProfessions(final VillagerDatabase database) {
        final var plans=new VillagerAnimalPenPlans(new VillagerAnimalPenStore(database),this.sites,key->{ throw new AssertionError("no candidate read"); },
            village->"minecraft:plains",Logger.getLogger("test"));
        plans.tick(1,VillagerResidentCapture.incomplete(1));
        final var forester=VillagerResidentViews.view(this.world,0,"forester",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        plans.tick(101,VillagerResidentViews.capture(101,forester));
        assertEquals(0,this.surfaceReads);
        assertTrue(plans.all().isEmpty());
        assertEquals("tick=101 no_crop_farmer",plans.lastCheck("village-a"));
    }
}
