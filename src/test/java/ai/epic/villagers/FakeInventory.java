package ai.epic.villagers;

import static ai.epic.villagers.VillagerCoreApiFixture.failure;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.inventory.CarriedInventory;
import ai.epic.core.api.inventory.ContainerSnapshot;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferReceipt;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.ContainerTransferStatus;
import ai.epic.core.api.inventory.ContainerTransferState;
import ai.epic.core.api.inventory.CraftReceipt;
import ai.epic.core.api.inventory.CraftRequest;
import ai.epic.core.api.inventory.CraftRequestId;
import ai.epic.core.api.inventory.CraftStatus;
import ai.epic.core.api.inventory.DropReceipt;
import ai.epic.core.api.inventory.DropRequest;
import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemSpec;
import ai.epic.core.api.inventory.ItemStackSnapshot;
import ai.epic.core.api.inventory.PickupReceipt;
import ai.epic.core.api.inventory.PickupRequest;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PickupState;
import ai.epic.core.api.inventory.PickupStatus;
import ai.epic.core.api.world.WorldActionDrop;
import ai.epic.core.api.world.WorldActionRequestId;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;

/**
 * Inventory double holding per-actor item counts and a main hand, part of
 * {@link VillagerCoreApiFixture}.
 *
 * <p>Snapshots report the counts and the held stack. A pickup is accepted only for an item a
 * test put in {@link #droppedItems} (otherwise {@code NOT_FOUND item_not_found}, as Core
 * refuses a search that finds no stack); {@link #completePickup} adds the taken amount and
 * publishes {@code pickup_completed}. Transfers are accepted unless {@link #transferRefusal} is
 * set, and {@link #completeTransfer} removes a deposit's amount or adds a withdrawal's and
 * publishes {@code container_transfer_completed}. Completed transfers retain their actual count,
 * optionally hidden for tests of an event arriving before its status is available. Hand selection
 * holds a carried item ({@code CONFLICT item_not_carried} otherwise), and so does equipping the
 * off hand ({@link #offHand}, every call kept in {@link #equips}). Crafts are accepted and kept in
 * {@link #crafts}; {@link #completeCraft} applies the change a test names, keeps a receipt of what it took and made
 * at a new inventory checkpoint and publishes {@code craft_completed}, and {@link #completeCraftUnseen} does the same without the
 * event, as a craft Core completed just before its cancel took. A snapshot carries the newest checkpoint. Armour equipped is kept in {@link #worn}. A cancel of a pickup, transfer
 * or craft this double accepted (Core API 2.104) is recorded in {@link #cancelled}, publishes the
 * {@code <family>_failed_cancelled} end Core publishes and returns the cancelled terminal, or, while
 * {@link #committing} is set, answers {@code CONFLICT <family>_committing} as Core does once hands
 * are on (a craft has no such state in Core; the switch stands for any answer that does not stop
 * it); an id it never accepted reads {@code NOT_FOUND}. Other status and container
 * reads, equipping the main hand,
 * spec-matched selection, and dropping are unsupported.</p>
 */
public final class FakeInventory implements InventoryService {
    /** Optional controls for tests that observe durable native container requests. */
    public java.util.function.Function<ai.epic.core.api.inventory.ExactContainerTransfer.Request,
        ApiResult<ai.epic.core.api.inventory.ExactContainerTransfer.Receipt>> exactSubmit;
    public java.util.function.Function<ai.epic.core.api.SubmissionKey,
        ApiResult<ai.epic.core.api.inventory.ExactContainerTransfer.Receipt>> exactRead;

    @Override
    public java.util.concurrent.CompletionStage<ApiResult<ai.epic.core.api.inventory.ExactContainerTransfer.Receipt>>
        submitExactContainerTransfer(ai.epic.core.api.inventory.ExactContainerTransfer.Request request) {
        return exactSubmit == null ? InventoryService.super.submitExactContainerTransfer(request)
            : java.util.concurrent.CompletableFuture.completedFuture(exactSubmit.apply(request));
    }

    @Override
    public java.util.concurrent.CompletionStage<ApiResult<ai.epic.core.api.inventory.ExactContainerTransfer.Receipt>>
        exactContainerTransfer(ai.epic.core.api.PluginKey owner, ai.epic.core.api.SubmissionKey key) {
        return exactRead == null ? InventoryService.super.exactContainerTransfer(owner, key)
            : java.util.concurrent.CompletableFuture.completedFuture(exactRead.apply(key));
    }

