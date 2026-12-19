package ai.epic.villagers.runtime;

import ai.epic.core.api.world.BlockSide;
import ai.epic.core.api.world.SurveyedBuilding;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.bukkit.World;

/** Selects two real indoor floor cells without occupying a door, a permanent bed, or its remaining approach. */
final class VillagerGuestBedFloors {
    record Cell(int x, int y, int z) {
        Cell beside(final BlockSide side) {
            return new Cell(this.x + (side == BlockSide.EAST ? 1 : side == BlockSide.WEST ? -1 : 0), this.y,
                this.z + (side == BlockSide.SOUTH ? 1 : side == BlockSide.NORTH ? -1 : 0));
        }
        int distance(final Cell other) { return Math.abs(this.x - other.x) + Math.abs(this.y - other.y) + Math.abs(this.z - other.z); }
    }
    record Site(Cell foot, BlockSide facing) {
        Cell head() { return this.foot.beside(this.facing); }
        String placedState() { return "minecraft:straw_bed[facing=" + this.facing.name().toLowerCase(java.util.Locale.ROOT) + ",part=foot,occupied=false]"; }
    }
    interface Cells {
        /** Whether this cell can be read without loading a chunk; false is unknown, never absence. */
        boolean known(World world, Cell cell);
        /** True only for loaded actual air; unknown is false. */
        Optional<String> airKey(World world, Cell cell);
        default boolean air(final World world, final Cell cell) { return this.airKey(world,cell).isPresent(); }
        /** True only when a loaded block supports the whole upper face. */
        boolean supports(World world, Cell cell);
        /** True for a loaded actual roof block; unknown is false. */
        boolean roof(World world, Cell cell);
        boolean straw(World world, Cell cell);
    }
    private enum Clearance { NOT_CONFIRMED_AIR, HEADROOM_UNCONFIRMED, SUPPORT_UNCONFIRMED, ROOF_UNCONFIRMED, CLEAR }
    private static final List<BlockSide> SIDES = List.of(BlockSide.NORTH, BlockSide.EAST, BlockSide.SOUTH, BlockSide.WEST);
    private final Cells cells;
    private record Search(java.util.UUID world, Cell permanentBed) { }
    private final java.util.Map<Search,Integer> offsets = new java.util.HashMap<>();
    private final java.util.Map<Search,String> decisions = new java.util.HashMap<>();
    private static final int CANDIDATES_PER_PASS = 32;

    VillagerGuestBedFloors(final Cells cells) { this.cells = cells; }

