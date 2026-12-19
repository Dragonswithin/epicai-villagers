package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.villagers.role.VillagerCraftingRecipes;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Tests immutable tree choices, material-specific waits, native verification, retained roots and replant obligations. */
final class VillagerTreeBasePolicyTest {
    private static final Optional<VillagerLogWaits.Demand> ANY_LOG = Optional.of(new VillagerLogWaits.Demand("minecraft:wooden_hoe", List.of()));
    final UUID world=UUID.randomUUID();final String worldKey="minecraft:overworld";
    VillagerTreeBasePolicy.Candidate single(int x,int y,int z,String key){
        var at=new BlockCoordinate(x,y,z);var root=new VillagerTreeBaseSurvey.Root(key,Set.of(at),VillagerTreeBaseSurvey.Shape.SINGLE);
        return new VillagerTreeBasePolicy.Candidate(new VillagerTreeBaseSurvey.Topology(world,worldKey,Set.of(at),List.of(root),Set.of(),Set.of(),Set.of(),true),root);
    }
    VillagerTreeBasePolicy.Choice choose(List<VillagerTreeBasePolicy.Candidate> all,boolean waiting){
        return VillagerTreeBasePolicy.choose(world,worldKey,all,(w,k,c)->VillagerTreeBasePolicy.Protection.FREE,Set.of(),0,64,0,0,0,false,waiting ? ANY_LOG : Optional.empty());
    }
    private static ItemKey item(String path) {
        return new ItemKey("minecraft:" + path);
    }

    private static Optional<VillagerLogWaits.Demand> order(String product, int amount, Map<ItemKey, Integer> carried) {
        var target = item(product);
        var gather = assertInstanceOf(VillagerCraftingRecipes.Gather.class, VillagerCraftingRecipes.plan(target, amount, carried, true));
        return VillagerLogWaits.Demand.from(target, VillagerCrafting.materialWishes(target, gather));
    }

    private VillagerTreeBasePolicy.Choice select(List<VillagerTreeBasePolicy.Candidate> candidates,
        Optional<VillagerLogWaits.Demand> demand, VillagerTreeBasePolicy.ProtectionRead protection,
        Set<VillagerTreeBasePolicy.Key> reserved, boolean logsFull) {
        return VillagerTreeBasePolicy.choose(world, worldKey, candidates, protection, reserved, 0, 64, 0, 0, 0, logsFull, demand);
    }

    @Test void forestReceivesFenceRecipeAlternativesAndAmountsAndPrefersOakForTheSpecificLine() {
        var mixed = order("oak_fence", 33, Map.of());
        var waits = new VillagerLogWaits();
        assertTrue(waits.observe("village", mixed, false, 0).isEmpty());
        var published = waits.observe("village", mixed, false, VillagerLogWaits.WAIT_TICKS);
        var lines = published.orElseThrow().materials();
        assertEquals(2, lines.size());
        assertEquals(List.of(item("oak_log"), item("stripped_oak_log"), item("oak_wood"), item("stripped_oak_wood")), lines.get(0).accepted());
        assertEquals(11, lines.get(0).missing());
        assertEquals(VillagerCraftingRecipes.LOGS, lines.get(1).accepted());
        assertEquals(3, lines.get(1).missing());

        var birch = single(50, 64, 0, "minecraft:birch_log");
        var oak = single(20, 64, 0, "minecraft:oak_log");
        var free = (VillagerTreeBasePolicy.ProtectionRead) (w, k, c) -> VillagerTreeBasePolicy.Protection.FREE;
        var choice = select(List.of(oak, birch), published, free, Set.of(), false);
        assertEquals(oak, choice.chosen().orElseThrow(), "the farther birch cannot supply the eleven oak logs");
        assertEquals(Set.of(birch.key()), choice.retained());
        assertTrue(choice.needsNativeVerification());
        assertEquals(birch, select(List.of(oak, birch), published, free, Set.of(oak.key()), false).chosen().orElseThrow(),
            "an eligible birch still supplies the distinct stick shortage");
        var abundant = List.of(birch, single(1, 64, 0, "minecraft:birch_log"), single(2, 64, 0, "minecraft:birch_log"),
            single(3, 64, 0, "minecraft:spruce_log"), oak);
        assertEquals(oak, select(abundant, published, free, Set.of(), false).chosen().orElseThrow());

        // One oak log's four planks make both the gate's two oak planks and its sticks, so the bill is that one oak
        // log, and a birch cannot supply it.
        var gate = order("oak_fence_gate", 1, Map.of());
        var updated = waits.observe("village", gate, false, VillagerLogWaits.WAIT_TICKS + 1);
        assertEquals(1, updated.orElseThrow().materials().size());
        assertEquals(List.of(item("oak_log"), item("stripped_oak_log"), item("oak_wood"), item("stripped_oak_wood")),
            updated.orElseThrow().materials().getFirst().accepted());
        assertEquals(1, updated.orElseThrow().materials().getFirst().missing());
        assertEquals(updated, waits.observe("village", Optional.empty(), false, VillagerLogWaits.WAIT_TICKS + 2));
        assertEquals(oak, select(List.of(oak, birch), updated, free, Set.of(), false).chosen().orElseThrow());
        assertTrue(waits.observe("village", Optional.empty(), true, VillagerLogWaits.WAIT_TICKS + 3).isEmpty());
    }

