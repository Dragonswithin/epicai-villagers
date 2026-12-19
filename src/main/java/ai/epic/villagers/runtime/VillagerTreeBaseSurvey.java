package ai.epic.villagers.runtime;

import ai.epic.core.api.world.*;
import java.util.*;

/** Replacement candidate topology from public block evidence. No native execution or branch-ownership certificate. */
final class VillagerTreeBaseSurvey {
    enum Shape { SINGLE, TWO_BY_TWO, AMBIGUOUS_ADJACENT }
    record Root(String log,Set<BlockCoordinate> bases,Shape shape) {
        Root {Objects.requireNonNull(log);bases=Set.copyOf(bases);Objects.requireNonNull(shape);if(bases.isEmpty()||!VillagerTreeBaseSurvey.log(log)
            ||shape==Shape.SINGLE&&bases.size()!=1||shape==Shape.TWO_BY_TWO&&bases.size()!=4){throw new IllegalArgumentException("root footprint/material inconsistent");}}
        BlockCoordinate first(){return this.bases.stream().min(ORDER).orElseThrow();}
    }
    record Topology(UUID world,String worldKey,Set<BlockCoordinate> logs,List<Root> roots,Set<BlockCoordinate> rootSupportUnknown,Set<BlockCoordinate> missing,
        Set<BlockCoordinate> savedOnly,boolean canopyHint) {
        Topology {Objects.requireNonNull(world);Objects.requireNonNull(worldKey);if(worldKey.isBlank()){throw new IllegalArgumentException("world key missing");}logs=Set.copyOf(logs);roots=List.copyOf(roots);rootSupportUnknown=Set.copyOf(rootSupportUnknown);missing=Set.copyOf(missing);savedOnly=Set.copyOf(savedOnly);}
        boolean completeLoaded(){return missing.isEmpty()&&savedOnly.isEmpty();}
        boolean ambiguousRoots(){return !rootSupportUnknown.isEmpty()||roots.size()>1||roots.stream().anyMatch(r->r.shape()==Shape.AMBIGUOUS_ADJACENT);}
    }
    static final Comparator<BlockCoordinate> ORDER=Comparator.comparingInt(BlockCoordinate::y).thenComparingInt(BlockCoordinate::x).thenComparingInt(BlockCoordinate::z);
    private static final Set<String> GIANT_FAMILIES=Set.of("minecraft:spruce_log","minecraft:jungle_log","minecraft:dark_oak_log","minecraft:pale_oak_log");
    private VillagerTreeBaseSurvey(){ }

    /** Ground walks are seeds only: their bounded/truncated base and canopy cannot certify a whole tree. */
    static Set<BlockCoordinate> seeds(Collection<GroundColumnFact> columns) {
        final Set<BlockCoordinate> seeds=new HashSet<>();
        for(var c:columns){if(c.source()!=GroundReadSource.UNREAD){c.trunk().filter(t->log(t.logBlock()))
            .ifPresent(t->seeds.add(new BlockCoordinate(c.x(),t.topY(),c.z())));}}
        return Set.copyOf(seeds);
    }