    /** Number of actor-specific native snapshot reads, for order-selection cost controls. */
    public final Map<ActorId, Integer> snapshotReads = new HashMap<>();
    /** Material-only reads, which do not construct slot or equipment details. */
    public final Map<ActorId, Integer> aggregateReads = new HashMap<>();
    public final Map<ActorId, Map<ItemKey, Integer>> counts = new HashMap<>();
    /** Exact storage cells when a test exercises physical carrying capacity. */
    public final Map<ActorId, List<ai.epic.core.api.inventory.InventorySlotSnapshot>> storageSlots = new HashMap<>();
    public final Map<ActorId, ItemKey> held = new HashMap<>();
    public java.util.function.Consumer<ActorId> afterHeldSelection=actor->{ };
    public final Map<ActorId, ItemKey> offHand = new HashMap<>();
    public final List<Optional<ItemKey>> equips = new ArrayList<>();
    /** Armour worn, by actor and slot; a worn piece stays counted in what the actor carries. */
    public final Map<ActorId, Map<EquipmentSlot, ItemKey>> worn = new HashMap<>();
    public final Set<ItemKey> droppedItems = new HashSet<>();
    /** Requested off-field feet for pickups with a route support restriction. */
    public final List<ai.epic.core.api.inventory.PickupStance> pickupStances = new ArrayList<>();
    public final List<PickupRequest> pickups = new ArrayList<>();
    /** Pickup states {@link #pickupStatus} reports, by request; others are unsupported. */
    /** Exact terminal native status supplied by a directed pickup control. */
    public final Map<PickupRequestId, PickupStatus> pickupDiagnostics = new HashMap<>();
    public final Map<UUID, PickupState> pickupStates = new HashMap<>();
    public final List<ContainerTransferRequest> transfers = new ArrayList<>();
    private final Map<UUID, ContainerTransferStatus> completedTransfers = new HashMap<>();
    public boolean transferStatusUnavailable;
    public final List<CraftRequest> crafts = new ArrayList<>();
    /** A snapshot retained by a capsule after the actor's live inventory became unreadable. */
    public final Map<ActorId, InventorySnapshot> stored = new HashMap<>();
    /** Actors whose live inventory Core cannot read now, as for a body not observed. */
    public final java.util.Set<ActorId> unreadable = new java.util.HashSet<>();
    private final List<UUID> craftIds = new ArrayList<>();
    public final Map<UUID,ai.epic.core.api.inventory.CraftState> craftStates=new HashMap<>();
    public String craftRefusal;
    public boolean loseCraftSubmitReply;
    public boolean coldCraftHistory;
    public boolean cancelCraftPreparing;
    public java.util.function.Consumer<CraftRequest> beforeCraftSubmit=request->{};
    public CraftReceipt craftReceiptOverride;
    /** Receipts of completed crafts, by Core's craft id. */
    private final Map<UUID, CraftReceipt> receipts = new HashMap<>();
    private boolean craftRequestsForgotten;
    /** Matches Core3.12's memory-only craft service reset, without inferring whether a craft moved. */
    public void forgetCraftRequests() { this.receipts.clear(); this.craftRequestsForgotten=true; }
    /** The newest inventory checkpoint, moved by each completed craft. */
    private long checkpoint = 1L;
    public boolean detailsComplete=true;
    public void checkpointSequence(long checkpoint){this.checkpoint=checkpoint;}
    public ApiResult<ContainerTransferRequestId> transferRefusal;
    /** Every request id a caller's cancel stopped, in order. */
    public final List<UUID> cancelled = new ArrayList<>();
    /** While set, cancels answer {@code CONFLICT <family>_committing}. */
    public boolean committing;
    private final List<UUID> pickupIds = new ArrayList<>();
    private final Map<PickupRequestId, PickupReceipt> pickupReceipts = new HashMap<>();
    private final Map<PickupRequestId, PickupReceipt> creditedPickups = new HashMap<>();
    private final List<UUID> transferIds = new ArrayList<>();
    private final FakeEvents events;

    FakeInventory(final FakeEvents events) {
        this.events = events;
    }

