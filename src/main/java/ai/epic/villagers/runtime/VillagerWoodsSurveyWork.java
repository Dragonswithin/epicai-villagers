package ai.epic.villagers.runtime;

import ai.epic.core.api.world.GroundColumn;
import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundReadRequest;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Accumulates one saved-woods observation for {@link VillagerSavedTrees}. The server thread
 * enumerates and consumes original Core pages in radius order. An overlapping column in the
 * wider ring replaces the previous fact and tree hint. The final lists transfer to the host
 * without a second scan or copy of the whole ground footprint. Distances order the hints;
 * equal-distance columns are ordered by coordinates.
 */
final class VillagerWoodsSurveyWork {
    private static final int MARGIN = VillagerSavedTrees.WIDE_RADIUS_BLOCKS + 1;
    private static final int WIDTH = 2 * MARGIN + 1;
    private static final int PAGE = GroundReadRequest.MAXIMUM_COLUMNS;
    private final UUID world;
    private final int originX, originZ;
    // Only rows actually visited acquire an index. Zero means there is no fact for that coordinate.
    private final int[][] positions = new int[WIDTH][];
    private final Pages<GroundColumnFact> facts = new Pages<>();
    private final TreeSet<VillagerTree> hints;
    private final Pages<VillagerTree> ordered = new Pages<>();
    private Iterator<VillagerTree> finishing;
    private boolean complete;

    VillagerWoodsSurveyWork(UUID world, double centerX, double centerZ) {
        this.world = world;
        this.originX = (int) Math.floor(centerX);
        this.originZ = (int) Math.floor(centerZ);
        this.hints = new TreeSet<>(Comparator.comparingDouble((VillagerTree t) -> t.horizontalDistanceSquared(centerX, centerZ))
            .thenComparingInt(VillagerTree::x).thenComparingInt(VillagerTree::z));
    }

    void add(GroundColumnFact fact) {
        if (this.finishing != null) throw new IllegalStateException("Woods read sealed");
        int x = fact.x() - originX + MARGIN, z = fact.z() - originZ + MARGIN;
        int[] row = this.positions[x];
        if (row == null) this.positions[x] = row = new int[WIDTH];
        int index = row[z] - 1;
        if (index < 0) {
            this.facts.append(fact);
            row[z] = this.facts.size();
        } else {
            var replaced = this.facts.replace(index, fact);
            VillagerTreeColumns.tree(this.world, replaced).ifPresent(this.hints::remove);
        }
        VillagerTreeColumns.tree(this.world, fact).ifPresent(this.hints::add);
    }

    boolean hasTrees() {
        return !this.hints.isEmpty();
    }

    /** Bounds even a forest in which every original column contained a trunk. */
    boolean finishPage() {
        if (this.finishing == null) {
            this.finishing = this.hints.iterator();
        }
        int left = PAGE;
        while (left-- > 0 && this.finishing.hasNext()) this.ordered.append(this.finishing.next());
        this.complete = !this.finishing.hasNext();
        return this.complete;
    }

    List<VillagerTree> trees() {
        if (!this.complete) throw new IllegalStateException("Woods read incomplete");
        return this.ordered;
    }

    List<GroundColumnFact> facts() {
        if (!this.complete) throw new IllegalStateException("Woods read incomplete");
        return this.facts;
    }

    /** Staged pages have a read-only List interface. Extending a ring never copies earlier columns. */
    private static final class Pages<E> extends AbstractList<E> implements RandomAccess {
        private final List<List<E>> pages = new ArrayList<>();
        private int size;

        private void append(E value) {
            if (this.size % PAGE == 0) this.pages.add(new ArrayList<>(PAGE));
            this.pages.getLast().add(value);
            this.size++;
        }

        private E replace(int index, E value) {
            return this.pages.get(index / PAGE).set(index % PAGE, value);
        }

        @Override public E get(int index) {
            Objects.checkIndex(index, this.size);
            return this.pages.get(index / PAGE).get(index % PAGE);
        }

        @Override public int size() {
            return this.size;
        }
    }

    /** Produces the same x-major native requests and one-column margins without building a whole ring in one tick. */
    static final class Ring {
        private final int x, z, outer, inner, limit;
        private int dx, dz;

        Ring(int x, int z, int from, int to) {
            this.x = x;
            this.z = z;
            this.limit = to + 1;
            this.dx = -this.limit;
            this.dz = -this.limit;
            this.outer = this.limit * this.limit;
            this.inner = (from - 1) * (from - 1);
        }

        List<GroundColumn> next() {
            var columns = new ArrayList<GroundColumn>(PAGE);
            while (this.dx <= this.limit && columns.size() < PAGE) {
                int distance = this.dx * this.dx + this.dz * this.dz;
                if (distance >= this.inner && distance <= this.outer) columns.add(new GroundColumn(x + dx, z + dz));
                if (++this.dz > this.limit) {
                    this.dz = -this.limit;
                    this.dx++;
                }
            }
            return columns;
        }
    }
}