    /** A finite evidence page never truncates a tall/branched tree into a falsely complete result. */
    static Topology analyze(UUID world,String worldKey,BlockCoordinate seed,Map<BlockCoordinate,BlockKeyFact> evidence,Collection<GroundColumnFact> columns) {
        final Set<BlockCoordinate> logs=new HashSet<>(),missing=new HashSet<>(),saved=new HashSet<>();
        final Deque<BlockCoordinate> pending=new ArrayDeque<>();final Set<BlockCoordinate> seen=new HashSet<>();pending.add(seed);
        while(!pending.isEmpty()) {
            var cell=pending.removeFirst();if(!seen.add(cell)){continue;}
            var fact=evidence.get(cell);
            if(fact==null||!fact.cell().equals(cell)||fact.source()==GroundReadSource.UNREAD){missing.add(cell);continue;}
            if(fact.source()!=GroundReadSource.LIVE){saved.add(cell);}
            if(!fact.blockKey().filter(VillagerTreeBaseSurvey::log).isPresent()){continue;}
            logs.add(cell);
            for(int x=-1;x<=1;x++){for(int y=-1;y<=1;y++){for(int z=-1;z<=1;z++){
                if(x!=0||y!=0||z!=0){pending.add(offset(cell,x,y,z));}
            }}}
        }
        final Map<BlockCoordinate,String> anchors=new HashMap<>();final Set<BlockCoordinate> rootSupportUnknown=new HashSet<>();
        for(var cell:logs){
            var below=evidence.get(offset(cell,0,-1,0));
            if (below == null || !below.cell().equals(offset(cell, 0, -1, 0)) || below.source() == GroundReadSource.UNREAD) {
                continue;
            }
            if (below.blockKey().filter(key -> Set.of("minecraft:mangrove_roots", "minecraft:muddy_mangrove_roots").contains(key)).isPresent()) {
                // Keys identify only a possible elevated root. Core independently verifies the
                // connected native support network, soil grounding and additional-root conflicts.
                anchors.put(cell, evidence.get(cell).blockKey().orElseThrow());
                rootSupportUnknown.add(cell);
            } else if (below.blockKey().filter(VillagerTreeBaseSurvey::soil).isPresent()) {
                anchors.put(cell, evidence.get(cell).blockKey().orElseThrow());
            }
        }
        var roots=clusters(anchors,logs,evidence);
        boolean canopy=columns.stream().filter(c->c.source()!=GroundReadSource.UNREAD).anyMatch(c->c.trunk()
            .filter(t->t.naturalLeavesAbove()&&logs.contains(new BlockCoordinate(c.x(),t.topY(),c.z()))
                &&evidence.get(new BlockCoordinate(c.x(),t.topY(),c.z())).blockKey().filter(t.logBlock()::equals).isPresent()).isPresent());
        return new Topology(world,worldKey,logs,roots,rootSupportUnknown,missing,saved,canopy);
    }
    private static List<Root> clusters(Map<BlockCoordinate,String> anchors,Set<BlockCoordinate> logs,Map<BlockCoordinate,BlockKeyFact> facts) {
        final List<Root> result=new ArrayList<>();final Set<BlockCoordinate> seen=new HashSet<>();
        for(var seed:anchors.keySet().stream().sorted(ORDER).toList()) {
            if(!seen.add(seed)){continue;}
            final Set<BlockCoordinate> group=new HashSet<>();final Deque<BlockCoordinate> queue=new ArrayDeque<>();queue.add(seed);
            while(!queue.isEmpty()) {
                var at=queue.removeFirst();group.add(at);
                for(var next:cardinal(at)){
                    if(anchors.get(seed).equals(anchors.get(next))&&seen.add(next)){queue.add(next);}
                }
            }
            Shape shape=group.size()==1?Shape.SINGLE:Shape.AMBIGUOUS_ADJACENT;
            if(group.size()==4&&GIANT_FAMILIES.contains(anchors.get(seed))) {
                int minX=group.stream().mapToInt(BlockCoordinate::x).min().orElseThrow(),maxX=group.stream().mapToInt(BlockCoordinate::x).max().orElseThrow();
                int minZ=group.stream().mapToInt(BlockCoordinate::z).min().orElseThrow(),maxZ=group.stream().mapToInt(BlockCoordinate::z).max().orElseThrow();
                if(maxX-minX==1&&maxZ-minZ==1&&group.stream().allMatch(c->logs.contains(offset(c,0,1,0))
                    &&facts.get(offset(c,0,1,0)).blockKey().filter(anchors.get(seed)::equals).isPresent())){shape=Shape.TWO_BY_TWO;}
            }
            result.add(new Root(anchors.get(seed),group,shape));
        }
        return List.copyOf(result);
    }
    /** Clear dry stand candidates only; Core still certifies actual body/profile reach and support. */
    static Set<BlockCoordinate> stands(Root root,Map<BlockCoordinate,BlockKeyFact> facts) {
        final Set<BlockCoordinate> result=new HashSet<>();
        for(var base:root.bases()){for(var feet:cardinal(base)){
            if(root.bases().contains(feet)){continue;}
            if(live(facts,feet,"minecraft:air","minecraft:cave_air","minecraft:void_air")
                &&live(facts,offset(feet,0,1,0),"minecraft:air","minecraft:cave_air","minecraft:void_air")
                &&live(facts,offset(feet,0,-1,0),"minecraft:dirt","minecraft:grass_block","minecraft:podzol","minecraft:coarse_dirt","minecraft:rooted_dirt","minecraft:mycelium")) {result.add(feet);}
        }}return Set.copyOf(result);
    }
    private static boolean live(Map<BlockCoordinate,BlockKeyFact> facts,BlockCoordinate cell,String... keys) {
        var fact=facts.get(cell);return fact!=null&&fact.cell().equals(cell)&&fact.source()==GroundReadSource.LIVE&&fact.blockKey().filter(Set.of(keys)::contains).isPresent();
    }
    static List<BlockCoordinate> cardinal(BlockCoordinate at){return List.of(offset(at,1,0,0),offset(at,-1,0,0),offset(at,0,0,1),offset(at,0,0,-1));}
    static BlockCoordinate offset(BlockCoordinate at,int x,int y,int z){return new BlockCoordinate(Math.addExact(at.x(),x),Math.addExact(at.y(),y),Math.addExact(at.z(),z));}
    static boolean log(String key){return key.startsWith("minecraft:")&&!key.startsWith("minecraft:stripped_")
        &&(key.endsWith("_log")||Set.of("minecraft:crimson_stem","minecraft:warped_stem").contains(key));}
    static boolean soil(String key){return VillagerTreeColumns.SOIL.contains(key)||Set.of("minecraft:crimson_nylium","minecraft:warped_nylium").contains(key);}
}