    /** Sets how many of an item an actor carries. */
    public void carry(final ActorId actorId, final String item, final int amount) {
        this.counts.computeIfAbsent(actorId, ignored -> new HashMap<>()).put(new ItemKey(item), amount);
    }

    /** @return how many of an item an actor carries */
    public int count(final ActorId actorId, final String item) {
        return this.counts.getOrDefault(actorId, Map.of()).getOrDefault(new ItemKey(item), 0);
    }

    /** Ends the newest pickup, adding what it took. */
    public void completePickup(final int amount) {
        final PickupRequest request = this.pickups.getLast();
        final ItemKey item = request.preferredItem().orElseThrow();
        this.carry(request.actorId(), item.value(), this.count(request.actorId(), item.value()) + amount);
        final var id = new PickupRequestId(this.pickupIds.getLast());
        if (amount > 0) {
            request.exactItemEntity().ifPresent(entity -> this.pickupReceipts.put(id,
                new PickupReceipt(UUID.randomUUID(), id, request.actorId(), entity,
                    new ItemStackSnapshot(item, amount, 64, OptionalInt.empty(), OptionalInt.empty(), false,
                        Map.of(), false, Optional.empty(), Optional.empty(), Map.of()), 0, java.time.Instant.EPOCH)));
        }
        this.events.publish(CoreEventKind.INVENTORY, request.actorId(), id.value().toString(), "pickup_completed");
    }

    /** Ends the newest pickup as failed. */
    public void failPickup(final String detail) {
        this.events.publish(CoreEventKind.INVENTORY, this.pickups.getLast().actorId(), this.pickupIds.getLast().toString(), "pickup_failed_" + detail);
    }

    /** Ends the newest craft: its ingredients leave and what it made arrives, as the test names them. */
    public void completeCraft(final Map<String, Integer> change) {
        this.completeCraftUnseen(change);
        this.events.publish(CoreEventKind.INVENTORY, this.crafts.getLast().actorId(), this.craftIds.getLast().toString(), "craft_completed");
    }

    /** Completes the newest craft as {@link #completeCraft} does, publishing nothing. */
    public void completeCraftUnseen(final Map<String, Integer> change) {
        final CraftRequest request = this.crafts.getLast();
        change.forEach((item, amount) -> this.carry(request.actorId(), item, this.count(request.actorId(), item) + amount));
        this.checkpoint++;
        this.craftStates.put(this.craftIds.getLast(),ai.epic.core.api.inventory.CraftState.COMPLETED);
        final List<ItemStackSnapshot> made = new ArrayList<>();
        final List<ItemStackSnapshot> consumed = new ArrayList<>();
        change.forEach((item, amount) -> {
            // Core merges each item and splits the receipt at its observed stack limit.
            for (int left = Math.abs(amount); left > 0; left -= 64) {
                (amount > 0 ? made : consumed).add(new ItemStackSnapshot(new ItemKey(item), Math.min(left, 64), 64,
                    OptionalInt.empty(), OptionalInt.empty(), false, Map.of(), true, Optional.empty(), Optional.empty(), Map.of()));
            }
        });
        if (!made.isEmpty() && !consumed.isEmpty()) {
            this.receipts.put(this.craftIds.getLast(), new CraftReceipt(new CraftRequestId(this.craftIds.getLast()), request.actorId(),
                request.recipe(), request.crafts(), List.copyOf(made), List.copyOf(consumed), this.checkpoint, Instant.now()));
        }
    }

    /** Ends the newest craft as failed, as Core reports a failed approach to the table. */
    public void failCraft(final String detail) {
        this.craftStates.put(this.craftIds.getLast(),ai.epic.core.api.inventory.CraftState.FAILED);
        this.events.publish(CoreEventKind.INVENTORY, this.crafts.getLast().actorId(), this.craftIds.getLast().toString(), "craft_failed_" + detail);
    }

    /** Fails the newest transfer with Core's detail, moving nothing. */
    public void failTransfer(final String detail) {
        this.events.publish(CoreEventKind.INVENTORY, this.transfers.getLast().actorId(), this.transferIds.getLast().toString(),
            "container_transfer_failed_" + detail);
    }

    /** Completes the entire requested quantity. */
    public void completeTransfer() {
        this.completeTransfer(this.transfers.getLast().amount());
    }

