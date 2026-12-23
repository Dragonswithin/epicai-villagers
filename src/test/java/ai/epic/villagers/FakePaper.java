package ai.epic.villagers;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Server;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;

/**
 * Hand-rolled Paper server double for tests of Villagers-owned inventory screens. It supplies only
 * what such a screen touches: {@code Bukkit.createInventory}, the scheduler's next-tick and repeating
 * tasks, online players with one open top inventory, and display {@link ItemStack}s.
 *
 * <p>Item and block types come from {@link Registries}, which Paper finds through the
 * {@code META-INF/services/io.papermc.paper.registry.RegistryAccess} test resource. Every key
 * resolves to a stand-in type with a stack size of 64, so this double says nothing true about a
 * real item's limits, components or whether a material is an item at all. A structure kind resolves
 * to its key alone, so that an owner which names village structures can be made without a server.</p>
 *
 * <p>{@link #install()} sets the process-wide {@code Bukkit} server by reflection and
 * {@link #close()} removes it, so a test must close its instance. Tasks never run by themselves:
 * the test calls {@link #runNextTick()} and {@link #runTimers()}. Nothing here moves a real item,
 * fires Paper events or imitates Core; a test delivers each event to its listener directly, except
 * that {@link Viewer#closeInventory()} reports the close to {@link #onClose}. Not thread-safe.</p>
 */
public final class FakePaper implements AutoCloseable {
    /** Receives the close of a viewer's non-default top inventory, as Paper's close event would. */
    public Consumer<org.bukkit.event.inventory.InventoryCloseEvent> onClose = event -> { };
    private final Map<UUID, Viewer> viewers = new HashMap<>();
    private final List<Runnable> nextTick = new ArrayList<>();
    private final List<Timer> timers = new ArrayList<>();
    private final Server server = proxy(Server.class, this::server);
    private final BukkitScheduler scheduler = proxy(BukkitScheduler.class, this::scheduler);

    private record Timer(Runnable work, boolean[] cancelled) { }

    /** Makes this double the process-wide Paper server until {@link #close()}. */
    public FakePaper install() {
        setServer(this.server);
        return this;
    }

    @Override
    public void close() {
        setServer(null);
    }

    /** Runs the tasks queued for the next tick, not ones they queue in turn. */
    public void runNextTick() {
        final List<Runnable> due = List.copyOf(this.nextTick);
        this.nextTick.clear();
        due.forEach(Runnable::run);
    }

    /** Runs every repeating task that has not been cancelled, once. */
    public void runTimers() {
        List.copyOf(this.timers).stream().filter(timer -> !timer.cancelled()[0]).forEach(timer -> timer.work().run());
    }

    /** @return how many repeating tasks are still scheduled */
    public long liveTimers() {
        return this.timers.stream().filter(timer -> !timer.cancelled()[0]).count();
    }

    /** Adds an online player standing at {@code location} with only its own inventory open. */
    public Viewer join(final UUID id, final Location location) {
        final Viewer viewer = new Viewer(id, location);
        this.viewers.put(id, viewer);
        return viewer;
    }

    /** A display stack whose name and lore can be read back. */
    public static ItemStack stack(final Material material) {
        return new DisplayStack(material, 1);
    }

    /** @return the plain display name a screen gave this stack, or an empty string */
    public static String name(final ItemStack stack) {
        return stack != null && stack.getItemMeta().displayName() instanceof TextComponent text ? text.content() : "";
    }

    /** One online player and the single top inventory it has open. */
    public final class Viewer {
        public final List<String> messages = new ArrayList<>();
        /** What a click on a slot of the player's own inventory finds, by raw slot. */
        public final Map<Integer, ItemStack> ownItems = new HashMap<>();
        /** The entity the player is looking at, if any. */
        public Entity aimed;
        public boolean online = true;
        /** Where the player stands now. */
        public Location location;
        private final UUID id;
        private final Inventory own = inventory(null, 36, InventoryType.CRAFTING);
        private Inventory top = this.own;
        private final Player player = proxy(Player.class, this::player);
        private final InventoryView view = proxy(InventoryView.class, this::view);

        private Viewer(final UUID id, final Location location) {
            this.id = id;
            this.location = location;
        }

        public Player player() {
            return this.player;
        }

        public InventoryView view() {
            return this.view;
        }

        /** @return the top inventory now open; the player's own when no screen is open */
        public Inventory top() {
            return this.top;
        }

        /** Puts another kind of top inventory in front of the player, as Core's merchant would. */
        public void show(final InventoryType type) {
            this.top = inventory(null, 3, type);
        }

        /** Closes the open screen, reporting it to {@link FakePaper#onClose} first. */
        public void closeInventory() {
            if (this.top == this.own) {
                return;
            }
            FakePaper.this.onClose.accept(new org.bukkit.event.inventory.InventoryCloseEvent(this.view));
            this.top = this.own;
        }

