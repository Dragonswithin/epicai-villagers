package ai.epic.villagers;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;

/**
 * Minimal Bukkit world double for unit tests: a UUID, a key, a settable time (the full time, and the game time
 * with it unless set apart) and difficulty, a chunk grid that is
 * loaded except for the chunks a test lists in {@link #unloadedChunks} (as {@code "x,z"}), and a
 * sparse block map with material keys for diagnostics, defaulting to air with a stone floor on request. Exact native entity lookups read the fixture’s current entity map.
 */
public final class VillagerWorldFixture {
    /** Chunks reported unloaded, as {@code "chunkX,chunkZ"}. */
    public final java.util.Set<String> unloadedChunks = new java.util.HashSet<>();
    /** Currently loaded native entities, indexed by their original UUID. */
    public final Map<UUID, org.bukkit.entity.Entity> entities = new HashMap<>();
    private final UUID worldId;
    private final Map<Cell, Material> materials = new HashMap<>();
    private final Map<Cell, Block> blocks = new HashMap<>();
    private final World world;
    private long time;
    private Long gameTime;

    /** Creates a world with the fixture's default identity. */
    public VillagerWorldFixture() {
        this(VillagerCoreApiFixture.WORLD_ID);
    }

    /** Creates a world with an explicit identity. */
    public VillagerWorldFixture(final UUID worldId) {
        this.worldId = worldId;
        this.world = this.worldProxy();
    }

    public World world() {
        return this.world;
    }

    public UUID worldId() {
        return this.worldId;
    }

    public void time(final long value) {
        this.time = value;
        this.gameTime = null;
    }

    /**
     * Sets the game time apart from the time of day, as {@code /time set} leaves the game time and moves the other.
     *
     * @param value the world's game time
     */
    public void gameTime(final long value) {
        this.gameTime = value;
    }

    /**
     * Fills a square stone floor at the given height, for walks aimed at a body's grounded stance.
     *
     * @param y the floor's height
     * @param from the least x and z
     * @param to the greatest x and z
     */
    public void floor(final int y, final int from, final int to) {
        for (int x = from; x <= to; x++) {
            for (int z = from; z <= to; z++) {
                this.set(x, y, z, Material.STONE);
            }
        }
    }

    /** Fills a 21x21 stone floor at the given height around the origin. */
    public void floor(final int y) {
        for (int x = -10; x <= 10; x++) {
            for (int z = -10; z <= 10; z++) {
                this.set(x, y, z, Material.STONE);
            }
        }
    }

    public void set(final int x, final int y, final int z, final Material material) {
        this.materials.put(new Cell(x, y, z), material);
    }

    public Location location(final double x, final double y, final double z) {
        return new Location(this.world, x, y, z);
    }

    private Block block(final int x, final int y, final int z) {
        final Cell cell = new Cell(x, y, z);
        return this.blocks.computeIfAbsent(cell, ignored ->
            (Block) Proxy.newProxyInstance(
                Block.class.getClassLoader(),
                new Class<?>[]{Block.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "getWorld" -> this.world;
                    case "getX" -> x;
                    case "getY" -> y;
                    case "getZ" -> z;
                    case "getBlockData" -> Proxy.newProxyInstance(
                        org.bukkit.block.data.BlockData.class.getClassLoader(),
                        new Class<?>[]{org.bukkit.block.data.BlockData.class}, (data, member, parameters) -> {
                            if (member.getName().equals("getAsString")) {
                                return this.materials.getOrDefault(cell, Material.AIR).getKey().toString();
                            }
                            throw new AssertionError(member.getName());
                        });
                    case "getType" -> this.material(cell);
                    case "getCollisionShape" -> collisionShape(this.material(cell));
                    case "getLocation" -> new Location(this.world, x, y, z);
                    case "isPassable" -> this.material(cell) == Material.AIR
                        || this.material(cell) == Material.WATER;
                    case "isLiquid" -> this.material(cell) == Material.WATER;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    case "toString" -> "block:" + cell;
                    default -> throw new AssertionError(
                        "Unexpected Block method: " + method.getName()
                    );
                }
            )
        );
    }

