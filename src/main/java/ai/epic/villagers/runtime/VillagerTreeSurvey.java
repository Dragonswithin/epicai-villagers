package ai.epic.villagers.runtime;

import ai.epic.core.api.world.*;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Function;

/** Incremental public block evidence for owner roots. An intervening server tick can read one
 * ordinary page; only the due forest pass publishes its completed topology. World replacement,
 * removal, a changed cut and suspension discard the affected staged observations.
 *
 * <p>All villages share one reading at a time, so the next seed read is taken from the village with the fewest
 * captured trees, the earliest village among equals ({@link #next}). Within that village, saved hints for a mature
 * wood bill can advance ahead of other seeds. A hint only changes read order. The server-thread
 * page still reads the current topology before publishing candidates. A fully observed collar of
 * leaves or soil is a ranking hint for a difficult approach; Core still checks the actual stance. No next page is sent
 * while {@link #yieldReads} says another reader's block is waited on. Before village rotation, seeds were served first in, first
 * out, and villages with hundreds of trees refilled the line every {@code 1_200} ticks: on the test server on 2026-11-22
 * four of six villages, Stonefield among them, had no tree root at all, so their foresters never felled and
 * nothing that needs logs was ever made.</p>
 *
 * <p>{@link #surveyed} says whether a village's trees were looked at yet, so that an owner counting
 * {@link #candidates} does not take "not read yet" for "none".</p> */
final class VillagerTreeSurvey {
    static final int WORKSPACE_CELLS=32_768; // Evidence resource ceiling only: exhaustion is incomplete/UNKNOWN, never a truncated tree.
    private record Seed(String village,UUID world,String key,BlockCoordinate cell,List<GroundColumnFact> columns, String hintedLog){ }
    private record Captured(Seed seed,VillagerTreeBaseSurvey.Topology topology,Map<BlockCoordinate,BlockKeyFact> facts,long tick){ }
    private final WorldSurveyService survey;
    private final Deque<Seed> waiting=new ArrayDeque<>();
    private final Map<SeedKey,Captured> captures=new LinkedHashMap<>();
    private final Map<String,UUID> worlds=new HashMap<>();
    private Function<String, Map<String, Integer>> woodRanks = village -> Map.of();
    private Reading active;
    private Seed prepared;
    private Captured staged;
    private record SeedKey(String village,BlockCoordinate cell){ }
    private static final class Reading {
        final Seed seed;final Map<BlockCoordinate,BlockKeyFact> facts=new HashMap<>();final LinkedHashSet<BlockCoordinate> remaining=new LinkedHashSet<>();
        BlockKeyReadId pending;List<BlockCoordinate> batch=List.of();
        Reading(Seed seed){this.seed=seed;this.remaining.add(seed.cell());}
    }
    /** Whether a resident waits on a block read Core must make first; while it does, no next page is sent. */
    private java.util.function.BooleanSupplier yieldReads = () -> false;
    VillagerTreeSurvey(WorldSurveyService survey){this.survey=Objects.requireNonNull(survey);}
    /** Holds the next page while another reader's block is waited on: Core admits two block reads a plugin at a time, and
     * a page sent the tick the last one finished took a slot every time (live 2026-12-01 on the test server: Greywell's miner
     * waited on its quarry's next cell while the saved-ground reader held no read and was refused as saturated). */
    void yieldReads(java.util.function.BooleanSupplier yieldReads){this.yieldReads=Objects.requireNonNull(yieldReads);}
    void observe(String village,UUID world,String key,Collection<GroundColumnFact> columns,List<VillagerTree> saved,long tick) {
        if (!world.equals(this.worlds.put(village, world))) {
            this.captures.keySet().removeIf(k -> k.village().equals(village));
            this.waiting.removeIf(s -> s.village().equals(village));
            if (this.active != null && this.active.seed.village().equals(village)) this.active = null;
            if (prepared != null && prepared.village().equals(village)) discardPage(false);
        }
        final Set<BlockCoordinate> seeds=new HashSet<>(VillagerTreeBaseSurvey.seeds(columns));
        final Map<BlockCoordinate, String> hintedLogs = new HashMap<>();
        for (var tree : saved) {
            if (!tree.worldId().equals(world)) continue;
            var cell = new BlockCoordinate(tree.x(), tree.topY(), tree.z());
            seeds.add(cell);
            hintedLogs.putIfAbsent(cell, tree.kind().log().value());
        }
        final var columnSnapshot = List.copyOf(columns);
        for(var cell:seeds.stream().sorted(VillagerTreeBaseSurvey.ORDER).toList()) {
            if (prepared != null && prepared.village().equals(village) && prepared.cell().equals(cell)) continue;
            var previous=this.captures.get(new SeedKey(village,cell));
            if(this.captures.values().stream().anyMatch(c->c.seed.village().equals(village)&&tick-c.tick()<1_200L&&c.topology.logs().contains(cell))||previous!=null&&tick-previous.tick()<1_200L||this.active!=null&&this.active.seed.village().equals(village)&&this.active.seed.cell().equals(cell)
                ||this.waiting.stream().anyMatch(s->s.village().equals(village)&&s.cell().equals(cell))){continue;}
            this.waiting.add(new Seed(village,world,key,cell,columnSnapshot, hintedLogs.getOrDefault(cell, "")));
        }
    }
    void tick(long tick) {
        try { readPage(tick); } catch (RuntimeException unavailable) { finish(tick); }
    }
    boolean hasPage() { return active != null || !waiting.isEmpty(); }

