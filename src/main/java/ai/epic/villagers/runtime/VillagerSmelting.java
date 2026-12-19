package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.inventory.ContainerSlotRole;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.role.VillagerSmeltingRecipes;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Has a village's smelters make in a furnace what its residents need and no crafter can make: glass,
 * stone, ingots, bricks, and charcoal for torches (items are made by player-like
 * crafting at a crafting table and smelting in a furnace, through Core).
 *
 * <p>A smelter is a resident of one of the {@link #SMELTER_ROLES}, or in a village with none of them its
 * stand-in crafter ({@link VillagerCraftingRules#standInCrafter}), which smelts only {@link #STAND_IN_OUTPUTS}: iron and copper
 * ingots and charcoal ("get them crafting buckets they will need to mine iron and smelt it to do
 * that"). A smelter has at most one order. Every
 * {@link #CHECK_PERIOD_TICKS} a smelter without an order that is awake and free takes the first
 * resident's {@code NEED} (food aside) that names an item with a furnace recipe
 * ({@link VillagerSmeltingRecipes}), that it does not carry and that no other smelter of the village
 * has an order for: as many as the wish misses, at most {@link #MAXIMUM_AMOUNT}. Its own
 * {@code NEED} wishes ({@link #wishes}, merged into its wishlist and filled by the storehouse and its
 * neighbours) name what it lacks: the input, the fuel ({@link VillagerSmeltingRecipes#fuel}, coal
 * first), and a furnace when none stands beside a workstation ({@link VillagerWorkstationBlocks}),
 * which a crafter makes ({@link VillagerCrafting}); each village's first smelter keeps that need
 * for a furnace standing while the village has none, order or no order ({@link #wishes}); a stand-in keeps it
 * from its first order on, since a village with no iron to smelt has no use for a furnace. A
 * carried furnace is placed beside the nearest
 * workstation through Core ({@code PLACE_BLOCK} with approach, the furnace taken in hand first). Then
 * the input goes into the furnace's {@code INPUT} slot and the fuel into its {@code FUEL} slot
 * ({@code inventory().submitContainerTransfer}, API 2.46, Core walking the smelter to it), and once
 * the batch has had {@link VillagerSmeltingRecipes#TICKS_PER_ITEM} a item the output is taken from
 * the {@code OUTPUT} slot, again a while later while some is still cooking. Once the smelter carries
 * as many more as the wish missed than it did when it took the order, the order is done and
 * {@link VillagerGifts} hands the output over. A charcoal order whose receiver no longer wishes for it, with nothing
 * in the furnace yet, is finished for the village's chests as a stock order is ("Fix the charcoal
 * chain"). An order whose smelter carries what it takes says once what else it waits on. One that has stood in
 * review for a game day is retired with a record ({@link VillagerCookingStations#retireOldReviews};
 * "Retire with a record"), and what it left in its furnace is taken out before the next batch reserves it. One whose
 * fuel, output or storage step Core refused several times in a row, nothing having moved, is retired so at once
 * ({@link VillagerCookingRecovery}). Any
 * other order whose receiver no longer wishes for it, whose
 * smelter has been missing from the capture for {@link #UNSEEN_TICKS}, that makes no progress for
 * {@link #ORDER_STALE_TICKS}, or whose furnace order {@link VillagerCookingBatch} refuses, is dropped with its
 * reason logged; a dropped order or a refused step
 * leaves the smelter alone for {@link #AFTER_FAILURE_TICKS}, and a failed step too, twice as long after
 * each further failure in a row, at most {@link #FAILURE_LIMIT_TICKS}, until one of its steps completes. A step starts only while the
 * smelter is free (awake, its village not alarmed, driven by no other owner); its patrol or feature
 * visit is ended first ({@code release}). Each step and its end is logged, a furnace step with the furnace's
 * place and the output it is for. For a new journalled batch, the smelter passes over a furnace with
 * raw input or finished output and searches the other standing furnaces. An admitted batch retains
 * its original station. The legacy transfer path clears leftovers through {@link #clear}.</p>
 *
 * <p>A smelter of a smelter role fills stock after directed needs: iron for trade, then copper
 * for tools and armour. An open need for a metal suppresses its stock order. One stock order runs
 * in a village at a time, and a stand-in takes none. From the ore in the smelter's pockets or the
 * village's stock, smelt up to the gap at {@link #INGOT_STOCK} and deposit the ingots through Core.</p>
 *
 * <p>Cooking (Minds, 2026-11-13: food before iron, and meat never taken from the starving to cook it): before any
 * other order, a smelter of any kind, a stand-in too, cooks raw beef, porkchop, mutton, chicken, cod or salmon that lies in its
 * village's chests or its own pockets, while nobody of the village is at the edge of starving, at a furnace already
 * standing and with fuel in its pockets or the chests; it orders no furnace for it ({@link #cookOrder},
 * {@link #cooking}). A new hunger emergency frees the raw ingredients before a furnace deposit commits.
 * A deposit already committing retains its original request. Production food orders bind their original character, body, furnace, village chest,
 * input and recipe in {@link VillagerCookingJournal} before the first physical move.
 * {@link VillagerCookingRecovery} resumes from original typed Core receipts at restart.
 * Signed output reaches the recorded chest in its actual component and quantity.</p>
 *
 * <p>The host may {@link #preempt} a smelter's order when another owner, such as a conversation
 * hold, takes the smelter. An order whose input is already in the furnace is kept, since dropping
 * it would lose track of the batch: a fuel or output transfer under way finishes as a normal step,
 * and no further step starts while the smelter is {@code busy}, so the batch goes on once the hold
 * ends. Any other order ends at once, with no rest or failure counted, so its receiver's wish and
 * the smelter's material wishes are free for another smelter. A furnace placement under way is
 * cancelled through Core ({@code worldActions().cancel}, API 2.102), and so is an input transfer
 * still walking the smelter to the furnace ({@code inventory().cancelContainerTransfer}, API 2.104).
 * One the cancel does not stop (Core committing it, or already ended) keeps the smelter counted as
 * driven ({@link #activeActorIds}), taking no new order, until that transfer's end event or
 * {@link #STEP_TIMEOUT_TICKS} after it was submitted. Server-thread only.</p>
 */
public final class VillagerSmelting {
    /** Roles that smelt for their village. */
    public static final Set<String> SMELTER_ROLES = Set.of("blacksmith", "stone_mason", "carpenter");
    /** What a stand-in smelter makes: the ingots a bucket takes, and the charcoal that fuels them and lights torches. */
    static final Set<ItemKey> STAND_IN_OUTPUTS = Set.of(new ItemKey("minecraft:iron_ingot"),
        new ItemKey("minecraft:copper_ingot"), new ItemKey("minecraft:charcoal"));
    static final long CHECK_PERIOD_TICKS = VillagerWorkRounds.PERIOD_TICKS;
    /** How often the orders in review are looked over for one to retire: a minute. */
    static final long REVIEW_LOOK_TICKS = 1_200L;
    static final long STEP_TIMEOUT_TICKS = 6_000L;
    static final long ORDER_STALE_TICKS = 24_000L;
    static final long UNSEEN_TICKS = 1_200L;
    static final long AFTER_FAILURE_TICKS = 600L;
    /** Longest wait after a smelter's steps failed many times in a row, as {@link VillagerCrafting#FAILURE_LIMIT_TICKS}. */
    static final long FAILURE_LIMIT_TICKS = VillagerCrafting.FAILURE_LIMIT_TICKS;
    /** The most of one item an order smelts: one furnace input stack. */
    static final int MAXIMUM_AMOUNT = 64;
    /** Stock target per metal when no active order needs its ingots. */
    static final int INGOT_STOCK = 9;
    /** Pieces of meat a smelter cooks in one order: a furnace's worth of one coal. */
    static final int COOK_AT_ONCE = 8;
    private static final ItemKey IRON_INGOT = new ItemKey("minecraft:iron_ingot");
    private static final ItemKey COPPER_INGOT = new ItemKey("minecraft:copper_ingot");
    private static final ItemKey RAW_COPPER = new ItemKey("minecraft:raw_copper");
    private static final ItemKey RAW_IRON = new ItemKey("minecraft:raw_iron");
    static final ItemKey FURNACE = new ItemKey(VillagerWorkstationBlocks.FURNACE);
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_furnace";

    private final InventoryService inventory;
    private final WorldActionService worldActions;
    private final CapabilityService capabilities;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerWorkstationBlocks furnaces;
    private final Function<ActorId, ApiResult<List<VillagerWish>>> residentWishes;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private VillagerCookingStations cookingStations;
    private VillagerCookingRecovery cookingRecovery;
    private VillagerSmeltHandover handover;
    private FurnaceSlots furnaceSlots = (world, x, y, z) -> Map.of();
    private final Map<ActorId, Order> orders = new HashMap<>();
    /** Smelters whose order was cut short while Core still runs a transfer for it that a cancel did not stop. */
    private final Map<ActorId, Drain> draining = new HashMap<>();
    private final Map<ActorId, List<VillagerWish>> materials = new HashMap<>();
    /** What each smelter's waiting order was last said to wait on. */
    private final Map<ActorId, String> waitSaid = new HashMap<>();
    private long nextReviewLookTick = Long.MIN_VALUE;
    /** Each village's first smelter's standing need for a furnace, while the village has none. */
    private Map<ActorId, VillagerWish> furnaceNeeds = Map.of();
    /** Stand-in smelters that have taken an order; from then on each keeps its village a furnace. */
    private final Set<ActorId> standInsWithOrders = new java.util.HashSet<>();
    private final Map<ActorId, Long> restUntil = new HashMap<>();
    private final VillagerRetryBackoff<ActorId> stepFailures = new VillagerRetryBackoff<>(AFTER_FAILURE_TICKS, FAILURE_LIMIT_TICKS);
    final VillagerWorkRounds workRound = new VillagerWorkRounds(VillagerWorkRounds.Duty.SMELTING);
    /** How many of an item a resident's village holds in its chests; null until the host supplies it, and then no stock is smelted. */
    private java.util.function.ToIntBiFunction<VillagerResidentView, ItemKey> stock;
    private java.util.function.BiPredicate<VillagerResidentView, List<ItemKey>> availableInput = (view, items) -> false;
    /** How many of an item a resident's village holds in its chests, for cooking; null until the host supplies it, and then nothing is cooked. */
    private java.util.function.ToIntBiFunction<VillagerResidentView, ItemKey> cookable;
    private java.util.function.Predicate<String> mayCook = village -> false;

    /**
     * Creates the owner.
     *
     * @param inventory Core inventory, for what smelters carry and the furnace transfers
     * @param worldActions Core world actions, for placing a furnace
     * @param capabilities Core capabilities, for whether placement is available
     * @param outcomes transfer and placement ends learned from Core events
     * @param catalog the villages' features, their workstations among them
     * @param furnaces finds a village's furnace and a cell for a new one
     * @param residentWishes each resident's wishlist
     * @param release ends a smelter's patrol or feature visit before a step walks it
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    public VillagerSmelting(
        final InventoryService inventory,
        final WorldActionService worldActions,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog,
        final VillagerWorkstationBlocks furnaces,
        final Function<ActorId, ApiResult<List<VillagerWish>>> residentWishes,
        final Consumer<ActorId> release,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.furnaces = Objects.requireNonNull(furnaces, "furnaces");
        this.residentWishes = Objects.requireNonNull(residentWishes, "residentWishes");
        this.release = Objects.requireNonNull(release, "release");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Turns cooking on.
     *
     * @param cookable how many of an item a resident's village holds in its chests, 0 while any chest is not read
     * @param mayCook whether a village, by key, has nobody at the edge of starving
     */
    public void cooking(final java.util.function.ToIntBiFunction<VillagerResidentView, ItemKey> cookable,
        final java.util.function.Predicate<String> mayCook) {
        this.cookable = Objects.requireNonNull(cookable, "cookable");
        this.mayCook = Objects.requireNonNull(mayCook, "mayCook");
    }

    /** Installs the reservations recovered from this world's cooking journal before running any smelter. */
    void cookingStations(VillagerCookingStations stations) {
        this.cookingStations = Objects.requireNonNull(stations);
    }

    /** Routes cooking and directed smelting through original Core furnace operations and the local durable journal. */
    void durableCooking(VillagerCookingJournal journal) {
        this.cookingStations(new VillagerCookingStations(journal,this.logger));
        this.cookingRecovery = new VillagerCookingRecovery(journal,this.cookingStations,this.inventory,this.release,this.logger,
            (view,item) -> this.cookable == null ? 0 : this.cookable.applyAsInt(view,item));
        this.cookingRecovery.wallClock(() -> this.clock.get().toEpochMilli());
    }

    /** Installs the normal approach and recipient eligibility checks for original workpieces. */
    void directedHandovers(ai.epic.core.api.navigation.NavigationService navigation,
                           java.util.function.BiPredicate<VillagerResidentView,VillagerResidentView> allowed) {
        this.handover=new VillagerSmeltHandover(this.inventory,navigation,this.residentWishes,allowed,this.release);
        this.cookingRecovery.handover(handover);
    }

    private boolean occupied(Order own, UUID world, VillagerWorkstationBlocks.Cell at) {
        return this.cookingStations != null && this.cookingStations.reserved(world,at)
            || this.draining.values().stream().anyMatch(drain -> world.equals(drain.world()) && at.equals(drain.furnace()))
            || this.orders.values().stream().anyMatch(other -> other != own && world.equals(other.furnaceWorld) && at.equals(other.furnace));
    }

    /** Finds the first unreserved furnace whose input and result are free for a new native batch. */
    private Optional<VillagerWorkstationBlocks.Cell> batchFurnace(
        VillagerResidentView smelter, List<VillagerVillageFeatureCatalog.Feature> stations,
        Order order, VillagerWorkstationBlocks.Cell first
    ) {
        if (this.slotsFree(smelter, first)) {
            return Optional.of(first);
        }
        return this.furnaces.table(smelter.world(), stations, at -> !at.equals(first)
            && !this.occupied(order, smelter.world().getUID(), at) && this.slotsFree(smelter, at));
    }

    private boolean slotsFree(VillagerResidentView smelter, VillagerWorkstationBlocks.Cell at) {
        var slots = this.furnaceSlots.read(smelter.world(), at.x(), at.y(), at.z());
        return !slots.containsKey(ContainerSlotRole.INPUT) && !slots.containsKey(ContainerSlotRole.OUTPUT);
    }

    /** Goods reserved for a currently bound smelting order cannot be offered to unrelated residents. */
    Set<ItemKey> reservedOutput(ActorId actor) {
        return this.cookingStations == null ? Set.of() : this.cookingStations.forActor(actor)
            .filter(order -> !order.plan().cooking()).map(order -> Set.of(order.plan().cooked())).orElse(Set.of());
    }

    /** Connects the server-thread storehouse read used for a charcoal input request. */
    void availableInput(final java.util.function.BiPredicate<VillagerResidentView, List<ItemKey>> source) {
        this.availableInput = Objects.requireNonNull(source, "source");
    }

    /** @param stock how many of an item a resident's village holds in its chests, for the ingots kept for trade */
    public void stock(final java.util.function.ToIntBiFunction<VillagerResidentView, ItemKey> stock) {
        this.stock = Objects.requireNonNull(stock, "stock");
    }

    /**
     * Ends finished steps and, once a check is due, takes orders and advances them.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives now
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy) {
        this.drain(currentTick);
        if (!capture.complete() || this.cookingStations != null && !this.cookingStations.ready(currentTick)) {
            return;
        }
        if (this.cookingStations != null && currentTick >= this.nextReviewLookTick) {
            this.nextReviewLookTick = currentTick + REVIEW_LOOK_TICKS;
            for (VillagerCookingBatch retired : this.cookingStations.retireOldReviews(this.clock.get().toEpochMilli())) {
                this.logger.info("Smelting order " + retired.id() + " for " + retired.cooked().value() + " in village " + retired.village()
                    + " is retired with a record after a game day in review: the furnace at " + retired.furnace().x() + ","
                    + retired.furnace().y() + "," + retired.furnace().z() + " is free again, and what it still holds is taken out by"
                    + " the next smelter.");
            }
        }
        for (Order order : List.copyOf(this.orders.values())) {
            if (order.pending != null) {
                this.endStep(order, currentTick);
            }
            if (this.orders.get(order.smelter) == order && order.cookingBeforeInput()
                && (order.stopCooking || !this.mayCook.test(order.villageKey))) {
                this.stopCooking(order, currentTick);
            }
        }
        if (this.cookingRecovery != null) {
            for (var row : this.cookingStations.unsettled()) {
                if (row.phase() == VillagerCookingJournal.Phase.ACTIVE && row.plan().cooking() && !this.mayCook.test(row.plan().village())) {
                    this.cookingRecovery.preempt(row.plan().actor());
                }
            }
        }
        this.restUntil.values().removeIf(until -> until <= currentTick);
        if (!this.workRound.due(currentTick)) {
            return;
        }
        this.keepFurnaces(capture);
        if (this.handover!=null) { this.handover.context(capture,alarmed,busy); }
        if (this.cookingRecovery != null) {
            for (var retained : this.cookingStations.unsettled()) {
                var batch = retained.plan();
                var view = capture.byActor(batch.actor());
                boolean free = view.filter(found -> found.phase() == VillagerDailyPhase.ACTIVE).isPresent()
                    && !alarmed.contains(batch.village()) && !busy.contains(batch.actor());
                boolean allowIntake=free;
                if (!batch.shelves() && free) {
                    var recipient=batch.recipient().map(VillagerCookingBatch.Recipient::actor).orElse(batch.actor());
                    var original=capture.byActor(recipient);
                    if (original.isEmpty()) {
                        allowIntake = false;
                    } else if (batch.recipient().filter(p -> !p.matches(original.get())).isPresent()) {
                        allowIntake = false;
                        if (VillagerCookingBatch.Recipient.of(original.get()).isPresent()) {
                            this.cookingRecovery.preempt(batch.actor());
                        }
                    }
                    var current = allowIntake ? this.residentWishes.apply(recipient).value() : Optional.<List<VillagerWish>>empty();
                    if (current.isEmpty()) {
                        allowIntake = false;
                    } else if (current.get().stream().noneMatch(wish -> wish.kind() == VillagerWishKind.NEED
                            && wish.purpose() == batch.purpose() && wish.accepted().contains(batch.cooked())
                            && wish.missing() >= batch.requested())) {
                        allowIntake = false;
                        this.cookingRecovery.preempt(batch.actor());
                    }
                }
                this.cookingRecovery.advance(retained,view,free,this.mayCook.test(batch.village()),allowIntake,currentTick);
            }
        }
        for (Order order : List.copyOf(this.orders.values())) {
            if (capture.byActor(order.smelter).isPresent()) {
                order.seenTick = currentTick;
            }
            final String why = currentTick >= order.seenTick + UNSEEN_TICKS ? "the smelter is not seen"
                : currentTick >= order.progressTick + ORDER_STALE_TICKS ? "it made no progress"
                : !order.stock && !this.stillWished(order) ? "the receiver no longer wishes for it" : null;
            if (why != null && order.pending == null && !order.inputLoaded && why.startsWith("the receiver")
                && order.recipe.output().value().equals("minecraft:charcoal")) {
                // "Fix the charcoal chain". Live on the test server: a torch order moved between crafters every minute
                // or so, each move ended the charcoal order made for it, and no charcoal was made. The charcoal is made
                // all the same and put in the village's chests, where the next torch order finds it.
                order.stock = true;
                order.recipient = Optional.empty();
                this.logger.info("Smelting order for minecraft:charcoal in village " + order.villageKey
                    + " is finished for the village's chests: the receiver no longer wishes for it.");
            } else if (why != null && order.pending == null) {
                this.drop(order, "dropped: " + why);
                this.restUntil.put(order.smelter, currentTick + AFTER_FAILURE_TICKS);
            }
        }
        for (VillagerResidentView smelter : capture.residents()) {
            if (!smelts(smelter, capture) || smelter.position() == null
                    || this.cookingStations != null && this.cookingStations.forActor(smelter.actorId()).isPresent()) {
                continue;
            }
            final Order existing = this.orders.get(smelter.actorId());
            final boolean free = smelter.phase() == VillagerDailyPhase.ACTIVE && !alarmed.contains(smelter.villageKey())
                && !busy.contains(smelter.actorId()) && !this.restUntil.containsKey(smelter.actorId())
                && !this.draining.containsKey(smelter.actorId());
            if (existing == null && !free) {
                continue;
            }
            final Map<ItemKey, Integer> carried = this.carried(smelter.actorId());
            final Order order;
            if (existing == null) {
                order = this.take(smelter, capture, carried, currentTick);
            } else if (free && existing.pending == null && !existing.inputLoaded
                && existing.loadedTick == Long.MIN_VALUE
                && unfundedNeighbourStone(smelter, existing.receiver, existing.recipe, existing.amount, carried)) {
                order = this.availableCharcoal(smelter, carried, currentTick, Optional.of(existing)).orElse(existing);
            } else {
                order = existing;
            }
            if (order != null && order.pending == null) {
                this.advance(order, smelter, carried, free, currentTick);
            }
        }
    }

    /** Binds only this order's raw ingredient wish to its actual storehouse trip. Personal meals keep their own trip. */
    void ingredientFetch(final ActorId actor, final VillagerWish wish, final java.util.function.LongConsumer cancelOriginal) {
        final var order = this.orders.get(actor);
        if (order != null && order.cookingBeforeInput() && wish.accepted().equals(order.recipe.input())
            && this.materials.getOrDefault(actor, List.of()).contains(wish)) {
            order.cancelIngredientFetch = cancelOriginal;
        }
    }

    private void stopCooking(final Order order, final long tick) {
        final boolean first = !order.stopCooking;
        order.stopCooking = true;
        this.materials.remove(order.smelter);
        if (order.cancelIngredientFetch != null) {
            order.cancelIngredientFetch.accept(tick);
            order.cancelIngredientFetch = null;
        }
        if (order.pending == null) {
            this.drop(order, "raw food is needed by a resident at the edge of starvation");
        } else if (first) {
            final boolean stopped = order.pendingSlot == null && !order.shelving
                ? VillagerCoreCancels.worldAction(this.worldActions, order.pending)
                : VillagerCoreCancels.transfer(this.inventory, order.pending);
            if (stopped) {
                this.drop(order, "the uncommitted cooking step was cancelled to keep raw food available");
            }
        }
    }

    /**
     * Reports a smelter's material wishes for its order.
     *
     * @param actorId a resident
     * @return what it needs to smelt its order, empty for anyone else
     */
    public List<VillagerWish> wishes(final ActorId actorId) {
        final var cooking = this.orders.get(actorId);
        final List<VillagerWish> order = cooking != null && cooking.cookingBeforeInput()
            && (cooking.stopCooking || !this.mayCook.test(cooking.villageKey)) ? List.of() : this.materials.getOrDefault(actorId, List.of());
        if (this.cookingRecovery != null) {
            var need = this.cookingRecovery.needsFuel(actorId);
            if (need.isPresent()) {
                return List.of(this.cookingFuelWish(need.get(),this.cookingStations.forActor(actorId).orElseThrow().plan().cooked()));
            }
        }
        final VillagerWish furnace = this.furnaceNeeds.get(actorId);
        return furnace == null || order.stream().anyMatch(wish -> wish.accepted().contains(FURNACE)) ? order
            : java.util.stream.Stream.concat(order.stream(), java.util.stream.Stream.of(furnace)).toList();
    }

    /**
     * Has each village's first smelter by actor id keep a need for a furnace while none stands
     * beside its workstations and it carries none, order or no order (live 2026-10-28: the need
     * lived only with a smelting order, so each dropped order took the furnace's crafting order
     * with it and no village ever had a furnace).
     */
    private void keepFurnaces(final VillagerResidentCapture capture) {
        final Map<ActorId, VillagerWish> next = new HashMap<>();
        final Map<String, VillagerResidentView> first = new HashMap<>();
        capture.residents().stream()
            .filter(view -> SMELTER_ROLES.contains(view.professionId())
                || this.standInsWithOrders.contains(view.actorId()) && VillagerCraftingRules.standInCrafter(view, capture))
            .sorted(java.util.Comparator.comparing(view -> view.actorId().toString()))
            .forEach(view -> first.putIfAbsent(view.villageKey(), view));
        for (VillagerResidentView smelter : first.values()) {
            final List<VillagerVillageFeatureCatalog.Feature> stations = this.catalog
                .features(smelter.villageKey(), VillagerVillageFeatureKind.WORKSTATION).stream()
                .filter(station -> station.worldId().equals(smelter.world().getUID()))
                .toList();
            if (!stations.isEmpty() && this.furnaces.table(smelter.world(), stations).isEmpty()
                && this.carried(smelter.actorId()).getOrDefault(FURNACE, 0) == 0) {
                next.put(smelter.actorId(), new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(FURNACE),
                    1, 0, "a smelter keeps a furnace for the village"));
            }
        }
        this.furnaceNeeds = Map.copyOf(next);
    }

    /** @return smelters whose step runs in Core, and those whose cut-short order's transfer Core still runs */
    public Set<ActorId> activeActorIds() {
        return java.util.stream.Stream.concat(
            this.orders.values().stream().filter(order -> order.pending != null).map(order -> order.smelter),
            java.util.stream.Stream.concat(this.draining.keySet().stream(),this.cookingRecovery == null
                ? java.util.stream.Stream.empty() : this.cookingRecovery.activeActors().stream())
        ).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * Ends a smelter's order because another owner, such as a conversation hold, now has it. An
     * order whose input is in the furnace is kept: a fuel or output transfer under way finishes as
     * a normal step, and the busy gate in {@link #tick} starts no further step until the hold ends.
     * Otherwise a furnace placement or input transfer under way is cancelled in Core; an input
     * transfer the cancel does not stop is left to finish while the smelter stays in
     * {@link #activeActorIds} and takes no new order. No rest or failure is counted. Nothing happens for a smelter without
     * an order, nor for an order with no step under way, which stands and waits for its input or fuel.
     *
     * @param actorId resident actor
     * @param currentTick server tick
     * @return true when an order was ended or set to end; false when there was none, its loaded
     *     batch keeps it, or it only waits with no step under way
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final Order order = this.orders.get(actorId);
        if (order == null && this.cookingRecovery != null) {
            return this.cookingRecovery.preempt(actorId);
        }
        if (order == null || order.inputLoaded) {
            // A loaded batch's order is kept: dropping it would leave the batch in the furnace untracked.
            return false;
        }
        if (order.pending == null) {
            // An order that only waits for its input or fuel stands. First for charcoal ("Fix the
            // charcoal chain"; live on the test server the chest trip that fetched its log, and every trade or talk, ended the
            // order, so none was ever made), then for every order: live 2026-11-30 on the test server, 17 stone and beef orders
            // were cut short this way in two hours and 2 of 36 smelting orders were made. Nothing runs in Core for it,
            // the busy gate starts no step, and the stale clock still ends it.
            return false;
        }
        String step = "";
        if (order.pending != null) {
            final UUID pending = order.pending;
            // A placement is the only step without a furnace slot.
            final boolean placement = order.pendingSlot == null && !order.shelving;
            order.pending = null;
            order.pendingSlot = null;
            if (placement) {
                this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(pending));
                this.outcomes.forget(pending);
                step = "; its furnace placement is cancelled";
            } else if (this.outcomes.outcome(pending).isEmpty() && VillagerCoreCancels.transfer(this.inventory, pending)) {
                this.outcomes.forget(pending);
                step = "; its furnace transfer is cancelled";
            } else if (this.outcomes.outcome(pending).isEmpty()) {
                this.draining.put(actorId, new Drain(pending, order.stepTick + STEP_TIMEOUT_TICKS,order.furnaceWorld,order.furnace));
                step = "; Core finishes its furnace transfer first";
            } else {
                this.outcomes.forget(pending);
            }
        }
        this.drop(order, "cut short: another owner has the smelter" + step);
        return true;
    }

    /** Forgets every order; a step already submitted finishes in Core. */
    public void stop() {
        this.orders.values().stream().filter(order -> order.pending != null).forEach(order -> this.outcomes.forget(order.pending));
        this.orders.clear();
        if (this.cookingRecovery != null) { this.cookingRecovery.close(); }
        this.draining.values().forEach(drain -> this.outcomes.forget(drain.requestId()));
        this.draining.clear();
        this.materials.clear();
        this.furnaceNeeds = Map.of();
        this.standInsWithOrders.clear();
        this.restUntil.clear();
        this.stepFailures.clear();
        this.workRound.reset();
    }

    private Order take(
        final VillagerResidentView smelter,
        final VillagerResidentCapture capture,
        final Map<ItemKey, Integer> carried,
        final long currentTick
    ) {
        final List<VillagerResidentView> neighbours = capture.residents().stream()
            .filter(view -> view.villageKey().equals(smelter.villageKey()))
            .sorted(Comparator.comparing(view -> view.actorId().toString()))
            .toList();
        final boolean standIn = !SMELTER_ROLES.contains(smelter.professionId());
        // Food before iron: meat lying raw in the village is cooked before any other order is taken.
        final Order cooking = this.cookOrder(smelter, carried, currentTick);
        if (cooking != null) {
            return cooking;
        }
        boolean considerIronStock = !standIn && this.stock != null;
        boolean considerCopperStock = considerIronStock;
        for (VillagerResidentView receiver : neighbours) {
            // What the smelter needs itself (a stand-in is its village's crafter too) is smelted up to the full count:
            // the ingots it already carries toward a bucket are not a finished order.
            final boolean own = receiver.actorId().equals(smelter.actorId());
            for (VillagerWish wish : this.residentWishes.apply(receiver.actorId()).value().orElse(List.of())) {
                if (wish.kind() != VillagerWishKind.NEED) {
                    continue;
                }
                if (considerIronStock && wish.accepted().contains(IRON_INGOT)) {
                    considerIronStock = false;
                }
                if (considerCopperStock && wish.accepted().contains(COPPER_INGOT)) {
                    considerCopperStock = false;
                }
                if (wish.purpose() == VillagerWishPurpose.FOOD
                    || !own && wish.accepted().stream().anyMatch(item -> carried.getOrDefault(item, 0) > 0)
                    || this.ordered(smelter.villageKey(), receiver.actorId(), wish)) {
                    continue;
                }
                final Optional<VillagerSmeltingRecipes.Recipe> recipe = wish.accepted().stream()
                    .map(VillagerSmeltingRecipes::recipe).flatMap(Optional::stream)
                    .filter(found -> !standIn || STAND_IN_OUTPUTS.contains(found.output())).findFirst();
                if (recipe.isPresent()) {
                    var party=VillagerCookingBatch.Recipient.of(receiver);
                    if (!own && this.handover!=null && party.isEmpty()) { continue; }
                    final var planned = recipe.orElseThrow();
                    final int amount = Math.min(MAXIMUM_AMOUNT, wish.missing());
                    if (unfundedNeighbourStone(smelter, receiver.actorId(), planned, amount, carried)) {
                        final var charcoal = this.availableCharcoal(smelter, carried, currentTick, Optional.empty());
                        if (charcoal.isPresent()) {
                            return charcoal.orElseThrow();
                        }
                    }
                    return this.startNeed(smelter, receiver, wish, planned, carried,
                        own ? Optional.empty() : party, currentTick);
                }
            }
        }
        final Order ironStock = considerIronStock ? this.stockOrder(smelter, carried, IRON_INGOT, RAW_IRON, currentTick) : null;
        return ironStock != null || !considerCopperStock
            ? ironStock : this.stockOrder(smelter, carried, COPPER_INGOT, RAW_COPPER, currentTick);
    }

    /** An order for someone else's stone can wait while its smelter has no input to start it. */
    private static boolean unfundedNeighbourStone(final VillagerResidentView smelter, final ActorId receiver,
                                                  final VillagerSmeltingRecipes.Recipe recipe, final int amount,
                                                  final Map<ItemKey, Integer> carried) {
        return !smelter.actorId().equals(receiver) && recipe.output().value().equals("minecraft:stone")
            && recipe.input().stream().noneMatch(item -> carried.getOrDefault(item, 0) >= amount);
    }

    /** Selects charcoal when its log is carried or in observed village stock and its fuel is already carried. */
    private Optional<Order> availableCharcoal(final VillagerResidentView smelter,
                                          final Map<ItemKey, Integer> carried, final long currentTick,
                                          final Optional<Order> displaced) {
        final var charcoal = new ItemKey("minecraft:charcoal");
        final var coal = new ItemKey("minecraft:coal");
        final var wish = this.residentWishes.apply(smelter.actorId()).value().orElse(List.of()).stream()
            .filter(need -> need.kind() == VillagerWishKind.NEED && need.purpose() == VillagerWishPurpose.BUILDING
                && need.missing() == 1 && need.accepted().contains(coal) && need.accepted().contains(charcoal))
            .filter(need -> !this.ordered(smelter.villageKey(), smelter.actorId(), need))
            .findFirst();
        if (wish.isEmpty()) {
            return Optional.empty();
        }
        final var recipe = VillagerSmeltingRecipes.recipe(charcoal).orElseThrow();
        final var input = recipe.input().stream().filter(log -> carried.getOrDefault(log, 0) > 0).findFirst();
        final var remainder = new HashMap<>(carried);
        input.ifPresent(log -> remainder.merge(log, -1, Integer::sum));
        if (VillagerSmeltingRecipes.fuel(1, remainder).isEmpty()
            || input.isEmpty() && !this.availableInput.test(smelter, recipe.input())) {
            return Optional.empty();
        }
        displaced.ifPresent(order -> this.drop(order, "waits for input while the smelter makes charcoal"));
        return Optional.of(this.startNeed(smelter, smelter, wish.orElseThrow(), recipe, carried, Optional.empty(), currentTick));
    }

    /** Records a newly selected need on the current server tick. */
    private Order startNeed(final VillagerResidentView smelter, final VillagerResidentView receiver,
                            final VillagerWish wish, final VillagerSmeltingRecipes.Recipe recipe,
                            final Map<ItemKey, Integer> carried,
                            final Optional<VillagerCookingBatch.Recipient> party, final long tick) {
        if (!SMELTER_ROLES.contains(smelter.professionId())) {
            this.standInsWithOrders.add(smelter.actorId());
        }
        final var order = new Order(smelter.actorId(), smelter.villageKey(), receiver.actorId(), recipe,
            Math.min(MAXIMUM_AMOUNT, wish.missing()), wish.accepted(), wish.purpose(), tick);
        order.recipient = party;
        order.baseline = carried.getOrDefault(recipe.output(), 0);
        this.orders.put(smelter.actorId(), order);
        this.logger.info("Smelter " + smelter.resident().identityName() + " takes an order: " + order.amount + " "
            + recipe.output().value() + " for " + receiver.resident().identityName() + " (" + wish.reason() + ").");
        return order;
    }

    /**
     * A cooking order, or null (Minds, 2026-11-13): meat is never taken from the starving to cook it, so a smelter
     * cooks only while nobody of its village is at the edge, only raw meat that lies in the village's chests or its
     * own pockets, only at a furnace already standing, and only with fuel in its pockets or the chests; no furnace
     * is ordered and nothing felled for it. It cooks the kind there is most of, at most {@link #COOK_AT_ONCE} at a
     * time, and puts what it cooked into the nearest chest, from where it goes out as any food. One such order runs
     * in a village at a time.
     */
    private Order cookOrder(final VillagerResidentView smelter, final Map<ItemKey, Integer> carried, final long currentTick) {
        if (this.cookable == null || !this.mayCook.test(smelter.villageKey())
            || this.cookingStations != null && this.cookingStations.unsettled().stream().anyMatch(row ->
                row.phase() == VillagerCookingJournal.Phase.ACTIVE && row.plan().village().equals(smelter.villageKey()))
            || this.orders.values().stream().anyMatch(order -> order.stock && order.villageKey.equals(smelter.villageKey()))) {
            return null;
        }
        final List<VillagerVillageFeatureCatalog.Feature> stations = this.catalog
            .features(smelter.villageKey(), VillagerVillageFeatureKind.WORKSTATION).stream()
            .filter(station -> station.worldId().equals(smelter.world().getUID()))
            .toList();
        final var first = this.furnaces.table(smelter.world(), stations, at -> !this.occupied(null,smelter.world().getUID(),at));
        if (first.isEmpty()) {
            return null;
        }
        VillagerSmeltingRecipes.Recipe best = null;
        int most = 0;
        for (ItemKey cooked : VillagerSmeltingRecipes.cookedFoods()) {
            final VillagerSmeltingRecipes.Recipe recipe = VillagerSmeltingRecipes.recipe(cooked).orElseThrow();
            final ItemKey raw = recipe.input().getFirst();
            final int there = this.cookable.applyAsInt(smelter, raw) + carried.getOrDefault(raw, 0);
            if (there > most) {
                most = there;
                best = recipe;
            }
        }
        if (best == null) {
            return null;
        }
        final var fuel = VillagerSmeltingRecipes.cookingFuel(Math.min(COOK_AT_ONCE,most),carried,
            item -> this.cookable.applyAsInt(smelter,item));
        if (fuel.isEmpty() || this.cookingRecovery != null && this.batchFurnace(smelter, stations, null, first.get()).isEmpty()) {
            return null;
        }
        final int amount = fuel.get().items();
        final Order order = new Order(smelter.actorId(), smelter.villageKey(), smelter.actorId(), best, amount, List.of(best.output()),
            VillagerWishPurpose.FOOD, currentTick);
        order.stock = true;
        order.baseline = carried.getOrDefault(best.output(), 0);
        this.orders.put(smelter.actorId(), order);
        this.logger.info("Smelter " + smelter.resident().identityName() + " takes a cooking order: " + amount + " " + best.output().value()
            + " from the raw meat of village " + smelter.villageKey() + ", for its chests; nobody of it is at the edge of starving.");
        return order;
    }

    /**
     * A stock order, or null: ingots for the village's chests from ore no order needs, while the chests hold
     * fewer than {@link #INGOT_STOCK}; with ingots in hand and nothing to smelt, an order that only stores them.
     */
    private Order stockOrder(
        final VillagerResidentView smelter,
        final Map<ItemKey, Integer> carried,
        final ItemKey output,
        final ItemKey input,
        final long currentTick
    ) {
        if (this.orders.values().stream().anyMatch(order -> order.stock && order.villageKey.equals(smelter.villageKey()))) {
            return null;
        }
        final int inHand = carried.getOrDefault(output, 0);
        final int lacking = INGOT_STOCK - this.stock.applyAsInt(smelter, output) - inHand;
        final int raw = this.stock.applyAsInt(smelter, input) + carried.getOrDefault(input, 0);
        final int amount = Math.max(0, Math.min(lacking, raw));
        if (amount == 0 && inHand == 0) {
            return null;
        }
        final Order order = new Order(smelter.actorId(), smelter.villageKey(), smelter.actorId(),
            VillagerSmeltingRecipes.recipe(output).orElseThrow(), amount, List.of(output), VillagerWishPurpose.BUILDING, currentTick);
        order.stock = true;
        order.baseline = inHand;
        this.orders.put(smelter.actorId(), order);
        this.logger.info("Smelter " + smelter.resident().identityName() + " takes a stock order for "
            + output.value() + " at " + smelter.villageKey() + " with " + inHand + " carried and " + amount + " to smelt.");
        return order;
    }

    /** Whether a resident smelts for its village: one of the {@link #SMELTER_ROLES}, or the stand-in crafter of a village without one. */
    static boolean smelts(final VillagerResidentView view, final VillagerResidentCapture capture) {
        return SMELTER_ROLES.contains(view.professionId()) || VillagerCraftingRules.standInCrafter(view, capture);
    }

    /**
     * Whether a smelter of a village has an order for a resident's need: an order taken and not yet ended, whatever it
     * waits on, or a journalled batch not yet settled. Read by {@link VillagerRepairs}, whose builder's need for stone
     * stands while this holds.
     *
     * @param villageKey village cluster key
     * @param receiver the resident the need is for
     * @param wish the need, as its owner reports it
     * @return true while an order for that resident, purpose and list of accepted items stands
     */
    boolean ordered(final String villageKey, final ActorId receiver, final VillagerWish wish) {
        if (this.cookingStations != null && this.cookingStations.unsettled().stream().map(VillagerCookingJournal.Order::plan)
                .anyMatch(batch -> !batch.shelves() && batch.village().equals(villageKey) && batch.purpose()==wish.purpose()
                    && wish.accepted().contains(batch.cooked()) && batch.recipient().map(VillagerCookingBatch.Recipient::actor)
                    .orElse(batch.actor()).equals(receiver))) { return true; }
        return this.orders.values().stream().anyMatch(order -> order.villageKey.equals(villageKey)
            && order.receiver.equals(receiver) && order.purpose == wish.purpose() && order.accepted.equals(wish.accepted()));
    }

    private void advance(
        final Order order,
        final VillagerResidentView smelter,
        final Map<ItemKey, Integer> carried,
        final boolean free,
        final long currentTick
    ) {
        final String who = "Smelter " + smelter.resident().identityName();
        final ItemKey output = order.recipe.output();
        final boolean newBatch = this.cookingRecovery != null && order.amount > 0 && !order.inputLoaded
            && (order.stock || order.receiver.equals(order.smelter) || this.handover != null && order.recipient.isPresent());
        if (newBatch && carried.getOrDefault(output,0) > order.baseline) {
            // Matching food acquired elsewhere never proves this order produced anything.
            order.baseline = carried.get(output);
        }
        if (order.stock && carried.getOrDefault(output, 0) >= order.baseline + order.amount) {
            // Ingots go to the chest every one; of cooked meat only what this order cooked, the rest being the smelter's own food.
            this.shelve(order, smelter, (output.equals(IRON_INGOT) || output.equals(COPPER_INGOT)) ? carried.getOrDefault(output, 0) : order.amount, who, free, currentTick);
            return;
        }
        if (carried.getOrDefault(output, 0) >= order.baseline + order.amount) {
            this.logger.info(who + " made " + order.amount + " " + output.value() + "; it goes to whoever needs it.");
            this.drop(order, "made");
            return;
        }
        final List<VillagerVillageFeatureCatalog.Feature> stations = this.catalog
            .features(smelter.villageKey(), VillagerVillageFeatureKind.WORKSTATION).stream()
            .filter(station -> station.worldId().equals(smelter.world().getUID()))
            .toList();
        final Optional<VillagerWorkstationBlocks.Cell> furnace;
        if (order.furnace != null) {
            if (!smelter.world().getUID().equals(order.furnaceWorld) || !this.furnaces.present(smelter.world(),order.furnace)) { return; }
            furnace = Optional.of(order.furnace);
        } else {
            final var first = this.furnaces.table(smelter.world(),stations,at -> !this.occupied(order,smelter.world().getUID(),at));
            if (first.isEmpty() && this.furnaces.table(smelter.world(),stations).isPresent()) {
                this.waits(order, who, "every furnace of its village is taken by another order");
                return;
            }
            if (first.isPresent() && newBatch) {
                furnace = this.batchFurnace(smelter, stations, order, first.get());
                if (furnace.isEmpty()) {
                    // What a retired order left in its furnace is taken out, a slot a step, before a new batch reserves it
                    // ("Retire with a record"). A furnace holding anything else is left as it is.
                    final ItemKey burning = Optional.ofNullable(this.furnaceSlots.read(smelter.world(), first.get().x(), first.get().y(),
                        first.get().z()).get(ContainerSlotRole.FUEL)).map(Map.Entry::getKey).orElse(null);
                    if (this.cookingStations == null || this.cookingStations.leftBy(smelter.world().getUID(), first.get()).isEmpty()
                        || !free || !this.clear(order, smelter, first.get(), burning, who, currentTick)) {
                        this.waits(order, who, "the furnace at " + first.get() + " still holds another batch");
                    }
                    return;
                }
                if (this.cookingStations != null && furnace.get().equals(first.get())) {
                    this.cookingStations.leftoversGone(smelter.world().getUID(), first.get(), this.clock.get().toEpochMilli());
                }
            } else {
                furnace = first;
            }
        }
        if (order.loadedTick != Long.MIN_VALUE) {
            if (free && furnace.isPresent() && currentTick >= order.loadedTick + order.amount * VillagerSmeltingRecipes.TICKS_PER_ITEM) {
                this.transfer(order, smelter, furnace.orElseThrow(), ContainerTransferDirection.WITHDRAW, output,
                    order.amount, ContainerSlotRole.OUTPUT, who + " takes " + output.value() + " from the furnace", currentTick);
            }
            return;
        }
        Optional<VillagerSmeltingRecipes.CookingFuel> cookingFuel = Optional.empty();
        if (order.cookingBeforeInput()) {
            cookingFuel = VillagerSmeltingRecipes.cookingFuel(order.amount,carried,item -> this.cookable.applyAsInt(smelter,item));
            if (cookingFuel.isEmpty()) {
                this.materials.remove(order.smelter);
                return;
            }
            order.amount = cookingFuel.get().items();
        }
        final Optional<ItemKey> input = order.recipe.input().stream()
            .filter(item -> carried.getOrDefault(item, 0) >= order.amount).findFirst();
        final Map<ItemKey, Integer> afterInput = new HashMap<>(carried);
        input.ifPresent(item -> afterInput.merge(item, -order.amount, Integer::sum));
        final Optional<VillagerSmeltingRecipes.Fuel> fuel = VillagerSmeltingRecipes.fuel(order.amount, afterInput);
        final List<VillagerWish> wished = new ArrayList<>();
        if (input.isEmpty() && !order.inputLoaded) {
            final int held = order.recipe.input().stream().mapToInt(item -> carried.getOrDefault(item, 0)).max().orElse(0);
            wished.add(this.need(order.recipe.input(), order.amount, held, "input", output));
        }
        if (fuel.isEmpty() && cookingFuel.isPresent()) {
            wished.add(this.cookingFuelWish(cookingFuel.get(),output));
        } else if (fuel.isEmpty()) {
            final ItemKey logs = ai.epic.villagers.role.VillagerRecipeBook.logs().getFirst();
            wished.add(this.need(VillagerSmeltingRecipes.fuels(), VillagerSmeltingRecipes.needed(logs, order.amount), 0, "fuel", output));
        }
        if (furnace.isEmpty() && carried.getOrDefault(FURNACE, 0) == 0) {
            wished.add(this.need(List.of(FURNACE), 1, 0, "a furnace", output));
        }
        if (!wished.equals(this.materials.get(order.smelter)) && !wished.isEmpty()) {
            this.logger.info(who + " needs " + wished.stream().map(VillagerWish::reason).toList() + ".");
        }
        if (!wished.isEmpty()) {
            this.materials.put(order.smelter, List.copyOf(wished));
            return;
        }
        this.materials.remove(order.smelter);
        if (!free) {
            this.waits(order, who, "it carries what the order takes, and another owner drives it or it rests");
            return;
        }
        if (furnace.isPresent() && newBatch) {
            var at = furnace.orElseThrow();
            if (!this.slotsFree(smelter, at)) {
                this.waits(order, who, "the furnace at " + at + " still holds another batch");
                return;
            }
            var chest = this.catalog.features(smelter.villageKey(),VillagerVillageFeatureKind.STORAGE).stream()
                .filter(found -> found.worldId().equals(smelter.world().getUID()) && !this.catalog.passedOver(found))
                .min(Comparator.comparingDouble(found -> found.target().distanceSquared(smelter.position())));
            var body = ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(smelter.snapshot());
            var position = smelter.snapshot().position();
            if (order.stock && chest.isEmpty() || body.isEmpty() || position.isEmpty()) {
                this.waits(order, who, order.stock && chest.isEmpty() ? "its village has no storage chest to put it in" : "its body is not read");
                return;
            }
            var destination = order.recipient.isPresent() ? VillagerCookingBatch.Destination.NEIGHBOUR
                : !order.stock ? VillagerCookingBatch.Destination.SELF : order.purpose == VillagerWishPurpose.FOOD
                ? VillagerCookingBatch.Destination.FOOD_STOCK : VillagerCookingBatch.Destination.MATERIAL_STOCK;
            final VillagerCookingBatch batch;
            try {
                batch = new VillagerCookingBatch(UUID.randomUUID(),order.smelter,smelter.resident().identityId(),body.get(),
                    order.villageKey,smelter.world().getUID(),position.get().worldKey(),
                    new ai.epic.core.api.world.BlockCoordinate(at.x(),at.y(),at.z()),
                    order.stock ? chest.map(store -> new ai.epic.core.api.world.BlockCoordinate(store.x(),store.y(),store.z())) : Optional.empty(),
                    input.orElseThrow(),output,order.amount,destination,order.purpose,order.recipient);
            } catch (IllegalArgumentException refused) {
                // Live 2026-11-29 on the test server: charcoal finished for the chests was an order the batch refused, and the
                // refusal left this tick every two seconds for twenty minutes, ending the host's pass for every village
                // each time. An order the batch refuses is dropped with its reason, like any other that cannot go on.
                this.drop(order, "dropped: its furnace order cannot be written (" + refused.getMessage() + ")");
                this.restUntil.put(order.smelter, currentTick + AFTER_FAILURE_TICKS);
                return;
            }
            if (!batch.matches(smelter)) { return; }
            try {
                this.cookingRecovery.admit(batch);
                this.orders.remove(order.smelter);
                this.logger.info(who + " reserves its original furnace at " + at + " for " + order.amount + " " + output.value()
                    + " in cooking order " + batch.id());
            } catch (java.io.IOException failure) {
                this.refuse(order,who + " cannot reserve its original cooking station: " + failure.getMessage(),currentTick);
            }
            return;
        }
        if (furnace.isPresent() && !order.inputLoaded
            && this.clear(order, smelter, furnace.orElseThrow(), fuel.orElseThrow().item(), who, currentTick)) {
            return;
        }
        if (furnace.isEmpty()) {
            this.place(order, smelter, stations, who, currentTick);
        } else if (!order.inputLoaded) {
            this.transfer(order, smelter, furnace.orElseThrow(), ContainerTransferDirection.DEPOSIT, input.orElseThrow(),
                order.amount, ContainerSlotRole.INPUT, who + " puts " + order.amount + " " + input.orElseThrow().value() + " in the furnace",
                currentTick);
        } else {
            final VillagerSmeltingRecipes.Fuel burn = fuel.orElseThrow();
            this.transfer(order, smelter, furnace.orElseThrow(), ContainerTransferDirection.DEPOSIT, burn.item(), burn.count(),
                ContainerSlotRole.FUEL, who + " fuels the furnace with " + burn.count() + " " + burn.item().value(), currentTick);
        }
    }

    /**
     * Empties the furnace of what another batch left in it before this order's input goes in: anything in its input
     * or output slot, and fuel of another kind than this order burns (live 2026-11-12 in Greenhollow: a charcoal order
     * failed five times with {@code container_full} after an earlier one was cut short). One slot a step, taken into
     * the smelter's own inventory. Nothing is taken while another smelter of the village has a batch in the furnace.
     *
     * @return whether a slot is being emptied or the furnace is another smelter's for now, so no input goes in yet
     */
    private boolean clear(
        final Order order,
        final VillagerResidentView smelter,
        final VillagerWorkstationBlocks.Cell furnace,
        final ItemKey burns,
        final String who,
        final long currentTick
    ) {
        final Map<ContainerSlotRole, Map.Entry<ItemKey, Integer>> slots =
            this.furnaceSlots.read(smelter.world(), furnace.x(), furnace.y(), furnace.z());
        for (ContainerSlotRole slot : List.of(ContainerSlotRole.INPUT, ContainerSlotRole.OUTPUT, ContainerSlotRole.FUEL)) {
            final Map.Entry<ItemKey, Integer> held = slots.get(slot);
            if (held == null || held.getValue() <= 0 || slot == ContainerSlotRole.FUEL && held.getKey().equals(burns)) {
                continue;
            }
            order.clearing = true;
            this.transfer(order, smelter, furnace, ContainerTransferDirection.WITHDRAW, held.getKey(), held.getValue(), slot,
                who + " takes " + held.getValue() + " " + held.getKey().value() + " left in the furnace's "
                    + slot.name().toLowerCase(java.util.Locale.ROOT) + " slot", currentTick);
            if (order.pending == null) {
                order.clearing = false;
            }
            return true;
        }
        return false;
    }

    /** Reads what a furnace's slots hold, replaceable in tests. */
    @FunctionalInterface
    public interface FurnaceSlots {
        /** @return each occupied slot's item and count; empty for an empty, unloaded or missing furnace */
        Map<ContainerSlotRole, Map.Entry<ItemKey, Integer>> read(org.bukkit.World world, int x, int y, int z);
    }

    /** @return the reader over Paper's furnace inventories in loaded chunks */
    public static FurnaceSlots paperFurnaceSlots() {
        return (world, x, y, z) -> {
            final Map<ContainerSlotRole, Map.Entry<ItemKey, Integer>> slots = new java.util.EnumMap<>(ContainerSlotRole.class);
            if (!world.isChunkLoaded(x >> 4, z >> 4) || !(world.getBlockAt(x, y, z).getState() instanceof org.bukkit.block.Furnace state)) {
                return slots;
            }
            final org.bukkit.inventory.FurnaceInventory held = state.getInventory();
            final org.bukkit.inventory.ItemStack[] stacks = {held.getSmelting(), held.getFuel(), held.getResult()};
            final ContainerSlotRole[] roles = {ContainerSlotRole.INPUT, ContainerSlotRole.FUEL, ContainerSlotRole.OUTPUT};
            for (int index = 0; index < roles.length; index++) {
                if (stacks[index] != null && !stacks[index].getType().isAir() && stacks[index].getAmount() > 0) {
                    slots.put(roles[index], Map.entry(new ItemKey(stacks[index].getType().getKey().toString()), stacks[index].getAmount()));
                }
            }
            return slots;
        };
    }

    /** @param furnaceSlots reads what a furnace's slots hold, so a batch left in one is taken out first */
    public void furnaceSlots(final FurnaceSlots furnaceSlots) {
        this.furnaceSlots = Objects.requireNonNull(furnaceSlots, "furnaceSlots");
    }

    /** Puts a stock order's ingots into the village's nearest storage chest; with none carried the order is done. */
    private void shelve(
        final Order order,
        final VillagerResidentView smelter,
        final int ingots,
        final String who,
        final boolean free,
        final long currentTick
    ) {
        if (ingots == 0) {
            this.drop(order, "made");
            return;
        }
        if (!free) {
            return;
        }
        final Optional<VillagerVillageFeatureCatalog.Feature> chest = this.catalog
            .features(smelter.villageKey(), VillagerVillageFeatureKind.STORAGE).stream()
            .filter(found -> found.worldId().equals(smelter.world().getUID()) && !this.catalog.passedOver(found))
            .min(Comparator.comparingDouble(found -> found.target().distanceSquared(smelter.position())));
        if (chest.isEmpty()) {
            this.refuse(order, who + " has no storage chest to put its " + ingots + " " + order.recipe.output().value() + " in", currentTick);
            return;
        }
        this.materials.remove(order.smelter);
        this.release.accept(order.smelter);
        final VillagerVillageFeatureCatalog.Feature found = chest.orElseThrow();
        final ApiResult<ContainerTransferRequestId> submitted = this.inventory.submitContainerTransfer(new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, order.smelter, VillagerWorldPositions.blockCenter(smelter.world(), found.x(), found.y(), found.z()),
            ContainerTransferDirection.DEPOSIT, order.recipe.output(), ingots,
            java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty()
        ));
        order.shelving = submitted.value().isPresent();
        this.started(order, submitted.value().map(ContainerTransferRequestId::value), submitted.code(),
            who + " goes to store " + ingots + " " + order.recipe.output().value() + " at " + found.x() + "," + found.y() + "," + found.z()
                + (IRON_INGOT.equals(order.recipe.output()) ? " for trade" : COPPER_INGOT.equals(order.recipe.output()) ? " for village gear" : " for whoever is hungry"), null, currentTick);
    }

    private VillagerWish cookingFuelWish(VillagerSmeltingRecipes.CookingFuel funding, ItemKey output) {
        return this.need(List.of(funding.fuel().item()),funding.fuel().count(),funding.carried(),"fuel",output);
    }

    /** The start of a smelter's wish for the input its order smelts ({@link #need}). */
    static final String INPUT_NEED = "a smelter needs input to smelt ";

    /** @return whether a wish is a smelter's for the input of its order */
    static boolean inputNeed(final VillagerWish wish) {
        return wish.reason().startsWith(INPUT_NEED);
    }

    private VillagerWish need(final List<ItemKey> accepted, final int wanted, final int held, final String what, final ItemKey output) {
        return new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, accepted, wanted, held,
            "a smelter needs " + what + " to smelt " + output.value());
    }

    private void place(
        final Order order,
        final VillagerResidentView smelter,
        final List<VillagerVillageFeatureCatalog.Feature> stations,
        final String who,
        final long currentTick
    ) {
        final boolean available = this.capabilities.availability(order.smelter, ActorCapability.BLOCK_PLACEMENT).value()
            .map(CapabilityAvailability::available).orElse(false);
        final Optional<VillagerWorkstationBlocks.Cell> cell = this.furnaces.placement(smelter.world(), stations, smelter.position());
        if (!available || cell.isEmpty()
            || !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, order.smelter, Optional.of(FURNACE)).succeeded()) {
            this.refuse(order, who + " cannot place a furnace: " + (!available ? "Core's block placement is off"
                : cell.isEmpty() ? "no free face beside a workstation" : "it cannot take the furnace in hand"), currentTick);
            return;
        }
        this.release.accept(order.smelter);
        final VillagerWorkstationBlocks.Cell open = cell.orElseThrow();
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), order.smelter, WorldActionKind.PLACE_BLOCK,
            VillagerWorldPositions.blockCenter(smelter.world(), open.x(), open.y(), open.z()), Optional.of(FURNACE), "minecraft:air",
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, smelter.resident().owner().ownerKey(),
                Set.of(WorldActionKind.PLACE_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            MutationConstraints.strictSingleBlock(), true,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
        ));
        this.started(order, submitted.value().map(WorldActionRequestId::value), submitted.code(),
            who + " places a furnace at " + open.x() + "," + open.y() + "," + open.z(), null, currentTick);
    }

    private void transfer(
        final Order order,
        final VillagerResidentView smelter,
        final VillagerWorkstationBlocks.Cell furnace,
        final ContainerTransferDirection direction,
        final ItemKey item,
        final int amount,
        final ContainerSlotRole slot,
        final String what,
        final long currentTick
    ) {
        this.release.accept(order.smelter);
        final ApiResult<ContainerTransferRequestId> submitted = this.inventory.submitContainerTransfer(new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, order.smelter,
            VillagerWorldPositions.blockCenter(smelter.world(), furnace.x(), furnace.y(), furnace.z()),
            direction, item, amount, Optional.empty(), Optional.of(slot), java.util.Optional.empty()
        ));
        if (submitted.value().isPresent() && direction == ContainerTransferDirection.DEPOSIT && slot == ContainerSlotRole.INPUT) {
            order.furnaceWorld = smelter.world().getUID();
            order.furnace = furnace;
        }
        // The output and the furnace's place are named, so a failed step can be traced to its transfer.
        this.started(order, submitted.value().map(ContainerTransferRequestId::value), submitted.code(),
            what + " at " + furnace.x() + "," + furnace.y() + "," + furnace.z() + " for " + order.recipe.output().value(), slot, currentTick);
    }

    private void started(
        final Order order,
        final Optional<UUID> request,
        final String code,
        final String what,
        final ContainerSlotRole slot,
        final long currentTick
    ) {
        if (request.isEmpty()) {
            this.refuse(order, what + " refused: " + code, currentTick);
            return;
        }
        this.outcomes.watch(request.orElseThrow());
        order.pending = request.orElseThrow();
        order.pendingSlot = slot;
        order.pendingWhat = what;
        order.stepTick = currentTick;
        this.logger.info(what + ".");
    }

    private void endStep(final Order order, final long currentTick) {
        final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(order.pending);
        if (outcome.isEmpty() && currentTick < order.stepTick + STEP_TIMEOUT_TICKS) {
            return;
        }
        if (outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false) && order.cookingBeforeInput()
            && !order.clearing && order.pendingSlot == ContainerSlotRole.INPUT) {
            final var original = new ContainerTransferRequestId(order.pending);
            final var moved = this.inventory.containerTransferStatus(original).value()
                .filter(status -> status.requestId().equals(original) && status.actorId().equals(order.smelter)
                    && status.state() == ai.epic.core.api.inventory.ContainerTransferState.COMPLETED
                    && status.movedAmount() > 0 && status.movedAmount() <= order.amount);
            if (moved.isEmpty()) {
                if (currentTick >= order.stepTick + STEP_TIMEOUT_TICKS) {
                    this.drop(order, "the original cooked-food input amount could not be confirmed");
                }
                return;
            }
            order.amount = moved.orElseThrow().movedAmount();
        }
        this.outcomes.forget(order.pending);
        order.pending = null;
        final ContainerSlotRole slot = order.pendingSlot;
        order.pendingSlot = null;
        final boolean clearing = order.clearing;
        order.clearing = false;
        if (order.shelving && !outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
            order.shelving = false;
        }
        if (!outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
            // Core's pause for server pressure is no failed step: a short rest, and the growing wait does not grow.
            final long wait = VillagerMutations.paused(outcome.map(VillagerWorkOutcomes.Outcome::code).orElse(""))
                ? VillagerMutations.PROVENANCE_RETRY_TICKS : this.stepFailures.failed(order.smelter);
            this.restUntil.put(order.smelter, currentTick + wait);
            this.logger.info("Smelter step for " + order.recipe.output().value() + " ended without success ("
                + order.pendingWhat + "): " + outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out") + "; the smelter rests "
                + wait / 20L + " s.");
            return;
        }
        order.progressTick = currentTick;
        this.stepFailures.succeeded(order.smelter);
        if (order.shelving) {
            // The stock is in the chest; what is still carried, if the chest took only part, is stored by a next order.
            this.drop(order, "made");
            return;
        }
        if (clearing) {
            // The furnace is emptied of what was left in it; the batch itself has not begun.
            return;
        }
        if (slot == ContainerSlotRole.INPUT) {
            order.inputLoaded = true;
        } else if (slot == ContainerSlotRole.FUEL) {
            order.loadedTick = currentTick;
        } else if (slot == ContainerSlotRole.OUTPUT) {
            // Some may still be cooking; the next withdrawal waits another item's time.
            order.loadedTick = currentTick - (order.amount - 1) * VillagerSmeltingRecipes.TICKS_PER_ITEM;
        }
    }

    /**
     * Lets a smelter whose order was cut short go once Core's transfer for it has ended or its step
     * timeout has passed; a completed transfer counts as a completed step for the failure backoff.
     */
    private void drain(final long currentTick) {
        this.draining.entrySet().removeIf(entry -> {
            final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(entry.getValue().requestId());
            if (outcome.isEmpty() && currentTick < entry.getValue().untilTick()) {
                return false;
            }
            this.outcomes.forget(entry.getValue().requestId());
            if (outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
                this.stepFailures.succeeded(entry.getKey());
            }
            return true;
        });
    }

    private void refuse(final Order order, final String why, final long currentTick) {
        this.restUntil.put(order.smelter, currentTick + AFTER_FAILURE_TICKS);
        this.logger.info(why + ".");
    }

    private boolean stillWished(final Order order) {
        return this.residentWishes.apply(order.receiver).value().orElse(List.of()).stream()
            .anyMatch(wish -> wish.purpose() == order.purpose && wish.accepted().contains(order.recipe.output()));
    }

    /**
     * Says once, until it changes, what keeps an order from its next step though the smelter carries what it takes
     * (live 2026-11-29 on the test server: Stonefield's charcoal orders stood twenty minutes and no line said why).
     */
    private void waits(final Order order, final String who, final String why) {
        if (!why.equals(this.waitSaid.put(order.smelter, why))) {
            this.logger.info(who + "'s order for " + order.recipe.output().value() + " waits: " + why + ".");
        }
    }

    private void drop(final Order order, final String why) {
        this.waitSaid.remove(order.smelter);
        this.orders.remove(order.smelter);
        if (order.pending != null) {
            this.outcomes.forget(order.pending);
        }
        this.materials.remove(order.smelter);
        if (!"made".equals(why)) {
            this.logger.info("Smelting order for " + order.recipe.output().value() + " in village " + order.villageKey + " " + why + ".");
        }
    }

    private Map<ItemKey, Integer> carried(final ActorId actorId) {
        return this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of());
    }

    /** One smelter's order and where its batch stands. */
    private static final class Order {
        private final ActorId smelter;
        private final String villageKey;
        private final ActorId receiver;
        private Optional<VillagerCookingBatch.Recipient> recipient = Optional.empty();
        private final VillagerSmeltingRecipes.Recipe recipe;
        private int amount;
        private final List<ItemKey> accepted;
        private final VillagerWishPurpose purpose;
        private int baseline;
        /** Made for the village's chests, not for a wish. */
        private boolean stock;
        /** Its pending step is the deposit of the stock into a chest. */
        private boolean shelving;
        private UUID furnaceWorld;
        private VillagerWorkstationBlocks.Cell furnace;
        private boolean inputLoaded;
        private boolean stopCooking;
        private java.util.function.LongConsumer cancelIngredientFetch;

        private boolean cookingBeforeInput() {
            return this.stock && this.purpose == VillagerWishPurpose.FOOD && !this.inputLoaded;
        }
        private long loadedTick = Long.MIN_VALUE;
        private long progressTick;
        private long seenTick;
        private long stepTick;
        private UUID pending;
        private ContainerSlotRole pendingSlot;
        /** What the pending step does, for the line of a step that fails. */
        private String pendingWhat = "";
        /** Its pending step takes out what another batch left in the furnace; it loads nothing. */
        private boolean clearing;

        private Order(
            final ActorId smelter,
            final String villageKey,
            final ActorId receiver,
            final VillagerSmeltingRecipes.Recipe recipe,
            final int amount,
            final List<ItemKey> accepted,
            final VillagerWishPurpose purpose,
            final long currentTick
        ) {
            this.smelter = smelter;
            this.villageKey = villageKey;
            this.receiver = receiver;
            this.recipe = recipe;
            this.amount = amount;
            this.accepted = List.copyOf(accepted);
            this.purpose = purpose;
            this.progressTick = currentTick;
            this.seenTick = currentTick;
        }
    }

    /** A transfer Core still runs for a smelter whose order was cut short, until its end or {@code untilTick}. */
    private record Drain(UUID requestId, long untilTick, UUID world, VillagerWorkstationBlocks.Cell furnace) {
    }
}
