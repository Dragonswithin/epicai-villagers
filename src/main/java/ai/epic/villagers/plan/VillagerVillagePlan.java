package ai.epic.villagers.plan;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One village's recorded plan: each generated piece (a house, a stretch of path, the well, a
 * lamppost, a farm) with the blocks it was built of, and whether the village still keeps it up
 * (record the buildings and paths; a house a player moved into, by breaking and
 * replacing its bed, is no longer tracked; a building without a bed always is; a building removed
 * completely is no longer tracked).
 *
 * <p>Immutable. A piece's blocks are kept as a palette of block data strings and one palette index
 * per cell of its box, {@link Piece#UNRECORDED} for a cell the plan leaves out
 * ({@link VillagerPlanBlocks#recorded}). Cells run x fastest, then z, then y.</p>
 *
 * @param villageKey the village cluster key
 * @param worldId its world
 * @param pieces every piece, in the structure's order
 */
public record VillagerVillagePlan(String villageKey, UUID worldId, List<Piece> pieces) {
    /** Copies the pieces. */
    public VillagerVillagePlan {
        Objects.requireNonNull(villageKey, "villageKey");
        Objects.requireNonNull(worldId, "worldId");
        pieces = List.copyOf(pieces);
    }

    /**
     * Replaces one piece.
     *
     * @param index the piece's index
     * @param piece its new state
     * @return the plan with it
     */
    public VillagerVillagePlan with(final int index, final Piece piece) {
        final java.util.List<Piece> changed = new java.util.ArrayList<>(this.pieces);
        changed.set(index, piece);
        return new VillagerVillagePlan(this.villageKey, this.worldId, changed);
    }

    /**
     * One generated piece and its blocks.
     *
     * @param minX the box's lowest x
     * @param minY the box's lowest y
     * @param minZ the box's lowest z
     * @param maxX the box's highest x
     * @param maxY the box's highest y
     * @param maxZ the box's highest z
     * @param palette the distinct block data strings recorded
     * @param cells a palette index per cell, or {@link #UNRECORDED}
     * @param tracked whether the village still keeps the piece up
     * @param reason why it is no longer tracked, empty while tracked
     */
    public record Piece(
        int minX,
        int minY,
        int minZ,
        int maxX,
        int maxY,
        int maxZ,
        List<String> palette,
        int[] cells,
        boolean tracked,
        String reason
    ) {
        /** A cell the plan leaves out. */
        public static final int UNRECORDED = -1;

        /** Copies the palette and cells and checks they fit the box. */
        public Piece {
            palette = List.copyOf(palette);
            cells = cells.clone();
            Objects.requireNonNull(reason, "reason");
            if (maxX < minX || maxY < minY || maxZ < minZ || cells.length != (long) (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1)) {
                throw new IllegalArgumentException("A piece has one cell for each block of its box.");
            }
            for (int cell : cells) {
                if (cell < UNRECORDED || cell >= palette.size()) {
                    throw new IllegalArgumentException("A cell names a palette entry or none.");
                }
            }
        }

        /** @return the cells, a copy */
        @Override
        public int[] cells() {
            return this.cells.clone();
        }

        /** @return the number of blocks recorded */
        public int recordedBlocks() {
            return (int) Arrays.stream(this.cells).filter(cell -> cell != UNRECORDED).count();
        }

        /**
         * Reads a recorded cell.
         *
         * @param index the cell's index, x fastest, then z, then y
         * @return its block data, or null when it is not recorded
         */
        public String blockAt(final int index) {
            return this.cells[index] == UNRECORDED ? null : this.palette.get(this.cells[index]);
        }

        /** @return how many cells the box holds */
        public int size() {
            return this.cells.length;
        }

        /** @return the x of a cell index */
        public int x(final int index) {
            return this.minX + index % (this.maxX - this.minX + 1);
        }

        /** @return the z of a cell index */
        public int z(final int index) {
            return this.minZ + index / (this.maxX - this.minX + 1) % (this.maxZ - this.minZ + 1);
        }

        /** @return the y of a cell index */
        public int y(final int index) {
            return this.minY + index / ((this.maxX - this.minX + 1) * (this.maxZ - this.minZ + 1));
        }

        /** @return whether the piece holds a recorded bed, making it a house */
        public boolean house() {
            return this.palette.stream().anyMatch(VillagerPlanBlocks::bedHead);
        }

        /**
         * Stops tracking the piece.
         *
         * @param why the reason, for a log or a command
         * @return the piece, no longer tracked
         */
        public Piece untracked(final String why) {
            return new Piece(this.minX, this.minY, this.minZ, this.maxX, this.maxY, this.maxZ, this.palette, this.cells, false, why);
        }

        /**
         * Tracks the piece again, once what stopped its tracking turns out not to hold.
         *
         * @return the piece, tracked
         */
        public Piece retracked() {
            return new Piece(this.minX, this.minY, this.minZ, this.maxX, this.maxY, this.maxZ, this.palette, this.cells, true, "");
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof Piece piece && this.minX == piece.minX && this.minY == piece.minY && this.minZ == piece.minZ
                && this.maxX == piece.maxX && this.maxY == piece.maxY && this.maxZ == piece.maxZ
                && this.palette.equals(piece.palette) && Arrays.equals(this.cells, piece.cells)
                && this.tracked == piece.tracked && this.reason.equals(piece.reason);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.minX, this.minY, this.minZ, this.maxX, this.maxY, this.maxZ, this.palette,
                Arrays.hashCode(this.cells), this.tracked, this.reason);
        }

        @Override
        public String toString() {
            return "Piece[" + this.minX + "," + this.minY + "," + this.minZ + " to " + this.maxX + "," + this.maxY + "," + this.maxZ
                + ", " + this.recordedBlocks() + " blocks, " + (this.tracked ? "tracked" : "untracked: " + this.reason) + "]";
        }
    }
}
