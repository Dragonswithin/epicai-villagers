package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.inventory.CraftRequest;
import ai.epic.core.api.inventory.CraftRequestId;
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
import ai.epic.core.api.world.WorldActionState;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.role.VillagerCraftingRecipes;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.role.VillagerRecipeBook;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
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
 * Has each village's crafters make the tools, weapons, torches, building materials and bread its
 * residents need (a crafter role makes them, at a crafting table kept by the
 * workstation; wooden tools first, stone ones once the village has stone).
 *
 * <p>A crafter is a resident of one of the {@link VillagerCraftingRules#CRAFTER_ROLES}, or in a village with no
 * carpenter, blacksmith or stone mason one other civilian ({@link VillagerCraftingRules#standInCrafter}), which makes
 * only {@link VillagerCraftingRules#basic} items, each with at most one order; and while every crafter of a village is
 * at the edge of starving ({@link #edge}), one other resident takes a hoe order and nothing else
 * ({@link VillagerCraftingRules#edgeHoeStandIn}). A resident that crafts for its village no more lets its order go.
 * Ordinary looks are staggered by home across the four ten-tick host passes. Start and wake keep the original
 * full look before storehouse wants. Pending Core steps are observed every complete pass; gear and order clocks
 * keep their original global edge. {@link VillagerCraftCohorts} retains home appointments only.
 * Every {@link #CHECK_PERIOD_TICKS} a crafter without an order that is awake and free takes the
 * first resident's {@code NEED} it can make ({@link VillagerCraftingRecipes#target}) that no other
 * crafter of the village has an order for. Which wish that is, and whether an order in hand gives way, is
 * {@link VillagerOrderChoice}'s to choose; this owner keeps the orders, their steps, clocks and shelf, and acts on the
 * choice. What follows describes the choice as the two make it together. A {@link VillagerCraftingRules#BAKER_ROLE}, or in a village without one its
 * crop farmer ({@link VillagerCraftingRules#bakingFarmer}) or, while that farmer is held at the edge of starving, the
 * resident standing in for it ({@link #standInBakers}), takes only food needs (bread from wheat), the other crafters
 * only the rest: a tool, weapon or light (a miner's torches) that
 * neither the crafter, the receiver nor another of the village's crafters (which hands what it made
 * over) carries now (read from Core, since a wishlist lags a hand-over by up to {@code
 * VillagerWishlists.REFRESH_TICKS}); a building material (a builder's planks, stairs or door) the
 * crafter does not carry; and food the baker cannot already spare ({@code
 * VillagerNeedsPolicy.spareFood}). The order of needs (Minds, 2026-11-13: food before iron): a hoe first
 * ({@link VillagerCraftingRules#hoe}), since food waits on it; then a pickaxe ({@link VillagerCraftingRules#pickaxe}),
 * since every stone waits on one; then a {@link #FURNACE}, since what it smelts may be what other orders wait on;
 * then every other need; then wants. Bread is a baker's alone and a baker takes nothing else, so no order stands
 * before it. The village's last civilian standing in as a baker can still supply a sheltering guard's first sword.
 * {@link VillagerOrderChoice#busyBakerNeed} uses the current order choice and available spare food to tell
 * which resident the busy baker could serve when free. The host supplies observed role needs for this
 * check, including the guard's weapon; ordinary order selection still considers current work materials.
 * A baker kept by other work when a food need waits on it is named to field work,
 * forest work, the farm plot, leisure and the stroll ({@link #bakersOwed}, {@link VillagerBakersOwed}), which then leave it free
 * for its look; one found free whose own spare food covers a neighbour's need is held free a while for the hand-over
 * ({@code VillagerBakersOwed.hold}). Among these a crafter takes the first whose materials are in its village now (carried by a
 * neighbour or in its chests, {@link #villageCounts}), and only with none such the first of all; and a crafter
 * whose order waits on materials drops it for one that comes before it, or, when its own materials are nowhere
 * in the village, for any order whose materials are, always one it would itself take now ({@link VillagerOrderChoice#displacedBy}), so an
 * order it cannot make leaves its order alone. An order dropped so while its materials were nowhere in the village
 * is set aside as a stale one is, {@link VillagerOrderChoice#NEED_SHELVED_TICKS} for a need and {@link VillagerOrderChoice#SHELVED_TICKS} for a want.
 * The choice may reconsider a displaced required pickaxe when it observes the missing stock.
 * Startup restores an essential pickaxe recipient when the saved craft and maker inventory still match.
 * While a chest of the village is not read, every material counts as in the village. Once no need is left, a crafter takes a {@code WANT}: a stone
 * tool or sword to replace a wooden one in a village with stone, a pit digger's first shovel (a stand-in
 * makes a basic one too), or, for a crafter of a crafting role, a saddle for a horse the village tamed
 * ({@link VillagerHorseSaddling}), a guard's shield, bow or crossbow, arrows or armour ({@link VillagerCraftingRules#GUARD_GEAR};
 * guards arm themselves from what their village makes before a raid), or, for any crafter and a
 * stand-in too, the planks its neighbours shut their doors with (residents shut their
 * doors with planks made from the foresters' logs; one order makes the planks every resident of the
 * village still misses, of a wood the crafter, a neighbour or the village's chests hold a log of,
 * {@link #villageStock}, and none in a village without a log); a want whose order made no
 * progress, its string, feathers or iron not to be had, waits {@link VillagerOrderChoice#SHELVED_TICKS} so the next is
 * tried, and a need {@link VillagerOrderChoice#NEED_SHELVED_TICKS} (nor is an order dropped for a pickaxe or furnace
 * set aside so), while the crafter keeps asking for the string, feathers and flint only a mob or gravel
 * gives ({@link VillagerGearMaterials}). The crafter then works it step by step from what it carries
 * ({@link VillagerCraftingRecipes#plan}): materials it lacks become its own {@code NEED} wishes
 * ({@link #wishes}, merged into its wishlist), which the storehouse and its neighbours fill. String it lacks it makes
 * from wool when its pockets and its village's chests hold the wool for all of it, the wool a bed order under way
 * still asks for left to the bed ({@link #woolForBeds}), and it gathers string as before when they do not (the maintainer,
 * 2026-11-30: "Sheep's wool can be crafted into string"). Forestry reads the same
 * outstanding log quantities and alternatives through {@link #waitingLogDemand}, using a wait clock
 * advanced by crafting observations. Logs
 * become planks and planks sticks in its own grid ({@code inventory().submitCraft}, API 2.46); a
 * village without a table beside a workstation ({@link VillagerWorkstationBlocks}) gets one,
 * crafted and placed by the crafter through Core ({@code worldActions().submit}, {@code
 * PLACE_BLOCK} with approach and the table taken in hand first, when Core's placement is
 * available); and the item is crafted at the table, Core walking the crafter to it. Once the
 * crafter carries as many more as the wish missed (at most {@link #MAXIMUM_AMOUNT}; one loaf for a
 * baker) than it carried when it took the order, the order is done and the hand-over to whoever
 * needs it is {@link VillagerGifts}'s, since a crafter's role keeps none of it (a baker keeps only
 * its own food); a tool, weapon or light still in the crafter's pockets {@link VillagerIdleGoodsStoring#HAND_OVER_WAIT_TICKS} after it was
 * made, its receiver out of a hand-over's reach or never free, is put into the nearest storage chest, where the
 * storehouse serves it, a weapon or armour only to the resident it was made for while that resident wishes for it
 * ({@link VillagerMadeGearShelf}; "Night guards first"), and none is ordered while a chest holds one ({@link #villageCounts}); so is, once and after the same wait, any
 * tool, weapon or light a crafter carries and has no use for while it has no order, or only one that waits on materials
 * its village holds nowhere, which then gives way to the chest trip ({@link VillagerCraftingRules#idleGear}).
 * Only a carried idle item needs that additional check of current order materials before its storage wait.
 * A communal hay placement owns its village's restock slot until the Core request ends. A baker
 * with a carried bale may fill that slot without access to a crafting table. After packing,
 * a baker waits for ordinary work availability before requesting placement.
 * Preemption and the local deadline request cancellation but retain that slot while Core
 * still owns a committing or unresolved placement.
 * An order whose receiver no longer wishes for it or, for a tool, weapon or light,
 * already carries one, whose crafter has been missing from the capture for {@link #UNSEEN_TICKS} (a
 * body Core briefly reports unbound drops out of a capture; live 2026-10-27, such drops cancelled
 * half the orders), or that makes no progress for {@link #ORDER_STALE_TICKS} (a withdrawal under way for one of its
 * materials counts as progress, {@link #fetching}; time the villages rest or are parked does not count, {@link #idled}),
 * is dropped, with its
 * reason logged, and a dropped order or a refused step leaves the crafter alone for
 * {@link #AFTER_FAILURE_TICKS}. A failed step does too, twice as long after each further failure in a
 * row, at most {@link #FAILURE_LIMIT_TICKS}, until one of its steps completes (live 2026-11-06: an
 * unreachable table was walked to 93 times a day). Each step and its end is logged. A step that walks or crafts starts
 * only while the crafter is free (awake, its village not alarmed, driven by no other owner); a
 * finished item or missing materials are noticed even while it shelters or works elsewhere. The
 * crafter is driven only while a step runs in Core.</p>
 *
 * <p>The host may {@link #preempt} a crafter's order when another owner, such as a conversation
 * hold, takes the crafter. An order with no step under way in Core stands: it waits for its materials or its next
 * step, the busy gate starts none while the hold lasts, and the same crafter goes on with what it gathered or made
 * (live 2026-11-29 on the test server: a passing chat, a trade or a hand-over ended 34 such orders, and 15 fence orders made
 * no fence). An order whose step is under way ends at once, with no rest or failure counted, so its
 * receiver's wish and the crafter's material wishes are free for another crafter; taken again by the same crafter, the
 * same order keeps its progress clock, so one nobody can fill is still set aside in its time. A table
 * placement under way is cancelled through Core ({@code worldActions().cancel}, API 2.102), and so
 * is a craft still walking the crafter to the table ({@code inventory().cancelCraft}, API 2.104). A
 * craft Core no longer stops (already ended, or answering otherwise) keeps the crafter counted as
 * driven ({@link #activeActorIds}), taking no new order, until that craft's end event or
 * {@link #STEP_TIMEOUT_TICKS} after it was submitted.</p>
 *
 * <p>A village's baker bakes its spare wheat into bread for the chests while nobody's need waits, and stores what it
 * carries beyond its own keep ({@link VillagerSurplusBread}, {@link #surplusBread}; Minds, as director, 2026-11-15).</p>
 *
 * <p>A village with a crafter of a crafting role also keeps one spare bucket in its chests
 * ({@link VillagerSpareBucket}, which says who keeps it and when): the keeper's own need for it is among its
 * {@link #wishes} and is taken as an order like a neighbour's, and the bucket it then carries is put into the
 * village's nearest storage chest through Core ({@code inventory().submitContainerTransfer}, {@code DEPOSIT}; Core
 * walks it there), a step followed, timed out and cut short like a craft. A missing standpoint cools
 * the exact storage feature and returns the unadmitted item to its ordinary storage offer. Server-thread only.</p>
 *
 * <p>A player's order to a crafter (API 3.5) is not one of these orders: {@link VillagerCraftErrands} carries it out
 * under a request, and this owner only answers whether the crafter's village comes first ({@link #villageFirst}).</p>
 *
 * <p>Size: this file is past the 800-line review point, and the decision is to retain the order lifecycle here (the
 * orders and their materials, taking, advancing and dropping them, Core's craft and table steps, preempt and the
 * per-crafter check loop). It is the one owner of an order's existence; splitting it would put one order in two owners
 * (Minds, as director, 2026-11-15). Independently changing policy and state have moved out: {@link VillagerLogWaits},
 * {@link VillagerOrdersLook}, {@link VillagerCrafterNeeds}, {@link VillagerCutShortOrders},
 * {@link VillagerIdleGoodsStoring}, the shelving in {@link VillagerOrderChoice} and the role rules in
 * {@link VillagerCraftingRules}.</p>
 */
public final class VillagerCrafting {
    static final long CHECK_PERIOD_TICKS = VillagerWorkRounds.PERIOD_TICKS;
    /**
     * How long a step may run in Core before Villagers stops waiting for its end: long enough for a
     * walk across a hill village to a workstation (live 2026-10-27, 60 seconds cut off a crafter 75
     * blocks into a 95-block climb), as the quarry's and repairs' steps allow.
     */
    static final long STEP_TIMEOUT_TICKS = 6_000L;
    static final long ORDER_STALE_TICKS = 12_000L;
    /** How long an order's crafter may be missing from the capture before the order is dropped. */
    static final long UNSEEN_TICKS = 1_200L;
    static final long AFTER_FAILURE_TICKS = 600L;
    /**
     * Longest wait after a crafter's steps failed many times in a row, an hour; the wait starts at
     * {@link #AFTER_FAILURE_TICKS} and doubles with each further failure ({@link VillagerRetryBackoff}).
     */
    static final long FAILURE_LIMIT_TICKS = 72_000L;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_crafting_table";
    /** The most of one item an order makes. */
    static final int MAXIMUM_AMOUNT = 64;
    /** The smelters' furnace, made before anything else since other needs wait on what it smelts. */
    static final ItemKey FURNACE = new ItemKey("minecraft:furnace");

    private final InventoryService inventory;
    private final VillagerCraftDispatch crafts;
    private final WorldActionService worldActions;
    private final CapabilityService capabilities;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerWorkstationBlocks tables;
    private final Function<ActorId, ApiResult<List<VillagerWish>>> residentWishes;
    private Function<ActorId, ApiResult<List<VillagerWish>>> busyBakerWishes;
    private java.util.function.Predicate<ActorId> cakeMealsCovered;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private java.util.function.ObjIntConsumer<String> loaves = (village, amount) -> { };

    /** @param loaves told of each village's bread as it is baked, village key and amount, for {@link VillagerFieldDays} */
    public void onBread(final java.util.function.ObjIntConsumer<String> loaves) {
        this.loaves = java.util.Objects.requireNonNull(loaves, "loaves");
    }
    private final Map<ActorId, Order> orders = new HashMap<>();
    /** Whether the crafters' look has taken their orders since a start, rest or park. */
    private final VillagerOrdersLook look = new VillagerOrdersLook();
    /** Which owner drives a resident now, for the line of a crafter kept from its order. */
    private Function<ActorId, Optional<String>> drivenBy = actorId -> Optional.empty();
    /** What a crafter is on its way to a chest for now, which counts as progress of an order that needs it. */
    private Function<ActorId, Optional<ItemKey>> fetching = actorId -> Optional.empty();
    /** Whether a resident is at the edge of starving, for the stand-in for a village's hoe. */
    private java.util.function.Predicate<ActorId> atTheEdge = actorId -> false;
    /** Villages whose stand-in for the hoe was said, so the line is said once a run. */
    private final Set<String> hoeStandInSaid = new java.util.HashSet<>();
    /** Each crafter's order another owner cut short, and a craft Core still runs for it. */
    private final VillagerCutShortOrders cutShort;
    /** The wheat, hay and string needs said to wait for want of their input, by village, receiver and item, each said once until an order for it is taken. */
    private final Set<String> unfundedSaid = new java.util.HashSet<>();
    /** Each village's need order waiting on a log nobody brings. */
    private final VillagerLogWaits logWaits = new VillagerLogWaits();
    private final VillagerLogWaits penLogWaits = new VillagerLogWaits();
    private Function<ActorId, List<VillagerWish>> penMaterialWishes;
    private final Map<ActorId, List<VillagerWish>> materials = new HashMap<>();
    private final Map<ActorId, Long> restUntil = new HashMap<>();
    private final VillagerRetryBackoff<ActorId> stepFailures = new VillagerRetryBackoff<>(AFTER_FAILURE_TICKS, FAILURE_LIMIT_TICKS);
    private java.util.function.BiPredicate<VillagerResidentView, ItemKey> villageHolds = (crafter, item) -> false;
    /** Residents baking in place of a farmer held at the edge of starving. */
    private Set<ActorId> standInBakers = Set.of();
    /** When each baker may next say why it takes no bread order. */
    private final Map<ActorId, Long> breadSaid = new HashMap<>();
    private java.util.function.Function<String, Set<ItemKey>> repairShort = village -> Set.of();
    private java.util.function.ToIntBiFunction<VillagerResidentView, ItemKey> repairHeld = (view, item) -> 0;
    /** How often a baker says why it takes no bread order, in ticks. */
    static final long BREAD_SAID_TICKS = 3_600L;
    /** The bakers a resident's food need waits on while other work drives them. */
    private final VillagerBakersOwed bakersOwed;
    /** How many of an item the chests of a crafter's village hold. */
    private Function<List<VillagerVillageFeatureCatalog.StorageBlock>, Map<ItemKey, Integer>> chestContents;
    private java.util.function.Predicate<List<VillagerVillageFeatureCatalog.StorageBlock>> orderSitesReadable;
    private java.util.function.ToIntBiFunction<VillagerResidentView, ItemKey> villageCount = (crafter, item) -> 0;
    /** When a made or idle item a crafter carries for nobody goes into a chest. */
    private final VillagerIdleGoodsStoring idleGoods = new VillagerIdleGoodsStoring();
    private VillagerVisitorCrafts visitorProduction;
    void visitorProduction(VillagerVisitorCrafts production){this.visitorProduction=java.util.Objects.requireNonNull(production);}
    /** What each village's residents carry together, read once a check; cleared at every check. */
    /** Chooses each crafter's order: the wish it makes next, and whether an order in hand gives way. */
    private final VillagerOrderChoice choice;

    /** Identifies a pickaxe made for a specific resident by the production order. */
    boolean madeFor(final ActorId maker, final ActorId receiver, final ItemKey item) {
        return this.idleGoods.madeFor(maker, receiver, item);
    }

    /** @param kept the items a crafter holds for its own work under way, which it does not store as idle ({@link VillagerIdleGoodsStoring#kept}) */
    void keptFromIdleStoring(final Function<ActorId, Set<ItemKey>> kept) {
        this.idleGoods.kept(kept);
    }

    /** Whether a maker carries this workpiece for a resident other than the one named: a guard's gear goes to that guard alone. */
    boolean madeForAnother(final ActorId maker, final ActorId receiver, final ItemKey item) {
        return this.idleGoods.madeReceiver(maker, item).filter(named -> !named.equals(receiver)).isPresent();
    }

    /**
     * The weapons and armour a maker carries for the resident it made them for: that resident's, and no goods for the
     * maker to sell meanwhile (live 2026-11-29 on the test server: a deal for a helmet was tried 23 seconds after it was made).
     */
    Set<ItemKey> madeGear(final ActorId maker) {
        return this.idleGoods.madeGear(maker);
    }

    /** The weapons and armour made for a named resident that lie in a chest, kept for it while its wish stands. */
    private final VillagerMadeGearShelf madeShelf = new VillagerMadeGearShelf();

    /** @return the made gear the chests keep for named residents, which the storehouse serves to them alone */
    VillagerMadeGearShelf madeGearShelf() {
        return this.madeShelf;
    }

    /** Connects the local gift and trade checks used to decide whether a pickaxe order is needed. */
    void pickaxeSupply(final VillagerOrderChoice.PickaxeSupply source) {
        this.choice.pickaxeSupply(source);
    }
    private final VillagerGearMaterials gear = new VillagerGearMaterials();
    private final VillagerSpareBucket spare = new VillagerSpareBucket();
    /** Which orders are food work and which first needs. */
    private final VillagerCrafterNeeds needs;
    private static final ItemKey HAY = new ItemKey("minecraft:hay_block");
    private java.util.function.Predicate<VillagerResidentView> hayFeedNeeded = view -> false;
    private Function<VillagerResidentView,Optional<WorldPosition>> haySite = view -> Optional.empty();
    /** When a baker bakes its village's spare wheat for the chests. */
    private final VillagerSurplusBread surplus = new VillagerSurplusBread();
    /** Each keeper's need for its village's spare bucket, as of the last check. */
    private final Map<ActorId, VillagerWish> spareWishes = new HashMap<>();
    private final VillagerCraftCohorts cohorts = new VillagerCraftCohorts();
    /** Character, physical binding and village that published a spare wish or baker hold. Never authorizes an action. */
    private record Publication(String home, UUID character, ai.epic.core.api.actor.ActorProviderKey body) {
        boolean matches(VillagerResidentView current) {
            return current != null && home.equals(current.villageKey()) && character.equals(current.resident().identityId())
                && body.equals(current.snapshot().providerKey()) && current.position() != null;
        }
    }
    private final Map<ActorId, Publication> publications = new HashMap<>();
    final VillagerWorkRounds workRound = new VillagerWorkRounds(VillagerWorkRounds.Duty.CRAFTING);

    /**
     * Creates the owner.
     *
     * @param inventory Core inventory, for what the crafter carries and its crafts
     * @param worldActions Core world actions, to place a crafting table
     * @param capabilities Core capabilities, whether placement is available
     * @param outcomes craft and placement ends learned from Core events
     * @param catalog the villages' features, their workstations among them
     * @param tables finds a village's crafting table and a cell for a new one
     * @param residentWishes each resident's wishlist
     * @param release ends the crafter's patrol or feature visit before a step that walks it
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    public VillagerCrafting(
        final InventoryService inventory,
        final VillagerCraftDispatch crafts,
        final WorldActionService worldActions,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog,
        final VillagerWorkstationBlocks tables,
        final Function<ActorId, ApiResult<List<VillagerWish>>> residentWishes,
        final Consumer<ActorId> release,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this(inventory, crafts, worldActions, capabilities, outcomes, catalog, tables, residentWishes, release, clock, logger,
            crafter -> false);
    }

    /**
     * Creates the owner with the village stone that lets crafters swap wooden tools for stone ones.
     *
     * @param inventory Core inventory, for what crafters carry and their crafts
     * @param worldActions Core world actions, for placing a crafting table
     * @param capabilities Core capabilities, for whether placement is available
     * @param outcomes request ends learned from Core events
     * @param catalog the villages' features, their workstations among them
     * @param tables finds a crafting table beside a workstation and a cell for a new one
     * @param residentWishes each resident's wishlist
     * @param release ends a crafter's patrol or feature visit before a step walks it
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     * @param villageHasStone whether a crafter's village chests hold the cobblestone for a stone tool
     */
    public VillagerCrafting(
        final InventoryService inventory,
        final VillagerCraftDispatch crafts,
        final WorldActionService worldActions,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog,
        final VillagerWorkstationBlocks tables,
        final Function<ActorId, ApiResult<List<VillagerWish>>> residentWishes,
        final Consumer<ActorId> release,
        final Supplier<Instant> clock,
        final Logger logger,
        final java.util.function.Predicate<VillagerResidentView> villageHasStone
    ) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.crafts=Objects.requireNonNull(crafts,"crafts");
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.cutShort = new VillagerCutShortOrders(outcomes,crafts);
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.tables = Objects.requireNonNull(tables, "tables");
        this.residentWishes = Objects.requireNonNull(residentWishes, "residentWishes");
        this.busyBakerWishes = this.residentWishes;
        this.cakeMealsCovered = VillagerFarmCakes.observedMeals(this.residentWishes);
        this.release = Objects.requireNonNull(release, "release");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.bakersOwed = new VillagerBakersOwed(logger);
        this.needs = new VillagerCrafterNeeds(logger);
        this.choice = new VillagerOrderChoice(inventory, catalog, tables, residentWishes, villageHasStone, new VillagerOrderChoice.Book() {
            @Override
            public boolean ordered(final String villageKey, final ActorId receiver, final VillagerWish wish) {
                return VillagerCrafting.this.ordered(villageKey, receiver, wish);
            }

            @Override
            public boolean bakesAsFarmer(final VillagerResidentView crafter, final VillagerResidentCapture capture) {
                return VillagerCraftingRules.bakesAsFarmer(crafter, capture, VillagerCrafting.this.standInBakers);
            }

            @Override
            public boolean chestsRead(final VillagerOrderChoice.Look look) {
                return orderSitesReadable == null ? VillagerCrafting.this.chestsRead.test(look.villageKey())
                    : orderSitesReadable.test(look.storageSites());
            }

            @Override
            public boolean villageHolds(final VillagerResidentView crafter, final ItemKey item) {
                return VillagerCrafting.this.villageHolds.test(crafter, item);
            }

            @Override
            public int villageCount(final VillagerResidentView crafter, final ItemKey item) {
                return VillagerCrafting.this.villageCount.applyAsInt(crafter, item);
            }

            @Override
            public Optional<Map<ItemKey, Integer>> chestContents(final VillagerOrderChoice.Look look) {
                return VillagerCrafting.this.chestContents == null ? Optional.empty()
                    : Optional.of(VillagerCrafting.this.chestContents.apply(look.storageSites()));
            }

            @Override
            public boolean atTheEdge(final ActorId actorId) {
                return VillagerCrafting.this.atTheEdge.test(actorId);
            }

            @Override
            public int keptForOthers(final String villageKey, final ActorId receiver, final ItemKey item) {
                return VillagerCrafting.this.madeShelf.keptForOthers(villageKey, receiver, item);
            }

            @Override
            public Map<ItemKey, Integer> woolForBeds(final String villageKey, final ActorId crafter) {
                return VillagerCrafting.this.woolForBeds(villageKey, crafter);
            }
        });
    }

    /**
     * Ends finished steps and, once a check is due, takes orders and advances them.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives now
     */
    public void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> busy
    ) {
        this.cutShort.drain(currentTick, this.stepFailures::succeeded);
        this.needs.forget(this.orders.keySet());
        if (!capture.complete()) {
            return;
        }
        this.restoreGearRecipients(currentTick, capture);
        for (Order order : List.copyOf(this.orders.values())) {
            if (order.pending != null) {
                this.endStep(order, currentTick);
            }
        }
        this.restUntil.values().removeIf(until -> until <= currentTick);
        // A previous home's vote cannot survive a departure, replacement body or changed membership.
        this.publications.entrySet().removeIf(e -> !e.getValue().matches(capture.byActor(e.getKey()).orElse(null)));
        this.spareWishes.keySet().retainAll(this.publications.keySet());
        this.bakersOwed.retain(this.publications::containsKey, actor -> capture.byActor(actor)
            .filter(v -> v.phase() == VillagerDailyPhase.ACTIVE && !alarmed.contains(v.villageKey())).isPresent());
        boolean globalLook = this.workRound.due(currentTick);
        if (globalLook) {
            this.gear.update(capture, this.residentWishes,
                actorId -> this.inventory.aggregateCounts(actorId).value().orElse(Map.of()));
            this.ageOrders(capture, currentTick);
            // A piece in the chest is kept for its resident only while that resident lives there and wishes for it.
            this.madeShelf.retain(piece -> capture.byActor(piece.receiver()).filter(view -> view.villageKey().equals(piece.village())).isPresent()
                && this.wishesFor(piece.receiver(), piece.item()));
        }
        this.look.refresh(currentTick, capture);
        boolean full = this.look.first() && globalLook;
        Set<String> homes = full ? this.cohorts.full(capture, currentTick)
            : this.look.first() ? Set.of() : this.cohorts.due(capture, currentTick);
        if (globalLook && !this.look.taken()) this.look.startClock(currentTick);
        Set<ActorId> extra = globalLook && !this.look.taken() && !full
            ? this.look.deadlineLooks(currentTick, capture, view -> this.waitsForMaker(view, capture),
                actor -> busy.contains(actor) && !this.orders.containsKey(actor))
            : Set.of();
        boolean inspect = full || !homes.isEmpty() || !extra.isEmpty();
        if (inspect) {
            this.inspectHomes(currentTick, capture, alarmed, busy, homes, extra);
            for (String village : capture.villages().keySet()) {
                this.observeLogDemand(village, currentTick);
                if (homes.contains(village)) this.observePenLogDemand(village, capture, alarmed, currentTick);
            }
        }
        this.look.finish(currentTick, globalLook, full, homes.size(), extra.size(), inspect);
    }

    private boolean waitsForMaker(VillagerResidentView view, VillagerResidentCapture capture) {
        if (ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId())) {
            return VillagerCraftingRules.bakesAsFarmer(view, capture, this.standInBakers);
        }
        return VillagerCraftingRules.CRAFTER_ROLES.contains(view.professionId())
            || VillagerCraftingRules.bakesAsFarmer(view, capture, this.standInBakers)
            || VillagerCraftingRules.standInCrafter(view, capture)
            || VillagerCraftingRules.hoeOnly(view, capture, this.standInBakers, this.atTheEdge);
    }

    /** Restores a completed workpiece's recipient before new village orders can claim its wish. */
    private void restoreGearRecipients(final long tick, final VillagerResidentCapture capture) {
        for (ActorId actor : this.crafts.savedGearMakers()) {
            final var maker = capture.byActor(actor).orElse(null);
            if (maker == null || !maker.snapshot().bindingAvailable()) continue;
            this.inventory.snapshot(actor).value().flatMap(stock -> this.crafts.readSavedGear(actor, stock))
                .filter(saved -> saved.world().equals(maker.world().getUID())
                    && saved.identity().equals(maker.resident().identityId())
                    && saved.provider().equals(maker.snapshot().providerKey().toString())
                    && saved.village().equals(maker.villageKey()))
                .filter(saved -> capture.byActor(saved.receiver())
                    .filter(receiver -> receiver.villageKey().equals(saved.village())).isPresent())
                .ifPresent(saved -> this.idleGoods.made(actor, saved.item(), tick, saved.receiver(), saved.village()));
        }
    }

    /** At expiry only available, unserved makers can be added to the ordinary cohort. Other homes do no extra work. */
    private boolean selected(ActorId actor, String home, Set<String> homes, Set<ActorId> extra) {
        return !this.look.cooling(actor) && (homes.contains(home) || extra.contains(actor));
    }

    /** Runs the original maker loop for these homes, in capture order, with all neighbours visible to each decision. */
    private void inspectHomes(long currentTick, VillagerResidentCapture capture, Set<String> alarmed,
                              Set<ActorId> busy, Set<String> homes, Set<ActorId> extra) {
        if (currentTick != this.lastOrdersLook) {
            // At a later appointment the receiver may already have its item, or a visitor order may have
            // lost its authority. Consult current facts before replacing any of the home's published wishes.
            for (Order order : List.copyOf(this.orders.values())) {
                if (order.pending != null || order.storing) continue;
                var maker = capture.byActor(order.crafter).orElse(null);
                if (maker != null && selected(maker.actorId(), maker.villageKey(), homes, extra)) {
                    this.checkOrder(order, maker, capture, currentTick, false);
                }
            }
        }
        this.spareWishes.keySet().removeIf(actor -> selected(actor, this.publications.get(actor).home(), homes, extra));
        for (VillagerResidentView crafter : capture.residents()) {
            if (!selected(crafter.actorId(), crafter.villageKey(), homes, extra)) continue;
            final boolean hoeOnly = VillagerCraftingRules.hoeOnly(crafter, capture, this.standInBakers, this.atTheEdge);
            // A crop farmer with a village baker still bakes its own complete cake bill; it does not become a general crafter.
            if(ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isCropFarmerRole(crafter.professionId())
                && !VillagerCraftingRules.bakesAsFarmer(crafter,capture,this.standInBakers)) {
                this.look.notMaker(crafter.actorId());
                final boolean free=crafter.position()!=null && crafter.phase()==VillagerDailyPhase.ACTIVE && !crafter.onDuty()
                    && !alarmed.contains(crafter.villageKey()) && !busy.contains(crafter.actorId()) && !this.atTheEdge.test(crafter.actorId())
                    && !this.restUntil.containsKey(crafter.actorId()) && !this.cutShort.draining(crafter.actorId());
                final var read=this.inventory.snapshot(crafter.actorId());
                if(free && read.value().isPresent()) {
                    final var counts=read.value().orElseThrow().aggregateCounts();
                    Order cake=this.orders.get(crafter.actorId());
                    if(cake!=null && cake.target.equals(VillagerFarmCakes.CAKE) && cake.pending==null && !VillagerFarmCakes.foodReady(crafter,capture,counts,this.cakeMealsCovered)) {
                        this.drop(crafter.actorId(),"food needs precede cake");cake=null;
                    }
                    if (cake==null && this.canUnpackFeed(crafter,counts)) cake=this.unpackFeed(crafter,currentTick);
                    if(cake==null && VillagerFarmCakes.ready(crafter,capture,counts,this.cakeMealsCovered)) { cake=this.cake(crafter,currentTick); }
                    if(cake!=null && (cake.target.equals(VillagerFarmCakes.CAKE) || cake.forFeed) && cake.pending==null) { this.advance(cake,crafter,capture,counts,true,currentTick); }
                    else if (cake == null || cake.forChests && !cake.forFeed && !cake.target.equals(VillagerFarmCakes.CAKE)) {
                        this.repairsByAnyone(crafter, capture, counts, currentTick);
                    }
                }
                continue;
            }
            if (!VillagerCraftingRules.CRAFTER_ROLES.contains(crafter.professionId()) && !VillagerCraftingRules.bakesAsFarmer(crafter, capture, this.standInBakers)
                && !VillagerCraftingRules.standInCrafter(crafter, capture) && !hoeOnly || crafter.position() == null) {
                this.look.notMaker(crafter.actorId());
                if (crafter.position() != null && crafter.phase() == VillagerDailyPhase.ACTIVE && !crafter.onDuty()
                    && !alarmed.contains(crafter.villageKey()) && !busy.contains(crafter.actorId()) && !this.atTheEdge.test(crafter.actorId())
                    && !this.restUntil.containsKey(crafter.actorId()) && !this.cutShort.draining(crafter.actorId())
                    && this.repairsByAnyone(crafter, capture,
                        this.inventory.aggregateCounts(crafter.actorId()).value().orElse(Map.of()), currentTick)) {
                    continue;
                }
                final Order left = this.orders.get(crafter.actorId());
                // A repair order a resident of a crafterless village holds is kept while it is busy a moment (live
                // 2026-12-01 on the test server: Wallbrook's door was dropped each time its maker stopped to talk).
                if (left != null && left.forChests && !this.hasCrafter(crafter, capture)
                    && this.repairShort.apply(crafter.villageKey()).contains(left.target)) {
                    continue;
                }
                if (left != null && left.pending == null && !left.storing && crafter.position() != null) {
                    // It crafts for its village no more (a crafter is off the edge again, or one has come): its order is let go.
                    this.drop(crafter.actorId(), "dropped: it no longer crafts for its village");
                }
                continue;
            }
            if (hoeOnly && this.hoeStandInSaid.add(crafter.villageKey())) {
                this.logger.info(crafter.resident().identityName() + " stands in for village " + crafter.villageKey()
                    + "'s hoe: every crafter of it is at the edge of starving.");
            }
            Order existing = this.orders.get(crafter.actorId());
            // A baker makes only bread, so it never drops one for a furnace (live 2026-10-28: bakers dropped
            // their bread each check for a furnace they could not take).
            if (existing != null && existing.pending == null
                && !VillagerCraftingRules.BAKER_ROLE.equals(crafter.professionId()) && !VillagerCraftingRules.bakesAsFarmer(crafter, capture, this.standInBakers)
                && this.materials.containsKey(crafter.actorId())) {
                // Its order waits on materials. It is dropped for an order that comes before it (a hoe, since food
                // waits on it; a pickaxe, since stone does; a furnace, since what it smelts may be what other orders
                // wait on: live 2026-10-28, Edmund's torch waited on his own charcoal, which waited on a furnace), and,
                // when its own materials are nowhere in the village, for any order whose materials are (Minds,
                // 2026-11-13: every crafter of seven villages held a furnace order waiting on cobblestone the starving
                // miners did not dig, while a farmer's hoe went unmade with wood in the village). An earlier order
                // displaces one whose materials are at hand only when its own are too, and nothing is dropped except
                // for an order this crafter would take now ({@link VillagerOrderChoice#displacedBy}), so none is dropped and taken again every
                // check (live 2026-11-11 in Hollowmead).
                // Judged from what it carries now, not from the materials it last asked for: those may have come since
                // (a pickaxe whose logs had just arrived was dropped for door planks, which would have taken the logs).
                final var decision = this.choice.reconsider(existing.target, existing.amount, existing.want, crafter, capture, currentTick);
                final String first = decision.reason().orElse(null);
                if (first != null) {
                    if (!decision.atHand()) {
                        // Set aside as a stale order is, so that the same crafter does not take it again at its next
                        // look and drop it again (Minds, 2026-11-13: a bow and a shield dropped twice in two minutes).
                        this.shelveMissingMaterials(existing.receiver, existing.target, existing.want, currentTick);
                    }
                    this.drop(crafter.actorId(), "dropped: " + first);
                    existing = null;
                }
            }
            final boolean free = crafter.phase() == VillagerDailyPhase.ACTIVE && !alarmed.contains(crafter.villageKey())
                && !busy.contains(crafter.actorId()) && !this.restUntil.containsKey(crafter.actorId())
                && !this.cutShort.draining(crafter.actorId());
            final Map<ItemKey, Integer> carried = this.inventory.aggregateCounts(crafter.actorId()).value().orElse(Map.of());
            if(existing!=null && existing.target.equals(VillagerFarmCakes.CAKE) && existing.pending==null
                && !VillagerFarmCakes.foodReady(crafter,capture,carried,this.cakeMealsCovered)) {
                this.drop(crafter.actorId(),"food needs precede cake");existing=null;
            }
            if (existing!=null && existing.pending==null && existing.forChests && existing.target.equals(HAY)
                && this.hayFeedsNeeded(capture,crafter.villageKey())) {
                this.drop(crafter.actorId(),"food and feed needs precede hay reserves");
                existing=null;
            }
            this.spare.wish(crafter, capture, carried, currentTick).ifPresent(wish -> {
                this.rememberPublisher(crafter);
                this.spareWishes.put(crafter.actorId(), wish);
            });
            this.look.inspected(crafter, existing == null && !free && busy.contains(crafter.actorId()));
            if (existing == null && !free && crafter.phase() == VillagerDailyPhase.ACTIVE && busy.contains(crafter.actorId())
                && !alarmed.contains(crafter.villageKey()) && !this.restUntil.containsKey(crafter.actorId())
                && (VillagerCraftingRules.BAKER_ROLE.equals(crafter.professionId())
                    || VillagerCraftingRules.bakesAsFarmer(crafter, capture, this.standInBakers))) {
                // A food need it would take now with the wheat at hand, or one its own spare food covers, which only a free
                // baker can hand over (live 2026-11-15, 04:57-05:27: 775's Estelle carried food to spare for Damian, Henry and
                // Imogen for half an hour while field work drove her, and hand-overs take only free givers): field work and the
                // plot let it go when their step ends.
                final String drivenBy = this.drivenBy.apply(crafter.actorId()).orElse("another owner");
                this.choice.busyBakerNeed(crafter, capture, carried, currentTick, this.busyBakerWishes).ifPresent(need -> {
                    this.rememberPublisher(crafter);
                    this.bakersOwed.owe(crafter.actorId(), crafter.resident().identityName(), need.receiverName(), drivenBy, need.reason());
                });
            }
            if (existing == null && !free) {
                // One whose order another owner cut short says once what keeps it from taking it again (Minds, 2026-11-13:
                // Raymond's hoe order was cut short and nine minutes passed with no line saying who had him).
                final VillagerCutShortOrders.CutShort lost = this.cutShort.of(crafter.actorId()).orElse(null);
                if (lost != null && busy.contains(crafter.actorId()) && this.cutShort.sayHeldOnce(crafter.actorId())) {
                    this.logger.info("Crafter " + crafter.resident().identityName() + " waits to take its order for "
                        + lost.target().value() + " again: it is driven by " + this.drivenBy.apply(crafter.actorId()).orElse("another owner") + ".");
                }
                continue;
            }
            this.cutShort.free(crafter.actorId());
            if (existing == null) {
                // What it made found no hand-over: in the chest the storehouse serves it at the receiver's next turn there,
                // and no second one is made.
                final Optional<ItemKey> due = this.idleGoods.madeDue(crafter.actorId(), carried, currentTick);
                if (due.isPresent()) {
                    this.store(crafter, due.orElseThrow(), "the " + due.orElseThrow().value() + " it made and could hand to nobody", currentTick);
                    continue;
                }
            }
            // An order that waits on materials its village holds nowhere is no order for this (Minds, 2026-11-13: Willow held a
            // bow order waiting on string nobody had, so the wooden hoe in her pockets never went to the farmer who had none).
            final Order waiting = existing;
            if (waiting == null || waiting.pending == null && !waiting.storing && this.materials.containsKey(crafter.actorId())) {
                // A tool, weapon or light in its pockets that it neither made just now nor has a use for goes into the
                // chest as a made one does, after the same wait from when it was first seen there, and once: handed
                // back to it by the storehouse, it is left with it.
                final Optional<ItemKey> idle = this.idleGoods.idleDue(crafter, capture, carried, currentTick,
                    () -> waiting == null || !this.choice.movable(waiting.target, waiting.amount, crafter, capture, carried));
                if (idle.isPresent()) {
                    if (existing != null) {
                        // The order it waits on gives way to the chest trip and keeps its clock when it is taken again.
                        this.cutShort.record(crafter.actorId(), existing.receiver, existing.target, existing.progressTick,
                            this.materials.getOrDefault(crafter.actorId(), List.of()));
                        this.drop(crafter.actorId(), "set aside while it stores what it carries to no purpose");
                    }
                    this.store(crafter, idle.orElseThrow(), "the " + idle.orElseThrow().value() + " it carries and has no use for", currentTick);
                    continue;
                }
            }
            if (existing == null && this.spare.stores(crafter, capture, carried, this.residentWishes, currentTick)) {
                this.store(crafter, VillagerSpareBucket.BUCKET, "its village's spare bucket", currentTick);
                continue;
            }
            final boolean bakes = VillagerCraftingRules.BAKER_ROLE.equals(crafter.professionId()) || VillagerCraftingRules.bakesAsFarmer(crafter, capture, this.standInBakers);
            if (existing == null && bakes && this.surplus.stores(crafter, carried)) {
                this.store(crafter, VillagerSurplusBread.BREAD, "bread baked from its village's spare wheat", currentTick);
                continue;
            }
            Order order = existing;
            if (order == null) {
                final var look = this.choice.look(crafter, capture);
                order = this.take(crafter, capture, carried, currentTick, look);
                if (order == null && bakes) {
                    if (free) {
                        // Hold the free baker for its first eligible neighbour in capture order.
                        look.spareFoodFor(carried, currentTick).ifPresent(receiver -> {
                            this.rememberPublisher(crafter);
                            this.bakersOwed.hold(crafter.actorId(), crafter.resident().identityName(), receiver, currentTick);
                        });
                    }
                    if (currentTick >= this.breadSaid.getOrDefault(crafter.actorId(), Long.MIN_VALUE)) {
                        this.choice.whyNoBread(look, carried, currentTick).ifPresent(why -> {
                            this.breadSaid.put(crafter.actorId(), currentTick + BREAD_SAID_TICKS);
                            this.logger.info("Baker " + crafter.resident().identityName() + " takes no bread order: " + why + ".");
                        });
                    }
                }
            }
            if(order==null && free && (bakes || ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isCropFarmerRole(crafter.professionId()))
                && !this.atTheEdge.test(crafter.actorId()) && VillagerFarmCakes.ready(crafter,capture,carried,this.cakeMealsCovered)) {
                order=this.cake(crafter,currentTick);
            }
            if (order==null && free && !this.atTheEdge.test(crafter.actorId()) && this.canUnpackFeed(crafter,carried)) {
                order=this.unpackFeed(crafter,currentTick);
            }
            if (order == null && free && bakes && this.canRestockHay(crafter,capture,carried)
                && (carried.getOrDefault(HAY, 0) > 0 || this.tableNear(crafter))
                && this.haySite.apply(crafter).isPresent()) {
                order = new Order(crafter.actorId(),crafter.villageKey(),crafter.actorId(),HAY,1,List.of(HAY),
                    VillagerWishPurpose.BUILDING,true,currentTick);
                order.forChests=true;
                this.orders.put(crafter.actorId(),order);
            }
            if (order == null && free && (VillagerCraftingRules.CRAFTER_ROLES.contains(crafter.professionId())
                && !VillagerCraftingRules.BAKER_ROLE.equals(crafter.professionId()) || !this.hasCrafter(crafter, capture))) {
                order = this.forRepairs(crafter, carried, currentTick);
            }
            if (order == null && bakes) {
                // Nobody's need waits: spare wheat is baked for the chests (Minds, as director, 2026-11-15).
                order = this.surplus.bake(crafter, capture, carried)
                    .map(loaves -> this.bakeForChests(crafter, carried, loaves, currentTick)).orElse(null);
            }
            if(order==null && free && this.visitorProduction!=null) {
                var visitor=this.visitorProduction.choose(crafter,capture,this.tableNear(crafter),
                    item->this.makesForVisitor(crafter,capture,item),d->this.orders.values().stream()
                        .anyMatch(other->other.visitorDemand!=null&&other.visitorDemand.visit().equals(d.visit())&&other.target.equals(d.item())));
                if(visitor.isPresent()){order=this.visitorOrder(crafter,visitor.orElseThrow(),carried,currentTick);}
            }
            if (order != null && order.pending == null) {
                if (order.forChests && HAY.equals(order.target) && this.hayFeedsNeeded(capture, crafter.villageKey())) {
                    this.drop(crafter.actorId(), "the village needs loose wheat for food or feed");
                } else {
                    this.advance(order, crafter, capture, carried, free, currentTick);
                }
            }
        }
        this.bakersOwed.looked(actor -> !selected(actor, this.publications.get(actor).home(), homes, extra));
        for (ActorId actor : extra) {
            var maker = capture.byActor(actor).orElseThrow();
            if (!homes.contains(maker.villageKey()) && !this.look.cooling(actor)) this.look.extraServed(maker, currentTick);
        }
    }

    private void rememberPublisher(VillagerResidentView maker) {
        this.publications.put(maker.actorId(), new Publication(maker.villageKey(), maker.resident().identityId(),
            maker.snapshot().providerKey()));
    }

    /** Ages established orders after receipt settlement and before resident dispatch. Only this pass shares a village's storage readability. */
    private void ageOrders(final VillagerResidentCapture capture, final long currentTick) {
        final long sinceLastLook = this.lastOrdersLook == Long.MIN_VALUE ? 0L : Math.max(0L, currentTick - this.lastOrdersLook);
        this.lastOrdersLook = currentTick;
        if (this.orders.isEmpty()) return;
        final Map<String, Boolean> readableStorage = new HashMap<>();
        for (Map.Entry<ActorId, Order> entry : Map.copyOf(this.orders).entrySet()) {
            final Order order = entry.getValue();
            if (order.storing) {
                // The walk to the chest ends by its outcome or its timeout alone.
                continue;
            }
            final var maker = capture.byActor(order.crafter).orElse(null);
            if (maker != null) {
                order.seenTick = currentTick;
                if (!readableStorage.computeIfAbsent(maker.villageKey(), this.chestsRead::test)) {
                    // Materials may lie in an unread chest. Each order keeps its own progress clock.
                    order.progressTick = Math.min(currentTick, order.progressTick + sinceLastLook);
                }
            }
            final Optional<ItemKey> fetched = this.fetching.apply(order.crafter);
            if (fetched.isPresent() && this.materials.getOrDefault(order.crafter, List.of()).stream()
                .anyMatch(material -> material.accepted().contains(fetched.orElseThrow()))) {
                // On its way to a chest for one of the order's materials: that is progress (live 2026-11-13: Raymond's hoe order
                // was dropped for making none twenty seconds after he set out for its log).
                order.progressTick = currentTick;
            }
            this.checkOrder(order, maker, capture, currentTick, true);
        }
    }

    /** Age deadlines only on the global look; receipt-independent orders also revalidate their demand at a later home look. */
    private void checkOrder(Order order, VillagerResidentView maker, VillagerResidentCapture capture, long currentTick, boolean age) {
        // A communal hay placement has no receiver wish. Keep its village slot until Core ends it.
        if (order.hayPlacement() && order.pending != null) return;
        if(order.visitorDemand!=null && order.pending==null) {
            if(this.visitorProduction==null || !this.visitorProduction.current(order.visitorDemand,maker,capture,maker!=null&&this.tableNear(maker))) {
                this.drop(order.crafter,"visitor demand, affordability, identity or host needs changed");return;
            }
        }
        final String why = age && currentTick >= order.seenTick + UNSEEN_TICKS ? "the crafter is not seen"
            : age && currentTick >= order.progressTick + ORDER_STALE_TICKS ? "it made no progress"
            // Bread baked for the chests answers no resident's wish: only the two clocks end it.
            : order.forFeed || order.forChests || order.visitorDemand!=null ? null
            // The keeper's need for the spare bucket ends when it carries one, which is the order made.
            : !(order.receiver.equals(order.crafter) && VillagerSpareBucket.BUCKET.equals(order.target)
                && this.choice.carries(order.crafter, order.accepted)) && !this.stillWished(order) ? "the receiver no longer wishes for it"
            : VillagerCraftingRules.handedOver(order.purpose) && this.choice.carries(order.receiver, order.accepted)
                ? "the receiver has one now" : null;
        if (why != null) {
            if (age && currentTick >= order.progressTick + ORDER_STALE_TICKS) {
                // Its materials are not to be had (string, feathers, iron, cobblestone): try the next meanwhile.
                this.choice.shelve(order.receiver, order.target, order.want, currentTick);
            }
            this.drop(order.crafter, "dropped: " + why);
            if (!order.want && ("the receiver no longer wishes for it".equals(why) || "the receiver has one now".equals(why))
                && this.orders.values().stream().noneMatch(other -> !other.want && other.villageKey.equals(order.villageKey)
                    && other.target.equals(order.target) && VillagerLogWaits.Demand.from(other.target,
                        this.materials.getOrDefault(other.crafter, List.of())).isPresent())) {
                this.logWaits.resolved(order.villageKey, order.target);
            }
            this.restUntil.put(order.crafter, currentTick + AFTER_FAILURE_TICKS);
        }
    }

    /**
     * @return the bakers that field work, forest work and the farm plot are to leave free: those a resident's food need
     *     waits on ({@link VillagerBakersOwed}) and those holding an order for a resident's food that waits on no material
     */
    public Set<ActorId> bakersOwed() {
        // An order waiting on wheat its village does not hold keeps nobody from the field or the plot that would grow it
        // (live 2026-11-15: Sandwall's Alina, its only farmer, held a bread order for wheat Sandwall has none of, and its
        // plot waited "driven by baking for a resident's need" for half an hour).
        return this.bakersOwed.owedIds(this.orders.values().stream()
            .filter(order -> !order.want && !order.forChests && order.purpose == VillagerWishPurpose.FOOD)
            .filter(order -> this.materials.getOrDefault(order.crafter, List.of()).isEmpty())
            .map(order -> order.crafter).collect(java.util.stream.Collectors.toUnmodifiableSet()));
    }

    /**
     * Reports a crafter's material wishes: for its order, the standing ones for its guards'
     * gear ({@link VillagerGearMaterials}), and a keeper's need for its village's spare bucket
     * ({@link VillagerSpareBucket}).
     *
     * @param actorId a resident
     * @return what it needs to finish its order and keeps for gear, empty for anyone else
     */
    public List<VillagerWish> wishes(final ActorId actorId) {
        final VillagerWish bucket = this.spareWishes.get(actorId);
        // An order cut short keeps its materials an open need until it is taken again or its clock runs out, so no want takes
        // them meanwhile (Minds' scout, 2026-11-14: each "cut short" of Raymond's hoe order freed its logs for barricade wants).
        final VillagerCutShortOrders.CutShort cut = this.cutShort.of(actorId).orElse(null);
        final List<VillagerWish> materials = this.materials.containsKey(actorId) || cut == null
            || this.lastOrdersLook != Long.MIN_VALUE && this.lastOrdersLook >= cut.progressTick() + ORDER_STALE_TICKS
            ? this.materials.getOrDefault(actorId, List.of()) : cut.materials();
        final List<VillagerWish> order = bucket == null ? materials
            : java.util.stream.Stream.concat(materials.stream(), java.util.stream.Stream.of(bucket)).toList();
        final List<VillagerWish> standing = this.gear.needs(actorId).stream()
            .filter(need -> order.stream().noneMatch(wish -> wish.accepted().containsAll(need.accepted())))
            .toList();
        return standing.isEmpty() ? order : java.util.stream.Stream.concat(order.stream(), standing.stream()).toList();
    }

    /**
     * @return every crafter that holds an order, a step of it running or not; such a crafter is waiting on materials
     *     or about to work, and is not free for a digger's turn (live 2026-11-13: Gemma took a bread order and a turn
     *     at the dirt pit in the same second, and the farmer bringing her wheat was walked down to her)
     */
    public Set<ActorId> orderHolders() {
        return this.orders.values().stream().map(order -> order.crafter).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * Whether a wish of a crafter is for its own food work: a material its order still needs, when that order is food work
     * by {@link VillagerCrafterNeeds#foodWork} (a hoe, bread, a fishing rod, or a pickaxe where the plots wait on dirt).
     * Read by the storehouse, which serves one starving short of the edge such wishes after food, and by the hand-overs.
     *
     * @param crafter a resident
     * @param wish one of its wishes
     * @return whether it is a material of such an order of its
     */
    public boolean foodWorkMaterial(final ActorId crafter, final VillagerWish wish) {
        final Order order = this.orders.get(crafter);
        if (order == null || this.materials.getOrDefault(crafter, List.of()).stream()
            .noneMatch(material -> material.reason().equals(wish.reason()) && material.accepted().equals(wish.accepted()))) {
            return false;
        }
        return this.needs.foodWork(crafter, order.villageKey, order.target);
    }

    /**
     * Tells the crafters which villages wait on dirt for their plots and hold none, where a pickaxe for the miner is food
     * work as a hoe is (Minds, as director, 2026-11-14: Sandwall's starving crafter could be given only food and its own
     * hoe or bread work, so its miner's pickaxe, the one way it had to dig dirt, waited while it starved).
     *
     * @param waitsOnDirt whether a village, by key, waits on dirt and holds none
     */
    public void dirtFoodWork(final java.util.function.Predicate<String> waitsOnDirt) {
        this.needs.waitsOnDirt(waitsOnDirt);
    }

    /**
     * Whether a wish of a crafter is a material of its first-ranked order ({@link VillagerCrafterNeeds#firstNeed}: a hoe,
     * a pickaxe or a furnace), for which a neighbour may give from its barricade stock ({@code VillagerGifts#firstNeeds}).
     *
     * @param crafter a resident
     * @param wish one of its wishes
     * @return whether it is a material of such an order of its
     */
    public boolean firstNeedMaterial(final ActorId crafter, final VillagerWish wish) {
        final Order order = this.orders.get(crafter);
        return order != null && VillagerCrafterNeeds.firstNeed(order.target)
            && this.materials.getOrDefault(crafter, List.of()).stream()
                .anyMatch(material -> material.reason().equals(wish.reason()) && material.accepted().equals(wish.accepted()));
    }

    /** @return whether the crafters have had a look since this owner's state was last cleared or {@link #beforeOrders}, so its orders are taken */
    public boolean ordersTaken() {
        return this.look.taken();
    }

    /** Shares the missing-material cooldown with the private same-boot proof. */
    void shelveMissingMaterials(final ActorId receiver, final ItemKey target, final boolean want, final long tick) {
        this.choice.shelve(receiver, target, want, tick, true);
    }

    /** Returns the current order's process-local identity for the isolated wake verifier. */
    Optional<UUID> currentOrderId(ActorId crafter) {
        return Optional.ofNullable(this.orders.get(crafter)).map(order -> order.id);
    }

    /** Reports one maker's current and prospective choices without taking or ageing an order. */
    List<String> choiceEvidence(VillagerResidentView crafter, VillagerResidentView receiver, ItemKey item,
                                VillagerResidentCapture capture, long tick) {
        var reported = this.inventory.aggregateCounts(crafter.actorId()).value();
        if (reported.isEmpty()) return List.of("craftchoice inventory_unavailable");
        var carried = reported.orElseThrow();
        int last = VillagerCraftingRules.hoeOnly(crafter, capture, this.standInBakers, this.atTheEdge) ? 0 : 4;
        var order = this.orders.get(crafter.actorId());
        var pick = this.choice.newOrder(crafter, capture, carried, tick, last);
        var lines = new java.util.ArrayList<String>();
        lines.add("craftchoice crafter=" + crafter.actorId() + " receiver=" + receiver.actorId() + " item=" + item.value()
            + " phase=" + crafter.phase() + " driven=" + this.drivenBy.apply(crafter.actorId()).orElse("none"));
        lines.add("next=" + pick.map(value -> value.target().value() + " receiver=" + value.receiver().actorId()).orElse("none"));
        if (order != null) {
            var reconsider = this.choice.reconsider(order.target, order.amount, order.want, crafter, capture, carried, tick);
            lines.add("held=" + order.target.value() + " held_at_hand=" + reconsider.atHand()
                + " displacement=" + reconsider.reason().orElse("none"));
        }
        lines.add(this.choice.requestedChoice(crafter, receiver, item, capture, carried, tick, last));
        return List.copyOf(lines);
    }

    /** Returns bounded order ownership, ingredient shortages and clocks without advancing work. */
    List<String> orderEvidence(long tick) {
        return this.orders.values().stream().sorted(java.util.Comparator.comparing(order -> order.crafter.toString()))
            .limit(32).map(order -> "order=" + order.id + " crafter=" + order.crafter + " target=" + order.target.value()
                + " age=" + (tick - order.progressTick) + " seen=" + (tick - order.seenTick)
                + " pending=" + (order.pending == null ? "none" : order.pending)
                + " receiver=" + order.receiver
                + " kind=" + (order.want ? "want" : "need")
                + " missing=" + this.materials.getOrDefault(order.crafter, List.of()).stream()
                    .map(wish -> wish.preferred().value() + ":" + wish.missing())
                    .collect(java.util.stream.Collectors.joining(",", "[", "]"))
                + " wood_bill=" + VillagerLogWaits.Demand.from(order.target,
                    this.materials.getOrDefault(order.crafter, List.of()))
                    .map(demand -> String.join(",", new java.util.TreeSet<>(demand.speciesRanks().keySet()))).orElse("none")
                + " " + this.logWaits.evidence(order.villageKey, tick)
                + " " + this.penLogWaits.evidence(order.villageKey, tick).replace("wood_", "pen_wood_")).toList();
    }

    /**
     * Requests one full crafting look after a real start, rest or park. The storehouse holds wants while affected
     * makers wait for a real opportunity (Minds' scout, 2026-11-13: at the 23:32 wake Sandwall's logs went to three barricade
     * wants before Raymond, held, took the hoe order they were for).
     */
    public void beforeOrders() {
        this.look.await();
    }

    /** Holds storehouse wants through the host's wake deadline, without restarting any home appointment. */
    void holdWantsThrough(long until) {
        this.look.guardThrough(until);
    }

    /**
     * Lets the time the villages did not work pass without counting against any order: a rest with no player online, or a
     * park, runs no look, and its length is no lack of progress (Minds' scout, 2026-11-13: at the 22:14 wake eleven orders
     * in seven villages, Sandwall's and V-315's hoes among them, were dropped as having made no progress).
     *
     * @param ticks how long the villages did not work
     */
    public void idled(final long ticks) {
        if (ticks <= 0L) {
            return;
        }
        for (Order order : this.orders.values()) {
            order.progressTick += ticks;
            order.seenTick += ticks;
        }
        this.cutShort.idled(ticks);
        this.logWaits.idled(ticks);
        this.penLogWaits.idled(ticks);
        if (this.lastOrdersLook != Long.MIN_VALUE) {
            this.lastOrdersLook += ticks;
        }
    }

    /** @return crafters whose step runs in Core, and those whose cut-short order's craft Core still runs */
    public Set<ActorId> activeActorIds() {
        return java.util.stream.Stream.concat(
            this.orders.values().stream().filter(order -> order.pending != null).map(order -> order.crafter),
            this.cutShort.drainingIds().stream()
        ).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * Ends a crafter's order because another owner, such as a conversation hold, now has it. A
     * table placement or craft under way is cancelled in Core; a craft the cancel does not stop is
     * left to finish while the crafter stays in {@link #activeActorIds} and takes no new order. No
     * rest or failure is counted. Nothing happens for a crafter without an order, nor for an order with no
     * step under way, which stands and is gone on with by the same crafter once it is free.
     *
     * @param actorId resident actor
     * @param currentTick server tick
     * @return true when an order was ended or set to end; false when there was none or it only waits and stands
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final Order order = this.orders.get(actorId);
        if (order == null) {
            return false;
        }
        if (order.hayPlacement() && order.pending != null) {
            this.cancelHayPlacement(order);
            return true;
        }
        if (order.pending == null) {
            // An order with no step under way stands, as a waiting charcoal order does in VillagerSmelting#preempt.
            // Live 2026-11-29 on the test server: 34 orders were cut short by a passing chat, a trade or a hand-over while they
            // waited on materials or between two steps, each freed for another crafter that began from nothing (Willa
            // bought seven oak logs and made planks and sticks, stopped to talk, and Faye took her fence order; 15
            // fence orders made no fence). Nothing runs in Core for it, the busy gate starts no step while the other
            // owner has the crafter, and the stale and unseen clocks still end it.
            return false;
        }
        String step = "";
        if (order.pending != null) {
            final UUID pending = order.pending;
            order.pending = null;
            if (order.pendingPlacement) {
                this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(pending));
                this.outcomes.forget(pending);
                step = "; its table placement is cancelled";
            } else if (this.outcomes.outcome(pending).isEmpty() && (order.storing
                ? VillagerCoreCancels.transfer(this.inventory, pending) : VillagerCoreCancels.craft(this.inventory, pending))) {
                this.outcomes.forget(pending);
                if(!order.storing) { this.crafts.poll(pending);this.crafts.ack(pending); }
                step = order.storing ? "; its walk to the chest is cancelled" : "; its craft is cancelled";
            } else if (this.outcomes.outcome(pending).isEmpty()) {
                this.cutShort.drainUntil(actorId, pending, order.stepTick + STEP_TIMEOUT_TICKS,!order.storing);
                step = "; Core finishes its craft first";
            } else {
                this.outcomes.forget(pending);
            }
        }
        // Taken again by the same crafter, the same order keeps its clock (Minds, 2026-11-13: Willow's bow, waiting on string
        // nobody had, was cut short by every trade encounter and taken again with a new clock, so it was never shelved).
        this.cutShort.record(actorId, order.receiver, order.target, order.progressTick, this.materials.getOrDefault(actorId, List.of()));
        this.drop(actorId, "cut short: another owner has the crafter" + step);
        return true;
    }

    /** Forgets every order; a step already submitted finishes in Core. */
    public void stop() {
        this.orders.values().stream().filter(order -> order.pending != null).forEach(order -> this.outcomes.forget(order.pending));
        this.orders.clear();
        this.needs.clear();
        this.look.await();
        this.cutShort.clear();
        this.logWaits.clear();
        this.penLogWaits.clear();
        this.materials.clear();
        this.idleGoods.clear();
        this.madeShelf.clear();
        this.unfundedSaid.clear();
        this.restUntil.clear();
        this.stepFailures.clear();
        this.choice.clearShelved();
        this.gear.clear();
        this.spare.stop();
        this.spareWishes.clear();
        this.cohorts.clear();
        this.publications.clear();
        this.bakersOwed.clear();
        this.lastOrdersLook = Long.MIN_VALUE;
        this.workRound.reset();
    }

    /**
     * Why a crafter takes no player's order now (Villagers API 3.5, {@code CRAFT_TO_ORDER}): its village comes first.
     *
     * @param crafter the crafter
     * @param capture the residents now
     * @param currentTick server tick
     * @return {@code crafter_has_order} while it holds an order of its village; {@code village_needs_first} while a
     *     hoe, a pickaxe or a furnace it would take now waits, which the village's food and stone wait on;
     *     {@link VillagerCraftOrders#STORE_FOR_VILLAGE} while only another need it would take waits, so that an order made
     *     from the player's materials and the crafter's own pockets is still taken and one drawing on the village's store
     *     is not (Minds, as director, 2026-11-15: on a new world a village always has needs, and no player's order was ever
     *     taken); else empty
     */
    /**
     * The order of its village a crafter would take now among the needs that leave a player's order open (pass 3), for
     * {@link VillagerCraftOrders#waiting}: its materials in the crafter's pockets are kept for it.
     *
     * @param crafter the crafter
     * @param capture the residents now
     * @param currentTick server tick
     * @return the item and how many, or empty when none waits
     */
    Optional<ai.epic.core.api.trade.ExchangeLine> waitingOrder(final VillagerResidentView crafter, final VillagerResidentCapture capture, final long currentTick) {
        final Map<ItemKey, Integer> carried = this.inventory.snapshot(crafter.actorId()).value()
            .map(InventorySnapshot::aggregateCounts).orElse(Map.of());
        return this.choice.pick(crafter, capture, carried, currentTick, 3, 3, true).map(pick -> new ai.epic.core.api.trade.ExchangeLine(pick.target(), pick.amount()));
    }

    Optional<String> villageFirst(final VillagerResidentView crafter, final VillagerResidentCapture capture, final long currentTick) {
        if (this.orders.containsKey(crafter.actorId())) {
            return Optional.of("crafter_has_order");
        }
        final Map<ItemKey, Integer> carried = this.inventory.snapshot(crafter.actorId()).value()
            .map(InventorySnapshot::aggregateCounts).orElse(Map.of());
        if (this.choice.pick(crafter, capture, carried, currentTick, 0, 2, true).isPresent()) {
            return Optional.of("village_needs_first");
        }
        return this.choice.pick(crafter, capture, carried, currentTick, 3, 3, true).map(pick -> VillagerCraftOrders.STORE_FOR_VILLAGE);
    }

    private Order take(
        final VillagerResidentView crafter,
        final VillagerResidentCapture capture,
        final Map<ItemKey, Integer> carried,
        final long currentTick,
        final VillagerOrderChoice.Look look
    ) {
        // A stand-in for the hoe while every crafter is at the edge takes a hoe order and nothing else.
        final int last = VillagerCraftingRules.hoeOnly(crafter, capture, this.standInBakers, this.atTheEdge) ? 0 : 4;
        final Optional<VillagerOrderChoice.Pick> picked = look.newOrder(carried, currentTick, last);
        for (VillagerOrderChoice.Pick waits : look.unfunded()) {
            // Said once for each need until an order for it is taken, not at every look.
            if (this.unfundedSaid.add(crafter.villageKey() + "|" + waits.receiver().actorId() + "|" + waits.target().value())) {
                this.logger.info("Crafter " + crafter.resident().identityName() + " takes no order for " + waits.target().value() + " for "
                    + waits.receiver().resident().identityName() + ": " + (VillagerCraftingRecipes.STRING.equals(waits.target())
                    ? "the wool to make it from is neither in the village's chests nor in its own pockets, so the need waits for wool"
                        + " from the sheep, or for string gathered or traded"
                    : (HAY.equals(waits.target()) ? "the wheat" : "the hay bales")
                        + " to make it from are neither in the village's chests nor in its own pockets, so the need waits for wheat from"
                        + " the fields") + " (" + waits.wish().reason() + ").");
            }
        }
        if (picked.isEmpty()) {
            return null;
        }
        final VillagerOrderChoice.Pick pick = picked.orElseThrow();
        this.unfundedSaid.remove(crafter.villageKey() + "|" + pick.receiver().actorId() + "|" + pick.target().value());
        // The order is done once the crafter carries what the wish misses beyond what it carried already.
        final Order order = new Order(
            crafter.actorId(), crafter.villageKey(), pick.receiver().actorId(), pick.target(),
            carried.getOrDefault(pick.target(), 0) + pick.amount(),
            pick.wish().accepted(), pick.wish().purpose(), pick.wish().kind() == VillagerWishKind.WANT, currentTick
        );
        final VillagerCutShortOrders.CutShort earlier = this.cutShort.take(crafter.actorId()).orElse(null);
        if (earlier != null && earlier.receiver().equals(order.receiver) && earlier.target().equals(order.target)) {
            order.progressTick = earlier.progressTick();
        }
        this.orders.put(crafter.actorId(), order);
        this.logger.info("Crafter " + crafter.resident().identityName() + " takes an order: "
            + pick.target().value() + " for " + pick.receiver().resident().identityName() + " (" + pick.wish().reason() + ").");
        return order;
    }

    private boolean tableNear(VillagerResidentView crafter) {
        return this.tables.table(crafter.world(),this.catalog.features(crafter.villageKey(),VillagerVillageFeatureKind.WORKSTATION).stream()
            .filter(f->f.worldId().equals(crafter.world().getUID())).toList()).isPresent();
    }
    private boolean makesForVisitor(VillagerResidentView crafter,VillagerResidentCapture capture,ItemKey item) {
        if(VillagerCraftingRules.hoeOnly(crafter,capture,this.standInBakers,this.atTheEdge)){return false;}
        boolean baker=VillagerCraftingRules.BAKER_ROLE.equals(crafter.professionId())
            ||VillagerCraftingRules.bakesAsFarmer(crafter,capture,this.standInBakers);
        return baker?item.equals(BREAD):!item.equals(BREAD)
            &&(VillagerCraftingRules.CRAFTER_ROLES.contains(crafter.professionId())||VillagerCraftingRules.basic(item));
    }
    private Order visitorOrder(VillagerResidentView crafter,VillagerVisitorCrafts.Demand demand,Map<ItemKey,Integer> carried,long tick) {
        var order=new Order(crafter.actorId(),crafter.villageKey(),crafter.actorId(),demand.item(),
            demand.targetTotal(),List.of(demand.item()),demand.purpose(),true,tick);
        order.visitorDemand=demand;this.orders.put(crafter.actorId(),order);
        this.logger.info("Crafter "+crafter.resident().identityName()+" makes prospective barter stock for current visit "+demand.visit()
            +"; "+demand.amount()+" "+demand.item().value()+", no sale or payment accepted.");
        return order;
    }

    /** A normal own order: native craft/table execution and all exact output remainders remain Core's. */
    private Order cake(final VillagerResidentView crafter,final long currentTick) {
        final Order order=new Order(crafter.actorId(),crafter.villageKey(),crafter.actorId(),VillagerFarmCakes.CAKE,1,
            List.of(VillagerFarmCakes.CAKE),VillagerWishPurpose.FOOD,true,currentTick);
        order.forChests=true;this.orders.put(crafter.actorId(),order);
        this.logger.info("Crafter "+crafter.resident().identityName()+" takes an order: one cake from its actual complete ingredients.");
        return order;
    }

    /**
     * Takes an order for an item a village's repairs wait on, made for its chests: a repair asks for its block only
     * through the builder that holds the cell, so with its builders asleep or its five minutes spent no crafter ever
     * made it (live 2026-12-01 on the test server: Wallbrook's open house waited on an oak door no crafter was asked for, and a
     * fifteenth resident died in it). "We need to add ways for the villagers to get the original
     * blocks". One the village's chests already hold, or another crafter already makes for them, is passed over.
     */
    private Order forRepairs(final VillagerResidentView crafter, final Map<ItemKey, Integer> carried, final long currentTick) {
        // Doors first, as repairs put them first: a missing door is the night's danger (live 2026-12-01 on the test server, Wallbrook's
        // crafter took mossy cobblestone while its open house waited on its door).
        for (ItemKey item : this.repairShort.apply(crafter.villageKey()).stream()
                .sorted(java.util.Comparator.comparing((ItemKey key) -> !key.value().endsWith("_door")).thenComparing(ItemKey::value))
                .toList()) {
            if (VillagerRecipeBook.recipe(item).isEmpty() || this.repairHeld.applyAsInt(crafter, item) > 0
                || this.orders.values().stream().anyMatch(other -> other.forChests && other.target.equals(item)
                    && other.villageKey.equals(crafter.villageKey()))) {
                continue;
            }
            final Order order = new Order(crafter.actorId(), crafter.villageKey(), crafter.actorId(), item,
                carried.getOrDefault(item, 0) + 1, List.of(item), VillagerWishPurpose.BUILDING, true, currentTick);
            order.forChests = true;
            this.orders.put(crafter.actorId(), order);
            this.logger.info("Crafter " + crafter.resident().identityName() + " takes an order: " + item.value()
                + " for its village's chests, which a repair waits on.");
            return order;
        }
        return null;
    }

    /**
     * Lets any free resident make what its village's repairs wait on when the village has no carpenter, blacksmith or
     * stone mason (in the question dialog: "Anyone crafts for repairs"; live on the test server Wallbrook, of
     * bakers, farmers, guards and a miner, could make no oak door, and seventeen residents died in the house it left
     * open). Only a repair order: a resident of no crafting role takes no other here.
     *
     * @return whether the resident holds such an order now
     */
    private boolean repairsByAnyone(final VillagerResidentView resident, final VillagerResidentCapture capture,
                                    final Map<ItemKey, Integer> carried, final long currentTick) {
        final Order held = this.orders.get(resident.actorId());
        if (held != null) {
            if (!held.forChests || !this.repairShort.apply(resident.villageKey()).contains(held.target) && held.pending == null) {
                return false;
            }
            if (held.pending == null) {
                this.advance(held, resident, capture, carried, true, currentTick);
            }
            return true;
        }
        if (this.hasCrafter(resident, capture)) {
            return false;
        }
        final Order order = this.forRepairs(resident, carried, currentTick);
        if (order == null) {
            return false;
        }
        this.advance(order, resident, capture, carried, true, currentTick);
        return true;
    }

    /** Whether a resident's village has a carpenter, blacksmith or stone mason, who makes its repairs' blocks. */
    private boolean hasCrafter(final VillagerResidentView resident, final VillagerResidentCapture capture) {
        return capture.residents().stream().anyMatch(other -> other.villageKey().equals(resident.villageKey())
            && VillagerCraftingRules.CRAFTER_ROLES.contains(other.professionId())
            && !VillagerCraftingRules.BAKER_ROLE.equals(other.professionId()));
    }

    /**
     * @param shortItems the items a village's repairs wait on, by village key ({@link VillagerRepairs#shortItems})
     * @param held how many of an item the crafter's village's chests hold
     */
    void repairStock(final java.util.function.Function<String, Set<ItemKey>> shortItems,
                     final java.util.function.ToIntBiFunction<VillagerResidentView, ItemKey> held) {
        this.repairShort = Objects.requireNonNull(shortItems, "shortItems");
        this.repairHeld = Objects.requireNonNull(held, "held");
    }

    /** Takes an order to bake loaves of the village's spare wheat for its chests, as the crafter's own. */
    private Order bakeForChests(final VillagerResidentView crafter, final Map<ItemKey, Integer> carried, final int loaves, final long currentTick) {
        final Order order = new Order(crafter.actorId(), crafter.villageKey(), crafter.actorId(), VillagerSurplusBread.BREAD,
            carried.getOrDefault(VillagerSurplusBread.BREAD, 0) + loaves, List.of(VillagerSurplusBread.BREAD), VillagerWishPurpose.FOOD,
            true, currentTick);
        order.forChests = true;
        this.orders.put(crafter.actorId(), order);
        this.logger.info("Crafter " + crafter.resident().identityName() + " takes an order: " + loaves
            + " minecraft:bread for its village's chests, from its spare wheat (nobody's need waits).");
        return order;
    }

    /**
     * Reports a village's need order that has waited {@link VillagerLogWaits#WAIT_TICKS} on a log: the storehouse and the
     * neighbours had their turn and brought none, so nobody in the village has a log to spare. The forest work fells
     * one tree beyond the village for it. This reads the village's orders; how long the wait has lasted, and when it
     * ends, is {@link VillagerLogWaits}'.
     *
     * @param villageKey village cluster key
     * @param currentTick server tick
     * @return what the order makes, empty while none has waited that long
     */
    public Optional<String> waitingOnLog(final String villageKey, final long currentTick) {
        return waitingLogDemand(villageKey, currentTick).map(VillagerLogWaits.Demand::target);
    }

    /** Supplies forestry with mature assigned bills and then confirmed unassigned pen shortages. */
    Optional<VillagerLogWaits.Demand> waitingLogDemand(final String villageKey, final long currentTick) {
        return this.logWaits.mature(villageKey, currentTick).or(() -> this.penLogWaits.mature(villageKey, currentTick));
    }

    /** Supplies the construction owner's pen bills without assigning or preempting craft work. */
    void penMaterialWishes(Function<ActorId, List<VillagerWish>> source) {
        this.penMaterialWishes = Objects.requireNonNull(source);
    }

    private void observePenLogDemand(String village, VillagerResidentCapture capture, Set<String> alarmed, long tick) {
        if (this.penMaterialWishes == null) return;
        var penWishes = new HashMap<ActorId, List<VillagerWish>>();
        var residents = capture.residents().stream().filter(view -> view.villageKey().equals(village)).toList();
        if (!alarmed.contains(village)) {
            for (var resident : residents) {
                var wishes = this.penMaterialWishes.apply(resident.actorId());
                if (!wishes.isEmpty()) penWishes.put(resident.actorId(), wishes);
            }
        }
        var demand = penWishes.isEmpty() ? Optional.<VillagerLogWaits.Demand>empty() : residents.stream()
            .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && view.position() != null && !this.atTheEdge.test(view.actorId()))
            .filter(view -> VillagerCraftingRules.CRAFTER_ROLES.contains(view.professionId())
                || VillagerCraftingRules.standInCrafter(view, capture))
            .flatMap(view -> this.choice.penLogShortage(view, capture,
                actor -> penWishes.getOrDefault(actor, List.of()), tick).stream())
            .findFirst();
        this.penLogWaits.observe(village, demand, demand.isEmpty(), tick);
    }

    /** Starts and refreshes the wood clock from crafting observations, even if no forester is free. */
    private void observeLogDemand(final String villageKey, final long currentTick) {
        final var waiting = this.orders.values().stream()
            .filter(order -> !order.want && order.villageKey.equals(villageKey))
            .flatMap(order -> VillagerLogWaits.Demand.from(order.target, this.materials.getOrDefault(order.crafter, List.of())).stream())
            .findFirst();
        // Supplied: some need order of the village is being worked that waits on no log.
        final boolean supplied = waiting.isEmpty() && this.orders.values().stream()
            .anyMatch(order -> !order.want && order.villageKey.equals(villageKey));
        this.logWaits.observe(villageKey, waiting, supplied, currentTick);
    }

    /**
     * Tells the crafters what their village's chests hold, so the planks for door blocks are made of
     * a wood the village has.
     *
     * @param villageHolds whether the chests of a crafter's village hold an item
     */
    /** @param chestsRead whether every chest of a village (by key) can be read now, for an order's stale clock */
    public void chestsRead(final java.util.function.Predicate<String> chestsRead) {
        this.chestsRead = java.util.Objects.requireNonNull(chestsRead, "chestsRead");
        this.orderSitesReadable = null;
    }

    private java.util.function.Predicate<String> chestsRead = village -> true;
    /** When the orders were last looked over, for how long a clock stood still. */
    private long lastOrdersLook = Long.MIN_VALUE;

    public void villageStock(final java.util.function.BiPredicate<VillagerResidentView, ItemKey> villageHolds) {
        this.villageHolds = java.util.Objects.requireNonNull(villageHolds, "villageHolds");
        this.chestContents = null;
    }

    /**
     * Tells the crafters who bakes in place of a farmer held at the edge of starving ({@code VillagerEdgeStandIns}):
     * in a village without a baker such a resident takes food needs and nothing else while it stands in, as the
     * baking farmer does.
     *
     * @param standIns those residents
     */
    public void standInBakers(final Set<ActorId> standIns) {
        this.standInBakers = Set.copyOf(standIns);
    }

    /**
     * Tells the crafters which owner drives a resident now, named in the line of a crafter whose order another owner cut
     * short and which cannot take it again.
     *
     * @param drivenBy the owner's name, empty when none is known
     */
    public void drivenBy(final Function<ActorId, Optional<String>> drivenBy) {
        this.drivenBy = java.util.Objects.requireNonNull(drivenBy, "drivenBy");
    }

    /**
     * Tells the crafters what a resident is fetching from a chest now ({@code VillagerStorehouse#fetching}), so that an
     * order whose crafter is on its way for one of its materials does not count as making no progress.
     *
     * @param fetching the item a resident's withdrawal under way takes, empty for none
     */
    public void fetching(final Function<ActorId, Optional<ItemKey>> fetching) {
        this.fetching = java.util.Objects.requireNonNull(fetching, "fetching");
    }

    /**
     * Tells the crafters who is at the edge of starving, so that a village whose every crafter is has a stand-in for its
     * hoe ({@link VillagerCraftingRules#edgeHoeStandIn}).
     *
     * @param atTheEdge whether a resident is at the edge, asleep or awake
     */
    public void edge(final java.util.function.Predicate<ActorId> atTheEdge) {
        this.atTheEdge = java.util.Objects.requireNonNull(atTheEdge, "atTheEdge");
    }

    /**
     * Tells the crafters how many of an item their village's chests hold, to judge whether an order's materials are
     * in the village.
     *
     * @param villageCount how many of an item the chests of a crafter's village hold
     */
    public void villageCounts(final java.util.function.ToIntBiFunction<VillagerResidentView, ItemKey> villageCount) {
        this.villageCount = java.util.Objects.requireNonNull(villageCount, "villageCount");
        this.chestContents = null;
    }

    /** Shares physical storage blocks within an order choice. Stale-order clocks keep their independent current village read. */
    void orderStock(final VillagerChestReads storage) {
        Objects.requireNonNull(storage, "storage");
        this.orderSitesReadable = storage::whole;
        this.chestContents = storage::contents;
    }

    /**
     * Tells the crafters how much of an item their village's chests hold, for the spare bucket a village keeps.
     *
     * @param held how many of an item the chests of a crafter's village hold
     */
    public void spareBucketStock(final java.util.function.ToIntBiFunction<VillagerResidentView, ItemKey> held) {
        this.spare.stock(held);
    }

    /**
     * Tells the bakers what their village's chests hold and whether they have room for bread, so that spare wheat is
     * baked for the chests while nobody's need waits ({@link VillagerSurplusBread}).
     *
     * @param held how many of an item a resident's village's chests hold
     * @param breadRoom whether a resident's village's chests have room for bread under the storage cap
     */
    public void surplusBread(
        final java.util.function.ToIntBiFunction<VillagerResidentView, ItemKey> held, final java.util.function.Predicate<VillagerResidentView> breadRoom
    ) {
        this.surplusBread(held, breadRoom,
            actor -> VillagerWishlists.hasFoodNeed(this.residentWishes.apply(actor).value().orElse(List.of())));
    }

    /** Supplies the host's observed meal policy for the optional farmer cake decision. */
    void cakeMeals(final java.util.function.Predicate<ActorId> covered) {
        this.cakeMealsCovered = Objects.requireNonNull(covered, "covered");
    }

    /** Binds the role-owned meal and shelter-weapon needs for a baker held by another activity. */
    void busyBakerWishes(final Function<ActorId, ApiResult<List<VillagerWish>>> source) {
        this.busyBakerWishes = Objects.requireNonNull(source);
    }

    /** Binds the host's earlier needs to the original waiting-order decision. */
    void earlierCraftNeeds(final Function<ActorId, ApiResult<List<VillagerWish>>> source) {
        this.choice.earlierCraftNeeds(source);
    }

    /** Uses the host's personal food wishes for surplus baking, independently of ordinary order selection. */
    void surplusBread(final java.util.function.ToIntBiFunction<VillagerResidentView, ItemKey> held,
                      final java.util.function.Predicate<VillagerResidentView> breadRoom,
                      final java.util.function.Predicate<ActorId> needsFood) {
        this.surplus.supplies(held, breadRoom, needsFood);
    }

    /** Whether the active bread order has established a wheat shortage. */
    boolean wantsHay(ActorId actor) {
        final var order=this.orders.get(actor);
        return order!=null && this.materials.getOrDefault(actor,List.of()).stream().anyMatch(wish ->
            wish.missing()>0 && (order.target.equals(BREAD) && wish.accepted().contains(VillagerSurplusBread.WHEAT)
                || order.target.equals(VillagerSurplusBread.WHEAT) && wish.accepted().contains(HAY)));
    }

    /** The livestock owner supplies actual breeding demand for native hay unpacking. */
    void hayFeed(java.util.function.Predicate<VillagerResidentView> need) {
        this.hayFeedNeeded=Objects.requireNonNull(need);
    }

    private boolean canUnpackFeed(VillagerResidentView farmer,Map<ItemKey,Integer> carried) {
        return carried.getOrDefault(HAY,0)>0 && carried.getOrDefault(VillagerSurplusBread.WHEAT,0)<2
            && this.hayFeedNeeded.test(farmer);
    }

    private Order unpackFeed(VillagerResidentView farmer,long tick) {
        final var order=new Order(farmer.actorId(),farmer.villageKey(),farmer.actorId(),VillagerSurplusBread.WHEAT,2,
            List.of(VillagerSurplusBread.WHEAT),VillagerWishPurpose.BUILDING,false,tick);
        order.forFeed=true;
        this.orders.put(farmer.actorId(),order);
        return order;
    }

    /** Supplies an open physical cell for the capped town hay reserve. */
    void haySite(Function<VillagerResidentView,Optional<WorldPosition>> site) {
        this.haySite=Objects.requireNonNull(site);
    }

    private boolean canRestockHay(VillagerResidentView crafter,VillagerResidentCapture capture,Map<ItemKey,Integer> carried) {
        final boolean supplied=carried.getOrDefault(HAY,0)>0
            || carried.getOrDefault(VillagerSurplusBread.WHEAT,0)>=VillagerFarmProduce.WHEAT_RESERVE+9;
        return supplied && this.orders.values().stream().noneMatch(order ->
            order.villageKey.equals(crafter.villageKey()) && order.target.equals(HAY))
            && !this.hayFeedsNeeded(capture,crafter.villageKey());
    }

    private boolean hayFeedsNeeded(VillagerResidentCapture capture,String village) {
        return capture.residents().stream().filter(view -> view.villageKey().equals(village)).anyMatch(view -> {
            final var wishes=this.residentWishes.apply(view.actorId()).value();
            return this.hayFeedNeeded.test(view) || wishes.isEmpty() || wishes.orElseThrow().stream().anyMatch(wish -> wish.kind()==VillagerWishKind.NEED
                && (wish.purpose()==VillagerWishPurpose.FOOD || wish.accepted().contains(VillagerSurplusBread.WHEAT)));
        });
    }

    /** Reads the accepted physical hay placement on the server thread. */
    Optional<UUID> activeHayPlacement(ActorId actor) {
        final var order = this.orders.get(actor);
        return order != null && order.hayPlacement()
            ? Optional.ofNullable(order.pending) : Optional.empty();
    }

    private void stackHay(VillagerResidentView crafter,long tick) {
        final var target=this.haySite.apply(crafter);
        if (target.isEmpty() || !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY,crafter.actorId(),
            Optional.of(HAY)).succeeded()) return;
        final var order=new Order(crafter.actorId(),crafter.villageKey(),crafter.actorId(),HAY,0,List.of(HAY),
            VillagerWishPurpose.BUILDING,false,tick);
        this.orders.put(crafter.actorId(),order);
        this.release.accept(crafter.actorId());
        final var request=this.worldActions.submit(new WorldActionRequest(new WorldActionRequestId(UUID.randomUUID()),
            crafter.actorId(),WorldActionKind.PLACE_BLOCK,target.orElseThrow(),Optional.of(HAY),"minecraft:air",
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY,crafter.snapshot().ownerKey(),
                Set.of(WorldActionKind.PLACE_BLOCK),PURPOSE,this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            MutationConstraints.strictSingleBlock(),true,Optional.empty(),Optional.empty(),
            Optional.of(ai.epic.core.api.world.BlockSide.UP),Optional.empty()));
        this.started(order,crafter.actorId(),request.value().map(WorldActionRequestId::value),true,request.code(),
            "Crafter "+crafter.resident().identityName()+" stacks one hay bale for its village",tick);
    }

    /** Sends a keeper to put the spare bucket it carries into its village's nearest storage chest. */
    private void store(final VillagerResidentView crafter, final ItemKey item, final String what, final long currentTick) {
        final String who = "Crafter " + crafter.resident().identityName();
        final Optional<VillagerVillageFeatureCatalog.Feature> chest = this.catalog
            .features(crafter.villageKey(), VillagerVillageFeatureKind.STORAGE).stream()
            .filter(found -> found.worldId().equals(crafter.world().getUID()) && !this.catalog.passedOver(found))
            .min(Comparator.comparingDouble(found -> found.target().distanceSquared(crafter.position())));
        if (chest.isEmpty()) {
            // Said once a rest, not every check.
            this.restUntil.put(crafter.actorId(), currentTick + AFTER_FAILURE_TICKS);
            this.logger.info(who + " has no storage chest to put " + what + " in.");
            return;
        }
        final VillagerVillageFeatureCatalog.Feature found = chest.orElseThrow();
        final Order order = new Order(crafter.actorId(), crafter.villageKey(), crafter.actorId(), item, 0,
            List.of(item), VillagerWishPurpose.BUILDING, false, currentTick);
        order.storing = true;
        order.storedAt = found.x() + "," + found.y() + "," + found.z();
        this.orders.put(crafter.actorId(), order);
        this.release.accept(crafter.actorId());
        final ApiResult<ContainerTransferRequestId> submitted = this.inventory.submitContainerTransfer(new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, crafter.actorId(), VillagerWorldPositions.blockCenter(crafter.world(), found.x(), found.y(), found.z()),
            ContainerTransferDirection.DEPOSIT, item, 1,
            java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty()
        ));
        if (submitted.value().isEmpty() && "no_interaction_standpoint".equals(submitted.code())) {
            this.catalog.unreachable(found);
            this.idleGoods.retryStorage(crafter.actorId(), item);
        }
        this.started(order, crafter.actorId(), submitted.value().map(ContainerTransferRequestId::value), false, submitted.code(),
            who + " goes to store " + what + " at " + found.x() + "," + found.y() + "," + found.z(), currentTick);
        if (order.pending == null) {
            this.orders.remove(crafter.actorId());
        }
    }

    /** Whether another crafter of the village already has an order for this receiver's wish. */
    private boolean ordered(final String villageKey, final ActorId receiver, final VillagerWish wish) {
        final boolean pickaxe = VillagerCraftingRules.pickaxe(wish);
        return this.orders.values().stream().anyMatch(order -> order.villageKey.equals(villageKey)
            && (order.receiver.equals(receiver) && order.purpose == wish.purpose() && order.accepted.equals(wish.accepted())
                || pickaxe && order.storing && order.pending != null && wish.accepted().contains(order.target)))
            || (pickaxe || VillagerCraftingRules.copperUpgrade(wish)) && this.idleGoods.pending(villageKey, receiver, wish.accepted(),
                (crafter, item) -> this.choice.carries(crafter, List.of(item)));
    }

    /**
     * The wool, by colour, that the bed orders under way in a village still ask for, a crafter's own left out: no string
     * is made of it, so a bed begun before the string keeps its wool. Read from the material wishes those orders
     * published at their last step.
     */
    private Map<ItemKey, Integer> woolForBeds(final String villageKey, final ActorId crafter) {
        final Map<ItemKey, Integer> asked = new HashMap<>();
        for (Order order : this.orders.values()) {
            if (!order.villageKey.equals(villageKey) || order.crafter.equals(crafter) || !order.target.value().endsWith("_bed")) {
                continue;
            }
            for (VillagerWish wish : this.materials.getOrDefault(order.crafter, List.of())) {
                wish.accepted().stream().filter(VillagerCraftingRecipes.WOOL::contains)
                    .forEach(wool -> asked.merge(wool, wish.missing(), Integer::sum));
            }
        }
        return asked;
    }

    /** Publishes the recipe planner's actual outstanding bill for handover, storage and forestry. */
    static List<VillagerWish> materialWishes(ItemKey target, VillagerCraftingRecipes.Gather gather) {
        return gather.missing().stream().map(material -> new VillagerWish(
            VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, material.accepted(),
            material.held() + material.missing(), material.held(),
            "a crafter needs " + material.name() + " to make " + target.value()
        )).toList();
    }

    private void advance(
        final Order order,
        final VillagerResidentView crafter,
        final VillagerResidentCapture capture,
        final Map<ItemKey, Integer> carried,
        final boolean free,
        final long currentTick
    ) {
        final List<VillagerVillageFeatureCatalog.Feature> stations = this.catalog
            .features(crafter.villageKey(), VillagerVillageFeatureKind.WORKSTATION).stream()
            .filter(station -> station.worldId().equals(crafter.world().getUID()))
            .toList();
        final Optional<VillagerWorkstationBlocks.Cell> table = this.tables.table(crafter.world(), stations);
        // The village's wool is counted only for an order that lacks string its crafter's own wool does not make.
        final VillagerCraftingRecipes.Step step = VillagerCraftingRecipes.plan(order.target, order.amount, carried, table.isPresent(),
            () -> this.choice.spareWool(crafter, capture));
        final String who = "Crafter " + crafter.resident().identityName();
        switch (step) {
            case VillagerCraftingRecipes.Done done when order.forChests && HAY.equals(order.target) && !free -> {
                // Keep the bale and the village slot until ordinary work is available again.
            }
            case VillagerCraftingRecipes.Done done -> {
                this.logger.info(who + " made " + order.target.value() + "; it goes to whoever needs it.");
                if (BREAD.equals(order.target)) {
                    this.loaves.accept(crafter.villageKey(), order.amount);
                }
                if (VillagerCraftingRules.handedOver(order.purpose)) {
                    this.idleGoods.made(crafter.actorId(), order.target, currentTick, order.receiver, order.villageKey);
                }
                this.drop(crafter.actorId(), "made");
                if (order.forChests && order.target.equals(HAY)) {
                    this.stackHay(crafter,currentTick);
                }
                if(order.forChests && order.target.equals(VillagerFarmCakes.CAKE)) {
                    this.store(crafter,VillagerFarmCakes.CAKE,"cake baked from its actual ingredients",currentTick);
                }
            }
            case VillagerCraftingRecipes.Gather gather -> {
                if(order.visitorDemand!=null){this.drop(order.crafter,"actual visitor-production materials no longer cover the full bill");return;}
                final List<VillagerWish> wished = materialWishes(order.target, gather);
                if (!wished.equals(this.materials.get(order.crafter))) {
                    this.logger.info(who + " needs " + gather.missing().stream()
                        .map(material -> material.missing() + " " + material.name()).toList() + " for " + order.target.value() + ".");
                }
                this.materials.put(order.crafter, wished);
            }
            case VillagerCraftingRecipes.Craft craft when !free -> this.materials.remove(order.crafter);
            case VillagerCraftingRecipes.PlaceTable place when !free -> this.materials.remove(order.crafter);
            case VillagerCraftingRecipes.Craft craft -> {
                this.materials.remove(order.crafter);
                if (craft.atTable() && table.isEmpty()) {
                    return;
                }
                this.release.accept(order.crafter);
                final VillagerWorkstationBlocks.Cell at = table.orElse(null);
                final ApiResult<CraftRequestId> submitted = this.crafts.submit(crafter.world().getUID(),crafter.resident().identityId(),order.crafter,
                    "village",order.id,VillagerCraftDispatch.context(Map.of("village",order.villageKey,"receiver",order.receiver.value().toString(),
                        "target",order.target.value(),"amount",Integer.toString(order.amount),"accepted",order.accepted.toString(),
                        "purpose",order.purpose.name(),"want",Boolean.toString(order.want),"forChests",Boolean.toString(order.forChests),
                        "provider",crafter.snapshot().providerKey().toString(),"visitorDemand",order.visitorDemand==null?"none":order.visitorDemand.toString())),craft.recipe(),craft.crafts(),
                    craft.atTable() ? Optional.of(VillagerWorldPositions.blockCenter(crafter.world(),at.x(),at.y(),at.z())) : Optional.empty());
                final String what = who + " starts crafting " + craft.recipe().value() + " x" + craft.crafts() + (craft.atTable() ? " at the table" : "");
                this.started(order, crafter.actorId(), submitted.value().map(CraftRequestId::value), false, submitted.code(), what, currentTick);
            }
            case VillagerCraftingRecipes.PlaceTable place -> {
                this.materials.remove(order.crafter);
                final boolean available = this.capabilities.availability(order.crafter, ActorCapability.BLOCK_PLACEMENT).value()
                    .map(CapabilityAvailability::available).orElse(false);
                final Optional<VillagerWorkstationBlocks.Cell> cell = this.tables.placement(crafter.world(), stations, crafter.position());
                if (!available || cell.isEmpty()) {
                    this.refuse(order, crafter.actorId(), who + " cannot place a crafting table: "
                        + (available ? "no free face beside a workstation" : "Core's block placement is off"), currentTick);
                    return;
                }
                if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, order.crafter,
                    Optional.of(VillagerCraftingRecipes.CRAFTING_TABLE)).succeeded()) {
                    this.refuse(order, crafter.actorId(), who + " cannot take its crafting table in hand", currentTick);
                    return;
                }
                this.release.accept(order.crafter);
                final VillagerWorkstationBlocks.Cell open = cell.orElseThrow();
                final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
                    new WorldActionRequestId(UUID.randomUUID()), order.crafter, WorldActionKind.PLACE_BLOCK,
                    VillagerWorldPositions.blockCenter(crafter.world(), open.x(), open.y(), open.z()),
                    Optional.of(VillagerCraftingRecipes.CRAFTING_TABLE), "minecraft:air",
                    new WorldActionAuthorization(
                        VillagerOwnership.PLUGIN_KEY, crafter.resident().owner().ownerKey(), Set.of(WorldActionKind.PLACE_BLOCK),
                        PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)
                    ),
                    MutationConstraints.strictSingleBlock(),
                    true, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
                ));
                this.started(order, crafter.actorId(), submitted.value().map(WorldActionRequestId::value), true, submitted.code(),
                    who + " places a crafting table at " + open.x() + "," + open.y() + "," + open.z(), currentTick);
            }
        }
    }

    private void started(
        final Order order,
        final ActorId crafter,
        final Optional<UUID> request,
        final boolean placement,
        final String code,
        final String what,
        final long currentTick
    ) {
        if (request.isEmpty()) {
            this.refuse(order, crafter, what + " refused: " + code, currentTick);
            return;
        }
        this.outcomes.watch(request.orElseThrow());
        order.pending = request.orElseThrow();
        order.pendingPlacement = placement;
        order.stepTick = currentTick;
        this.logger.info(what + ".");
    }

    private void cancelHayPlacement(final Order order) {
        if (order.hayCancellationRequested) return;
        order.hayCancellationRequested = true;
        this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(order.pending));
    }

    private void endStep(final Order order, final long currentTick) {
        Optional<VillagerWorkOutcomes.Outcome> outcome = order.pendingPlacement || order.storing
            ? this.outcomes.outcome(order.pending) : this.crafts.poll(order.pending);
        final boolean timedOut = currentTick >= order.stepTick + STEP_TIMEOUT_TICKS;
        if (order.hayPlacement() && outcome.isEmpty() && (timedOut || order.hayCancellationRequested)) {
            this.cancelHayPlacement(order);
            outcome = this.worldActions.status(new WorldActionRequestId(order.pending)).value()
                .filter(status -> status.state() == WorldActionState.COMPLETED || status.state() == WorldActionState.FAILED)
                .map(status -> new VillagerWorkOutcomes.Outcome(status.state() == WorldActionState.COMPLETED, status.detailCode()));
            if (outcome.isEmpty()) return;
        }
        if (outcome.isEmpty() && !timedOut) {
            return;
        }
        if(!order.pendingPlacement && !order.storing && outcome.isEmpty()) {
            outcome=this.crafts.cancelAndPoll(order.pending);if(outcome.isEmpty()) { return; }
        }
        if(!order.pendingPlacement && !order.storing && outcome.isPresent()) { this.crafts.ack(order.pending); }
        this.outcomes.forget(order.pending);
        order.pending = null;
        if (order.hayPlacement()) this.orders.remove(order.crafter);
        if (order.storing) {
            // Stored or not, the order is over; a bucket still carried is tried again after the rest.
            this.orders.remove(order.crafter);
            if (outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
                this.stepFailures.succeeded(order.crafter);
                if (VillagerSpareBucket.BUCKET.equals(order.target)) {
                    this.spare.stored(order.villageKey, currentTick);
                    this.logger.info("The spare bucket of village " + order.villageKey + " is in its chest.");
                } else {
                    // Weapons and armour made for one resident are that resident's in the chest too (
                    // "Night guards first"): the storehouse serves them to nobody else while it wishes for them.
                    final ActorId madeFor = this.idleGoods.madeReceiver(order.crafter, order.target)
                        .filter(receiver -> VillagerMadeGearShelf.gear(order.target)).orElse(null);
                    if (madeFor != null) {
                        this.madeShelf.stored(order.villageKey, order.storedAt, order.target, madeFor);
                    }
                    this.logger.info("The " + order.target.value() + " made in village " + order.villageKey
                        + (madeFor == null ? " is in its chest for whoever needs it."
                            : " is in its chest at " + order.storedAt + ", kept for the resident it was made for."));
                }
                return;
            }
        }
        if (outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
            order.progressTick = currentTick;
            this.stepFailures.succeeded(order.crafter);
            return;
        }
        // Core's pause for server pressure is no failed step: a short rest, and the growing wait does not grow.
        final long wait = VillagerMutations.paused(outcome.map(VillagerWorkOutcomes.Outcome::code).orElse(""))
            ? VillagerMutations.PROVENANCE_RETRY_TICKS : this.stepFailures.failed(order.crafter);
        this.restUntil.put(order.crafter, currentTick + wait);
        this.logger.info("Crafter step for " + order.target.value() + " ended without success: "
            + outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out") + "; the crafter rests "
            + wait / 20L + " s.");
    }

    private void refuse(final Order order, final ActorId crafter, final String why, final long currentTick) {
        this.restUntil.put(crafter, currentTick + AFTER_FAILURE_TICKS);
        this.logger.info(why + ".");
    }

    /** Whether a resident's wishlist, when it can be read, still names an item; one that cannot be read counts as naming it. */
    private boolean wishesFor(final ActorId resident, final ItemKey item) {
        final var observed = this.residentWishes.apply(resident);
        return observed.outcome() == ApiOutcome.UNAVAILABLE
            || observed.value().orElse(List.of()).stream().anyMatch(wish -> wish.accepted().contains(item));
    }

    /** Only an observed withdrawal or a missing resident ends an order before the normal age limits. */
    private boolean stillWished(final Order order) {
        final var observed = this.residentWishes.apply(order.receiver);
        return observed.outcome() == ApiOutcome.UNAVAILABLE
            || observed.value().orElse(List.of()).stream()
                .anyMatch(wish -> wish.purpose() == order.purpose && wish.accepted().contains(order.target));
    }

    private void drop(final ActorId crafterId, final String why) {
        final Order order = this.orders.remove(crafterId);
        if (order == null) {
            return;
        }
        if (order.pending != null) {
            this.outcomes.forget(order.pending);
        }
        this.materials.remove(order.crafter);
        if (!"made".equals(why)) {
            this.logger.info("Crafting order for " + order.target.value() + " in village " + order.villageKey + " " + why + ".");
        }
    }

    /** One crafter's order: its village, for whom, what, and the step running in Core. */
    /** The metal ingots a crafter keeps for its open order, never handed to a neighbour. */
    static final Set<ItemKey> KEPT_INGOTS = Set.of(new ItemKey("minecraft:iron_ingot"), new ItemKey("minecraft:copper_ingot"),
        new ItemKey("minecraft:gold_ingot"));

    /**
     * The ingots a crafter's open order takes, which it keeps from its neighbours while it gathers the rest. Live
     * 2026-12-01 on the test server Stonefield's first naturally made iron ingot reached Faye for a shield, and 27 seconds later
     * she handed it to Shane for his: holding it, she no longer wished for it, so it counted as spare, and her order was
     * dropped for making no progress. Only ingots are kept; other ingredients stay shareable.
     *
     * @param crafter a resident
     * @return the ingots its open order takes, empty without one
     */
    Set<ItemKey> reservedInputs(final ActorId crafter) {
        final Order order = this.orders.get(crafter);
        if (order == null || order.storing) {
            return Set.of();
        }
        return VillagerRecipeBook.recipe(order.target).map(recipe -> recipe.ingredients().stream()
            .flatMap(ingredient -> ingredient.accepted().stream()).filter(KEPT_INGOTS::contains)
            .collect(java.util.stream.Collectors.toUnmodifiableSet())).orElse(Set.of());
    }

    private static final class Order {
        private final UUID id=UUID.randomUUID();
        private final ActorId crafter;
        private final String villageKey;
        private final ActorId receiver;
        private final ItemKey target;
        private final int amount;
        private final List<ItemKey> accepted;
        private final VillagerWishPurpose purpose;
        private final boolean want;
        private long progressTick;
        private long seenTick;
        private long stepTick;
        private UUID pending;
        /** Whether the pending step is the table's placement, a world action Core can cancel, rather than a craft. */
        private boolean pendingPlacement;
        /** Whether this is no order to make anything but the keeper's walk to a chest with its village's spare bucket. */
        private boolean storing;
        /** The chest a storing order walks to, as {@code x,y,z}. */
        private String storedAt;
        /** Whether this is bread baked from the village's spare wheat for its chests, which answers no resident's wish. */
        private boolean forChests;
        private boolean hayCancellationRequested;

        private boolean hayPlacement() {
            return HAY.equals(this.target) && this.amount == 0;
        }
        private boolean forFeed;
        private VillagerVisitorCrafts.Demand visitorDemand;

        private Order(
            final ActorId crafter,
            final String villageKey,
            final ActorId receiver,
            final ItemKey target,
            final int amount,
            final List<ItemKey> accepted,
            final VillagerWishPurpose purpose,
            final boolean want,
            final long currentTick
        ) {
            this.crafter = crafter;
            this.villageKey = villageKey;
            this.receiver = receiver;
            this.target = target;
            this.amount = amount;
            this.accepted = List.copyOf(accepted);
            this.purpose = purpose;
            this.want = want;
            this.progressTick = currentTick;
            this.seenTick = currentTick;
        }
    }

}