    /** Completes the transfer with the actual amount moved even when it is smaller than the request. */
    public void completeTransfer(final int actualAmount) {
        final ContainerTransferRequest request = this.transfers.getLast();
        final UUID id = this.transferIds.getLast();
        final var chest = request.container();
        final String container = chest.worldKey() + "@" + (int) Math.floor(chest.x()) + ","
            + (int) Math.floor(chest.y()) + "," + (int) Math.floor(chest.z());
        final int delta = request.direction() == ContainerTransferDirection.WITHDRAW ? actualAmount : -actualAmount;
        this.carry(request.actorId(), request.item().value(), this.count(request.actorId(), request.item().value()) + delta);
        this.completedTransfers.put(id, new ContainerTransferStatus(new ContainerTransferRequestId(id), request.actorId(),
            ContainerTransferState.COMPLETED, container, actualAmount, "transferred", Instant.EPOCH));
        this.events.publish(CoreEventKind.INVENTORY, request.actorId(), id.toString(), "container_transfer_completed");
    }

    private Map<ItemKey, Integer> materialCounts(final ActorId actorId) {
        final Map<ItemKey, Integer> amounts = new HashMap<>(this.counts.getOrDefault(actorId, Map.of()));
        amounts.values().removeIf(amount -> amount <= 0);
        return Map.copyOf(amounts);
    }

    @Override
    public ApiResult<Map<ItemKey, Integer>> aggregateCounts(final ActorId actorId) {
        this.aggregateReads.merge(actorId, 1, Integer::sum);
        if (this.unreadable.contains(actorId)) {
            return ApiResult.failure(ai.epic.core.api.ApiOutcome.UNAVAILABLE, "actor_not_loaded", "fixture");
        }
        return ApiResult.success(this.materialCounts(actorId));
    }

    @Override
    public ApiResult<CarriedInventory> carried(final ActorId actorId) {
        if (this.unreadable.contains(actorId) && this.stored.containsKey(actorId)) {
            return ApiResult.success(new CarriedInventory(this.stored.get(actorId), true));
        }
        return InventoryService.super.carried(actorId);
    }

    @Override
    public ApiResult<InventorySnapshot> snapshot(final ActorId actorId) {
        this.snapshotReads.merge(actorId, 1, Integer::sum);
        if (this.unreadable.contains(actorId)) {
            return ApiResult.failure(ai.epic.core.api.ApiOutcome.UNAVAILABLE, "actor_not_loaded", "fixture");
        }
        final Map<ItemKey, Integer> carried = this.materialCounts(actorId);
        final Map<EquipmentSlot, ItemStackSnapshot> equipment = new HashMap<>();
        final ItemKey hand = this.held.get(actorId);
        if (hand != null && carried.getOrDefault(hand, 0) > 0) {
            equipment.put(EquipmentSlot.MAIN_HAND, new ItemStackSnapshot(
                hand, Math.min(64, carried.get(hand)), 64, OptionalInt.empty(), OptionalInt.empty(), false, Map.of(), true,
                Optional.empty(), Optional.empty(), Map.of()
            ));
        }
        this.worn.getOrDefault(actorId, Map.of()).forEach((slot, piece) -> equipment.put(slot, new ItemStackSnapshot(
            piece, 1, 1, OptionalInt.empty(), OptionalInt.empty(), false, Map.of(), true,
            Optional.empty(), Optional.empty(), Map.of()
        )));
        final ItemKey off = this.offHand.get(actorId);
        if (off != null && carried.getOrDefault(off, 0) > 0) {
            equipment.put(EquipmentSlot.OFF_HAND, new ItemStackSnapshot(
                off, 1, 64, OptionalInt.empty(), OptionalInt.empty(), false, Map.of(), true,
                Optional.empty(), Optional.empty(), Map.of()
            ));
        }
        return ApiResult.success(new InventorySnapshot(actorId, this.storageSlots.getOrDefault(actorId, List.of()),
            equipment, carried, this.detailsComplete, this.checkpoint, Instant.now()));
    }

    @Override
    public ApiResult<PickupRequestId> submitPickup(final PickupRequest request, final ai.epic.core.api.inventory.PickupStance stance) {
        this.pickupStances.add(stance);
        return this.submitPickup(request);
    }

    @Override
    public ApiResult<PickupRequestId> submitPickup(final PickupRequest request) {
        return this.acceptPickup(request, new PickupRequestId(UUID.randomUUID()));
    }

