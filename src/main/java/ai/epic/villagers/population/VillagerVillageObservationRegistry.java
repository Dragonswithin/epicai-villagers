package ai.epic.villagers.population;

import io.papermc.paper.event.packet.PlayerChunkLoadEvent;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.generator.structure.GeneratedStructure;
import org.bukkit.generator.structure.Structure;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Discovers generated villages only from chunks Paper has already sent to a player.
 *
 * <p>Chunk-load packets queue the chunk; a server-thread drain of at most
 * {@link #MAX_CHUNKS_PER_TICK} chunks per tick reads the generated village structures and keeps
 * one stable center per structure. Nothing here loads a chunk.</p>
 */
final class VillagerVillageObservationRegistry implements
    Listener,
    VillagerPopulationCoordinator.VillageCenters {
    static final int MAX_CHUNKS_PER_TICK = 16;
    private final JavaPlugin plugin;
    private final Map<ChunkKey, PendingChunk> pending = new LinkedHashMap<>();
    private final Map<String, Location> centers = new LinkedHashMap<>();
    private BukkitTask drainTask;
    private boolean started;

    VillagerVillageObservationRegistry(final JavaPlugin plugin) {
        this.plugin = java.util.Objects.requireNonNull(plugin, "plugin");
    }

    /** {@inheritDoc} */
    @Override
    public void start() {
        if (this.started) {
            throw new IllegalStateException("Village observation is already started.");
        }
        this.started = true;
        this.plugin.getServer().getPluginManager().registerEvents(this, this.plugin);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player != null && player.isOnline()) {
                for (Chunk chunk : player.getSentChunks()) {
                    this.queue(player, chunk);
                }
            }
        }
    }

    /** {@inheritDoc} */
    @Override
    public void stop() {
        this.started = false;
        HandlerList.unregisterAll(this);
        if (this.drainTask != null) {
            this.drainTask.cancel();
            this.drainTask = null;
        }
        this.pending.clear();
        this.centers.clear();
    }

    /** {@inheritDoc} */
    @Override
    public List<Location> centers() {
        return this.centers.values().stream()
            .sorted(Comparator
                .comparing((Location center) -> center.getWorld().getUID().toString())
                .thenComparingDouble(Location::getX)
                .thenComparingDouble(Location::getZ))
            .map(Location::clone)
            .toList();
    }

    /**
     * Queues a player-sent chunk for structure inspection.
     *
     * @param event Paper chunk-load packet event
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChunkLoad(final PlayerChunkLoadEvent event) {
        if (Bukkit.isPrimaryThread()) {
            this.queue(event.getPlayer(), event.getChunk());
        } else {
            this.plugin.getServer().getScheduler().runTask(
                this.plugin,
                () -> this.queue(event.getPlayer(), event.getChunk())
            );
        }
    }

    private void queue(final Player player, final Chunk chunk) {
        if (!this.started || player == null || chunk == null) {
            return;
        }
        final ChunkKey key = new ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        this.pending.computeIfAbsent(key, ignored -> new PendingChunk(chunk)).add(player);
        this.scheduleDrain();
    }

    private void scheduleDrain() {
        if (this.drainTask != null || this.pending.isEmpty() || !this.started) {
            return;
        }
        this.drainTask = this.plugin.getServer().getScheduler().runTask(
            this.plugin,
            this::drainPending
        );
    }

    private void drainPending() {
        this.drainTask = null;
        final List<PendingChunk> batch = new ArrayList<>(MAX_CHUNKS_PER_TICK);
        final Iterator<PendingChunk> iterator = this.pending.values().iterator();
        while (iterator.hasNext() && batch.size() < MAX_CHUNKS_PER_TICK) {
            batch.add(iterator.next());
            iterator.remove();
        }
        for (PendingChunk observation : batch) {
            final Player viewer = observation.firstCurrentViewer();
            if (viewer == null || !observation.chunk().isLoaded()) {
                continue;
            }
            for (Location center : centersIn(
                observation.chunk(),
                VillagerVillageObservationRegistry::villageStructuresIn
            )) {
                this.centers.putIfAbsent(centerKey(center), center);
            }
        }
        this.scheduleDrain();
    }

    static List<Location> centersIn(
        final Chunk chunk,
        final Function<Chunk, Collection<GeneratedStructure>> structureReader
    ) {
        if (chunk == null || !chunk.isLoaded()) {
            return List.of();
        }
        final Collection<GeneratedStructure> structures;
        try {
            structures = structureReader.apply(chunk);
        } catch (RuntimeException failure) {
            return List.of();
        }
        if (structures == null) {
            return List.of();
        }
        final Map<String, Location> found = new LinkedHashMap<>();
        for (GeneratedStructure structure : structures) {
            if (structure == null || structure.getBoundingBox() == null) {
                continue;
            }
            final Location center = new Location(
                chunk.getWorld(),
                structure.getBoundingBox().getCenterX(),
                structure.getBoundingBox().getCenterY(),
                structure.getBoundingBox().getCenterZ()
            ).toCenterLocation();
            found.putIfAbsent(centerKey(center), center);
        }
        return found.values().stream().map(Location::clone).toList();
    }

    private static Collection<GeneratedStructure> villageStructuresIn(final Chunk chunk) {
        final List<GeneratedStructure> structures = new ArrayList<>();
        for (Structure structure : villageStructures()) {
            try {
                structures.addAll(chunk.getStructures(structure));
            } catch (RuntimeException ignored) {
                // One unavailable registry entry must not hide the other village types.
            }
        }
        return List.copyOf(structures);
    }

    private static List<Structure> villageStructures() {
        return List.of(
            Structure.VILLAGE_DESERT,
            Structure.VILLAGE_PLAINS,
            Structure.VILLAGE_SAVANNA,
            Structure.VILLAGE_SNOWY,
            Structure.VILLAGE_TAIGA
        );
    }

    private static String centerKey(final Location center) {
        return center.getWorld().getUID() + ":" + center.getBlockX() + ":"
            + center.getBlockY() + ":" + center.getBlockZ();
    }

    private record ChunkKey(UUID worldUuid, int chunkX, int chunkZ) {
    }

    private static final class PendingChunk {
        private final Chunk chunk;
        private final Map<UUID, Player> viewers = new LinkedHashMap<>();

        private PendingChunk(final Chunk chunk) {
            this.chunk = chunk;
        }

        private void add(final Player player) {
            this.viewers.putIfAbsent(player.getUniqueId(), player);
        }

        private Chunk chunk() {
            return this.chunk;
        }

        private Player firstCurrentViewer() {
            for (Player viewer : this.viewers.values()) {
                if (viewer != null
                    && viewer.isOnline()
                    && viewer.getWorld().getUID().equals(this.chunk.getWorld().getUID())
                    && viewer.isChunkSent(this.chunk)) {
                    return viewer;
                }
            }
            return null;
        }
    }
}
