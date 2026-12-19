package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerDisposition;
import ai.epic.villagers.api.VillagerPriceList;
import ai.epic.villagers.api.VillagerPriceTerms;
import ai.epic.villagers.api.VillagerQuoteBasis;
import ai.epic.villagers.api.VillagerQuoteLine;
import ai.epic.villagers.api.VillagerTradeQuote;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.economy.VillagerTradeTerms;
import ai.epic.villagers.economy.VillagerTradeValues;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * How a resident prices an exchange with a player (Villagers API 2.11): the one rule behind
 * {@code VillagerRequestService.quote}, {@code prices} and the {@code price_too_low} refusal of a
 * {@code TRADE} request, as pure functions of the resident's role, what it carries (Core's aggregate
 * counts), the food it keeps back and its {@link VillagerDisposition#SHREWDNESS}.
 *
 * <p>Worths are Core's values per item ({@link VillagerTradeValues}, Core's abstract unit, one diamond at base; the maintainer,
 * 2026-11-13: Core owns what things are worth and every factor, consumers decide every trade). Each public call reads one
 * {@link VillagerTradeValues.Valuation} and uses it throughout. A line the resident gives is worth Core's value, the
 * own-make factor of it when its role makes the item ({@link #catalogRoles} against {@code VillagerItemMakers}); a line
 * it receives is worth Core's value, raised by the need or want factor for the amount that fills one of its wishes
 * ({@link VillagerNeedsPolicy#wishes}, and the village needs it buys for, {@link Trader#villageNeeds}: the logs of a village
 * with no forester; needs first; lines asked together share each wish's missing amount); an item
 * Core's catalog does not price is worth nothing either way. The factors are {@link VillagerTradeTerms}, read from
 * Core's settings. The resident takes the exchange when it can give every line ({@link VillagerRequestPolicy#spares},
 * the same rule as a {@code GIVE}) and what it receives is worth at least its ask,
 * {@link VillagerTradeTerms#askFactor} times what it gives. Counters and price terms round in the resident's favour.
 * {@link VillagerNeighbourDealRule} prices a trade between two residents from {@link #givenWorth} and
 * {@link #receivedWorth}. A sale from a village's store (API 3.4) is priced by the same rule with the store as the trader
 * ({@link Source#STORE}): it gives what {@link VillagerStoreStock} says its chests spare ({@code store_short} beyond
 * that), at the selling resident's shrewdness, with no own-make factor and no wish raising what the player pays; an
 * item made to a player's order (API 3.5, {@link Source#ORDER}) at the crafter's own-make factor and shrewdness, with no
 * wish raising what the player gives.</p>
 *
 * <p>Hunger ({@link Hunger}; "A starving villager should value food over emeralds or other items in a
 * trade or deal"): a hungry trader gives no food but for food ({@link #STARVING_KEEPS_FOOD}; a store while anyone of its
 * village is hungry, {@link #VILLAGE_STARVING_KEEPS_FOOD}) and lists none to spare; buying food it keeps back only what
 * its food work needs ({@link VillagerNeedsPolicy#spareForFood}); and one that {@link Hunger#PAYS_FOR_FOOD} values food it
 * receives at Core's starving factor ({@link VillagerQuoteBasis#STARVING}); such a trade with a player is submitted to Core
 * as not counted ({@code VillagerRequestRunner}), so the premium, a need's, moves no value.</p>
 *
 * <p>While Core's economy cannot be read it fails closed: a quote and a {@code TRADE} are refused
 * {@value VillagerTradeValues#UNAVAILABLE}, no price list is made, and nothing is spare to a neighbour. Deterministic and
 * Bukkit-free; the valuation is supplied by the caller.</p>
 */
public final class VillagerTradeAppraiser {
    /** Tolerance for comparing sums of catalog shares. */
    /** Refusal code of a hungry resident asked to give food for anything but food (since API 3.11). */
    public static final String STARVING_KEEPS_FOOD = "starving_keeps_food";
    /** Refusal code of a store asked to sell food while anyone of its village is hungry (since API 3.11). */
    public static final String VILLAGE_STARVING_KEEPS_FOOD = "village_starving_keeps_food";
    private static final double EPSILON = 1.0E-9D;
    /** Rounds a counter is scaled before it is given up as unreachable. */
    private static final int COUNTER_ROUNDS = 64;

    /**
     * Professions whose catalog source role differs from their own id: the catalog names a few
     * trades (chef, angler, builder, beastmaster, engineer, adventurer), the population many.
     */
    private static final Map<String, Set<String>> CATALOG_ROLES = Map.ofEntries(
        Map.entry("baker", Set.of("chef")),
        Map.entry("butcher", Set.of("chef")),
        Map.entry("innkeeper", Set.of("chef")),
        Map.entry("tavern_keeper", Set.of("chef")),
        Map.entry("brewer", Set.of("chef")),
        Map.entry("field_laborer", Set.of("farmer")),
        Map.entry("miller", Set.of("farmer")),
        Map.entry("vintner", Set.of("farmer")),
        Map.entry("beekeeper", Set.of("farmer")),
        Map.entry("herbalist", Set.of("farmer", "alchemist")),
        Map.entry("rancher", Set.of("beastmaster")),
        Map.entry("shepherd", Set.of("beastmaster")),
        Map.entry("swineherd", Set.of("beastmaster")),
        Map.entry("stablemaster", Set.of("beastmaster")),
        Map.entry("hunter", Set.of("beastmaster", "adventurer")),
        Map.entry("trapper", Set.of("beastmaster")),
        Map.entry("fisherman", Set.of("angler")),
        Map.entry("fishmonger", Set.of("angler")),
        Map.entry("master_miner", Set.of("miner")),
        Map.entry("quarryman", Set.of("miner")),
        Map.entry("prospector", Set.of("miner")),
        Map.entry("stone_mason", Set.of("miner", "builder")),
        Map.entry("carpenter", Set.of("builder")),
        Map.entry("cooper", Set.of("builder")),
        Map.entry("glassblower", Set.of("builder")),
        Map.entry("potter", Set.of("builder")),
        Map.entry("shipwright", Set.of("builder")),
        Map.entry("charcoal_burner", Set.of("forester")),
        Map.entry("ranger", Set.of("forester", "adventurer")),
        Map.entry("blacksmith", Set.of("engineer")),
        Map.entry("farrier", Set.of("engineer")),
        Map.entry("apothecary", Set.of("alchemist")),
        Map.entry("scholar", Set.of("librarian")),
        Map.entry("scribe", Set.of("librarian")),
        Map.entry("cartographer", Set.of("librarian")),
        Map.entry("mercenary", Set.of("adventurer"))
    );

    private final Supplier<Optional<VillagerTradeValues.Valuation>> valuations;

    /**
     * Creates the appraiser.
     *
     * @param valuations one decision's reading of Core's economy, empty while it cannot be read
     */
    public VillagerTradeAppraiser(final Supplier<Optional<VillagerTradeValues.Valuation>> valuations) {
        this.valuations = Objects.requireNonNull(valuations, "valuations");
    }

    /** @return this decision's valuation, empty while Core's economy cannot be read */
    public Optional<VillagerTradeValues.Valuation> valuation() {
        return this.valuations.get();
    }

    /**
     * The catalog source roles a profession counts as.
     *
     * @param professionId the resident's role
     * @return its own id and any catalog trade it practises
     */
    public static Set<String> catalogRoles(final String professionId) {
        final Set<String> roles = new LinkedHashSet<>();
        roles.add(professionId);
        roles.addAll(CATALOG_ROLES.getOrDefault(professionId, Set.of()));
        return roles;
    }

    /**
     * Prices one proposed exchange.
     *
     * @param actorId the resident's actor
     * @param identityId the character
     * @param playerId the player
     * @param quotedTick server tick now
     * @param trader the resident as the rule reads it
     * @param residentGives what the resident would give
     * @param playerGives what the player would give
     * @return the quote
     */
    public VillagerTradeQuote quote(
        final ActorId actorId,
        final UUID identityId,
        final UUID playerId,
        final long quotedTick,
        final Trader trader,
        final List<ExchangeLine> residentGives,
        final List<ExchangeLine> playerGives
    ) {
        final Optional<VillagerTradeValues.Valuation> valuation = this.valuations.get();
        if (valuation.isEmpty()) {
            final List<VillagerQuoteLine> unpriced = residentGives.stream().map(line -> unpriced(line, Optional.empty())).toList();
            return new VillagerTradeQuote(actorId, identityId, playerId, quotedTick, unpriced,
                playerGives.stream().map(line -> unpriced(line, Optional.empty())).toList(), 0.0D, 0.0D, 0.0D, false,
                Optional.of(VillagerTradeValues.UNAVAILABLE), Optional.empty(), Optional.empty(), List.of());
        }
        final VillagerTradeValues.Valuation v = valuation.orElseThrow();
        final Appraisal appraisal = this.appraise(v, trader, residentGives, playerGives);
        final boolean price = appraisal.refusal().map(refusal -> refusal.code().equals("price_too_low")).orElse(false);
        return new VillagerTradeQuote(
            actorId, identityId, playerId, quotedTick, appraisal.residentLines(), appraisal.playerLines(),
            appraisal.gives(), appraisal.gets(), appraisal.ask(), appraisal.refusal().isEmpty(),
            appraisal.refusal().map(VillagerRequestPolicy.Refusal::code),
            price ? this.counterPlayer(v, trader, playerGives, appraisal.ask()) : Optional.empty(),
            price ? this.counterResident(v, trader, residentGives, appraisal.gets()) : Optional.empty(),
            this.spare(v, trader)
        );
    }

    /**
     * Judges a {@code TRADE} request by the quote's rule.
     *
     * @param trader the resident as the rule reads it
     * @param residentGives what the resident would give
     * @param playerGives what the player would give
     * @return the refusal ({@code item_not_carried}, {@code item_needed}, {@code price_too_low},
     *     {@value VillagerTradeValues#UNAVAILABLE}), or empty when the resident takes the exchange
     */
    public Optional<VillagerRequestPolicy.Refusal> judge(
        final Trader trader,
        final List<ExchangeLine> residentGives,
        final List<ExchangeLine> playerGives
    ) {
        return this.valuations.get().map(v -> this.appraise(v, trader, residentGives, playerGives).refusal())
            .orElseGet(() -> Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.UNAVAILABLE, VillagerTradeValues.UNAVAILABLE,
                "What things are worth cannot be read from Core now; the resident makes no priced trade.")));
    }

    /**
     * Lists what a resident can part with now: beyond its role's keep
     * ({@link VillagerNeedsPolicy#spare}), and food beyond its floor across every kind, as a
     * {@code GIVE} allows, valued as given.
     *
     * @param trader the resident as the rule reads it
     * @return one line per item it can spare, by item key; none while Core's economy cannot be read
     */
    public List<VillagerQuoteLine> spare(final Trader trader) {
        return this.valuations.get().map(v -> this.spare(v, trader)).orElse(List.of());
    }

    /**
     * Lists what a hungry resident may pay for food: all it carries that is not food but what its food work needs
     * ({@link VillagerNeedsPolicy#spareForFood}), valued as given.
     *
     * @param trader the resident as the rule reads it, what it owes left out of what it carries
     * @return one line per item, by item key; none while Core's economy cannot be read
     */
    public List<VillagerQuoteLine> spareForFood(final Trader trader) {
        return this.valuations.get().map(v -> {
            final List<VillagerQuoteLine> spare = new ArrayList<>();
            for (Map.Entry<ItemKey, Integer> held : trader.carried().entrySet().stream()
                .sorted(Comparator.comparing(entry -> entry.getKey().value())).toList()) {
                final int amount = VillagerNeedsPolicy.FOODS.contains(held.getKey()) ? 0
                    : VillagerNeedsPolicy.spareForFood(trader.professionId(), trader.carried(), held.getKey());
                if (amount > 0) {
                    spare.add(this.given(v, trader, new ExchangeLine(held.getKey(), amount), Optional.empty()));
                }
            }
            return List.copyOf(spare);
        }).orElse(List.of());
    }

    private List<VillagerQuoteLine> spare(final VillagerTradeValues.Valuation v, final Trader trader) {
        // A hungry trader lists no food to spare: it parts with food only for food, which a list of single lines cannot say.
        int food = trader.hunger() != Hunger.FED ? 0 : Math.max(0, VillagerNeedsPolicy.FOODS.stream()
            .mapToInt(item -> trader.carried().getOrDefault(item, 0)).sum() - trader.foodFloor());
        final List<VillagerQuoteLine> spare = new ArrayList<>();
        for (Map.Entry<ItemKey, Integer> held : trader.carried().entrySet().stream()
            .sorted(Comparator.comparing(entry -> entry.getKey().value())).toList()) {
            final int amount;
            if (VillagerNeedsPolicy.FOODS.contains(held.getKey())) {
                amount = Math.min(held.getValue(), food);
                food -= amount;
            } else {
                amount = trader.source() != Source.POCKETS ? held.getValue() : VillagerNeedsPolicy.spare(trader.professionId(), trader.carried(), held.getKey());
            }
            if (amount > 0) {
                spare.add(this.given(v, trader, new ExchangeLine(held.getKey(), amount), Optional.empty()));
            }
        }
        return List.copyOf(spare);
    }

    /**
     * Lists what a resident would sell and buy now in whole-number terms of one currency.
     *
     * @param actorId the resident's actor
     * @param identityId the character
     * @param currency the item to price in
     * @param trader the resident as the rule reads it
     * @return the price list, or empty when Core's catalog does not price the currency or the economy cannot be read
     */
    public Optional<VillagerPriceList> prices(
        final ActorId actorId,
        final UUID identityId,
        final ItemKey currency,
        final Trader trader
    ) {
        final Optional<VillagerTradeValues.Valuation> valuation = this.valuations.get();
        if (valuation.isEmpty() || !valuation.orElseThrow().priced(currency)) {
            return Optional.empty();
        }
        final VillagerTradeValues.Valuation v = valuation.orElseThrow();
        final double factor = this.askFactor(v, trader);
        final List<VillagerQuoteLine> spare = this.spare(v, trader);
        final List<VillagerPriceTerms> sells = new ArrayList<>();
        for (VillagerQuoteLine line : spare) {
            if (line.worth() > 0.0D && !line.item().equals(currency)) {
                final double askPerItem = line.worth() / line.amount() * factor;
                sells.add(this.terms(line.item(), line.amount(), askPerItem,
                    amount -> this.receivedWorth(v, trader, List.of(new ExchangeLine(currency, amount))), true));
            }
        }
        final List<VillagerPriceTerms> buys = new ArrayList<>();
        final Set<ItemKey> listed = new LinkedHashSet<>();
        final double askPerCurrency = this.given(v, trader, new ExchangeLine(currency, 1), Optional.empty()).worth() * factor;
        for (VillagerWish wish : trader.wishes()) {
            for (ItemKey item : wish.accepted()) {
                if (item.equals(currency) || !v.priced(item) || !listed.add(item)) {
                    continue;
                }
                buys.add(this.terms(item, wish.missing(), askPerCurrency,
                    amount -> this.receivedWorth(v, trader, List.of(new ExchangeLine(item, amount))), false));
            }
        }
        return Optional.of(new VillagerPriceList(
            actorId, identityId, currency, trader.carried().getOrDefault(currency, 0), spare, sells, buys
        ));
    }

    /**
     * The smallest whole pair, one side 1, at which the resident deals. {@code askPerUnit} is the
     * resident's ask for one unit of what it gives (an item it sells, or one currency it pays), and
     * {@code receivedWorth} the worth to it of so many of what it receives (currency, or the item it
     * buys). When one received unit covers the ask for several given units, it gives the most whole
     * number of them for one; otherwise it takes the fewest received units that cover one given unit.
     */
    private VillagerPriceTerms terms(
        final ItemKey item,
        final int available,
        final double askPerUnit,
        final Function<Integer, Double> receivedWorth,
        final boolean selling
    ) {
        final double one = receivedWorth.apply(1);
        if (askPerUnit <= one + EPSILON) {
            final int given = Math.max(1, (int) Math.floor(one / askPerUnit + EPSILON));
            return selling
                ? new VillagerPriceTerms(item, given, 1, available)
                : new VillagerPriceTerms(item, 1, given, available);
        }
        int received = Math.max(1, (int) Math.ceil(askPerUnit / one - EPSILON));
        while (receivedWorth.apply(received) + EPSILON < askPerUnit) {
            received++;
        }
        return selling
            ? new VillagerPriceTerms(item, 1, received, available)
            : new VillagerPriceTerms(item, received, 1, available);
    }

    private Appraisal appraise(
        final VillagerTradeValues.Valuation v, final Trader trader, final List<ExchangeLine> residentGives, final List<ExchangeLine> playerGives
    ) {
        final List<VillagerQuoteLine> residentLines = new ArrayList<>();
        // A hungry resident buying food keeps back only what its food work needs (Minds, as director, 2026-11-15).
        final boolean forFood = trader.hunger() != Hunger.FED && playerGives.stream().anyMatch(line -> VillagerNeedsPolicy.FOODS.contains(line.item()));
        Optional<VillagerRequestPolicy.Refusal> notCarried = Optional.empty();
        Optional<VillagerRequestPolicy.Refusal> needed = Optional.empty();
        for (ExchangeLine line : residentGives) {
            final Optional<VillagerRequestPolicy.Refusal> refusal = spares(trader, List.of(line), forFood);
            if (refusal.isPresent() && !refusal.orElseThrow().code().equals("item_needed")) {
                notCarried = notCarried.or(() -> refusal);
            } else if (refusal.isPresent()) {
                needed = needed.or(() -> refusal);
            }
            residentLines.add(this.given(v, trader, line, refusal.map(VillagerRequestPolicy.Refusal::code)));
        }
        // The starving premium is paid only for food got for what is not food, the one trade that feeds the resident; food for
        // food is judged as ever, so the premium and Core's not-counted mark follow one test (villagers-review on f13c167).
        final boolean givesFood = residentGives.stream().anyMatch(line -> VillagerNeedsPolicy.FOODS.contains(line.item()));
        final List<VillagerQuoteLine> playerLines = this.received(v,
            givesFood && trader.hunger() == Hunger.PAYS_FOR_FOOD ? trader.hungry(Hunger.KEEPS_FOOD) : trader, playerGives);
        final double gives = residentLines.stream().mapToDouble(VillagerQuoteLine::worth).sum();
        final double gets = playerLines.stream().mapToDouble(VillagerQuoteLine::worth).sum();
        final double ask = gives * this.askFactor(v, trader);
        final Optional<VillagerRequestPolicy.Refusal> lineNeeded = needed;
        final Optional<VillagerRequestPolicy.Refusal> lineNotCarried = notCarried;
        final Optional<VillagerRequestPolicy.Refusal> refusal = keepsFood(trader, residentGives, playerGives).or(() -> lineNotCarried)
            .or(() -> lineNeeded)
            .or(() -> spares(trader, residentGives, forFood))
            .or(() -> gets + EPSILON >= ask ? Optional.empty() : Optional.of(new VillagerRequestPolicy.Refusal(
                ApiOutcome.CONFLICT, "price_too_low", "The resident wants more for what it gives.")));
        return new Appraisal(residentLines, playerLines, gives, gets, ask, refusal);
    }

    /**
     * A hungry trader's refusal to give food for anything but food: {@link #STARVING_KEEPS_FOOD} for a resident,
     * {@link #VILLAGE_STARVING_KEEPS_FOOD} for a store while anyone of its village is hungry. Food for food is judged as ever.
     */
    static Optional<VillagerRequestPolicy.Refusal> keepsFood(
        final Trader trader, final List<ExchangeLine> gives, final List<ExchangeLine> receives
    ) {
        if (trader.hunger() == Hunger.FED || gives.stream().noneMatch(line -> VillagerNeedsPolicy.FOODS.contains(line.item()))
            || receives.stream().anyMatch(line -> VillagerNeedsPolicy.FOODS.contains(line.item()))) {
            return Optional.empty();
        }
        return Optional.of(trader.source() == Source.STORE
            ? new VillagerRequestPolicy.Refusal(ApiOutcome.CONFLICT, VILLAGE_STARVING_KEEPS_FOOD,
                "Someone of the village is starving, and its store parts with no food but for food.")
            : new VillagerRequestPolicy.Refusal(ApiOutcome.CONFLICT, STARVING_KEEPS_FOOD,
                "It is starving and will not part with food but for food."));
    }

    /**
     * Whether a trader can give lines: a resident by {@link VillagerRequestPolicy#spares}; a store, or an order, by what
     * {@code carried} lists, food together down to its floor ({@code store_short}).
     */
    private static Optional<VillagerRequestPolicy.Refusal> spares(final Trader trader, final List<ExchangeLine> lines, final boolean forFood) {
        if (trader.source() == Source.POCKETS) {
            return VillagerRequestPolicy.spares(lines, trader.carried(), trader.professionId(), trader.foodFloor(), forFood);
        }
        int food = 0;
        for (ExchangeLine line : lines) {
            if (trader.carried().getOrDefault(line.item(), 0) < line.amount()) {
                return Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.CONFLICT, VillagerStoreStock.STORE_SHORT,
                    "The village's chests do not spare " + line.amount() + " " + line.item().value() + "."));
            }
            food += VillagerNeedsPolicy.FOODS.contains(line.item()) ? line.amount() : 0;
        }
        final int foodHeld = VillagerNeedsPolicy.FOODS.stream().mapToInt(item -> trader.carried().getOrDefault(item, 0)).sum();
        return food > 0 && foodHeld - food < trader.foodFloor()
            ? Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.CONFLICT, VillagerStoreStock.STORE_SHORT,
                "The village's chests do not spare that much food."))
            : Optional.empty();
    }

    /** The player's lines scaled up, in whole amounts, to the least that meets the ask. */
    Optional<List<ExchangeLine>> counterPlayer(
        final VillagerTradeValues.Valuation v, final Trader trader, final List<ExchangeLine> playerGives, final double ask
    ) {
        double gets = this.receivedWorth(v, trader, playerGives);
        if (gets <= 0.0D) {
            return Optional.empty();
        }
        double factor = 1.0D;
        for (int round = 0; round < COUNTER_ROUNDS; round++) {
            factor *= Math.max(1.0D + EPSILON, ask / gets);
            final double scale = factor;
            final List<ExchangeLine> counter = playerGives.stream()
                .map(line -> !v.priced(line.item())
                    ? line
                    : new ExchangeLine(line.item(), (int) Math.min(Integer.MAX_VALUE, Math.ceil(line.amount() * scale - EPSILON))))
                .toList();
            gets = this.receivedWorth(v, trader, counter);
            if (gets + EPSILON >= ask) {
                return Optional.of(counter);
            }
        }
        return Optional.empty();
    }

    /** The most of the resident's lines, in whole amounts, that what the player gives pays for. */
    private Optional<List<ExchangeLine>> counterResident(
        final VillagerTradeValues.Valuation v, final Trader trader, final List<ExchangeLine> residentGives, final double gets
    ) {
        final double factor = this.askFactor(v, trader);
        final double[] perItem = residentGives.stream()
            .mapToDouble(line -> this.given(v, trader, new ExchangeLine(line.item(), 1), Optional.empty()).worth() * factor)
            .toArray();
        double fullAsk = 0.0D;
        for (int index = 0; index < perItem.length; index++) {
            fullAsk += residentGives.get(index).amount() * perItem[index];
        }
        final double scale = gets / Math.max(EPSILON, fullAsk);
        final int[] amounts = new int[residentGives.size()];
        double ask = 0.0D;
        for (int index = 0; index < amounts.length; index++) {
            amounts[index] = (int) Math.floor(residentGives.get(index).amount() * scale + EPSILON);
            ask += amounts[index] * perItem[index];
        }
        for (int index = 0; index < amounts.length; index++) {
            while (amounts[index] < residentGives.get(index).amount() && ask + perItem[index] <= gets + EPSILON) {
                amounts[index]++;
                ask += perItem[index];
            }
        }
        final List<ExchangeLine> counter = new ArrayList<>();
        boolean paid = false;
        for (int index = 0; index < amounts.length; index++) {
            if (amounts[index] > 0) {
                counter.add(new ExchangeLine(residentGives.get(index).item(), amounts[index]));
                paid |= perItem[index] > 0.0D;
            }
        }
        return paid ? Optional.of(List.copyOf(counter)) : Optional.empty();
    }

    /**
     * The ask's share of what a trader gives: its shrewdness's ({@link VillagerTradeTerms#askFactor}), scaled for a
     * liked or disliked counterpart by Core's standing factors ({@link VillagerStandings#askShare}, API 3.8).
     *
     * @param v this decision's valuation
     * @param trader the trader, with how it stands toward its counterpart
     * @return the share
     */
    public double askFactor(final VillagerTradeValues.Valuation v, final Trader trader) {
        return v.terms().askFactor(trader.shrewdness()) * VillagerStandings.askShare(v, trader.toward());
    }

    /**
     * What a line is worth to a resident that gives it, its own make counted cheaper.
     *
     * @param v this decision's valuation
     * @param trader the resident as the rule reads it
     * @param line what it would give
     * @return its worth in Core's unit, 0 for an unpriced item
     */
    public double givenWorth(final VillagerTradeValues.Valuation v, final Trader trader, final ExchangeLine line) {
        return this.given(v, trader, line, Optional.empty()).worth();
    }

    private static VillagerQuoteLine unpriced(final ExchangeLine line, final Optional<String> refusal) {
        return new VillagerQuoteLine(line.item(), line.amount(), 0.0D, VillagerQuoteBasis.UNPRICED, refusal);
    }

    private VillagerQuoteLine given(
        final VillagerTradeValues.Valuation v, final Trader trader, final ExchangeLine line, final Optional<String> refusal
    ) {
        final java.util.OptionalDouble value = v.perItem(line.item());
        if (value.isEmpty()) {
            return unpriced(line, refusal);
        }
        final double catalogWorth = value.getAsDouble() * line.amount();
        final boolean ownMake = trader.source() != Source.STORE && catalogRoles(trader.professionId()).stream().anyMatch(v.makers(line.item())::contains);
        return ownMake
            ? new VillagerQuoteLine(line.item(), line.amount(), catalogWorth * v.terms().ownMakeFactor(), VillagerQuoteBasis.OWN_MAKE, refusal)
            : new VillagerQuoteLine(line.item(), line.amount(), catalogWorth, VillagerQuoteBasis.CATALOG, refusal);
    }

    List<VillagerQuoteLine> received(final VillagerTradeValues.Valuation v, final Trader trader, final List<ExchangeLine> lines) {
        final List<VillagerWish> wishes = trader.wishes();
        final Map<Integer, Integer> missing = new HashMap<>();
        for (int index = 0; index < wishes.size(); index++) {
            missing.put(index, wishes.get(index).missing());
        }
        final List<VillagerQuoteLine> valued = new ArrayList<>();
        for (ExchangeLine line : lines) {
            final java.util.OptionalDouble value = v.perItem(line.item());
            if (value.isEmpty()) {
                valued.add(unpriced(line, Optional.empty()));
                continue;
            }
            final double perItem = value.getAsDouble();
            if (trader.hunger() == Hunger.PAYS_FOR_FOOD && VillagerNeedsPolicy.FOODS.contains(line.item())) {
                // A hungry resident values food above its worth, by Core's factor in place of a wish's premium.
                valued.add(new VillagerQuoteLine(line.item(), line.amount(), line.amount() * perItem * v.terms().starvingFoodFactor(),
                    VillagerQuoteBasis.STARVING, Optional.empty()));
                continue;
            }
            int left = line.amount();
            double worth = 0.0D;
            for (int index = 0; index < wishes.size() && left > 0; index++) {
                final VillagerWish wish = wishes.get(index);
                final int open = missing.get(index);
                if (open > 0 && wish.accepted().contains(line.item())) {
                    final int filled = Math.min(left, open);
                    worth += filled * perItem * (wish.kind() == VillagerWishKind.NEED ? v.terms().needFactor() : v.terms().wantFactor());
                    missing.put(index, open - filled);
                    left -= filled;
                }
            }
            final boolean wished = left < line.amount();
            worth += left * perItem;
            valued.add(new VillagerQuoteLine(line.item(), line.amount(), worth,
                wished ? VillagerQuoteBasis.WISHED : VillagerQuoteBasis.CATALOG, Optional.empty()));
        }
        return List.copyOf(valued);
    }

    /**
     * What lines are worth to a resident that receives them, wish premiums included.
     *
     * @param v this decision's valuation
     * @param trader the resident as the rule reads it
     * @param lines what it would receive
     * @return their worth in Core's unit, 0 for unpriced items
     */
    public double receivedWorth(final VillagerTradeValues.Valuation v, final Trader trader, final List<ExchangeLine> lines) {
        return this.received(v, trader, lines).stream().mapToDouble(VillagerQuoteLine::worth).sum();
    }

    /**
     * One resident, or the store of its village it sells from, as the pricing rule reads it.
     *
     * @param professionId its role; for a store, the role of the resident that sells from it
     * @param carried Core's aggregate counts of what it carries; for a store, what its chests spare
     *     ({@link VillagerStoreStock})
     * @param foodFloor the food it keeps back from a player, every kind together
     * @param shrewdness its {@link VillagerDisposition#SHREWDNESS}; for a store, the seller's
     * @param source what it gives from: its own pockets, its village's store, or an order it makes for the player
     * @param toward how it stands toward its counterpart (API 3.8), which scales its ask
     * @param hunger how its hunger weighs
     * @param villageNeeds needs it buys for its village beyond its role's own, such as the logs a village with no forester
     *     waits on (the log trade with "Villages and players" at "Existing goods pricing"); only a
     *     resident's own pockets weigh them
     */
    public record Trader(
        String professionId, Map<ItemKey, Integer> carried, int foodFloor, double shrewdness, Source source, VillagerStandings.Toward toward,
        Hunger hunger, List<VillagerWish> villageNeeds
    ) {
        /** Copies what it carries and the village's needs. */
        public Trader {
            Objects.requireNonNull(professionId, "professionId");
            carried = Map.copyOf(Objects.requireNonNull(carried, "carried"));
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(toward, "toward");
            Objects.requireNonNull(hunger, "hunger");
            villageNeeds = List.copyOf(Objects.requireNonNull(villageNeeds, "villageNeeds"));
        }

        /** A trader that buys for no village need beyond its role's. */
        public Trader(final String professionId, final Map<ItemKey, Integer> carried, final int foodFloor, final double shrewdness,
            final Source source, final VillagerStandings.Toward toward, final Hunger hunger) {
            this(professionId, carried, foodFloor, shrewdness, source, toward, hunger, List.of());
        }

        /** @return this trader also buying for these village needs */
        public Trader buyingFor(final List<VillagerWish> needs) {
            return new Trader(this.professionId, this.carried, this.foodFloor, this.shrewdness, this.source, this.toward, this.hunger, needs);
        }

        /** A trader with no hunger to weigh. */
        public Trader(final String professionId, final Map<ItemKey, Integer> carried, final int foodFloor, final double shrewdness,
            final Source source, final VillagerStandings.Toward toward) {
            this(professionId, carried, foodFloor, shrewdness, source, toward, Hunger.FED);
        }

        /** @return this trader with its hunger weighed */
        public Trader hungry(final Hunger now) {
            return new Trader(this.professionId, this.carried, this.foodFloor, this.shrewdness, this.source, this.toward, now, this.villageNeeds);
        }

        /**
         * A trader toward a counterpart it neither likes nor dislikes.
         *
         * @param professionId its role
         * @param carried what it carries or spares
         * @param foodFloor the food it keeps back
         * @param shrewdness its shrewdness
         * @param source what it gives from
         */
        public Trader(final String professionId, final Map<ItemKey, Integer> carried, final int foodFloor, final double shrewdness,
            final Source source) {
            this(professionId, carried, foodFloor, shrewdness, source, VillagerStandings.Toward.NEUTRAL);
        }

        /** @return this trader standing so toward its counterpart */
        public Trader toward(final VillagerStandings.Toward standing) {
            return new Trader(this.professionId, this.carried, this.foodFloor, this.shrewdness, this.source, standing, this.hunger, this.villageNeeds);
        }

        /**
         * A resident trading from its own pockets.
         *
         * @param professionId its role
         * @param carried what it carries
         * @param foodFloor the food it keeps back from a player
         * @param shrewdness its shrewdness
         */
        public Trader(final String professionId, final Map<ItemKey, Integer> carried, final int foodFloor, final double shrewdness) {
            this(professionId, carried, foodFloor, shrewdness, Source.POCKETS);
        }

        /** @return its role's needs, its village's needs it buys for, then its role's wants; none for a store or an order */
        List<VillagerWish> wishes() {
            if (this.source != Source.POCKETS) {
                return List.of();
            }
            final List<VillagerWish> own = VillagerNeedsPolicy.wishes(this.professionId, this.carried);
            if (this.villageNeeds.isEmpty()) {
                return own;
            }
            final List<VillagerWish> all = new ArrayList<>(own.stream()
                .filter(wish -> wish.kind() == VillagerWishKind.NEED).toList());
            all.addAll(this.villageNeeds);
            all.addAll(own.stream().filter(wish -> wish.kind() != VillagerWishKind.NEED).toList());
            return List.copyOf(all);
        }
    }

    /**
     * How a trader's hunger weighs in a trade ("A starving villager should value food over emeralds or other
     * items in a trade or deal"). Hungry is a food bar at {@code VillagerMealBreaks.STARVING_FOOD_LEVEL} or less, or the
     * hunger edge; a store is hungry while anyone of its village is.
     */
    public enum Hunger {
        /** Not hungry: priced as ever. */
        FED,
        /**
         * Hungry: it gives no food except for food, and, buying food, keeps back only what its food work needs
         * ({@link VillagerNeedsPolicy#spareForFood}); food it receives is valued as ever. A village's store while anyone of
         * it is hungry.
         */
        KEEPS_FOOD,
        /** Hungry, as {@link #KEEPS_FOOD}, and food it receives is worth Core's starving factor of its value ({@link VillagerQuoteBasis#STARVING}). */
        PAYS_FOR_FOOD
    }

    /** What a trader gives from. */
    public enum Source {
        /** A resident's own pockets: its role's keep and food floor hold back, and its wishes raise what it receives. */
        POCKETS,
        /**
         * A village's store (API 3.4): it gives all that {@code carried} lists, which is already what it spares, beyond
         * that {@code store_short}; no own-make factor; no wish.
         */
        STORE,
        /**
         * An item a crafter makes to a player's order (API 3.5): {@code carried} lists the item made, given all, at the
         * crafter's own-make factor; no wish.
         */
        ORDER
    }

    private record Appraisal(
        List<VillagerQuoteLine> residentLines,
        List<VillagerQuoteLine> playerLines,
        double gives,
        double gets,
        double ask,
        Optional<VillagerRequestPolicy.Refusal> refusal
    ) {
    }
}