    @Test void exactWoodWaitPreservesNearHeightReservationProtectionStockCapAndReplant() {
        var exact = order("oak_fence_gate", 1, Map.of(item("stick"), 4));
        assertEquals(1, exact.orElseThrow().materials().size());
        assertEquals(1, exact.orElseThrow().materials().getFirst().missing());
        var reservedOak = single(10, 64, 0, "minecraft:oak_log");
        var plantedOak = single(20, 64, 0, "minecraft:oak_log");
        var plannedOak = single(30, 64, 0, "minecraft:oak_log");
        var unknownOak = single(40, 64, 0, "minecraft:oak_log");
        var highOak = single(1, 90, 0, "minecraft:oak_log");
        var birch = single(5, 64, 0, "minecraft:birch_log");
        var all = List.of(reservedOak, plantedOak, plannedOak, unknownOak, highOak, birch);
        var protectedRoots = Map.of(plantedOak.root().first(), VillagerTreeBasePolicy.Protection.PLAYER_PLANTED,
            plannedOak.root().first(), VillagerTreeBasePolicy.Protection.PLANNED,
            unknownOak.root().first(), VillagerTreeBasePolicy.Protection.UNKNOWN);
        VillagerTreeBasePolicy.ProtectionRead protection = (w, k, c) -> protectedRoots.getOrDefault(c, VillagerTreeBasePolicy.Protection.FREE);
        var reservation = Set.of(reservedOak.key());
        var waiting = select(all, exact, protection, reservation, false);
        assertTrue(waiting.chosen().isEmpty());
        assertEquals(6, waiting.retained().size());
        assertEquals(Set.of(unknownOak.key()), waiting.unknown());
        assertEquals(Map.ofEntries(
            Map.entry("reserved", 1), Map.entry("reserved_matching", 1),
            Map.entry("planned", 1), Map.entry("planned_matching", 1),
            Map.entry("player_planted", 1), Map.entry("player_planted_matching", 1),
            Map.entry("protection_unknown", 1), Map.entry("protection_unknown_matching", 1),
            Map.entry("eligible", 2), Map.entry("eligible_matching", 1),
            Map.entry("eligible_near", 1), Map.entry("eligible_near_matching", 0)), waiting.screening());

        var abundant = new ArrayList<>(all);
        for (int x = 1; x <= 4; x++) {
            abundant.add(single(50 + x, 64, 0, "minecraft:birch_log"));
        }
        assertEquals(birch, select(abundant, exact, protection, reservation, false).chosen().orElseThrow(),
            "ordinary stock can thin a surplus of near trees");
        var eligibleOak = single(90, 64, 0, "minecraft:oak_log");
        abundant.add(eligibleOak);
        var matched = select(abundant, exact, protection, reservation, false);
        assertEquals(eligibleOak, matched.chosen().orElseThrow());
        assertTrue(matched.retained().containsAll(reservation));
        assertTrue(matched.needsNativeVerification());
        assertTrue(select(abundant, exact, protection, reservation, true).chosen().isEmpty());
        var bill = VillagerTreeBasePolicy.replant(eligibleOak.key(), c -> true);
        assertEquals(Optional.of(item("oak_sapling")), bill.item());
        assertEquals(eligibleOak.root().bases(), bill.positions());
        assertEquals("inside_wall", VillagerTreeBasePolicy.replant(eligibleOak.key(), c -> false).reason());
    }

    @Test void aCoveredRootWaitsBehindAnOpenRootInTheSameTierButRemainsEligible() {
        var open = single(10, 64, 0, "minecraft:oak_log");
        var enclosed = single(30, 64, 0, "minecraft:oak_log");
        var covered = new VillagerTreeBasePolicy.Candidate(enclosed.topology(), enclosed.root(), true);

        assertEquals(open, choose(List.of(open, covered), true).chosen().orElseThrow());
        assertEquals(covered, choose(List.of(covered), true).chosen().orElseThrow());
    }