        private Object player(final Method method, final Object[] arguments) {
            return switch (method.getName()) {
                case "getUniqueId" -> this.id;
                case "getOpenInventory" -> this.view;
                case "getItemOnCursor" -> new DisplayStack(Material.AIR, 0);
                case "sendMessage" -> {
                    this.messages.add(String.valueOf(arguments[0]));
                    yield null;
                }
                case "openInventory" -> {
                    this.top = (Inventory) arguments[0];
                    yield this.view;
                }
                case "closeInventory" -> {
                    this.closeInventory();
                    yield null;
                }
                case "isOnline" -> this.online;
                case "getWorld" -> this.location.getWorld();
                case "getLocation" -> this.location;
                case "getTargetEntity" -> this.aimed;
                case "canSee" -> true;
                default -> fallback(this, method, arguments);
            };
        }

        private Object view(final Method method, final Object[] arguments) {
            return switch (method.getName()) {
                case "getTopInventory" -> this.top;
                case "getBottomInventory" -> this.own;
                case "getPlayer" -> this.player;
                case "getType" -> this.top.getType();
                case "getInventory" -> (int) arguments[0] < 0 ? null : (int) arguments[0] < this.top.getSize() ? this.top : this.own;
                case "convertSlot" -> arguments[0];
                case "getItem" -> (int) arguments[0] < this.top.getSize() && (int) arguments[0] >= 0
                    ? this.top.getItem((int) arguments[0]) : this.ownItems.get((int) arguments[0]);
                default -> fallback(this, method, arguments);
            };
        }
    }

    private Object server(final Method method, final Object[] arguments) {
        return switch (method.getName()) {
            case "createInventory" -> inventory((InventoryHolder) arguments[0], (int) arguments[1], InventoryType.CHEST);
            case "getScheduler" -> this.scheduler;
            case "getPlayer" -> {
                final Viewer viewer = arguments[0] instanceof UUID id ? this.viewers.get(id) : null;
                yield viewer == null ? null : viewer.player;
            }
            case "getLogger" -> java.util.logging.Logger.getLogger("fake-paper");
            default -> fallback(this, method, arguments);
        };
    }

    private Object scheduler(final Method method, final Object[] arguments) {
        final boolean[] cancelled = {false};
        final BukkitTask task = proxy(BukkitTask.class, (called, ignored) -> switch (called.getName()) {
            case "cancel" -> {
                cancelled[0] = true;
                yield null;
            }
            case "isCancelled" -> cancelled[0];
            default -> fallback(cancelled, called, ignored);
        });
        return switch (method.getName()) {
            case "runTask" -> {
                this.nextTick.add((Runnable) arguments[1]);
                yield task;
            }
            case "runTaskTimer" -> {
                this.timers.add(new Timer((Runnable) arguments[1], cancelled));
                yield task;
            }
            default -> fallback(this, method, arguments);
        };
    }

    private static Inventory inventory(final InventoryHolder holder, final int size, final InventoryType type) {
        final ItemStack[] slots = new ItemStack[size];
        return proxy(Inventory.class, (method, arguments) -> switch (method.getName()) {
            case "getSize" -> size;
            case "getHolder" -> holder;
            case "getType" -> type;
            case "clear" -> {
                java.util.Arrays.fill(slots, null);
                yield null;
            }
            case "setItem" -> {
                slots[(int) arguments[0]] = (ItemStack) arguments[1];
                yield null;
            }
            case "getItem" -> slots[(int) arguments[0]];
            default -> fallback(slots, method, arguments);
        });
    }

    /** A stack that keeps its display name instead of delegating to a server implementation. */
    private static final class DisplayStack extends ItemStack {
        private final Material material;
        private final int amount;
        private String name = "";

        private DisplayStack(final Material material, final int amount) {
            this.material = material;
            this.amount = amount;
        }

        @Override public Material getType() { return this.material; }
        @Override public int getAmount() { return this.amount; }
        @Override public int getMaxStackSize() { return 64; }
        @Override public boolean isEmpty() { return this.material == Material.AIR || this.amount <= 0; }

        /** A live view: Paper's own {@code editMeta} reads this, edits it and writes it back. */
        @Override
        public ItemMeta getItemMeta() {
            return proxy(ItemMeta.class, (method, arguments) -> {
                if (method.getName().equals("displayName")) {
                    if (arguments == null) return Component.text(this.name);
                    if (arguments[0] instanceof TextComponent text) this.name = text.content();
                }
                return defaultValue(method);
            });
        }

        @Override public boolean setItemMeta(final ItemMeta meta) { return true; }

        @Override public boolean equals(final Object other) { return this == other; }
        @Override public int hashCode() { return System.identityHashCode(this); }
        @Override public String toString() { return "DisplayStack[" + this.material + " " + this.name + "]"; }
    }