    void woodRanks(Function<String, Map<String, Integer>> ranks) {
        woodRanks = ranks;
    }

    /** Selects the village by capture count and queue order, then prefers its bill's matching hints. */
    private Seed next() {
        Seed best = null;
        long fewest = Long.MAX_VALUE;
        final Map<String, Long> captured = new HashMap<>();
        for (var capture : this.captures.values()) {
            captured.merge(capture.seed.village(), 1L, Long::sum);
        }
        for (var seed : this.waiting) {
            final long count = captured.getOrDefault(seed.village(), 0L);
            if (count < fewest) {
                fewest = count;
                best = seed;
            }
        }
        if (best == null) return null;
        final var village = best.village();
        final var ranks = woodRanks.apply(village);
        if (ranks.isEmpty()) return best;
        int bestRank = ranks.getOrDefault(best.hintedLog(), Integer.MAX_VALUE);
        for (var seed : waiting) {
            if (!seed.village().equals(village)) continue;
            final int rank = ranks.getOrDefault(seed.hintedLog(), Integer.MAX_VALUE);
            if (rank < bestRank) {
                bestRank = rank;
                best = seed;
            }
        }
        return best;
    }

    void preparePage(long tick, BiPredicate<String, UUID> current) {
        var seed = active != null ? active.seed : next();
        if (prepared != null || seed == null || !current.test(seed.village(), seed.world())) return;
        prepared = seed;
        tick(tick);
    }

    boolean adoptPage(BiPredicate<String, UUID> current) {
        if (prepared == null) return false;
        if (!current.test(prepared.village(), prepared.world())) { discardPage(false); return false; }
        if (staged != null) publish(staged);
        prepared = null;
        staged = null;
        return true;
    }

    void discardPage() {
        discardPage(true);
    }

