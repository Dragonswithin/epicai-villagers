package ai.epic.villagers.runtime;

import java.util.ArrayList;
import java.util.List;

/** Physical enclosure footprint for the existing farmer-pen order; no animals or goods are created. */
final class VillagerAnimalPenLayout {
    static final int SIDE = 7;

    enum Part { FENCE, GATE }
    record Column(int x, int z) { }
    record Block(int x, int y, int z, Part part) { }

    /** Feet-level fence line, with a north-side gate and actual walking cells on either side. */
    record Site(int minX, int feetY, int minZ) {
        List<Block> perimeter() {
            return this.perimeter(false);
        }

        List<Block> perimeter(final boolean wide) {
            final List<Block> blocks=new ArrayList<>();
            for (int x=minX; x<minX+SIDE; x++) {
                for (int z=minZ; z<minZ+SIDE; z++) {
                    if (x!=minX && x!=minX+SIDE-1 && z!=minZ && z!=minZ+SIDE-1) { continue; }
                    blocks.add(new Block(x,feetY,z,(x==minX+SIDE/2 || wide && x==minX+SIDE/2+1) && z==minZ ? Part.GATE : Part.FENCE));
                }
            }
            return List.copyOf(blocks);
        }

        List<Column> footprint() {
            final List<Column> columns=new ArrayList<>();
            for (int x=minX; x<minX+SIDE; x++) {
                for (int z=minZ; z<minZ+SIDE; z++) { columns.add(new Column(x,z)); }
            }
            return List.copyOf(columns);
        }

        Column insideGate() { return new Column(minX+SIDE/2,minZ+1); }
        Column outsideGate() { return new Column(minX+SIDE/2,minZ-1); }
        List<Column> approaches(final boolean wide) {
            return wide ? List.of(this.outsideGate(),new Column(minX+SIDE/2+1,minZ-1)) : List.of(this.outsideGate());
        }
        boolean contains(final int x, final int z) { return x>=minX && x<minX+SIDE && z>=minZ && z<minZ+SIDE; }
    }

    private VillagerAnimalPenLayout() { }
}
