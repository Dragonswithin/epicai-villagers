package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerDisposition;
import ai.epic.villagers.api.VillagerDispositions;
import ai.epic.villagers.api.VillagerQuoteLine;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Works out what two residents could trade, for {@link VillagerNeighbourTrades}, which decides who meets whom and
 * runs the trade.
 *
 * <p>{@link #side} reads one resident as a trader now: what it carries (Core's inventory), what it spares beyond
 * its work, its role's food and what it holds for work under way ({@link VillagerTradeAppraiser#spare}), its
 * wishlist with needs first, and its dispositions. It keeps back what its own current needs want of an item, as a
 * hand-over does ({@code VillagerGifts}): what it was handed or fetched for its own need is not sold
 * or paid away again. {@link #offer} is what a seller would sell a buyer for one wish:
 * the first accepted good with an affordable lot, choosing its largest such lot by
 * {@link VillagerNeighbourDealRule}, paid in what the seller itself wishes for, else emeralds, else anything the
 * buyer spares.</p>
 *
 * <p>Hunger ("A starving villager should value food over emeralds or other items in a trade or deal"): a
 * hungry resident (food at six or less, or at the edge) spares no food and values food it buys above its worth
 * ({@link VillagerTradeAppraiser.Hunger#PAYS_FOR_FOOD}; a deal between residents moves no value in Core's economy); it
 * pays for food from all it carries but what its food work needs ({@link VillagerNeedsPolicy#spareForFood}); and a
 * resident of a village with anyone hungry ranks its food wishes before every other.</p>
 *
 * <p>One {@link #candidateSides} search reads each side once and each resident's home village's hunger
 * once. The following meeting uses fresh {@link #side} reads. All reads run on the server thread.</p>
 */
final class VillagerNeighbourOffers {
    private final InventoryService inventory;
    private final Function<ActorId, ApiResult<List<VillagerWish>>> wishes;
    private final Function<ActorId, Set<ItemKey>> reserved;
    private final Function<UUID, VillagerDispositions> dispositions;
    private final VillagerTradeAppraiser appraiser;
    private final VillagerNeighbourDealRule rule;

    /**
     * One resident as a trader.
     *
     * @param trader what it carries and how shrewd it is, for the appraiser
     * @param generosity its generosity
     * @param spare what it carries beyond its work and its role's food, not held for work under way nor kept by one
     *     of its own current needs, priced
     * @param wishes its wishlist, needs first, food first in a village with anyone hungry
     * @param identity its character, for how it stands toward the other side
     * @param spareForFood what it may pay for food when hungry, by {@link VillagerNeedsPolicy#spareForFood}; its spare when not
     */
    record Side(VillagerTradeAppraiser.Trader trader, double generosity, List<VillagerQuoteLine> spare, List<VillagerWish> wishes,
        java.util.UUID identity, List<VillagerQuoteLine> spareForFood) {
    }

    /** Whether a resident is hungry, and whether anyone of a village is; nobody until the host says. */
    private java.util.function.Predicate<ActorId> hungry = actorId -> false;
    private java.util.function.Predicate<String> villageHungry = village -> false;

    /**
     * @param hungry whether a resident is hungry now
     * @param villageHungry whether anyone of a village is hungry now
     */
    void hungry(final java.util.function.Predicate<ActorId> hungry, final java.util.function.Predicate<String> villageHungry) {
        this.hungry = java.util.Objects.requireNonNull(hungry, "hungry");
        this.villageHungry = java.util.Objects.requireNonNull(villageHungry, "villageHungry");
    }

    /** Whom each character likes and dislikes, which scales each side's ask toward the other (API 3.8); nobody until set. */
    private VillagerStandings standings = VillagerStandings.NONE;

    /** @param standings whom each character likes and dislikes */
    void standings(final VillagerStandings standings) {
        this.standings = java.util.Objects.requireNonNull(standings, "standings");
    }

    /**
     * What a seller would sell a buyer.
     *
     * @param goods the lot
     * @param payment the item it is paid in
     * @param terms the price and whether it is a deal
     */
    record Offer(ExchangeLine goods, ItemKey payment, VillagerNeighbourDealRule.Terms terms) {
    }

    /**
     * Creates the owner.
     *
     * @param inventory Core inventory, for what each carries
     * @param wishes each resident's wishlist
     * @param reserved items a resident holds for its own work under way, never sold or paid
     * @param dispositions each character's dispositions, by identity
     * @param appraiser what things are worth
     */
    VillagerNeighbourOffers(
        final InventoryService inventory,
        final Function<ActorId, ApiResult<List<VillagerWish>>> wishes,
        final Function<ActorId, Set<ItemKey>> reserved,
        final Function<UUID, VillagerDispositions> dispositions,
        final VillagerTradeAppraiser appraiser
    ) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.wishes = Objects.requireNonNull(wishes, "wishes");
        this.reserved = Objects.requireNonNull(reserved, "reserved");
        this.dispositions = Objects.requireNonNull(dispositions, "dispositions");
        this.appraiser = Objects.requireNonNull(appraiser, "appraiser");
        this.rule = new VillagerNeighbourDealRule(appraiser);
    }

    /**
     * Quotes spare goods in the wish's accepted order, looking for the largest affordable lot
     * of each good before trying the next one. Returns the first refusal when no terms agree
     * and an empty result when there are no goods and payment to price.
     */
    Optional<Offer> offer(final Side seller, final Side buyer, final VillagerWish wish) {
        if (seller.identity() != null && buyer.identity() != null) {
            return this.offer(new Side(seller.trader().toward(this.standings.towardResident(seller.identity(), buyer.identity())),
                    seller.generosity(), seller.spare(), seller.wishes(), null, seller.spareForFood()),
                new Side(buyer.trader().toward(this.standings.towardResident(buyer.identity(), seller.identity())),
                    buyer.generosity(), buyer.spare(), buyer.wishes(), null, buyer.spareForFood()), wish);
        }
        final List<VillagerQuoteLine> goods = wish.accepted().stream()
            .flatMap(item -> seller.spare.stream().filter(line -> line.item().equals(item) && line.worth() > 0.0D))
            .toList();
        Offer firstRefusal = null;
        for (VillagerQuoteLine line : goods) {
            final List<VillagerQuoteLine> payments = this.payments(seller, buyer, wish, line.item());
            final int most = Math.min(wish.missing(), line.amount());
            for (int amount = most; amount >= 1; amount--) {
                final ExchangeLine lot = new ExchangeLine(line.item(), amount);
                for (VillagerQuoteLine payment : payments) {
                    final VillagerNeighbourDealRule.Terms terms =
                        this.rule.terms(seller.trader, seller.generosity, buyer.trader, lot, payment.item(), payment.amount());
                    final Offer offer = new Offer(lot, payment.item(), terms);
                    if (terms.deal()) {
                        return Optional.of(offer);
                    }
                    if (firstRefusal == null) {
                        firstRefusal = offer;
                    }
                }
            }
        }
        return Optional.ofNullable(firstRefusal);
    }

    Set<ItemKey> spareItems(VillagerResidentView view) {
        return this.side(view).spare().stream().map(VillagerQuoteLine::item).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** Prospective affordability only; it is neither stock, a promised price nor an executable offer. */
    record Production(int amount, ItemKey payment, VillagerNeighbourDealRule.Terms terms) {
        Production {Objects.requireNonNull(payment);Objects.requireNonNull(terms);if(amount<1||amount>VillagerCrafting.MAXIMUM_AMOUNT||!terms.deal()){throw new IllegalArgumentException("bounded affordable prospective lot required");}}
    }

    Optional<Production> production(VillagerResidentView producer, VillagerResidentView visitor,
                                    VillagerWish wish, ItemKey target, int maximum) {
        Side seller = this.side(producer), buyer = this.side(visitor);
        seller = new Side(seller.trader().toward(this.standings.towardResident(seller.identity(),buyer.identity())),
            seller.generosity(),seller.spare(),seller.wishes(),seller.identity(),seller.spareForFood());
        buyer = new Side(buyer.trader().toward(this.standings.towardResident(buyer.identity(),seller.identity())),
            buyer.generosity(),buyer.spare(),buyer.wishes(),buyer.identity(),buyer.spareForFood());
        // Ordinary deal arithmetic can value a future output without adding it to carried/spare stock.
        for (int amount = Math.min(maximum,wish.missing()); amount >= 1; amount--) {
            for (var payment : this.payments(seller,buyer,wish,target)) {
                var terms = this.rule.terms(seller.trader(),seller.generosity(),buyer.trader(),
                    new ExchangeLine(target,amount),payment.item(),payment.amount());
                if (terms.deal()) { return Optional.of(new Production(amount,payment.item(),terms)); }
            }
        }
        return Optional.empty();
    }

    private List<VillagerQuoteLine> payments(Side seller,Side buyer,VillagerWish wish,ItemKey goods) {
        final Set<ItemKey> sellerWants = new HashSet<>();
        seller.wishes.forEach(found -> sellerWants.addAll(found.accepted()));
        final boolean forFood = buyer.trader().hunger() != VillagerTradeAppraiser.Hunger.FED
            && VillagerNeedsPolicy.FOODS.contains(goods);
        return (forFood ? buyer.spareForFood : buyer.spare).stream()
            .filter(line -> line.worth() > 0.0D && !wish.accepted().contains(line.item()))
            .sorted(Comparator.<VillagerQuoteLine>comparingInt(line -> sellerWants.contains(line.item()) ? 0
                : line.item().equals(VillagerNeighbourTrades.EMERALD) ? 1 : 2).thenComparing(line -> line.item().value()))
            .toList();
    }

    /**
     * A spare line less what the resident's own needs keep of its item, by the arithmetic of {@code VillagerGifts}: every
     * need that accepts the item keeps what it wants, counted against what is carried now, so a wishlist that lags a
     * delivery keeps back no more than the need itself. A line's worth is its amount times one price, so a shorter
     * line is worth its share.
     *
     * @return the line, a shorter one, or none when its needs keep all the resident carries of the item
     */
    private static Optional<VillagerQuoteLine> lessOwnNeeds(
        final VillagerQuoteLine line, final Map<ItemKey, Integer> carried, final List<VillagerWish> wished
    ) {
        final int kept = wished.stream().filter(wish -> wish.kind() == VillagerWishKind.NEED && wish.accepted().contains(line.item()))
            .mapToInt(VillagerWish::wanted).sum();
        final int left = Math.min(line.amount(), carried.getOrDefault(line.item(), 0) - kept);
        return left < 1 ? Optional.empty() : left == line.amount() ? Optional.of(line)
            : Optional.of(new VillagerQuoteLine(line.item(), left, line.worth() * left / line.amount(), line.basis(), line.refusal()));
    }

    /** One resident as a trader: what it carries, spares beyond its work and wishes for, and its dispositions. */
    Side side(final VillagerResidentView view) {
        return this.side(view, this.villageHungry);
    }

    /** A single candidate search, discarded before its walk or any subsequent meeting. */
    Function<VillagerResidentView, Side> candidateSides() {
        final Map<String, Boolean> homeHunger = new HashMap<>();
        final Predicate<String> foodFirst = home -> homeHunger.computeIfAbsent(home, this.villageHungry::test);
        final Map<ActorId, Side> observed = new HashMap<>();
        return view -> observed.computeIfAbsent(view.actorId(), actor -> this.side(view, foodFirst));
    }

    private Side side(final VillagerResidentView view, final Predicate<String> hungerAtHome) {
        final Map<ItemKey, Integer> carried = this.inventory.aggregateCounts(view.actorId()).value().orElse(Map.of());
        final VillagerDispositions character = this.dispositions.apply(view.resident().identityId());
        final int food = VillagerNeedsPolicy.FOODS.stream().mapToInt(item -> carried.getOrDefault(item, 0)).sum();
        // Between neighbours a resident keeps the food its role wants to keep, as a hand-over does.
        final boolean hungryNow = this.hungry.test(view.actorId());
        final VillagerTradeAppraiser.Trader trader = new VillagerTradeAppraiser.Trader(view.professionId(), carried,
            food - VillagerNeedsPolicy.spareFood(view.professionId(), carried), character.value(VillagerDisposition.SHREWDNESS))
            .hungry(hungryNow ? VillagerTradeAppraiser.Hunger.PAYS_FOR_FOOD : VillagerTradeAppraiser.Hunger.FED);
        final Set<ItemKey> held = this.reserved.apply(view.actorId());
        final List<VillagerWish> wished = new ArrayList<>(this.wishes.apply(view.actorId()).value().orElse(List.of()));
        final boolean foodFirst = hungerAtHome.test(view.villageKey());
        wished.sort(Comparator.comparing(wish -> foodFirst && wish.purpose() == ai.epic.villagers.api.VillagerWishPurpose.FOOD ? -1
            : wish.kind() == VillagerWishKind.NEED ? 0 : 1));
        // Nor what its own current needs want of an item, which a hand-over keeps back too. Live 2026-11-29 on the test server: a
        // guard fetched four wheat from the chest for his own spare straw bed and sold them seventeen minutes later.
        // What a hungry resident pays for food is not narrowed so (food comes before other items).
        final List<VillagerQuoteLine> spare = this.appraiser.spare(trader).stream()
            .filter(line -> !held.contains(line.item()))
            .flatMap(line -> lessOwnNeeds(line, carried, wished).stream()).toList();
        final List<VillagerQuoteLine> forFood = !hungryNow ? spare : this.appraiser.spareForFood(trader).stream()
            .filter(line -> !held.contains(line.item())).toList();
        return new Side(trader, character.value(VillagerDisposition.GENEROSITY), spare, List.copyOf(wished),
            view.resident().identityId(), forFood);
    }
}
