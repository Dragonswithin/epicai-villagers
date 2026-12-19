package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerEngagementId;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.api.VillagerResidentService;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

/**
 * Owns the swap-hands gesture and read-only offer picker for nearby resident bodies. The player
 * selects their own payment types directly and no player inventory list goes to a resident or
 * model. All callbacks, stock reads and UI changes run on the Paper server thread. The next-tick
 * handoff verifies the same live view and original body, then delegates the judged recipe to
 * Villagers' native merchant. Both screens share one bounded interaction hold, released on close,
 * disconnect, interruption or shutdown. Core closes the merchant after settlement. Its native
 * result click is the only purchase.
 */
public final class VillagerTradeGesture implements Listener, AutoCloseable {
    private static final int PAGE_SIZE = 27;
    private final Plugin plugin;
    private final VillagerResidentService residents;
    private final Supplier<VillagerResidentRequests> desk;
    private final java.util.function.BiPredicate<UUID,UUID> admitsViewer;
    private final Map<UUID, View> open = new HashMap<>();
    private org.bukkit.scheduler.BukkitTask watch;

    private enum Stage { SELECTING, OPENING_MERCHANT, MERCHANT }

    /** Binds the player gesture to the same resident directory and request desk as native sales. */
    public VillagerTradeGesture(Plugin plugin, VillagerResidentService residents, Supplier<VillagerResidentRequests> desk) {
        this(plugin, residents, desk, (body, viewer) -> true);
    }

    /** Allows the the test server operator fixture to limit visitors to its own temporary seller. */
    public VillagerTradeGesture(Plugin plugin, VillagerResidentService residents, Supplier<VillagerResidentRequests> desk,
            java.util.function.BiPredicate<UUID, UUID> admitsViewer) {
        this.admitsViewer = admitsViewer;
        this.plugin = plugin;
        this.residents = residents;
        this.desk = desk;
    }

    /** Pins one viewer, character and physical body to the exact custom inventory instance. */
    private static final class View implements InventoryHolder {
        final VillagerResidentRequests requests;
        final VillagerEngagementId hold;
        final UUID viewer;
        final UUID body;
        final VillagerResidentProfile resident;
        final VillagerTradeSelection selection = new VillagerTradeSelection();
        final Inventory inventory;
        List<VillagerTradeSelection.Stock> stock;
        int page;
        boolean pending;
        Stage stage = Stage.SELECTING;

        View(UUID viewer, UUID body, VillagerResidentProfile resident, List<VillagerTradeSelection.Stock> stock,
                VillagerResidentRequests requests, VillagerEngagementId hold) {
            this.requests = requests;
            this.hold = hold;
            this.viewer = viewer;
            this.body = body;
            this.resident = resident;
            this.stock = visibleItems(stock);
            this.inventory = Bukkit.createInventory(this, 36, Component.text("Trade with " + resident.identityName()));
        }

        @Override public Inventory getInventory() { return inventory; }
    }

    /** Captures a visible original resident within reach. Ordinary offhand swapping elsewhere stays available. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void swap(PlayerSwapHandItemsEvent event) {
        route(event, residents::byEntity, this::openPicker);
    }

    /** The admitted original player/body/character which opens a read-only picker. */
    @FunctionalInterface
    interface Picker { void open(Player player, UUID body, VillagerResidentProfile resident); }

    static void route(PlayerSwapHandItemsEvent event,
            java.util.function.Function<UUID, java.util.Optional<VillagerResidentProfile>> directory, Picker picker) {
        if (event.isCancelled()) { return; }
        Player player = event.getPlayer();
        Entity aimed = player.getTargetEntity(5, false);
        if (aimed == null || !aimed.isValid() || !player.canSee(aimed)
                || player.getLocation().distanceSquared(aimed.getLocation()) > 4.5 * 4.5) { return; }
        var resident = directory.apply(aimed.getUniqueId()).orElse(null);
        if (resident == null) { return; }
        event.setCancelled(true);
        picker.open(player, aimed.getUniqueId(), resident);
    }

