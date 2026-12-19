package ai.epic.villagers.runtime;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.function.Consumer;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;

/**
 * Remembers where players planted saplings, so foresters leave the trees that grow from them (the maintainer,
 * 2026-10-28: foresters cut down the trees inside the wall unless a player planted them).
 *
 * <p>A Paper listener ({@link BlockPlaceEvent}, monitor priority, not cancelled) records each
 * sapling a player places as its world and block cell. Villagers' own saplings go in through Core's
 * world actions, which raise no such event, so only players' plantings are kept. A tree counts as a
 * player's ({@link #planted}) when a recorded cell lies within one block of its trunk's base,
 * which covers the four saplings of a 2x2 trunk. Records are kept for good in the
 * {@code player_saplings} table of {@link VillagerDatabase}, one row per planting; they belong to
 * the player's tree, not a village, so forgetting a village keeps them. An unreadable table is
 * logged and leaves provenance UNKNOWN, withholding forestry admission. Accepted player edits of a forester seed
 * also revoke pending growth at that exact cell. Breaking a player sapling leaves its historical tree-protection
 * record intact. Each new historical cell replaces the in-memory revision used by active cuts. Server-thread only.</p>
 */
public final class VillagerPlayerSaplings implements Listener {
    private static final Set<String> FORESTER_SEEDS = java.util.Arrays.stream(VillagerTreeKind.values())
        .map(kind -> kind.sapling().value()).collect(java.util.stream.Collectors.toUnmodifiableSet());
    private final VillagerDatabase database;
    private final Logger logger;
    private Consumer<VillagerUnattendedGrowth.Cell> edit = cell -> { };
    private boolean readable=true;
    boolean readable(){return this.readable;}
    private final Set<String> cells = new LinkedHashSet<>();
    private Object revision = new Object();

    Object revision() { return revision; }

    /**
     * Creates the record and reads what is kept.
     *
     * @param database the open database, or null to keep nothing
     * @param logger plugin logger, for an unreadable or unwritable table
     */
    public VillagerPlayerSaplings(final VillagerDatabase database, final Logger logger) {
        this.database = database;
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
        if (database != null) {
            try {
                this.cells.addAll(stored(database));
            } catch (IOException failure) {
                this.readable=false;logger.warning("Player saplings not read (" + failure.getMessage() + "); tree ownership remains unknown.");
            }
        }
    }

    /**
     * Reads the kept plantings.
     *
     * @param database the open database
     * @return cells as {@code world:x:y:z}
     * @throws IOException on a failed read
     */
    public static Set<String> stored(final VillagerDatabase database) throws IOException {
        return database.read(connection -> {
            final Set<String> read = new LinkedHashSet<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT world_id, x, y, z FROM player_saplings");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    read.add(row.getString("world_id") + ":" + row.getInt("x") + ":" + row.getInt("y") + ":" + row.getInt("z"));
                }
            }
            return read;
        });
    }

    /**
     * Writes the cells an older build kept, inside the import's transaction.
     *
     * @param database the open database
     * @param cells cells as {@code world:x:y:z}
     * @throws IOException on a malformed cell or a failed write
     */
    public static void importCells(final VillagerDatabase database, final java.util.Collection<String> cells) throws IOException {
        database.write(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "INSERT OR IGNORE INTO player_saplings (world_id, x, y, z) VALUES (?, ?, ?, ?)")) {
                for (String cell : cells) {
                    final String[] part = cell.split(":");
                    try {
                        statement.setString(1, UUID.fromString(part[0]).toString());
                        statement.setInt(2, Integer.parseInt(part[1]));
                        statement.setInt(3, Integer.parseInt(part[2]));
                        statement.setInt(4, Integer.parseInt(part[3]));
                    } catch (RuntimeException malformed) {
                        throw new IOException("Malformed player sapling cell: " + cell, malformed);
                    }
                    statement.executeUpdate();
                }
            }
        });
    }

    /** Binds accepted edits to the growth owner once its durable records have been restored. */
    void onSeedEdit(final Consumer<VillagerUnattendedGrowth.Cell> listener) {
        this.edit = java.util.Objects.requireNonNull(listener);
    }

    /** Records the player's new sapling and withdraws old growth even when both species match. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(final BlockPlaceEvent event) {
        if (!event.canBuild()) {
            return;
        }
        final Block block = event.getBlockPlaced();
        final boolean plantedSeed = foresterSeed(block.getType());
        if (plantedSeed || Tag.SAPLINGS.isTagged(block.getType())) {
            this.record(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
        }
        if (plantedSeed || foresterSeed(event.getBlockReplacedState().getType())) {
            this.edited(block);
        }
    }

    /** Breaking a seed ends its original growth before a same-species replacement can receive queued ticks. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(final BlockBreakEvent event) {
        if (foresterSeed(event.getBlock().getType())) {
            this.edited(event.getBlock());
        }
    }

    private void edited(final Block block) {
        this.edit.accept(new VillagerUnattendedGrowth.Cell(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ()));
    }

    private static boolean foresterSeed(final Material material) {
        return FORESTER_SEEDS.contains(material.getKey().toString());
    }

    /**
     * Records a player's sapling and keeps the record on disk.
     *
     * @param world world id
     * @param x block x
     * @param y block y
     * @param z block z
     */
    void record(final UUID world, final int x, final int y, final int z) {
        if (!this.cells.add(cell(world, x, y, z))) return;
        this.revision = new Object();
        if (this.database != null) {
            try {
                this.database.write(connection -> {
                    try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT OR IGNORE INTO player_saplings (world_id, x, y, z) VALUES (?, ?, ?, ?)")) {
                        statement.setString(1, world.toString());
                        statement.setInt(2, x);
                        statement.setInt(3, y);
                        statement.setInt(4, z);
                        statement.executeUpdate();
                    }
                });
            } catch (IOException failure) {
                this.readable=false;this.logger.warning("Player sapling not kept (" + failure.getMessage() + ").");
            }
        }
    }

    /**
     * Whether a player planted the tree.
     *
     * @param world the tree's world
     * @param tree a tree
     * @return true when a player's sapling was recorded within one block of the trunk's base
     */
    public boolean planted(final UUID world, final VillagerTree tree) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = -1; dy <= 1; dy++) {
                    if (this.cells.contains(cell(world, tree.x() + dx, tree.baseY() + dy, tree.z() + dz))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Known player plantings exclude any overlapping growth request. A forester seed also needs readable provenance. */
    boolean mayGrow(final VillagerUnattendedGrowth.Cell location, final boolean foresterSeed) {
        return (!foresterSeed || this.readable) && !this.cells.contains(cell(location.worldId(), location.x(), location.y(), location.z()));
    }

    private static String cell(final UUID world, final int x, final int y, final int z) {
        return world + ":" + x + ":" + y + ":" + z;
    }
}