    private ApiResult<PickupRequestId> acceptPickup(final PickupRequest request, final PickupRequestId id) {
        this.pickupsAsked++;
        if (this.pickupRefusal != null) {
            return failure(ApiOutcome.CONFLICT, this.pickupRefusal, "fixture");
        }
        if (!this.droppedItems.contains(request.preferredItem().orElseThrow())) {
            return failure(ApiOutcome.NOT_FOUND, "item_not_found", "no matching dropped item within reach of the search");
        }
        this.pickups.add(request);
        this.pickupIds.add(id.value());
        return ApiResult.accepted(id);
    }

    /** Every pickup asked, accepted or refused. */
    public int pickupsAsked;
    /** A code every pickup is refused with at submission, or null to take them as usual. */
    public String pickupRefusal;

    /** @return the last accepted pickup's request id */
    public UUID lastPickupId() {
        return this.pickupIds.getLast();
    }

    @Override
    public ApiResult<PickupStatus> pickupStatus(final PickupRequestId requestId) {
        final PickupStatus diagnostic = this.pickupDiagnostics.get(requestId);
        if (diagnostic != null) return ApiResult.accepted(diagnostic);
        final PickupState state = this.pickupStates.get(requestId.value());
        if (state != null) {
            return ApiResult.accepted(new PickupStatus(requestId, this.pickups.getLast().actorId(), state, Optional.empty(), 0,
                state.name().toLowerCase(java.util.Locale.ROOT), java.time.Instant.EPOCH));
        }
        return failure(ApiOutcome.UNSUPPORTED, "status_unsupported", "fixture");
    }

    /** Makes an already committed receipt available to a subsequent fixture read. */
    public void exposePickupReceipt(final PickupReceipt receipt) {
        this.pickupReceipts.put(receipt.requestId(), receipt);
    }

    /** Exposes durable credit whose original source still needs its debit. */
    public void exposeCreditedPickup(final PickupReceipt receipt) {
        this.creditedPickups.put(receipt.requestId(), receipt);
    }

    @Override
    public ApiResult<PickupReceipt> recoverTrackedPickup(final PluginKey submitter, final PickupRequestId requestId) {
        final var receipt = this.creditedPickups.remove(requestId);
        if (receipt == null) return pickupReceipt(requestId);
        this.exposePickupReceipt(receipt);
        return ApiResult.success(receipt);
    }

    /** The lost pickup ID in a fixture with no saved locator. */
    public PickupRequestId missingPickupLocator;

    @Override
    public ApiResult<PickupRequestId> retryTrackedPickup(final PluginKey submitter, final PickupRequestId requestId,
            final ActorId actorId, final WorldActionRequestId origin, final WorldActionDrop source, final double radiusBlocks) {
        if (!requestId.equals(this.missingPickupLocator)) return failure(ApiOutcome.CONFLICT, "pickup_evidence_retained", "fixture");
        return this.acceptPickup(new PickupRequest(submitter, actorId, Optional.of(source.entityId()),
            Optional.of(source.item()), radiusBlocks, source.amount(), Optional.empty(), Optional.empty())
            .withBreakOrigin(origin), requestId);
    }

    @Override
    public ApiResult<PickupReceipt> pickupReceipt(final PickupRequestId requestId) {
        if (this.creditedPickups.containsKey(requestId)) {
            return failure(ApiOutcome.CONFLICT, "break_pickup_credited_source_still_present", "fixture");
        }
        final var receipt = this.pickupReceipts.get(requestId);
        if (receipt == null && requestId.equals(this.missingPickupLocator)) {
            return failure(ApiOutcome.NOT_FOUND, "pickup_not_found", "fixture");
        }
        return receipt == null ? failure(ApiOutcome.UNSUPPORTED, "receipt_unsupported", "fixture") : ApiResult.success(receipt);
    }

    @Override
    public ApiResult<ContainerSnapshot> container(final PluginKey submitter, final ActorId actorId, final String containerId) {
        return failure(ApiOutcome.UNSUPPORTED, "container_unsupported", "fixture");
    }

