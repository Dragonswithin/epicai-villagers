package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockCoordinate;
import java.util.*;
import java.util.function.Predicate;

/**
 * Selects one eligible root for thinning from the immutable survey and current protection and reservation reads.
 * Mature crafting waits prefer the least substitutable outstanding wood within the existing height tier.
 * Within the same tier, a root without a known closed collar gets the first attempt.
 * Only matching roots can use the standing-tree exception. The same pass records exclusion counts
 * for the plan report without rereading protection. Core verifies the selected tree before any cut.
 */
final class VillagerTreeBasePolicy {
    enum Protection { FREE, PLANNED, PLAYER_PLANTED, UNKNOWN }
    @FunctionalInterface interface ProtectionRead {Protection at(UUID world,String worldKey,BlockCoordinate base);}
    record Key(UUID world,String worldKey,VillagerTreeBaseSurvey.Root root){ }
    record Candidate(VillagerTreeBaseSurvey.Topology topology,VillagerTreeBaseSurvey.Root root, boolean covered) {
        Candidate(VillagerTreeBaseSurvey.Topology topology, VillagerTreeBaseSurvey.Root root) {
            this(topology, root, false);
        }
        Candidate {if(!topology.roots().contains(root)){throw new IllegalArgumentException("root absent from topology");}}
        Key key(){return new Key(topology.world(),topology.worldKey(),root);}
    }
    record Choice(Optional<Candidate> chosen,Set<Key> retained,Set<Key> unknown,String reason,boolean needsNativeVerification,
                  Map<String, Integer> screening) {
        Choice {retained=Set.copyOf(retained);unknown=Set.copyOf(unknown);screening=Map.copyOf(screening);}
        Choice(Optional<Candidate> chosen, Set<Key> retained, Set<Key> unknown, String reason, boolean needsNativeVerification) {
            this(chosen, retained, unknown, reason, needsNativeVerification, Map.of());
        }

        String screeningReport() {
            return " screening=" + new TreeMap<>(screening);
        }
    }
    record Replant(String reason,Optional<ItemKey> item,Set<BlockCoordinate> positions) {
        Replant {positions=Set.copyOf(positions);}
    }
    private static final Map<String,String> SEEDS=Map.ofEntries(
        Map.entry("oak","oak_sapling"),Map.entry("birch","birch_sapling"),Map.entry("spruce","spruce_sapling"),Map.entry("jungle","jungle_sapling"),
        Map.entry("acacia","acacia_sapling"),Map.entry("dark_oak","dark_oak_sapling"),Map.entry("cherry","cherry_sapling"),Map.entry("pale_oak","pale_oak_sapling"),
        Map.entry("poplar","poplar_sapling"),Map.entry("mangrove","mangrove_propagule"),Map.entry("crimson","crimson_fungus"),Map.entry("warped","warped_fungus"));
    private VillagerTreeBasePolicy(){ }

