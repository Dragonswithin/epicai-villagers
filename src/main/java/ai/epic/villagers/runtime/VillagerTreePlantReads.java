package ai.epic.villagers.runtime;
import ai.epic.core.api.world.*;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.*;
/** Fresh server-thread public soil/target pages for each original planting bill. A phase
 * observation primes the pending native page for one due pass. A missed interval, changed
 * original/world or suspension discards this speculative page before a real check. No new page is sent while
 * {@link #yieldReads} says another reader's block is waited on. */
final class VillagerTreePlantReads {
    private record Pending(BlockKeyReadId id,List<BlockCoordinate> cells){ }
    private final WorldSurveyService world;
    private final Map<UUID,Pending> pending=new HashMap<>();
    private final Map<UUID,Map<BlockCoordinate,BlockKeyFact>> facts=new HashMap<>();
    private final Map<UUID,Long> preparedFor = new HashMap<>();
    /** Whether a resident waits on a block read Core must make first; while it does, no new page is sent. */
    private java.util.function.BooleanSupplier yieldReads = () -> false;
    VillagerTreePlantReads(WorldSurveyService world){this.world=world;}
    /** Holds new pages while another reader's block is waited on (live 2026-12-01 on the test server, Core's diagnostic: two
     * 2-cell replant pages, sent again each pass the moment the last finished, held both of the plugin's block-read
     * slots while Greywell's miner waited on its quarry's next cell). */
    void yieldReads(java.util.function.BooleanSupplier yieldReads){this.yieldReads=Objects.requireNonNull(yieldReads);}
    void prepare(VillagerTreeFellingIntent intent, long due) {
        var previous = preparedFor.get(intent.task());
        if (previous != null && previous + VillagerRuntimeHost.PERIOD_TICKS != due) discard(intent.task());
        read(intent);
        preparedFor.put(intent.task(), due);
    }
    VillagerTreeReplanting.Cells current(VillagerTreeFellingIntent intent, long tick, boolean sameObservation) {
        var due = preparedFor.remove(intent.task());
        if (due != null && (due != tick || !sameObservation)) discard(intent.task());
        return read(intent);
    }
    private void discard(UUID task) {
        pending.remove(task);
        facts.remove(task);
        preparedFor.remove(task);
    }
    VillagerTreeReplanting.Cells read(VillagerTreeFellingIntent intent) {
        try { return readPage(intent); } catch (RuntimeException unavailable) {
            this.pending.remove(intent.task());this.facts.remove(intent.task());
            return new VillagerTreeReplanting.Cells(intent.topology().world(),intent.topology().worldKey(),Map.of());
        }
    }
    private VillagerTreeReplanting.Cells readPage(VillagerTreeFellingIntent intent) {
        var task=intent.task();var read=this.pending.get(task);
        if(read!=null) {
            var result=this.world.blockKeyRead(read.id());
            if(result.value().isEmpty()||result.value().orElseThrow().state()==GroundReadState.FAILED){this.pending.remove(task);this.facts.remove(task);}
            else if(result.value().orElseThrow().state()==GroundReadState.COMPLETE) {
                var page=result.value().orElseThrow();final Map<BlockCoordinate,BlockKeyFact> actual=new HashMap<>();
                for(var fact:page.blocks()){actual.put(fact.cell(),fact);}
                if(page.id().equals(read.id())&&page.blocks().size()==read.cells().size()&&actual.keySet().equals(Set.copyOf(read.cells()))){this.facts.put(task,Map.copyOf(actual));}else{this.facts.remove(task);}
                this.pending.remove(task);
            }
        }
        var answer=new VillagerTreeReplanting.Cells(intent.topology().world(),intent.topology().worldKey(),this.facts.getOrDefault(task,Map.of()));
        if(!this.pending.containsKey(task)&&!this.yieldReads.getAsBoolean()) {
            final Set<BlockCoordinate> cells=new LinkedHashSet<>();for(var target:intent.replant().positions()){cells.add(target);cells.add(VillagerTreeBaseSurvey.offset(target,0,-1,0));}
            if(!cells.isEmpty()) {var batch=List.copyOf(cells);var result=this.world.readBlocks(new BlockKeyReadRequest(VillagerOwnership.PLUGIN_KEY,intent.topology().world(),batch));
                this.facts.remove(task); // A later caller cannot reuse an old page while the next check is pending.
                result.value().ifPresent(id->this.pending.put(task,new Pending(id,batch)));}
        }
        return answer;
    }
    void stop(){this.pending.clear();this.facts.clear();this.preparedFor.clear();}
}
