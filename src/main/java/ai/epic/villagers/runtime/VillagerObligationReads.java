package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerSnapshot;
import ai.epic.core.api.inventory.ContainerTransferReceipt;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.ContainerTransferStatus;
import ai.epic.core.api.inventory.CraftReceipt;
import ai.epic.core.api.inventory.CraftRequest;
import ai.epic.core.api.inventory.CraftRequestId;
import ai.epic.core.api.inventory.CraftStatus;
import ai.epic.core.api.inventory.DropReceipt;
import ai.epic.core.api.inventory.DropRequest;
import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemSpec;
import ai.epic.core.api.inventory.PickupReceipt;
import ai.epic.core.api.inventory.PickupRequest;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PickupStatus;
import ai.epic.core.api.inventory.PickupStance;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Core's API as every Villagers owner reads it, with what each character owes left out of its pockets
 * ({@link VillagerObligations#hidden}), so a player's goods, and store goods to be put back, are never spare, traded, used,
 * stored, eaten or given in relief; and the one unfiltered read of a body ({@link #body}) the ledger settles and hands back
 * by, which the AI tools show together with what of it is left out everywhere else ({@link #setAside}). Material-only
 * callers use Core's committed quantities. Callers that need slots or a checkpoint retain the full snapshot, with the same
 * debt deduction applied to its aggregate counts. Server-thread only.
 */
final class VillagerObligationReads {
    private final VillagerObligations obligations;
    private InventoryService raw;
    private Function<ActorId, Optional<UUID>> identityOf = actorId -> Optional.empty();

    /** @param obligations the ledger whose rows are left out */
    VillagerObligationReads(final VillagerObligations obligations) {
        this.obligations = Objects.requireNonNull(obligations, "obligations");
    }

    /**
     * Reads everything an actor's body carries, nothing left out, for the ledger's own settling and hand-backs, and to show.
     *
     * @param actorId the actor
     * @return its counts, empty while Core cannot read them or before Core's API is wrapped
     */
    Optional<Map<ItemKey, Integer>> body(final ActorId actorId) {
        return this.raw == null ? Optional.empty() : this.raw.aggregateCounts(actorId).value();
    }

    /**
     * Reads what of {@link #body} every other read leaves out, for whoever shows the pockets whole.
     *
     * @param actorId the actor
     * @return what it carries for a player or a store by item, never more than it carries; empty when that is nothing or its
     *     body cannot be read
     */
    Map<ItemKey, Integer> setAside(final ActorId actorId) {
        final Map<ItemKey, Integer> carried = this.body(actorId).orElse(Map.of());
        final Map<ItemKey, Integer> aside = new HashMap<>();
        this.identityOf.apply(actorId).map(this.obligations::hidden).orElse(Map.of()).forEach((item, amount) -> {
            final int held = Math.min(amount, carried.getOrDefault(item, 0));
            if (held > 0) {
                aside.put(item, held);
            }
        });
        return Map.copyOf(aside);
    }

    /**
     * Wraps Core's API so that every Villagers owner reads a resident's inventory with what it owes left out.
     *
     * @param core Core's API
     * @param identityOf the character an actor carries now
     * @return the same API, its inventory read through {@link #inventory}
     */
    EpicAiCoreApi coreApi(final EpicAiCoreApi core, final Function<ActorId, Optional<UUID>> identityOf) {
        final InventoryService inventory = this.inventory(core.inventory(), identityOf);
        this.raw = core.inventory();
        this.identityOf = identityOf;
        return new EpicAiCoreApi() {
            @Override public ai.epic.core.api.ApiVersion apiVersion() { return core.apiVersion(); }
            @Override public ai.epic.core.api.actor.ActorService actors() { return core.actors(); }
            @Override public ai.epic.core.api.mannequin.MannequinService mannequins() { return core.mannequins(); }
            @Override public ai.epic.core.api.state.StateService state() { return core.state(); }
            @Override public ai.epic.core.api.control.ControlService control() { return core.control(); }
            @Override public ai.epic.core.api.navigation.NavigationService navigation() { return core.navigation(); }
            @Override public ai.epic.core.api.portal.PortalService portals() { return core.portals(); }
            @Override public ai.epic.core.api.possession.PossessionService possession() { return core.possession(); }
            @Override public ai.epic.core.api.world.WorldSurveyService survey() { return core.survey(); }
            @Override public ai.epic.core.api.world.NaturalSpawnService naturalSpawns() { return core.naturalSpawns(); }
            @Override public ai.epic.core.api.economy.EconomyService economy() { return core.economy(); }
            @Override public ai.epic.core.api.world.WorldIdentityService worlds() { return core.worlds(); }
            @Override public ai.epic.core.api.perception.PerceptionService perception() { return core.perception(); }
            @Override public InventoryService inventory() { return inventory; }
            @Override public ai.epic.core.api.trade.TradeService trades() { return core.trades(); }
            @Override public ai.epic.core.api.world.WorldActionService worldActions() { return core.worldActions(); }
            @Override public ai.epic.core.api.event.EventService events() { return core.events(); }
            @Override public ai.epic.core.api.capability.CapabilityService capabilities() { return core.capabilities(); }
            @Override public ai.epic.core.api.diagnostics.DiagnosticsService diagnostics() { return core.diagnostics(); }
            @Override public ai.epic.core.api.diagnostics.OperatorService operator() { return core.operator(); }
            @Override public ai.epic.core.api.physics.PhysicsService physics() { return core.physics(); }
        };
    }

    /**
     * Core's inventory with what a character owes left out of its aggregate counts; every other call is Core's.
     *
     * @param core Core's inventory
     * @param identityOf the character an actor carries now
     * @return the inventory Villagers' owners read
     */
    InventoryService inventory(final InventoryService core, final Function<ActorId, Optional<UUID>> identityOf) {
        return new InventoryService() {
            @Override
            public ApiResult<InventorySnapshot> snapshot(final ActorId actorId) {
                final ApiResult<InventorySnapshot> read = core.snapshot(actorId);
                if (read.value().isEmpty()) {
                    return read;
                }
                final InventorySnapshot whole = read.value().orElseThrow();
                final Map<ItemKey, Integer> counts = available(actorId, whole.aggregateCounts());
                if (counts == whole.aggregateCounts()) {
                    return read;
                }
                return new ApiResult<>(read.outcome(), Optional.of(new InventorySnapshot(whole.actorId(), whole.slots(), whole.equipment(),
                    counts, whole.detailsComplete(), whole.checkpointSequence(), whole.capturedAt())), read.code(), read.message());
            }

            @Override
            public ApiResult<ai.epic.core.api.inventory.CarriedInventory> carried(final ActorId actorId) {
                // What a bodiless actor carries (Core API 3.44) hides what it owes as its live pockets do.
                final ApiResult<ai.epic.core.api.inventory.CarriedInventory> read = core.carried(actorId);
                if (read.value().isEmpty()) {
                    return read;
                }
                final ai.epic.core.api.inventory.CarriedInventory carried = read.value().orElseThrow();
                final InventorySnapshot whole = carried.inventory();
                final Map<ItemKey, Integer> counts = available(actorId, whole.aggregateCounts());
                if (counts == whole.aggregateCounts()) {
                    return read;
                }
                return new ApiResult<>(read.outcome(), Optional.of(new ai.epic.core.api.inventory.CarriedInventory(
                    new InventorySnapshot(whole.actorId(), whole.slots(), whole.equipment(), counts, whole.detailsComplete(),
                        whole.checkpointSequence(), whole.capturedAt()), carried.bodiless())), read.code(), read.message());
            }

            @Override
            public ApiResult<Map<ItemKey, Integer>> aggregateCounts(final ActorId actorId) {
                final ApiResult<Map<ItemKey, Integer>> read = core.aggregateCounts(actorId);
                return new ApiResult<>(read.outcome(), read.value().map(counts -> available(actorId, counts)),
                    read.code(), read.message());
            }

            private Map<ItemKey, Integer> available(final ActorId actorId, final Map<ItemKey, Integer> physical) {
                final Map<ItemKey, Integer> hidden = identityOf.apply(actorId).map(VillagerObligationReads.this.obligations::hidden)
                    .orElse(Map.of());
                if (hidden.isEmpty()) {
                    return physical;
                }
                final Map<ItemKey, Integer> counts = new HashMap<>(physical);
                hidden.forEach((item, amount) -> counts.computeIfPresent(item,
                    (key, count) -> count > amount ? count - amount : null));
                return Map.copyOf(counts);
            }

            @Override public ApiResult<PickupRequestId> submitPickup(final PickupRequest request) { return core.submitPickup(request); }
            @Override public ApiResult<PickupRequestId> submitPickup(final PickupRequest request, final PickupStance stance) {
                return core.submitPickup(request, stance);
            }
            @Override public ApiResult<PickupStatus> pickupStatus(final PickupRequestId id) { return core.pickupStatus(id); }
            @Override public ApiResult<PickupReceipt> pickupReceipt(final PickupRequestId id) { return core.pickupReceipt(id); }
            @Override public ApiResult<PickupStatus> cancelPickup(final PluginKey key, final PickupRequestId id) { return core.cancelPickup(key, id); }
            @Override public ApiResult<PickupRequestId> retryTrackedPickup(final PluginKey key, final PickupRequestId id,
                final ActorId actorId, final ai.epic.core.api.world.WorldActionRequestId origin,
                final ai.epic.core.api.world.WorldActionDrop source, final double radiusBlocks) {
                return core.retryTrackedPickup(key, id, actorId, origin, source, radiusBlocks);
            }
            @Override public ApiResult<PickupReceipt> recoverTrackedPickup(final PluginKey key, final PickupRequestId id) {
                return core.recoverTrackedPickup(key, id);
            }
            @Override public ApiResult<ContainerSnapshot> container(final PluginKey key, final ActorId actorId, final String id) {
                return core.container(key, actorId, id);
            }
            @Override public java.util.concurrent.CompletionStage<ApiResult<ExactContainerTransfer.Receipt>> submitExactContainerTransfer(
                    ExactContainerTransfer.Request request) {
                return core.submitExactContainerTransfer(request);
            }
            @Override public ApiResult<Boolean> placedStorage(ai.epic.core.api.PluginKey owner, ActorId actor,
                    ai.epic.core.api.WorldPosition target, ai.epic.core.api.world.WorldActionRequestId placement) {
                return core.placedStorage(owner, actor, target, placement);
            }
            @Override public java.util.concurrent.CompletionStage<ApiResult<ExactContainerTransfer.Receipt>> exactContainerTransfer(
                    PluginKey owner, ai.epic.core.api.SubmissionKey key) {
                return core.exactContainerTransfer(owner, key);
            }
            @Override public ApiResult<ContainerTransferRequestId> submitContainerTransfer(final ContainerTransferRequest request) {
                return core.submitContainerTransfer(request);
            }
            @Override public ApiResult<ContainerTransferStatus> containerTransferStatus(final ContainerTransferRequestId id) {
                return core.containerTransferStatus(id);
            }
            @Override public ApiResult<ContainerTransferReceipt> containerTransferReceipt(final ContainerTransferRequestId id) {
                return core.containerTransferReceipt(id);
            }
            @Override public ApiResult<ContainerTransferStatus> cancelContainerTransfer(final PluginKey key, final ContainerTransferRequestId id) {
                return core.cancelContainerTransfer(key, id);
            }
            @Override public ApiResult<InventorySnapshot> selectHeldItem(final PluginKey key, final ActorId actorId, final Optional<ItemKey> item) {
                return core.selectHeldItem(key, actorId, item);
            }
            @Override public ApiResult<InventorySnapshot> equip(final PluginKey key, final ActorId actorId, final EquipmentSlot slot,
                final Optional<ItemKey> item) {
                return core.equip(key, actorId, slot, item);
            }
            @Override public ApiResult<InventorySnapshot> selectHeldMatching(final PluginKey key, final ActorId actorId, final ItemSpec item) {
                return core.selectHeldMatching(key, actorId, item);
            }
            @Override public ApiResult<InventorySnapshot> equipMatching(final PluginKey key, final ActorId actorId, final EquipmentSlot slot,
                final ItemSpec item) {
                return core.equipMatching(key, actorId, slot, item);
            }
            @Override public ApiResult<DropReceipt> drop(final DropRequest request) { return core.drop(request); }

            // Core's durable originals and custody reads. Left to the interface's defaults they answered
            // "unsupported": on the test server (2026-11-22) a tossed gift was picked up and its read back never
            // settled, so the offer stayed CLAIMED and the giver was not thanked.
            @Override public java.util.concurrent.CompletionStage<ApiResult<ai.epic.core.api.inventory.PlayerDropPickup>> submitPlayerDropPickup(
                    final PickupRequest original) { return core.submitPlayerDropPickup(original); }
            @Override public java.util.concurrent.CompletionStage<ApiResult<ai.epic.core.api.inventory.PlayerDropPickup>> playerDropPickup(
                    final PluginKey owner, final ai.epic.core.api.SubmissionKey key) { return core.playerDropPickup(owner, key); }
            @Override public ApiResult<ai.epic.core.api.inventory.HeldPlayerDrop> holdPlayerDrop(final PluginKey submitter, final ActorId finder,
                    final UUID body, final UUID player, final UUID itemEntity, final UUID world) {
                return core.holdPlayerDrop(submitter, finder, body, player, itemEntity, world);
            }
            @Override public ApiResult<ai.epic.core.api.inventory.HeldPlayerDrop> heldPlayerDrop(final PluginKey submitter, final ActorId finder,
                    final UUID body, final UUID player, final UUID itemEntity, final UUID world, final int chunkX, final int chunkZ) {
                return core.heldPlayerDrop(submitter, finder, body, player, itemEntity, world, chunkX, chunkZ);
            }
            @Override public ApiResult<Boolean> returnHeldPlayerDrop(final PluginKey submitter, final ActorId finder,
                    final UUID player, final UUID itemEntity, final UUID world, final int chunkX, final int chunkZ) {
                return core.returnHeldPlayerDrop(submitter, finder, player, itemEntity, world, chunkX, chunkZ);
            }
            @Override public java.util.concurrent.CompletionStage<ApiResult<ai.epic.core.api.inventory.FurnaceBatch.Status>> furnaceBatch(
                    final PluginKey owner, final ai.epic.core.api.SubmissionKey inputKey) { return core.furnaceBatch(owner, inputKey); }
            @Override public java.util.concurrent.CompletionStage<ApiResult<ai.epic.core.api.inventory.ExactActorDelivery.Receipt>> submitExactActorDelivery(
                    final ai.epic.core.api.inventory.ExactActorDelivery.Request request) { return core.submitExactActorDelivery(request); }
            @Override public java.util.concurrent.CompletionStage<ApiResult<ai.epic.core.api.inventory.ExactActorDelivery.Receipt>> exactActorDelivery(
                    final PluginKey owner, final ai.epic.core.api.SubmissionKey key) { return core.exactActorDelivery(owner, key); }
            @Override public ApiResult<CraftRequestId> submitCraft(final CraftRequest request) { return core.submitCraft(request); }
            @Override public ApiResult<CraftStatus> craftStatus(final CraftRequestId id) { return core.craftStatus(id); }
            @Override public ApiResult<CraftReceipt> craftReceipt(final CraftRequestId id) { return core.craftReceipt(id); }
            @Override public ApiResult<CraftStatus> cancelCraft(final PluginKey key, final CraftRequestId id) { return core.cancelCraft(key, id); }
        };
    }
}
