package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerStorehouse}: a free resident whose wish a village chest can fill
 * takes as many as it misses from the nearest chest holding an accepted item, its route released
 * first; one withdrawal at a time, and two residents never claim more than a chest holds; a chest without the item is passed over; nothing starts in an
 * alarmed village; after a withdrawal the resident waits before taking more; a chest whose
 * transfer Core refused for missing standpoint, never ended, or timed out approaching is passed over for the next trip, but not when its walker died on the way; and a resident a hold takes on its way
 * has its transfer cancelled in Core and is free at once, the chest not passed over, unless Core is
 * already committing the transfer; and a want takes only what the village's chests hold above a neighbour's open
 * need, so twelve logs give a crafter's hoe its two and the barricades ten, the wait said once, while a need that
 * ended or whose owner is gone holds nothing back; one starving short of the edge fetches food first and then its own
 * food work and nothing else, one at the edge food only; no want is served before the crafters' orders are taken; and
 * only a need its resident could be served now by those hunger rules holds a want back. Armour or a sword a crafter
 * made for one guard is taken from the chest by that guard alone while its record stands, the other's wait said once.
 */
final class VillagerStorehouseTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView miner = VillagerResidentViews.view(
        this.world, 10, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
    );
    private final Map<String, Map<ItemKey, Integer>> chests = new HashMap<>();
    private final List<ActorId> released = new ArrayList<>();
    private final VillagerWishlists lists = new VillagerWishlists(this.core.inventory, actorId -> true);
    private final VillagerStorehouse storehouse = new VillagerStorehouse(
        this.core.inventory, this.core.workOutcomes(), this.catalog,
        new VillagerStorehouse.ContentsReader() {
            @Override
            public Map<ItemKey, Integer> contents(final org.bukkit.World chestWorld, final int x, final int y, final int z) {
                return VillagerStorehouseTest.this.chestsLoaded ? VillagerStorehouseTest.this.chests.getOrDefault(x + "," + y + "," + z, Map.of()) : Map.of();
            }

            @Override
            public boolean loaded(final org.bukkit.World chestWorld, final int x, final int y, final int z) {
                return VillagerStorehouseTest.this.chestsLoaded;
            }
        },
        this.lists::wishes, this.released::add, Logger.getLogger("test")
    );
    private boolean chestsLoaded = true;

    private final ItemKey woodenSword = new ItemKey("minecraft:wooden_sword");
    private final VillagerResidentView forester = VillagerResidentViews.view(this.world, 8, "forester",
        VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView shelteredGuard = VillagerResidentViews.view(this.world, 11, "guard",
        VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.SLEEPING, false);

    private VillagerResidentCapture provisionGuard(VillagerResidentView... neighbours) {
        var views = new ArrayList<>(List.of(this.forester, this.shelteredGuard));
        views.addAll(List.of(neighbours));
        var capture = new VillagerResidentCapture(views, true, 1L);
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 10, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 13, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 16, 64, 0)
        ), 0L);
        this.chests.put("16,64,0", Map.of(this.woodenSword, 1));
        this.core.inventory.carry(this.forester.actorId(), "minecraft:bread", 7);
        this.lists.tick(1L, capture);
        this.storehouse.supplyShelteredGuards(() -> Set.of(this.shelteredGuard.actorId()));
        return capture;
    }

    @Test
    void inputAvailabilityReadsOnlyUsableLoadedStorage() {
        final var log = new ItemKey("minecraft:spruce_log");
        this.catalog.observe("village-a", this.world.world(), List.of(new VillagerFeatureSighting(
            VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 13, 64, 0)), 0L);
        this.chests.put("13,64,0", Map.of(log, 41));
        assertTrue(this.storehouse.hasAvailable(this.miner, List.of(log)));
        this.chestsLoaded = false;
        assertFalse(this.storehouse.hasAvailable(this.miner, List.of(log)));
    }

    @Test
    void awakeCivilianFetchesOneActualStockedSwordForTheShelteredGuard() {
        var capture = provisionGuard();
        this.storehouse.tick(1L, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.transfers.size(), "the third shared chest supplies the sleeping guard");
        var request = this.core.inventory.transfers.getFirst();
        assertEquals(this.forester.actorId(), request.actorId());
        assertEquals(ContainerTransferDirection.WITHDRAW, request.direction());
        assertEquals(16.5D, request.container().x());
        assertEquals(this.woodenSword, request.item());
        assertEquals(1, request.amount());
        assertTrue(this.core.inventory.crafts.isEmpty());
        assertEquals(0, this.core.inventory.count(this.forester.actorId(), this.woodenSword.value()));
        this.core.inventory.completeTransfer();
        this.chests.put("16,64,0", Map.of());
        this.storehouse.tick(2L, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.count(this.forester.actorId(), this.woodenSword.value()));
        assertEquals(0, this.core.inventory.count(this.shelteredGuard.actorId(), this.woodenSword.value()));
        assertEquals(7, this.core.inventory.count(this.forester.actorId(), "minecraft:bread"));
        assertTrue(this.storehouse.activeActorIds().isEmpty());
    }

    @Test
    void competingShelteredGuardsDoNotDoubleClaimTheSwordAndCancelledApproachMovesNothing() {
        var second = VillagerResidentViews.view(this.world, 19, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.SLEEPING, false);
        var capture = provisionGuard(this.miner, second);
        var sheltered = new java.util.HashSet<>(Set.of(this.shelteredGuard.actorId(), second.actorId()));
        this.storehouse.supplyShelteredGuards(() -> Set.copyOf(sheltered));
        this.storehouse.tick(1L, capture, Set.of(), Set.of());
        this.storehouse.tick(41L, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.transfers.size());
        var firstCarrier = this.core.inventory.transfers.getFirst().actorId();
        sheltered.clear();
        this.storehouse.tick(42L, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.cancelled.size());
        assertEquals(0, this.core.inventory.count(firstCarrier, this.woodenSword.value()));
        assertTrue(this.storehouse.activeActorIds().isEmpty());
        assertEquals(1, this.chests.get("16,64,0").get(this.woodenSword));
    }

    @Test
    void vanishedStockMovesNothingAndANewlyArmedCarrierPreventsADuplicateBeforeShelterRefresh() {
        var capture = provisionGuard(this.miner);
        this.chests.put("16,64,0", Map.of(this.woodenSword, 2));
        this.storehouse.tick(1L, capture, Set.of(), Set.of());
        var firstCarrier = this.core.inventory.transfers.getFirst().actorId();
        this.chests.clear();
        this.core.inventory.failTransfer("item_unavailable");
        this.storehouse.tick(2L, capture, Set.of(), Set.of());
        assertEquals(0, this.core.inventory.count(firstCarrier, this.woodenSword.value()));
        this.chests.put("16,64,0", Map.of(this.woodenSword, 2));
        this.storehouse.tick(41L, capture, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.transfers.size());
        var currentCarrier = this.core.inventory.transfers.getLast().actorId();
        this.core.inventory.completeTransfer();
        this.chests.put("16,64,0", Map.of(this.woodenSword, 1));
        this.storehouse.tick(42L, capture, Set.of(), Set.of());
        // A stale sleeping capture and a second sword must not send another resident.
        this.storehouse.tick(242L, capture, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.transfers.size());
        assertEquals(1, this.core.inventory.count(currentCarrier, this.woodenSword.value()));
        assertEquals(1, this.chests.get("16,64,0").get(this.woodenSword));
    }

    @Test
    void urgentFoodKeepsPriorityAndAnUnreadOrEmptyChestCannotSupplyAShelteredGuard() {
        var capture = provisionGuard();
        this.chestsLoaded = false;
        this.storehouse.tick(1L, capture, Set.of(), Set.of());
        this.chestsLoaded = true;
        this.chests.clear();
        this.storehouse.tick(41L, capture, Set.of(), Set.of());
        assertTrue(this.core.inventory.transfers.isEmpty());
        this.chests.put("16,64,0", Map.of(this.woodenSword, 1, new ItemKey("minecraft:bread"), 2));
        this.core.inventory.carry(this.forester.actorId(), "minecraft:bread", 0);
        this.lists.tick(1L + VillagerWishlists.REFRESH_TICKS, capture);
        this.storehouse.foodOnlyFor(id -> id.equals(this.forester.actorId()));
        this.storehouse.tick(241L, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.transfers.size());
        assertEquals(new ItemKey("minecraft:bread"), this.core.inventory.transfers.getFirst().item());
        assertEquals(2, this.core.inventory.transfers.getFirst().amount());
        assertEquals(0, this.core.inventory.count(this.forester.actorId(), this.woodenSword.value()));
    }

    @Test
    void fundedLastLotIsCountedOnceBeforeTheCurrentVillageNeedsAreAllocated() {
        final ItemKey dirt = new ItemKey("minecraft:dirt");
        final var wishes = new ArrayList<ai.epic.villagers.api.VillagerWish>();
        var store = new VillagerStorehouse(core.inventory, core.workOutcomes(), catalog,
            (w,x,y,z) -> Map.of(), actor -> ai.epic.core.api.ApiResult.success(List.copyOf(wishes)),
            actor -> {}, Logger.getLogger("test"));
        var capture = VillagerResidentViews.capture(5,miner);
        var held = new ai.epic.core.api.trade.ExchangeLine(dirt,15);
        assertTrue(store.forSale(miner,capture).isEmpty());
        assertEquals(15,store.forSaleWithCargo(miner,capture,held).get(dirt));
        wishes.add(new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            ai.epic.villagers.api.VillagerWishPurpose.BUILDING,List.of(dirt),5,0,"repair a damaged house"));
        assertEquals(10,store.forSaleWithCargo(miner,capture,held).get(dirt));
        assertTrue(store.forSale(miner,capture).isEmpty());
    }

    @Test
    void wantsTakeOnlyWhatLiesAboveANeighboursOpenNeedAndSayOnceWhatTheyWaitBehind() {
        // Sandwall: twelve birch logs land; the crafter's hoe order still lacks two; six residents each want two blocks
        // to barricade with, logs among them. Whoever's turn comes first, the barricades take at most ten.
        final ItemKey birch = new ItemKey("minecraft:birch_log");
        final List<ItemKey> logs = List.of(new ItemKey("minecraft:oak_log"), birch);
        final List<ItemKey> blocks = List.of(new ItemKey("minecraft:dirt"), new ItemKey("minecraft:oak_planks"), birch);
        final Map<ActorId, List<ai.epic.villagers.api.VillagerWish>> wishes = new HashMap<>();
        final List<VillagerResidentView> residents = new ArrayList<>();
        for (int bed = 0; bed < 6; bed++) {
            final VillagerResidentView keeper = VillagerResidentViews.view(
                this.world, 20 + bed, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
            residents.add(keeper);
            wishes.put(keeper.actorId(), List.of(new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.WANT,
                ai.epic.villagers.api.VillagerWishPurpose.BUILDING, blocks, 2, 0, "a resident keeps blocks to barricade the door in a raid")));
        }
        final VillagerResidentView crafter = VillagerResidentViews.view(
            this.world, 40, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        residents.add(crafter);
        wishes.put(crafter.actorId(), List.of(new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            ai.epic.villagers.api.VillagerWishPurpose.BUILDING, logs, 2, 0, "a crafter needs logs to make minecraft:wooden_hoe")));
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(birch, 12));
        final List<String> logged = new ArrayList<>();
        final Logger logger = Logger.getLogger("test.storehouse-needs");
        logger.setUseParentHandlers(false);
        logger.addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                logged.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        final VillagerStorehouse store = new VillagerStorehouse(
            this.core.inventory, this.core.workOutcomes(), this.catalog,
            (chestWorld, x, y, z) -> this.chests.getOrDefault(x + "," + y + "," + z, Map.of()),
            actorId -> ai.epic.core.api.ApiResult.success(wishes.getOrDefault(actorId, List.of())), actorId -> { }, logger);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, residents.toArray(VillagerResidentView[]::new));

        // The crafter is at its table for the first checks, so every keeper's turn comes before his.
        for (int check = 0; check < 20; check++) {
            store.tick(1L + check * VillagerStorehouse.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of(crafter.actorId()));
        }
        assertEquals(10, this.core.inventory.transfers.stream().mapToInt(transfer -> transfer.amount()).sum(), "two held back for the hoe");
        for (int check = 20; check < 30; check++) {
            store.tick(1L + check * VillagerStorehouse.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        }
        final int toBarricades = this.core.inventory.transfers.stream()
            .filter(transfer -> !transfer.actorId().equals(crafter.actorId())).mapToInt(transfer -> transfer.amount()).sum();
        final int toCrafter = this.core.inventory.transfers.stream()
            .filter(transfer -> transfer.actorId().equals(crafter.actorId())).mapToInt(transfer -> transfer.amount()).sum();
        assertEquals(10, toBarricades, "the barricades take what lies above the hoe's two");
        assertEquals(2, toCrafter, "the crafter gets his two, whoever's turn came first");
        final long said = logged.stream().filter(line -> line.contains("waits behind Resident40's need (a crafter needs logs to make "
            + "minecraft:wooden_hoe)")).count();
        assertEquals(1L, said, "said once for the one keeper it held back: " + logged);
    }

    @Test
    void gearMadeForOneGuardIsTakenFromTheChestByThatGuardAlone() {
        // "Night guards first". Live 2026-11-29 on the test server: "iron_boots for Hazel", a night guard, reached a
        // chest and "Guard Ada puts on iron_boots", a day guard, as "copper_helmet for Hazel" went to Archer.
        final ItemKey boots = new ItemKey("minecraft:iron_boots");
        final ItemKey sword = new ItemKey("minecraft:stone_sword");
        final VillagerResidentView day = VillagerResidentViews.view(
            this.world, 20, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView night = VillagerResidentViews.view(
            this.world, 21, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, false);
        final Map<ActorId, List<ai.epic.villagers.api.VillagerWish>> wishes = new HashMap<>();
        for (VillagerResidentView guard : List.of(day, night)) {
            wishes.put(guard.actorId(), List.of(
                need(List.of(sword, new ItemKey("minecraft:wooden_sword")), 1, "a guard needs a sword"),
                new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.WANT,
                    ai.epic.villagers.api.VillagerWishPurpose.ARMOR, List.of(new ItemKey("minecraft:leather_boots"), boots), 1, 0,
                    "a guard wants boots")));
        }
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(boots, 1, sword, 1));
        final List<String> logged = new ArrayList<>();
        final Logger logger = Logger.getLogger("test.storehouse-made-gear");
        logger.setUseParentHandlers(false);
        logger.addHandler(new java.util.logging.Handler() {
            @Override public void publish(final java.util.logging.LogRecord record) { logged.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        final VillagerStorehouse store = new VillagerStorehouse(
            this.core.inventory, this.core.workOutcomes(), this.catalog,
            (chestWorld, x, y, z) -> this.chests.getOrDefault(x + "," + y + "," + z, Map.of()),
            actorId -> ai.epic.core.api.ApiResult.success(wishes.getOrDefault(actorId, List.of())), actorId -> { }, logger);
        final VillagerMadeGearShelf shelf = new VillagerMadeGearShelf();
        store.madeGear(shelf);
        shelf.stored("village-a", "12,64,0", boots, night.actorId());
        shelf.stored("village-a", "12,64,0", sword, night.actorId());
        shelf.stored("village-a", "12,64,0", new ItemKey("minecraft:stone_hoe"), night.actorId());
        assertEquals(0, shelf.keptForOthers(day.actorId(), "12,64,0", new ItemKey("minecraft:stone_hoe")), "only weapons and armour are kept so");
        assertEquals(Map.of(), store.forSale(day, VillagerResidentViews.capture(1L, day, night)).entrySet().stream()
            .filter(entry -> entry.getValue() > 0).collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)),
            "nor is a kept piece the store's to sell");

        // The day guard's turns: neither its need for a sword nor its want for boots takes what was made for the night guard.
        final VillagerResidentCapture dayOnly = VillagerResidentViews.capture(1L, day);
        for (int check = 0; check < 6; check++) {
            store.tick(1L + check * VillagerStorehouse.CHECK_PERIOD_TICKS, dayOnly, Set.of(), Set.of());
        }
        assertTrue(this.core.inventory.transfers.isEmpty(), "the day guard takes neither: " + this.core.inventory.transfers);
        assertEquals(2L, logged.stream().filter(line -> line.contains("leaves the minecraft:") && line.contains("it was made for")).count(),
            "said once for the sword and once for the boots: " + logged);

        // The night guard takes its sword, a need, first.
        final VillagerResidentCapture both = VillagerResidentViews.capture(1L, day, night);
        long tick = 1L + 6 * VillagerStorehouse.CHECK_PERIOD_TICKS;
        for (int check = 0; check < 6 && this.core.inventory.transfers.isEmpty(); check++) {
            store.tick(tick += VillagerStorehouse.CHECK_PERIOD_TICKS, both, Set.of(), Set.of());
        }
        assertEquals(1, this.core.inventory.transfers.size());
        assertEquals(night.actorId(), this.core.inventory.transfers.getFirst().actorId());
        assertEquals(sword, this.core.inventory.transfers.getFirst().item());

        // Once the night guard wishes for the boots no more, the crafters drop the record and anyone's want may take them.
        shelf.retain(piece -> false);
        this.chests.put("12,64,0", Map.of(boots, 1));
        for (int check = 0; check < 6 && this.core.inventory.transfers.size() < 2; check++) {
            store.tick(tick += VillagerStorehouse.CHECK_PERIOD_TICKS, dayOnly, Set.of(), Set.of());
        }
        assertEquals(day.actorId(), this.core.inventory.transfers.getLast().actorId());
        assertEquals(boots, this.core.inventory.transfers.getLast().item());
    }

    @Test
    void oneStarvingShortOfTheEdgeFetchesFoodFirstThenItsFoodWorkAndNothingElse() {
        // Raymond: food 6, starving, not at the edge; his hoe order lacks two logs; he also needs string and wants planks.
        final ItemKey birch = new ItemKey("minecraft:birch_log");
        final ItemKey bread = new ItemKey("minecraft:bread");
        final VillagerResidentView crafter = VillagerResidentViews.view(
            this.world, 40, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final ai.epic.villagers.api.VillagerWish food = new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            ai.epic.villagers.api.VillagerWishPurpose.FOOD, List.of(bread), 4, 0, "a resident needs food");
        final ai.epic.villagers.api.VillagerWish logs = new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            ai.epic.villagers.api.VillagerWishPurpose.BUILDING, List.of(birch), 2, 0, "a crafter needs logs to make minecraft:wooden_hoe");
        final ai.epic.villagers.api.VillagerWish string = new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            ai.epic.villagers.api.VillagerWishPurpose.BUILDING, List.of(new ItemKey("minecraft:string")), 3, 0, "a crafter needs string");
        final ai.epic.villagers.api.VillagerWish planks = new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.WANT,
            ai.epic.villagers.api.VillagerWishPurpose.BUILDING, List.of(birch), 2, 0, "a resident keeps blocks to barricade the door in a raid");
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(birch, 24, bread, 3, new ItemKey("minecraft:string"), 5));
        final boolean[] edge = {false};
        final VillagerStorehouse store = new VillagerStorehouse(
            this.core.inventory, this.core.workOutcomes(), this.catalog,
            (chestWorld, x, y, z) -> this.chests.getOrDefault(x + "," + y + "," + z, Map.of()),
            actorId -> ai.epic.core.api.ApiResult.success(List.of(string, logs, food, planks)), actorId -> { }, Logger.getLogger("test"));
        store.foodOnlyFor(actorId -> true);
        store.foodWorkFor(actorId -> edge[0], (actorId, wish) -> wish.equals(logs));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, crafter);

        store.tick(1L, capture, Set.of(), Set.of());
        assertEquals(bread, this.core.inventory.transfers.getLast().item(), "food first");
        this.core.inventory.completeTransfer();
        // No food left in the chests: the hoe's logs, not the string or the planks.
        this.chests.put("12,64,0", Map.of(birch, 24, new ItemKey("minecraft:string"), 5));
        store.tick(2L, capture, Set.of(), Set.of());
        final long next = 2L + VillagerStorehouse.CHECK_PERIOD_TICKS + VillagerStorehouse.AFTER_WITHDRAWAL_TICKS;
        store.tick(next, capture, Set.of(), Set.of());
        assertEquals(birch, this.core.inventory.transfers.getLast().item());
        assertEquals(2, this.core.inventory.transfers.getLast().amount());
        assertEquals(2, this.core.inventory.transfers.size());

        // At the edge: food or nothing.
        this.core.inventory.completeTransfer();
        edge[0] = true;
        store.tick(next + 1L, capture, Set.of(), Set.of());
        final long later = next + 1L + VillagerStorehouse.CHECK_PERIOD_TICKS + VillagerStorehouse.AFTER_WITHDRAWAL_TICKS;
        store.tick(later, capture, Set.of(), Set.of());
        store.tick(later + VillagerStorehouse.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.transfers.size(), "one at the edge fetches no logs");
    }

    @Test
    void onSiteBuilderDefersSpareFoodButCanWithdrawNeededFood() {
        final var bread = new ItemKey("minecraft:bread");
        final var farmer = VillagerResidentViews.view(this.world, 20, "farmer",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.catalog.observe("village-a", this.world.world(), List.of(new VillagerFeatureSighting(
            VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
        this.chests.put("12,64,0", Map.of(bread, 12));
        final var wish = new java.util.concurrent.atomic.AtomicReference<>(ai.epic.villagers.api.VillagerWishKind.WANT);
        final var store = new VillagerStorehouse(this.core.inventory, this.core.workOutcomes(), this.catalog,
            (chestWorld, x, y, z) -> this.chests.getOrDefault(x + "," + y + "," + z, Map.of()),
            actor -> ai.epic.core.api.ApiResult.success(List.of(new ai.epic.villagers.api.VillagerWish(wish.get(),
                ai.epic.villagers.api.VillagerWishPurpose.FOOD, List.of(bread), 5, 0, "food"))),
            actor -> { }, Logger.getLogger("test"));
        store.buildingOnSite(view -> view.actorId().equals(farmer.actorId()));
        final var capture = VillagerResidentViews.capture(1L, farmer);
        store.tick(1L, capture, Set.of(), Set.of());
        assertTrue(this.core.inventory.transfers.isEmpty());
        wish.set(ai.epic.villagers.api.VillagerWishKind.NEED);
        store.tick(1L + VillagerStorehouse.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(bread, this.core.inventory.transfers.getFirst().item());
    }

    @Test
    void noWantIsServedBeforeTheCraftersOrdersAreTaken() {
        // Eric at the wake: his barricade want went first, before Raymond's hoe order was taken.
        final ItemKey birch = new ItemKey("minecraft:birch_log");
        final VillagerResidentView keeper = VillagerResidentViews.view(
            this.world, 20, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(birch, 12));
        final boolean[] taken = {false};
        final VillagerStorehouse store = new VillagerStorehouse(
            this.core.inventory, this.core.workOutcomes(), this.catalog,
            (chestWorld, x, y, z) -> this.chests.getOrDefault(x + "," + y + "," + z, Map.of()),
            actorId -> ai.epic.core.api.ApiResult.success(List.of(new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.WANT,
                ai.epic.villagers.api.VillagerWishPurpose.BUILDING, List.of(birch), 2, 0, "a resident keeps blocks to barricade the door in a raid"))),
            actorId -> { }, Logger.getLogger("test"));
        store.wantsAfter(() -> taken[0]);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, keeper);
        store.tick(1L, capture, Set.of(), Set.of());
        assertTrue(this.core.inventory.transfers.isEmpty(), "the orders are not taken yet");
        taken[0] = true;
        store.tick(1L + VillagerStorehouse.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.transfers.getLast().amount());
    }

    @Test
    void onlyANeedItsResidentCouldBeServedNowHoldsAWantBack() {
        final ItemKey birch = new ItemKey("minecraft:birch_log");
        final ItemKey bread = new ItemKey("minecraft:bread");
        final ai.epic.villagers.api.VillagerWish fuel = need(List.of(birch), 2, "a smelter needs fuel to smelt minecraft:smooth_sandstone");
        final ai.epic.villagers.api.VillagerWish pickaxe = need(List.of(birch), 2, "a crafter needs logs to make minecraft:wooden_pickaxe");
        final ai.epic.villagers.api.VillagerWish hoe = need(List.of(birch), 2, "a crafter needs logs to make minecraft:wooden_hoe");
        final ai.epic.villagers.api.VillagerWish blocks = new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.WANT,
            ai.epic.villagers.api.VillagerWishPurpose.BUILDING, List.of(birch), 2, 0, "a resident keeps blocks to barricade the door in a raid");
        final ai.epic.villagers.api.VillagerWish hungerNeed = new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            ai.epic.villagers.api.VillagerWishPurpose.FOOD, List.of(bread), 2, 0, "a resident needs food");
        final ai.epic.villagers.api.VillagerWish foodWant = new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.WANT,
            ai.epic.villagers.api.VillagerWishPurpose.FOOD, List.of(bread), 2, 0, "a resident wants food to spare");
        // Case 1 and 2: Raymond starves short of the edge; his smelting fuel and his pickaxe's logs hold nothing back.
        assertEquals(2, this.taken(blocks, fuel, true, false, false));
        assertEquals(2, this.taken(blocks, pickaxe, true, false, false));
        // Case 3: his hoe's logs are his food work: they still hold.
        assertEquals(0, this.taken(blocks, hoe, true, false, true));
        // Case 4: at the edge his logs hold nothing back, his food need still holds food from a want.
        assertEquals(2, this.taken(blocks, hoe, true, true, true));
        assertEquals(0, this.taken(foodWant, hungerNeed, true, true, false));
        // Case 5: fed, his need holds as before.
        assertEquals(0, this.taken(blocks, fuel, false, false, false));
    }

    /** A keeper's want and a neighbour's need over two items in the chest: how many the keeper takes. */
    private int taken(
        final ai.epic.villagers.api.VillagerWish want, final ai.epic.villagers.api.VillagerWish need, final boolean hungry,
        final boolean edge, final boolean foodWork
    ) {
        this.core.inventory.transfers.clear();
        final VillagerResidentView keeper = VillagerResidentViews.view(
            this.world, 20, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView raymond = VillagerResidentViews.view(
            this.world, 40, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(want.accepted().getFirst(), 2));
        final VillagerStorehouse store = new VillagerStorehouse(
            this.core.inventory, this.core.workOutcomes(), this.catalog,
            (chestWorld, x, y, z) -> this.chests.getOrDefault(x + "," + y + "," + z, Map.of()),
            actorId -> ai.epic.core.api.ApiResult.success(actorId.equals(keeper.actorId()) ? List.of(want) : List.of(need)),
            actorId -> { }, Logger.getLogger("test"));
        store.foodOnlyFor(actorId -> hungry && actorId.equals(raymond.actorId()));
        store.foodWorkFor(actorId -> edge && actorId.equals(raymond.actorId()),
            (actorId, wish) -> foodWork && actorId.equals(raymond.actorId()) && wish.equals(need));
        // Raymond is busy this second, which does not count; the keeper's turn is the only one.
        store.tick(1L, VillagerResidentViews.capture(1L, keeper, raymond), Set.of(), Set.of(raymond.actorId()));
        return this.core.inventory.transfers.stream().mapToInt(transfer -> transfer.amount()).sum();
    }

    /** What a resident with one wish takes from a chest of {@code cobblestone}, beside a miner who needs a stone pickaxe. */
    private int stoneTaken(final int cobblestone, final ai.epic.villagers.api.VillagerWish wish) {
        this.core.inventory.transfers.clear();
        final ItemKey stone = new ItemKey("minecraft:cobblestone");
        final VillagerResidentView taker = VillagerResidentViews.view(
            this.world, 20, "stone_mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
        this.chests.put("12,64,0", Map.of(stone, cobblestone));
        final var pickaxe = new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            ai.epic.villagers.api.VillagerWishPurpose.TOOL, List.of(new ItemKey("minecraft:stone_pickaxe"),
                new ItemKey("minecraft:iron_pickaxe")), 1, 0, "a miner needs a pickaxe of stone or better to dig for iron");
        final VillagerStorehouse store = new VillagerStorehouse(
            this.core.inventory, this.core.workOutcomes(), this.catalog,
            (chestWorld, x, y, z) -> this.chests.getOrDefault(x + "," + y + "," + z, Map.of()),
            actorId -> ai.epic.core.api.ApiResult.success(actorId.equals(taker.actorId()) ? List.of(wish) : List.of(pickaxe)),
            actorId -> { }, Logger.getLogger("test"));
        // The miner is busy, so the taker's turn is the only one.
        store.tick(1L, VillagerResidentViews.capture(1L, taker, this.miner), Set.of(), Set.of(this.miner.actorId()));
        return this.core.inventory.transfers.stream().mapToInt(transfer -> transfer.amount()).sum();
    }

    @Test
    void aBuilderLeavesTheStoneForAMinersPickaxeToDigForIron() {
        // Live 2026-12-01 on the test server: a builder took 15 cobblestone for the wall while the miner's stone pickaxe waited on 3.
        final List<ItemKey> stone = List.of(new ItemKey("minecraft:cobblestone"));
        assertEquals(7, this.stoneTaken(10, need(stone, 15, "a builder needs minecraft:cobblestone for the wall")));
        assertEquals(0, this.stoneTaken(3, need(stone, 15, "a builder needs minecraft:cobblestone for the wall")));
        assertEquals(0, this.stoneTaken(3, need(stone, 2, "a crafter needs cobblestone to make minecraft:stone_sword")));
        assertEquals(3, this.stoneTaken(3, need(stone, 3, "a crafter needs cobblestone to make minecraft:stone_pickaxe")),
            "the pickaxe's own crafter takes the stone kept for it");
    }

    private static ai.epic.villagers.api.VillagerWish need(final List<ItemKey> items, final int amount, final String reason) {
        return new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            ai.epic.villagers.api.VillagerWishPurpose.BUILDING, items, amount, 0, reason);
    }

    @Test
    void aNeedThatEndedOrWhoseOwnerIsGoneHoldsNothingBack() {
        final ItemKey birch = new ItemKey("minecraft:birch_log");
        final VillagerResidentView keeper = VillagerResidentViews.view(
            this.world, 20, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView crafter = VillagerResidentViews.view(
            this.world, 40, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final Map<ActorId, List<ai.epic.villagers.api.VillagerWish>> wishes = new HashMap<>();
        wishes.put(keeper.actorId(), List.of(new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.WANT,
            ai.epic.villagers.api.VillagerWishPurpose.BUILDING, List.of(birch), 2, 0, "a resident keeps blocks to barricade the door in a raid")));
        wishes.put(crafter.actorId(), List.of(new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            ai.epic.villagers.api.VillagerWishPurpose.BUILDING, List.of(birch), 2, 0, "a crafter needs logs to make minecraft:wooden_hoe")));
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(birch, 2));
        final VillagerStorehouse store = new VillagerStorehouse(
            this.core.inventory, this.core.workOutcomes(), this.catalog,
            (chestWorld, x, y, z) -> this.chests.getOrDefault(x + "," + y + "," + z, Map.of()),
            actorId -> ai.epic.core.api.ApiResult.success(wishes.getOrDefault(actorId, List.of())), actorId -> { }, Logger.getLogger("test"));

        // The crafter is at its table: its open need keeps the two logs from the keeper.
        store.tick(1L, VillagerResidentViews.capture(1L, keeper, crafter), Set.of(), Set.of(crafter.actorId()));
        assertTrue(this.core.inventory.transfers.isEmpty());
        // The crafter is gone from the capture (dead, replaced): its need is no longer open.
        store.tick(1L + VillagerStorehouse.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(2L, keeper), Set.of(), Set.of());
        assertEquals(2, this.core.inventory.transfers.getLast().amount());

        // An order that ended leaves no wish: nothing is held back for it either.
        this.core.inventory.transfers.clear();
        final VillagerStorehouse again = new VillagerStorehouse(
            this.core.inventory, this.core.workOutcomes(), this.catalog,
            (chestWorld, x, y, z) -> this.chests.getOrDefault(x + "," + y + "," + z, Map.of()),
            actorId -> ai.epic.core.api.ApiResult.success(actorId.equals(crafter.actorId()) ? List.of() : wishes.get(actorId)),
            actorId -> { }, Logger.getLogger("test"));
        again.tick(1L, VillagerResidentViews.capture(1L, keeper, crafter), Set.of(), Set.of(crafter.actorId()));
        assertEquals(2, this.core.inventory.transfers.getLast().amount());
    }

    @Test
    void aChestNotLoadedIsNotATurnThatFoundNothing() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        this.chestsLoaded = false;
        this.storehouse.tick(1L, capture, Set.of(), Set.of());
        assertEquals(Long.MIN_VALUE, this.storehouse.unservedAt(this.miner.actorId()), "not read is not nothing there");

        this.chestsLoaded = true;
        this.storehouse.tick(1L + VillagerStorehouse.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(1L + VillagerStorehouse.CHECK_PERIOD_TICKS, this.storehouse.unservedAt(this.miner.actorId()), "an empty chest that was read is");
    }

    @Test
    void oneOnABreakForHungerIsServedFoodAndNothingElse() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        // A pickaxe, which the miner needs, and no food: one at the edge is not walked to the chest for the tool.
        this.chests.put("12,64,0", Map.of(new ItemKey("minecraft:stone_pickaxe"), 1));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        this.storehouse.foodOnlyFor(actorId -> true);
        this.storehouse.tick(1L, capture, Set.of(), Set.of());
        assertTrue(this.core.inventory.transfers.isEmpty());

        this.chests.put("12,64,0", Map.of(new ItemKey("minecraft:stone_pickaxe"), 1, new ItemKey("minecraft:bread"), 5));
        this.storehouse.tick(1L + VillagerStorehouse.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(new ItemKey("minecraft:bread"), this.core.inventory.transfers.getLast().item(), "food it does fetch");
    }

    @Test
    void twoResidentsNeverClaimMoreThanTheChestHolds() {
        final VillagerResidentView baker = VillagerResidentViews.view(
            this.world, 12, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(new ItemKey("minecraft:bread"), 5));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner, baker);
        this.lists.tick(1L, capture);

        this.storehouse.tick(1L, capture, Set.of(), Set.of());
        this.storehouse.tick(1L + VillagerStorehouse.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.transfers.size());
        assertEquals(5, this.core.inventory.transfers.stream().mapToInt(transfer -> transfer.amount()).sum());
    }

    @Test
    void takesWhatItMissesFromTheNearestChestThatHasIt() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(new ItemKey("minecraft:cobblestone"), 30));
        this.chests.put("20,64,0", Map.of(new ItemKey("minecraft:stone_pickaxe"), 2, new ItemKey("minecraft:bread"), 64));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);

        this.storehouse.tick(1L, capture, Set.of("village-a"), Set.of());
        assertTrue(this.core.inventory.transfers.isEmpty());
        this.storehouse.tick(1L + VillagerStorehouse.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());

        assertEquals(1, this.core.inventory.transfers.size());
        assertEquals(ContainerTransferDirection.WITHDRAW, this.core.inventory.transfers.getLast().direction());
        assertEquals(new ItemKey("minecraft:bread"), this.core.inventory.transfers.getLast().item());
        assertEquals(4, this.core.inventory.transfers.getLast().amount());
        assertEquals(20.5D, this.core.inventory.transfers.getLast().container().x());
        assertEquals(List.of(this.miner.actorId()), this.released);
        assertEquals(Set.of(this.miner.actorId()), this.storehouse.activeActorIds());

        this.core.inventory.completeTransfer();
        final long ended = 2L + VillagerStorehouse.CHECK_PERIOD_TICKS;
        this.storehouse.tick(ended, capture, Set.of(), Set.of());
        assertTrue(this.storehouse.activeActorIds().isEmpty());
        this.storehouse.tick(ended + VillagerStorehouse.CHECK_PERIOD_TICKS, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.transfers.size());
        this.lists.tick(1L + VillagerWishlists.REFRESH_TICKS, capture);
        this.storehouse.tick(ended + VillagerStorehouse.AFTER_WITHDRAWAL_TICKS, capture, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.transfers.size());
        assertEquals(new ItemKey("minecraft:stone_pickaxe"), this.core.inventory.transfers.getLast().item());
        assertEquals(1, this.core.inventory.transfers.getLast().amount());
    }

    @Test
    void immediateStandpointRefusalPassesOverOnlyTheBlockedChest() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 20, 64, 0)
        ), 0L);
        final ItemKey bread = new ItemKey("minecraft:bread");
        this.chests.put("12,64,0", Map.of(bread, 64));
        this.chests.put("20,64,0", Map.of(bread, 64));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        this.core.inventory.transferRefusal = ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, "no_interaction_standpoint", "fixture");
        this.storehouse.tick(1L, capture, Set.of(), Set.of());
        assertTrue(this.core.inventory.transfers.isEmpty());

        this.core.inventory.transferRefusal = null;
        final long retry = 1L + VillagerStorehouse.AFTER_REFUSAL_TICKS;
        this.lists.tick(retry, capture);
        this.storehouse.tick(retry, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.transfers.size());
        assertEquals(20.5D, this.core.inventory.transfers.getFirst().container().x());
    }

    @Test
    void aChestWhoseTransferTimesOutIsPassedOverNextTime() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(new ItemKey("minecraft:bread"), 64));
        this.chests.put("20,64,0", Map.of(new ItemKey("minecraft:bread"), 64));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);

        this.storehouse.tick(1L, capture, Set.of(), Set.of());
        assertEquals(12.5D, this.core.inventory.transfers.getLast().container().x());
        final long timedOut = 1L + VillagerStorehouse.TRANSFER_TIMEOUT_TICKS;
        this.storehouse.tick(timedOut, capture, Set.of(), Set.of());
        assertTrue(this.storehouse.activeActorIds().isEmpty());

        this.lists.tick(timedOut, capture);
        this.storehouse.tick(timedOut + VillagerStorehouse.AFTER_WITHDRAWAL_TICKS, capture, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.transfers.size());
        assertEquals(20.5D, this.core.inventory.transfers.getLast().container().x());
    }

    @Test
    void aChestCoreTimedOutApproachingIsPassedOverNextTime() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(new ItemKey("minecraft:bread"), 64));
        this.chests.put("20,64,0", Map.of(new ItemKey("minecraft:bread"), 64));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);

        this.storehouse.tick(1L, capture, Set.of(), Set.of());
        assertEquals(12.5D, this.core.inventory.transfers.getLast().container().x());
        this.core.inventory.failTransfer("approach_timed_out");
        this.storehouse.tick(41L, capture, Set.of(), Set.of());
        assertTrue(this.storehouse.activeActorIds().isEmpty());

        this.lists.tick(41L, capture);
        this.storehouse.tick(41L + VillagerStorehouse.AFTER_WITHDRAWAL_TICKS, capture, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.transfers.size());
        assertEquals(20.5D, this.core.inventory.transfers.getLast().container().x());
        assertTrue(VillagerStorehouse.approachEnded("container_transfer_failed_approach_failed_no_route"));
        assertTrue(!VillagerStorehouse.approachEnded("container_transfer_failed_cancelled"));
        assertTrue(!VillagerStorehouse.approachEnded("container_transfer_failed_approach_refused_planning_paused_for_server_pressure"),
            "Core's pause says nothing about the chest");
    }

    @Test
    void aChestIsNotPassedOverWhenItsWalkerDiedOnTheWay() {
        final VillagerResidentView baker = VillagerResidentViews.view(
            this.world, 12, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(new ItemKey("minecraft:bread"), 64));
        final VillagerResidentCapture both = VillagerResidentViews.capture(1L, this.miner, baker);
        this.lists.tick(1L, both);
        this.storehouse.tick(1L, VillagerResidentViews.capture(1L, this.miner), Set.of(), Set.of());
        assertEquals(1, this.core.inventory.transfers.size());

        this.core.inventory.failTransfer("approach_lost_navigation_request_not_found");
        final VillagerResidentCapture survivor = VillagerResidentViews.capture(41L, baker);
        this.storehouse.tick(41L, survivor, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.transfers.size(), "the baker still takes from that chest");
        assertEquals(baker.actorId(), this.core.inventory.transfers.getLast().actorId());
    }

    @Test
    void aHeldResidentsTransferIsCancelledAndItsChestIsNotPassedOver() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(new ItemKey("minecraft:bread"), 64));
        this.chests.put("20,64,0", Map.of(new ItemKey("minecraft:bread"), 64));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        this.storehouse.tick(1L, capture, Set.of(), Set.of());
        assertEquals(Set.of(this.miner.actorId()), this.storehouse.activeActorIds());

        assertTrue(this.storehouse.preempt(this.miner.actorId(), 2L));
        assertEquals(1, this.core.inventory.cancelled.size(), "the transfer is cancelled in Core (API 2.104)");
        assertTrue(this.storehouse.activeActorIds().isEmpty(), "the resident is free in the same pass");
        assertFalse(this.storehouse.preempt(this.miner.actorId(), 3L));

        this.lists.tick(2L + VillagerStorehouse.AFTER_WITHDRAWAL_TICKS, capture);
        this.storehouse.tick(2L + VillagerStorehouse.AFTER_WITHDRAWAL_TICKS, capture, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.transfers.size());
        assertEquals(12.5D, this.core.inventory.transfers.getLast().container().x(), "a cancelled trip does not pass the chest over");
    }

    @Test
    void aTransferCoreIsCommittingFinishesBeforeTheHeldResidentIsFree() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        this.chests.put("12,64,0", Map.of(new ItemKey("minecraft:bread"), 64));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, capture);
        this.storehouse.tick(1L, capture, Set.of(), Set.of());

        this.core.inventory.committing = true;
        assertFalse(this.storehouse.preempt(this.miner.actorId(), 2L));
        assertEquals(Set.of(this.miner.actorId()), this.storehouse.activeActorIds(), "Core finishes a committing transfer");
        this.core.inventory.completeTransfer();
        this.storehouse.tick(3L, capture, Set.of(), Set.of());
        assertTrue(this.storehouse.activeActorIds().isEmpty());
    }
}