    @Override
    public ApiResult<ContainerTransferRequestId> submitContainerTransfer(final ContainerTransferRequest request) {
        if (this.transferRefusal != null) {
            return this.transferRefusal;
        }
        this.transfers.add(request);
        final ContainerTransferRequestId id = new ContainerTransferRequestId(UUID.randomUUID());
        this.transferIds.add(id.value());
        return ApiResult.accepted(id);
    }

    @Override
    public ApiResult<ContainerTransferStatus> containerTransferStatus(final ContainerTransferRequestId requestId) {
        final var status = this.completedTransfers.get(requestId.value());
        return status == null || this.transferStatusUnavailable
            ? failure(ApiOutcome.UNSUPPORTED, "status_unsupported", "fixture") : ApiResult.success(status);
    }

    @Override
    public ApiResult<ContainerTransferReceipt> containerTransferReceipt(final ContainerTransferRequestId requestId) {
        return failure(ApiOutcome.UNSUPPORTED, "receipt_unsupported", "fixture");
    }

    @Override
    public ApiResult<InventorySnapshot> selectHeldItem(final PluginKey submitter, final ActorId actorId, final Optional<ItemKey> item) {
        if (item.isPresent() && this.count(actorId, item.orElseThrow().value()) < 1) {
            return failure(ApiOutcome.CONFLICT, "item_not_carried", "the actor does not carry the item");
        }
        item.ifPresentOrElse(value -> this.held.put(actorId, value), () -> this.held.remove(actorId));
        this.afterHeldSelection.accept(actorId);
        return this.snapshot(actorId);
    }

    @Override
    public ApiResult<InventorySnapshot> equip(
        final PluginKey submitter,
        final ActorId actorId,
        final EquipmentSlot slot,
        final Optional<ItemKey> item
    ) {
        if (slot == EquipmentSlot.MAIN_HAND) {
            return failure(ApiOutcome.UNSUPPORTED, "equip_unsupported", "fixture");
        }
        if (item.isPresent() && this.count(actorId, item.orElseThrow().value()) < 1) {
            return failure(ApiOutcome.CONFLICT, "item_not_carried", "the actor does not carry the item");
        }
        if (slot != EquipmentSlot.OFF_HAND) {
            final Map<EquipmentSlot, ItemKey> armour = this.worn.computeIfAbsent(actorId, ignored -> new HashMap<>());
            item.ifPresentOrElse(value -> armour.put(slot, value), () -> armour.remove(slot));
            return this.snapshot(actorId);
        }
        this.equips.add(item);
        item.ifPresentOrElse(value -> this.offHand.put(actorId, value), () -> this.offHand.remove(actorId));
        return this.snapshot(actorId);
    }

    @Override
    public ApiResult<InventorySnapshot> selectHeldMatching(final PluginKey submitter, final ActorId actorId, final ItemSpec item) {
        return failure(ApiOutcome.UNSUPPORTED, "select_matching_unsupported", "fixture");
    }

    @Override
    public ApiResult<InventorySnapshot> equipMatching(
        final PluginKey submitter,
        final ActorId actorId,
        final EquipmentSlot slot,
        final ItemSpec item
    ) {
        return failure(ApiOutcome.UNSUPPORTED, "equip_unsupported", "fixture");
    }

    @Override
    public ApiResult<DropReceipt> drop(final DropRequest request) {
        return failure(ApiOutcome.UNSUPPORTED, "drop_unsupported", "fixture");
    }

    @Override
    public ApiResult<CraftRequestId> submitCraft(final CraftRequest request) {
        this.beforeCraftSubmit.accept(request);
        final var derived=CraftRequestId.forSubmission(request.submitter(),request.submissionKey());
        final int existing=this.craftIds.indexOf(derived.value());
        if(existing>=0) { return this.crafts.get(existing).equals(request) ? ApiResult.accepted(derived)
            : failure(ApiOutcome.CONFLICT,"submission_key_conflict","changed payload"); }
        if(this.craftRefusal!=null) { return failure(ApiOutcome.CONFLICT,this.craftRefusal,"fixture"); }
        this.crafts.add(request);this.craftIds.add(derived.value());this.craftStates.put(derived.value(),ai.epic.core.api.inventory.CraftState.APPROACHING);
        if(this.loseCraftSubmitReply) { throw new IllegalStateException("injected lost submit reply"); }
        return ApiResult.accepted(derived);
    }