    private void openPicker(Player player, UUID body, VillagerResidentProfile resident) {
        if (!admitsViewer.test(body, player.getUniqueId())) return;
        var top = player.getOpenInventory().getTopInventory().getType();
        if (open.containsKey(player.getUniqueId()) || (top != InventoryType.CRAFTING && top != InventoryType.CREATIVE)) { return; }
        var requests = desk.get();
        var stock = requests == null ? null : requests.directTradeStock(resident.actorId(), resident.identityId(),
            body, player.getUniqueId(), List.of()).orElse(null);
        if (stock == null || !player.getItemOnCursor().getType().isAir()) {
            player.sendMessage("You cannot open a trade with this resident right now.");
            return;
        }
        var hold = requests.beginDirectTrade(resident.actorId(), player.getUniqueId()).orElse(null);
        if (hold == null) {
            player.sendMessage("This resident is already engaged.");
            return;
        }
        boolean installed = false;
        try {
            var view = new View(player.getUniqueId(), body, resident, stock, requests, hold);
            render(view);
            player.openInventory(view.inventory);
            if (player.getOpenInventory().getTopInventory().getHolder(false) == view) {
                open.put(view.viewer, view);
                if (watch == null) { watch = Bukkit.getScheduler().runTaskTimer(plugin, this::checkVisits, 10L, 10L); }
                installed = true;
            }
        } finally {
            if (!installed) { requests.endDirectTrade(hold); }
        }
    }

    /** Interprets only clicks inside this viewer’s own picker; cancelled clicks cannot move any item. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof View view)) { return; }
        boolean cancelled = event.isCancelled();
        event.setCancelled(true);
        if (cancelled || view.pending || !(event.getWhoClicked() instanceof Player player)
                || open.get(player.getUniqueId()) != view || !player.getItemOnCursor().getType().isAir()) { return; }
        if (event.getClick() != ClickType.LEFT && event.getClick() != ClickType.SHIFT_LEFT) { return; }
        int slot = event.getRawSlot();
        if (slot >= view.inventory.getSize() && event.getClickedInventory() != null) {
            var stack = event.getCurrentItem();
            if (stack == null || stack.getType().isAir()) { return; }
            var part = view.selection.editing() == VillagerTradeSelection.Part.SECOND_PAYMENT
                ? VillagerTradeSelection.Part.SECOND_PAYMENT : VillagerTradeSelection.Part.FIRST_PAYMENT;
            if (!view.selection.select(part, key(stack.getType()), stack.getMaxStackSize())) {
                player.sendMessage("Select a different item type for each slot.");
            }
        } else if (slot < 0 || slot >= view.inventory.getSize()) {
            return;
        } else if (slot < PAGE_SIZE) {
            int index = view.page * PAGE_SIZE + slot;
            if (index >= view.stock.size()) { return; }
            var chosen = view.stock.get(index);
            var material = Material.matchMaterial(chosen.item().value());
            if (material == null || !view.selection.select(VillagerTradeSelection.Part.OUTPUT, chosen.item(),
                    Math.min(chosen.available(), material.getMaxStackSize()))) { return; }
        } else {
            switch (slot) {
                case 27 -> view.page = Math.max(0, view.page - 1);
                case 28 -> view.page = Math.min(lastPage(view), view.page + 1);
                case 29 -> view.selection.edit(VillagerTradeSelection.Part.FIRST_PAYMENT);
                case 30 -> view.selection.edit(VillagerTradeSelection.Part.SECOND_PAYMENT);
                case 31 -> view.selection.edit(VillagerTradeSelection.Part.OUTPUT);
                case 32, 33 -> view.selection.adjust((slot == 32 ? -1 : 1) * (event.isShiftClick() ? 8 : 1));
                case 34 -> view.selection.clear();
                case 35 -> { review(player, view); return; }
                default -> { return; }
            }
        }
        if (refresh(player, view)) { render(view); }
    }

    private boolean refresh(Player player, View view) {
        var stock = !current(view) ? null : view.requests.directTradeStock(view.resident.actorId(), view.resident.identityId(),
            view.body, player.getUniqueId(), view.selection.tender()).orElse(null);
        if (stock == null) {
            player.sendMessage(interruption(player, view));
            view.pending = true;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (open.get(view.viewer) == view) { player.closeInventory(); }
            });
            return false;
        }
        view.stock = visibleItems(stock);
        view.page = Math.min(view.page, lastPage(view));
        return true;
    }

    private void review(Player player, View view) {
        var trade = view.selection.trade().orElse(null);
        if (trade == null) {
            player.sendMessage("Select your payment from your inventory and what you want from the resident.");
            return;
        }
        // Opening a different inventory inside InventoryClickEvent is unsafe. A close, replacement
        // or disconnect before this task runs abandons the selection without opening anything.
        view.pending = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (open.get(view.viewer) != view || !player.isOnline() || player.getOpenInventory().getTopInventory().getHolder(false) != view) { return; }
            view.pending = false;
            if (!refresh(player, view)) { return; }
            var output = trade.residentGives().getFirst();
            var requests = view.requests;
            if (view.stock.stream().noneMatch(stock -> stock.item().equals(output.item())
                    && stock.available() >= output.amount())) {
                player.sendMessage("That quantity is no longer available on these terms.");
                render(view);
                return;
            }
            var judged = requests.quotes().quote(view.resident.actorId(), view.viewer, trade.residentGives(), trade.playerGives());
            var quote = judged.value().orElse(null);
            if (quote == null || !quote.identityId().equals(view.resident.identityId()) || !quote.acceptable()) {
                String counter = quote == null ? "" : quote.counterPlayerGives().filter(lines -> !lines.isEmpty())
                    .map(lines -> " They ask for " + String.join(" and ", lines.stream().map(VillagerTradeGesture::label).toList()) + ".")
                    .orElse("");
                player.sendMessage("The resident declines this offer." + counter);
                render(view);
                return;
            }
            view.stage = Stage.OPENING_MERCHANT;
            player.closeInventory();
            var top = player.getOpenInventory().getTopInventory().getType();
            if (open.get(view.viewer) != view || !player.isOnline() || !current(view)
                    || (top != InventoryType.CRAFTING && top != InventoryType.CREATIVE)
                    || !player.getItemOnCursor().getType().isAir()) {
                retire(view);
                return;
            }
            var request = new VillagerResidentRequest(VillagerOwnership.PLUGIN_KEY, view.resident.actorId(),
                view.resident.identityId(), view.viewer, trade, VillagerRequestService.MAX_REQUEST_TICKS);
            requests.openDirectMerchant(request, view.body, view.hold).whenComplete((result, error) -> {
                if (open.get(view.viewer) != view) { return; }
                if (error != null || result == null || !result.succeeded() || !player.isOnline()
                        || player.getOpenInventory().getTopInventory().getType() != InventoryType.MERCHANT) {
                    retire(view);
                    if (player.isOnline()) { player.sendMessage("The resident could not open this offer."); }
                } else {
                    view.stage = Stage.MERCHANT;
                }
            });
        });
    }

    /** Keeps dragged items out of every temporary display slot. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void drag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof View) { event.setCancelled(true); }
    }

    /** Retires only the exact view that Paper closed. */
    @EventHandler
    public void closed(InventoryCloseEvent event) {
        var view = open.get(event.getPlayer().getUniqueId());
        if (view == null) { return; }
        if (event.getInventory().getHolder(false) == view) {
            if (view.stage == Stage.SELECTING) { retire(view); }
        } else if (view.stage != Stage.SELECTING && event.getInventory().getType() == InventoryType.MERCHANT) {
            retire(view);
        }
    }

