package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.role.VillagerGuardKit;
import ai.epic.villagers.role.VillagerCraftingRecipes;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.role.VillagerRecipeBook;
import ai.epic.villagers.role.VillagerSmeltingRecipes;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Chooses the order a crafter takes, for {@link VillagerCrafting}, which keeps the orders, their steps and their
 * clocks: which resident's wish a crafter makes next ({@link #pick}), whether an order could move now, its materials
 * being in the village ({@link #movable}), and whether an order in hand gives way to another ({@link #displacedBy}).
 *
 * <p>Wishes are taken in five passes, the order of needs Minds set on 2026-11-13 (food before iron): pass 0 a need for
 * a hoe, since food waits on it; 1 a pickaxe, since stone does; 2 a {@link VillagerCrafting#FURNACE}, since what it
 * smelts may be what other orders wait on; 3 every other need; 4 a want (a stone tool for a wooden one, a guard's gear,
 * a pit shovel, door planks). A baker, or a farmer baking for a village with no baker, takes food needs only, a resident at the edge of
 * starving's first ({@link Book#atTheEdge}). A sole civilian covering both jobs may make a
 * sheltering guard's first basic sword once a meal is available and nobody is at the edge.
 * Within a pass residents are taken by actor id, but among a village's guards the night guards first
 * ({@link #nightGuardsFirst}; "Night guards first"), so its first sword and armour go to its night watch.
 * A stand-in crafter makes only
 * {@link VillagerCraftingRules#basic} items. A wish is passed over when its order was set aside lately, another
 * crafter of the village has it, or what it asks is already on its way through the hand-overs ({@link #covered}). An
 * order that made no progress, or one dropped while its materials were nowhere, is set aside here ({@link #shelve}):
 * {@link #NEED_SHELVED_TICKS} for a need and {@link #SHELVED_TICKS} for a want, so the next is tried.
 * A required pickaxe set aside for missing materials is eligible sooner when observed stock covers its next step.
 * An order that would only unpack hay into wheat or pack wheat into hay is taken when its input is in the crafter's
 * pockets or counted in its village's chests, and otherwise not at all ({@link #conversionInputHeld}). So is an order for
 * string, which is made of wool alone ("Sheep's wool can be crafted into string"); and an order that
 * lacks string plans it from wool only with that wool there ({@link Look#spareWool}), less the wool a bed order under way
 * in the village still asks for, and otherwise waits on string as before.
 * With {@code movableOnly} an order is passed over unless what its next step lacks is in the village now: carried by a
 * neighbour or in its chests, every material counting as there while a chest is not read.</p>
 *
 * <p>It reads Core's inventories, the feature catalog and the crafting tables, and asks the crafters' own state through
 * {@link Book}; each read-only decision shares its own observations across priority passes. The chest completeness
 * and ingredient queries share storage sites when a whole read leads directly to a stock count.
 * Readable chest stock can establish that an ingredient is at hand before other residents' bags are needed.
 * Copper recipe ranking also counts these chest ingredients. The crafting order still requests any
 * missing ingredients as actual inventory transfers before submitting a recipe to Core.
 * An order with materials at hand uses
 * a restricted wishlist for displacement when only hoes, pickaxes or furnaces could win. A busy baker uses
 * the host's role wishes for both the food decision and its shelter-sword exception. It reuses them when
 * checking for a recipient of spare food. A waiting crafter's observed balance supplies its own
 * contribution to the village totals in that same decision. A free baker
 * that finds no order uses those reads for its spare-food hold and its due explanation. A new order
 * remembers the first eligible waiting wish while continuing to look for the first movable one. Only the
 * shelved orders survive the decision. A held target is skipped during displacement so its other
 * requests cannot hide a different order within the same pass. Server-thread only.</p>
 */
final class VillagerOrderChoice {
    /** What each pass of {@link #pick} is called in a line. */
    static final List<String> PASS_NAMES = List.of("a hoe", "a pickaxe", "a furnace", "a need", "a want");
    /** Ticks a want whose order made no progress waits before a crafter takes it again: a day. */
    static final long SHELVED_TICKS = 24_000L;
    /**
     * Ticks a need whose order made no progress waits before a crafter takes it again, so the
     * village's other needs get their turn (live 2026-10-28: Zara's furnace waited on cobblestone
     * while the builders' wall fences waited on her).
     */
    static final long NEED_SHELVED_TICKS = 6_000L;

    /** Each receiver's item whose order was set aside, and until when, by {@code receiver|item}. */
    private final Map<String, Shelf> shelved = new HashMap<>();

    /** Server-tick expiry and whether observed ingredients can reopen this missing-material order. */
    private record Shelf(long until, boolean reopenWithMaterials) {}

    /** What the choice asks of the crafters' state. */
    interface Book {
        /** @return whether another crafter of the village already has an order for this receiver's wish */
        boolean ordered(String villageKey, ActorId receiver, VillagerWish wish);

        /** @return whether a resident bakes its village's bread without being a baker */
        boolean bakesAsFarmer(VillagerResidentView crafter, VillagerResidentCapture capture);

        /** @return whether every chest of a village was read */
        boolean chestsRead(Look look);

        /** @return whether the chests of a crafter's village hold an item */
        boolean villageHolds(VillagerResidentView crafter, ItemKey item);

        /** @return how many of an item the chests of a crafter's village hold */
        int villageCount(VillagerResidentView crafter, ItemKey item);

        /** One native contents read of all village chests when the stock owner supplies it. */
        default Optional<Map<ItemKey, Integer>> chestContents(final Look look) { return Optional.empty(); }

        /** @return whether a resident is at the edge of starving, whose bread comes first; none by default */
        default boolean atTheEdge(final ActorId actorId) {
            return false;
        }

        /**
         * @return how many of an item a village's chests keep for residents other than this receiver, made for them
         *     ({@link VillagerMadeGearShelf}); none by default
         */
        default int keptForOthers(final String villageKey, final ActorId receiver, final ItemKey item) {
            return 0;
        }

        /**
         * @return the wool, by colour, that bed orders under way in a village still ask for, a crafter's own left out,
         *     so that string is not made of it; none by default
         */
        default Map<ItemKey, Integer> woolForBeds(final String villageKey, final ActorId crafter) {
            return Map.of();
        }
    }

    /**
     * What a crafter would take as its order: whose wish, the item to make for it and how many.
     *
     * @param receiver the resident who wishes for it
     * @param wish the wish
     * @param target the item to make
     * @param amount how many to make
     */
    record Pick(VillagerResidentView receiver, VillagerWish wish, ItemKey target, int amount) {
    }

    /** Whose meal can use a busy baker when free, and why it can serve them. */
    record BakerNeed(String receiverName, String reason) {}

    private final InventoryService inventory;
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerWorkstationBlocks tables;
    private final Function<ActorId, ApiResult<List<VillagerWish>>> residentWishes;
    private Function<ActorId, ApiResult<List<VillagerWish>>> earlierCraftNeeds;
    private final java.util.function.Predicate<VillagerResidentView> villageHasStone;
    private final Book book;
    private PickaxeSupply pickaxeSupply = (giver, receiver, wish) -> false;

    /** Reads whether a carried pickaxe can serve another resident under the village exchange rules. */
    interface PickaxeSupply {
        boolean available(VillagerResidentView giver, VillagerResidentView receiver, VillagerWish wish);
    }

    /** Connects the server-thread exchange policy used during crafting decisions. */
    void pickaxeSupply(final PickaxeSupply source) {
        this.pickaxeSupply = source;
    }


    /**
     * Creates the choice.
     *
     * @param inventory Core inventory, for what residents carry
     * @param catalog the villages' features, their workstations among them
     * @param tables finds a village's crafting table
     * @param residentWishes each resident's wishlist
     * @param villageHasStone whether a crafter's village chests hold the cobblestone for a stone tool
     * @param book the crafters' own state
     */
    VillagerOrderChoice(
        final InventoryService inventory,
        final VillagerVillageFeatureCatalog catalog,
        final VillagerWorkstationBlocks tables,
        final Function<ActorId, ApiResult<List<VillagerWish>>> residentWishes,
        final java.util.function.Predicate<VillagerResidentView> villageHasStone,
        final Book book
    ) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.tables = Objects.requireNonNull(tables, "tables");
        this.residentWishes = Objects.requireNonNull(residentWishes, "residentWishes");
        this.earlierCraftNeeds = this.residentWishes;
        this.villageHasStone = Objects.requireNonNull(villageHasStone, "villageHasStone");
        this.book = Objects.requireNonNull(book, "book");
    }

    /** Supplies the same first three ranks without expanding work that can enter only a later rank. */
    void earlierCraftNeeds(final Function<ActorId, ApiResult<List<VillagerWish>>> source) {
        this.earlierCraftNeeds = Objects.requireNonNull(source);
    }

    /** Opens one synchronous order decision. Discard the look as soon as an order is taken or the baker finishes its checks. */
    Look look(final VillagerResidentView crafter, final VillagerResidentCapture capture) {
        return new Look(crafter, capture);
    }

    /** Material and wish observations belong to just this resident's current consideration. */
    final class Look {
        private final VillagerResidentView crafter;
        private final VillagerResidentCapture capture;
        private final Map<ActorId, List<VillagerWish>> wishes = new HashMap<>();
        private final Map<ActorId, Optional<Map<ItemKey, Integer>>> inventories = new HashMap<>();
        private final Map<ItemKey, Integer> itemCounts = new HashMap<>();
        private final Map<ItemKey, Boolean> itemPresence = new HashMap<>();
        private List<VillagerVillageFeatureCatalog.StorageBlock> storageSites;
        private Map<ItemKey, Integer> village;
        private Optional<Map<ItemKey, Integer>> stock;
        private Boolean chestsRead, table;
        private Integer spareWool;
        private Candidates candidates;
        private Function<ActorId, ApiResult<List<VillagerWish>>> wishSource = residentWishes;
        /** The wheat, hay and string orders this look passed over for want of their input, for the crafters' line. */
        private final List<Pick> unfunded = new java.util.ArrayList<>();

        private Look(final VillagerResidentView crafter, final VillagerResidentCapture capture) {
            this.crafter = crafter;
            this.capture = capture;
        }
        Optional<Pick> newOrder(final Map<ItemKey, Integer> carried, final long tick, final int lastPass) {
            return pick(this, carried, tick, 0, lastPass, Availability.PREFERRED);
        }

        Optional<String> spareFoodFor(final Map<ItemKey, Integer> carried, final long tick) {
            return VillagerOrderChoice.this.spareFoodFor(crafter, capture, carried, tick, this::wishes);
        }

        /** @return the wheat, hay and string orders passed over so far in this look because their input is not in the village */
        List<Pick> unfunded() {
            return List.copyOf(this.unfunded);
        }

        /**
         * The wool string may be made of besides what the crafter carries: what its village's chests are counted to hold,
         * of every colour, less what a bed order under way there still asks for of that colour ({@link Book#woolForBeds}).
         * As for wheat and hay, a neighbour's pockets and an unread chest do not count. The order choice ranks no need
         * above another of its pass, so the bed's wool is held back here and not by a rank. Read once a look, and only
         * when a plan lacks string that the crafter's own wool does not make.
         */
        private int spareWool() {
            if (this.spareWool == null) {
                final Map<ItemKey, Integer> beds = book.woolForBeds(this.crafter.villageKey(), this.crafter.actorId());
                int spare = 0;
                for (ItemKey wool : VillagerCraftingRecipes.WOOL) {
                    spare += Math.max(0, count(wool) - beds.getOrDefault(wool, 0));
                }
                this.spareWool = spare;
            }
            return this.spareWool;
        }

        private List<VillagerWish> wishes(final ActorId actor) {
            return this.wishes.computeIfAbsent(actor, id -> this.wishSource.apply(id).value().orElse(List.of()));
        }
        private Map<ItemKey, Integer> inventory(final ActorId actor) {
            return observedBag(actor).orElse(Map.of());
        }
        private Optional<Map<ItemKey,Integer>> observedBag(final ActorId actor) {
            return inventories.computeIfAbsent(actor,id -> VillagerOrderChoice.this.inventory.aggregateCounts(id).value());
        }
        private boolean carries(final ActorId actor, final List<ItemKey> accepted) {
            return accepted.stream().anyMatch(item -> inventory(actor).getOrDefault(item, 0) > 0);
        }
        private Map<ItemKey, Integer> villageInventory() {
            if (this.village == null) {
                this.village = new HashMap<>();
                for (final var view : this.capture.residents()) {
                    if (view.villageKey().equals(this.crafter.villageKey())) {
                        inventory(view.actorId()).forEach((item, amount) -> this.village.merge(item, amount, Integer::sum));
                    }
                }
            }
            return this.village;
        }
        String villageKey() {
            return this.crafter.villageKey();
        }

        /** Physical storage blocks shared by a complete availability check and its immediately following ingredient count. */
        List<VillagerVillageFeatureCatalog.StorageBlock> storageSites() {
            if (this.storageSites == null) this.storageSites = catalog.storageBlocks(villageKey());
            return this.storageSites;
        }

        private Optional<Map<ItemKey, Integer>> stock() {
            if (this.stock == null) {
                this.stock = book.chestContents(this);
                this.storageSites = null;
            }
            return this.stock;
        }
        private int count(final ItemKey item) {
            if (stock().isPresent()) { return this.stock.orElseThrow().getOrDefault(item, 0); }
            return this.itemCounts.computeIfAbsent(item, key -> book.villageCount(this.crafter, key));
        }
        private boolean holds(final ItemKey item) {
            if (stock().isPresent()) { return count(item) > 0; }
            return this.itemPresence.computeIfAbsent(item, key -> book.villageHolds(this.crafter, key));
        }
        private boolean chestsRead() {
            if (this.chestsRead == null) {
                this.chestsRead = book.chestsRead(this);
                // With unknown stock there is no ingredient count. A later partial-stock question gets its own sites.
                if (!this.chestsRead || this.stock != null) this.storageSites = null;
            }
            return this.chestsRead;
        }
        private boolean table() {
            if (this.table == null) {
                final var stations = catalog.features(this.crafter.villageKey(), VillagerVillageFeatureKind.WORKSTATION).stream()
                    .filter(station -> station.worldId().equals(this.crafter.world().getUID())).toList();
                this.table = tables.table(this.crafter.world(), stations).isPresent();
            }
            return this.table;
        }
        private Candidates candidates() {
            if (this.candidates == null) {
                final boolean baker = VillagerCraftingRules.BAKER_ROLE.equals(this.crafter.professionId())
                    || book.bakesAsFarmer(this.crafter, this.capture);
                final var byId = this.capture.residents().stream().filter(v -> v.villageKey().equals(this.crafter.villageKey()))
                    .sorted(Comparator.comparing((VillagerResidentView v) -> !(baker && book.atTheEdge(v.actorId())))
                        .thenComparing(v -> v.actorId().toString())).toList();
                // A baker takes food needs only, the edge first: its order of receivers stays as it is.
                final var neighbours = baker ? byId : nightGuardsFirst(byId);
                final var otherCrafters = neighbours.stream().filter(v -> VillagerCraftingRules.CRAFTER_ROLES.contains(v.professionId())
                    && !v.actorId().equals(this.crafter.actorId())).map(VillagerResidentView::actorId).toList();
                this.candidates = new Candidates(neighbours, otherCrafters, baker,
                    !baker && !VillagerCraftingRules.CRAFTER_ROLES.contains(this.crafter.professionId()),
                    !baker && villageHasStone.test(this.crafter));
            }
            return this.candidates;
        }
    }

    /**
     * Puts a village's night guards before its day guards among the receivers a crafter looks at, each guard's place in
     * the list going to the next guard in that order and everyone else keeping its own ("Night guards
     * first": "Gear made for a guard is handed to that guard, and a village's first sets go to its night guards, so a
     * night watch starts as soon as one is equipped."). Live 2026-11-29 on the test server: neither village had a night watch,
     * since a night guard without sword and armour keeps civilian hours and gear was ordered for
     * guards in the order of their actor ids. Only the order among guards changes.
     */
    static List<VillagerResidentView> nightGuardsFirst(final List<VillagerResidentView> receivers) {
        final var guards = receivers.stream().filter(v -> VillagerRolePolicyCatalog.isGuardRole(v.professionId()))
            .sorted(Comparator.comparing((VillagerResidentView v) ->
                v.resident().scheduleKind() != ai.epic.villagers.api.VillagerScheduleKind.NIGHT_GUARD)).iterator();
        return receivers.stream().map(v -> VillagerRolePolicyCatalog.isGuardRole(v.professionId()) ? guards.next() : v).toList();
    }

    /** Original order of potential receivers and crafters for this resident's decision. */
    private record Candidates(List<VillagerResidentView> neighbours, List<ActorId> otherCrafters,
                              boolean baker, boolean standIn, boolean stone) {}

    /** Availability of the current order and the reason a different eligible order would displace it. */
    record Reconsideration(boolean atHand, Optional<String> reason) {}

    /** Reads the maker's current unreserved balance for its own plan and the same decision's village totals. */
    Reconsideration reconsider(final ItemKey target, final int amount, final boolean want,
                               final VillagerResidentView crafter, final VillagerResidentCapture capture, final long tick) {
        final var look = new Look(crafter, capture);
        final var held = inventory.aggregateCounts(crafter.actorId()).value();
        // A failed opening read still uses the empty fallback. Let a later village read retry that body.
        if (held.isPresent()) look.inventories.put(crafter.actorId(), held);
        return compareOrders(target, amount, want, held.orElse(Map.of()), tick, look);
    }

    Reconsideration reconsider(final ItemKey target, final int amount, final boolean want,
                               final VillagerResidentView crafter, final VillagerResidentCapture capture,
                               final Map<ItemKey, Integer> carried, final long tick) {
        return compareOrders(target, amount, want, carried, tick, new Look(crafter, capture));
    }

    private Reconsideration compareOrders(final ItemKey target, final int amount, final boolean want,
                                          final Map<ItemKey, Integer> carried, final long tick, final Look look) {
        final boolean atHand = movable(target, amount, carried, look);
        return new Reconsideration(atHand, displacedBy(target, want, atHand, carried, tick, look));
    }

    /**
     * The pass of {@link #pick} an order in hand belongs to.
     *
     * @param target what the order makes
     * @param want whether it is for a want
     * @return 0 to 4
     */
    static int rank(final ItemKey target, final boolean want) {
        return want ? 4 : target.value().endsWith("_hoe") ? 0 : target.value().endsWith("_pickaxe") ? 1
            : VillagerCrafting.FURNACE.equals(target) ? 2 : 3;
    }

    /**
     * Whether an order in hand that waits on materials gives way, and to what. It gives way to an order that comes
     * before it, or, when its own materials are nowhere in the village, to any order whose materials are (an ingot's
     * raw ore counts as that ingot, which a smelter makes from it); one whose
     * materials are at hand gives way only to an earlier one whose materials are too; and never to one for the same
     * item, which would be the same order again (live 2026-11-11 in Hollowmead: an order dropped and taken again every
     * check). Only an order this crafter would take now displaces it.
     *
     * @param target what the order in hand makes
     * @param want whether it is for a want
     * @param atHand whether its own materials are in the village now ({@link #movable})
     * @param crafter the crafter
     * @param capture the residents now
     * @param held what the crafter carries now
     * @param currentTick server tick
     * @return why it gives way, for the line, empty when it is kept
     */
    Optional<String> displacedBy(
        final ItemKey target, final boolean want, final boolean atHand, final VillagerResidentView crafter,
        final VillagerResidentCapture capture, final Map<ItemKey, Integer> held, final long currentTick
    ) {
        return displacedBy(target, want, atHand, held, currentTick, new Look(crafter, capture));
    }

    private Optional<String> displacedBy(final ItemKey target, final boolean want, final boolean atHand,
                                         final Map<ItemKey, Integer> held, final long currentTick, final Look look) {
        final int rank = rank(target, want);
        if (atHand && rank <= 3) {
            // Only strictly earlier ranks can displace it. No wish has been read while checking materials.
            look.wishSource = this.earlierCraftNeeds;
        }
        for (int pass = 0; pass <= 4; pass++) {
            if (pass >= rank && atHand) {
                break;
            }
            final Optional<Pick> found = this.pick(look, held, currentTick, pass, pass,
                pass >= rank || atHand ? Availability.REQUIRED : Availability.ANY, Optional.of(target));
            if (found.isPresent()) {
                return Optional.of(pass < rank ? PASS_NAMES.get(pass) + " comes first"
                    : "its materials are not in the village, and those for " + found.orElseThrow().target().value() + " are");
            }
        }
        return Optional.empty();
    }

    /**
     * Finds the order a crafter would take now among the passes given (see the class notes).
     *
     * @param crafter the crafter
     * @param capture the residents now
     * @param carried what the crafter carries
     * @param currentTick server tick
     * @param firstPass the first pass looked at
     * @param lastPass the last pass looked at
     * @param movableOnly whether an order that could not move now is passed over
     * @return the first order found, empty when none
     */
    Optional<Pick> pick(
        final VillagerResidentView crafter,
        final VillagerResidentCapture capture,
        final Map<ItemKey, Integer> carried,
        final long currentTick,
        final int firstPass,
        final int lastPass,
        final boolean movableOnly
    ) {
        return pick(new Look(crafter, capture), carried, currentTick, firstPass, lastPass,
            movableOnly ? Availability.REQUIRED : Availability.ANY);
    }

    /** Chooses the first movable order, or the first eligible waiting order if none can move. */
    Optional<Pick> newOrder(VillagerResidentView crafter, VillagerResidentCapture capture,
                            Map<ItemKey, Integer> carried, long tick, int lastPass) {
        return new Look(crafter, capture).newOrder(carried, tick, lastPass);
    }

    /** Evaluates one receiver's exact requested item through the same read-only selection passes. */
    String requestedChoice(VillagerResidentView crafter, VillagerResidentView receiver, ItemKey item,
                           VillagerResidentCapture capture, Map<ItemKey, Integer> carried, long tick, int lastPass) {
        final Look look = new Look(crafter, capture);
        look.wishSource = actor -> {
            if (!actor.equals(receiver.actorId())) return ApiResult.success(List.of());
            var observed = residentWishes.apply(actor);
            return observed.value().map(wishes -> ApiResult.success(wishes.stream()
                .filter(wish -> wish.accepted().contains(item)).toList())).orElse(observed);
        };
        var eligible = pick(look, carried, tick, 0, lastPass, Availability.ANY);
        return eligible.map(pick -> "requested_choice=" + pick.target().value() + " requested_at_hand="
            + movable(pick.target(), carried.getOrDefault(pick.target(), 0) + pick.amount(), carried, look)
            + " storage_complete=" + look.chestsRead()).orElse("requested_choice=none");
    }

    /** Computes an unassigned pen's wood shortage from the same eligibility, recipe and stock reads. */
    Optional<VillagerLogWaits.Demand> penLogShortage(VillagerResidentView crafter, VillagerResidentCapture capture,
            Function<ActorId, List<VillagerWish>> penWishes, long tick) {
        var look = new Look(crafter, capture);
        var owned = look.observedBag(crafter.actorId());
        if (owned.isEmpty()) return Optional.empty();
        var carried = owned.orElseThrow();
        look.wishSource = actor -> ApiResult.success(penWishes.apply(actor));
        return pick(look, carried, tick, 3, 3, Availability.PEN_LOG_SHORTAGE)
            .flatMap(order -> penLogShortage(order, carried, look));
    }

    private Optional<VillagerLogWaits.Demand> penLogShortage(Pick order, Map<ItemKey, Integer> carried, Look look) {
        if (!look.chestsRead()) return Optional.empty();
        var target = order.target();
        var plan = VillagerCraftingRecipes.plan(target, carried.getOrDefault(target, 0) + order.amount(), carried, look.table(), look::spareWool);
        if (!(plan instanceof VillagerCraftingRecipes.Gather gather)) return Optional.empty();
        var shortage = VillagerCrafting.materialWishes(target, gather).stream()
            .filter(wish -> !atHand(look, carried, wish.accepted(), wish.missing(), false)).toList();
        return VillagerLogWaits.Demand.from(target, shortage);
    }

    /** Checks for a movable order before looking for a recipient of food the same baker already carries. */
    Optional<BakerNeed> busyBakerNeed(final VillagerResidentView baker, final VillagerResidentCapture capture,
                                      final Map<ItemKey, Integer> carried, final long tick,
                                      final Function<ActorId, ApiResult<List<VillagerWish>>> wishes) {
        final Look look = new Look(baker, capture);
        look.wishSource = wishes;
        final var pick = this.pick(look, carried, tick, 0, 3, Availability.REQUIRED);
        if (pick.isPresent()) {
            return pick.filter(order -> order.wish().purpose() == VillagerWishPurpose.FOOD)
                .map(order -> new BakerNeed(order.receiver().resident().identityName(), "the village's wheat is at hand"));
        }
        return look.spareFoodFor(carried, tick)
            .map(receiver -> new BakerNeed(receiver, "the baker carries food to spare for it"));
    }

    /** How the current caller treats otherwise eligible orders without available materials. */
    private enum Availability { ANY, REQUIRED, PREFERRED, PEN_LOG_SHORTAGE }

    private Optional<Pick> pick(final Look look, final Map<ItemKey, Integer> carried, final long currentTick,
                                final int firstPass, final int lastPass, final Availability availability) {
        return pick(look, carried, currentTick, firstPass, lastPass, availability, Optional.empty());
    }

    private Optional<Pick> pick(final Look look, final Map<ItemKey, Integer> carried, final long currentTick,
                                final int firstPass, final int lastPass, final Availability availability,
                                final Optional<ItemKey> heldTarget) {
        Pick waiting = null;
        final var candidates = look.candidates();
        final var crafter = look.crafter;
        final var neighbours = candidates.neighbours();
        final boolean baker = candidates.baker(), standIn = candidates.standIn(), stone = candidates.stone();
        for (int pass = firstPass; pass <= lastPass; pass++) {
            if (pass == 3 && availability != Availability.PEN_LOG_SHORTAGE && baker && !VillagerCraftingRules.CRAFTER_ROLES.contains(crafter.professionId())) {
                var sword = shelterSword(look, carried, currentTick);
                if (sword.filter(pick -> heldTarget.filter(pick.target()::equals).isEmpty()).isPresent()) return sword;
            }
            final VillagerWishKind kind = pass < 4 ? VillagerWishKind.NEED : VillagerWishKind.WANT;
            for (VillagerResidentView receiver : neighbours) {
                for (VillagerWish wish : look.wishes(receiver.actorId())) {
                    if (wish.kind() != kind || pass == 0 && !VillagerCraftingRules.hoe(wish) || pass == 1 && !VillagerCraftingRules.pickaxe(wish)
                        || pass == 2 && !wish.accepted().contains(VillagerCrafting.FURNACE)
                        || !VillagerCraftingRules.orderable(wish, stone, standIn) || (wish.purpose() == VillagerWishPurpose.FOOD) != baker
                        || this.book.ordered(crafter.villageKey(), receiver.actorId(), wish)
                        || this.covered(look, receiver, wish, carried, candidates.otherCrafters())) {
                        continue;
                    }
                    final boolean door = VillagerNeedsPolicy.doorBlocks(wish);
                    final Optional<ItemKey> target = (door ? this.doorPlanks(look, neighbours, carried,
                            Math.min(VillagerCrafting.MAXIMUM_AMOUNT, this.doorBlocksMissing(look, neighbours)))
                        : targetWithCopperStock(wish.accepted(), carried, look, standIn))
                        .filter(item -> VillagerCraftingRules.hasUpgradeMaterial(wish, item, stone))
                        .filter(item -> !standIn || VillagerCraftingRules.basic(item))
                        .filter(item -> heldTarget.filter(item::equals).isEmpty());
                    if (target.isPresent()
                        && (!VillagerCraftingRules.handedOver(wish.purpose()) || !look.carries(receiver.actorId(), wish.accepted()))) {
                        // A baker bakes a loaf at a time, so three wheat start it (live 2026-10-27: bakers
                        // waited for twelve while residents starved).
                        final Pick found = new Pick(receiver, wish, target.orElseThrow(),
                            baker ? 1 : Math.min(VillagerCrafting.MAXIMUM_AMOUNT, door ? this.doorBlocksMissing(look, neighbours) : wish.missing()));
                        if (!this.conversionInputHeld(found, carried, look)) {
                            look.unfunded.add(found);
                            continue;
                        }
                        if (this.shelved(receiver.actorId(), wish, currentTick)
                            && !this.reopenedPickaxe(found, carried, look)) {
                            continue;
                        }
                        if (availability == Availability.PEN_LOG_SHORTAGE) {
                            if (penLogShortage(found, carried, look).isPresent()) return Optional.of(found);
                            continue;
                        }
                        if (availability == Availability.ANY || this.movable(found.target(), carried.getOrDefault(found.target(), 0) + found.amount(),
                            carried, look)) {
                            return Optional.of(found);
                        }
                        if (availability == Availability.PREFERRED && waiting == null) waiting = found;
                    }
                }
            }
        }
        return Optional.ofNullable(waiting);
    }

    /**
     * A village's last civilian can be both its emergency baker and its elected tool maker.
     * One genuine, movable first sword wakes the sheltering guard for the usual hand-over.
     * A prepared meal buys that single order time. A starvation-edge resident keeps food priority.
     */
    private Optional<Pick> shelterSword(Look look, Map<ItemKey,Integer> carried, long tick) {
        var neighbours = look.candidates().neighbours();
        if (VillagerGuardKit.armed(carried) || neighbours.size() < 2
                || neighbours.stream().anyMatch(v -> !v.actorId().equals(look.crafter.actorId())
                    && !VillagerRolePolicyCatalog.isGuardRole(v.professionId()))
                || !VillagerCraftingRules.standInCrafter(look.crafter,look.capture)
                || neighbours.stream().anyMatch(v -> book.atTheEdge(v.actorId()))) return Optional.empty();

        for (var guard : neighbours) {
            if (guard.phase() != VillagerDailyPhase.SLEEPING || !VillagerRolePolicyCatalog.isGuardRole(guard.professionId())) continue;
            var bag = look.observedBag(guard.actorId());
            if (bag.isEmpty() || VillagerGuardKit.armed(bag.get())) continue;
            for (var wish : look.wishes(guard.actorId())) {
                if (wish.kind() != VillagerWishKind.NEED || wish.purpose() != VillagerWishPurpose.WEAPON
                        || wish.held() != 0 || !VillagerGuardKit.SWORDS.containsAll(wish.accepted())
                        || shelved(guard.actorId(),wish,tick) || book.ordered(guard.villageKey(),guard.actorId(),wish)
                        || covered(look,guard,wish,carried,look.candidates().otherCrafters())) continue;
                var basic = wish.accepted().stream().filter(VillagerCraftingRules::basic).toList();
                var target = VillagerCraftingRecipes.target(basic,carried);
                if (target.isEmpty() || !movable(target.get(),1,carried,look)) continue;
                boolean readyMeal = VillagerNeedsPolicy.spareFood(VillagerCraftingRules.BAKER_ROLE,carried) > 0
                    || VillagerNeedsPolicy.FOODS.stream().anyMatch(item -> bag.get().getOrDefault(item,0) > 0)
                    || look.stock().map(stock -> VillagerNeedsPolicy.FOODS.stream().anyMatch(item -> stock.getOrDefault(item,0) > 0))
                        .orElseGet(() -> VillagerNeedsPolicy.FOODS.stream().anyMatch(item -> look.count(item) > 0));
                if (readyMeal) return Optional.of(new Pick(guard,wish,target.get(),1));
            }
        }
        return Optional.empty();
    }

    /** Checks a funded copper option without changing other recipe priorities. */
    private Optional<ItemKey> targetWithCopperStock(
        final List<ItemKey> accepted, final Map<ItemKey, Integer> carried, final Look look, final boolean standIn
    ) {
        final var usual = VillagerCraftingRecipes.target(accepted, carried);
        final var copper = accepted.stream().filter(item -> item.value().startsWith("minecraft:copper_"))
            .filter(item -> !standIn || VillagerCraftingRules.basic(item))
            .map(VillagerRecipeBook::recipe).flatMap(Optional::stream).findFirst();
        if (copper.isEmpty() || usual.filter(item -> !item.value().startsWith("minecraft:wooden_")
            && !item.value().startsWith("minecraft:leather_") && VillagerCraftingRecipes.canSupplyOne(item, carried)).isPresent()) {
            return usual;
        }
        final var recipe = copper.orElseThrow();
        final Map<ItemKey, Integer> atHand = new HashMap<>(carried);
        recipe.ingredients().stream().flatMap(ingredient -> ingredient.accepted().stream()).distinct()
            .forEach(item -> atHand.merge(item, look.count(item), Integer::sum));
        return VillagerCraftingRecipes.canSupplyOne(recipe.result(), atHand) ? Optional.of(recipe.result()) : usual;
    }

    /**
     * Whether making an item, up to an amount carried, could go on now: what its next step lacks, if anything, is in the
     * village.
     *
     * @param target the item
     * @param amount how many the crafter is to carry when done
     * @param crafter the crafter
     * @param capture the residents now
     * @param carried what the crafter carries
     * @return whether its next step lacks nothing the village does not have
     */
    boolean movable(
        final ItemKey target, final int amount, final VillagerResidentView crafter, final VillagerResidentCapture capture,
        final Map<ItemKey, Integer> carried
    ) {
        return movable(target, amount, carried, new Look(crafter, capture));
    }

    private boolean movable(final ItemKey target, final int amount, final Map<ItemKey, Integer> carried, final Look look) {
        return movable(target, amount, carried, look, false);
    }

    private boolean movable(final ItemKey target, final int amount, final Map<ItemKey, Integer> carried, final Look look,
                            final boolean requireObservedStock) {
        return !(VillagerCraftingRecipes.plan(target, amount, carried, look.table(), look::spareWool) instanceof VillagerCraftingRecipes.Gather gather)
            || gather.missing().stream().allMatch(material ->
                this.atHand(look, carried, material.accepted(), material.missing(), requireObservedStock));
    }

    /**
     * Whether an order that only turns hay bales into wheat, or wheat into hay bales, has its input in the village
     * now: in the crafter's own pockets, or counted in its chests. Each form is the other's only recipe, so an order
     * taken without the input asks for it as a need, another crafter takes that need as the opposite order, and the
     * two go round (live 2026-11-29 on the test server: "wheat for Frederick ... needs [3 hay bales]", "Willa takes hay_block
     * for Faye ... needs [27 wheat]", "Morgan takes wheat for Faye"; 56 of 123 orders, none made). A neighbour's
     * pockets and an unread chest do not count: only stock that is seen funds the order. With none, no order is
     * taken and the need waits for wheat from the fields. An order for string is judged the same way by its wool, its
     * only recipe ("Sheep's wool can be crafted into string"): taken without wool, it would ask for
     * wool nobody has while the string it was for is still gathered and traded. Any other order is not judged here.
     */
    private boolean conversionInputHeld(final Pick pick, final Map<ItemKey, Integer> carried, final Look look) {
        final boolean string = VillagerCraftingRecipes.STRING.equals(pick.target());
        final ItemKey input = VillagerCraftingRecipes.storageConversionInput(pick.target()).orElse(null);
        if (input == null && !string || !(VillagerCraftingRecipes.plan(pick.target(), carried.getOrDefault(pick.target(), 0) + pick.amount(),
            carried, look.table(), look::spareWool) instanceof VillagerCraftingRecipes.Gather gather)) {
            return true;
        }
        if (string) {
            return gather.missing().stream().filter(material -> material.accepted().equals(VillagerCraftingRecipes.WOOL))
                .allMatch(material -> look.spareWool() >= material.missing());
        }
        return gather.missing().stream().filter(material -> material.accepted().contains(input))
            .allMatch(material -> look.count(input) >= material.missing());
    }

    /**
     * The wool a crafter's village holds for string besides what the crafter carries ({@link Look#spareWool}), for the
     * plan of an order in hand, so that it takes the same step the choice judged it by.
     */
    int spareWool(final VillagerResidentView crafter, final VillagerResidentCapture capture) {
        return new Look(crafter, capture).spareWool();
    }

    private boolean reopenedPickaxe(final Pick pick, final Map<ItemKey, Integer> carried, final Look look) {
        final VillagerWish wish = pick.wish();
        if (wish.kind() != VillagerWishKind.NEED || !VillagerCraftingRules.pickaxe(wish)) return false;
        final var receiver = pick.receiver().actorId();
        return wish.accepted().stream().map(item -> this.shelved.get(receiver + "|" + item.value()))
            .filter(Objects::nonNull).allMatch(Shelf::reopenWithMaterials)
            && movable(pick.target(), carried.getOrDefault(pick.target(), 0) + pick.amount(), carried, look, true);
    }

    /**
     * Whether a resident carries an item now, read from Core, since its wishlist may lag a hand-over.
     *
     * @param actorId the resident
     * @param items the items, any of which counts
     * @return whether it carries one
     */
    boolean carries(final ActorId actorId, final List<ItemKey> items) {
        final Map<ItemKey, Integer> held = inventoryCounts(actorId);
        return items.stream().anyMatch(item -> held.getOrDefault(item, 0) > 0);
    }

    private Map<ItemKey, Integer> inventoryCounts(final ActorId actorId) {
        return this.inventory.aggregateCounts(actorId).value().orElse(Map.of());
    }

    /**
     * Whether a material a crafter lacks is in its village now: its neighbours carry, and its chests hold, at least
     * as many of the accepted items as it misses. While a chest of the village is not read the answer is yes: an
     * order is not called stuck on a count that leaves chests out.
     */
    private boolean atHand(final Look look, final Map<ItemKey, Integer> carried, final List<ItemKey> accepted, final int missing,
                           final boolean requireObservedStock) {
        final boolean chestsRead = look.chestsRead();
        if (!chestsRead && !requireObservedStock) { return true; }
        long found = 0;
        if (chestsRead) {
            for (ItemKey item : accepted) {
                found += look.count(item);
            }
        }
        if (found >= missing) return true;
        final var village = look.villageInventory();
        for (ItemKey item : accepted) {
            found += Math.max(0, village.getOrDefault(item, 0) - carried.getOrDefault(item, 0));
        }
        if (found >= missing) return true;
        // An ingot's raw ore in the village is an ingot a smelter makes one for one (live 2026-12-03 on the test server: Firholt's
        // shears order gave way every time as "its materials are not in the village" beside 9 raw iron in its chests, and its
        // need for the ingots went with it before any smelter took it).
        for (ItemKey item : accepted) {
            if (!item.value().endsWith("_ingot")) {
                continue;
            }
            for (ItemKey raw : VillagerSmeltingRecipes.recipe(item).map(VillagerSmeltingRecipes.Recipe::input).orElse(List.of())) {
                found += (chestsRead ? look.count(raw) : 0) + Math.max(0, village.getOrDefault(raw, 0) - carried.getOrDefault(raw, 0));
            }
        }
        return found >= missing;
    }

    /**
     * The planks to make for residents' door blocks (residents shut their doors with
     * planks made from the foresters' logs), of a wood the village holds enough logs of for the order
     * (villagers-review on bafcce5: since a thing of one wood takes that wood's log only, the first wood with any log
     * could leave an order of sixteen planks waiting on logs of that wood nobody has): the first kind whose logs the
     * crafter carries enough of, else one its village holds enough of, the crafter, its neighbours and its chests
     * together, else the one the village holds most of, else one its chests are said to hold. Empty when the village has
     * no log at all: nothing is ordered, and doors fall back to dirt.
     *
     * @param blocks how many door blocks the order makes
     */
    private Optional<ItemKey> doorPlanks(
        final Look look, final List<VillagerResidentView> neighbours, final Map<ItemKey, Integer> carried,
        final int blocks
    ) {
        final int logsNeeded = Math.max(1, (blocks + 3) / 4);
        final Map<ItemKey, Integer> held = look.villageInventory();
        final Map<ItemKey, Integer> own = new HashMap<>();
        final Map<ItemKey, Integer> village = new HashMap<>();
        for (ItemKey plank : VillagerRecipeBook.planks()) {
            final List<ItemKey> logs = VillagerRecipeBook.recipe(plank).orElseThrow().ingredients().getFirst().accepted();
            own.put(plank, logs.stream().mapToInt(log -> carried.getOrDefault(log, 0)).sum());
            village.put(plank, logs.stream().mapToInt(log -> held.getOrDefault(log, 0) + look.count(log)).sum()
                + (neighbours.stream().anyMatch(view -> view.actorId().equals(look.crafter.actorId())) ? 0 : own.get(plank)));
        }
        final List<ItemKey> planks = VillagerRecipeBook.planks();
        return planks.stream().filter(plank -> own.get(plank) >= logsNeeded).findFirst()
            .or(() -> planks.stream().filter(plank -> village.get(plank) >= logsNeeded).findFirst())
            .or(() -> planks.stream().filter(plank -> village.get(plank) > 0)
                .max(java.util.Comparator.comparingInt((ItemKey plank) -> village.get(plank))))
            // Chests said to hold a log whose count is not known.
            .or(() -> planks.stream().filter(plank -> VillagerRecipeBook.recipe(plank).orElseThrow().ingredients().getFirst().accepted()
                .stream().anyMatch(log -> look.holds(log))).findFirst());
    }

    /** How many door blocks the village's residents still miss, all together: one order makes them all. */
    private int doorBlocksMissing(final Look look, final List<VillagerResidentView> neighbours) {
        return neighbours.stream()
            .flatMap(view -> look.wishes(view.actorId()).stream())
            .filter(VillagerNeedsPolicy::doorBlocks).mapToInt(VillagerWish::missing).sum();
    }

    /** Whether what this crafter or another carries already goes to the wish through the hand-overs. */
    private boolean covered(
        final Look look, final VillagerResidentView receiver, final VillagerWish wish,
        final Map<ItemKey, Integer> carried, final List<ActorId> otherCrafters
    ) {
        if (wish.purpose() == VillagerWishPurpose.FOOD) {
            // A baker gives away what it bakes beyond the food it keeps for itself.
            return spareFoodCovers(wish, carried);
        }
        if (VillagerNeedsPolicy.doorBlocks(wish)) {
            // Covered once the crafter holds the planks beyond the two door blocks it keeps itself; the
            // dirt or log in its own pockets is no reason to make none.
            final int doorBlocks = VillagerNeedsPolicy.BARRICADE_BLOCKS.stream().mapToInt(item -> carried.getOrDefault(item, 0)).sum();
            final int planks = VillagerRecipeBook.planks().stream().mapToInt(item -> carried.getOrDefault(item, 0)).sum();
            return Math.min(planks, doorBlocks - VillagerNeedsPolicy.BARRICADE_BLOCKS_WANTED) >= wish.missing();
        }
        if (VillagerCraftingRules.pickaxe(wish)) {
            return wish.accepted().stream().anyMatch(item -> look.count(item) > 0)
                || look.carries(receiver.actorId(), wish.accepted())
                || look.candidates().neighbours().stream()
                    .filter(giver -> !giver.actorId().equals(receiver.actorId()))
                    .filter(giver -> look.carries(giver.actorId(), wish.accepted()))
                    .anyMatch(giver -> this.pickaxeSupply.available(giver, receiver, wish));
        }
        return wish.accepted().stream().anyMatch(item -> carried.getOrDefault(item, 0) > 0)
            // One lying in the village's chests is fetched from there (the storehouse serves it); none is made beside it.
            // But one the chest keeps for another resident, made for that one, is not this receiver's to fetch.
            || VillagerCraftingRules.handedOver(wish.purpose())
                && wish.accepted().stream().anyMatch(item -> look.count(item)
                    > this.book.keptForOthers(receiver.villageKey(), receiver.actorId(), item))
            // Another crafter that made it hands it over (live 2026-10-27: a second crafter made the same pickaxe again).
            || VillagerCraftingRules.handedOver(wish.purpose()) && otherCrafters.stream().anyMatch(other -> look.carries(other, wish.accepted()));
    }

    private static boolean spareFoodCovers(final VillagerWish wish, final Map<ItemKey, Integer> carried) {
        return VillagerNeedsPolicy.spareFood(VillagerCraftingRules.BAKER_ROLE, carried) >= wish.missing();
    }

    /**
     * Sets an order's item aside for its receiver, so no crafter takes it again until its time is out.
     *
     * @param receiver the resident it was for
     * @param target what it made
     * @param want whether it was a want, set aside {@link #SHELVED_TICKS}, else a need, {@link #NEED_SHELVED_TICKS}
     * @param currentTick server tick
     */
    void shelve(final ActorId receiver, final ItemKey target, final boolean want, final long currentTick) {
        shelve(receiver, target, want, currentTick, false);
    }

    /** A missing-material displacement may reopen an essential pickaxe when stock arrives. */
    void shelve(final ActorId receiver, final ItemKey target, final boolean want, final long currentTick,
                 final boolean reopenWithMaterials) {
        this.shelved.put(receiver + "|" + target.value(),
            new Shelf(currentTick + (want ? SHELVED_TICKS : NEED_SHELVED_TICKS), reopenWithMaterials));
    }

    /** Forgets every order set aside. */
    void clearShelved() {
        this.shelved.clear();
    }

    /**
     * Says why a baker takes no order for its village's food needs, for its idle line (live 2026-11-15: the 775 village
     * held 228 wheat while four residents carried two food each, and no bread order was taken in thirty minutes).
     *
     * @return what stops each food need, empty when no resident of its village has one
     */
    Optional<String> whyNoBread(final Look look, final Map<ItemKey, Integer> carried, final long currentTick) {
        final var crafter = look.crafter;
        final var capture = look.capture;
        final List<String> reasons = new java.util.ArrayList<>();
        for (VillagerResidentView receiver : capture.residents()) {
            if (!receiver.villageKey().equals(crafter.villageKey())) {
                continue;
            }
            for (VillagerWish wish : look.wishes(receiver.actorId())) {
                if (wish.kind() != VillagerWishKind.NEED || wish.purpose() != VillagerWishPurpose.FOOD) {
                    continue;
                }
                final String who = receiver.resident().identityName();
                final Optional<ItemKey> target = VillagerCraftingRecipes.target(wish.accepted(), carried);
                reasons.add(who + ": " + (this.shelved(receiver.actorId(), wish, currentTick) ? "set aside after an order made no progress"
                    : this.book.ordered(crafter.villageKey(), receiver.actorId(), wish) ? "another order serves it"
                    : spareFoodCovers(wish, carried) ? "the baker's own spare food covers it"
                    : target.isEmpty() ? "nothing it accepts can be baked (" + wish.accepted() + ")"
                    : !this.movable(target.orElseThrow(), carried.getOrDefault(target.orElseThrow(), 0) + 1, crafter, capture, carried)
                        ? "what " + target.orElseThrow().value() + " needs is not at hand" : "it could be taken"));
            }
        }
        return reasons.isEmpty() ? Optional.empty() : Optional.of(String.join("; ", reasons));
    }

    /**
     * Names a resident of the crafter's village whose food need the crafter's own spare food covers, so that no bread order
     * is taken for it and the hand-overs are to give it, from a free baker ({@code VillagerBakersOwed}).
     *
     * @return the first such resident's name, empty for none
     */
    private Optional<String> spareFoodFor(final VillagerResidentView crafter, final VillagerResidentCapture capture,
        final Map<ItemKey, Integer> carried, final long currentTick, final Function<ActorId, List<VillagerWish>> wishes) {
        for (VillagerResidentView receiver : capture.residents()) {
            if (!receiver.villageKey().equals(crafter.villageKey()) || receiver.actorId().equals(crafter.actorId())) {
                continue;
            }
            for (VillagerWish wish : wishes.apply(receiver.actorId())) {
                if (wish.kind() == VillagerWishKind.NEED && wish.purpose() == VillagerWishPurpose.FOOD
                    && !this.shelved(receiver.actorId(), wish, currentTick) && spareFoodCovers(wish, carried)) {
                    return Optional.of(receiver.resident().identityName());
                }
            }
        }
        return Optional.empty();
    }

    /** Whether an order for this receiver's wish made no progress lately, so its item waits. */
    private boolean shelved(final ActorId receiver, final VillagerWish wish, final long currentTick) {
        this.shelved.values().removeIf(shelf -> shelf.until() <= currentTick);
        return wish.accepted().stream().anyMatch(item -> this.shelved.containsKey(receiver + "|" + item.value()));
    }
}