    @Override
    public ApiResult<PickupStatus> cancelPickup(final PluginKey submitter, final PickupRequestId requestId) {
        final int index = this.pickupIds.indexOf(requestId.value());
        if (index < 0) {
            return failure(ApiOutcome.NOT_FOUND, "pickup_not_found", "fixture");
        }
        if (this.committing) {
            return failure(ApiOutcome.CONFLICT, "pickup_committing", "fixture");
        }
        final ActorId actorId = this.pickups.get(index).actorId();
        this.cancel(CoreEventKind.INVENTORY, actorId, requestId.value(), "pickup_failed_cancelled");
        return ApiResult.success(new PickupStatus(requestId, actorId, PickupState.CANCELLED, Optional.empty(), 0, "cancelled", Instant.EPOCH));
    }

    @Override
    public ApiResult<ContainerTransferStatus> cancelContainerTransfer(final PluginKey submitter, final ContainerTransferRequestId requestId) {
        final int index = this.transferIds.indexOf(requestId.value());
        if (index < 0) {
            return failure(ApiOutcome.NOT_FOUND, "container_transfer_not_found", "fixture");
        }
        if (this.committing) {
            return failure(ApiOutcome.CONFLICT, "container_transfer_committing", "fixture");
        }
        final ActorId actorId = this.transfers.get(index).actorId();
        this.cancel(CoreEventKind.INVENTORY, actorId, requestId.value(), "container_transfer_failed_cancelled");
        return ApiResult.success(new ContainerTransferStatus(requestId, actorId,
            ai.epic.core.api.inventory.ContainerTransferState.FAILED, "fixture", 0, "cancelled", Instant.EPOCH));
    }

    @Override
    public ApiResult<CraftStatus> cancelCraft(final PluginKey submitter, final CraftRequestId requestId) {
        final int index = this.craftIds.indexOf(requestId.value());
        if (index < 0) {
            if (coldCraftHistory) {
                return failure(ApiOutcome.UNAVAILABLE, "craft_evidence_loading_or_unreadable", "first cold craft-history lookup");
            }
            return failure(ApiOutcome.NOT_FOUND, "craft_not_found", "fixture");
        }
        if (this.committing) {
            return failure(ApiOutcome.CONFLICT, "craft_committing", "fixture");
        }
        if(this.cancelCraftPreparing) {
            this.craftStates.put(requestId.value(),ai.epic.core.api.inventory.CraftState.PREPARING);
            return ApiResult.success(new CraftStatus(requestId,this.crafts.get(index).actorId(),ai.epic.core.api.inventory.CraftState.PREPARING,0,"cancel_pending",Instant.EPOCH));
        }
        final ActorId actorId = this.crafts.get(index).actorId();
        this.craftStates.put(requestId.value(),ai.epic.core.api.inventory.CraftState.FAILED);
        this.cancel(CoreEventKind.INVENTORY, actorId, requestId.value(), "craft_failed_cancelled");
        return ApiResult.success(new CraftStatus(requestId, actorId, ai.epic.core.api.inventory.CraftState.FAILED, 0, "cancelled", Instant.EPOCH));
    }

    private void cancel(final CoreEventKind kind, final ActorId actorId, final UUID requestId, final String code) {
        this.cancelled.add(requestId);
        this.events.publish(kind, actorId, requestId.toString(), code);
    }

    @Override
    public ApiResult<CraftStatus> craftStatus(final CraftRequestId requestId) {
        if (this.craftRequestsForgotten) { return failure(ApiOutcome.NOT_FOUND,"craft_not_found","fixture restart"); }
        final int index=this.craftIds.indexOf(requestId.value());
        if(index<0) { return failure(ApiOutcome.NOT_FOUND,"craft_not_found","fixture"); }
        return ApiResult.success(new CraftStatus(requestId,this.crafts.get(index).actorId(),this.craftStates.get(requestId.value()),
            this.receipts.containsKey(requestId.value()) ? this.crafts.get(index).crafts() : 0,"fixture",Instant.EPOCH));
    }

    @Override
    public ApiResult<CraftReceipt> craftReceipt(final CraftRequestId requestId) {
        final CraftReceipt receipt = this.craftReceiptOverride!=null ? this.craftReceiptOverride : this.receipts.get(requestId.value());
        return receipt == null ? failure(ApiOutcome.NOT_FOUND, "craft_not_found", "fixture") : ApiResult.success(receipt);
    }
}
