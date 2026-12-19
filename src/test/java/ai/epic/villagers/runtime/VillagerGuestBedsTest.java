package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.control.BedSnapshot;
import ai.epic.core.api.world.BlockSide;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ai.epic.villagers.storage.VillagerTestDatabase.class)
final class VillagerGuestBedsTest {
    private final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    private final VillagerWorldFixture world=new VillagerWorldFixture();
    private final VillagerResidentView host=VillagerResidentViews.view(this.world,1,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    private final VillagerResidentView guest=VillagerResidentViews.view(this.world,9,"forester",VillagerScheduleKind.STANDARD,VillagerDailyPhase.SLEEPING,false);
    private final VillagerResidentView second=VillagerResidentViews.view(this.world,12,"miner",VillagerScheduleKind.STANDARD,VillagerDailyPhase.SLEEPING,false);
    private final Set<java.util.UUID> known=new HashSet<>(Set.of(this.host.resident().identityId(),this.guest.resident().identityId(),this.second.resident().identityId()));
    private final Set<VillagerGuestBedFloors.Cell> nativeCells=new HashSet<>();
    private final VillagerGuestBedFloors floors=new VillagerGuestBedFloors(new VillagerGuestBedFloors.Cells() {
        @Override public boolean known(final World world,final VillagerGuestBedFloors.Cell cell) { return true; }
        @Override public java.util.Optional<String> airKey(final World world,final VillagerGuestBedFloors.Cell cell) {
            return (cell.y()==64 || cell.y()==65) && cell.x()>=0 && cell.x()<=5 && cell.z()>=0 && cell.z()<=5
                && !(cell.y()==64 && cell.z()==0 && (cell.x()==1 || cell.x()==2)) && !VillagerGuestBedsTest.this.nativeCells.contains(cell) ? Optional.of("minecraft:cave_air") : Optional.empty();
        }
        @Override public boolean supports(final World world,final VillagerGuestBedFloors.Cell cell) { return cell.y()==63; }
        @Override public boolean roof(final World world,final VillagerGuestBedFloors.Cell cell) { return cell.y()==67; }
        @Override public boolean straw(final World world,final VillagerGuestBedFloors.Cell cell) { return VillagerGuestBedsTest.this.nativeCells.contains(cell); }
    });
    private VillagerGatherBuildings buildings;

    private VillagerResidentCapture capture(final long tick) { return VillagerResidentViews.capture(tick,this.host,this.guest,this.second); }
    private VillagerGuestBeds beds(final VillagerDatabase database) {
        if (this.buildings==null) {
            this.buildings=new VillagerGatherBuildings(this.core.survey,Logger.getLogger("test"));
            this.buildings.tick(1,this.capture(1));
            this.core.survey.complete(this.core.survey.last(),List.of(VillagerGatherBuildingsTest.building(0,1,12,2,true,true)),0);
            this.buildings.tick(2,this.capture(2));
        }
        return new VillagerGuestBeds(new VillagerGuestBedStore(database),this.core.control,this.core.inventory,this.core.worldActions,
            this.buildings,this.floors,() -> Set.copyOf(this.known),actor -> { },Instant::now,Logger.getLogger("test"));
    }
    private void tick(final VillagerGuestBeds beds,final long tick) { beds.tick(tick,this.capture(tick),Set.of(),Set.of()); }
    private WorldPosition at(final VillagerGuestBedFloors.Cell cell) {
        return new WorldPosition(this.world.worldId(),"minecraft:overworld",cell.x(),cell.y(),cell.z(),0,0);
    }
    private BedSnapshot nativeBed(final VillagerGuestBedFloors.Site site,final boolean occupied) {
        return new BedSnapshot(this.at(site.head()),this.at(site.foot()),site.facing(),"minecraft:straw_bed",occupied,64.125,.125,false,true,10);
    }
    private VillagerDailyRhythmCoordinator.GuestPlace place() {
        return new VillagerDailyRhythmCoordinator.GuestPlace(this.world.location(2.5,64,3.5),"host house");
    }
    private VillagerGuestBedFloors.Site commitPlacement() {
        final var request=this.core.worldActions.last();
        final BlockSide facing=java.util.Arrays.stream(BlockSide.values()).filter(side -> request.placedState().orElseThrow()
            .contains("facing="+side.name().toLowerCase(java.util.Locale.ROOT))).findFirst().orElseThrow();
        final var site=new VillagerGuestBedFloors.Site(new VillagerGuestBedFloors.Cell((int)Math.floor(request.target().x()),
            (int)Math.floor(request.target().y()),(int)Math.floor(request.target().z())),facing);
        this.nativeCells.add(site.foot()); this.nativeCells.add(site.head());
        this.core.control.bed(this.nativeBed(site,false));
        this.core.inventory.carry(this.host.actorId(),"minecraft:straw_bed",3);
        this.core.worldActions.receipts.put(request.requestId(),new WorldActionReceipt(request.requestId(),request.actorId(),request.kind(),
            request.target(),"minecraft:air","minecraft:straw_bed",Map.of(VillagerGuestBedCrafting.STRAW_BED,-1),"fixture",Instant.now()));
        return site;
    }

    @Test
    void placesOneActualItemAsTwoHalvesAndCustodySurvivesRestart(final VillagerDatabase database) throws IOException {
        final var beds=this.beds(database);
        this.core.inventory.carry(this.host.actorId(),"minecraft:straw_bed",4);
        this.tick(beds,10);
        final var request=this.core.worldActions.last();
        assertEquals("minecraft:cave_air",request.expectedBlockKey(),"compare against the actual loaded air variant");
        assertEquals(2,request.constraints().maximumChangedBlocks());
        assertTrue(request.placedAgainst().isEmpty());
        assertTrue(request.placedState().orElseThrow().contains("part=foot"));
        assertEquals(Optional.empty(),beds.placedSpare(this.host.resident().identityId()));
        final var site=this.commitPlacement();
        this.tick(beds,11);
        assertEquals(Optional.of(true),beds.placedSpare(this.host.resident().identityId()));
        assertTrue(new VillagerGuestBedStore(database).load().getFirst().committed());
        assertEquals(3,this.core.inventory.count(this.host.actorId(),"minecraft:straw_bed"));
        final var restarted=this.beds(database);
        this.tick(restarted,12);
        assertEquals(Optional.of(true),restarted.placedSpare(this.host.resident().identityId()));
        assertEquals(1,this.core.worldActions.submissions.size());
        assertEquals(site,new VillagerGuestBedStore(database).load().getFirst().site());
    }

    @Test
    void guestsShareNoReservationAndNativeOccupiedOrUnknownNeverMeansFree(final VillagerDatabase database) {
        final var beds=this.beds(database);
        this.core.inventory.carry(this.host.actorId(),"minecraft:straw_bed",4);
        this.tick(beds,10);
        final var site=this.commitPlacement();
        this.tick(beds,11);
        final var target=beds.bed(this.guest,this.place()).orElseThrow();
        assertTrue(beds.claim(this.guest.actorId(),target));
        assertTrue(beds.bed(this.second,this.place()).isEmpty());
        assertFalse(beds.claim(this.second.actorId(),target));
        beds.retain(Set.of());
        this.core.control.bed(this.nativeBed(site,true));
        assertTrue(beds.bed(this.second,this.place()).isEmpty());
        this.core.control.bedReadsUnavailable=true;
        this.tick(beds,12);
        assertEquals(Optional.empty(),beds.placedSpare(this.host.resident().identityId()));
        assertTrue(beds.bed(this.second,this.place()).isEmpty());
        assertEquals(1,this.core.worldActions.submissions.size());
    }

    @Test
    void nativeConsumedBedIsNotRefundedOrRecreatedAndHostSpareBecomesMissing(final VillagerDatabase database) throws IOException {
        final var beds=this.beds(database);
        this.core.inventory.carry(this.host.actorId(),"minecraft:straw_bed",4);
        this.tick(beds,10); this.commitPlacement(); this.tick(beds,11);
        this.nativeCells.clear(); this.core.control.bedFacts.clear();
        this.core.inventory.carry(this.host.actorId(),"minecraft:straw_bed",0);
        this.tick(beds,12);
        assertEquals(Optional.of(false),beds.placedSpare(this.host.resident().identityId()));
        assertTrue(new VillagerGuestBedStore(database).load().isEmpty());
        assertEquals(0,this.core.inventory.count(this.host.actorId(),"minecraft:straw_bed"));
        assertEquals(1,this.core.worldActions.submissions.size());
    }

    @Test
    void uncertainPendingIntentOutlastsRestartWithoutSecondPlacement(final VillagerDatabase database) {
        final var beds=this.beds(database);
        this.core.inventory.carry(this.host.actorId(),"minecraft:straw_bed",4);
        this.tick(beds,10);
        final var restarted=this.beds(database);
        this.tick(restarted,1000);
        assertEquals(1,this.core.worldActions.submissions.size());
        assertEquals(Optional.empty(),restarted.placedSpare(this.host.resident().identityId()));
        assertTrue(restarted.activeActorIds().contains(this.host.actorId()));
    }

    @Test
    void failedIntentWriteStartsNoWorldActionAndCreatesNoGoods(final VillagerDatabase database) throws IOException {
        final var beds=this.beds(database);
        database.write(connection -> { try (var statement=connection.createStatement()) {
            statement.execute("CREATE TRIGGER no_guest_bed BEFORE INSERT ON guest_beds BEGIN SELECT RAISE(ABORT,'fixture'); END");
        }});
        this.core.inventory.carry(this.host.actorId(),"minecraft:straw_bed",4);
        this.tick(beds,10);
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(4,this.core.inventory.count(this.host.actorId(),"minecraft:straw_bed"));
        assertTrue(new VillagerGuestBedStore(database).load().isEmpty());
    }
    @Test
    void hostSearchRotatesPastABusyResidentInsteadOfRescanningEveryHouseInOnePass(final VillagerDatabase database) {
        final var beds=this.beds(database);
        final var other=VillagerResidentViews.view(this.world,2,"miner",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        this.core.inventory.carry(this.host.actorId(),"minecraft:straw_bed",4);
        this.core.inventory.carry(other.actorId(),"minecraft:straw_bed",4);
        beds.tick(10,VillagerResidentViews.capture(10,this.host,other),Set.of(),Set.of(this.host.actorId()));
        assertTrue(this.core.worldActions.submissions.isEmpty());
        beds.tick(110,VillagerResidentViews.capture(110,this.host,other),Set.of(),Set.of(this.host.actorId()));
        assertEquals(other.actorId(),this.core.worldActions.last().actorId());
    }

    @Test
    void missingLiveSnapshotKeepsCustodyUnknownAndOnlyRosterRemovalDropsTheOldIdentity(final VillagerDatabase database) throws IOException {
        final var beds=this.beds(database);
        this.core.inventory.carry(this.host.actorId(),"minecraft:straw_bed",4);
        this.tick(beds,10); this.commitPlacement(); this.tick(beds,11);
        beds.observe(VillagerResidentViews.capture(12,this.guest,this.second));
        assertEquals(1,new VillagerGuestBedStore(database).load().size());
        assertTrue(beds.placedSpare(this.host.resident().identityId()).isEmpty(),"missing actor is not absence or verified stock");
        this.tick(beds,13);
        assertEquals(Optional.of(true),beds.placedSpare(this.host.resident().identityId()));
        this.known.remove(this.host.resident().identityId());
        beds.observe(VillagerResidentViews.capture(14,this.guest,this.second));
        assertTrue(new VillagerGuestBedStore(database).load().isEmpty());
        assertFalse(this.nativeCells.isEmpty(),"forgetting ownership never removes physical bedding");
    }

    @Test
    void boundedReportDistinguishesNeverVisitedBusyAndActualSelectionWithoutDrivingWork(final VillagerDatabase database) {
        final var beds=this.beds(database);
        this.core.inventory.carry(this.host.actorId(),"minecraft:straw_bed",4);
        assertTrue(String.join("\n",beds.report(this.host)).contains("last_placement_check=not_checked"));
        beds.tick(10,this.capture(10),Set.of(),Set.of(this.host.actorId()));
        final String busy=String.join("\n",beds.report(this.host));
        assertTrue(busy.contains("carried_available=4 custody=none"),busy);
        assertTrue(busy.contains("tick=10 withheld phase=ACTIVE duty=false busy=true"),busy);
        assertTrue(this.core.worldActions.submissions.isEmpty());
        for (int read=0;read<5;read++) { assertEquals(busy,String.join("\n",beds.report(this.host))); }
        assertTrue(this.core.worldActions.submissions.isEmpty(),"operator reads must not advance selection or submit work");
        beds.tick(110,VillagerResidentViews.capture(110,this.host),Set.of(),Set.of());
        assertEquals(1,this.core.worldActions.submissions.size());
        final String selected=String.join("\n",beds.report(this.host));
        assertTrue(selected.contains("tick=110 placement_submit accepted=true"),selected);
        assertTrue(selected.contains("custody=pending"),selected);
    }

    @Test
    void reportKeepsUnreadStockUnknownInsteadOfCallingItAnEmptyPocket(final VillagerDatabase database) {
        final var beds=this.beds(database);
        this.core.inventory.carry(this.host.actorId(),"minecraft:straw_bed",4);
        this.core.inventory.unreadable.add(this.host.actorId());
        beds.tick(10,this.capture(10),Set.of(),Set.of());
        final String report=String.join("\n",beds.report(this.host));
        assertTrue(report.contains("carried_available=unknown"),report);
        assertTrue(report.contains("carried_stock_unavailable"),report);
        assertTrue(this.core.worldActions.submissions.isEmpty());
    }

}
