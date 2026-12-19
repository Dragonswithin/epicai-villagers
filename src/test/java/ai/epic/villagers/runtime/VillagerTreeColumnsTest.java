package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundFluid;
import ai.epic.core.api.world.GroundReadSource;
import ai.epic.core.api.world.GroundTrunk;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Ground columns retain discovery hints even when geometry, leaves or adjacent evidence cannot
 * certify a tree. Native root verification is a separate production boundary. */
final class VillagerTreeColumnsTest {
    private static final UUID WORLD = UUID.randomUUID();
    private final Map<Long, GroundColumnFact> facts = new HashMap<>();

    VillagerTreeColumnsTest() {
        for (int x = -10; x <= 10; x++) {
            for (int z = -10; z <= 10; z++) {
                this.put(ground(x, z, 63, Optional.empty()));
            }
        }
    }

    @Test
    void keepsATruncatedGroundHintWithoutInventingAStand() {
        this.put(ground(0, 0, 63, Optional.of(new GroundTrunk("minecraft:spruce_log", 64, 69, true))));
        final List<VillagerTree> trees = VillagerTreeColumns.trees(WORLD, this.facts, 0.5D, 0.5D);
        assertEquals(List.of(new VillagerTree(WORLD, 0, 64, 0, VillagerTreeKind.SPRUCE, 6, 0, 0)), trees);
    }

    @Test
    void keepsAllReadRootHintsForIndependentNativeVerification() {
        this.put(ground(-6, 0, 63, Optional.of(new GroundTrunk("minecraft:spruce_log", 64, 71, true))));
        this.put(ground(-3, 0, 63, Optional.of(new GroundTrunk("minecraft:oak_log", 64, 67, false))));
        this.put(ground(0, 0, 63, Optional.of(new GroundTrunk("minecraft:acacia_log", 64, 67, true))));
        this.put(ground(3, 0, 63, Optional.of(new GroundTrunk("minecraft:birch_log", 64, 67, true))));
        this.put(ground(4, 1, 63, Optional.of(new GroundTrunk("minecraft:birch_log", 64, 66, true))));
        this.put(ground(6, 6, 63, Optional.of(new GroundTrunk("minecraft:oak_log", 64, 67, true))));
        this.put(new GroundColumnFact(7, 7, GroundReadSource.UNREAD, OptionalInt.empty(), Optional.empty(),
            GroundFluid.NONE, OptionalInt.empty(), Optional.empty()));
        assertEquals(6,VillagerTreeColumns.trees(WORLD,this.facts,0.0D,0.0D).size(),
            "all observed trunks remain hints; native rooted graph/height/shape/provenance must be verified separately");
    }

    @Test
    void ordersTreesNearestTheCenterFirst() {
        this.put(ground(-6, -6, 63, Optional.of(new GroundTrunk("minecraft:oak_log", 64, 67, true))));
        this.put(ground(2, 2, 63, Optional.of(new GroundTrunk("minecraft:oak_log", 64, 67, true))));
        assertEquals(List.of(2, -6), VillagerTreeColumns.trees(WORLD, this.facts, 0.0D, 0.0D).stream().map(VillagerTree::x).toList());
    }

    private void put(final GroundColumnFact fact) {
        this.facts.put(VillagerTreeColumns.cell(fact.x(), fact.z()), fact);
    }

    private static GroundColumnFact ground(final int x, final int z, final int y, final Optional<GroundTrunk> trunk) {
        return new GroundColumnFact(x, z, GroundReadSource.DISK, OptionalInt.of(y), Optional.of("minecraft:grass_block"),
            GroundFluid.NONE, OptionalInt.empty(), trunk);
    }
}