    static Cells paper() {
        return new Cells() {
            private Optional<org.bukkit.block.Block> block(final World world, final Cell cell) {
                return cell.y() >= world.getMinHeight() && cell.y() < world.getMaxHeight()
                    && world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)
                    ? Optional.of(world.getBlockAt(cell.x(), cell.y(), cell.z())) : Optional.empty();
            }
            @Override public boolean known(final World world, final Cell cell) {
                return cell.y()>=world.getMinHeight() && cell.y()<world.getMaxHeight() && world.isChunkLoaded(cell.x()>>4,cell.z()>>4);
            }
            @Override public Optional<String> airKey(final World world, final Cell cell) {
                return this.block(world,cell).filter(block -> block.getType().isAir()).map(block -> block.getType().getKey().toString());
            }
            @Override public boolean supports(final World world, final Cell cell) {
                return this.block(world, cell).map(block -> block.getCollisionShape().getBoundingBoxes().stream().anyMatch(box ->
                    box.getMinX() <= 0 && box.getMaxX() >= 1 && box.getMinZ() <= 0 && box.getMaxZ() >= 1 && box.getMaxY() == 1)).orElse(false);
            }
            @Override public boolean roof(final World world, final Cell cell) {
                return this.block(world, cell).map(block -> !block.isPassable()).orElse(false);
            }
            @Override public boolean straw(final World world, final Cell cell) {
                return this.block(world, cell).map(block -> block.getType().getKey().toString().equals("minecraft:straw_bed")).orElse(false);
            }
        };
    }

    Optional<Site> choose(final World world, final SurveyedBuilding house, final Cell permanentBed, final Set<Cell> reserved) {
        final Search search = new Search(world.getUID(),permanentBed);
        final int minX = (int) Math.floor(house.minimum().x());
        final int minZ = (int) Math.floor(house.minimum().z());
        final int maxX = (int) Math.floor(house.maximum().x());
        final int maxZ = (int) Math.floor(house.maximum().z());
        if ((long) (maxX - minX + 1) * (maxZ - minZ + 1) > 4_096 || maxX < minX || maxZ < minZ) { return this.rejected(search,"invalid_or_large_bounds"); }
        final Set<Cell> floor = new HashSet<>();
        int unknownColumns=0;
        final var rejected=new java.util.EnumMap<Clearance,Integer>(Clearance.class);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                final Cell at = new Cell(x, permanentBed.y(), z);
                final Clearance clearance=this.clearance(world,at);
                if (clearance==Clearance.CLEAR) { floor.add(at); }
                else {
                    rejected.merge(clearance,1,Integer::sum);
                    if (!this.cells.known(world,at) || !this.cells.known(world,new Cell(x,permanentBed.y()-1,z))
                        || !this.cells.known(world,new Cell(x,permanentBed.y()+1,z))) { unknownColumns++; }
                }
            }
        }
        final String floorContext=" clear="+floor.size()+" unknown_columns="+unknownColumns+" rejected="+rejected;
        final List<Cell> doors = house.doorways().stream().map(door -> new Cell((int) Math.floor(door.inside().x()),
            (int) Math.floor(door.inside().y()), (int) Math.floor(door.inside().z())))
            .filter(at -> at.y() == permanentBed.y()).distinct().toList();
        if (doors.isEmpty() || !floor.containsAll(doors)) { return this.rejected(search,"no_clear_same_level_door doors="+doors.size()+floorContext); }
        final Set<Cell> bedside = new HashSet<>();
        SIDES.stream().map(permanentBed::beside).filter(floor::contains).forEach(bedside::add);
        if (bedside.isEmpty()) { return this.rejected(search,"no_clear_bedside"+floorContext); }
        final Set<Cell> unreserved = new HashSet<>(floor);
        unreserved.removeAll(reserved);
        final Set<Cell> accessible = connected(doors.getFirst(),unreserved);
        if (!accessible.containsAll(doors) || bedside.stream().noneMatch(accessible::contains)) { return this.rejected(search,"door_or_bedside_disconnected"+floorContext); }
        final List<Site> choices = new ArrayList<>();
        for (Cell foot : accessible) {
            for (BlockSide facing : SIDES) {
                final Site site = new Site(foot, facing);
                if (!accessible.contains(site.head()) || reserved.contains(foot) || reserved.contains(site.head())
                    || doors.stream().anyMatch(door -> door.equals(foot) || door.equals(site.head()))) { continue; }
                choices.add(site);
            }
        }
        choices.sort(Comparator.comparingInt((Site site) -> site.foot().distance(permanentBed))
            .thenComparingInt(site -> site.foot().x()).thenComparingInt(site -> site.foot().z()).thenComparing(site -> site.facing().name()));
        if (choices.isEmpty()) { this.offsets.remove(search); return this.rejected(search,"no_two_cell_pair accessible="+accessible.size()+floorContext); }
        final int start = Math.floorMod(this.offsets.getOrDefault(search,0),choices.size());
        for (int checked=0; checked<Math.min(CANDIDATES_PER_PASS,choices.size()); checked++) {
            final int index=(start+checked)%choices.size();
            final Site site=choices.get(index);
            final Set<Cell> remaining = new HashSet<>(accessible);
            remaining.remove(site.foot());
            remaining.remove(site.head());
            final Set<Cell> reached = connected(doors.getFirst(), remaining);
            this.offsets.put(search,(index+1)%choices.size());
            if (reached.size()==remaining.size() && reached.containsAll(doors) && bedside.stream().anyMatch(reached::contains)) {
                this.decisions.put(search,"selected "+site);
                return Optional.of(site);
            }
        }
        return this.rejected(search,"candidate_window_blocked checked="+Math.min(CANDIDATES_PER_PASS,choices.size())
            +" candidates="+choices.size()+" next="+this.offsets.get(search)); // Continue next turn.
    }

    String lastDecision(final World world, final Cell permanentBed) {
        return this.decisions.getOrDefault(new Search(world.getUID(),permanentBed),"not_checked");
    }
    private Optional<Site> rejected(final Search search, final String reason) {
        this.decisions.put(search,reason);
        return Optional.empty();
    }

    Optional<String> placementAir(final World world, final Site site) {
        return this.clear(world,site.foot()) && this.clear(world,site.head()) ? this.cells.airKey(world,site.foot()) : Optional.empty();
    }

    List<Cell> existing(final World world, final SurveyedBuilding house, final int y) {
        final int minX = (int) Math.floor(house.minimum().x());
        final int minZ = (int) Math.floor(house.minimum().z());
        final int maxX = (int) Math.floor(house.maximum().x());
        final int maxZ = (int) Math.floor(house.maximum().z());
        if ((long) (maxX-minX+1) * (maxZ-minZ+1) > 4_096) { return List.of(); }
        final List<Cell> found = new ArrayList<>();
        for (int x=minX;x<=maxX;x++) {
            for (int z=minZ;z<=maxZ;z++) {
                final Cell at = new Cell(x,y,z);
                if (this.cells.straw(world,at)) { found.add(at); }
            }
        }
        return List.copyOf(found);
    }

    boolean clear(final World world, final Cell cell) { return this.clearance(world,cell)==Clearance.CLEAR; }

    private Clearance clearance(final World world, final Cell cell) {
        return this.cells.air(world,cell) ? this.supportClearance(world,cell) : Clearance.NOT_CONFIRMED_AIR;
    }

    boolean supported(final World world, final Cell cell) { return this.supportClearance(world,cell)==Clearance.CLEAR; }

    private Clearance supportClearance(final World world, final Cell cell) {
        if (!this.cells.air(world,new Cell(cell.x(),cell.y()+1,cell.z()))) { return Clearance.HEADROOM_UNCONFIRMED; }
        if (!this.cells.supports(world,new Cell(cell.x(),cell.y()-1,cell.z()))) { return Clearance.SUPPORT_UNCONFIRMED; }
        for (int up=2;up<=VillagerDailyRhythmCoordinator.ROOF_BLOCKS+1;up++) {
            if (this.cells.roof(world,new Cell(cell.x(),cell.y()+up,cell.z()))) { return Clearance.CLEAR; }
        }
        return Clearance.ROOF_UNCONFIRMED;
    }

    private static Set<Cell> connected(final Cell start, final Set<Cell> floor) {
        final Set<Cell> seen = new HashSet<>();
        final ArrayDeque<Cell> queue = new ArrayDeque<>();
        if (floor.contains(start)) { seen.add(start); queue.add(start); }
        while (!queue.isEmpty()) {
            final Cell at = queue.removeFirst();
            for (BlockSide side : SIDES) {
                final Cell next = at.beside(side);
                if (floor.contains(next) && seen.add(next)) { queue.addLast(next); }
            }
        }
        return seen;
    }
}
