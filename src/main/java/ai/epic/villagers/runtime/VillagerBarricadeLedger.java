package ai.epic.villagers.runtime;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Keeps every barricade block a resident placed in a door, until a resident breaks it, so that only those are ever
 * taken for a barricade (Minds, as director, 2026-11-15, after the new world's taiga village read the earth at a house
 * worldgen half buried as a barricade, and its miner broke four blocks of natural dirt at the door: a barricade the
 * village placed is to be told from natural ground by the record of what it placed, so that digging a buried house out
 * is a decision and never an accident).
 *
 * <p>{@link VillagerBarricadeSteps} records each block placed ({@link #placed}) and each broken ({@link #removed}); a
 * door read from the world after a restart ({@link VillagerBarricade#left}) holds as its barricade only the cells this
 * ledger holds with the same block, or dirt grown over ({@link #holds}). With a database ({@link #keepIn}) every change
 * is written through to {@code barricade_cells}, so a restart forgets nothing; without one it keeps them in memory, as
 * in tests.</p>
 *
 * <p>Barricades standing from a build before this one are on no record, so the first enable that keeps the ledger adopts
 * them (Minds, as director, 2026-11-15: a restart at night must not leave residents walled into their houses, and nothing
 * is to be done by hand). For {@link #ADOPT_TICKS} from the first door read, while the database's meta holds no
 * {@link #ADOPTED} mark, a barricade block in a door cell on no record is judged once ({@link #adopt}): a block only a
 * barricade would put in a doorway ({@link #UNMISTAKABLE}: planks, logs, cobblestone and the bricks) is adopted; ground
 * ({@link #GROUND}: dirt, grass, stone, sandstone) only when the ground beyond it from its door, or for an opening its
 * sides and the cell over its top, is not ground of the same kind ({@link #groundRound}), so the earth of a door worldgen
 * buried is left and a sandstone house's own walls do not count. A cell left is logged once with
 * its place. Then the mark is written and the ledger alone says what is a barricade. The cells are kept by place, not
 * by who placed them, so a barricade whose placer died stays on record for whoever opens it. The record outranks the
 * plans ({@link #structure}; villagers-review on aea99a9b): a cell on record is a barricade whatever a plan says, and a
 * placement recorded leaves that cell out of any plan that holds it, so no builder puts it back once it is opened; a
 * cell on no record that a plan records a block in is a building's own and never adopted, so a barricade's opening and a
 * repair never undo each other there.</p>
 */
final class VillagerBarricadeLedger {
    /** How long, in server ticks from the first door read, the first enable adopts barricades on no record: a game day. */
    static final long ADOPT_TICKS = 24_000L;
    /** The meta name whose presence says the barricades standing before the ledger were adopted. */
    static final String ADOPTED = "barricade_cells_adopted";
    /** Ground kinds a barricade block may share with the ground round a door: each block and the kind it is. */
    private static final Map<String, String> GROUND_KINDS = Map.of(
        "minecraft:dirt", "earth", VillagerBarricade.GROWN_OVER, "earth", "minecraft:coarse_dirt", "earth",
        "minecraft:podzol", "earth", "minecraft:rooted_dirt", "earth", "minecraft:mycelium", "earth",
        "minecraft:stone", "stone", "minecraft:sandstone", "sandstone", "minecraft:sand", "sandstone");
    /** Blocks only a barricade would put in a doorway, adopted wherever they stand in one. */
    static final java.util.Set<String> UNMISTAKABLE = java.util.stream.Stream.concat(
            VillagerDoorBarricade.BLOCKS.stream(), VillagerDoorBarricade.FORMER_BLOCKS.stream())
        .map(ai.epic.core.api.inventory.ItemKey::value)
        .filter(key -> !GROUND_KINDS.containsKey(key)).collect(java.util.stream.Collectors.toUnmodifiableSet());
    /** Barricade blocks that may be the ground itself, adopted only where the ground round the door is not. */
    static final java.util.Set<String> GROUND = java.util.Set.of("minecraft:dirt", VillagerBarricade.GROWN_OVER,
        "minecraft:stone", "minecraft:sandstone");

    private final Map<String, String> blocks = new HashMap<>();
    private boolean recordsReadable = true;

    boolean recordsReadable() { return this.recordsReadable; }

    /** Copies actual ledger coordinates in one world for a new route mutation grant. */
    java.util.Set<ai.epic.core.api.world.BlockCoordinate> cells(final UUID world) {
        final String prefix = world + ":";
        final var cells = new java.util.HashSet<ai.epic.core.api.world.BlockCoordinate>();
        for (String key : this.blocks.keySet()) {
            if (key.startsWith(prefix)) {
                final String[] xyz = key.substring(prefix.length()).split(",");
                cells.add(new ai.epic.core.api.world.BlockCoordinate(Integer.parseInt(xyz[0]),
                    Integer.parseInt(xyz[1]), Integer.parseInt(xyz[2])));
            }
        }
        return cells;
    }
    /** Whether this run adopts barricades on no record, and from which tick; set when no adoption mark is kept. */
    private boolean adopting;
    private long adoptFrom = Long.MIN_VALUE;
    /** Cells on no record already judged in the adoption, each judged and logged once. */
    private final java.util.Set<String> judged = new java.util.HashSet<>();
    private int adopted;
    private int left;
    private VillagerDatabase database;
    /** The villages' plans, as far as barricades meet them. */
    private Structure structure = (world, x, y, z) -> false;

    /** The villages' plans ({@code VillagerVillagePlans}) as barricades meet them. */
    @FunctionalInterface
    interface Structure {
        /** @return whether a cell is a block of a building its village keeps up, which no barricade is adopted as */
        boolean records(UUID world, int x, int y, int z);

        /** Leaves a cell a barricade on record stands in out of every plan, so no builder keeps that block up. */
        default void unrecord(UUID world, int x, int y, int z) {
        }
    }

    /** @param buildings the villages' plans as barricades meet them */
    void structure(final Structure buildings) {
        this.structure = Objects.requireNonNull(buildings, "buildings");
    }
    private Logger logger = Logger.getLogger(VillagerBarricadeLedger.class.getName());

    /**
     * Loads what was kept and writes every change through from now on.
     *
     * @param kept the open database
     * @param log where a failed write is said
     * @throws IOException when the kept cells cannot be read
     */
    void keepIn(final VillagerDatabase kept, final Logger log) throws IOException {
        this.recordsReadable = false;
        this.database = Objects.requireNonNull(kept, "kept");
        // The adoption's lines say what was taken up at start: written whether or not activity lines are on (live
        // 2026-11-15, b125579c: under the switch, off on the test server, not one of them was seen).
        this.logger = VillagerActivityLogger.plain(Objects.requireNonNull(log, "log"));
        kept.read(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT world_id, x, y, z, block FROM barricade_cells");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    this.blocks.put(key(UUID.fromString(row.getString(1)), row.getInt(2), row.getInt(3), row.getInt(4)), row.getString(5));
                }
            }
            return null;
        });
        this.recordsReadable = true;
        this.adopting = kept.meta(ADOPTED).isEmpty();
        if (this.adopting) {
            this.logger.info("Barricades standing from before their record was kept are adopted for a game day: planks, logs"
                + " and bricks in a door, and ground only where the ground round the door is not the same.");
        }
    }

    /**
     * Judges, once and only in the first enable's adoption, a barricade block in a door cell on no record, and records it
     * when the evidence is a resident's.
     *
     * @param world the door's world
     * @param door the door's cells
     * @param cell the cell, one of the door's
     * @param now the block in it, a barricade block
     * @param currentTick server tick
     * @return whether it was adopted, and is now on record
     */
    boolean adopt(final org.bukkit.World world, final java.util.List<int[]> door, final int[] cell, final String now, final long currentTick) {
        if (!this.adopting) {
            return false;
        }
        if (this.tick(currentTick)) {
            return false;
        }
        final String where = key(world.getUID(), cell[0], cell[1], cell[2]);
        if (this.structure.records(world.getUID(), cell[0], cell[1], cell[2]) || !this.judged.add(where)) {
            return false;
        }
        final boolean ours = UNMISTAKABLE.contains(now) || GROUND.contains(now) && !groundRound(world, door, cell, GROUND_KINDS.get(now));
        if (ours) {
            this.adopted++;
            this.placed(world.getUID(), cell, now);
            this.logger.info("A barricade block standing from before its record was kept is adopted at " + cell[0] + "," + cell[1]
                + "," + cell[2] + " (" + now + ").");
        } else {
            this.left++;
            this.logger.info("The " + now + " in the door at " + cell[0] + "," + cell[1] + "," + cell[2]
                + " is left: the ground round the door is the same, and nothing says a resident put it there.");
        }
        return ours;
    }

    /**
     * Starts the adoption's game day at the first pass and ends it once that day is over, whether or not a door was read
     * since: the mark is written and one line with its counts is said.
     *
     * @param currentTick server tick
     * @return whether the adoption is over
     */
    boolean tick(final long currentTick) {
        if (!this.adopting) {
            return true;
        }
        if (this.adoptFrom == Long.MIN_VALUE) {
            this.adoptFrom = currentTick;
        }
        if (currentTick - this.adoptFrom < ADOPT_TICKS) {
            return false;
        }
        this.adopting = false;
        this.logger.info("The barricade adoption is over: " + this.judged.size() + " door cells on no record were judged, "
            + this.adopted + " adopted as barricades and " + this.left + " left as ground; from now on only those on record are opened.");
        if (this.database != null) {
            try {
                this.database.meta(ADOPTED, java.time.Instant.now().toString());
            } catch (IOException failure) {
                this.logger.warning("The end of the barricade adoption could not be kept (" + failure.getMessage() + ").");
            }
        }
        return true;
    }

    /**
     * Whether the ground round a door cell is of that kind. Where a door block stands beside the cell, only the cells along
     * the door's way in and out are read, the cell beyond it from the door (villagers-review, 2026-11-15: in a sandstone
     * house the walls and ceiling round a doorway are sandstone, and a sandstone barricade read against them was never
     * adopted); the door block itself is no ground. With no door block beside it, an opening, its four sides outside the
     * door and the cell over the door's top are read.
     */
    private static boolean groundRound(final org.bukkit.World world, final java.util.List<int[]> door, final int[] cell, final String kind) {
        final boolean doorAlongX = doorBlock(world, cell[0] + 1, cell[1], cell[2]) || doorBlock(world, cell[0] - 1, cell[1], cell[2]);
        final boolean doorAlongZ = doorBlock(world, cell[0], cell[1], cell[2] + 1) || doorBlock(world, cell[0], cell[1], cell[2] - 1);
        final java.util.List<int[]> round = new java.util.ArrayList<>();
        if (doorAlongX || !doorAlongZ) {
            round.add(new int[] {cell[0] + 1, cell[1], cell[2]});
            round.add(new int[] {cell[0] - 1, cell[1], cell[2]});
        }
        if (doorAlongZ || !doorAlongX) {
            round.add(new int[] {cell[0], cell[1], cell[2] + 1});
            round.add(new int[] {cell[0], cell[1], cell[2] - 1});
        }
        final int top = door.stream().mapToInt(c -> c[1]).max().orElse(cell[1]);
        if (!doorAlongX && !doorAlongZ && cell[1] == top) {
            round.add(new int[] {cell[0], cell[1] + 1, cell[2]});
        }
        return round.stream()
            .filter(near -> door.stream().noneMatch(c -> c[0] == near[0] && c[1] == near[1] && c[2] == near[2]))
            .map(near -> world.getBlockAt(near[0], near[1], near[2]).getType().getKey().toString())
            .anyMatch(near -> kind.equals(GROUND_KINDS.get(near)));
    }

    private static boolean doorBlock(final org.bukkit.World world, final int x, final int y, final int z) {
        return world.getBlockAt(x, y, z).getType().name().endsWith("_DOOR");
    }

    /**
     * @param world the door's world
     * @param cell the door cell
     * @param block the block a resident placed there
     */
    void placed(final UUID world, final int[] cell, final String block) {
        this.blocks.put(key(world, cell[0], cell[1], cell[2]), block);
        // The record outranks the plan, which is only a snapshot: a plan that holds this block does so no more.
        this.structure.unrecord(world, cell[0], cell[1], cell[2]);
        this.write("INSERT INTO barricade_cells (world_id, x, y, z, block) VALUES (?, ?, ?, ?, ?)"
            + " ON CONFLICT (world_id, x, y, z) DO UPDATE SET block = excluded.block", world, cell, block);
    }

    /**
     * @param world the door's world
     * @param cell the door cell a resident broke
     */
    void removed(final UUID world, final int[] cell) {
        // Opened: a plan that captured the barricade while it stood must not have it put back as wall (villagers-review on
        // a7f59277: placed, then captured, then broken in the morning, then repaired as the house's).
        this.structure.unrecord(world, cell[0], cell[1], cell[2]);
        if (this.blocks.remove(key(world, cell[0], cell[1], cell[2])) != null) {
            this.write("DELETE FROM barricade_cells WHERE world_id = ? AND x = ? AND y = ? AND z = ?", world, cell, null);
        }
    }

    /**
     * @param world a world
     * @param x block x
     * @param y block y
     * @param z block z
     * @return whether a resident placed a barricade block there that none has broken, whatever stands there now
     */
    boolean recorded(final UUID world, final int x, final int y, final int z) {
        return this.blocks.containsKey(key(world, x, y, z));
    }

    /**
     * @param world the door's world
     * @param cell a door cell
     * @param now the block in it now
     * @return whether a resident placed that block there and none has broken it
     */
    boolean holds(final UUID world, final int[] cell, final String now) {
        // On record, it is a barricade whatever a plan says: the record is of a placement, the plan only a snapshot.
        final String placed = this.blocks.get(key(world, cell[0], cell[1], cell[2]));
        return placed != null && VillagerBarricade.stillPlaced(placed, now);
    }

    /**
     * Takes a cell off the record at once when somebody other than the village breaks or places a block in it
     * ({@link VillagerBarricadeChanges}); a cell on no record is left alone.
     *
     * @param world the cell's world
     * @param x block x
     * @param y block y
     * @param z block z
     * @param who who changed it, for the line
     */
    void changedByOther(final UUID world, final int x, final int y, final int z, final String who) {
        if (!this.blocks.containsKey(key(world, x, y, z))) {
            return;
        }
        this.removed(world, new int[] {x, y, z});
        this.logger.info("The barricade block at " + x + "," + y + "," + z + " was changed by " + who
            + ": it is on record no more, and whatever stands there now is never broken as a barricade.");
    }

    /** Cells a resident is breaking now, which the sweep leaves to that step's end. */
    private final java.util.Set<String> beingOpened = new java.util.HashSet<>();

    /**
     * @param world the cell's world
     * @param cell a cell a resident's break is under way in
     */
    void opening(final UUID world, final int[] cell) {
        this.beingOpened.add(key(world, cell[0], cell[1], cell[2]));
    }

    /**
     * @param world the cell's world
     * @param cell a cell whose break step has ended, done or not
     */
    void opened(final UUID world, final int[] cell) {
        this.beingOpened.remove(key(world, cell[0], cell[1], cell[2]));
    }

    /** Cells on record read each pass to see that the block placed still stands. */
    static final int SWEEP_CELLS = 16;
    private int sweepCursor;

    /**
     * Reads a few cells on record in loaded chunks and forgets each whose block is gone or is no longer the one placed
     * (villagers-review on bc8c28ff, the maintainer's rule on players' blocks: a player who breaks a village's barricade at night and
     * puts the same block back has placed a block of its own, and a record left standing would have the morning break take
     * it with no provenance asked). A block put back is then on no record and is never broken as a barricade.
     *
     * @param worlds a world by its id, or null when not loaded
     */
    void sweep(final java.util.function.Function<UUID, org.bukkit.World> worlds) {
        if (this.blocks.isEmpty()) {
            return;
        }
        final java.util.List<String> keys = new java.util.ArrayList<>(this.blocks.keySet());
        for (int read = 0; read < Math.min(SWEEP_CELLS, keys.size()); read++) {
            final String key = keys.get(Math.floorMod(this.sweepCursor++, keys.size()));
            if (this.beingOpened.contains(key)) {
                // A resident's break is under way: its own end takes the cell off the record and picks the block up
                // (Minds, as director, 2026-11-15: at the 22:06 dawn some 30 cells were said gone mid-opening).
                continue;
            }
            final String[] parts = key.split("[:,]");
            final org.bukkit.World world = worlds.apply(UUID.fromString(parts[0]));
            final int[] cell = {Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3])};
            if (world == null || !world.isChunkLoaded(cell[0] >> 4, cell[2] >> 4)) {
                continue;
            }
            final String now = world.getBlockAt(cell[0], cell[1], cell[2]).getType().getKey().toString();
            if (!VillagerBarricade.stillPlaced(this.blocks.get(key), now)) {
                this.removed(world.getUID(), cell);
                this.logger.info("The barricade block at " + cell[0] + "," + cell[1] + "," + cell[2] + " is gone (" + now
                    + " stands there): it is on record no more, and whatever stands there now is never broken as a barricade.");
            }
        }
    }

    private void write(final String sql, final UUID world, final int[] cell, final String block) {
        if (this.database == null) {
            return;
        }
        try {
            this.database.write(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, world.toString());
                    statement.setInt(2, cell[0]);
                    statement.setInt(3, cell[1]);
                    statement.setInt(4, cell[2]);
                    if (block != null) {
                        statement.setString(5, block);
                    }
                    statement.executeUpdate();
                }
            });
        } catch (IOException failure) {
            // Kept in memory for this run; a restart then reads the door as on no record and leaves it.
            this.logger.warning("The barricade block at " + cell[0] + "," + cell[1] + "," + cell[2] + " could not be kept ("
                + failure.getMessage() + ").");
        }
    }

    private static String key(final UUID world, final int x, final int y, final int z) {
        return world + ":" + x + "," + y + "," + z;
    }
}
