package ai.epic.villagers.runtime;

import ai.epic.villagers.plan.VillagerPlanBlocks;
import ai.epic.villagers.plan.VillagerVillagePlan;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Retains the exact horizontal union of recorded structures and paths for tree replant policy.
 * Plan owners replace immutable {@link VillagerVillagePlan} objects on edit. Identity lookup
 * therefore sees edits immediately without hashing their cell arrays. Only current plan objects
 * survive a read. Surveyed buildings, soil, plots, pens, walls and native growth never enter this
 * cache. The owning Villagers runtime reads and releases it on the server thread.
 */
final class VillagerReplantPlanGeometry {
    private final IdentityHashMap<VillagerVillagePlan, List<VillagerTreeReplantPolicy.Box>> stored = new IdentityHashMap<>();

    void append(final List<VillagerVillagePlan> current, final UUID world, final List<VillagerTreeReplantPolicy.Box> uses) {
        final var retained = new IdentityHashMap<VillagerVillagePlan, Boolean>();
        for (final var plan : current) {
            retained.put(plan, Boolean.TRUE);
            if (world.equals(plan.worldId())) {
                uses.addAll(this.stored.computeIfAbsent(plan, VillagerReplantPlanGeometry::project));
            }
        }
        this.stored.keySet().removeIf(previous -> !retained.containsKey(previous));
    }

    private static List<VillagerTreeReplantPolicy.Box> project(final VillagerVillagePlan plan) {
        final var uses = new ArrayList<VillagerTreeReplantPolicy.Box>();
        for (final var piece : plan.pieces()) {
            final Set<String> pathEntries = new HashSet<>();
            boolean structural = false;
            for (final String data : piece.palette()) {
                final String key = VillagerPlanBlocks.key(data);
                if (key.endsWith("_door") || key.endsWith("_planks") || key.endsWith("_log")
                    || key.contains("cobblestone") || key.contains("bricks")) {
                    structural = true;
                    break;
                }
                if (key.equals(VillagerPlanBlocks.DIRT_PATH)) {
                    pathEntries.add(data);
                }
            }
            if (structural || pathEntries.isEmpty()) {
                uses.add(new VillagerTreeReplantPolicy.Box(piece.minX(), piece.minZ(), piece.maxX(), piece.maxZ()));
                continue;
            }
            // Replant margins and mature tree overlap both test X/Z columns. The same path
            // at two heights protects one column; gaps remain gaps at every height.
            final int width = piece.maxX() - piece.minX() + 1;
            final int footprint = width * (piece.maxZ() - piece.minZ() + 1);
            final BitSet columns = new BitSet(footprint);
            for (int index = 0; index < piece.size(); index++) {
                if (pathEntries.contains(piece.blockAt(index))) {
                    columns.set(index % footprint);
                }
            }
            for (int start = columns.nextSetBit(0); start >= 0; ) {
                final int row = start / width;
                final int end = Math.min(columns.nextClearBit(start), (row + 1) * width);
                uses.add(new VillagerTreeReplantPolicy.Box(piece.minX() + start % width, piece.minZ() + row,
                    piece.minX() + (end - 1) % width, piece.minZ() + row));
                start = columns.nextSetBit(end);
            }
        }
        return List.copyOf(uses);
    }
}
