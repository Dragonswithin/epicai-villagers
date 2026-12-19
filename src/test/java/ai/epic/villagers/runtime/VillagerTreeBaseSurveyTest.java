package ai.epic.villagers.runtime;

import ai.epic.core.api.world.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class VillagerTreeBaseSurveyTest {
    final UUID world=UUID.randomUUID();final String worldKey="minecraft:overworld";
    final Map<BlockCoordinate,BlockKeyFact> facts=new HashMap<>();
    final List<GroundColumnFact> columns=new ArrayList<>();
    BlockCoordinate at(int x,int y,int z){return new BlockCoordinate(x,y,z);}
    void put(BlockCoordinate cell,String key){facts.put(cell,new BlockKeyFact(cell,GroundReadSource.LIVE,Optional.of(key)));}
    void log(int x,int y,int z,String key){
        var c=at(x,y,z);for(int dx=-1;dx<=1;dx++){for(int dy=-1;dy<=1;dy++){for(int dz=-1;dz<=1;dz++){
            var n=at(x+dx,y+dy,z+dz);facts.putIfAbsent(n,new BlockKeyFact(n,GroundReadSource.LIVE,Optional.of("minecraft:air")));
        }}}put(c,key);
    }
    void trunk(int x,int z,int base,int height,String key){for(int y=base;y<base+height;y++){log(x,y,z,key);}put(at(x,base-1,z),"minecraft:grass_block");
        columns.add(new GroundColumnFact(x,z,GroundReadSource.LIVE,OptionalInt.of(base-1),Optional.of("minecraft:grass_block"),GroundFluid.NONE,OptionalInt.empty(),Optional.of(new GroundTrunk(key,base,base+height-1,true))));}
    VillagerTreeBaseSurvey.Topology read(int x,int y,int z){return VillagerTreeBaseSurvey.analyze(world,worldKey,at(x,y,z),facts,columns);}
    @Test void tallBranchedTreeHasNoHeightOrGuildsRadiusTruncation(){
        trunk(0,0,64,80,"minecraft:cherry_log");for(int x=1;x<=18;x++){log(x,130,0,"minecraft:cherry_log");}
        var tree=read(0,100,0);assertEquals(98,tree.logs().size());assertEquals(1,tree.roots().size());assertTrue(tree.completeLoaded());assertTrue(tree.canopyHint());assertFalse(tree.ambiguousRoots());
        assertEquals(world,tree.world());assertEquals(worldKey,tree.worldKey());
    }
    @Test void twoByTwoSupportedGiantIsOneGeometricRootCluster(){
        for(int x=0;x<=1;x++){for(int z=0;z<=1;z++){trunk(x,z,64,12,"minecraft:dark_oak_log");}}
        log(2,72,0,"minecraft:dark_oak_log");var tree=read(0,64,0);
        assertTrue(tree.completeLoaded());assertEquals(1,tree.roots().size());assertEquals(4,tree.roots().getFirst().bases().size());
        assertEquals(VillagerTreeBaseSurvey.Shape.TWO_BY_TWO,tree.roots().getFirst().shape());
    }
    @Test void touchingNaturalTreesRemainMultipleRootsEvenWithOneCompleteCanopyComponent(){
        trunk(0,0,64,6,"minecraft:oak_log");trunk(3,0,64,6,"minecraft:oak_log");log(1,68,0,"minecraft:oak_log");log(2,68,0,"minecraft:oak_log");
        var tree=read(0,64,0);assertTrue(tree.completeLoaded());assertTrue(tree.canopyHint());assertEquals(2,tree.roots().size());assertTrue(tree.ambiguousRoots());
    }
    @Test void adjacentSinglesAreExplicitlyAmbiguousInsteadOfBeingCalledOneBiologicalTree(){
        trunk(0,0,64,5,"minecraft:oak_log");trunk(1,0,64,5,"minecraft:oak_log");
        var tree=read(0,64,0);assertEquals(VillagerTreeBaseSurvey.Shape.AMBIGUOUS_ADJACENT,tree.roots().getFirst().shape());assertTrue(tree.ambiguousRoots());
    }
    @Test void incompletePageDoesNotTurnTheKnownLowerTrunkIntoACompleteShortTree(){
        trunk(0,0,64,40,"minecraft:spruce_log");var missing=at(0,90,0);facts.remove(missing);
        var tree=read(0,64,0);assertFalse(tree.completeLoaded());assertTrue(tree.missing().contains(missing));assertTrue(tree.logs().size()<40);
        put(missing,"minecraft:spruce_log");assertEquals(40,read(0,64,0).logs().size());assertTrue(read(0,64,0).completeLoaded());
    }
    @Test void savedFactsAndMismatchedCellsNeverBecomeLoadedOrAbsent(){
        trunk(0,0,64,5,"minecraft:acacia_log");var cell=at(0,65,0);
        facts.put(cell,new BlockKeyFact(cell,GroundReadSource.DISK,Optional.of("minecraft:acacia_log")));
        var tree=read(0,64,0);assertFalse(tree.completeLoaded());assertTrue(tree.savedOnly().contains(cell));assertEquals(5,tree.logs().size());
        facts.put(cell,new BlockKeyFact(at(9,9,9),GroundReadSource.LIVE,Optional.of("minecraft:air")));
        assertTrue(read(0,64,0).missing().contains(cell));
    }
    @Test void seedDiscoveryAcceptsAllNativeLogFamiliesAndTruncatedGroundWalks(){
        for(var key:List.of("minecraft:acacia_log","minecraft:mangrove_log","minecraft:poplar_log","minecraft:pale_oak_log","minecraft:crimson_stem","minecraft:warped_stem")){
            var fact=new GroundColumnFact(0,0,GroundReadSource.DISK,OptionalInt.empty(),Optional.empty(),GroundFluid.NONE,OptionalInt.empty(),Optional.of(new GroundTrunk(key,100,180,false)));
            assertEquals(Set.of(at(0,180,0)),VillagerTreeBaseSurvey.seeds(List.of(fact)));
        }
        assertFalse(VillagerTreeBaseSurvey.log("minecraft:stripped_oak_log"));assertFalse(VillagerTreeBaseSurvey.log("minecraft:oak_planks"));
    }
    @Test void clearStandNeedsActualLoadedAirHeadroomAndDrySupport(){
        trunk(0,0,64,12,"minecraft:jungle_log");for(var c:VillagerTreeBaseSurvey.cardinal(at(0,64,0))){put(at(c.x(),63,c.z()),"minecraft:dirt");}
        var root=read(0,64,0).roots().getFirst();assertEquals(4,VillagerTreeBaseSurvey.stands(root,facts).size());
        put(at(1,65,0),"minecraft:oak_leaves");put(at(-1,64,0),"minecraft:water");
        facts.put(at(0,64,1),new BlockKeyFact(at(0,64,1),GroundReadSource.DISK,Optional.of("minecraft:air")));
        assertEquals(Set.of(at(0,64,-1)),VillagerTreeBaseSurvey.stands(root,facts));
    }
    @Test void canopyNearLogPillarIsNotAProtectionOrBranchOwnershipCertificate(){
        trunk(0,0,64,5,"minecraft:oak_log");trunk(2,0,64,9,"minecraft:oak_log");log(1,67,0,"minecraft:oak_log");
        var tree=read(0,64,0);assertTrue(tree.canopyHint());assertEquals(2,tree.roots().size());assertTrue(tree.ambiguousRoots());
        assertThrows(UnsupportedOperationException.class,()->tree.logs().clear());
    }
    @Test void mangroveAboveBranchingRootsIsACandidateWithExplicitSoilAttributionUnknown(){
        trunk(0,0,66,12,"minecraft:mangrove_log");put(at(0,65,0),"minecraft:mangrove_roots");
        var tree=read(0,66,0);assertEquals(1,tree.roots().size());assertEquals(Set.of(at(0,66,0)),tree.rootSupportUnknown());assertTrue(tree.ambiguousRoots());
    }
}