    /** Paper's registry lookup for tests: any item, block or structure key resolves to a stand-in type; other registries are empty. */
    public static final class Registries implements io.papermc.paper.registry.RegistryAccess {
        private final Map<String, Object> entries = new HashMap<>();

        @Override
        @SuppressWarnings("removal")
        public <T extends org.bukkit.Keyed> org.bukkit.Registry<T> getRegistry(final Class<T> type) {
            return this.registry(org.bukkit.inventory.ItemType.class.isAssignableFrom(type) ? org.bukkit.inventory.ItemType.Typed.class
                : org.bukkit.block.BlockType.class.isAssignableFrom(type) ? org.bukkit.block.BlockType.Typed.class : null);
        }

        @Override
        public <T extends org.bukkit.Keyed> org.bukkit.Registry<T> getRegistry(final io.papermc.paper.registry.RegistryKey<T> key) {
            return this.registry(key == io.papermc.paper.registry.RegistryKey.ITEM ? org.bukkit.inventory.ItemType.Typed.class
                : key == io.papermc.paper.registry.RegistryKey.BLOCK ? org.bukkit.block.BlockType.Typed.class
                : key == io.papermc.paper.registry.RegistryKey.STRUCTURE ? org.bukkit.generator.structure.Structure.class : null);
        }

        @SuppressWarnings("unchecked")
        private <T extends org.bukkit.Keyed> org.bukkit.Registry<T> registry(final Class<?> kind) {
            return proxy(org.bukkit.Registry.class, (method, arguments) -> switch (method.getName()) {
                case "get", "getOrThrow" -> {
                    final NamespacedKey key = arguments == null ? null : key(kind, arguments[0]);
                    yield kind == null || key == null ? null : this.entries.computeIfAbsent(kind.getName() + key, ignored -> entry(kind, key));
                }
                default -> defaultValue(method);
            });
        }

        /** Paper asks for its structure constants by a plain key; items and blocks asked for so stay unknown. */
        private static NamespacedKey key(final Class<?> kind, final Object asked) {
            return asked instanceof NamespacedKey named ? named
                : kind == org.bukkit.generator.structure.Structure.class && asked instanceof net.kyori.adventure.key.Key plain
                    ? new NamespacedKey(plain.namespace(), plain.value()) : null;
        }

        private static Object entry(final Class<?> kind, final NamespacedKey key) {
            if (kind == org.bukkit.generator.structure.Structure.class) {
                return new NamedStructure(key);
            }
            return Proxy.newProxyInstance(FakePaper.class.getClassLoader(), new Class<?>[]{kind}, (self, method, arguments) -> switch (method.getName()) {
                case "getKey", "key" -> key;
                case "createItemStack" -> new DisplayStack(material(key),
                    arguments != null && arguments.length > 0 && arguments[0] instanceof Integer amount ? amount : 1);
                case "getMaxStackSize" -> 64;
                case "isAir" -> key.getKey().equals("air") || key.getKey().endsWith("_air");
                case "equals" -> self == arguments[0];
                case "hashCode" -> key.hashCode();
                case "toString" -> "FakeType[" + key + "]";
                default -> defaultValue(method);
            });
        }

        /** A structure kind that knows its key; Paper's type is a class, which no proxy can stand in for. */
        @SuppressWarnings("removal")
        private static final class NamedStructure extends org.bukkit.generator.structure.Structure {
            private final NamespacedKey key;

            private NamedStructure(final NamespacedKey key) {
                this.key = key;
            }

            @Override public org.bukkit.generator.structure.StructureType getStructureType() {
                throw new UnsupportedOperationException("getStructureType");
            }

            @Override public NamespacedKey getKey() { return this.key; }
        }

        private static Material material(final NamespacedKey key) {
            final Material found = Material.matchMaterial(key.toString());
            return found == null ? Material.AIR : found;
        }
    }

    private interface Calls {
        Object call(Method method, Object[] arguments) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(final Class<? super T> type, final Calls calls) {
        final InvocationHandler handler = (self, method, arguments) -> calls.call(method, arguments);
        return (T) Proxy.newProxyInstance(FakePaper.class.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static Object fallback(final Object identity, final Method method, final Object[] arguments) {
        return switch (method.getName()) {
            case "equals" -> false;
            case "hashCode" -> System.identityHashCode(identity);
            case "toString" -> "FakePaper proxy";
            default -> throw new UnsupportedOperationException(method.getDeclaringClass().getSimpleName() + "." + method.getName());
        };
    }

    private static Object defaultValue(final Method method) {
        final Class<?> type = method.getReturnType();
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == short.class) return (short) 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return '\0';
        return null;
    }

    private static void setServer(final Server server) {
        try {
            final var field = Bukkit.class.getDeclaredField("server");
            field.setAccessible(true);
            field.set(null, server);
        } catch (final ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot install the fake Paper server.", failure);
        }
    }
}
