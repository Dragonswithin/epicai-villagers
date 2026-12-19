package ai.epic.villagers.runtime;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;

/**
 * Finds a village's work block of one kind (its crafting table or its furnace) beside its
 * workstations, and the cell for one when it has none (the crafting table is kept
 * at the workstation).
 *
 * <p>A block counts as the village's when it stands within {@link #REACH} blocks across and one
 * block up or down of a catalogued workstation ({@link VillagerVillageFeatureCatalog}, kind
 * {@code WORKSTATION}). A new one goes on a face of the workstation nearest the resident: a cell at
 * the workstation's height that is air, with solid ground below and air above, so the resident can
 * reach it. Blocks are read only in loaded chunks ({@link Cells}); an unloaded cell is neither the
 * block nor free. Placing it is the resident's world action ({@link VillagerCrafting} for a table,
 * {@link VillagerSmelting} for a furnace). Server-thread only.</p>
 */
public final class VillagerWorkstationBlocks {
    /** How far across from a workstation a table still belongs to it, in blocks. */
    static final int REACH = 2;
    static final String TABLE = "minecraft:crafting_table";
    static final String FURNACE = "minecraft:furnace";

    /** Reads blocks in loaded chunks, replaceable in tests. */
    public interface Cells {
        /** @return the block's namespaced key, empty when its chunk is not loaded */
        Optional<String> key(World world, int x, int y, int z);

        /** @return whether the block is solid ground; false when its chunk is not loaded */
        boolean solid(World world, int x, int y, int z);
    }

    /** A block cell. */
    public record Cell(int x, int y, int z) {
    }

    private final Cells cells;
    private final String block;

    /**
     * Creates the finder of crafting tables.
     *
     * @param cells block reads
     */
    public VillagerWorkstationBlocks(final Cells cells) {
        this(cells, TABLE);
    }

    /**
     * Creates the finder of one kind of work block.
     *
     * @param cells block reads
     * @param block the block's namespaced key, such as {@link #FURNACE}
     */
    public VillagerWorkstationBlocks(final Cells cells, final String block) {
        this.cells = Objects.requireNonNull(cells, "cells");
        this.block = Objects.requireNonNull(block, "block");
    }

    /** @return the production reader over Paper blocks in loaded chunks */
    public static Cells paper() {
        return new Cells() {
            @Override
            public Optional<String> key(final World world, final int x, final int y, final int z) {
                return world.isChunkLoaded(x >> 4, z >> 4)
                    ? Optional.of(world.getBlockAt(x, y, z).getType().getKey().toString())
                    : Optional.empty();
            }

            @Override
            public boolean solid(final World world, final int x, final int y, final int z) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                    return false;
                }
                final Material type = world.getBlockAt(x, y, z).getType();
                return type.isSolid() && type.isOccluding();
            }
        };
    }

    /**
     * Finds the village's block.
     *
     * @param world the village's world
     * @param workstations its workstations
     * @return the block beside one of them
     */
    public Optional<Cell> table(final World world, final List<VillagerVillageFeatureCatalog.Feature> workstations) {
        return table(world,workstations,cell -> true);
    }

    /** Searches for the first actual block a caller may use, allowing occupied furnaces to be passed over. */
    Optional<Cell> table(final World world, final List<VillagerVillageFeatureCatalog.Feature> workstations,
                         final java.util.function.Predicate<Cell> allowed) {
        for (VillagerVillageFeatureCatalog.Feature station : workstations) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -REACH; dx <= REACH; dx++) {
                    for (int dz = -REACH; dz <= REACH; dz++) {
                        final int x = station.x() + dx;
                        final int y = station.y() + dy;
                        final int z = station.z() + dz;
                        if (this.cells.key(world, x, y, z).filter(this.block::equals).isPresent()) {
                            final var cell = new Cell(x,y,z);
                            if (allowed.test(cell)) { return Optional.of(cell); }
                        }
                    }
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Chooses where a new block goes.
     *
     * @param world the village's world
     * @param workstations its workstations
     * @param near where the resident stands
     * @return a free face of the workstation nearest it
     */
    public Optional<Cell> placement(
        final World world,
        final List<VillagerVillageFeatureCatalog.Feature> workstations,
        final Location near
    ) {
        final List<VillagerVillageFeatureCatalog.Feature> nearest = workstations.stream()
            .sorted(Comparator.comparingDouble(station -> station.target().distanceSquared(near)))
            .toList();
        for (VillagerVillageFeatureCatalog.Feature station : nearest) {
            for (int[] face : new int[][] {{1, 0}, {0, 1}, {-1, 0}, {0, -1}}) {
                final int x = station.x() + face[0];
                final int z = station.z() + face[1];
                if (this.air(world, x, station.y(), z) && this.air(world, x, station.y() + 1, z)
                    && this.cells.solid(world, x, station.y() - 1, z)) {
                    return Optional.of(new Cell(x, station.y(), z));
                }
            }
        }
        return Optional.empty();
    }

    /** Reads only the original cell, even when a newer workstation is closer to its operator. */
    boolean present(final World world, final Cell cell) {
        return this.cells.key(world,cell.x(),cell.y(),cell.z()).filter(this.block::equals).isPresent();
    }

    private boolean air(final World world, final int x, final int y, final int z) {
        return this.cells.key(world, x, y, z).filter(key -> key.equals("minecraft:air") || key.equals("minecraft:cave_air"))
            .isPresent();
    }
}
