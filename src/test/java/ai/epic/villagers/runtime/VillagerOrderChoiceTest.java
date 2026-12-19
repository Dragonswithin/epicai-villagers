package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerOrderChoice}, the order a crafter takes: the five passes rank a hoe, a pickaxe, a
 * furnace, other needs and wants in that order; the first pass with a wish is picked, a wish set aside or ordered by
 * another crafter is passed over; with materials nowhere an order that could move is preferred; and an order in hand
 * gives way to an earlier one, or with its own materials nowhere to one whose are, never to the same item.
 * A wheat or hay order, each made only from the other, is taken only with its input in the chests or the crafter's pockets.
 * So is a string order, made only of wool; an order that lacks string can move on the village's wool; and wool a bed order
 * under way still asks for funds no string.
 * Among a village's guards the night guards are ordered gear first, and a piece a chest keeps for one guard covers no other's wish.
 * Storage controls count native standpoint resolutions and verify when the current ingredient bill requires other residents' inventories.
 */
final class VillagerOrderChoiceTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView carpenter = VillagerResidentViews.view(
        this.world, 10, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView miner = VillagerResidentViews.view(
        this.world, 12, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final Map<ActorId, List<VillagerWish>> wishes = new HashMap<>();
    private final Map<ActorId, Integer> wishReads = new HashMap<>();
    private Function<ActorId, ApiResult<List<VillagerWish>>> fullWishes =
        actor -> ApiResult.success(this.wishes.getOrDefault(actor, List.of()));
    private boolean bulkContents;
    private ActorId emergencyBaker;
    private int contentsReads, individualCountReads, allChestsRead;

    private final Set<ActorId> edge = new HashSet<>();
    private final Map<ItemKey, Integer> chests = new HashMap<>();
    private VillagerChestReads nativeStorage;
    private int storageResolutions;
    private final VillagerFeatureStandpointResolver resolver = new VillagerFeatureStandpointResolver();
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> {
        if (kind == VillagerVillageFeatureKind.STORAGE) {
            storageResolutions++;
            return resolver.resolve(kind, w, x, y, z);
        }
        return new Location(w, x + 0.5D, y, z + 0.5D);
    });
    private final VillagerOrderChoice choice = new VillagerOrderChoice(
        this.core.inventory,
        this.catalog,
        new VillagerWorkstationBlocks(new VillagerWorkstationBlocks.Cells() {
            @Override
            public Optional<String> key(final World cellWorld, final int x, final int y, final int z) {
                return Optional.of(y < 64 ? "minecraft:dirt" : "minecraft:air");
            }

            @Override
            public boolean solid(final World cellWorld, final int x, final int y, final int z) {
                return y < 64;
            }
        }),
        actorId -> {
            this.wishReads.merge(actorId, 1, Integer::sum);
            return this.fullWishes.apply(actorId);
        },
        crafter -> false,
        new VillagerOrderChoice.Book() {
            @Override
            public boolean ordered(final String villageKey, final ActorId receiver, final VillagerWish wish) {
                return false;
            }

            @Override
            public boolean bakesAsFarmer(final VillagerResidentView crafter, final VillagerResidentCapture capture) {
                return crafter.actorId().equals(emergencyBaker);
            }

            @Override
            public boolean chestsRead(final VillagerOrderChoice.Look look) {
                if (nativeStorage != null) return nativeStorage.whole(look.storageSites());
                allChestsRead++;
                return true;
            }

            @Override
            public boolean villageHolds(final VillagerResidentView crafter, final ItemKey item) {
                return VillagerOrderChoiceTest.this.chests.getOrDefault(item, 0) > 0;
            }

            @Override
            public int villageCount(final VillagerResidentView crafter, final ItemKey item) {
                individualCountReads++;
                return VillagerOrderChoiceTest.this.chests.getOrDefault(item, 0);
            }

            @Override
            public Optional<Map<ItemKey, Integer>> chestContents(final VillagerOrderChoice.Look look) {
                if (nativeStorage != null) return Optional.of(nativeStorage.contents(look.storageSites()));
                if (!bulkContents) { return Optional.empty(); }
                contentsReads++;
                return Optional.of(Map.copyOf(chests));
            }

            @Override
            public boolean atTheEdge(final ActorId actorId) {
                return VillagerOrderChoiceTest.this.edge.contains(actorId);
            }

            @Override
            public int keptForOthers(final String villageKey, final ActorId receiver, final ItemKey item) {
                return item.equals(keptItem) && !receiver.equals(keptFor) ? 1 : 0;
            }

            @Override
            public Map<ItemKey, Integer> woolForBeds(final String villageKey, final ActorId crafter) {
                return Map.copyOf(VillagerOrderChoiceTest.this.bedWool);
            }
        });
    /** Wool a bed order under way in the village still asks for, as {@link VillagerCrafting} would say; none by default. */
    private final Map<ItemKey, Integer> bedWool = new HashMap<>();
    /** A piece in the chests that was made for one resident, as {@link VillagerMadeGearShelf} would say; none by default. */
    private ItemKey keptItem;
    private ActorId keptFor;

    @Test
    void thePassesRankAHoeAPickaxeAFurnaceNeedsAndWants() {
        assertEquals(0, VillagerOrderChoice.rank(new ItemKey("minecraft:wooden_hoe"), false));
        assertEquals(1, VillagerOrderChoice.rank(new ItemKey("minecraft:stone_pickaxe"), false));
        assertEquals(2, VillagerOrderChoice.rank(VillagerCrafting.FURNACE, false));
        assertEquals(3, VillagerOrderChoice.rank(new ItemKey("minecraft:wooden_axe"), false));
        assertEquals(4, VillagerOrderChoice.rank(new ItemKey("minecraft:wooden_hoe"), true));
        assertEquals("a hoe", VillagerOrderChoice.PASS_NAMES.getFirst());
    }

    @Test
    void theHoeIsPickedBeforeThePickaxeAndAShelvedWishIsPassedOver() {
        this.wishes.put(this.miner.actorId(), List.of(tool("minecraft:wooden_pickaxe")));
        this.wishes.put(this.farmer.actorId(), List.of(tool("minecraft:wooden_hoe")));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner, this.farmer);
        final VillagerOrderChoice.Pick first = this.choice.pick(this.carpenter, capture, Map.of(), 1L, 0, 4, false).orElseThrow();
        assertEquals(new ItemKey("minecraft:wooden_hoe"), first.target());
        assertEquals(this.farmer.actorId(), first.receiver().actorId());

        this.choice.shelve(this.farmer.actorId(), new ItemKey("minecraft:wooden_hoe"), false, 1L);
        assertEquals(new ItemKey("minecraft:wooden_pickaxe"),
            this.choice.pick(this.carpenter, capture, Map.of(), 2L, 0, 4, false).orElseThrow().target());
        assertEquals(new ItemKey("minecraft:wooden_hoe"), this.choice.pick(this.carpenter, capture, Map.of(),
            1L + VillagerOrderChoice.NEED_SHELVED_TICKS, 0, 4, false).orElseThrow().target(), "a need is set aside only so long");
    }

    @Test
    void missingMaterialsCooldownReopensARequiredPickaxeWhenLogsArrive() {
        final var wish = tool("minecraft:wooden_pickaxe");
        final var pickaxe = wish.accepted().getFirst();
        this.wishes.put(this.miner.actorId(), List.of(wish));
        final var capture = VillagerResidentViews.capture(1, this.carpenter, this.miner, this.farmer);
        final var carried = Map.of(new ItemKey("minecraft:crafting_table"), 1);
        this.choice.shelve(this.miner.actorId(), pickaxe, false, 1, true);

        assertTrue(this.choice.newOrder(this.carpenter, capture, carried, 2, 4).isEmpty());
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:jungle_log", 2);
        assertEquals(pickaxe, this.choice.newOrder(this.carpenter, capture, carried, 3, 4).orElseThrow().target());

        this.choice.shelve(this.miner.actorId(), pickaxe, false, 3);
        assertTrue(this.choice.newOrder(this.carpenter, capture, carried, 4, 4).isEmpty());
    }

    @Test
    void aHeldPickaxeOnlyCoversTheMinerWhenTheHolderCanSupplyIt() {
        final var wish = tool("minecraft:wooden_pickaxe");
        final var item = wish.accepted().getFirst();
        this.wishes.put(this.miner.actorId(), List.of(wish));
        this.core.inventory.carry(this.farmer.actorId(), item.value(), 1);
        final var capture = VillagerResidentViews.capture(1, this.carpenter, this.miner, this.farmer);
        this.choice.pickaxeSupply((giver, receiver, need) -> false);
        assertEquals(this.miner.actorId(),
            this.choice.pick(this.carpenter, capture, Map.of(), 1, 1, 1, false).orElseThrow().receiver().actorId());

        this.choice.pickaxeSupply((giver, receiver, need) ->
            giver.actorId().equals(this.farmer.actorId()) && receiver.actorId().equals(this.miner.actorId())
                && need.equals(wish));
        assertTrue(this.choice.pick(this.carpenter, capture, Map.of(), 2, 1, 1, false).isEmpty());
    }

    @Test
    void aWheatOrHayOrderIsTakenOnlyWhenItsInputIsInTheChestsOrTheCraftersPockets() {
        // Live 2026-11-29 on the test server: "wheat for Frederick ... needs [3 hay bales]", "Willa takes hay_block for Faye ...
        // needs [27 wheat]", "Morgan takes wheat for Faye": 56 of 123 orders went round so and none was made.
        final ItemKey wheat = new ItemKey("minecraft:wheat");
        final ItemKey hay = new ItemKey("minecraft:hay_block");
        final VillagerWish bedWheat = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(wheat), 27, 0,
            "a resident needs wheat to make its own spare straw guest bed");
        final VillagerWish orderHay = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(hay), 3, 0,
            "a crafter needs hay bales to make minecraft:wheat");
        final var capture = VillagerResidentViews.capture(1, this.carpenter, this.miner, this.farmer);

        this.wishes.put(this.miner.actorId(), List.of(bedWheat));
        assertTrue(this.choice.newOrder(this.carpenter, capture, Map.of(), 1, 4).isEmpty(), "no hay anywhere: no wheat order");
        assertTrue(this.choice.pick(this.carpenter, capture, Map.of(), 1, 0, 4, false).isEmpty(), "nor one that only waits");
        this.core.inventory.carry(this.farmer.actorId(), hay.value(), 3);
        assertTrue(this.choice.newOrder(this.carpenter, capture, Map.of(), 1, 4).isEmpty(), "a neighbour's pockets do not fund it");
        this.chests.put(hay, 2);
        assertTrue(this.choice.newOrder(this.carpenter, capture, Map.of(), 1, 4).isEmpty(), "two bales do not unpack to 27 wheat");
        this.chests.put(hay, 3);
        assertEquals(wheat, this.choice.newOrder(this.carpenter, capture, Map.of(), 1, 4).orElseThrow().target(), "hay in the chests");
        this.chests.clear();
        assertEquals(wheat, this.choice.newOrder(this.carpenter, capture, Map.of(hay, 3), 1, 4).orElseThrow().target(),
            "hay in its own pockets");

        this.wishes.put(this.miner.actorId(), List.of(orderHay));
        final Map<ItemKey, Integer> table = Map.of(new ItemKey("minecraft:crafting_table"), 1);
        assertTrue(this.choice.newOrder(this.carpenter, capture, table, 1, 4).isEmpty(), "no wheat anywhere: no hay order");
        this.chests.put(wheat, 26);
        assertTrue(this.choice.newOrder(this.carpenter, capture, table, 1, 4).isEmpty(), "26 wheat pack no third bale");
        this.chests.put(wheat, 27);
        assertEquals(hay, this.choice.newOrder(this.carpenter, capture, table, 1, 4).orElseThrow().target(), "wheat in the chests");
    }

    @Test
    void aStringOrderIsTakenOnlyWhenItsWoolIsInTheChestsOrTheCraftersPockets() {
        // "Sheep's wool can be crafted into string". String's only recipe takes wool, which nobody makes:
        // an order taken without wool would only ask for wool while the string is still gathered and traded.
        final ItemKey string = new ItemKey("minecraft:string");
        final ItemKey white = new ItemKey("minecraft:white_wool");
        final ItemKey brown = new ItemKey("minecraft:brown_wool");
        final VillagerWish rodString = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(string), 2, 0,
            "a crafter needs string to make minecraft:fishing_rod");
        final var capture = VillagerResidentViews.capture(1, this.carpenter, this.miner, this.farmer);
        this.wishes.put(this.miner.actorId(), List.of(rodString));
        for (boolean bulk : List.of(false, true)) {
            // Once by single counts and once by one read of the chests' contents, as the host installs it.
            this.bulkContents = bulk;
            this.chests.clear();
            final var none = this.choice.look(this.carpenter, capture);
            assertTrue(none.newOrder(Map.of(), 1, 4).isEmpty(), "no wool anywhere: no string order");
            assertEquals(List.of(string), none.unfunded().stream().map(VillagerOrderChoice.Pick::target).toList(),
                "passed over for want of wool, for the crafters' line");
            assertTrue(this.choice.pick(this.carpenter, capture, Map.of(), 1, 0, 4, false).isEmpty(), "nor one that only waits");
            this.core.inventory.carry(this.farmer.actorId(), white.value(), 3);
            assertTrue(this.choice.newOrder(this.carpenter, capture, Map.of(), 1, 4).isEmpty(), "a neighbour's pockets do not fund it");
            this.core.inventory.carry(this.farmer.actorId(), white.value(), 0);
            this.chests.put(brown, 1);
            assertEquals(string, this.choice.newOrder(this.carpenter, capture, Map.of(), 1, 4).orElseThrow().target(),
                "one wool of any colour in the chests makes the two string");
            this.chests.clear();
            assertEquals(string, this.choice.newOrder(this.carpenter, capture, Map.of(white, 1), 1, 4).orElseThrow().target(),
                "wool in its own pockets");
        }

        // A lead's five string take two wool: one does not fund the order, one of each of two colours does.
        this.wishes.put(this.miner.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(string), 5, 0, "a crafter needs string to make minecraft:lead")));
        this.chests.put(brown, 1);
        assertTrue(this.choice.newOrder(this.carpenter, capture, Map.of(), 1, 4).isEmpty(), "one wool makes four string, not five");
        this.chests.put(white, 1);
        assertEquals(string, this.choice.newOrder(this.carpenter, capture, Map.of(), 1, 4).orElseThrow().target());

        // Wool a bed order under way still asks for is the bed's: the white wool funds no string, the brown still does.
        this.bedWool.put(white, 3);
        this.chests.put(white, 3);
        this.chests.remove(brown);
        assertTrue(this.choice.newOrder(this.carpenter, capture, Map.of(), 1, 4).isEmpty(), "three white wool, all for the bed");
        this.chests.put(white, 5);
        assertEquals(string, this.choice.newOrder(this.carpenter, capture, Map.of(), 1, 4).orElseThrow().target(),
            "two beyond the bed's three");
    }

    @Test
    void anOrderThatLacksStringCanMoveOnTheVillagesWoolAndWaitsOnStringWithout() {
        final ItemKey rod = new ItemKey("minecraft:fishing_rod");
        final ItemKey white = new ItemKey("minecraft:white_wool");
        final var capture = VillagerResidentViews.capture(1, this.carpenter, this.miner, this.farmer);
        final Map<ItemKey, Integer> carried = Map.of(new ItemKey("minecraft:stick"), 3, new ItemKey("minecraft:crafting_table"), 1);
        assertFalse(this.choice.movable(rod, 1, this.carpenter, capture, carried), "no string and no wool in the village");
        assertEquals(0, this.choice.spareWool(this.carpenter, capture));
        this.chests.put(white, 1);
        assertEquals(1, this.choice.spareWool(this.carpenter, capture));
        assertTrue(this.choice.movable(rod, 1, this.carpenter, capture, carried), "its string is made of the chest's wool");
        this.bedWool.put(white, 3);
        assertEquals(0, this.choice.spareWool(this.carpenter, capture), "a bed order under way asks for more than the chests hold");
        assertFalse(this.choice.movable(rod, 1, this.carpenter, capture, carried), "the bed's wool makes no string");
        this.chests.put(new ItemKey("minecraft:string"), 2);
        assertTrue(this.choice.movable(rod, 1, this.carpenter, capture, carried), "string in the chests moves it as before");
    }

    @Test
    void aVillagesNightGuardsAreOrderedGearBeforeItsDayGuards() {
        // "Night guards first". Live 2026-11-29 on the test server: neither village had a night watch; a night
        // guard without sword and armour keeps civilian hours, and gear was ordered for guards by their actor ids.
        final VillagerResidentView low = VillagerResidentViews.view(this.world, 20, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView high = VillagerResidentViews.view(this.world, 21, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, false);
        // The day guard is the one whose actor id comes first, so only the rule can put the night guard before it.
        final boolean lowFirst = low.actorId().toString().compareTo(high.actorId().toString()) < 0;
        final VillagerResidentView day = lowFirst ? low : high;
        final VillagerResidentView night = VillagerResidentViews.view(this.world, lowFirst ? 21 : 20, "guard",
            VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, false);
        assertTrue(day.actorId().toString().compareTo(night.actorId().toString()) < 0);
        final VillagerWish sword = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.WEAPON,
            List.of(new ItemKey("minecraft:stone_sword"), new ItemKey("minecraft:wooden_sword")), 1, 0, "a guard needs a sword");
        final VillagerWish shield = new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.WEAPON,
            List.of(new ItemKey("minecraft:shield")), 1, 0, "a guard wants a shield");
        final var capture = VillagerResidentViews.capture(1, this.carpenter, day, night, this.miner, this.farmer);

        this.wishes.put(day.actorId(), List.of(sword, shield));
        this.wishes.put(night.actorId(), List.of(sword, shield));
        final var firstSword = this.choice.pick(this.carpenter, capture, Map.of(), 1L, 0, 4, false).orElseThrow();
        assertEquals(sword, firstSword.wish());
        assertEquals(night.actorId(), firstSword.receiver().actorId(), "the village's first sword is the night guard's");
        this.wishes.put(day.actorId(), List.of(shield));
        this.wishes.put(night.actorId(), List.of(shield));
        assertEquals(night.actorId(), this.choice.pick(this.carpenter, capture, Map.of(), 1L, 0, 4, false).orElseThrow().receiver().actorId(),
            "and so is its first shield");
        this.wishes.remove(night.actorId());
        assertEquals(day.actorId(), this.choice.pick(this.carpenter, capture, Map.of(), 1L, 0, 4, false).orElseThrow().receiver().actorId(),
            "the day guard's turn comes once the night guard wants none");

        // Only the guards change places among themselves: everyone else keeps its own.
        final List<VillagerResidentView> byId = List.of(day, this.miner, night, this.farmer);
        assertEquals(List.of(night, this.miner, day, this.farmer), VillagerOrderChoice.nightGuardsFirst(byId));
        assertEquals(List.of(this.miner, this.farmer), VillagerOrderChoice.nightGuardsFirst(List.of(this.miner, this.farmer)));
    }

    @Test
    void aPieceTheChestKeepsForOneGuardDoesNotStandInForAnothers() {
        final ItemKey boots = new ItemKey("minecraft:leather_boots");
        final VillagerResidentView day = VillagerResidentViews.view(this.world, 20, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView night = VillagerResidentViews.view(this.world, 21, "guard", VillagerScheduleKind.NIGHT_GUARD,
            VillagerDailyPhase.ACTIVE, false);
        final VillagerWish want = new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.ARMOR, List.of(boots), 1, 0,
            "a guard wants boots");
        final var capture = VillagerResidentViews.capture(1, this.carpenter, day, night);
        this.wishes.put(day.actorId(), List.of(want));
        this.chests.put(boots, 1);
        assertTrue(this.choice.pick(this.carpenter, capture, Map.of(), 1L, 0, 4, false).isEmpty(),
            "a pair in the chest is fetched from there, and none is made beside it");
        // Made for the night guard, the pair is not the day guard's to fetch: its own is ordered.
        this.keptItem = boots;
        this.keptFor = night.actorId();
        assertEquals(day.actorId(), this.choice.pick(this.carpenter, capture, Map.of(), 1L, 0, 4, false).orElseThrow().receiver().actorId());
        this.wishes.remove(day.actorId());
        this.wishes.put(night.actorId(), List.of(want));
        assertTrue(this.choice.pick(this.carpenter, capture, Map.of(), 1L, 0, 4, false).isEmpty(), "the night guard fetches its own");
    }

    @Test
    void newOrderRemembersTheFirstWaitingWishWhileSearchingForAnyMovableOrder() {
        var hoe = tool("minecraft:wooden_hoe");
        var furnace = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(VillagerCrafting.FURNACE), 1, 0, "a furnace for the village");
        this.wishes.put(this.farmer.actorId(), List.of(hoe));
        this.wishes.put(this.miner.actorId(), List.of(furnace));
        var capture = VillagerResidentViews.capture(1, this.carpenter, this.miner, this.farmer);
        var carried = Map.of(new ItemKey("minecraft:crafting_table"), 1);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:crafting_table", 1);
        var empty = this.choice.newOrder(this.carpenter, capture, carried, 1, 4).orElseThrow();
        assertEquals(hoe, empty.wish());
        assertEquals(this.farmer.actorId(), empty.receiver().actorId());
        assertEquals(Map.of(this.miner.actorId(), 1, this.carpenter.actorId(), 1, this.farmer.actorId(), 1),
            this.wishReads, "one complete ranking also determines which order waits");
        this.chests.put(new ItemKey("minecraft:cobblestone"), 8);
        assertEquals(furnace, this.choice.newOrder(this.carpenter, capture, carried, 1, 4).orElseThrow().wish(),
            "newly available lower-ranked supplies beat the previous waiting order");
        assertEquals(hoe, this.choice.newOrder(this.carpenter, capture, carried, 1, 0).orElseThrow().wish(),
            "a hoe-only stand-in still cannot select outside its permitted pass");
        this.chests.put(new ItemKey("minecraft:oak_log"), 4);
        assertEquals(hoe, this.choice.newOrder(this.carpenter, capture, carried, 1, 4).orElseThrow().wish());
    }

    @Test
    void aPitShovelWantOrdersABasicShovelAfterNeedsAndDoesNotDuplicateCarriedTools() {
        final VillagerWish shovel = new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.TOOL,
            VillagerDirtPit.SHOVELS, 1, 0, "a pit digger wants a shovel");
        this.wishes.put(this.miner.actorId(), List.of(shovel));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner, this.farmer);
        final VillagerOrderChoice.Pick selected = this.choice.pick(this.carpenter, capture, Map.of(), 1L, 0, 4, false).orElseThrow();
        assertEquals(new ItemKey("minecraft:wooden_shovel"), selected.target());
        assertEquals(1, selected.amount());
        assertEquals(this.miner.actorId(), selected.receiver().actorId());
        assertFalse(this.choice.movable(selected.target(), 1, this.carpenter, capture, Map.of()), "no materials are invented");
        this.chests.put(new ItemKey("minecraft:oak_log"), 4);
        assertTrue(this.choice.movable(selected.target(), 1, this.carpenter, capture, Map.of()));
        this.wishes.put(this.farmer.actorId(), List.of(tool("minecraft:wooden_hoe")));
        assertEquals(new ItemKey("minecraft:wooden_hoe"),
            this.choice.pick(this.carpenter, capture, Map.of(), 2L, 0, 4, false).orElseThrow().target());
        this.wishes.remove(this.farmer.actorId());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_shovel", 1);
        assertTrue(this.choice.pick(this.carpenter, capture, Map.of(), 3L, 0, 4, false).isEmpty());
    }

    @Test
    void aStandInStillMakesOnlyBasicShovelsAndAStockedShovelCoversTheOrder() {
        final VillagerResidentView standIn = VillagerResidentViews.view(this.world, 8, "weaver",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, standIn, this.miner);
        this.wishes.put(this.miner.actorId(), List.of(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.TOOL,
            List.of(new ItemKey("minecraft:iron_shovel")), 1, 0, "iron shovel")));
        assertTrue(this.choice.pick(standIn, capture, Map.of(), 1L, 0, 4, false).isEmpty());
        this.wishes.put(this.miner.actorId(), List.of(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.TOOL,
            VillagerDirtPit.SHOVELS, 1, 0, "a pit digger wants a shovel")));
        assertEquals(new ItemKey("minecraft:wooden_shovel"),
            this.choice.pick(standIn, capture, Map.of(), 2L, 0, 4, false).orElseThrow().target());
        this.chests.put(new ItemKey("minecraft:wooden_shovel"), 1);
        assertTrue(this.choice.pick(standIn, capture, Map.of(), 3L, 0, 4, false).isEmpty());
    }

    @Test
    void lastCivilianCanMakeOneShelteringGuardsFirstSwordWhenARealMealIsReady() {
        var civilian = VillagerResidentViews.view(world,8,"forester",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        var guard = VillagerResidentViews.view(world,9,"guard",VillagerScheduleKind.DAY_GUARD,VillagerDailyPhase.SLEEPING,false);
        emergencyBaker = civilian.actorId();
        var capture = VillagerResidentViews.capture(1L,civilian,guard);
        var bread = new ItemKey("minecraft:bread");
        var sword = new ItemKey("minecraft:wooden_sword");
        var bow = new ItemKey("minecraft:bow");
        var meal = new VillagerWish(VillagerWishKind.NEED,VillagerWishPurpose.FOOD,List.of(bread),4,0,"a resident needs food");
        var weapon = new VillagerWish(VillagerWishKind.NEED,VillagerWishPurpose.WEAPON,List.of(sword),1,0,"a guard needs a sword");
        wishes.put(guard.actorId(),List.of(meal,weapon));
        core.inventory.counts.put(guard.actorId(),Map.of());
        chests.put(new ItemKey("minecraft:wheat"),3);
        final Map<ItemKey,Integer> materials = Map.of(new ItemKey("minecraft:oak_planks"),2,new ItemKey("minecraft:stick"),1,
            new ItemKey("minecraft:crafting_table"),1);
        assertEquals(bread,choice.pick(civilian,capture,materials,1L,0,4,false).orElseThrow().target());
        chests.put(bread,1);
        var original = choice.pick(civilian,capture,materials,2L,0,4,true).orElseThrow();
        assertEquals(sword,original.target()); assertEquals(guard.actorId(),original.receiver().actorId()); assertEquals(1,original.amount());
        edge.add(guard.actorId());
        assertEquals(bread,choice.pick(civilian,capture,materials,3L,0,4,false).orElseThrow().target());
        edge.clear(); core.inventory.counts.put(guard.actorId(),Map.of(bow,1));
        assertEquals(bread,choice.pick(civilian,capture,materials,4L,0,4,false).orElseThrow().target());
        core.inventory.counts.put(guard.actorId(),Map.of()); chests.clear();
        var bag = new HashMap<>(materials);
        bag.put(bread,ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED+1);
        assertEquals(sword,choice.pick(civilian,capture,bag,5L,0,4,false).orElseThrow().target());
        chests.put(sword,1);
        assertEquals(bread,choice.pick(civilian,capture,bag,6L,0,4,false).orElseThrow().target());
        chests.clear();
        var secondCivilian = VillagerResidentViews.capture(1L,civilian,guard,farmer);
        assertEquals(bread,choice.pick(civilian,secondCivilian,bag,7L,0,4,false).orElseThrow().target());
    }

    @Test
    void aBusyStandInKeepsItsShelterSwordExceptionAndAFreeCrafterStillFindsTheWorkOrder() {
        final var civilian = VillagerResidentViews.view(world, 8, "forester", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var guard = VillagerResidentViews.view(world, 9, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.SLEEPING, false);
        emergencyBaker = civilian.actorId();
        final var pair = VillagerResidentViews.capture(1, civilian, guard);
        final var table = new ItemKey("minecraft:crafting_table");
        final var bread = new ItemKey("minecraft:bread");
        core.inventory.carry(civilian.actorId(), bread.value(), 4);
        final var work = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(VillagerCrafting.FURNACE), 1, 0, "a smelter needs a furnace");
        final int[] workReads = {0};
        final var lists = new VillagerWishlists(core.inventory, actor -> true, actor -> {
            workReads[0]++;
            return actor.equals(guard.actorId()) ? List.of(work) : List.of();
        });
        fullWishes = lists::wishes;
        lists.tick(1, pair);
        final var stock = Map.of(table, 1, bread, 4, new ItemKey("minecraft:oak_planks"), 2, new ItemKey("minecraft:stick"), 1);
        chests.put(new ItemKey("minecraft:wheat"), 3);
        chests.put(bread, 1);
        final var emergency = choice.pick(civilian, pair, stock, 1, 0, 3, true).orElseThrow();
        assertEquals(new ItemKey("minecraft:wooden_sword"), emergency.target());
        assertEquals(guard.actorId(), emergency.receiver().actorId());
        workReads[0] = 0;
        assertTrue(choice.busyBakerNeed(civilian, pair, stock, 1, lists::observedRoleWishes).isEmpty(), "a movable shelter sword takes precedence over a loaf");
        edge.add(guard.actorId());
        final var meal = choice.busyBakerNeed(civilian, pair, stock, 41, lists::observedRoleWishes).orElseThrow();
        assertEquals(guard.resident().identityName(), meal.receiverName());
        final int busyReads = workReads[0];
        final var ordinary = VillagerResidentViews.capture(241, carpenter, guard);
        lists.tick(241, ordinary);
        final var pick = choice.newOrder(carpenter, ordinary,
            Map.of(table, 1, new ItemKey("minecraft:cobblestone"), 8), 241, 3).orElseThrow();
        assertEquals(VillagerCrafting.FURNACE, pick.target());
        assertEquals(guard.actorId(), pick.receiver().actorId());
        assertTrue(workReads[0] > busyReads, "the ordinary maker still considers the full current job wishes");
        assertEquals(0, busyReads, "the busy maker can decide both the sword and the meal from original role needs");
    }

    @Test
    void aBakersLoafGoesFirstToOneAtTheEdge() {
        // Minds' scout, 2026-11-14: Fallowmere's three loaves went to its baker while Reed stood at the edge of starving.
        final VillagerResidentView baker = VillagerResidentViews.view(
            this.world, 20, "baker", ai.epic.villagers.api.VillagerScheduleKind.STANDARD, ai.epic.villagers.api.VillagerDailyPhase.ACTIVE, false);
        final VillagerWish food = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.FOOD, List.of(new ItemKey("minecraft:bread")),
            4, 0, "a resident needs food");
        this.wishes.put(baker.actorId(), List.of(food));
        this.wishes.put(this.farmer.actorId(), List.of(food));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, this.farmer);
        final ActorId first = baker.actorId().toString().compareTo(this.farmer.actorId().toString()) < 0 ? baker.actorId() : this.farmer.actorId();
        assertEquals(first, this.choice.pick(baker, capture, Map.of(), 1L, 0, 4, false).orElseThrow().receiver().actorId(),
            "with nobody at the edge, by actor id");
        final ActorId other = first.equals(baker.actorId()) ? this.farmer.actorId() : baker.actorId();
        this.edge.add(other);
        assertEquals(other, this.choice.pick(baker, capture, Map.of(), 2L, 0, 4, false).orElseThrow().receiver().actorId(),
            "the one at the edge first");
    }

    @Test
    void anOrderInHandGivesWayToAnEarlierOneOrToOneThatCanMoveButNeverToTheSameItem() {
        this.wishes.put(this.farmer.actorId(), List.of(tool("minecraft:wooden_hoe")));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.farmer);
        // A furnace in hand, a hoe wished for: the hoe comes first.
        assertEquals(Optional.of("a hoe comes first"),
            this.choice.displacedBy(VillagerCrafting.FURNACE, false, false, this.carpenter, capture, Map.of(), 1L));
        // A hoe in hand gives way to nothing earlier, and never to another hoe.
        assertTrue(this.choice.displacedBy(new ItemKey("minecraft:wooden_hoe"), false, false, this.carpenter, capture, Map.of(), 1L).isEmpty());
        // Logs in the village move the hoe; with none, it cannot.
        assertFalse(this.choice.movable(new ItemKey("minecraft:wooden_hoe"), 1, this.carpenter, capture, Map.of()));
        this.chests.put(new ItemKey("minecraft:oak_log"), 4);
        assertTrue(this.choice.movable(new ItemKey("minecraft:wooden_hoe"), 1, this.carpenter, capture, Map.of()));
    }

    @Test
    void rawIronInTheVillageKeepsAShearsOrderThatWaitsOnIngots() {
        // Live 2026-12-03 on the test server: Firholt's shears order gave way beside 9 raw iron in its chests.
        final var shears = new ItemKey("minecraft:shears");
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.farmer);
        assertFalse(this.choice.movable(shears, 1, this.carpenter, capture, Map.of()));
        this.chests.put(new ItemKey("minecraft:raw_iron"), 1);
        assertFalse(this.choice.movable(shears, 1, this.carpenter, capture, Map.of()), "one raw iron is one ingot of two");
        this.chests.put(new ItemKey("minecraft:raw_iron"), 2);
        assertTrue(this.choice.movable(shears, 1, this.carpenter, capture, Map.of()));
        this.chests.clear();
        this.chests.put(new ItemKey("minecraft:oak_log"), 8);
        assertFalse(this.choice.movable(shears, 1, this.carpenter, capture, Map.of()), "only an ingot's own ore counts");
    }

    @Test
    void aSecondWishForTheHeldTargetCannotHideAnotherMovableNeedInTheSamePass() {
        final var gate = new ItemKey("minecraft:oak_fence_gate");
        final var ladder = new ItemKey("minecraft:ladder");
        final var capture = VillagerResidentViews.capture(1L, carpenter, farmer);
        wishes.put(farmer.actorId(), List.of(
            new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(gate), 1, 0, "a pen gate"),
            new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(ladder), 1, 0, "a ladder")));
        final var carried = Map.of(new ItemKey("minecraft:crafting_table"), 1, new ItemKey("minecraft:stick"), 7,
            new ItemKey("minecraft:oak_planks"), 2);

        assertEquals(gate, choice.pick(carpenter, capture, carried, 1L, 3, 3, true).orElseThrow().target());
        var decision = choice.reconsider(gate, 2, false, carpenter, capture, carried, 1L);
        assertFalse(decision.atHand(), "the held two-gate order still needs another log");
        assertEquals(Optional.of("its materials are not in the village, and those for minecraft:ladder are"),
            decision.reason());
    }

    @Test
    void reconsiderReadsEachRememberedChestSiteOnceForCompletenessAndIngredients() {
        final var capture = VillagerResidentViews.capture(1L, carpenter, miner, farmer);
        final String village = carpenter.villageKey();
        final var ownTable = Map.of(new ItemKey("minecraft:crafting_table"), 1);
        final var cobble = new ItemKey("minecraft:cobblestone");
        final var farStock = new HashMap<ItemKey, Integer>();
        final int[] nativeContents = {0}, loadedChecks = {0};
        nativeStorage = new VillagerChestReads(catalog, new VillagerStorehouse.ContentsReader() {
            @Override public boolean loaded(World w, int x, int y, int z) {
                loadedChecks[0]++;
                return w.isChunkLoaded(x >> 4, z >> 4);
            }
            @Override public Map<ItemKey, Integer> contents(World w, int x, int y, int z) {
                assertTrue(w.isChunkLoaded(x >> 4, z >> 4));
                nativeContents[0]++;
                return x == 36 ? Map.copyOf(farStock) : Map.of();
            }
        }, id -> world.world(), java.util.logging.Logger.getAnonymousLogger());
        for (int x : List.of(4, 36)) {
            world.set(x, 64, 4, org.bukkit.Material.CHEST);
            world.set(x - 1, 63, 4, org.bukkit.Material.GRASS_BLOCK);
        }
        catalog.observe(village, world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 4, 64, 4),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 36, 64, 4)), 1);
        storageResolutions = 0;

        assertFalse(choice.reconsider(VillagerCrafting.FURNACE, 1, false, carpenter, capture, ownTable, 40).atHand());
        int first = storageResolutions;
        assertEquals(2, nativeContents[0]);
        world.unloadedChunks.add("2,0");
        assertTrue(choice.reconsider(VillagerCrafting.FURNACE, 1, false, carpenter, capture, ownTable, 80).atHand(),
            "an unread chest keeps the existing order eligible");
        assertEquals(2, nativeContents[0], "no stock quantities are required with unknown storage");
        world.unloadedChunks.clear();
        farStock.put(cobble, 8);
        world.set(35, 63, 4, org.bukkit.Material.AIR);
        assertTrue(choice.reconsider(VillagerCrafting.FURNACE, 1, false, carpenter, capture, ownTable, 120).atHand(),
            "the newly stocked chest is readable even without a walkable approach");
        assertEquals(4, nativeContents[0]);
        world.set(36, 64, 4, org.bukkit.Material.STONE);
        assertFalse(choice.reconsider(VillagerCrafting.FURNACE, 1, false, carpenter, capture, ownTable, 160).atHand(),
            "a verified replacement removes only that storage site");
        assertEquals(5, nativeContents[0]);
        int beforeReady = storageResolutions;
        assertTrue(choice.reconsider(new ItemKey("minecraft:torch"), 1, false, carpenter, capture,
            Map.of(new ItemKey("minecraft:coal"), 1, new ItemKey("minecraft:stick"), 1), 200).atHand());
        assertEquals(beforeReady, storageResolutions, "a ready recipe with no competing wish skips the storage catalog");
        assertEquals(5, nativeContents[0]);
        assertEquals(12, loadedChecks[0], "both completeness and reading quantities still check native availability");
        assertEquals(List.of(2, 7), List.of(first, beforeReady),
            "resolutions across the first decision and all decisions, including the replaced chest");
    }

    @Test
    void reconsideringOneOrderReadsEachOwnerOnceAndTheNextDecisionSeesIncomingStockAndWishes() {
        this.bulkContents = true;
        final var capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner, this.farmer);
        final Map<ActorId, Integer> onceEach = Map.of(this.carpenter.actorId(), 1, this.miner.actorId(), 1, this.farmer.actorId(), 1);
        final var first = this.choice.reconsider(VillagerCrafting.FURNACE, 1, false, this.carpenter, capture, Map.of(), 1L);
        assertFalse(first.atHand());
        assertTrue(first.reason().isEmpty(), "all five passes exhausted");
        assertEquals(onceEach, this.wishReads);
        assertEquals(onceEach, this.core.inventory.aggregateReads);
        assertTrue(this.core.inventory.snapshotReads.isEmpty());
        assertEquals(1, this.contentsReads);
        assertEquals(1, this.allChestsRead);
        assertEquals(0, this.individualCountReads);

        // Another action supplied the furnace material and a higher-priority, movable hoe need before the next choice.
        this.chests.put(new ItemKey("minecraft:cobblestone"), 8);
        this.core.inventory.counts.put(this.miner.actorId(), Map.of(new ItemKey("minecraft:oak_log"), 4));
        this.wishes.put(this.farmer.actorId(), List.of(tool("minecraft:wooden_hoe")));
        this.wishReads.clear();
        this.core.inventory.aggregateReads.clear();
        final var next = this.choice.reconsider(VillagerCrafting.FURNACE, 1, false, this.carpenter, capture, Map.of(), 1L);
        assertTrue(next.atHand());
        assertEquals(Optional.of("a hoe comes first"), next.reason());
        assertEquals(1, this.wishReads.get(this.farmer.actorId()));
        assertEquals(onceEach, this.core.inventory.aggregateReads);
        assertTrue(this.core.inventory.snapshotReads.isEmpty());
        assertEquals(2, this.contentsReads);
        assertEquals(2, this.allChestsRead);
        assertEquals(0, this.individualCountReads);
    }

    @Test
    void readableStockCoversTheBillBeforeOtherPocketsAreNeeded() {
        bulkContents = true;
        final var capture = VillagerResidentViews.capture(40L, carpenter, miner, farmer);
        final var cobble = new ItemKey("minecraft:cobblestone");
        final var blackstone = new ItemKey("minecraft:blackstone");
        core.inventory.carry(carpenter.actorId(), "minecraft:crafting_table", 1);
        core.inventory.carry(carpenter.actorId(), cobble.value(), 3);
        chests.put(cobble, 3);
        chests.put(blackstone, 2);
        final var ready = new VillagerOrderChoice.Reconsideration(true, Optional.empty());
        assertEquals(ready, choice.reconsider(VillagerCrafting.FURNACE, 1, false, carpenter, capture, 40));
        final var stockedReads = Map.copyOf(core.inventory.aggregateReads);

        // Four in storage plus the three already budgeted in the maker's bill do not make eight.
        chests.put(blackstone, 1);
        core.inventory.aggregateReads.clear();
        assertEquals(new VillagerOrderChoice.Reconsideration(false, Optional.empty()),
            choice.reconsider(VillagerCrafting.FURNACE, 1, false, carpenter, capture, 40));
        final var allBags = Map.of(carpenter.actorId(), 1, miner.actorId(), 1, farmer.actorId(), 1);
        assertEquals(allBags, core.inventory.aggregateReads);

        // Another owner's delivery can make the same order available in a later decision in the same tick.
        core.inventory.carry(miner.actorId(), blackstone.value(), 1);
        core.inventory.aggregateReads.clear();
        assertEquals(ready, choice.reconsider(VillagerCrafting.FURNACE, 1, false, carpenter, capture, 40));
        assertEquals(allBags, core.inventory.aggregateReads);
        assertEquals(3, contentsReads);
        assertEquals(3, allChestsRead);
        assertEquals(Map.of(carpenter.actorId(), 1), stockedReads,
            "sufficient mixed chest stock needs only the maker's opening balance");
    }

    @Test
    void availableNeedOnlyReadsWorkThatCanDisplaceItAcrossTheSaltwickRoster() {
        // The nine roles and schedules are the original Saltwick roster. Supplies and orders are controlled inputs.
        final var residents = new VillagerResidentView[] {
            VillagerResidentViews.view(world, 1, "carpenter", VillagerScheduleKind.NIGHT_OWL, VillagerDailyPhase.ACTIVE, false),
            VillagerResidentViews.view(world, 2, "forester", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false),
            VillagerResidentViews.view(world, 3, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false),
            VillagerResidentViews.view(world, 4, "farmer", VillagerScheduleKind.EARLY_RISER, VillagerDailyPhase.ACTIVE, false),
            VillagerResidentViews.view(world, 5, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false),
            VillagerResidentViews.view(world, 6, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false),
            VillagerResidentViews.view(world, 7, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.SLEEPING, false),
            VillagerResidentViews.view(world, 8, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true),
            VillagerResidentViews.view(world, 9, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.SLEEPING, false)
        };
        final var capture = VillagerResidentViews.capture(40, residents);
        final var maker = residents[0];
        final var torch = new ItemKey("minecraft:torch");
        final var furnace = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(VillagerCrafting.FURNACE), 1, 0, "the village needs a furnace");
        final var rod = tool("minecraft:fishing_rod");
        final Map<ActorId, List<VillagerWish>> changingJobs = new HashMap<>();
        final int[] priorityReads = {0}, laterReads = {0};
        final BiFunction<ActorId, Boolean, List<VillagerWish>> work = (actor, earlierOnly) -> {
            priorityReads[0]++;
            final var jobs = new java.util.ArrayList<>(changingJobs.getOrDefault(actor, List.of()));
            if (!earlierOnly) {
                laterReads[0]++;
                if (actor.equals(residents[5].actorId())) jobs.add(rod);
            }
            return jobs;
        };
        final var lists = new VillagerWishlists(core.inventory, actor -> true, work);
        fullWishes = lists::wishes;
        choice.earlierCraftNeeds(lists::earlierCraftNeeds);
        core.inventory.carry(residents[1].actorId(), "minecraft:wooden_axe", 1);
        for (int guard = 6; guard < residents.length; guard++) {
            core.inventory.carry(residents[guard].actorId(), "minecraft:wooden_sword", 1);
        }
        core.inventory.carry(residents[2].actorId(), "minecraft:wooden_pickaxe", 1);
        core.inventory.carry(residents[3].actorId(), "minecraft:wooden_hoe", 1);
        lists.tick(40, capture);
        final var carried = Map.of(new ItemKey("minecraft:coal"), 1, new ItemKey("minecraft:stick"), 1,
            new ItemKey("minecraft:crafting_table"), 1);
        assertEquals(new VillagerOrderChoice.Reconsideration(true, Optional.empty()),
            choice.reconsider(torch, 1, false, maker, capture, carried, 40));
        assertEquals(9, priorityReads[0]);
        final int onHandReads = laterReads[0];

        changingJobs.put(residents[5].actorId(), List.of(furnace));
        chests.put(new ItemKey("minecraft:cobblestone"), 8);
        assertEquals(new VillagerOrderChoice.Reconsideration(true, Optional.of("a furnace comes first")),
            choice.reconsider(torch, 1, false, maker, capture, carried, 80));
        assertEquals(18, priorityReads[0], "observations belong to the current consideration");
        final int replenishedReads = laterReads[0] - onHandReads;

        // Without cobblestone the furnace cannot move. A movable rod from a later job owner now wins.
        changingJobs.clear();
        chests.clear();
        final var sticks = new ItemKey("minecraft:stick");
        final var string = new ItemKey("minecraft:string");
        final var supplies = Map.of(sticks, 3, string, 2, new ItemKey("minecraft:crafting_table"), 1);
        assertTrue(lists.wishes(residents[5].actorId()).value().orElseThrow().contains(rod));
        final var result = choice.reconsider(VillagerCrafting.FURNACE, 1, false, maker, capture, supplies, 120);
        assertFalse(result.atHand());
        assertEquals(Optional.of("its materials are not in the village, and those for minecraft:fishing_rod are"), result.reason());
        assertEquals(10, laterReads[0] - onHandReads - replenishedReads,
            "one public lookup and nine current broad lookups for the unavailable order");
        assertEquals(List.of(0, 0), List.of(onHandReads, replenishedReads),
            "later work lookups across the two available orders; an unavailable order still uses every work source");
    }

    private static VillagerWish tool(final String item) {
        return new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL, List.of(new ItemKey(item)), 1, 0, "a resident needs " + item);
    }
}
