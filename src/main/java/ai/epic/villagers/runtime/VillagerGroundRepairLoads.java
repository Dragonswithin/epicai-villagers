package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.mining.VillagerDirtPitLayout;
import ai.epic.villagers.plan.VillagerGroundDamageStore;
import ai.epic.villagers.plan.VillagerRepairItems;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Sizes a ground repair supply trip from recorded work at one excavation. Dirt pits contribute
 * all measured holes with the same role (surface or lower fill), including layers which cannot
 * be placed yet. For explosion damage only face-connected cells using the same item count.
 * These observations are rebuilt from the ordinary pit survey and ground journal on the server
 * thread. They neither reserve inventory nor admit a placement.
 */
final class VillagerGroundRepairLoads {
    /** Core supports at most one stack per chest transfer. */
    static final int STACK = 64;
    private final Map<String, Map<Integer, Pit>> pits = new HashMap<>();

    /** A world block position within the village being repaired. */
    record Point(int x, int y, int z) { }

    /** Remaining verified holes for the two material roles in a single pit. */
    private record Pit(Set<Point> top, Set<Point> lower) { }

    void observe(final String village, final int number, final List<VillagerDirtPitLayout.Cell> holes) {
        final var byPit = this.pits.computeIfAbsent(village, ignored -> new HashMap<>());
        if (holes.isEmpty()) {
            byPit.remove(number);
            if (byPit.isEmpty()) {
                this.pits.remove(village);
            }
            return;
        }
        final Pit pit = new Pit(new HashSet<>(), new HashSet<>());
        for (var hole : holes) {
            (hole.layer() == 0 ? pit.top() : pit.lower()).add(new Point(hole.x(), hole.y(), hole.z()));
        }
        byPit.put(number, pit);
    }

    void settled(final String village, final Point cell) {
        for (Pit pit : this.pits.getOrDefault(village, Map.of()).values()) {
            pit.top().remove(cell);
            pit.lower().remove(cell);
        }
    }

    void forget(final String village) {
        this.pits.remove(village);
    }

    /** Whether a surveyed pit still has a cell in this load, including a layer not yet journaled. */
    boolean pending(final String village, final Set<Point> site) {
        return this.pits.getOrDefault(village, Map.of()).values().stream().anyMatch(pit ->
            !java.util.Collections.disjoint(pit.top(), site) || !java.util.Collections.disjoint(pit.lower(), site));
    }

    /** One immutable projection of the journal and one set of pit roles per ground selection pass. */
    Groups groups(final String village, final List<VillagerGroundDamageStore.Cell> remaining) {
        return new Groups(this.pits.getOrDefault(village, Map.of()), remaining);
    }

    /**
     * Shares pure block-to-item translation and connected footprints across the builders considered
     * together. A settled cell invalidates its component before the next selection. A Job retains
     * only its immutable site, never this index or any chest, inventory or terrain observation.
     */
    static final class Groups {
        private final Map<Integer, Pit> pits;
        private final List<VillagerGroundDamageStore.Cell> journal;
        private final Map<String, Optional<ItemKey>> items = new HashMap<>();
        private final Map<Point, Set<Point>> components = new HashMap<>();
        private final Set<Point> removed = new HashSet<>();
        private Map<Point, ItemKey> ordinary;

        private Groups(Map<Integer, Pit> pits, List<VillagerGroundDamageStore.Cell> journal) {
            this.pits = pits;
            this.journal = journal;
        }

        Optional<ItemKey> item(String data) {
            return this.items.computeIfAbsent(data, VillagerRepairItems::item);
        }

        void settled(Point point) {
            this.removed.add(point);
            if (this.ordinary != null) this.ordinary.remove(point);
            final Set<Point> old = this.components.get(point);
            if (old != null) old.forEach(this.components::remove);
        }

        Set<Point> at(Point start, ItemKey item) {
            if (this.removed.contains(start)) return Set.of();
            for (Pit pit : this.pits.values()) {
                if (pit.top().contains(start)) return Set.copyOf(pit.top());
                if (pit.lower().contains(start)) return Set.copyOf(pit.lower());
            }
            if (this.ordinary == null) {
                this.ordinary = new HashMap<>();
                for (var cell : this.journal) {
                    final Point point = new Point(cell.x(), cell.y(), cell.z());
                    this.item(cell.blockData()).ifPresent(material -> this.ordinary.put(point, material));
                }
                for (Pit pit : this.pits.values()) {
                    pit.top().forEach(this.ordinary::remove);
                    pit.lower().forEach(this.ordinary::remove);
                }
                this.removed.forEach(this.ordinary::remove);
            }
            if (!item.equals(this.ordinary.get(start))) return Set.of();
            final Set<Point> previous = this.components.get(start);
            if (previous != null) return previous;
            final Set<Point> visited = new HashSet<>();
            final ArrayDeque<Point> queue = new ArrayDeque<>();
            visited.add(start);
            queue.add(start);
            while (!queue.isEmpty()) {
                final Point cell = queue.removeFirst();
                this.visit(new Point(cell.x() - 1, cell.y(), cell.z()), item, visited, queue);
                this.visit(new Point(cell.x() + 1, cell.y(), cell.z()), item, visited, queue);
                this.visit(new Point(cell.x(), cell.y() - 1, cell.z()), item, visited, queue);
                this.visit(new Point(cell.x(), cell.y() + 1, cell.z()), item, visited, queue);
                this.visit(new Point(cell.x(), cell.y(), cell.z() - 1), item, visited, queue);
                this.visit(new Point(cell.x(), cell.y(), cell.z() + 1), item, visited, queue);
            }
            final Set<Point> site = Set.copyOf(visited);
            site.forEach(point -> this.components.put(point, site));
            return site;
        }

        private void visit(Point point, ItemKey item, Set<Point> visited, ArrayDeque<Point> queue) {
            if (item.equals(this.ordinary.get(point)) && visited.add(point)) queue.addLast(point);
        }
    }

    /** Upper bound from native storage cells; Core checks exact item components at transfer. */
    static int headroom(final InventorySnapshot snapshot, final ItemKey item) {
        int space = 0;
        for (var slot : snapshot.slots()) {
            if (slot.item().isEmpty()) {
                return STACK;
            }
            final var held = slot.item().orElseThrow();
            if (held.key().equals(item)) {
                space += held.maxStackSize() - held.amount();
            }
        }
        return Math.min(STACK, space);
    }
}
