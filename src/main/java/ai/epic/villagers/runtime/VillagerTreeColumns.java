package ai.epic.villagers.runtime;

import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundReadSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Ground trunks are seed hints only, including truncated runs, branches and multi-column roots.
 * No height, adjacent-log, leaves, soil or standability test certifies or excludes a whole native tree. */
final class VillagerTreeColumns {
    /** Ground blocks a sapling can be planted on again (vanilla's {@code #dirt}). */
    static final Set<String> SOIL = Set.of(
        "minecraft:dirt", "minecraft:grass_block", "minecraft:podzol", "minecraft:coarse_dirt", "minecraft:mycelium",
        "minecraft:rooted_dirt", "minecraft:moss_block", "minecraft:pale_moss_block", "minecraft:mud",
        "minecraft:muddy_mangrove_roots"
    );

    private VillagerTreeColumns() {
    }

    /**
     * Lists root-discovery hints among read columns; no hint certifies felling.
     *
     * @param worldId the columns' world
     * @param facts the read columns by {@link #cell}
     * @param centerX village center X
     * @param centerZ village center Z
     * @return trees nearest the center first
     */
    static List<VillagerTree> trees(
        final UUID worldId,
        final Map<Long, GroundColumnFact> facts,
        final double centerX,
        final double centerZ
    ) {
        final List<VillagerTree> trees = new ArrayList<>();
        for (GroundColumnFact fact : facts.values()) {
            tree(worldId, fact).ifPresent(trees::add);
        }
        trees.sort(Comparator.comparingDouble(tree -> tree.horizontalDistanceSquared(centerX, centerZ)));
        return List.copyOf(trees);
    }

    /** @return the map key of a column */
    static long cell(final int x, final int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    static Optional<VillagerTree> tree(final UUID worldId,final GroundColumnFact fact) {
        if(fact.source()==GroundReadSource.UNREAD||fact.trunk().isEmpty()){return Optional.empty();}
        var trunk=fact.trunk().orElseThrow();var kind=Arrays.stream(VillagerTreeKind.values()).filter(k->k.log().value().equals(trunk.logBlock())).findFirst();
        return kind.map(k->new VillagerTree(worldId,fact.x(),trunk.baseY(),fact.z(),k,Math.addExact(Math.subtractExact(trunk.topY(),trunk.baseY()),1),fact.x(),fact.z()));
    }
}
