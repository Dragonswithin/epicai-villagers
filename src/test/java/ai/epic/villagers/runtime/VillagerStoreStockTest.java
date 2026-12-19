package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerStoreStock}: what a village's store may sell a player above what the village keeps (food in loaves
 * with wheat at three a loaf, none while anyone is hungry; seed, logs and saplings above relief's keep; a hoe only while
 * every farmer has one), the pools lines share, and the fetch plan from chests within the height band, nearest first,
 * a stack a transfer.
 */
final class VillagerStoreStockTest {
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey WHEAT = new ItemKey("minecraft:wheat");
    private static final ItemKey SEEDS = new ItemKey("minecraft:wheat_seeds");
    private static final ItemKey OAK_LOG = new ItemKey("minecraft:oak_log");
    private static final ItemKey HOE = new ItemKey("minecraft:stone_hoe");
    private static final ItemKey COBBLE = new ItemKey("minecraft:cobblestone");

    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Map<String, Map<ItemKey, Integer>> chests = new HashMap<>();

    @Test
    void theStoreSellsOnlyAboveTheVillagesKeep() {
        final Map<ItemKey, Integer> held = Map.of(BREAD, 50, WHEAT, 30, SEEDS, 40, OAK_LOG, 70, HOE, 1, COBBLE, 200);
        // Two residents carrying 4 food keep 2 x 16 = 32 loaves: 50 bread + 10 loaves of wheat + 4 - 32 = 32 spare.
        final VillagerReliefRule.Village fed = new VillagerReliefRule.Village(2, 0, true, held, 4, 0, 0, false);

        final Map<ItemKey, Integer> spare = VillagerStoreStock.spare(fed, held);

        assertEquals(32, spare.get(BREAD));
        assertEquals(30, spare.get(WHEAT));
        assertEquals(8, spare.get(SEEDS), "seed above the 32 a village keeps");
        assertEquals(6, spare.get(OAK_LOG), "logs above the 64 a village keeps");
        assertEquals(1, spare.get(HOE));
        assertEquals(200, spare.get(COBBLE));

        final VillagerReliefRule.Village hungry = new VillagerReliefRule.Village(2, 1, true, held, 4, 0, 0, true);
        final Map<ItemKey, Integer> none = VillagerStoreStock.spare(hungry, held);
        assertTrue(!none.containsKey(BREAD) && !none.containsKey(WHEAT), "no food while one of the village is hungry");
        assertTrue(!none.containsKey(HOE), "no hoe while a farmer lacks one");
        assertEquals(Map.of(COBBLE, 5), VillagerStoreStock.spare(fed, Map.of(COBBLE, 5)), "only what lies above the residents' needs");
    }

    @Test
    void linesAskedTogetherShareTheFoodPool() {
        final Map<ItemKey, Integer> held = Map.of(BREAD, 20, WHEAT, 30);
        // One resident keeps 16: 20 + 10 - 16 = 14 loaves spare.
        final VillagerReliefRule.Village village = new VillagerReliefRule.Village(1, 0, true, held, 0, 0, 0, false);

        assertTrue(VillagerStoreStock.pools(List.of(new ExchangeLine(BREAD, 14)), village).isEmpty());
        assertTrue(VillagerStoreStock.pools(List.of(new ExchangeLine(BREAD, 10), new ExchangeLine(WHEAT, 12)), village).isEmpty());
        assertEquals(VillagerStoreStock.STORE_SHORT, VillagerStoreStock.pools(
            List.of(new ExchangeLine(BREAD, 10), new ExchangeLine(WHEAT, 13)), village).orElseThrow().code());
    }

    @Test
    void boundedReportReadsOnlyItsPageAndNeverTurnsUnreadOrFailedCountsIntoZero() {
        final var catalog=new VillagerVillageFeatureCatalog((kind,observed,x,y,z)->new Location(observed,x,y,z));
        final var features=new java.util.ArrayList<VillagerFeatureSighting>();
        for (int x=0;x<8;x++) { features.add(new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE,this.world.worldId(),x,x==1 ? 90 : 64,0)); }
        catalog.observe("village-a",this.world.world(),features,0);
        final int[] reads={0};
        final VillagerStorehouse.ContentsReader reader=new VillagerStorehouse.ContentsReader() {
            @Override public Map<ItemKey,Integer> contents(final org.bukkit.World world,final int x,final int y,final int z) {
                reads[0]++;
                if (x==3) { throw new IllegalStateException("fixture"); }
                return Map.of(BREAD,12);
            }
            @Override public boolean loaded(final org.bukkit.World world,final int x,final int y,final int z) { return x!=2; }
        };
        final var stock=new VillagerStoreStock(catalog,reader,new VillagerChestReads(catalog,reader,id->this.world.world(),Logger.getLogger("test")),
            (key,capture)->{ throw new AssertionError("report does not compute a sale or relief"); },
            (seller,capture)->{ throw new AssertionError("report does not recompute needs"); });
        final var seller=VillagerResidentViews.view(this.world,10,"mason",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        final var first=stock.report(seller,BREAD,1,123);
        assertEquals(5,first.size());
        assertTrue(first.getFirst().contains("capture_tick=123 mean_y=64.0 fetch_reference_y=64"));
        assertTrue(first.get(2).contains("within_height=false loaded=true raw_count=12"));
        assertTrue(first.get(3).contains("loaded=false raw_count=unread"));
        assertTrue(first.get(4).contains("loaded=true raw_count=read_failed"));
        assertEquals(3,reads[0],"only loaded chests on this page are read");
        assertEquals(1,stock.report(seller,BREAD,0,123).size());
        assertEquals(3,reads[0],"an invalid page reads nothing");
        assertEquals(5,stock.report(seller,BREAD,2,123).size());
        assertEquals(7,reads[0]);
        assertEquals(1,stock.report(seller,BREAD,Integer.MAX_VALUE,123).size());
        assertEquals(7,reads[0]);
    }

    @Test
    void goodsAreFetchedFromChestsInReachNearestFirstAStackATransfer() {
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog((kind, observed, x, y, z) -> new Location(observed, x, y, z));
        catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 30, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 11, 90, 0)), 0L);
        this.chests.put("30,64", Map.of(COBBLE, 100));
        this.chests.put("12,64", Map.of(COBBLE, 70));
        this.chests.put("11,90", Map.of(COBBLE, 500, BREAD, 9));
        final VillagerStorehouse.ContentsReader reader = (world, x, y, z) -> this.chests.getOrDefault(x + "," + y, Map.of());
        final VillagerStoreStock stock = new VillagerStoreStock(catalog, reader,
            new VillagerChestReads(catalog, reader, id -> this.world.world(), Logger.getLogger("test")),
            (key, capture) -> new VillagerReliefRule.Village(1, 0, true, Map.of(), 0, 0, 0, false), (seller, capture) -> Map.of());
        final VillagerResidentView seller = VillagerResidentViews.view(this.world, 10, "mason", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);

        final List<VillagerStoreStock.Fetch> plan = stock.fetches(seller, List.of(new ExchangeLine(COBBLE, 150))).orElseThrow();

        assertEquals(List.of(64, 6, 64, 16), plan.stream().map(VillagerStoreStock.Fetch::amount).toList());
        assertEquals(12, (int) Math.floor(plan.getFirst().chest().x()), "the nearest chest first");
        assertTrue(plan.stream().noneMatch(fetch -> fetch.chest().y() >= 90), "never from a chest 26 blocks above the village");
        assertTrue(stock.fetches(seller, List.of(new ExchangeLine(BREAD, 1))).isEmpty(), "bread lies only out of reach");
    }
}