    /** Native local collision faces for the supports exercised by the field pickup fixture. */
    private static org.bukkit.util.VoxelShape collisionShape(final Material material) {
        final double height = switch (material) {
            case COBBLESTONE_STAIRS -> 0.5D;
            case GRASS_BLOCK, STONE, DIRT, SMOOTH_SANDSTONE, OAK_LOG -> 1.0D;
            case DIRT_PATH, FARMLAND -> 15.0D / 16.0D;
            case STONE_SLAB -> 0.5D;
            case AIR, WATER, SNOW -> 0.0D;
            default -> throw new AssertionError("Unmodelled fixture shape " + material);
        };
        return (org.bukkit.util.VoxelShape) Proxy.newProxyInstance(org.bukkit.util.VoxelShape.class.getClassLoader(),
            new Class<?>[]{org.bukkit.util.VoxelShape.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getBoundingBoxes" -> {
                    if (material == Material.COBBLESTONE_STAIRS) {
                        yield java.util.List.of(new org.bukkit.util.BoundingBox(0, 0, 0, 1, 0.5, 1),
                            new org.bukkit.util.BoundingBox(0, 0.5, 0, 1, 1, 0.5));
                    }
                    yield height == 0.0D ? java.util.List.of()
                        : java.util.List.of(new org.bukkit.util.BoundingBox(0, 0, 0, 1, height, 1));
                }
                default -> throw new AssertionError("Unexpected shape read " + method.getName());
            });
    }

    private Material material(final Cell cell) {
        return this.materials.getOrDefault(cell, Material.AIR);
    }

    /** The world's difficulty; Normal unless a test raises it. */
    public org.bukkit.Difficulty difficulty = org.bukkit.Difficulty.NORMAL;

    private int surfaceWithLeaves = 64;
    private int surfaceWithoutLeaves = 64;

    /** Sets the reported surface heights for the two motion-blocking maps. */
    public void motionBlockingHeights(int withLeaves, int withoutLeaves) {
        this.surfaceWithLeaves = withLeaves;
        this.surfaceWithoutLeaves = withoutLeaves;
    }

    private World worldProxy() {
        return (World) Proxy.newProxyInstance(
            World.class.getClassLoader(),
            new Class<?>[]{World.class},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "getUID" -> this.worldId;
                case "getName" -> "world";
                case "getEntity" -> this.entities.get(arguments[0]);
                case "getKey" -> NamespacedKey.minecraft("overworld");
                case "getTime" -> this.time % 24_000L;
                case "getFullTime" -> this.time;
                case "getGameTime" -> this.gameTime == null ? this.time : this.gameTime;
                case "getMinHeight" -> -64;
                case "getMaxHeight" -> 320;
                case "getDifficulty" -> this.difficulty;
                case "isChunkLoaded" -> !this.unloadedChunks.contains(arguments[0] + "," + arguments[1]);
                case "getHighestBlockYAt" -> arguments.length == 3
                    && arguments[2] == org.bukkit.HeightMap.MOTION_BLOCKING_NO_LEAVES
                    ? this.surfaceWithoutLeaves : this.surfaceWithLeaves;
                case "getBlockAt" -> this.block(
                    (Integer) arguments[0],
                    (Integer) arguments[1],
                    (Integer) arguments[2]
                );
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == arguments[0];
                case "toString" -> "world";
                default -> throw new AssertionError(
                    "Unexpected World method: " + method.getName()
                );
            }
        );
    }

    private record Cell(int x, int y, int z) {
    }
    /** Builds one native event subject with a fixed identity and an unowned item. */
    public static <T> T nativeEntity(final Class<T> type, final UUID id, final org.bukkit.entity.EntityType kind) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (proxy, method, args) -> switch (method.getName()) {
                case "getUniqueId" -> id;
                case "getType" -> kind;
                case "getOwner" -> null;
                default -> throw new UnsupportedOperationException(method.getName());
            }));
    }

}
