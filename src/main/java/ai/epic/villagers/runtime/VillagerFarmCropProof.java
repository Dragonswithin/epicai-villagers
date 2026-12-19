package ai.epic.villagers.runtime;

import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.plan.VillagerPlanBlocks;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.bukkit.World;

/** Bounded operator invocation of the production chooser on actual saved plots and live crop input. */
final class VillagerFarmCropProof {
    record Context(VillagerFarmPlotStore.Plot plot, String frame, Set<String> alsoFrame, boolean dry) { }
    @FunctionalInterface interface Chooser {
        Optional<VillagerFarmPlotSteps.Step> next(World world, Context context, VillagerFarmLayout.Cell cell);
    }
    private static final Pattern AGE=Pattern.compile("(?:\\[|,)age=(\\d+)(?:,|])");
    private final VillagerFarmPlotSteps.Cells cells;
    private final Chooser chooser;
    VillagerFarmCropProof(final VillagerFarmPlotSteps.Cells cells, final Chooser chooser) {
        this.cells=cells; this.chooser=chooser;
    }

    List<String> inspect(final World world, final List<Context> contexts, final long tick) {
        int checked=0,unknown=0,young=0;
        for (var context:contexts.stream().sorted(Comparator.comparing(value->value.plot().built())).limit(4).toList()) {
            final var site=context.plot().site();
            for (var cell:VillagerFarmLayout.cells(site.minX(),site.minZ(),site.size())) {
                if (cell.role()!=VillagerFarmLayout.Role.SOIL && !(context.dry() && cell.role()==VillagerFarmLayout.Role.WATER)) { continue; }
                checked++;
                final List<Optional<String>> before=this.column(world,cell,site.level());
                if (before.stream().anyMatch(Optional::isEmpty)) { unknown++; continue; }
                final String crop=before.get(2).orElseThrow();
                final var kind=VillagerCropKind.forBlock(VillagerPlanBlocks.key(crop));
                if (kind.isEmpty()) { continue; }
                final var age=AGE.matcher(crop);
                if (!age.find() || Integer.parseInt(age.group(1))>=kind.orElseThrow().matureAge()) { continue; }
                young++;
                if (!VillagerPlanBlocks.key(before.get(1).orElseThrow()).equals(VillagerCropKind.FARMLAND)
                    || !VillagerPlanBlocks.key(before.get(3).orElseThrow()).equals("minecraft:air")
                    || VillagerPlanBlocks.gone(before.getFirst().orElseThrow())) { continue; }
                final var step=this.chooser.next(world,context,cell);
                final var after=this.column(world,cell,site.level());
                final boolean unchanged=before.equals(after);
                final boolean cropDig=step.filter(value->value.kind()==VillagerFarmPlotSteps.StepKind.DIG
                    && value.x()==cell.x() && value.y()==site.level()+1 && value.z()==cell.z()).isPresent();
                return List.of("Farm crop fixture result="+(unchanged && step.isEmpty() ? "PASS_preserved" : "FAIL_unexpected_step_or_input_changed")+" tick="+tick,
                    "world="+world.getUID()+" site="+site+" actual_built="+context.plot().built()+" role="+cell.role()+" dry="+context.dry(),
                    "cell="+cell.x()+"/"+(site.level()+1)+"/"+cell.z()+" actual_column_below_to_overhead="+before.stream().map(Optional::orElseThrow).toList(),
                    "production_step="+step.map(Object::toString).orElse("none")+" crop_dig="+cropDig+" unchanged="+unchanged+"; explicit chooser call only, no world/worker/metadata mutation or autonomous-work claim");
            }
        }
        return List.of("Farm crop fixture result=BLOCKED_no_qualifying_physical_input tick="+tick+" plots_checked="+Math.min(4,contexts.size())
            +" soil_cells_checked="+checked+" unknown_columns="+unknown+" young_crops="+young,
            "Requires actual young native crop on farmland, supported below and clear overhead in saved SOIL/dry-WATER context; no staging or fake facts.");
    }

    private List<Optional<String>> column(final World world, final VillagerFarmLayout.Cell cell, final int level) {
        final List<Optional<String>> facts=new ArrayList<>();
        for (int y=level-1;y<=level+2;y++) { facts.add(this.cells.blockData(world,cell.x(),y,cell.z())); }
        return List.copyOf(facts);
    }
}