    @Test void nearHeightTreesAreThinnedBeforeAnEvenCloserFarHeightTree(){
        var all=new ArrayList<VillagerTreeBasePolicy.Candidate>();for(int x=10;x<=50;x+=10){all.add(single(x,64,0,"minecraft:cherry_log"));}
        var outside=single(1,80,0,"minecraft:acacia_log");all.add(outside);var plan=choose(all,false);
        assertEquals(all.getFirst(),plan.chosen().orElseThrow());assertEquals(5,plan.retained().size());assertTrue(plan.retained().contains(outside.key()));assertTrue(plan.needsNativeVerification());
    }
    @Test void floorNeedsARealWaitingLogOrderAndThenGivesOneFartherNearTree(){
        var a=single(10,64,0,"minecraft:oak_log");var b=single(30,64,0,"minecraft:oak_log");
        assertTrue(choose(List.of(a,b),false).chosen().isEmpty());
        var waiting=choose(List.of(a,b),true);assertEquals(b,waiting.chosen().orElseThrow());assertEquals(Set.of(a.key()),waiting.retained());
    }
    @Test void outsideHeightOnlyForWaitingOrderWhenNoNearTreeAvailable(){
        var a=single(1,90,0,"minecraft:spruce_log");var b=single(30,78,0,"minecraft:spruce_log");
        assertTrue(choose(List.of(a,b),false).chosen().isEmpty());assertEquals(b,choose(List.of(a,b),true).chosen().orElseThrow());
    }
    @Test void plannedPlayerPlantedReservedAndUnknownRootsAreRetainedNeverSilentlyFree(){
        var all=new ArrayList<VillagerTreeBasePolicy.Candidate>();for(int x=1;x<=5;x++){all.add(single(x*10,64,0,"minecraft:oak_log"));}
        var result=VillagerTreeBasePolicy.choose(world,worldKey,all,(w,k,c)->c.equals(all.get(0).root().first())?VillagerTreeBasePolicy.Protection.PLANNED:
            c.equals(all.get(1).root().first())?VillagerTreeBasePolicy.Protection.PLAYER_PLANTED:c.equals(all.get(2).root().first())?VillagerTreeBasePolicy.Protection.UNKNOWN:VillagerTreeBasePolicy.Protection.FREE,
            Set.of(all.get(3).key()),0,64,0,0,0,false,ANY_LOG);
        assertEquals(all.get(4),result.chosen().orElseThrow());assertEquals(4,result.retained().size());assertEquals(Set.of(all.get(2).key()),result.unknown());
    }
    @Test void differentRootInSameGraphIsRetainedEvenIfCallerOnlyEnumeratedTheChosenRoot(){
        var a=single(0,64,0,"minecraft:oak_log");var b=single(4,64,0,"minecraft:oak_log");
        var topology=new VillagerTreeBaseSurvey.Topology(world,worldKey,Set.of(a.root().first(),b.root().first()),List.of(a.root(),b.root()),Set.of(),Set.of(),Set.of(),true);
        var selected=new VillagerTreeBasePolicy.Candidate(topology,a.root());var result=choose(List.of(selected),true);
        assertEquals(selected,result.chosen().orElseThrow());assertEquals(Set.of(b.key()),result.retained());assertTrue(result.needsNativeVerification());assertTrue(topology.ambiguousRoots());
    }
    @Test void unknownProtectionAndAmbiguousRootGroupDoNotBecomeAnAllowedWholeComponent(){
        var a=single(0,64,0,"minecraft:oak_log");
        var root=new VillagerTreeBaseSurvey.Root("minecraft:oak_log",Set.of(a.root().first(),new BlockCoordinate(1,64,0)),VillagerTreeBaseSurvey.Shape.AMBIGUOUS_ADJACENT);
        var t=new VillagerTreeBaseSurvey.Topology(world,worldKey,root.bases(),List.of(root),Set.of(),Set.of(),Set.of(),true);
        var result=choose(List.of(new VillagerTreeBasePolicy.Candidate(t,root)),true);assertTrue(result.chosen().isEmpty());assertEquals(1,result.unknown().size());
        var failed=VillagerTreeBasePolicy.choose(world,worldKey,List.of(a),(w,k,c)->{throw new IllegalStateException("protection read failed");},Set.of(),0,64,0,0,0,false,ANY_LOG);
        assertTrue(failed.chosen().isEmpty());assertTrue(failed.unknown().contains(a.key()));
    }
    @Test void immutableTwoByTwoReplantBillNeedsFourActualSaplingsAndWallPermission(){
        var cells=Set.of(new BlockCoordinate(0,64,0),new BlockCoordinate(1,64,0),new BlockCoordinate(0,64,1),new BlockCoordinate(1,64,1));
        var key=new VillagerTreeBasePolicy.Key(world,worldKey,new VillagerTreeBaseSurvey.Root("minecraft:dark_oak_log",cells,VillagerTreeBaseSurvey.Shape.TWO_BY_TWO));
        var bill=VillagerTreeBasePolicy.replant(key,c->true);assertEquals(Optional.of(new ItemKey("minecraft:dark_oak_sapling")),bill.item());assertEquals(cells,bill.positions());
        assertEquals("inside_wall",VillagerTreeBasePolicy.replant(key,c->c.x()!=1).reason());assertTrue(VillagerTreeBasePolicy.replant(key,c->false).positions().isEmpty());
        assertThrows(UnsupportedOperationException.class,()->bill.positions().clear());
    }
    @Test void onePlantedOrUnreadCornerProtectsTheWholeGiantRoot(){
        var cells=Set.of(new BlockCoordinate(0,64,0),new BlockCoordinate(1,64,0),new BlockCoordinate(0,64,1),new BlockCoordinate(1,64,1));
        var root=new VillagerTreeBaseSurvey.Root("minecraft:spruce_log",cells,VillagerTreeBaseSurvey.Shape.TWO_BY_TWO);
        var topology=new VillagerTreeBaseSurvey.Topology(world,worldKey,cells,List.of(root),Set.of(),Set.of(),Set.of(),true);
        var candidate=new VillagerTreeBasePolicy.Candidate(topology,root);
        for(var denied:List.of(VillagerTreeBasePolicy.Protection.PLAYER_PLANTED,VillagerTreeBasePolicy.Protection.PLANNED,VillagerTreeBasePolicy.Protection.UNKNOWN)){
            var result=VillagerTreeBasePolicy.choose(world,worldKey,List.of(candidate),(w,k,c)->c.x()==1&&c.z()==1?denied:VillagerTreeBasePolicy.Protection.FREE,
                Set.of(),0,64,0,0,0,false,ANY_LOG);
            assertTrue(result.chosen().isEmpty());assertTrue(result.retained().contains(candidate.key()));
        }
    }
    @Test void nativeNonClassicSeedsAndMissingFootprintsNeverInventTheWrongPlant(){
        assertEquals(Optional.of(new ItemKey("minecraft:mangrove_propagule")),VillagerTreeBasePolicy.replant(single(0,64,0,"minecraft:mangrove_log").key(),c->true).item());
        assertEquals(Optional.of(new ItemKey("minecraft:poplar_sapling")),VillagerTreeBasePolicy.replant(single(0,64,0,"minecraft:poplar_log").key(),c->true).item());
        assertEquals(Optional.of(new ItemKey("minecraft:warped_fungus")),VillagerTreeBasePolicy.replant(single(0,64,0,"minecraft:warped_stem").key(),c->true).item());
        assertEquals("root_footprint_unknown",VillagerTreeBasePolicy.replant(single(0,64,0,"minecraft:dark_oak_log").key(),c->true).reason());
        assertEquals("seed_unknown",VillagerTreeBasePolicy.replant(single(0,64,0,"minecraft:future_log").key(),c->true).reason());
    }
    @Test void worldUuidKeyMismatchAndLogCapCannotAdmitASeed(){
        var a=single(0,64,0,"minecraft:oak_log");
        assertTrue(VillagerTreeBasePolicy.choose(world,"wrong:key",List.of(a),(w,k,c)->VillagerTreeBasePolicy.Protection.FREE,Set.of(),0,64,0,0,0,false,ANY_LOG).chosen().isEmpty());
        assertTrue(VillagerTreeBasePolicy.choose(UUID.randomUUID(),worldKey,List.of(a),(w,k,c)->VillagerTreeBasePolicy.Protection.FREE,Set.of(),0,64,0,0,0,false,ANY_LOG).chosen().isEmpty());
        assertTrue(VillagerTreeBasePolicy.choose(world,worldKey,List.of(a),(w,k,c)->VillagerTreeBasePolicy.Protection.FREE,Set.of(),0,64,0,0,0,true,ANY_LOG).chosen().isEmpty());
    }
}
