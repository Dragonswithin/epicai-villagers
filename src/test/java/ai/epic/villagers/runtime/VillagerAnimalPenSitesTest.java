package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

final class VillagerAnimalPenSitesTest {
    private final Map<String,String> blocks=new HashMap<>();
    private final Map<String,Integer> heights=new HashMap<>();
    private final Set<String> unknown=new HashSet<>();
    private final VillagerAnimalPenSites sites=new VillagerAnimalPenSites(new VillagerQuarrySites.Ground() {
        @Override public Optional<Integer> surface(final World world, final int x, final int z) {
            return unknown.contains(x+"/"+z) ? Optional.empty() : Optional.of(heights.getOrDefault(x+"/"+z,63));
        }
        @Override public Optional<String> key(final World world, final int x, final int y, final int z) {
            return unknown.contains(x+"/"+z) ? Optional.empty()
                : Optional.of(blocks.getOrDefault(x+"/"+y+"/"+z,y==63 ? "minecraft:grass_block" : "minecraft:air"));
        }
    });

    private Optional<VillagerAnimalPenLayout.Site> candidate() { return this.sites.candidate(null,0,0,64,(x,z)->false).site(); }

    @Test
    void enclosureHasOneReachableGateAndNoMaterialInventedForItsInterior() {
        final var site=this.candidate().orElseThrow();
        assertEquals(49,site.footprint().size());
        assertEquals(24,site.perimeter().size());
        assertEquals(23,site.perimeter().stream().filter(block->block.part()==VillagerAnimalPenLayout.Part.FENCE).count());
        assertEquals(1,site.perimeter().stream().filter(block->block.part()==VillagerAnimalPenLayout.Part.GATE).count());
        assertEquals(24,new HashSet<>(site.perimeter()).size());
        final var gate=site.perimeter().stream().filter(block->block.part()==VillagerAnimalPenLayout.Part.GATE).findFirst().orElseThrow();
        assertEquals(site.insideGate().x(),gate.x());
        assertEquals(site.outsideGate().x(),gate.x());
        assertEquals(gate.z()+1,site.insideGate().z());
        assertEquals(gate.z()-1,site.outsideGate().z());
        assertTrue(site.contains(site.insideGate().x(),site.insideGate().z()));
        assertFalse(site.contains(site.outsideGate().x(),site.outsideGate().z()));
        for (int x=0;x<7;x++) {
            for (int z=0;z<7;z++) {
                final int atX=x,atZ=z;
                assertEquals(x==0 || x==6 || z==0 || z==6,site.perimeter().stream().anyMatch(block->block.x()==atX && block.z()==atZ));
            }
        }
        assertThrows(UnsupportedOperationException.class,()->site.perimeter().clear());
    }

    @Test void mountEnclosureUsesTwoRealGatesAndRequiresBothApproachesAndThirdBodyCell() {
        final var selected=this.sites.candidate(null,0,0,64,(x,z)->false,true).site().orElseThrow();
        assertEquals(22,selected.perimeter(true).stream().filter(block->block.part()==VillagerAnimalPenLayout.Part.FENCE).count());
        assertEquals(2,selected.perimeter(true).stream().filter(block->block.part()==VillagerAnimalPenLayout.Part.GATE).count());
        assertTrue(this.sites.candidate(null,0,0,64,(x,z)->x==4 && z==-1,true).site().isEmpty());
        this.blocks.put("4/66/-1","minecraft:oak_leaves");
        assertTrue(this.sites.candidate(null,0,0,64,(x,z)->false,true).site().isEmpty());
        assertTrue(this.candidate().isPresent(),"ordinary farm footprints keep their original two-cell clearance");
        this.blocks.clear();this.heights.put("4/-1",62);
        assertTrue(this.sites.candidate(null,0,0,64,(x,z)->false,true).site().isEmpty());
    }

    @Test
    void entireInteriorAndOutsideEntranceRespectOtherOwnersReservations() {
        assertTrue(this.sites.candidate(null,0,0,64,(x,z)->x==3 && z==3).site().isEmpty(),"a reserved interior is not free land");
        assertTrue(this.sites.candidate(null,0,0,64,(x,z)->x==3 && z==-1).site().isEmpty(),"gate entrance is protected too");
        this.unknown.add("3/-1");
        assertTrue(this.candidate().isEmpty(),"an unloaded approach is not known ground");
        this.unknown.clear();
        this.unknown.add("3/3");
        assertTrue(this.candidate().isEmpty(),"unknown interior is not assumed safe or flattened");
    }

    @Test
    void waitsForLevelDryGroundAndStandingClearanceWithoutWorldMutation() {
        this.blocks.put("2/64/2","minecraft:short_grass");
        assertTrue(this.candidate().isPresent(),"ordinary grass may remain inside; perimeter plants need normal clearing later");
        this.blocks.put("2/64/2","minecraft:water");
        assertTrue(this.candidate().isEmpty());
        this.blocks.put("2/64/2","minecraft:wither_rose");
        assertTrue(this.candidate().isEmpty(),"non-colliding hazards are not ordinary clear ground");
        this.blocks.put("2/64/2","minecraft:air");
        this.blocks.put("2/65/2","minecraft:oak_leaves");
        assertTrue(this.candidate().isEmpty(),"head clearance matters throughout the enclosure");
        this.blocks.clear();
        this.heights.put("2/2",64);
        assertTrue(this.candidate().isEmpty(),"no implicit levelling or filling");
    }

    @Test
    void actualFirstVetoSeparatesUnknownTerrainFromObstructionAndReservations() {
        this.unknown.add("3/3");
        assertEquals("surface_unavailable at=3,3",this.sites.candidate(null,0,0,64,(x,z)->false).detail());
        this.unknown.clear();
        this.blocks.put("2/64/2","minecraft:water");
        assertEquals("feet_blocked at=2,2 y=64 block=minecraft:water",this.sites.candidate(null,0,0,64,(x,z)->false).detail());
        this.blocks.clear();
        this.blocks.put("2/65/2","minecraft:oak_leaves");
        assertEquals("head_blocked at=2,2 y=65 block=minecraft:oak_leaves",this.sites.candidate(null,0,0,64,(x,z)->false).detail());
        this.blocks.clear();
        this.blocks.put("2/63/2","minecraft:stone");
        assertEquals("support_not_soil at=2,2 y=63 block=minecraft:stone",this.sites.candidate(null,0,0,64,(x,z)->false).detail());
        this.blocks.clear();
        this.heights.put("2/2",62);
        assertEquals("uneven_ground at=2,2 surfaceY=62 expectedY=63",this.sites.candidate(null,0,0,64,(x,z)->false).detail());
        this.heights.clear();
        assertEquals("reserved_land at=3,-1",this.sites.candidate(null,0,0,64,(x,z)->x==3 && z==-1).detail());
        assertTrue(this.sites.candidate(null,0,0,51,(x,z)->false).detail().startsWith("outside_height_band"));
    }

    @Test
    void usesActualMeanHeightBandIncludingTheGateApproach() {
        assertTrue(this.sites.candidate(null,0,0,52,(x,z)->false).site().isPresent());
        assertTrue(this.sites.candidate(null,0,0,51.99,(x,z)->false).site().isEmpty());
        this.blocks.put("3/63/-1","minecraft:farmland");
        assertTrue(this.candidate().isEmpty(),"an existing cultivated approach is not pen construction land");
        assertEquals("minecraft:farmland",this.blocks.get("3/63/-1"),"selection changes no blocks");
    }
}
