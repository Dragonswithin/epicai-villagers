package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.SurveyedDoorway;
import ai.epic.villagers.VillagerWorldFixture;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

final class VillagerGuestBedFloorsTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Set<VillagerGuestBedFloors.Cell> air = new HashSet<>();
    private boolean known = true;
    private boolean roof = true;
    private boolean support = true;
    private final VillagerGuestBedFloors floors = new VillagerGuestBedFloors(new VillagerGuestBedFloors.Cells() {
        @Override public boolean known(final World world,final VillagerGuestBedFloors.Cell cell) { return VillagerGuestBedFloorsTest.this.known; }
        @Override public boolean straw(final World world, final VillagerGuestBedFloors.Cell cell) { return false; }
        @Override public java.util.Optional<String> airKey(final World world, final VillagerGuestBedFloors.Cell cell) {
            return VillagerGuestBedFloorsTest.this.known && VillagerGuestBedFloorsTest.this.air.contains(cell) ? java.util.Optional.of("minecraft:cave_air") : java.util.Optional.empty();
        }
        @Override public boolean supports(final World world, final VillagerGuestBedFloors.Cell cell) {
            return VillagerGuestBedFloorsTest.this.support && cell.y() == 63;
        }
        @Override public boolean roof(final World world, final VillagerGuestBedFloors.Cell cell) {
            return VillagerGuestBedFloorsTest.this.roof && cell.y() == 67;
        }
    });
    private final VillagerGuestBedFloors.Cell bed = new VillagerGuestBedFloors.Cell(1, 64, 1);

    private WorldPosition at(final int x, final int y, final int z) {
        return new WorldPosition(this.world.worldId(), "minecraft:overworld", x, y, z, 0, 0);
    }

    private SurveyedBuilding house(final int doorX, final int doorZ) {
        return new SurveyedBuilding(List.of(new SurveyedDoorway(this.at(doorX,64,doorZ - 1), this.at(doorX,64,doorZ),
            this.at(doorX,64,doorZ - 2), "minecraft:oak_door", true, List.of())), this.air.size()/2, List.of(), List.of(),
            this.at(0,63,0), this.at(6,68,6), 0, List.of());
    }

    private void room() {
        for (int x=1;x<=5;x++) {
            for (int z=1;z<=5;z++) {
                this.air.add(new VillagerGuestBedFloors.Cell(x,64,z));
                this.air.add(new VillagerGuestBedFloors.Cell(x,65,z));
            }
        }
        this.air.remove(this.bed);
    }

    @Test
    void choosesTwoSupportedRoofedCellsAndPreservesDoorAndPermanentBedAccess() {
        this.room();
        final var site = this.floors.choose(this.world.world(), this.house(3,1), this.bed, Set.of()).orElseThrow();
        assertTrue(this.air.contains(site.foot()));
        assertTrue(this.air.contains(site.head()));
        assertNotEquals(site.foot(), this.bed);
        assertNotEquals(site.head(), this.bed);
        assertNotEquals(new VillagerGuestBedFloors.Cell(3,64,1),site.foot());
        assertNotEquals(new VillagerGuestBedFloors.Cell(3,64,1),site.head());
        assertTrue(site.placedState().contains("part=foot"));
        assertEquals(java.util.Optional.of("minecraft:cave_air"),this.floors.placementAir(this.world.world(),site));
        this.air.remove(new VillagerGuestBedFloors.Cell(site.head().x(),65,site.head().z()));
        assertTrue(this.floors.placementAir(this.world.world(),site).isEmpty(),"recheck both halves before submission");
        this.air.add(new VillagerGuestBedFloors.Cell(site.head().x(),65,site.head().z()));
        final Set<VillagerGuestBedFloors.Cell> reserved = Set.of(site.foot(), site.head());
        final var second = this.floors.choose(this.world.world(), this.house(3,1), this.bed, reserved).orElseThrow();
        assertFalse(reserved.contains(second.foot()));
        assertFalse(reserved.contains(second.head()));
    }

    @Test
    void missingSupportRoofUnknownOrObstructedHeadNeverBecomesAPlace() {
        this.room();
        this.support = false;
        assertTrue(this.floors.choose(this.world.world(), this.house(3,1), this.bed, Set.of()).isEmpty());
        assertTrue(this.floors.lastDecision(this.world.world(),this.bed).contains("SUPPORT_UNCONFIRMED"));
        this.support = true;
        this.roof = false;
        assertTrue(this.floors.choose(this.world.world(), this.house(3,1), this.bed, Set.of()).isEmpty());
        assertTrue(this.floors.lastDecision(this.world.world(),this.bed).contains("ROOF_UNCONFIRMED"));
        this.roof = true;
        this.air.removeIf(cell -> cell.y() == 65);
        assertTrue(this.floors.choose(this.world.world(), this.house(3,1), this.bed, Set.of()).isEmpty());
        assertTrue(this.floors.lastDecision(this.world.world(),this.bed).contains("HEADROOM_UNCONFIRMED"));
        this.air.clear();
        assertTrue(this.floors.choose(this.world.world(), this.house(3,1), this.bed, Set.of()).isEmpty());
    }

    @Test
    void narrowOnlyApproachIsNotFilledByGuestBedding() {
        for (int x=2;x<=5;x++) {
            this.air.add(new VillagerGuestBedFloors.Cell(x,64,1));
            this.air.add(new VillagerGuestBedFloors.Cell(x,65,1));
        }
        assertTrue(this.floors.choose(this.world.world(), this.house(5,1), this.bed, Set.of()).isEmpty());
    }
    @Test
    void aLongBlockedApproachDoesNotStarveALaterValidRoomAcrossBoundedSearchPasses() {
        for (int x=2;x<=45;x++) {
            for (int y=64;y<=65;y++) { this.air.add(new VillagerGuestBedFloors.Cell(x,y,1)); }
        }
        for (int x=40;x<=45;x++) {
            for (int z=1;z<=5;z++) {
                for (int y=64;y<=65;y++) { this.air.add(new VillagerGuestBedFloors.Cell(x,y,z)); }
            }
        }
        final var house=new SurveyedBuilding(List.of(new SurveyedDoorway(this.at(2,64,0),this.at(2,64,1),this.at(2,64,-1),
            "minecraft:oak_door",true,List.of())),this.air.size()/2,List.of(),List.of(),this.at(0,63,0),this.at(46,68,6),0,List.of());
        assertTrue(this.floors.choose(this.world.world(),house,this.bed,Set.of()).isEmpty(),"first bounded window cannot block the corridor");
        java.util.Optional<VillagerGuestBedFloors.Site> found=java.util.Optional.empty();
        for (int pass=0;pass<10 && found.isEmpty();pass++) { found=this.floors.choose(this.world.world(),house,this.bed,Set.of()); }
        assertTrue(found.isPresent(),"later candidate windows eventually reach the valid room");
        assertTrue(found.orElseThrow().foot().x()>=40);
    }

    @Test
    void readingFloorDecisionDoesNotAdvanceABlockedCandidateWindow() {
        this.room();
        this.support=false;
        assertTrue(this.floors.choose(this.world.world(),this.house(3,1),this.bed,Set.of()).isEmpty());
        final String actual=this.floors.lastDecision(this.world.world(),this.bed);
        assertTrue(actual.startsWith("no_clear_same_level_door"),actual);
        for (int read=0;read<5;read++) { assertEquals(actual,this.floors.lastDecision(this.world.world(),this.bed)); }
    }

    @Test
    void anUnreadFloorIsReportedAsUnknownRatherThanAKnownRoomWithNoSpace() {
        this.room();
        this.known=false;
        assertTrue(this.floors.choose(this.world.world(),this.house(3,1),this.bed,Set.of()).isEmpty());
        final String unknown=this.floors.lastDecision(this.world.world(),this.bed);
        assertTrue(unknown.matches(".*unknown_columns=[1-9][0-9]*.*"),unknown);
        this.known=true;
        this.support=false;
        assertTrue(this.floors.choose(this.world.world(),this.house(3,1),this.bed,Set.of()).isEmpty());
        assertTrue(this.floors.lastDecision(this.world.world(),this.bed).contains("unknown_columns=0"));
    }

    @Test
    void marcusCapturedSixCellRoomHasARealPairBesideButNotAcrossItsDoorPath() {
        // Operator native-marcus-interior11.json, all live/cache matching; report confirms these six clear floor cells.
        final Set<VillagerGuestBedFloors.Cell> clear=Set.of(new VillagerGuestBedFloors.Cell(810,71,560),
            new VillagerGuestBedFloors.Cell(810,71,561),new VillagerGuestBedFloors.Cell(810,71,562),
            new VillagerGuestBedFloors.Cell(811,71,561),new VillagerGuestBedFloors.Cell(811,71,562),
            new VillagerGuestBedFloors.Cell(812,71,561));
        final var floor=new VillagerGuestBedFloors(new VillagerGuestBedFloors.Cells() {
            @Override public boolean known(final World world,final VillagerGuestBedFloors.Cell cell) { return true; }
            @Override public java.util.Optional<String> airKey(final World world,final VillagerGuestBedFloors.Cell cell) {
                return clear.contains(cell) || cell.y()==72 && clear.contains(new VillagerGuestBedFloors.Cell(cell.x(),71,cell.z()))
                    ? java.util.Optional.of("minecraft:air") : java.util.Optional.empty();
            }
            @Override public boolean supports(final World world,final VillagerGuestBedFloors.Cell cell) { return cell.y()==70; }
            @Override public boolean roof(final World world,final VillagerGuestBedFloors.Cell cell) { return cell.y()==75; }
            @Override public boolean straw(final World world,final VillagerGuestBedFloors.Cell cell) { return false; }
        });
        final var door=new VillagerGuestBedFloors.Cell(810,71,561);
        final var house=new SurveyedBuilding(List.of(new SurveyedDoorway(this.at(809,71,561),this.at(810,71,561),
            this.at(808,71,561),"minecraft:oak_door",true,List.of())),6,List.of(),List.of(),
            this.at(809,70,559),this.at(813,76,563),0,List.of());
        final var site=floor.choose(this.world.world(),house,new VillagerGuestBedFloors.Cell(812,71,560),Set.of()).orElseThrow();
        assertEquals(Set.of(new VillagerGuestBedFloors.Cell(810,71,562),new VillagerGuestBedFloors.Cell(811,71,562)),Set.of(site.foot(),site.head()));
        assertNotEquals(door,site.foot());
        assertNotEquals(door,site.head());
        assertTrue(site.foot().distance(door)==1 || site.head().distance(door)==1,"only the blanket neighboring-cell buffer rejected this pair");
        final Set<VillagerGuestBedFloors.Cell> remaining=new HashSet<>(clear);
        remaining.remove(site.foot()); remaining.remove(site.head());
        assertEquals(Set.of(new VillagerGuestBedFloors.Cell(810,71,560),door,
            new VillagerGuestBedFloors.Cell(811,71,561),new VillagerGuestBedFloors.Cell(812,71,561)),remaining,
            "door→centre→ordinary bed approach remains clear; the other cell still joins at the door");
    }

}