    /** Releases a departing player's original interaction, including a not-yet-installed merchant. */
    @EventHandler public void quit(PlayerQuitEvent event) {
        var view = open.get(event.getPlayer().getUniqueId());
        if (view != null) { retire(view); }
    }

    private boolean current(View view) {
        if (!admitsViewer.test(view.body, view.viewer)) return false;
        return desk.get() == view.requests && view.requests.directTradeCurrent(view.resident.actorId(),
            view.resident.identityId(), view.body, view.viewer, view.hold);
    }

    private String interruption(Player player, View view) {
        var body = player.getWorld().getEntity(view.body);
        if (body == null || !body.isValid()) { return "The original resident is no longer here."; }
        if (player.getLocation().distanceSquared(body.getLocation()) > 4.5 * 4.5) { return "You and the resident are too far apart to trade."; }
        return "This trade has ended. The resident can no longer attend to it.";
    }

    private void checkVisits() {
        for (var view : List.copyOf(open.values())) {
            var player = Bukkit.getPlayer(view.viewer);
            if (player == null || !player.isOnline()) { retire(view); continue; }
            var top = player.getOpenInventory().getTopInventory();
            boolean picker = top.getHolder(false) == view;
            boolean merchant = view.stage == Stage.MERCHANT && top.getType() == InventoryType.MERCHANT;
            boolean opening = view.stage == Stage.OPENING_MERCHANT
                && (top.getType() == InventoryType.CRAFTING || top.getType() == InventoryType.CREATIVE);
            if (!(picker || merchant || opening)) { retire(view); continue; }
            if (!current(view)) {
                retire(view);
                player.sendMessage(interruption(player, view));
                if (picker || merchant) { player.closeInventory(); }
            }
        }
    }

