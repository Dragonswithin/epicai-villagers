package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerCraftOffer;
import ai.epic.villagers.api.VillagerCraftTerms;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerTradeQuote;
import ai.epic.villagers.economy.VillagerTradeValues;
import ai.epic.villagers.role.VillagerCraftingRecipes;
import ai.epic.villagers.role.VillagerRecipeBook;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * What a crafter makes to a player's order, from what, and at what price (Villagers API 3.5, {@code CRAFT_TO_ORDER}):
 * the one rule behind {@code craftOffer}, {@code craftQuote} and the judging of a submission, and the materials the
 * runner fetches when it starts.
 *
 * <p>Who ({@link #makes}): a resident of {@link VillagerCraftingRules#CRAFTER_ROLES} makes every item of
 * {@link VillagerRecipeBook} but bread, the stand-in crafter of a village without one only
 * {@link VillagerCraftingRules#basic} items, and a baker bread alone; anyone else is {@code not_a_crafter}. Its village
 * comes first ({@link VillagerCrafting#villageFirst}): an order of its village in hand ({@code crafter_has_order}) or a
 * hoe, pickaxe or furnace it would make now ({@code village_needs_first}) takes no player's order; another need it would
 * make now leaves the village's store closed to one, so an order from the player's materials and what the crafter's
 * pockets hold beyond that waiting order's own bill ({@link #waiting}) is still taken ({@link #STORE_FOR_VILLAGE}); and an
 * item whose recipe needs a crafting table is made only where its village has one within the height band
 * ({@code no_table}).</p>
 *
 * <p>From what ({@link #judge}): the item's raw bill ({@link VillagerCraftingRecipes#plan} from nothing carried). Lines of
 * the player's that the bill names, up to what it takes, are the player's materials, handed over first; the rest of
 * what the player gives is payment. What the crafter's pockets and the player's materials together do not cover comes
 * from its village's store, from what the store spares ({@link VillagerStoreStock}), the most-held kind first; short of
 * that, {@code materials_short}.</p>
 *
 * <p>At what price: the item made is valued at Core's worth and the crafter's own-make factor, asked at its shrewdness,
 * and everything the player gives counts toward it at Core's worth, its materials too
 * ({@link VillagerTradeAppraiser.Source#ORDER}). Deterministic for the same pockets, store and values. Server-thread
 * only; reads Core inventory and the village's chests.</p>
 */
final class VillagerCraftOrders {
    /** Unavailable code of a resident that makes nothing to order. */
    static final String NOT_A_CRAFTER = "not_a_crafter";
    /** Refusal code of an item the crafter does not make. */
    static final String NOT_MADE_HERE = "not_made_here";
    /** Refusal code of an order whose materials are not to be had. */
    static final String MATERIALS_SHORT = "materials_short";
    /** Refusal and unavailable code of a table-made item in a village with no crafting table in reach. */
    static final String NO_TABLE = "no_table";
    /**
     * What {@link VillageFirst} says while only a need of its village other than a hoe, pickaxe or furnace waits: the
     * crafter takes a player's order whose materials need nothing of its village's store, and refuses one that does with
     * {@code village_needs_first}.
     */
    static final String STORE_FOR_VILLAGE = "store_for_village";
    /** Rough ticks of the walk to the table and back to the player. */
    static final int WALK_TICKS = 600;
    /** Rough ticks of one craft, or one trip to the chests. */
    static final int STEP_TICKS = 300;
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");

    /** Why a crafter makes nothing to order now: its village's order in hand, or a need of its village it would take. */
    @FunctionalInterface
    interface VillageFirst {
        Optional<String> of(VillagerResidentView crafter, VillagerResidentCapture capture, long currentTick);
    }

    /** The order of its village a crafter would take now, whose materials in its pockets are not a player's. */
    @FunctionalInterface
    interface Waiting {
        Optional<ExchangeLine> of(VillagerResidentView crafter, VillagerResidentCapture capture, long currentTick);
    }

    private Waiting waiting = (crafter, capture, tick) -> Optional.empty();

    /**
     * @param order the order of its village a crafter would take now ({@link VillagerCrafting#waitingOrder}): while one
     *     waits, its materials in the crafter's pockets are kept for it (villagers-review on c1dbb5c5)
     */
    void waiting(final Waiting order) {
        this.waiting = Objects.requireNonNull(order, "order");
    }

    /**
     * What the crafter's pockets hold for a player's order: all of it, or, while an order of its village waits, what is
     * beyond that order's raw bill, each material counted against every kind it accepts.
     */
    private Map<ItemKey, Integer> pockets(final VillagerResidentView crafter, final VillagerResidentCapture capture, final long currentTick,
        final boolean storeClosed) {
        final Map<ItemKey, Integer> pockets = new HashMap<>(this.carried.apply(crafter.actorId()));
        if (storeClosed) {
            this.waiting.of(crafter, capture, currentTick).ifPresent(order -> {
                for (VillagerCraftingRecipes.Material material : materials(order.item(), order.amount())) {
                    int left = material.missing();
                    for (ItemKey kind : material.accepted()) {
                        final int take = Math.min(left, pockets.getOrDefault(kind, 0));
                        if (take > 0) {
                            pockets.merge(kind, -take, Integer::sum);
                            left -= take;
                        }
                    }
                }
            });
            pockets.values().removeIf(count -> count <= 0);
        }
        return pockets;
    }

    private final VillagerStoreStock store;
    private final Function<ActorId, Map<ItemKey, Integer>> carried;
    private final Function<VillagerResidentView, Optional<ai.epic.core.api.WorldPosition>> table;
    private final VillageFirst villageFirst;
    private final VillagerTradeAppraiser appraiser;

    /**
     * @param store what a village's chests spare
     * @param carried what a resident carries, from Core
     * @param table the crafting table of a resident's village within the height band, if any
     * @param villageFirst why a crafter's village comes first now ({@link VillagerCrafting#villageFirst})
     * @param appraiser prices the order
     */
    VillagerCraftOrders(
        final VillagerStoreStock store,
        final Function<ActorId, Map<ItemKey, Integer>> carried,
        final Function<VillagerResidentView, Optional<ai.epic.core.api.WorldPosition>> table,
        final VillageFirst villageFirst,
        final VillagerTradeAppraiser appraiser
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.carried = Objects.requireNonNull(carried, "carried");
        this.table = Objects.requireNonNull(table, "table");
        this.villageFirst = Objects.requireNonNull(villageFirst, "villageFirst");
        this.appraiser = Objects.requireNonNull(appraiser, "appraiser");
    }

    /**
     * What a resident makes to order now.
     *
     * @param crafter the resident
     * @param capture the residents now
     * @param currentTick server tick
     * @return the items, or why none
     */
    Makes makes(final VillagerResidentView crafter, final VillagerResidentCapture capture, final long currentTick) {
        final boolean baker = VillagerCraftingRules.BAKER_ROLE.equals(crafter.professionId());
        final boolean crafterRole = VillagerCraftingRules.CRAFTER_ROLES.contains(crafter.professionId()) && !baker;
        final boolean standIn = !crafterRole && !baker && VillagerCraftingRules.standInCrafter(crafter, capture);
        if (!baker && !crafterRole && !standIn) {
            return new Makes(List.of(), Optional.of(NOT_A_CRAFTER), false);
        }
        final Optional<String> first = this.villageFirst.of(crafter, capture, currentTick);
        final boolean storeClosed = first.filter(STORE_FOR_VILLAGE::equals).isPresent();
        if (first.isPresent() && !storeClosed) {
            return new Makes(List.of(), first, false);
        }
        final boolean tableNear = this.table.apply(crafter).isPresent();
        final List<ItemKey> items = VillagerRecipeBook.items().stream()
            .filter(item -> baker == item.equals(BREAD))
            .filter(item -> !standIn || VillagerCraftingRules.basic(item))
            .filter(item -> tableNear || !VillagerRecipeBook.recipe(item).orElseThrow().table())
            .toList();
        return items.isEmpty() ? new Makes(List.of(), Optional.of(NO_TABLE), false) : new Makes(items, Optional.empty(), storeClosed);
    }

    /**
     * Judges an order: whether this crafter makes it now, from what, and whether the player pays enough.
     *
     * @param crafter the resident
     * @param identityId its character
     * @param playerId the player
     * @param capture the residents now
     * @param made the item and how many
     * @param playerGives what the player gives
     * @param shrewdness the crafter's shrewdness
     * @param toward how the crafter stands toward the player (API 3.8)
     * @param currentTick server tick
     * @return the quote, its refusal one of this owner's codes, a {@link #makes} code or the appraiser's; and the plan
     */
    Judged judge(
        final VillagerResidentView crafter, final UUID identityId, final UUID playerId, final VillagerResidentCapture capture,
        final ExchangeLine made, final List<ExchangeLine> playerGives, final double shrewdness, final VillagerStandings.Toward toward,
        final long currentTick
    ) {
        final VillagerTradeQuote priced = this.appraiser.quote(crafter.actorId(), identityId, playerId, currentTick,
            new VillagerTradeAppraiser.Trader(crafter.professionId(), Map.of(made.item(), made.amount()), 0, shrewdness,
                VillagerTradeAppraiser.Source.ORDER, toward),
            List.of(made), playerGives);
        final Makes makes = this.makes(crafter, capture, currentTick);
        final Optional<String> refusal;
        Optional<Plan> plan = Optional.empty();
        if (makes.unavailable().isPresent()) {
            refusal = makes.unavailable();
        } else if (!makes.items().contains(made.item())) {
            refusal = Optional.of(VillagerRecipeBook.recipe(made.item()).map(recipe -> recipe.table() && this.table.apply(crafter).isEmpty())
                .orElse(false) ? NO_TABLE : NOT_MADE_HERE);
        } else {
            final Split split = split(made, playerGives);
            final Map<ItemKey, Integer> pockets = this.pockets(crafter, capture, currentTick, makes.storeClosed());
            plan = this.storeLines(crafter, capture, made, pockets, split.materials())
                .map(fromStore -> new Plan(made, split.materials(), split.payment(), fromStore));
            refusal = plan.isEmpty() ? Optional.of(MATERIALS_SHORT)
                // A need of its village waits: the village's store is not for a player's order now.
                : makes.storeClosed() && !plan.orElseThrow().fromStore().isEmpty() ? Optional.of("village_needs_first")
                : priced.refusal();
        }
        if (refusal.equals(priced.refusal())) {
            return new Judged(priced, plan);
        }
        return new Judged(new VillagerTradeQuote(priced.actorId(), priced.identityId(), priced.playerId(), priced.quotedTick(),
            priced.residentLines(), priced.playerLines(), priced.gives(), priced.gets(), priced.ask(), false, refusal,
            Optional.empty(), Optional.empty(), priced.spare()), Optional.empty());
    }

    /**
     * What the crafter's village's store must give for an order, beyond what the crafter carries and the player's
     * materials: for each raw material still lacking, the kinds the store spares most of first.
     *
     * @param crafter the resident
     * @param capture the residents now
     * @param made the item and how many
     * @param pockets what the crafter carries
     * @param materials the player's materials, carried by the crafter or to be
     * @return the store's lines, possibly none; empty when the store cannot cover them
     */
    Optional<List<ExchangeLine>> storeLines(
        final VillagerResidentView crafter, final VillagerResidentCapture capture, final ExchangeLine made,
        final Map<ItemKey, Integer> pockets, final List<ExchangeLine> materials
    ) {
        final Map<ItemKey, Integer> stock = new HashMap<>(pockets);
        materials.forEach(line -> stock.merge(line.item(), line.amount(), Integer::sum));
        final int target = pockets.getOrDefault(made.item(), 0) + made.amount();
        final VillagerCraftingRecipes.Step step = VillagerCraftingRecipes.plan(made.item(), target, stock, true);
        if (!(step instanceof VillagerCraftingRecipes.Gather gather)) {
            return Optional.of(List.of());
        }
        final VillagerStoreStock.Reading reading = this.store.read(crafter, capture);
        if (reading.refusal().isPresent()) {
            return Optional.empty();
        }
        final Map<ItemKey, Integer> spare = new HashMap<>(reading.spare());
        final Map<ItemKey, Integer> taken = new LinkedHashMap<>();
        for (VillagerCraftingRecipes.Material material : gather.missing()) {
            int left = material.missing();
            final List<ItemKey> kinds = material.accepted().stream()
                .sorted(Comparator.comparingInt((ItemKey item) -> -spare.getOrDefault(item, 0))).toList();
            for (ItemKey kind : kinds) {
                final int take = Math.min(left, spare.getOrDefault(kind, 0));
                if (take > 0) {
                    taken.merge(kind, take, Integer::sum);
                    spare.merge(kind, -take, Integer::sum);
                    left -= take;
                }
            }
            if (left > 0) {
                return Optional.empty();
            }
        }
        final List<ExchangeLine> lines = taken.entrySet().stream().map(entry -> new ExchangeLine(entry.getKey(), entry.getValue())).toList();
        if (lines.size() > VillagerRequestAction.MAX_LINES || VillagerStoreStock.pools(lines, reading.village().orElseThrow()).isPresent()) {
            return Optional.empty();
        }
        return Optional.of(lines);
    }

    /**
     * What a crafter would make to order now, priced in one currency.
     *
     * @param crafter the resident
     * @param identityId its character
     * @param capture the residents now
     * @param currency the item to price in
     * @param shrewdness the crafter's shrewdness
     * @param toward how the crafter stands toward the player (API 3.8)
     * @param currentTick server tick
     * @return the offer, or empty when Core's economy cannot be read or does not price the currency
     */
    Optional<VillagerCraftOffer> offer(
        final VillagerResidentView crafter, final UUID identityId, final VillagerResidentCapture capture, final ItemKey currency,
        final double shrewdness, final VillagerStandings.Toward toward, final long currentTick
    ) {
        final Optional<VillagerTradeValues.Valuation> valuation = this.appraiser.valuation();
        if (valuation.isEmpty() || !valuation.orElseThrow().priced(currency)) {
            return Optional.empty();
        }
        final VillagerTradeValues.Valuation v = valuation.orElseThrow();
        final Makes makes = this.makes(crafter, capture, currentTick);
        if (makes.unavailable().isPresent()) {
            return Optional.of(new VillagerCraftOffer(crafter.actorId(), identityId, currency, List.of(), makes.unavailable()));
        }
        final Map<ItemKey, Integer> pockets = this.pockets(crafter, capture, currentTick, makes.storeClosed());
        final VillagerTradeAppraiser.Trader order = new VillagerTradeAppraiser.Trader(crafter.professionId(), Map.of(), 0, shrewdness,
            VillagerTradeAppraiser.Source.ORDER, toward);
        final double one = this.appraiser.receivedWorth(v, order, List.of(new ExchangeLine(currency, 1)));
        final List<VillagerCraftTerms> terms = new ArrayList<>();
        for (ItemKey item : makes.items()) {
            final int yield = VillagerRecipeBook.recipe(item).orElseThrow().yield();
            final double askPerLot = this.appraiser.givenWorth(v, order, new ExchangeLine(item, yield)) * this.appraiser.askFactor(v, order);
            if (askPerLot <= 0.0D || one <= 0.0D) {
                continue;
            }
            final int lots = Math.max(1, Math.min(VillagerRequestAction.MAX_MADE / yield, (int) Math.floor(one / askPerLot)));
            final int items = askPerLot <= one ? lots * yield : yield;
            final int currencyAmount = askPerLot <= one ? 1 : (int) Math.ceil(askPerLot / one - 1.0E-9D);
            final int available = this.available(crafter, capture, item, yield, pockets);
            if (available < 1) {
                continue;
            }
            final List<ExchangeLine> bill = bill(item, items);
            terms.add(new VillagerCraftTerms(item, items, currencyAmount, available, bill, estimate(item, bill)));
        }
        return Optional.of(new VillagerCraftOffer(crafter.actorId(), identityId, currency, terms, Optional.empty()));
    }

    /** The most of an item, in whole lots up to a stack, the crafter's pockets and its village's store cover. */
    private int available(
        final VillagerResidentView crafter, final VillagerResidentCapture capture, final ItemKey item, final int yield,
        final Map<ItemKey, Integer> pockets
    ) {
        int low = 0;
        int high = VillagerRequestAction.MAX_MADE / yield;
        while (low < high) {
            final int mid = (low + high + 1) / 2;
            if (this.storeLines(crafter, capture, new ExchangeLine(item, mid * yield), pockets, List.of()).isPresent()) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return low * yield;
    }

    /**
     * The raw materials an amount of an item takes from nothing carried, each named by its first accepted item.
     *
     * @param item an item with a recipe
     * @param amount how many
     * @return the bill
     */
    static List<ExchangeLine> bill(final ItemKey item, final int amount) {
        return materials(item, amount).stream()
            .map(material -> new ExchangeLine(material.accepted().getFirst(), material.missing()))
            .toList();
    }

    /**
     * Splits what the player gives into its materials (lines the item's bill names, up to what the bill takes) and its
     * payment (the rest).
     *
     * @param made the item and how many
     * @param playerGives what the player gives
     * @return the split
     */
    static Split split(final ExchangeLine made, final List<ExchangeLine> playerGives) {
        final List<VillagerCraftingRecipes.Material> bill = materials(made.item(), made.amount());
        final Map<Integer, Integer> open = new HashMap<>();
        for (int index = 0; index < bill.size(); index++) {
            open.put(index, bill.get(index).missing());
        }
        final List<ExchangeLine> materials = new ArrayList<>();
        final List<ExchangeLine> payment = new ArrayList<>();
        for (ExchangeLine line : playerGives) {
            int left = line.amount();
            for (int index = 0; index < bill.size() && left > 0; index++) {
                if (bill.get(index).accepted().contains(line.item())) {
                    final int used = Math.min(left, open.get(index));
                    open.merge(index, -used, Integer::sum);
                    left -= used;
                }
            }
            if (line.amount() - left > 0) {
                materials.add(new ExchangeLine(line.item(), line.amount() - left));
            }
            if (left > 0) {
                payment.add(new ExchangeLine(line.item(), left));
            }
        }
        return new Split(List.copyOf(materials), List.copyOf(payment));
    }

    /** Rough ticks an order takes: the walk, each recipe of its chain, and a trip to the chests. */
    private static int estimate(final ItemKey item, final List<ExchangeLine> bill) {
        final VillagerRecipeBook.Recipe recipe = VillagerRecipeBook.recipe(item).orElseThrow();
        int steps = 1;
        steps += bill.stream().anyMatch(line -> line.item().value().endsWith("_log")) ? 1 : 0;
        steps += recipe.ingredients().stream().anyMatch(ingredient -> ingredient.accepted().contains(new ItemKey("minecraft:stick"))) ? 1 : 0;
        return WALK_TICKS + STEP_TICKS * (steps + 1);
    }

    private static List<VillagerCraftingRecipes.Material> materials(final ItemKey item, final int amount) {
        return VillagerCraftingRecipes.plan(item, amount, Map.of(), true) instanceof VillagerCraftingRecipes.Gather gather
            ? gather.missing() : List.of();
    }

    /**
     * What a resident makes to order now.
     *
     * @param items the items, by key
     * @param unavailable why none, or empty
     */
    /**
     * @param items what it makes to order now
     * @param unavailable why it makes nothing, if so
     * @param storeClosed whether a need of its village waits, so an order drawing on the village's store is refused
     */
    record Makes(List<ItemKey> items, Optional<String> unavailable, boolean storeClosed) {
    }

    /**
     * What the player gives, split.
     *
     * @param materials the raw materials of the bill, handed over first
     * @param payment the rest, given in the delivery exchange
     */
    record Split(List<ExchangeLine> materials, List<ExchangeLine> payment) {
    }

    /**
     * An order judged acceptable, as the runner carries it out.
     *
     * @param made the item and how many
     * @param materials the player's materials, handed over first
     * @param payment what the player gives in the delivery exchange
     * @param fromStore what the village's store gives
     */
    record Plan(ExchangeLine made, List<ExchangeLine> materials, List<ExchangeLine> payment, List<ExchangeLine> fromStore) {
    }

    /**
     * A judged order.
     *
     * @param quote the quote, refused with the order's own code where one applies
     * @param plan the plan when the order is acceptable
     */
    record Judged(VillagerTradeQuote quote, Optional<Plan> plan) {
    }

    /** @return a refusal for the policy from a judged order, or empty when it is acceptable */
    static Optional<VillagerRequestPolicy.Refusal> refusal(final Judged judged) {
        return judged.quote().refusal().map(code -> new VillagerRequestPolicy.Refusal(
            code.equals(NOT_A_CRAFTER) || code.equals(NOT_MADE_HERE) ? ApiOutcome.INVALID
                : code.equals(VillagerTradeValues.UNAVAILABLE) ? ApiOutcome.UNAVAILABLE : ApiOutcome.CONFLICT,
            code, "The crafter does not take this order now: " + code + "."));
    }
}
