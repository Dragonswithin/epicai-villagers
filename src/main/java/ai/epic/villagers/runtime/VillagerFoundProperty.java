package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.inventory.HeldPlayerDrop;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerFoundItem;
import ai.epic.villagers.api.VillagerFoundPropertyService;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * Offers property only to the player who dropped it. Stores an original address before asking
 * Core to hold or release the native stack. An interrupted intake is reconciled through a pure
 * custody read. Already requested returns reuse the same physical address when the owner is back.
 * Each confirmed transition to returned is presented to its original owner after the inbox write.
 * Rereading that terminal receipt is silent. All policy and native calls run on Paper's server thread.
 */
public final class VillagerFoundProperty implements VillagerFoundPropertyService {
    private static final PluginKey OWNER = VillagerOwnership.PLUGIN_KEY;
    private final VillagerFoundInbox inbox;
    private final InventoryService inventory;
    private final BooleanSupplier serverThread;
    private final Predicate<UUID> online;
    private final Consumer<VillagerFoundItem> standalone;
    private final Logger log;
    private volatile Predicate<VillagerFoundItem> presenter;
    private volatile boolean active = true;

    /** Binds the shared world database and Core inventory service to player-only presentation. */
    public VillagerFoundProperty(VillagerDatabase database, InventoryService inventory, BooleanSupplier serverThread,
            Predicate<UUID> online, Consumer<VillagerFoundItem> standalone, Logger log) {
        this.inbox = new VillagerFoundInbox(database);
        this.inventory = inventory;
        this.serverThread = serverThread;
        this.online = online;
        this.standalone = standalone;
        this.log = log;
    }

    void find(VillagerFoundInbox.Row row) {
        try {
            if (!inbox.reserve(row)) return;
            var held = inventory.holdPlayerDrop(OWNER,row.actor(),row.body(),row.player(),row.claim(),row.world());
            if (matches(held,row)) {
                present(inbox.advance(row,VillagerFoundInbox.Phase.HELD).describe());
            } else if (held.value().isEmpty() && held.outcome() != ApiOutcome.UNAVAILABLE) {
                inbox.advance(row,VillagerFoundInbox.Phase.DISMISSED);
            }
        } catch (IOException error) { failure(row.claim(), error); }
    }

    private static boolean matches(ApiResult<HeldPlayerDrop> result, VillagerFoundInbox.Row row) {
        return result.value().filter(h -> h.itemEntity().equals(row.claim()) && h.player().equals(row.player())
            && h.finder().equals(row.actor()) && h.body().equals(row.body()) && h.world().equals(row.world())
            && h.chunkX() == row.chunkX() && h.chunkZ() == row.chunkZ()
            && h.item().key().equals(row.item()) && h.item().amount() == row.amount()).isPresent();
    }

    private VillagerFoundInbox.Row recover(VillagerFoundInbox.Row row) throws IOException {
        if (row.phase() != VillagerFoundInbox.Phase.PREPARED) return row;
        var prior = inventory.heldPlayerDrop(OWNER,row.actor(),row.body(),row.player(),row.claim(),
            row.world(),row.chunkX(),row.chunkZ());
        if (matches(prior,row)) return inbox.advance(row,VillagerFoundInbox.Phase.HELD);
        if (prior.outcome() == ApiOutcome.NOT_FOUND) return inbox.advance(row,VillagerFoundInbox.Phase.DISMISSED);
        return row;
    }

    @Override
    public ApiResult<List<VillagerFoundItem>> pending(PluginKey holder, UUID player) {
        if (!allowed(holder) || player == null || !online.test(player)) return unavailable();
        try {
            var items = new java.util.ArrayList<VillagerFoundItem>();
            for (var original : inbox.pending(player)) {
                var row = recover(original);
                if (row.phase() == VillagerFoundInbox.Phase.HELD || row.phase() == VillagerFoundInbox.Phase.PENDING_RETURN)
                    items.add(row.describe());
            }
            return ApiResult.success(List.copyOf(items));
        } catch (IOException error) { failure(player,error); return unavailable(); }
    }

    @Override
    public CompletionStage<ApiResult<VillagerFoundItem>> returnToPlayer(PluginKey holder, UUID player, UUID claim) {
        return CompletableFuture.completedFuture(release(holder,player,claim));
    }

    ApiResult<VillagerFoundItem> release(PluginKey holder, UUID player, UUID claim) {
        if (!allowed(holder) || player == null || claim == null || !online.test(player)) return unavailable();
        try {
            var row = inbox.get(player,claim).orElse(null);
            if (row == null) return missing();
            row = recover(row);
            if (row.phase() == VillagerFoundInbox.Phase.HELD) row = inbox.advance(row,VillagerFoundInbox.Phase.PENDING_RETURN);
            if (row.phase() == VillagerFoundInbox.Phase.RETURNED) return ApiResult.success(row.describe());
            if (row.phase() != VillagerFoundInbox.Phase.PENDING_RETURN) return missing();
            var result = inventory.returnHeldPlayerDrop(OWNER,row.actor(),player,claim,row.world(),row.chunkX(),row.chunkZ());
            if (result.value().orElse(false)) {
                var returned = inbox.advance(row,VillagerFoundInbox.Phase.RETURNED).describe();
                present(returned);
                return ApiResult.success(returned);
            }
            return ApiResult.accepted(row.describe());
        } catch (IOException error) { failure(claim,error); return unavailable(); }
    }

    void visit(UUID player) {
        pending(VillagerDispositionService.HOLDER,player).value().ifPresent(items -> {
            for (var item : items) {
                if (item.state() == VillagerFoundItem.State.HELD) present(item);
                else {
                    var result = release(VillagerDispositionService.HOLDER,player,item.claim()).value();
                    result.filter(i -> i.state()==VillagerFoundItem.State.PENDING_RETURN).ifPresent(this::present);
                }
            }
        });
    }

    private void present(VillagerFoundItem item) {
        if (!online.test(item.player())) return;
        var current = presenter;
        try { if (current != null && current.test(item)) return; }
        catch (RuntimeException error) { log.warning("Found-item presenter failed for "+item.claim()+": "+error); }
        standalone.accept(item);
    }

    @Override
    public synchronized ApiResult<AutoCloseable> register(PluginKey holder, Predicate<VillagerFoundItem> display) {
        if (!allowed(holder) || display == null) return unavailable();
        if (presenter != null) return ApiResult.failure(ApiOutcome.CONFLICT,"presenter_exists","Another presenter is registered.");
        Predicate<VillagerFoundItem> registration = item -> display.test(item);
        presenter = registration;
        return ApiResult.success(() -> { synchronized (this) { if (presenter == registration) presenter = null; } });
    }

    /** Retires presenter and API access while preserving every pending original for next enable. */
    public synchronized void close() { active = false; presenter = null; }

    private boolean allowed(PluginKey holder) {
        return active && serverThread.getAsBoolean() && VillagerDispositionService.HOLDER.equals(holder);
    }

    private void failure(UUID original,IOException error) { log.warning("Found item "+original+": "+error.getMessage()); }
    private static <T> ApiResult<T> unavailable() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE,"found_property_unavailable","The original return is unavailable.");
    }
    private static <T> ApiResult<T> missing() {
        return ApiResult.failure(ApiOutcome.NOT_FOUND,"found_property_not_held","No confirmed original item for this player.");
    }
}
