package ai.epic.villagers.wall;

import java.util.List;
import java.util.Objects;

/**
 * A village's wall as planned against its terrain: every column, what stands in it and at which
 * height, and the blocks it takes.
 *
 * <p>A {@link Kind#WALL} column is two {@link VillagerWallPalette#base} blocks from {@link
 * Column#baseY} up with {@link VillagerWallPalette#top} on them, and {@link VillagerWallPalette#light}
 * on top of that where {@link Column#light}; {@link Column#fillBelow} more base blocks fill a small
 * stream or dip under it down to solid ground. A {@link Kind#GATE} column is {@link
 * VillagerWallPalette#gate} at {@code baseY}, open above it, with the top block over the opening. A
 * {@link Kind#SKIPPED} column below a cliff is not built: the wall ends at the cliff's top. Immutable
 * and Bukkit-free.</p>
 *
 * @param shape the outline's shape
 * @param palette the blocks the village builds with
 * @param columns the columns in ring order
 */
public record VillagerWallPlan(VillagerWallShape shape, VillagerWallPalette palette, List<Column> columns) {
    /** What a planned column holds. */
    public enum Kind {
        /** Two base blocks and the top block. */
        WALL,
        /** A gate with an opening above it under the top block. */
        GATE,
        /** Nothing: the column lies below a cliff the wall ends at. */
        SKIPPED
    }

    /**
     * One planned column.
     *
     * @param x block x
     * @param z block z
     * @param baseY the y of the lowest block of the wall, one above the ground
     * @param kind what stands in the column
     * @param light whether a light stands on top of the column's top block
     * @param fillBelow base blocks filling water or a dip under {@code baseY}, from {@code baseY - 1} down
     */
    public record Column(int x, int z, int baseY, Kind kind, boolean light, int fillBelow) {
    }

    /** Validates and copies the parts. */
    public VillagerWallPlan {
        Objects.requireNonNull(shape, "shape");
        Objects.requireNonNull(palette, "palette");
        columns = List.copyOf(columns);
    }

    /** @return base blocks the wall takes, its fill included */
    public int baseBlocks() {
        return this.columns.stream()
            .mapToInt(column -> column.kind() == Kind.WALL ? 2 + column.fillBelow() : column.kind() == Kind.GATE ? column.fillBelow() : 0)
            .sum();
    }

    /** @return top blocks the wall takes: one per wall column and one over each gate */
    public int topBlocks() {
        return (int) this.columns.stream().filter(column -> column.kind() != Kind.SKIPPED).count();
    }

    /** @return gates the wall takes */
    public int gates() {
        return (int) this.columns.stream().filter(column -> column.kind() == Kind.GATE).count();
    }

    /**
     * Whether a block column lies inside the wall's ring, skipped columns included as its outline
     * (an even-odd ray test over the columns in ring order). A column on the ring counts as inside.
     *
     * @param x block x
     * @param z block z
     * @return true inside or on the wall
     */
    public boolean encloses(final int x, final int z) {
        boolean inside = false;
        final int size = this.columns.size();
        for (int index = 0, previous = size - 1; index < size; previous = index++) {
            final Column here = this.columns.get(index);
            final Column there = this.columns.get(previous);
            if (here.x() == x && here.z() == z) {
                return true;
            }
            if ((here.z() > z) != (there.z() > z)
                && x < (double) (there.x() - here.x()) * (z - here.z()) / (there.z() - here.z()) + here.x()) {
                inside = !inside;
            }
        }
        return inside;
    }

    /** @return lights the wall takes */
    public int lights() {
        return (int) this.columns.stream().filter(Column::light).count();
    }

    /** @return columns the wall is not built in, below a cliff */
    public int skipped() {
        return (int) this.columns.stream().filter(column -> column.kind() == Kind.SKIPPED).count();
    }
}