    /** Unknown protection is retained. A candidate never grants permission to every connected log. */
    static Choice choose(UUID world,String worldKey,List<Candidate> candidates,ProtectionRead protection,Set<Key> reserved,
        double centerX,double centerY,double centerZ,double fromX,double fromZ,boolean logsFull,Optional<VillagerLogWaits.Demand> demand) {
        final Set<Key> retained=new HashSet<>(),unknown=new HashSet<>();final Map<Key,Candidate> unique=new HashMap<>();
        final var ranks = demand.map(VillagerLogWaits.Demand::speciesRanks).orElse(Map.of());
        final Map<String, Integer> screening = new HashMap<>();
        for (var candidate : candidates) {
            var key = candidate.key();
            if (!key.world().equals(world) || !key.worldKey().equals(worldKey)) continue;
            retained.add(key);
            final boolean matches = ranks.containsKey(candidate.root().log());
            final Protection state;
            try {
                state = protection(key, protection);
            } catch (RuntimeException unavailable) {
                unknown.add(key);
                count(screening, "protection_unknown", matches);
                continue;
            }
            if (state == Protection.UNKNOWN) {
                unknown.add(key);
                count(screening, "protection_unknown", matches);
            } else if (candidate.root().shape() == VillagerTreeBaseSurvey.Shape.AMBIGUOUS_ADJACENT
                || !candidate.root().log().equals("minecraft:mangrove_log")
                    && candidate.root().bases().stream().anyMatch(candidate.topology().rootSupportUnknown()::contains)) {
                unknown.add(key);
                count(screening, "topology_unknown", matches);
            } else if (state != Protection.FREE) {
                count(screening, state == Protection.PLANNED ? "planned" : "player_planted", matches);
            } else if (reserved.contains(key)) {
                count(screening, "reserved", matches);
            } else {
                unique.put(key, candidate);
            }
        }
        final var available = unique.values().stream().toList();
        final var near = available.stream().filter(c -> height(c,centerY)<=ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB).toList();
        screening.put("eligible", available.size());
        screening.put("eligible_near", near.size());
        screening.put("eligible_matching", (int) available.stream().filter(c -> ranks.containsKey(c.root().log())).count());
        screening.put("eligible_near_matching", (int) near.stream().filter(c -> ranks.containsKey(c.root().log())).count());
        if (logsFull) return new Choice(Optional.empty(), retained, unknown, "log_cap", false, screening);
        final Comparator<Candidate> stable=Comparator.comparing((Candidate c)->c.root().first(),VillagerTreeBaseSurvey.ORDER).thenComparing(c->c.root().log());
        final Optional<Candidate> selected;
        final String reason;
        final var matchingNear = preferred(near, ranks);
        final Comparator<Candidate> openFirst = Comparator.comparing(Candidate::covered);
        if (near.size() > VillagerForestWorkCoordinator.MIN_STANDING_TREES) {
            var thinning = matchingNear.isEmpty() ? near : matchingNear;
            selected = thinning.stream().min(openFirst.thenComparingDouble(c -> distance(c, fromX, fromZ)).thenComparing(stable));
            reason = matchingNear.isEmpty() ? "thin_near_height_first" : "waiting_log_order_thin_matching_tree";
        } else if (demand.isEmpty()) {
            selected = Optional.empty();
            reason = "standing_tree_floor";
        } else if (!near.isEmpty()) {
            selected = matchingNear.stream().max(openFirst.reversed().thenComparingDouble(c -> distance(c, centerX, centerZ)).thenComparing(stable));
            reason = selected.isPresent() ? "waiting_log_order_one_near_tree" : "waiting_log_order_no_matching_near_tree";
        } else {
            var matching = available.stream().filter(c -> ranks.containsKey(c.root().log())).toList();
            double nearestHeight = matching.stream().mapToDouble(c -> height(c, centerY)).min().orElse(Double.POSITIVE_INFINITY);
            var sameHeight = matching.stream().filter(c -> height(c, centerY) == nearestHeight).toList();
            selected = preferred(sameHeight, ranks).stream()
                .min(openFirst.thenComparingDouble(c -> distance(c, centerX, centerZ)).thenComparing(stable));
            reason = selected.isPresent() ? "waiting_log_order_no_near_tree" : "waiting_log_order_no_matching_tree";
        }
        selected.ifPresent(c->retained.remove(c.key()));
        // Other roots in a selected connected graph remain explicit even if not separately enumerated by the caller.
        selected.ifPresent(c->c.topology().roots().stream().filter(root->!root.equals(c.root())).forEach(root->retained.add(new Key(world,worldKey,root))));
        return new Choice(selected,retained,unknown,reason,selected.isPresent(),screening); // Native provenance/partition/reach is ALWAYS still required.
    }
    private static void count(Map<String, Integer> screening, String reason, boolean matches) {
        screening.merge(reason, 1, Integer::sum);
        if (matches) screening.merge(reason + "_matching", 1, Integer::sum);
    }

    /** Within an eligible height tier a species-specific plank bill comes before generic wood for sticks. */
    private static List<Candidate> preferred(List<Candidate> candidates, Map<String, Integer> ranks) {
        if (ranks.isEmpty()) {
            return List.of();
        }
        var best = candidates.stream().map(c -> ranks.get(c.root().log())).filter(Objects::nonNull).min(Integer::compareTo);
        return best.map(rank -> candidates.stream().filter(c -> rank.equals(ranks.get(c.root().log()))).toList()).orElse(List.of());
    }

    /** Every alias in a multi-cell root must be known free. A planted/planned corner retains the whole root. */
    private static Protection protection(Key key,ProtectionRead read) {
        boolean unknown=false;
        for(var base:key.root().bases()) {
            final Protection state;
            try{state=Objects.requireNonNull(read.at(key.world(),key.worldKey(),base));}catch(RuntimeException unavailable){unknown=true;continue;}
            if(state==Protection.PLANNED||state==Protection.PLAYER_PLANTED){return state;}
            if(state==Protection.UNKNOWN){unknown=true;}
        }
        return unknown?Protection.UNKNOWN:Protection.FREE;
    }
    static Replant replant(Key key,Predicate<BlockCoordinate> outsideWall) {
        final var root=key.root();
        try{if(root.bases().stream().anyMatch(outsideWall.negate())){return new Replant("inside_wall",Optional.empty(),Set.of());}}
        catch(RuntimeException unknown){return new Replant("wall_unknown",Optional.empty(),Set.of());}
        String family=root.log().substring(root.log().indexOf(':')+1).replaceFirst("_(log|stem)$","");
        if(root.shape()==VillagerTreeBaseSurvey.Shape.AMBIGUOUS_ADJACENT
            ||Set.of("dark_oak","pale_oak").contains(family)&&root.shape()!=VillagerTreeBaseSurvey.Shape.TWO_BY_TWO){
            return new Replant("root_footprint_unknown",Optional.empty(),Set.of());
        }
        var seed=SEEDS.get(family);if(seed==null){return new Replant("seed_unknown",Optional.empty(),Set.of());}
        return new Replant("actual_items_required",Optional.of(new ItemKey("minecraft:"+seed)),root.bases());
    }
    private static double height(Candidate c,double y){return Math.abs(c.root().first().y()-y);}
    private static double distance(Candidate c,double x,double z){var at=c.root().first();return Math.pow(at.x()+0.5-x,2)+Math.pow(at.z()+0.5-z,2);}
}