    private void retire(View view) {
        if (!open.remove(view.viewer, view)) { return; }
        view.requests.endDirectTrade(view.hold);
        if (open.isEmpty() && watch != null) { watch.cancel(); watch = null; }
    }

    private static List<VillagerTradeSelection.Stock> visibleItems(List<VillagerTradeSelection.Stock> stock) {
        return stock.stream().filter(line -> {
            var material = Material.matchMaterial(line.item().value());
            return material != null && material.isItem() && !material.isAir();
        }).toList();
    }

    private static void render(View view) {
        Inventory display = view.inventory;
        display.clear();
        for (int slot = 0; slot < PAGE_SIZE && view.page * PAGE_SIZE + slot < view.stock.size(); slot++) {
            var stock = view.stock.get(view.page * PAGE_SIZE + slot);
            var material = Material.matchMaterial(stock.item().value());
            if (material == null) { continue; }
            String price = stock.listedPrice().map(line -> "Listed: " + line.items() + " for " + line.currencyAmount()
                + " emerald(s)").orElse("Offer items in exchange.");
            display.setItem(slot, icon(material, "Receive " + name(stock.item()), "Up to " + stock.available() + " available", price));
        }
        if (view.stock.isEmpty()) {
            display.setItem(13, icon(Material.PAPER, "No goods available on these terms",
                "Select your payment below. A hungry resident may barter for food."));
        }
        display.setItem(27, icon(Material.ARROW, "Previous page", "Page " + (view.page + 1) + " of " + (lastPage(view) + 1)));
        display.setItem(28, icon(Material.ARROW, "Next page", "Click an item above to select it."));
        drawPart(view, 29, VillagerTradeSelection.Part.FIRST_PAYMENT, "You pay", "Click a stack in your inventory to select payment.");
        drawPart(view, 30, VillagerTradeSelection.Part.SECOND_PAYMENT, "Second payment", "Optional. Select here, then click your other item.");
        drawPart(view, 31, VillagerTradeSelection.Part.OUTPUT, "You receive", "Click the resident's goods above to select.");
        display.setItem(32, icon(Material.RED_DYE, "Decrease selected quantity", "Click for 1. Shift-click for 8."));
        display.setItem(33, icon(Material.LIME_DYE, "Increase selected quantity", "Click for 1. Shift-click for 8."));
        display.setItem(34, icon(Material.BARRIER, "Clear selected slot"));
        display.setItem(35, icon(Material.EMERALD, "Review trade", "Only taking the result in the next window buys the goods."));
    }

    private static void drawPart(View view, int slot, VillagerTradeSelection.Part part, String title, String hint) {
        var line = view.selection.line(part);
        var material = line.map(value -> Material.matchMaterial(value.item().value())).orElse(Material.PAPER);
        view.inventory.setItem(slot, icon(material, (view.selection.editing() == part ? "▶ " : "") + title + ": "
            + line.map(VillagerTradeGesture::label).orElse("select item"), hint));
    }

    private static int lastPage(View view) { return Math.max(0, view.stock.size() - 1) / PAGE_SIZE; }
    private static ItemKey key(Material material) { return new ItemKey(material.getKey().toString()); }
    private static String name(ItemKey key) { return key.value().replace("minecraft:", "").replace('_', ' '); }
    private static String label(ExchangeLine line) { return line.amount() + " " + name(line.item()); }
    private static ItemStack icon(Material material, String name, String... hints) {
        var item = new ItemStack(material);
        item.editMeta(meta -> {
            meta.displayName(Component.text(name));
            meta.lore(java.util.Arrays.stream(hints).map(Component::text).toList());
        });
        return item;
    }

    /** Releases fake display items before handlers are unregistered; no player or actor stack was escrowed here. */
    @Override public void close() {
        for (View view : List.copyOf(open.values())) {
            var player = Bukkit.getPlayer(view.viewer);
            retire(view);
            if (player != null) {
                var top = player.getOpenInventory().getTopInventory();
                if (top.getHolder(false) == view || (view.stage == Stage.MERCHANT && top.getType() == InventoryType.MERCHANT)) {
                    player.closeInventory();
                }
            }
        }
        open.clear();
        HandlerList.unregisterAll(this);
    }
}
