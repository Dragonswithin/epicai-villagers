package ai.epic.villagers.runtime;

import ai.epic.core.api.world.BlockCoordinate;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * Supplies the exact, world-bound village cells an escape may neither alter nor attach a block to.
 * {@link VillagerBarricadeLedger} supplies recorded barricades regardless of their present material,
 * and {@link VillagerFarmBuilding} supplies the frames of its recorded plots, including unfinished
 * ones. A local hole check reads membership for the actual obstructing cells on the server thread.
 * Issuing an escape takes a fresh immutable snapshot of the whole world. Unreadable ownership withholds a
 * mutating request; ordinary unmodified navigation needs no snapshot.
 */
@FunctionalInterface
interface VillagerOwnBlocks {
    VillagerOwnBlocks EMPTY = world -> Optional.of(Set.of());

    Optional<Set<BlockCoordinate>> cells(UUID world);

    /** A decision-local check for the solid cells encountered while reading a single hole. */
    default Optional<Predicate<BlockCoordinate>> local(UUID world) {
        return cells(world).map(owned -> owned::contains);
    }

    /** Gives the normal escape caller separate direct cell reads and complete issue-time grants. */
    static VillagerOwnBlocks registered(VillagerBarricadeLedger barricades, VillagerFarmBuilding farms,
                                        BiPredicate<UUID, String> capturedInWorld) {
        return new VillagerOwnBlocks() {
            @Override
            public Optional<Set<BlockCoordinate>> cells(UUID world) {
                return VillagerOwnBlocks.cells(world, barricades, farms, village -> capturedInWorld.test(world, village));
            }

            @Override
            public Optional<Predicate<BlockCoordinate>> local(UUID world) {
                if (!farms.recordsReadable() || !barricades.recordsReadable()) return Optional.empty();
                final String prefix = world + ":";
                final Predicate<String> inWorld = village -> village.startsWith(prefix) || capturedInWorld.test(world, village);
                return Optional.of(cell -> barricades.recorded(world, cell.x(), cell.y(), cell.z())
                    || farms.frameAt(inWorld, cell.x(), cell.y(), cell.z()));
            }
        };
    }

    /** Combines live ownership for one native world without reading terrain or loading a chunk. */
    static Optional<Set<BlockCoordinate>> cells(UUID world, VillagerBarricadeLedger barricades,
                                                VillagerFarmBuilding farms, Predicate<String> capturedInWorld) {
        if (!farms.recordsReadable() || !barricades.recordsReadable()) return Optional.empty();
        final var protectedCells = new java.util.HashSet<>(barricades.cells(world));
        final String worldPrefix = world + ":";
        farms.frameCells(village -> village.startsWith(worldPrefix) || capturedInWorld.test(village),
            Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE)
            .forEach(at -> protectedCells.add(new BlockCoordinate(at[0], at[1], at[2])));
        return Optional.of(Set.copyOf(protectedCells));
    }
}