    private void discardPage(boolean retrySeed) {
        if (prepared == null) return;
        if (active != null && active.seed == prepared) active = null;
        if (retrySeed && prepared.world().equals(worlds.get(prepared.village()))) waiting.addFirst(prepared);
        prepared = null;
        staged = null;
    }
    private void readPage(long tick) {
        if(this.active==null){var seed=this.prepared!=null&&this.waiting.contains(this.prepared)?this.prepared:next();if(seed==null){return;}this.waiting.remove(seed);this.active=new Reading(seed);}
        var read=this.active;
        if(read.pending!=null) {
            var result=this.survey.blockKeyRead(read.pending);
            if(result.value().isEmpty()){finish(tick);return;}
            var page=result.value().orElseThrow();if(!page.id().equals(read.pending)||page.state()==GroundReadState.FAILED){finish(tick);return;}
            if(page.state()!=GroundReadState.COMPLETE){return;}
            final Set<BlockCoordinate> expected=Set.copyOf(read.batch),actual=new HashSet<>();
            if(page.blocks().size()!=expected.size()||page.blocks().stream().anyMatch(f->!actual.add(f.cell())||!expected.contains(f.cell()))){finish(tick);return;}
            for(var fact:page.blocks()) {
                read.facts.put(fact.cell(),fact);
                if(fact.source()!=GroundReadSource.UNREAD&&fact.blockKey().filter(VillagerTreeBaseSurvey::log).isPresent()) {
                    for(int x=-1;x<=1;x++){for(int y=-1;y<=1;y++){for(int z=-1;z<=1;z++){if(x!=0||y!=0||z!=0){var next=VillagerTreeBaseSurvey.offset(fact.cell(),x,y,z);if(!read.facts.containsKey(next)){read.remaining.add(next);}}}}}
                }
            }
            read.pending=null;read.batch=List.of();read.remaining.removeAll(read.facts.keySet());
        }
        if(read.remaining.isEmpty()||read.facts.size()>=WORKSPACE_CELLS){finish(tick);return;}
        if(this.yieldReads.getAsBoolean()){return;}
        read.batch=read.remaining.stream().limit(Math.min(BlockKeyReadRequest.MAXIMUM_CELLS,WORKSPACE_CELLS-read.facts.size())).toList();
        var admitted=this.survey.readBlocks(new BlockKeyReadRequest(VillagerOwnership.PLUGIN_KEY,read.seed.world(),read.batch));
        if(admitted.value().isPresent()){read.pending=admitted.value().orElseThrow();read.remaining.removeAll(read.batch);}else{finish(tick);}
    }
    private void finish(long tick) {
        var current=this.active;if(current==null){return;}
        VillagerTreeBaseSurvey.Topology topology;
        try {
            topology=VillagerTreeBaseSurvey.analyze(current.seed.world(),current.seed.key(),current.seed.cell(),current.facts,current.seed.columns());
        } catch (RuntimeException invalidEvidence) {
            topology=new VillagerTreeBaseSurvey.Topology(current.seed.world(),current.seed.key(),Set.of(),List.of(),Set.of(),Set.of(current.seed.cell()),Set.of(),false);
        }
        var complete = new Captured(current.seed, topology, Map.copyOf(current.facts), tick);
        if (prepared == null) publish(complete); else staged = complete;
        this.active=null;
    }
    private void publish(Captured complete) {
        captures.put(new SeedKey(complete.seed.village(), complete.seed.cell()), complete);
        var knownLogs = complete.topology.logs();
        waiting.removeIf(seed -> seed.village().equals(complete.seed.village()) && knownLogs.contains(seed.cell()));
    }
    List<VillagerTreeBasePolicy.Candidate> candidates(String village) {
        final Map<VillagerTreeBasePolicy.Key,VillagerTreeBasePolicy.Candidate> unique=new LinkedHashMap<>();
        for(var capture:this.captures.values()){if(!capture.seed.village().equals(village)){continue;}for(var root:capture.topology.roots()) {
            var candidate=new VillagerTreeBasePolicy.Candidate(capture.topology, root,
                root.bases().stream().allMatch(base -> covered(base, capture.facts)));unique.put(candidate.key(),candidate);
        }}return List.copyOf(unique.values());
    }
    /** Whether a village's trees were looked at: a reading of it was published, or it was observed and no seed of it
     * waits to be read or is being read. Until then {@link #candidates} is empty because nothing was read, not because
     * the village has no tree (live 2026-11-29 on the test server: at each start relief by trader took both villages for
     * treeless before their first tree page). */
    boolean surveyed(String village) {
        if (this.captures.keySet().stream().anyMatch(key -> key.village().equals(village))) return true;
        return this.worlds.containsKey(village) && (this.active == null || !this.active.seed.village().equals(village))
            && (this.prepared == null || !this.prepared.village().equals(village))
            && this.waiting.stream().noneMatch(seed -> seed.village().equals(village));
    }
    static boolean covered(BlockCoordinate base, Map<BlockCoordinate, BlockKeyFact> facts) {
        var faces = List.of(VillagerTreeBaseSurvey.offset(base, 0, 1, 0),
            VillagerTreeBaseSurvey.offset(base, 1, 0, 0), VillagerTreeBaseSurvey.offset(base, -1, 0, 0),
            VillagerTreeBaseSurvey.offset(base, 0, 0, 1), VillagerTreeBaseSurvey.offset(base, 0, 0, -1));
        return faces.stream().map(facts::get).allMatch(fact -> fact != null && fact.source() != GroundReadSource.UNREAD
            && fact.blockKey().filter(key -> key.endsWith("_leaves") || VillagerTreeBaseSurvey.soil(key)).isPresent());
    }

    Map<BlockCoordinate,BlockKeyFact> facts(UUID world){final Map<BlockCoordinate,BlockKeyFact> facts=new HashMap<>();this.captures.values().stream().filter(c->c.seed.world().equals(world)).forEach(c->facts.putAll(c.facts));return Map.copyOf(facts);}
    void invalidate(String village, Set<BlockCoordinate> changed) {
        captures.values().removeIf(c -> c.seed.village().equals(village) && c.topology.logs().stream().anyMatch(changed::contains));
        if (prepared != null && prepared.village().equals(village)) discardPage();
    }
    void retain(Set<String> villages) {
        worlds.keySet().retainAll(villages);
        if (prepared != null && !villages.contains(prepared.village())) discardPage(false);
        waiting.removeIf(s -> !villages.contains(s.village()));
        captures.keySet().removeIf(k -> !villages.contains(k.village()));
        if (active != null && !villages.contains(active.seed.village())) active = null;
    }
    void stop() {
        waiting.clear();
        active = null;
        prepared = null;
        staged = null;
    }
}
