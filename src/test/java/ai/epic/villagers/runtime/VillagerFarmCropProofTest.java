package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.farm.VillagerFarmSites;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

final class VillagerFarmCropProofTest {
    private final VillagerWorldFixture world=new VillagerWorldFixture();
    private final Map<String,String> blocks=new HashMap<>(Map.of("1/62/1","minecraft:dirt","1/63/1","minecraft:farmland[moisture=7]",
        "1/64/1","minecraft:wheat[age=2]"));
    private final VillagerFarmPlotSteps.Cells cells=new VillagerFarmPlotSteps.Cells() {
        @Override public Optional<String> blockData(final World world,final int x,final int y,final int z) {
            return Optional.of(blocks.getOrDefault(x+"/"+y+"/"+z,"minecraft:air"));
        }
        @Override public Optional<Integer> topY(final World world,final int x,final int z) { return Optional.of(63); }
    };
    private VillagerFarmCropProof.Context context(final boolean built) {
        return new VillagerFarmCropProof.Context(new VillagerFarmPlotStore.Plot(new VillagerFarmSites.Site(0,0,63,VillagerFarmLayout.Size.SMALL),
            "minecraft:wheat",built),"minecraft:oak_log",Set.of(),false);
    }
    private VillagerFarmCropProof proof() {
        final var steps=new VillagerFarmPlotSteps(this.cells,new VillagerFarWater(this.cells,Logger.getAnonymousLogger()));
        return new VillagerFarmCropProof(this.cells,(world,context,cell)->steps.next(world,context.plot().site().level(),cell,
            context.frame(),context.alsoFrame(),context.plot().site(),context.dry()));
    }
    private List<String> inspect() { return this.proof().inspect(this.world.world(),List.of(this.context(false)),123); }

    @Test void actualYoungCropPassesOnlyThroughTheProductionChooserWithoutWorldChange() {
        final var before=Map.copyOf(this.blocks);
        final var report=this.inspect();
        assertTrue(report.getFirst().contains("PASS_preserved"));
        assertTrue(report.get(1).contains("actual_built=false"));
        assertTrue(report.get(3).contains("production_step=none crop_dig=false unchanged=true"));
        assertEquals(before,this.blocks);
    }
    @Test void completedPlotStatusRemainsExplicitRatherThanPretendingItIsUnfinished() {
        final var report=this.proof().inspect(this.world.world(),List.of(this.context(true)),123);
        assertTrue(report.getFirst().contains("PASS_preserved"));
        assertTrue(report.get(1).contains("actual_built=true"));
        assertTrue(report.get(3).contains("no world/worker/metadata mutation or autonomous-work claim"));
    }
    @Test void missingRipeUnsupportedOrObstructedInputCannotBeAFalsePass() {
        final var original=Map.copyOf(this.blocks);
        for (var change:List.of(Map.entry("1/64/1","minecraft:air"),Map.entry("1/64/1","minecraft:wheat[age=7]"),
            Map.entry("1/63/1","minecraft:dirt"),Map.entry("1/62/1","minecraft:air"),Map.entry("1/65/1","minecraft:stone"))) {
            this.blocks.clear(); this.blocks.putAll(original); this.blocks.put(change.getKey(),change.getValue());
            assertTrue(this.inspect().getFirst().contains("BLOCKED_no_qualifying_physical_input"),change.toString());
        }
    }
    @Test void originalDestructiveChooserWouldFailTheLiveFixtureRatherThanBecomeProof() {
        final var proof=new VillagerFarmCropProof(this.cells,(world,context,cell)->Optional.of(
            VillagerFarmPlotSteps.Step.dig(cell.x(),context.plot().site().level()+1,cell.z(),"minecraft:wheat")));
        final var report=proof.inspect(this.world.world(),List.of(this.context(false)),123);
        assertTrue(report.getFirst().contains("FAIL_unexpected_step"));
        assertTrue(report.get(3).contains("crop_dig=true"));
    }
    @Test void cropOnAFrameCellIsNotAnEligibleSoilProof() {
        this.blocks.put("1/64/1","minecraft:air");
        this.blocks.put("0/62/0","minecraft:dirt"); this.blocks.put("0/63/0","minecraft:farmland[moisture=7]");
        this.blocks.put("0/64/0","minecraft:wheat[age=1]");
        assertTrue(this.inspect().getFirst().contains("BLOCKED_no_qualifying_physical_input"));
    }
    @Test void unknownColumnDoesNotBecomeSyntheticAirOrCropEvidence() {
        final var unknown=new VillagerFarmPlotSteps.Cells() {
            @Override public Optional<String> blockData(final World world,final int x,final int y,final int z) { return Optional.empty(); }
            @Override public Optional<Integer> topY(final World world,final int x,final int z) { return Optional.empty(); }
        };
        final var proof=new VillagerFarmCropProof(unknown,(world,context,cell)->{ fail("no chooser call without physical input"); return Optional.empty(); });
        assertTrue(proof.inspect(this.world.world(),List.of(this.context(false)),123).getFirst().contains("BLOCKED_no_qualifying_physical_input"));
    }
}
