package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerCraftOffer;
import ai.epic.villagers.api.VillagerCraftTerms;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerTradeQuote;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.economy.VillagerTradeValuesFixture;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerCraftOrders}: who makes what to order (a crafter, a baker bread alone, nobody else; the village's
 * own order or need first; table-made items only where a table is), how what the player gives splits into materials and
 * payment, what the village's store must give, and the price.
 */
final class VillagerCraftOrdersTest {
    private static final ItemKey OAK_LOG = new ItemKey("minecraft:oak_log");
    private static final ItemKey STICK = new ItemKey("minecraft:stick");
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey CHEST = new ItemKey("minecraft:chest");

    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView carpenter = VillagerResidentViews.view(this.world, 10, "carpenter", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView baker = VillagerResidentViews.view(this.world, 12, "baker", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView farmer = VillagerResidentViews.view(this.world, 14, "farmer", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.baker, this.farmer);
    private final Map<ItemKey, Integer> chest = new HashMap<>();
    private final Map<ItemKey, Integer> pockets = new HashMap<>();
    private Optional<String> villageFirst = Optional.empty();
    private Optional<WorldPosition> table = Optional.empty();
    private final VillagerCraftOrders orders;

    VillagerCraftOrdersTest() {
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog((kind, observed, x, y, z) -> new Location(observed, x, y, z));
        catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
        final VillagerStorehouse.ContentsReader reader = (chestWorld, x, y, z) -> Map.copyOf(this.chest);
        final VillagerStoreStock stock = new VillagerStoreStock(catalog, reader,
            new VillagerChestReads(catalog, reader, id -> this.world.world(), Logger.getLogger("test")),
            (key, at) -> new VillagerReliefRule.Village(3, 0, true, this.chest, 48, 0, 0, false), (seller, at) -> Map.copyOf(this.chest));
        this.orders = new VillagerCraftOrders(stock, actorId -> Map.copyOf(this.pockets), view -> this.table,
            (crafter, at, tick) -> this.villageFirst, new VillagerTradeAppraiser(() -> Optional.of(VillagerTradeValuesFixture.valuation(
                Map.of(EMERALD, 32.0D, OAK_LOG, 1.0D, STICK, 2.0D, BREAD, 1.0D), Map.of()))));
    }

    @Test
    void onlyACrafterMakesToOrderAndItsVillageComesFirst() {
        assertEquals(Optional.of(VillagerCraftOrders.NOT_A_CRAFTER), this.orders.makes(this.farmer, this.capture, 1L).unavailable());
        final VillagerCraftOrders.Makes carpenter = this.orders.makes(this.carpenter, this.capture, 1L);
        assertTrue(carpenter.items().contains(STICK));
        assertFalse(carpenter.items().contains(CHEST), "a chest needs a table the village lacks");
        assertFalse(carpenter.items().contains(BREAD));
        this.table = Optional.of(ai.epic.villagers.core.VillagerWorldPositions.blockCenter(this.world.world(), 9, 64, 0));
        assertTrue(this.orders.makes(this.carpenter, this.capture, 1L).items().contains(CHEST));
        assertEquals(List.of(BREAD), this.orders.makes(this.baker, this.capture, 1L).items());

        this.villageFirst = Optional.of("village_needs_first");
        assertEquals(Optional.of("village_needs_first"), this.orders.makes(this.carpenter, this.capture, 1L).unavailable());
    }

    @Test
    void whileAnOrdinaryNeedOfItsVillageWaitsAnOrderIsTakenOnlyWhenItNeedsNothingFromTheStore() {
        // Minds, as director, 2026-11-15: on a new world a village always has needs, and Lucas never took a player's order.
        final UUID player = UUID.randomUUID();
        final ExchangeLine sticks = new ExchangeLine(STICK, 16);
        this.chest.put(OAK_LOG, 70);
        this.villageFirst = Optional.of(VillagerCraftOrders.STORE_FOR_VILLAGE);
        assertTrue(this.orders.makes(this.carpenter, this.capture, 1L).items().contains(STICK), "it still makes to order");
        final VillagerTradeQuote fromStore = this.orders.judge(this.carpenter, UUID.randomUUID(), player, this.capture, sticks,
            List.of(new ExchangeLine(EMERALD, 1)), 0.5D, VillagerStandings.Toward.NEUTRAL, 1L).quote();
        assertEquals(Optional.of("village_needs_first"), fromStore.refusal(), "but not from the village's store");
        final VillagerCraftOrders.Judged brought = this.orders.judge(this.carpenter, UUID.randomUUID(), player, this.capture, sticks,
            List.of(new ExchangeLine(OAK_LOG, 2), new ExchangeLine(EMERALD, 1)), 0.5D, VillagerStandings.Toward.NEUTRAL, 1L);
        assertTrue(brought.quote().acceptable(), "the player's own logs: taken");
        assertTrue(brought.plan().orElseThrow().fromStore().isEmpty());
        this.pockets.put(OAK_LOG, 2);
        assertTrue(this.orders.judge(this.carpenter, UUID.randomUUID(), player, this.capture, sticks,
            List.of(new ExchangeLine(EMERALD, 1)), 0.5D, VillagerStandings.Toward.NEUTRAL, 1L).quote().acceptable(),
            "the crafter's own logs: taken");

        // villagers-review on c1dbb5c5: logs it carries for the order of its village that waits are that order's.
        this.orders.waiting((crafter, at, tick) -> Optional.of(new ExchangeLine(STICK, 16)));
        assertEquals(Optional.of("village_needs_first"), this.orders.judge(this.carpenter, UUID.randomUUID(), player, this.capture, sticks,
            List.of(new ExchangeLine(EMERALD, 1)), 0.5D, VillagerStandings.Toward.NEUTRAL, 1L).quote().refusal(),
            "its two logs are the waiting order's: the player's order would need the store");
        this.pockets.put(OAK_LOG, 4);
        assertTrue(this.orders.judge(this.carpenter, UUID.randomUUID(), player, this.capture, sticks,
            List.of(new ExchangeLine(EMERALD, 1)), 0.5D, VillagerStandings.Toward.NEUTRAL, 1L).quote().acceptable(),
            "two logs beyond the waiting order's: taken");
    }

    @Test
    void whatThePlayerGivesSplitsIntoTheBillsMaterialsAndPayment() {
        // Sixteen sticks take two logs: four planks a log, four sticks two planks.
        assertEquals(List.of(new ExchangeLine(OAK_LOG, 2)), VillagerCraftOrders.bill(STICK, 16));
        final VillagerCraftOrders.Split split = VillagerCraftOrders.split(new ExchangeLine(STICK, 16),
            List.of(new ExchangeLine(OAK_LOG, 3), new ExchangeLine(EMERALD, 1)));
        assertEquals(List.of(new ExchangeLine(OAK_LOG, 2)), split.materials());
        assertEquals(List.of(new ExchangeLine(OAK_LOG, 1), new ExchangeLine(EMERALD, 1)), split.payment());
    }

    @Test
    void theStoreGivesWhatThePocketsAndThePlayerLackAndThePriceIsTheCraftersOwn() {
        final UUID player = UUID.randomUUID();
        final ExchangeLine sticks = new ExchangeLine(STICK, 16);
        final VillagerCraftOrders.Judged none = this.orders.judge(this.carpenter, UUID.randomUUID(), player, this.capture, sticks,
            List.of(new ExchangeLine(EMERALD, 1)), 0.5D, VillagerStandings.Toward.NEUTRAL, 1L);
        assertEquals(Optional.of(VillagerCraftOrders.MATERIALS_SHORT), none.quote().refusal());

        this.chest.put(OAK_LOG, 70);
        this.pockets.put(OAK_LOG, 1);
        final VillagerCraftOrders.Judged fromStore = this.orders.judge(this.carpenter, UUID.randomUUID(), player, this.capture, sticks,
            List.of(new ExchangeLine(EMERALD, 1)), 0.5D, VillagerStandings.Toward.NEUTRAL, 1L);
        assertTrue(fromStore.quote().acceptable());
        assertEquals(List.of(new ExchangeLine(OAK_LOG, 1)), fromStore.plan().orElseThrow().fromStore(), "one in the pockets, one from the chest");

        final VillagerTradeQuote low = this.orders.judge(this.carpenter, UUID.randomUUID(), player, this.capture, sticks,
            List.of(new ExchangeLine(new ItemKey("minecraft:poppy"), 1)), 0.5D, VillagerStandings.Toward.NEUTRAL, 1L).quote();
        assertEquals(Optional.of("price_too_low"), low.refusal());

        final VillagerCraftOffer offer = this.orders.offer(this.carpenter, UUID.randomUUID(), this.capture, EMERALD, 0.5D, VillagerStandings.Toward.NEUTRAL, 1L).orElseThrow();
        final VillagerCraftTerms stickTerms = offer.makes().stream().filter(terms -> terms.item().equals(STICK)).findFirst().orElseThrow();
        assertEquals(1, stickTerms.currencyAmount());
        assertEquals(0, stickTerms.items() % 4, "whole lots of the recipe's four");
        assertEquals(56, stickTerms.available(), "six logs above the 64 kept, and one carried: 56 sticks");
    }
}
