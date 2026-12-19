package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.CraftRequest;
import ai.epic.core.api.inventory.CraftRequestId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.role.VillagerCraftingRecipes;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * The stages of {@code CRAFT_TO_ORDER} requests (Villagers API 3.5), for {@link VillagerRequestRunner}, which makes the
 * exchanges with the player that this owner asks for: the player's materials first ({@code taking_materials}, the
 * lines {@link VillagerCraftOrders#split} calls materials); then what the crafter's pockets and those materials lack,
 * from the village's store through {@link VillagerStoreErrands} ({@code fetching_from_store}, planned when the stage
 * starts by {@link VillagerCraftOrders#storeLines}; short, {@code materials_short}); then the crafting, one Core craft at
 * a time as {@link VillagerCraftingRecipes#plan} says from what the crafter carries ({@code inventory().submitCraft}, at
 * the village's table within the height band where the recipe needs one; Core walks the crafter there), until it
 * carries as many more of the item as ordered than when crafting began ({@code crafting}); and last the delivery
 * exchange, the item for the payment ({@code exchanging}). A craft's end comes from {@link VillagerWorkOutcomes}; a
 * failed one fails the order with Core's code, a refusal as busy or for Core's pause is asked again for up to
 * {@link VillagerRequestRunner#BUSY_LIMIT_TICKS}, and a plan that wants a material it lacks or a table the village has
 * not fails {@code materials_short} or {@code no_table}.
 *
 * <p>What the player handed over and the store gave is the ledger's ({@link VillagerObligations}): each completed craft
 * writes what it took and made ({@code writeUse}), so the
 * materials it took are discharged and the player's floor share of what it made on the way (planks from the player's logs)
 * is owed; the ordered item is never owed. What a craft took and made is Core's craft receipt's (API 3.8); without a
 * receipt it is the pockets' difference from before the craft, and a craft whose after-read Core cannot give is written
 * at the next look, before anything else. At an end
 * the order is forgotten ({@link #forget}), a craft Core completed before its cancel took written first; what is owed back
 * then goes back by the ledger.
 * Memory only, keyed by request. Server-thread only.</p>
 */
final class VillagerCraftErrands implements VillagerStagedErrands {
    /** Where an order stands. */
    enum Stage {
        /** The player's materials are being handed over. */
        TAKING,
        /** What is lacking is being fetched from the village's chests. */
        FETCHING,
        /** The item is being crafted. */
        CRAFTING,
        /** The item is being exchanged for the payment. */
        DELIVERING
    }

    private final InventoryService inventory;
    private final VillagerCraftDispatch crafts;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerStoreErrands store;
    private final VillagerCraftOrders orders;
    private final Function<VillagerResidentView, Optional<WorldPosition>> table;
    private final Logger logger;
    private final Map<VillagerRequestId, Order> running = new HashMap<>();
    private VillagerObligations obligations;

    /** @param obligations the ledger each craft's use is written to */
    void obligations(final VillagerObligations obligations) {
        this.obligations = Objects.requireNonNull(obligations, "obligations");
    }

    /**
     * @param inventory Core inventory, for what the crafter carries and its crafts
     * @param outcomes craft ends from Core events
     * @param store fetches and puts back the village's goods
     * @param orders the order rule, for what the store must give
     * @param table the crafting table of a resident's village within the height band, if any
     * @param logger where what an order leaves with the crafter is said
     */
    VillagerCraftErrands(
        final InventoryService inventory, final VillagerCraftDispatch crafts,final VillagerWorkOutcomes outcomes, final VillagerStoreErrands store,
        final VillagerCraftOrders orders, final Function<VillagerResidentView, Optional<WorldPosition>> table, final Logger logger
    ) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.crafts=Objects.requireNonNull(crafts,"crafts");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.store = Objects.requireNonNull(store, "store");
        this.orders = Objects.requireNonNull(orders, "orders");
        this.table = Objects.requireNonNull(table, "table");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    void request(final VillagerRequestId id,final ai.epic.villagers.api.VillagerResidentRequest request) {
        if(!(request.action() instanceof VillagerRequestAction.CraftToOrder action)) { throw new IllegalArgumentException("Craft request required."); }
        final var order=this.running.computeIfAbsent(id,ignored->new Order(VillagerCraftOrders.split(action.made(),action.playerGives())));
        if(order.fullRequest!=null && !order.fullRequest.equals(request.toString())) { throw new IllegalArgumentException("Craft request metadata changed under one id."); }
        order.fullRequest=request.toString();
    }

    /**
     * Advances an order.
     *
     * @param requestId the request
     * @param crafter the crafter, as captured now
     * @param capture the residents now
     * @param action the order
     * @param currentTick server tick
     * @return what the runner does next
     */
    @Override
    public Next advance(
        final VillagerRequestId requestId, final VillagerResidentView crafter, final VillagerResidentCapture capture,
        final VillagerRequestAction request, final long currentTick
    ) {
        final VillagerRequestAction.CraftToOrder action = (VillagerRequestAction.CraftToOrder) request;
        final Order order = this.running.computeIfAbsent(requestId, id -> new Order(VillagerCraftOrders.split(action.made(), action.playerGives())));
        order.ordered = action.made().item();
        if(order.identity!=null && !order.identity.equals(crafter.resident().identityId())) { return Next.failure("resident_changed"); }
        order.identity = crafter.resident().identityId();order.world=crafter.world().getUID();
        switch (order.stage) {
            case TAKING -> {
                if (!order.split.materials().isEmpty()) {
                    return Next.exchange(List.of(), order.split.materials(), false, "taking_materials");
                }
                order.stage = Stage.FETCHING;
                return this.advance(requestId, crafter, capture, action, currentTick);
            }
            case FETCHING -> {
                if (order.fromStore == null) {
                    final Map<ItemKey, Integer> pockets = this.carried(crafter.actorId());
                    order.target = pockets.getOrDefault(action.made().item(), 0) + action.made().amount();
                    final Optional<List<ExchangeLine>> lines = this.orders.storeLines(crafter, capture, action.made(), pockets, List.of());
                    if (lines.isEmpty()) {
                        return Next.failure(VillagerCraftOrders.MATERIALS_SHORT);
                    }
                    order.fromStore = lines.orElseThrow();
                }
                if (!order.fromStore.isEmpty()) {
                    final VillagerStoreErrands.Progress fetched = this.store.fetch(requestId, crafter, capture, order.fromStore, currentTick);
                    if (fetched.step() == VillagerStoreErrands.Step.WORKING) {
                        return Next.working(fetched.code());
                    }
                    if (fetched.step() == VillagerStoreErrands.Step.FAILED) {
                        return Next.failure(fetched.code());
                    }
                }
                order.stage = Stage.CRAFTING;
                return this.advance(requestId, crafter, capture, action, currentTick);
            }
            case CRAFTING -> {
                final Optional<Next> crafting = this.craft(requestId, order, crafter, action.made().item(), currentTick);
                if (crafting.isPresent()) {
                    return crafting.orElseThrow();
                }
                order.stage = Stage.DELIVERING;
                return Next.exchange(List.of(action.made()), order.split.payment(), true, "exchanging");
            }
            case DELIVERING -> {
                return Next.exchange(List.of(action.made()), order.split.payment(), true, "exchanging");
            }
            default -> throw new IllegalStateException();
        }
    }

    /**
     * Notes that the exchange an order asked for completed: the player's materials are carried now.
     *
     * @param requestId the request
     */
    @Override
    public void exchanged(final VillagerRequestId requestId) {
        final Order order = this.running.get(requestId);
        if (order != null && order.stage == Stage.TAKING) {
            order.materialsTaken = true;
            order.stage = Stage.FETCHING;
        }
    }

    /**
     * Forgets an order at its end, delivered or not, cancelling a craft and a fetch under way. A craft Core completed before
     * the cancel took (its receipt says so), or one completed whose use is not written yet, has its use written first, so
     * the materials it took are not left owed; one whose pockets cannot be read then stays owed, with a warning, which leans
     * to the player.
     */
    @Override
    public void forget(final VillagerRequestId requestId, final ActorId crafter) {
        final Order order = this.running.remove(requestId);
        if (order != null) {
            if (order.craft != null) {
                final UUID craft = order.craft;
                this.settleCraft(order, crafter);
                if (this.inventory.craftReceipt(new CraftRequestId(craft)).value().isPresent()) {
                    order.lastCraft = craft;
                    order.awaitingUse = true;
                }
            }
            if (order.awaitingUse && !this.writeUse(requestId, order, crafter)) {
                this.logger.warning("Craft order " + requestId + " ended with a craft's use not written: the materials it took stay"
                    + " owed to the player.");
            }
        }
        this.store.forget(requestId);
    }

    /**
     * Whether an order has begun to use the player's materials: they were handed over and crafting has begun. From then
     * the village's own reasons no longer end it (minds-opus and Minds as director, 2026-11-15): it finishes and
     * delivers unless the player leaves, its bound runs out, or the crafter cannot go on.
     *
     * @param requestId the request
     * @return whether it is so committed
     */
    boolean committed(final VillagerRequestId requestId) {
        final Order order = this.running.get(requestId);
        return order != null && order.materialsTaken && (order.stage == Stage.CRAFTING || order.stage == Stage.DELIVERING);
    }

    /** @return the stage an order stands at, or empty for none */
    Optional<Stage> stage(final VillagerRequestId requestId) {
        return Optional.ofNullable(this.running.get(requestId)).map(order -> order.stage);
    }

    /** The next craft step, or empty once the crafter carries the order. */
    private Optional<Next> craft(final VillagerRequestId requestId, final Order order, final VillagerResidentView crafter, final ItemKey item,
        final long currentTick) {
        if (order.awaitingUse) {
            // A craft completed whose use is not written yet: its after-read is tried again before anything else.
            if (!this.writeUse(requestId, order, crafter.actorId())) {
                return Optional.of(Next.working("crafting"));
            }
        }
        if (order.craft != null) {
            final Optional<VillagerWorkOutcomes.Outcome> end = this.crafts.poll(order.craft);
            if (end.isEmpty()) {
                if (currentTick - order.craftSince > VillagerStoreErrands.TRANSFER_LIMIT_TICKS) {
                    this.settleCraft(order, crafter.actorId());
                    return Optional.of(Next.failure("craft_timed_out"));
                }
                return Optional.of(Next.working("crafting"));
            }
            this.outcomes.forget(order.craft);
            order.lastCraft = order.craft;
            order.craft = null;
            if (!end.orElseThrow().completed()) {
                final String code = VillagerRequestRunner.code(end.orElseThrow().code());
                return Optional.of(Next.failure(code.startsWith("craft_failed") ? code : "craft_failed_" + code));
            }
            order.awaitingUse = true;
            if (!this.writeUse(requestId, order, crafter.actorId())) {
                return Optional.of(Next.working("crafting"));
            }
        }
        final Optional<WorldPosition> at = this.table.apply(crafter);
        final VillagerCraftingRecipes.Step step = VillagerCraftingRecipes.plan(item, order.target, this.carried(crafter.actorId()), at.isPresent());
        final VillagerCraftingRecipes.Craft craft;
        switch (step) {
            case VillagerCraftingRecipes.Done done -> {
                return Optional.empty();
            }
            case VillagerCraftingRecipes.Gather gather -> {
                return Optional.of(Next.failure(VillagerCraftOrders.MATERIALS_SHORT));
            }
            case VillagerCraftingRecipes.PlaceTable place -> {
                return Optional.of(Next.failure(VillagerCraftOrders.NO_TABLE));
            }
            case VillagerCraftingRecipes.Craft next -> craft = next;
        }
        if (craft.atTable() && at.isEmpty()) {
            return Optional.of(Next.failure(VillagerCraftOrders.NO_TABLE));
        }
        if(order.fullRequest==null) { return Optional.of(Next.failure("craft_request_context_missing")); }
        final ApiResult<CraftRequestId> submitted = this.crafts.submit(crafter.world().getUID(),order.identity,crafter.actorId(),"player",requestId.value(),
            VillagerCraftDispatch.context(Map.of("ordered",item.value(),"targetCount",Integer.toString(order.target),"request",order.fullRequest,
                "fromStore",String.valueOf(order.fromStore),"provider",crafter.snapshot().providerKey().toString())),
            craft.recipe(),craft.crafts(),craft.atTable() ? at : Optional.empty());
        if (submitted.value().isEmpty()) {
            if (submitted.outcome() == ApiOutcome.CONFLICT || VillagerMutations.paused(submitted.code())) {
                if (order.busySince < 0L) {
                    order.busySince = currentTick;
                }
                if (currentTick - order.busySince <= VillagerRequestRunner.BUSY_LIMIT_TICKS) {
                    return Optional.of(Next.working("waiting_busy"));
                }
            }
            return Optional.of(Next.failure("craft_failed_" + VillagerRequestRunner.code(submitted.code())));
        }
        order.busySince = -1L;
        order.craft = submitted.value().orElseThrow().value();
        order.craftSince = currentTick;
        this.outcomes.watch(order.craft);
        return Optional.of(Next.working("crafting"));
    }

    /**
     * Writes what a completed craft took and made into the ledger: the materials it took discharged, the player's share of
     * what it made on the way owed ({@link VillagerObligations#crafted}). Core's craft receipt says both exactly (API 3.8:
     * the stacks every craft of the request took, and the stacks it left), so no pocket read is needed while Core still has
     * it. Every actual output, including native container remainders, is aggregated before the share is rounded;
     * a present receipt never falls back to an output it does not report. Without an exact receipt, use remains unresolved: no inventory difference or nominal primary output substitutes for it.
     * The receipt id is used once atomically with debt updates, so a crash/replay cannot consume later materials twice.
     *
     * @return whether it was written; false while it needs the pockets and they cannot be read, when it is tried again
     */
    private boolean writeUse(final VillagerRequestId requestId, final Order order, final ActorId crafter) {
        if (!VillagerCraftUse.write(this.crafts.evidence(order.lastCraft),this.obligations,this.logger,requestId,order.identity,order.world,crafter,
            order.lastCraft,order.ordered)) { return false; }
        this.crafts.ack(order.lastCraft);
        order.awaitingUse = false;
        return true;
    }

    private void settleCraft(final Order order, final ActorId crafter) {
        if (order.craft != null) {
            this.inventory.cancelCraft(VillagerOwnership.PLUGIN_KEY, new CraftRequestId(order.craft));
            this.outcomes.forget(order.craft);
            order.craft = null;
        }
    }

    private Map<ItemKey, Integer> carried(final ActorId actorId) {
        return this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of());
    }

    /** One order's progress. */
    private static final class Order {
        private final VillagerCraftOrders.Split split;
        private Stage stage = Stage.TAKING;
        private boolean materialsTaken;
        private List<ExchangeLine> fromStore;
        /** How many of the item the crafter is to carry when done. */
        private int target;
        private UUID craft;
        /** Whether a craft completed whose use is not written yet. */
        private boolean awaitingUse;
        /** Core's id of the last craft that ended, whose receipt says what it made. */
        private UUID lastCraft;
        /** The crafter's character, whose ledger rows a craft's use changes. */
        private String fullRequest;
        private UUID identity;
        private UUID world;
        /** The item ordered, which is never owed. */
        private ItemKey ordered;
        private long craftSince;
        private long busySince = -1L;

        private Order(final VillagerCraftOrders.Split split) {
            this.split = split;
        }
    }
}
