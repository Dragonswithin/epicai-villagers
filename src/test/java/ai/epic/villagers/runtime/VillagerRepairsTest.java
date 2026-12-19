package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.plan.VillagerGroundBlocks;
import ai.epic.villagers.plan.VillagerGroundDamageStore;
import ai.epic.villagers.plan.VillagerVillagePlanStore;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerRepairs}: a carpenter is chosen before another civilian and a guard
 * never; a builder without the block needs it; with it, the builder places the lowest missing block
 * in its recorded state, a player's states only; a door is placed as two cells; a door missing only
 * its upper half has its lower half broken first; a path is placed as dirt and made with a shovel;
 * nothing starts in an alarmed village; and a preempt cancels a running placement, or ends a repair
 * waiting for items, without passing its cell over.
 * Several free builders mend several cells at once; a builder is taken from work a repair outranks
 * only once its step is ready, and never from a hold or a chest trip; doors come before walls and
 * walls before paths. An idle carrier can mend ground without interrupting a working carpenter.
 * Ground an explosion emptied is mended after the plan's blocks, bottom up,
 * its row removed; and a crater the village cannot fill is said once with what it lacks.
 * Mending the ground asks for no door block while the chests hold no more than the doors still miss,
 * and the warning says how many door blocks are missed. A carried reserve is also checked before ground placement. Ground repair trips are checked against
 * real storehouse submissions and individual Core placement requests, including a busy observation
 * and a cell filled by another worker between consecutive placements from one load. Partly loaded
 * workers top up from current spare stock, then use the real partial delivery or their own cargo.
 * The rotating terrain survey reads the original coordinates independently of current material supply.
 * Six working villages exercise pure preparation between server ticks and current dispatch after stock,
 * settlement, center and smelter changes; a late callback or a stopped owner cannot revive a preview.
 * A 320-cell decision counts real reservation membership checks during cold, partially prepared and
 * fully prepared selections, including replacement and stable continuing-site ties.
 * A miss-only JFR control compares the same six normal selections to the actual rank input changes.
 * A repeated 64-cell decision counts comparisons and rechecks the chosen block after changes.
 * Mixed chest contents exercise grouped surplus, block-order ties and fresh allocation after stock changes.
 * A cell Core refuses gives way to the village's next cell at the next check and waits twice as long after each
 * refusal in a row; a cell closed in on all six sides is dropped with one line; ground that carries something is
 * mended before lower open ground; and a need for stone is sized to its site and stands, with the real
 * {@link VillagerSmelting} taking its order, while the village's other cells are still asked for.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerRepairsTest {
    private VillagerDatabase database;

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView carpenter = VillagerResidentViews.view(
        this.world, 10, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 12, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView guard = VillagerResidentViews.view(
        this.world, 14, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, false
    );
    private final Map<String, String> blocks = new HashMap<>();
    private final VillagerVillagePlans.Cells cells = new VillagerVillagePlans.Cells() {
        @Override
        public Optional<String> blockData(final World cellWorld, final int x, final int y, final int z) {
            return Optional.of(VillagerRepairsTest.this.blocks.getOrDefault(x + "," + y + "," + z, "minecraft:air"));
        }

        @Override
        public boolean loaded(final World cellWorld, final int minX, final int minZ, final int maxX, final int maxZ) {
            return true;
        }
    };
    private long tick = 1L;

    @BeforeEach
    void useTheDatabase(final VillagerDatabase testDatabase) {
        this.database = testDatabase;
    }

    @Test
    void cakeNeedsAnObservedMealAndDoesNotOpenTheBuildersChestToReadIt() {
        final var farmer = VillagerResidentViews.view(world, 20, "farmer", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var meals = VillagerResidentViews.capture(tick, farmer, carpenter);
        final var village = carpenter.villageKey();
        final var dirt = new ItemKey("minecraft:dirt");
        final var bread = new ItemKey("minecraft:bread");
        final var plans = recorded(List.of());
        final var ground = crater(plans);
        creeperCells(ground, village, List.of(new VillagerGroundDamageStore.Cell(world.worldId(), 10, 63, 0, dirt.value())));
        final var repairs = repairs(plans, ground);
        final var features = new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> new org.bukkit.Location(w, x, y, z));
        features.observe(village, world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, world.worldId(), 8, 64, 0)), tick);
        final int[] reads = {0};
        final var chests = new VillagerChestReads(features, (w, x, y, z) -> {
            reads[0]++;
            return Map.of(dirt, 20);
        }, id -> world.world(), Logger.getAnonymousLogger());
        repairs.doorReserve(new VillagerRepairs.DoorReserve() {
            public int stock(String key, ItemKey item) { return chests.count(key, item); }
            public int missingDoorBlocks(String key) { return 0; }
        });
        core.inventory.storageSlots.put(carpenter.actorId(),
            List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.empty())));
        repairs.tick(tick, VillagerResidentViews.capture(tick, carpenter), Set.of(), Map.of());
        final var wishes = new VillagerWishlists(core.inventory, actor -> true, repairs::wishes);
        final Map<ItemKey,Integer> carried = Map.of(bread, 4);
        final java.util.function.BooleanSupplier cake = () ->
            VillagerFarmCakes.foodReady(farmer, meals, carried, wishes::foodNeedsCovered);
        assertFalse(cake.getAsBoolean(), "before first observation");
        core.inventory.carry(farmer.actorId(), bread.value(), 4);
        core.inventory.carry(carpenter.actorId(), bread.value(), 4);
        wishes.tick(tick, meals);
        reads[0] = 0;
        assertTrue(wishes.wishes(carpenter.actorId()).value().orElseThrow().stream()
            .anyMatch(w -> w.purpose()==VillagerWishPurpose.BUILDING && w.accepted().contains(dirt)));
        assertEquals(1, reads[0], "the complete current job wishlist counted its original storage chest");
        reads[0] = 0;
        assertTrue(cake.getAsBoolean(), "the FOOD want and the builder's missing dirt allow a cake");
        assertEquals(0, reads[0], "the cake meal decision does not visit the builder's chest");
        core.inventory.carry(carpenter.actorId(), bread.value(), 0);
        assertTrue(cake.getAsBoolean(), "the ordinary wishlist refresh still owns the observation");
        wishes.tick(tick + VillagerWishlists.REFRESH_TICKS, meals);
        assertFalse(cake.getAsBoolean(), "the builder now has an actual missing meal");
        core.inventory.carry(carpenter.actorId(), bread.value(), 4);
        wishes.tick(tick + 2 * VillagerWishlists.REFRESH_TICKS, VillagerResidentViews.capture(tick, farmer));
        assertFalse(cake.getAsBoolean(), "a known resident without an observed list still withholds cake");
        assertEquals(0, reads[0]);
    }

    @Test
    void aBusyBakerSeesTheBuildersMissingMealWithoutReadingItsSeparateRepairBagOrStock() {
        final var dirt = new ItemKey("minecraft:dirt");
        final var bread = new ItemKey("minecraft:bread");
        final var plans = recorded(List.of());
        final var damage = crater(plans);
        creeperCells(damage, carpenter.villageKey(), List.of(new VillagerGroundDamageStore.Cell(world.worldId(), 10, 63, 0, dirt.value())));
        final var repairs = repairs(plans, damage);
        final int[] stockReads = {0}, repairBags = {0}, fullReads = {0}, countReads = {0};
        repairs.doorReserve(new VillagerRepairs.DoorReserve() {
            public int stock(String village, ItemKey item) { stockReads[0]++; return item.equals(dirt) ? 20 : 0; }
            public int missingDoorBlocks(String village) { return 0; }
        });
        core.inventory.storageSlots.put(carpenter.actorId(),
            List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.empty())));
        repairs.tick(tick, VillagerResidentViews.capture(tick, carpenter), Set.of(), Map.of());
        final var wishes = new VillagerWishlists(core.inventory, actor -> true, actor -> {
            final int beforeFull = core.inventory.snapshotReads.getOrDefault(actor, 0);
            final int beforeCount = core.inventory.aggregateReads.getOrDefault(actor, 0);
            final var result = repairs.wishes(actor);
            if (actor.equals(carpenter.actorId())) {
                final int full = core.inventory.snapshotReads.getOrDefault(actor, 0) - beforeFull;
                final int counts = core.inventory.aggregateReads.getOrDefault(actor, 0) - beforeCount;
                repairBags[0] += full + counts;
                fullReads[0] += full;
                countReads[0] += counts;
            }
            return result;
        });
        final var features = new VillagerVillageFeatureCatalog(new VillagerFeatureStandpointResolver());
        final var crafts = new VillagerCrafting(core.inventory, VillagerCraftFixture.dispatch(core), core.worldActions,
            core.capabilities, core.workOutcomes(), features, new VillagerWorkstationBlocks(VillagerWorkstationBlocks.paper()),
            wishes::wishes, actor -> {}, java.time.Instant::now, Logger.getAnonymousLogger());
        crafts.busyBakerWishes(wishes::observedRoleWishes);
        final var capture = VillagerResidentViews.capture(tick, baker, carpenter);
        final var held = Set.of(baker.actorId(), carpenter.actorId());
        core.inventory.carry(baker.actorId(), bread.value(), 8);
        crafts.tick(1, capture, Set.of(), held);
        assertTrue(crafts.bakersOwed().isEmpty(), "no receiver has an observed wish yet");
        wishes.tick(1, capture);
        assertTrue(wishes.wishes(carpenter.actorId()).value().orElseThrow().stream()
            .anyMatch(w -> w.purpose() == VillagerWishPurpose.BUILDING && w.accepted().contains(dirt)));
        stockReads[0] = 0;
        repairBags[0] = 0;
        crafts.tick(41, capture, Set.of(), held);
        assertEquals(Set.of(baker.actorId()), crafts.bakersOwed(), "the actual hungry builder is owed spare food");
        final var first = List.of(repairBags[0], stockReads[0]);
        core.inventory.carry(carpenter.actorId(), bread.value(), 4);
        wishes.tick(1 + VillagerWishlists.REFRESH_TICKS, capture);
        crafts.tick(1 + VillagerWishlists.REFRESH_TICKS, capture, Set.of(), held);
        assertTrue(crafts.bakersOwed().isEmpty(), "ordinary role refresh observes the receiver's meal");
        assertTrue(core.inventory.crafts.isEmpty());
        final var all = List.of(repairBags[0], stockReads[0]);
        assertEquals(List.of(List.of(0, 0), List.of(0, 0)), List.of(first, all),
            "repair-owner inventory and repair-chest queries during the first and both busy-baker decisions");
        fullReads[0] = 0;
        countReads[0] = 0;
        final var repairWish = wishes.wishes(carpenter.actorId()).value().orElseThrow().stream()
            .filter(w -> w.purpose() == VillagerWishPurpose.BUILDING && w.accepted().contains(dirt)).findFirst().orElseThrow();
        assertEquals(1, repairWish.missing());
        assertEquals(List.of(1, 1), List.of(repairBags[0], stockReads[0]), "normal job query still reads the current builder and stock");
        System.out.printf("repair material=dirt missing=%d busyBagReads=0 stock=%d full=%d counts=%d%n",
            repairWish.missing(), stockReads[0], fullReads[0], countReads[0]);
        assertEquals(List.of(0, 1), List.of(fullReads[0], countReads[0]), "the material wish only needs quantities");
    }

    @Test
    void aCarpenterNeedsTheBlocksThenPutsBackTheLowestInItsState() {
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        this.blocks.put("0,65,0", "minecraft:oak_stairs[facing=east,half=top,shape=straight,waterlogged=false]");
        this.blocks.put("1,64,0", "minecraft:cobblestone");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 65, 0}));
        this.blocks.remove("0,64,0");
        this.blocks.remove("0,65,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.guard, this.baker, this.carpenter);

        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(VillagerWishPurpose.BUILDING, repairs.wishes(this.carpenter.actorId()).getFirst().purpose());
        assertEquals("minecraft:oak_planks", repairs.wishes(this.carpenter.actorId()).getFirst().preferred().value());
        assertTrue(repairs.wishes(this.guard.actorId()).isEmpty());

        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 2);
        repairs.tick(this.tick + VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(64.0D, Math.floor(this.core.worldActions.last().target().y()), "the lowest block first");
        assertEquals(Optional.of("minecraft:oak_planks"), this.core.worldActions.last().placedState());
        assertEquals("minecraft:oak_planks", this.core.inventory.held.get(this.carpenter.actorId()).value());
        assertTrue(repairs.activeActorIds().contains(this.carpenter.actorId()));
        assertTrue(repairs.wishes(this.carpenter.actorId()).isEmpty());
    }

    @Test
    void aFarmerWhoseFoodWorkComesFirstIsNoBuilder() {
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        this.blocks.put("0,65,0", "minecraft:oak_stairs[facing=east,half=top,shape=straight,waterlogged=false]");
        this.blocks.put("1,64,0", "minecraft:cobblestone");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 65, 0}));
        this.blocks.remove("0,64,0");
        this.blocks.remove("0,65,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        final VillagerResidentView farmer = VillagerResidentViews.view(this.world, 16, "farmer", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final Set<ai.epic.core.api.actor.ActorId> first = new java.util.HashSet<>(Set.of(farmer.actorId()));
        repairs.farmersFirst(() -> Set.copyOf(first));

        repairs.tick(this.tick, VillagerResidentViews.capture(this.tick, this.guard, farmer), Set.of(), Map.of());
        assertTrue(repairs.wishes(farmer.actorId()).isEmpty(), "its plot waits: no mend is asked of it");

        first.clear();
        repairs.tick(this.tick + VillagerRepairs.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(this.tick, this.guard, farmer), Set.of(),
            Map.of());
        assertEquals(VillagerWishPurpose.BUILDING, repairs.wishes(farmer.actorId()).getFirst().purpose(), "with its plot built it may mend");
    }

    @Test
    void placesADoorAsTwoCellsAndWaitsOutAnAlarm() {
        this.blocks.put("0,64,0", "minecraft:oak_door[facing=north,half=lower,hinge=left,open=true,powered=false]");
        this.blocks.put("0,65,0", "minecraft:oak_door[facing=north,half=upper,hinge=left,open=true,powered=false]");
        this.blocks.put("1,64,0", "minecraft:oak_planks");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 65, 0}));
        this.blocks.remove("0,64,0");
        this.blocks.remove("0,65,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_door", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.baker);

        repairs.tick(this.tick, capture, Set.of("village-a"), Map.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "alarmed");
        repairs.tick(this.tick + VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "only the lower half is placed");
        assertEquals(2, this.core.worldActions.last().constraints().maximumChangedBlocks());
        assertEquals(Optional.of("minecraft:oak_door[facing=north,half=lower,hinge=left]"), this.core.worldActions.last().placedState());
    }

    @Test
    void aClaimedCellsItemIsWaitedOnBeforeAnyBuilderTriesIt() {
        // Live 2026-12-01 on the test server: Wallbrook's builders never took its open house's cells, so no crafter made its door.
        this.blocks.put("0,64,0", "minecraft:oak_door[facing=north,half=lower,hinge=left,open=true,powered=false]");
        this.blocks.put("0,65,0", "minecraft:oak_door[facing=north,half=upper,hinge=left,open=true,powered=false]");
        this.blocks.put("1,64,0", "minecraft:oak_planks");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 65, 0}));
        this.blocks.remove("0,64,0");
        this.blocks.remove("0,65,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        assertEquals(Set.of(new ItemKey("minecraft:oak_door")), repairs.shortItems("village-a"),
            "the door's item, its upper half placed with it");
    }

    @Test
    void putsBackADoorAZombieBrokeFromADoorItemItsBuilderCarries() {
        // "All the village built": "also record zombie-broken doors". Recorded open, broken shut.
        this.blocks.put("0,64,0", "minecraft:oak_door[facing=north,half=lower,hinge=left,open=true,powered=false]");
        this.blocks.put("0,65,0", "minecraft:oak_door[facing=north,half=upper,hinge=left,open=true,powered=false]");
        this.blocks.put("1,64,0", "minecraft:oak_planks");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 65, 0}));
        final VillagerRepairs repairs = this.repairs(plans);
        plans.doorBroken(this.carpenter.villageKey(), new VillagerVillagePlans.Missing(0, 65, 0,
            "minecraft:oak_door[facing=north,half=upper,hinge=left,open=false,powered=false]"));
        repairs.damageFromMob(this.carpenter.villageKey());
        this.blocks.remove("0,64,0");
        this.blocks.remove("0,65,0");
        this.tick += VillagerVillagePlans.CHECK_PERIOD_TICKS;
        plans.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.carpenter);

        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "no door is made from nothing");
        assertEquals(List.of(new ai.epic.core.api.inventory.ItemKey("minecraft:oak_door")),
            repairs.wishes(this.carpenter.actorId()).getFirst().accepted(), "its builder needs the door item");
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_door", 1);
        repairs.tick(this.tick + VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "the door is placed from its lower half");
        assertEquals(64.0D, Math.floor(this.core.worldActions.last().target().y()));
        assertEquals(2, this.core.worldActions.last().constraints().maximumChangedBlocks());
        assertEquals(Optional.of("minecraft:oak_door[facing=north,half=lower,hinge=left]"), this.core.worldActions.last().placedState());
    }

    @Test
    void aBlastedPlanBlockClaimedBeforeARestartIsPlacedAfterItAndThenForgotten() throws Exception {
        // "All the village built": "Keep house, door and path damage across restarts".
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        this.blocks.put("1,64,0", "minecraft:oak_planks");
        final List<int[]> boxes = List.<int[]>of(new int[] {0, 64, 0, 1, 64, 0});
        final var damageStore = new ai.epic.villagers.plan.VillagerPlanDamageStore(this.database);
        final VillagerVillagePlans before = new VillagerVillagePlans(new VillagerVillagePlanStore(this.database), damageStore,
            (structureWorld, x, z) -> boxes, this.cells, (bedWorld, x, y, z) -> false, Logger.getLogger("test"));
        before.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter));
        before.damage(this.carpenter.villageKey(), List.of(new VillagerVillagePlans.Missing(1, 64, 0, "minecraft:oak_planks")));
        this.blocks.remove("1,64,0");
        before.stop();

        final VillagerVillagePlans plans = new VillagerVillagePlans(new VillagerVillagePlanStore(this.database), damageStore,
            (structureWorld, x, z) -> boxes, this.cells, (bedWorld, x, y, z) -> false, Logger.getLogger("test"));
        final VillagerRepairs repairs = this.repairs(plans);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        plans.tick(this.tick, capture);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "the cell blasted before the restart is put back after it");
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(1.0D, Math.floor(this.core.worldActions.last().target().x()));
        assertEquals(1, damageStore.load().get(this.carpenter.villageKey()).size(), "kept until the placement is confirmed");

        this.blocks.put("1,64,0", "minecraft:oak_planks");
        this.core.worldActions.complete();
        repairs.tick(this.tick + VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        assertTrue(damageStore.load().isEmpty(), "a mended claim is gone for the next start");
        assertFalse(plans.hasDamage(this.carpenter.villageKey()));
    }

    @Test
    void leavesTheIntactLowerHalfOfABlastDamagedDoorAlone() {
        this.blocks.put("0,64,0", "minecraft:oak_door[facing=north,half=lower,hinge=left,open=false,powered=false]");
        this.blocks.put("0,65,0", "minecraft:oak_door[facing=north,half=upper,hinge=left,open=false,powered=false]");
        this.blocks.put("1,64,0", "minecraft:oak_planks");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 65, 0}));
        this.blocks.remove("0,65,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.carpenter);

        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(repairs.wishes(this.carpenter.actorId()).isEmpty());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"minecraft:stone_shovel", "minecraft:copper_shovel"})
    void placesAPathAsDirtThenMakesItWithAShovel(final String tool) {
        this.blocks.put("0,64,0", "minecraft:dirt_path");
        this.blocks.put("1,64,0", "minecraft:oak_planks");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 64, 0}));
        this.blocks.remove("0,64,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:dirt", 1);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(Optional.of("minecraft:dirt"), this.core.worldActions.last().placedState());

        this.blocks.put("0,64,0", "minecraft:dirt");
        core.worldActions.complete();
        this.core.inventory.carry(this.carpenter.actorId(), tool, 1);
        this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(WorldActionKind.USE_ITEM_ON_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:dirt", this.core.worldActions.last().expectedBlockKey());
        assertEquals(tool, this.core.inventory.held.get(this.carpenter.actorId()).value());
    }

    @Test
    void leavesADoorSetWholeSinceThePlanLastLooked() {
        this.blocks.put("0,64,0", "minecraft:oak_door[facing=north,half=lower,hinge=left,open=false,powered=false]");
        this.blocks.put("0,65,0", "minecraft:oak_door[facing=north,half=upper,hinge=left,open=false,powered=false]");
        this.blocks.put("1,64,0", "minecraft:oak_planks");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 65, 0}));
        this.blocks.remove("0,65,0");
        this.checkAfterCreeper(plans);
        this.blocks.put("0,65,0", "minecraft:oak_door[facing=north,half=upper,hinge=left,open=false,powered=false]");
        final VillagerRepairs repairs = this.repairs(plans);

        repairs.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Map.of());

        assertTrue(this.core.worldActions.submissions.isEmpty(), "the whole door stands again");
    }

    @Test
    void leavesAnUnrecordedLowerCellAlone() {
        this.blocks.put("0,65,0", "minecraft:spruce_door[facing=west,half=upper,hinge=right,open=false,powered=false]");
        this.blocks.put("1,65,0", "minecraft:oak_planks");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 65, 0, 1, 65, 0}));
        this.blocks.remove("0,65,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:spruce_door", 1);

        repairs.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Map.of());

        assertTrue(this.core.worldActions.submissions.isEmpty(), "the unrecorded lower cell has no authority");
    }

    @Test
    void leavesAPathCellWithABlockOverIt() {
        this.blocks.put("0,64,0", "minecraft:dirt_path");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 0, 64, 0}));
        this.blocks.put("0,64,0", "minecraft:grass_block[snowy=false]");
        this.blocks.put("0,65,0", "minecraft:spruce_trapdoor[open=true]");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:stone_shovel", 1);

        repairs.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Map.of());

        assertTrue(this.core.worldActions.submissions.isEmpty(), "no shovel can make a path under a trapdoor");
    }

    @Test
    void editingTheOtherDoorHalfCancelsTheExactPlacementAndAForeignReplacementStays() {
        String lower = "minecraft:oak_door[facing=north,half=lower,hinge=left,open=false,powered=false]";
        String upper = lower.replace("half=lower", "half=upper");
        blocks.put("0,64,0", lower);
        blocks.put("0,65,0", upper);
        blocks.put("1,64,0","minecraft:oak_planks");
        var plans = recorded(List.<int[]>of(new int[]{0,64,0,1,65,0}));
        blocks.remove("0,64,0");
        blocks.remove("0,65,0");
        checkAfterCreeper(plans);
        var repairs = repairs(plans);
        var capture = VillagerResidentViews.capture(tick, carpenter);
        core.inventory.carry(carpenter.actorId(),"minecraft:oak_door",1);
        repairs.tick(tick,capture,Set.of(),Map.of());
        var pending = core.worldActions.last().requestId();
        blocks.put("0,65,0","minecraft:bricks");
        plans.playerEdited(world.worldId(),0,65,0);
        repairs.playerEdited(world.worldId(),0,65,0);
        blocks.remove("0,65,0");
        repairs.damageFromMob(carpenter.villageKey());
        repairs.tick(tick+40,capture,Set.of(),Map.of());
        assertEquals(List.of(pending),core.worldActions.cancelled);
        assertEquals(1,core.worldActions.submissions.size(), "an empty cell after a player edit cannot revive the old upper half");
    }

    @Test
    void aPlayerEditRevokesTheSiteButKeepsACommittingRepairUntilItsTerminal() {
        final String lower = "minecraft:oak_door[facing=north,half=lower,hinge=left,open=false,powered=false]";
        blocks.put("0,64,0", lower);
        blocks.put("0,65,0", lower.replace("half=lower", "half=upper"));
        blocks.put("1,64,0", "minecraft:oak_planks");
        final var plans = recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 65, 0}));
        blocks.remove("0,64,0");
        blocks.remove("0,65,0");
        checkAfterCreeper(plans);
        final var repairs = repairs(plans);
        final var capture = VillagerResidentViews.capture(tick, carpenter);
        core.inventory.carry(carpenter.actorId(), "minecraft:oak_door", 1);
        repairs.tick(tick, capture, Set.of(), Map.of());
        final var original = core.worldActions.last().requestId();
        core.worldActions.cancelDecision = request -> ai.epic.core.api.ApiResult.success(
            new ai.epic.core.api.world.WorldActionStatus(request, carpenter.actorId(),
                ai.epic.core.api.world.WorldActionState.COMMITTING, 1, "committing", Instant.now()));
        blocks.put("0,65,0", "minecraft:bricks");
        plans.playerEdited(world.worldId(), 0, 65, 0);
        repairs.playerEdited(world.worldId(), 0, 65, 0);
        assertEquals(List.of(original), core.worldActions.cancelled);
        assertEquals(Set.of(carpenter.actorId()), repairs.activeActorIds());
        core.worldActions.complete();
        repairs.tick(tick + 1, capture, Set.of(), Map.of());
        assertTrue(repairs.activeActorIds().isEmpty());
        assertEquals("minecraft:bricks", blocks.get("0,65,0"));

        blocks.remove("0,65,0");
        repairs.damageFromMob(carpenter.villageKey());
        repairs.tick(tick + VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        assertEquals(1, core.worldActions.submissions.size());
    }

    @Test
    void aPreemptCancelsThePlacementAndTheCellIsTriedAgain() {
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        this.blocks.put("1,64,0", "minecraft:cobblestone");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 64, 0}));
        this.blocks.remove("0,64,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        final ai.epic.core.api.world.WorldActionRequestId placing = this.core.worldActions.last().requestId();

        assertTrue(repairs.preempt(this.carpenter.actorId(), this.tick + 1));

        assertEquals(List.of(placing), this.core.worldActions.cancelled, "the placement is cancelled through Core");
        assertTrue(repairs.activeActorIds().isEmpty(), "the builder is free at once");
        assertFalse(repairs.preempt(this.carpenter.actorId(), this.tick + 2), "a second preempt finds no repair");
        repairs.tick(this.tick + VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(),
            Map.of("conversation", Set.of(this.carpenter.actorId())));
        assertEquals(1, this.core.worldActions.submissions.size(), "no step for a held builder");
        repairs.tick(this.tick + 2 * VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        assertEquals(2, this.core.worldActions.submissions.size(), "the cell was not passed over");
        assertEquals(64.0D, Math.floor(this.core.worldActions.last().target().y()));
    }

    @Test
    void aCommittingRepairKeepsItsBuilderAndOriginalPlacementThroughAnInterruption() {
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        this.blocks.put("1,64,0", "minecraft:cobblestone");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 64, 0}));
        this.blocks.remove("0,64,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 1);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        final var placing = this.core.worldActions.last();
        this.core.worldActions.cancelDecision = request -> ai.epic.core.api.ApiResult.success(
            new ai.epic.core.api.world.WorldActionStatus(request, this.carpenter.actorId(),
                ai.epic.core.api.world.WorldActionState.COMMITTING, 1, "committing", Instant.now()));
        assertTrue(repairs.preempt(this.carpenter.actorId(), this.tick + 1));
        assertEquals(Set.of(this.carpenter.actorId()), repairs.activeActorIds());
        final long deadline = this.tick + VillagerRepairs.STEP_TIMEOUT_TICKS;
        repairs.tick(deadline, capture, Set.of(), Map.of());
        assertEquals(List.of(placing.requestId(), placing.requestId()), this.core.worldActions.cancelled);
        assertEquals(1, this.core.worldActions.submissions.size());
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        this.core.worldActions.complete();
        repairs.tick(deadline + 1, capture, Set.of(), Map.of("conversation", Set.of(this.carpenter.actorId())));
        assertTrue(repairs.activeActorIds().isEmpty());
        assertEquals(1, this.core.worldActions.submissions.size());
    }

    @Test
    void aPreemptLeavesARepairWaitingForItsItemsAsItIs() {
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        this.blocks.put("1,64,0", "minecraft:cobblestone");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 64, 0}));
        this.blocks.remove("0,64,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        repairs.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Map.of());
        assertFalse(repairs.wishes(this.carpenter.actorId()).isEmpty());

        assertFalse(repairs.preempt(this.baker.actorId(), this.tick + 1), "the baker has no repair");
        assertFalse(repairs.preempt(this.carpenter.actorId(), this.tick + 1), "a waiting repair drives nobody, so nothing is ended");

        assertFalse(repairs.wishes(this.carpenter.actorId()).isEmpty(), "its need stays while a talk holds the builder");
        assertTrue(this.core.worldActions.cancelled.isEmpty(), "nothing ran in Core");
    }

    @Test
    void aBuilderIsTakenFromWorkARepairOutranksOnceItsStepIsReady() {
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        this.blocks.put("1,64,0", "minecraft:cobblestone");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 64, 0}));
        this.blocks.remove("0,64,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        final List<ai.epic.core.api.actor.ActorId> left = new java.util.ArrayList<>();
        final Map<String, Set<ai.epic.core.api.actor.ActorId>> picking = Map.of("berries", Set.of(this.carpenter.actorId()));
        final VillagerInterruptibleWork work = new VillagerInterruptibleWork(
            Set.of(this.carpenter.actorId()), Set.of(), (actorId, at) -> left.add(actorId));

        repairs.tick(this.tick, capture, Set.of(), picking, work);
        assertTrue(left.isEmpty(), "it picks on while its repair waits for the planks");
        assertFalse(repairs.wishes(this.carpenter.actorId()).isEmpty());
        assertTrue(repairs.activeActorIds().isEmpty());

        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 1);
        repairs.tick(this.tick + VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), picking, work);
        assertEquals(List.of(this.carpenter.actorId()), left, "its picking is ended as a hold ends it");
        assertTrue(this.core.worldActions.submissions.isEmpty(), "the step waits a check for Core to let go");
        assertEquals(Set.of(this.carpenter.actorId()), repairs.activeActorIds(), "and nothing else claims it meanwhile");

        repairs.tick(this.tick + 2 * VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of(), VillagerInterruptibleWork.NONE);
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(1, left.size());
    }

    @Test
    void aBuilderIsNotTakenFromAHoldOrAChestTrip() {
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        this.blocks.put("1,64,0", "minecraft:cobblestone");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 64, 0}));
        this.blocks.remove("0,64,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 1);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_planks", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.carpenter, this.baker);
        final List<ai.epic.core.api.actor.ActorId> left = new java.util.ArrayList<>();
        // The host names nobody: a talk has the carpenter and a chest trip the baker.
        final VillagerInterruptibleWork work = new VillagerInterruptibleWork(Set.of(), Set.of(), (actorId, at) -> left.add(actorId));

        repairs.tick(this.tick, capture, Set.of(), Map.of(
            "engaged", Set.of(this.carpenter.actorId()), "storehouse", Set.of(this.baker.actorId())), work);

        assertTrue(left.isEmpty());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(repairs.wishes(this.carpenter.actorId()).isEmpty(), "no repair is given to a resident another owner has");
    }

    @Test
    void twoFreeBuildersMendTwoCellsAtOnce() {
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        this.blocks.put("2,64,0", "minecraft:oak_planks");
        this.blocks.put("1,64,0", "minecraft:cobblestone");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 2, 64, 0}));
        this.blocks.remove("0,64,0");
        this.blocks.remove("2,64,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 1);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_planks", 1);

        repairs.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter, this.baker), Set.of(), Map.of());

        assertEquals(2, this.core.worldActions.submissions.size());
        assertEquals(Set.of(this.carpenter.actorId(), this.baker.actorId()), repairs.activeActorIds());
        assertEquals(2, this.core.worldActions.submissions.stream().map(step -> Math.floor(step.target().x())).distinct().count(),
            "never two builders on one cell");
    }

    @Test
    void aDoorComesBeforeAWallAndAWallBeforeAPath() {
        assertEquals(0, VillagerRepairs.order("minecraft:oak_door[facing=north,half=lower,hinge=left,open=false,powered=false]"));
        assertEquals(1, VillagerRepairs.order("minecraft:oak_planks"));
        assertEquals(2, VillagerRepairs.order("minecraft:dirt_path"));
        this.blocks.put("0,64,0", "minecraft:dirt_path");
        this.blocks.put("1,64,0", "minecraft:oak_planks");
        this.blocks.put("2,66,0", "minecraft:oak_door[facing=north,half=lower,hinge=left,open=false,powered=false]");
        this.blocks.put("2,67,0", "minecraft:oak_door[facing=north,half=upper,hinge=left,open=false,powered=false]");
        this.blocks.put("3,64,0", "minecraft:cobblestone");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 3, 67, 0}));
        this.blocks.remove("0,64,0");
        this.blocks.remove("1,64,0");
        this.blocks.remove("2,66,0");
        this.blocks.remove("2,67,0");
        this.checkAfterCreeper(plans);
        final VillagerRepairs repairs = this.repairs(plans);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_door", 1);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 1);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:dirt", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.carpenter);

        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(66.0D, Math.floor(this.core.worldActions.last().target().y()), "the door first, though it stands highest");
        this.core.worldActions.complete();
        this.blocks.put("2,66,0", "minecraft:oak_door[facing=north,half=lower,hinge=left,open=false,powered=false]");
        this.blocks.put("2,67,0", "minecraft:oak_door[facing=north,half=upper,hinge=left,open=false,powered=false]");
        repairs.tick(this.tick + VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        assertEquals(1.0D, Math.floor(this.core.worldActions.last().target().x()), "then the wall");
        this.core.worldActions.complete();
        this.blocks.put("1,64,0", "minecraft:oak_planks");
        repairs.tick(this.tick + 2 * VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        assertEquals(0.0D, Math.floor(this.core.worldActions.last().target().x()), "then the path");
    }

    @Test
    void noPitOrIdleSurveyAcrossTwoDaysAndFreshCreeperDamageCanStillUseRealStock() throws Exception {
        final var plans = recorded(List.of());
        final var ground = crater(plans);
        final var residents = new ArrayList<VillagerResidentView>();
        final var offsets = new HashMap<String, Integer>();
        for (int i = 0; i < 5; i++) {
            String key = "backlog-" + i;
            int x = i * 96;
            var view = VillagerResidentViews.view(world, x, "carpenter", VillagerScheduleKind.STANDARD,
                VillagerDailyPhase.ACTIVE, false);
            residents.add(new VillagerResidentView(view.resident(), view.snapshot(), view.world(), view.position(),
                view.phase(), false, key, new org.bukkit.Location(world.world(), x, 64, 0)));
            offsets.put(key, x);
            ground.keep(key, List.of(new VillagerGroundDamageStore.Cell(world.worldId(), x, 63, 0, VillagerGroundBlocks.FILL)));
        }
        final var selections = new java.util.TreeMap<Long, List<String>>();
        ground.fillSupply((key, item) -> 0, (key, carried) -> {
            selections.computeIfAbsent(tick, ignored -> new ArrayList<>()).add(key);
            return Optional.empty();
        });
        var repairs = repairs(plans, ground);
        var capture = VillagerResidentViews.capture(tick, residents.toArray(VillagerResidentView[]::new));
        // The dormant journals already existed when the runtime owner opened. Skip three duties in round two.
        long start = tick;
        for (tick = start; tick <= start + 48_000; tick += 10) {
            if (tick >= start + 28_790 && tick < start + 28_820) continue;
            repairs.tick(tick, capture, Set.of(), Map.of());
        }
        int total = selections.values().stream().mapToInt(List::size).sum();
        int peak = selections.values().stream().mapToInt(List::size).max().orElse(0);
        assertTrue(core.worldActions.submissions.isEmpty());
        if (System.getProperty("villagers.repair.baseline") == null) {
            assertEquals(0, total);
            assertEquals(0, peak);
            assertTrue(offsets.keySet().stream().allMatch(key -> ground.count(key) == 0));
        }
        System.out.println("repairCadence total=" + total + " peak=" + peak + " journals=" + offsets.size()
            + " placements=" + core.worldActions.submissions.size());
        // Ordinary ground work, fresh material, no permission to consume any of the stagnant pits.
        var builder = residents.getFirst();
        var real = new VillagerGroundDamageStore.Cell(world.worldId(), 1, 63, 2, "minecraft:dirt");
        var original = new VillagerGroundDamage.Removed(real.x(), real.y(), real.z(), real.blockData());
        assertEquals(1, ground.exploded(capture.villages().values(), world.worldId(), List.of(original)));
        if (System.getProperty("villagers.repair.baseline") == null) {
            VillagerRepairs.class.getDeclaredMethod("damageFromMob", String.class).invoke(repairs, builder.villageKey());
        }
        core.inventory.carry(builder.actorId(), "minecraft:dirt", 1);
        for (; tick <= start + 48_080; tick += 10) repairs.tick(tick, capture, Set.of(), Map.of());
        assertEquals(1, core.worldActions.submissions.size());
        assertEquals(1, (int) Math.floor(core.worldActions.last().target().x()));
        assertEquals(2, (int) Math.floor(core.worldActions.last().target().z()));
        assertEquals(Optional.of("minecraft:dirt"), core.worldActions.last().placedState());
        core.worldActions.complete();
        blocks.put("1,63,2", "minecraft:dirt");
        for (; tick <= start + 96_120; tick += 10) repairs.tick(tick,capture,Set.of(),Map.of());
        assertEquals(1, core.worldActions.submissions.size());
        assertFalse(ground.kept(builder.villageKey(),1,63,2));
        System.out.println("repairAction dirt 1 63 2 complete");
    }

    @Test
    void alarmsAndUnavailableCellsRetainTheSameExplosionUntilARealInspection() {
        var plans = recorded(List.of());
        var ground = crater(plans, new VillagerGroundDamage.Removed(10, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt"));
        var calls = new java.util.TreeMap<Long, Integer>();
        var terrain = new VillagerVillagePlans.Cells() {
            @Override public Optional<String> blockData(org.bukkit.World w, int x, int y, int z) {
                calls.merge(tick, 1, Integer::sum);
                return tick == 21 ? Optional.empty() : cells.blockData(w, x, y, z);
            }
            @Override public boolean loaded(org.bukkit.World w, int a, int b, int c, int d) {return true;}
        };
        var repairs = repairs(plans, ground, terrain);
        String home = carpenter.villageKey();
        var capture = VillagerResidentViews.capture(tick, carpenter);
        repairs.tick(tick, capture, Set.of(), Map.of());
        repairs.damageFromMob(home);
        repairs.damageFromMob(home);
        tick = 11;
        repairs.tick(tick, VillagerResidentCapture.incomplete(tick), Set.of(), Map.of());
        repairs.tick(tick, capture, Set.of(home), Map.of());
        tick = 21;
        repairs.tick(tick, capture, Set.of(), Map.of());
        tick = 31;
        repairs.tick(tick, capture, Set.of(), Map.of());
        tick = 61;
        repairs.tick(tick, capture, Set.of(), Map.of());
        tick = 71;
        repairs.tick(tick, capture, Set.of(), Map.of());
        assertEquals(Set.of(1L, 21L, 61L), calls.keySet());
        repairs.stop();
        tick = 81;
        repairs.tick(tick, capture, Set.of(), Map.of());
        assertTrue(calls.containsKey(81L));
    }

    @Test
    void sixObservedCreeperCratersSubmitOnlyTheirActualDirtCells() {
        final var plans = recorded(List.of());
        final var ground = crater(plans);
        final var crew = new ArrayList<VillagerResidentView>();
        for (int i = 0; i < 6; i++) {
            final int x = 96 * i;
            var v = VillagerResidentViews.view(world, x, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
            String key = "damage-" + i;
            crew.add(new VillagerResidentView(v.resident(), v.snapshot(), v.world(), v.position(), v.phase(), false, key,
                new org.bukkit.Location(world.world(), x, 64, 0)));
            core.inventory.carry(v.actorId(), "minecraft:dirt", 8);
            creeperCells(ground, key, List.of(new VillagerGroundDamageStore.Cell(world.worldId(), x, 63, 0, "minecraft:dirt")));
        }
        var repairs = repairs(plans, ground);
        var capture = VillagerResidentViews.capture(tick, crew.toArray(VillagerResidentView[]::new));
        repairs.tick(tick, capture, Set.of(), Map.of());
        assertEquals(6, core.worldActions.submissions.size());
        assertTrue(core.worldActions.submissions.stream().allMatch(a -> a.placedState().equals(Optional.of("minecraft:dirt"))));
    }


    @Test
    void recordingReportsOnlyRealOnDutyGroundRanks(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temporary)
            throws java.io.IOException {
        var file = temporary.resolve("ground-rank.jfr");
        try (var recording = new jdk.jfr.Recording()) {
            recording.enable("ai.epic.villagers.GroundRankMiss").withoutStackTrace();
            recording.start();
            sixObservedCreeperCratersSubmitOnlyTheirActualDirtCells();
            recording.stop();
            recording.dump(file);
        }
        var events = jdk.jfr.consumer.RecordingFile.readAllEvents(file).stream()
            .filter(e -> e.getEventType().getName().equals("ai.epic.villagers.GroundRankMiss")).toList();
        assertEquals(6, events.size());
        assertTrue(events.stream().allMatch(e -> e.getInt("rankedRows") == 1));
    }


    @Test
    void preparesSparseGroundCoordinatesOffDutyAndReadsReservationsAtDispatch() {
        final var ground = crater(recorded(List.of()));
        final var prep = new VillagerGroundPreparations(ground);
        final var capture = VillagerResidentViews.capture(tick, carpenter);
        final String key = carpenter.villageKey();
        final var village = capture.villages().get(key);
        final List<VillagerGroundDamageStore.Cell> cells = new ArrayList<>();
        for (int x = -160; x < 160; x++) {
            cells.add(new VillagerGroundDamageStore.Cell(world.worldId(), x, 63, 0, "minecraft:dirt"));
        }
        creeperCells(ground, key, cells);
        final Map<Long, Runnable> callbacks = new HashMap<>();
        prep.scheduleWith((delay, action) -> {
            long at = tick + delay;
            assertTrue(callbacks.putIfAbsent(at, action) == null);
            return () -> callbacks.remove(at, action);
        }, () -> tick, value -> true);
        final long first = tick;
        final var ranked = prep.select(tick, village, Optional.empty(), false);
        final List<VillagerVillagePlans.Missing> full = ranked.available(key, Set.of(), Set.of(), Map.of());
        final int[] checks = {0};
        final var taken = new java.util.HashSet<String>() {
            @Override public boolean contains(Object item) { checks[0]++; return super.contains(item); }
        };
        final var skipped = new java.util.HashSet<String>() {
            @Override public boolean contains(Object item) { checks[0]++; return super.contains(item); }
        };
        taken.add(key + "|14,62,0"); // occupied block directly below the candidate
        skipped.add(key + "|-2,63,0");
        final var nearby = new java.util.LinkedHashMap<VillagerGroundRepairLoads.Point,Double>();
        // Equal distances retain bottom rank even when discovery order differs.
        final var tied = full.stream().filter(row -> row.x() == 98 || row.x() == 99).toList();
        nearby.put(new VillagerGroundRepairLoads.Point(tied.getLast().x(),63,0), 3.0);
        nearby.put(new VillagerGroundRepairLoads.Point(tied.getFirst().x(),63,0), 3.0);
        final var cold = ranked.available(key, taken, skipped, nearby);
        assertEquals(tied, cold.subList(0,2));
        assertEquals(318, cold.size());
        assertTrue(cold.stream().noneMatch(row -> row.x() == 14 || row.x() == -2));
        final int coldChecks = checks[0];
        tick = first + 30;
        prep.beforeCheck(tick, first + 40, capture, Set.of());
        final List<Long> pages = new ArrayList<>();
        for (tick = first + 31; tick < first + 40; tick++) {
            Runnable action = callbacks.remove(tick);
            if (action != null) { action.run(); pages.add(tick - first); }
            if (tick == first + 31) {
                checks[0] = 0;
                assertEquals(cold, ranked.available(key, taken, skipped, nearby));
                assertEquals(coldChecks, checks[0], "a partial index must do the complete original selection");
            }
        }
        taken.clear();
        taken.add(key + "|99,63,0"); // a different worker now owns a previous priority cell
        skipped.clear();
        skipped.add(key + "|98,63,0");
        skipped.add("an-unrelated-village|-2,63,0");
        nearby.put(new VillagerGroundRepairLoads.Point(-97,63,0), 1.0);
        checks[0] = 0;
        final var now = prep.select(tick, village, Optional.empty(), false).available(key, taken, skipped, nearby);
        assertEquals(-97, now.getFirst().x());
        assertEquals(318, now.size());
        assertTrue(now.stream().noneMatch(row -> row.x() == 98 || row.x() == 99));
        assertTrue(now.stream().anyMatch(row -> row.x() == 14));
        assertTrue(now.stream().anyMatch(row -> row.x() == -2));
        assertEquals(full.stream().filter(row -> row.x() != 98 && row.x() != 99 && row.x() != -97).toList(),
            now.subList(1, now.size()));
        final int warmChecks = checks[0];
        // A changed journal must never inherit this frame's ranks.
        ground.settled(key, -97, 63, 0, false);
        checks[0] = 0;
        final var replaced = prep.select(tick + 1, village, Optional.empty(), false).available(key, taken, skipped, nearby);
        assertTrue(replaced.stream().noneMatch(row -> row.x() == -97));
        assertTrue(checks[0] > 600);
        System.out.println("sparse-ground rows=" + full.size() + " pages=" + pages + " cold=" + coldChecks
            + " warm=" + warmChecks + " results=" + List.of(cold.hashCode(),now.hashCode(),replaced.hashCode()));
        assertEquals(List.of(31L,32L,33L), pages);
        assertEquals(0, warmChecks);
    }

    @Test
    void twoSparseRepairVillagesSharePagesAndDenseOrExpiredSelectionsStayImmediate() {
        final var ground = crater(recorded(List.of()));
        final var preparations = new VillagerGroundPreparations(ground);
        final List<VillagerResidentView> members = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            final var view = VillagerResidentViews.view(world, i * 300, "carpenter",
                VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
            final String key = "separate-repair-" + i;
            members.add(new VillagerResidentView(view.resident(), view.snapshot(), view.world(), view.position(),
                view.phase(), false, key, view.position()));
            final List<VillagerGroundDamageStore.Cell> cells = new ArrayList<>();
            for (int cell = 0; cell < 257; cell++) cells.add(new VillagerGroundDamageStore.Cell(
                world.worldId(), i * 300 + cell, 63, 0, "minecraft:dirt"));
            creeperCells(ground, key, cells);
        }
        final var capture = VillagerResidentViews.capture(tick, members.toArray(VillagerResidentView[]::new));
        final var villages = List.copyOf(capture.villages().values());
        final int[] probes = {0};
        final var skipped = new java.util.HashSet<String>() {
            @Override public boolean contains(Object item) { probes[0]++; return super.contains(item); }
        };
        skipped.add("not-one-of-these-villages|0,63,0");
        final Map<Long,Runnable> callbacks = new HashMap<>();
        preparations.scheduleWith((delay,action) -> {
            final long at = tick + delay;
            assertTrue(callbacks.putIfAbsent(at,action) == null);
            return () -> callbacks.remove(at,action);
        }, () -> tick, village -> true);
        final var current = villages.stream().map(v -> preparations.select(tick,v,Optional.empty(),false)).toList();
        for (int i = 0; i < 2; i++) current.get(i).available(villages.get(i).key(),Set.of(),skipped,Map.of());
        final long first = tick;
        tick += 30;
        preparations.beforeCheck(tick,first + 40,capture,Set.of());
        final List<List<Integer>> remaining = new ArrayList<>();
        for (tick = first + 31; tick <= first + 36; tick++) {
            final Runnable callback = callbacks.remove(tick);
            assertTrue(callback != null, "both villages share one genuine callback per spare tick");
            callback.run();
            final List<Integer> byHome = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                probes[0] = 0;
                assertEquals(257,current.get(i).available(villages.get(i).key(),Set.of(),skipped,Map.of()).size());
                byHome.add(probes[0]);
            }
            remaining.add(byHome);
        }
        assertTrue(callbacks.isEmpty());
        assertEquals(List.of(List.of(257,257),List.of(257,257),List.of(257,257),List.of(257,257),
            List.of(0,257),List.of(0,0)),remaining);
        final var village = villages.getFirst();
        final var order = current.getFirst();
        final int firstX = order.available(village.key(),Set.of(),Set.of(),Map.of()).getFirst().x();
        for (int i = 0; i < 260; i++) skipped.add("other|" + i + ",63,0");
        skipped.add(village.key() + "|" + firstX + ",63,0");
        probes[0] = 0;
        final var dense = order.available(village.key(),Set.of(),skipped,Map.of());
        assertEquals(256,dense.size());
        assertTrue(dense.stream().noneMatch(row -> row.x() == firstX));
        assertEquals(257,probes[0],"a global skip map exceeding the row count retains the original scan");
        creeperCells(ground, village.key(),List.of(new VillagerGroundDamageStore.Cell(world.worldId(),999,63,0,"minecraft:dirt")));
        tick = first + 70;
        preparations.beforeCheck(tick,first + 80,capture,Set.of());
        assertTrue(callbacks.isEmpty(),"a village without an actual request in the previous check cannot start another preview");
        preparations.forget(village.key());
        var replaced = preparations.select(tick,village,Optional.empty(),false);
        skipped.clear();
        skipped.add("other|-1,63,0");
        probes[0] = 0;
        assertEquals(258,replaced.available(village.key(),Set.of(),skipped,Map.of()).size());
        assertEquals(258,probes[0],"village removal drops the old completed index");
        System.out.println("repair page sharing=" + remaining + " dense=257 freshAfterForget=" + probes[0]);
    }

    @Test
    void stoppedOrLateGroundPreparationCannotRankAnOldVillage() {
        final var plans = recorded(List.of());
        final var ground = crater(plans);
        final var repairs = repairs(plans, ground);
        final var key = carpenter.villageKey();
        final long first = tick;
        final int[] distances = {0};
        final var center = new org.bukkit.Location(world.world(), 0, 64, 0) {
            @Override public double distanceSquared(org.bukkit.Location other) {
                distances[0]++;
                return super.distanceSquared(other);
            }
        };
        final var view = new VillagerResidentView(carpenter.resident(), carpenter.snapshot(), carpenter.world(),
            carpenter.position(), carpenter.phase(), false, key, center);
        final var capture = VillagerResidentViews.capture(tick, view);
        final List<Runnable> callbacks = new ArrayList<>();
        repairs.groundPreparations().scheduleWith((delay, action) -> {
            callbacks.add(action);
            return () -> { };
        }, () -> tick, village -> true);
        final var dirt = "minecraft:dirt";
        creeperCells(ground, key, List.of(new VillagerGroundDamageStore.Cell(world.worldId(), 0, 63, 0, dirt)));
        core.inventory.carry(view.actorId(), dirt, 3);
        repairs.tick(tick, capture, Set.of(), Map.of());
        cancellableRepairs(core);
        assertTrue(repairs.preempt(view.actorId(), tick));
        creeperCells(ground, key, List.of(new VillagerGroundDamageStore.Cell(world.worldId(), 1, 63, 0, dirt)));
        tick = first + 30;
        repairs.groundPreparations().beforeCheck(tick, first + 40, capture, Set.of(), keyToPrepare -> true);
        assertEquals(1, callbacks.size());
        tick = first + 40;
        callbacks.getFirst().run();
        assertEquals(1, distances[0], "a late callback cannot rebuild on the host tick");
        repairs.tick(tick, capture, Set.of(), Map.of());
        assertEquals(3, distances[0], "ordinary dispatch immediately rebuilt the two current cells");
        assertTrue(repairs.preempt(view.actorId(), tick));
        creeperCells(ground, key, List.of(new VillagerGroundDamageStore.Cell(world.worldId(), 2, 63, 0, dirt)));
        tick = first + 70;
        repairs.groundPreparations().beforeCheck(tick, first + 80, capture, Set.of(), keyToPrepare -> true);
        assertEquals(2, callbacks.size());
        repairs.stop();
        tick++;
        callbacks.getLast().run();
        assertEquals(3, distances[0], "an already-delivered callback cannot revive a stopped owner");
        repairs.tick(tick, capture, Set.of(), Map.of());
        assertEquals(6, distances[0], "after wake the first genuine demand starts cold");
    }

    @Test
    void groundAnExplosionEmptiedIsMendedAfterThePlansBlocksAndItsRowRemoved() {
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        this.blocks.put("1,64,0", "minecraft:cobblestone");
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 1, 64, 0}));
        this.blocks.remove("0,64,0");
        this.checkAfterCreeper(plans);
        final VillagerGroundDamage ground = this.crater(plans, new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:grass_block[snowy=false]"),
            new VillagerGroundDamage.Removed(11, 62, 0, "minecraft:dirt"), new VillagerGroundDamage.Removed(13, 63, 0, "minecraft:stone"));
        this.blocks.put("13,63,0", "minecraft:water[level=0]");
        final VillagerRepairs repairs = this.repairs(plans, ground);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 1);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:dirt", 2);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.carpenter);

        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(0.0D, Math.floor(this.core.worldActions.last().target().x()), "the plan's block first");
        this.core.worldActions.complete();
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        repairs.tick(this.tick + VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        assertEquals(62.0D, Math.floor(this.core.worldActions.last().target().y()), "then the ground, from the bottom up");
        assertEquals(Optional.of("minecraft:dirt"), this.core.worldActions.last().placedState());
        this.core.worldActions.complete();
        this.blocks.put("11,62,0", "minecraft:dirt");
        repairs.tick(this.tick + 2 * VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        assertEquals(63.0D, Math.floor(this.core.worldActions.last().target().y()), "grass is put back as dirt");
        assertEquals(1, ground.count(this.carpenter.villageKey()), "the mended cell and the nonempty water cell left the record");

        // A water-filled target or a later stone replacement never receives a placement.
        this.blocks.put("13,63,0", "minecraft:cobblestone");
        this.core.worldActions.complete();
        repairs.tick(this.tick + 3 * VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        repairs.tick(this.tick + 4 * VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        assertEquals(0, ground.count(this.carpenter.villageKey()));
        assertEquals(3, this.core.worldActions.submissions.size());
    }

    @Test
    void groundRepairPrefersAnIdleCarrierOverInterruptingForestry() {
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans, new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt"));
        final var repairs = this.repairs(plans, ground);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:dirt", 1);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 1);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter, this.baker);
        final var forestry = Set.of(this.carpenter.actorId());
        final var interrupted = new ArrayList<ai.epic.core.api.actor.ActorId>();
        final var work = new VillagerInterruptibleWork(forestry, Set.of(), (actor, at) -> interrupted.add(actor));

        repairs.tick(this.tick, capture, Set.of(), Map.of("forestry", forestry), work);

        assertEquals(Set.of(this.baker.actorId()), repairs.activeActorIds());
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertTrue(interrupted.isEmpty());
    }

    @Test
    void aCraterTheVillageCannotFillIsSaidOnceWithWhatItLacks() {
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of());
        final List<VillagerGroundDamage.Removed> blast = new java.util.ArrayList<>();
        for (int x = 11; x < 16; x++) {
            blast.add(new VillagerGroundDamage.Removed(x, 63, 0, "minecraft:grass_block[snowy=false]"));
        }
        blast.add(new VillagerGroundDamage.Removed(11, 63, 1, "minecraft:stone"));
        final VillagerGroundDamage ground = this.crater(plans, blast.toArray(VillagerGroundDamage.Removed[]::new));
        final List<String> warnings = new java.util.ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                if (record.getLevel() == java.util.logging.Level.WARNING) {
                    warnings.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger.getLogger("test").addHandler(handler);
        try {
            final VillagerRepairs repairs = this.repairs(plans, ground);
            final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.carpenter, this.baker);
            long now = this.tick;
            repairs.tick(now, capture, Set.of(), Map.of());
            assertEquals(1, java.util.stream.Stream.of(this.carpenter, this.baker)
                .filter(view -> !repairs.wishes(view.actorId()).isEmpty()).count(), "one builder at a time asks for an item");
            // Nobody brings dirt or stone: each wait runs out in turn, and the village says so once.
            for (int check = 0; check < 8; check++) {
                now += VillagerRepairs.WAIT_TICKS;
                repairs.tick(now, capture, Set.of(), Map.of());
                now += VillagerRepairs.CHECK_PERIOD_TICKS;
                repairs.tick(now, capture, Set.of(), Map.of());
            }
            assertEquals(2, warnings.size(), warnings.toString());
            assertTrue(warnings.getFirst().contains("cannot finish mending the ground: needs minecraft:dirt x5"), warnings.getFirst());
            assertTrue(warnings.getLast().contains("needs minecraft:dirt x5, minecraft:stone x1"), warnings.getLast());
            assertTrue(warnings.getFirst().endsWith("needs minecraft:dirt x5; dirt comes from its dirt pit, which digs while its"
                + " chests are short of it, so the ground waits for what the pit brings up."), warnings.getFirst());
            assertTrue(warnings.getLast().endsWith("; dirt comes from its dirt pit, which digs while its chests are short of it,"
                + " and the rest (minecraft:stone) waits for what the village comes to hold."), warnings.getLast());
            assertTrue(this.core.worldActions.submissions.isEmpty());
            assertEquals(6, repairs.groundStatus(this.carpenter.villageKey())[0]);
            assertEquals(6, repairs.groundStatus(this.carpenter.villageKey())[1], "the expired backoff leaves all six recorded cells eligible for a future funded repair");
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void theGroundLeavesInTheChestsWhatTheDoorsStillMiss() {
        final VillagerVillagePlans plans = this.recorded(List.<int[]>of());
        final VillagerGroundDamage ground = this.crater(plans, new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(12, 63, 0, "minecraft:dirt"), new VillagerGroundDamage.Removed(13, 63, 0, "minecraft:dirt"));
        final int[] stock = {2};
        final int[] doorReads = {0}, chestReads = {0};
        final List<String> warnings = new java.util.ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                if (record.getLevel() == java.util.logging.Level.WARNING) {
                    warnings.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger.getLogger("test").addHandler(handler);
        try {
            final VillagerRepairs repairs = this.repairs(plans, ground);
            repairs.doorReserve(new VillagerRepairs.DoorReserve() {
                @Override
                public int missingDoorBlocks(final String villageKey) {
                    doorReads[0]++;
                    return 2;
                }

                @Override
                public int stock(final String villageKey, final ai.epic.core.api.inventory.ItemKey item) {
                    chestReads[0]++;
                    return stock[0];
                }
            });
            final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.carpenter, this.baker);
            repairs.tick(this.tick, capture, Set.of(), Map.of());
            assertEquals(Map.of(this.carpenter.actorId(), 1, this.baker.actorId(), 1), this.core.inventory.aggregateReads,
                "three blocked dirt cells share one material observation per eligible builder");
            assertTrue(this.core.inventory.snapshotReads.isEmpty(), "door reserves leave no load to size");
            assertTrue(repairs.wishes(this.carpenter.actorId()).isEmpty() && repairs.wishes(this.baker.actorId()).isEmpty(),
                "two dirt in the chest and two door blocks missed: the ground asks for none");
            assertEquals(java.util.List.of(1,1), java.util.List.of(doorReads[0],chestReads[0]),
                "One current door and chest observation for three unfilled dirt cells");
            assertEquals(1, warnings.size(), warnings.toString());
            assertTrue(warnings.getFirst().contains("needs minecraft:dirt x3"), warnings.getFirst());
            assertTrue(warnings.getFirst().endsWith("; its residents still miss 2 door blocks."), warnings.getFirst());
            repairs.tick(this.tick + VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
            assertEquals(1, warnings.size(), "said once");

            stock[0] = 10;
            repairs.tick(this.tick + VillagerRepairCadence.DAY, capture, Set.of(), Map.of());
            assertEquals(1, java.util.stream.Stream.of(this.carpenter, this.baker)
                .filter(view -> !repairs.wishes(view.actorId()).isEmpty()).count(), "more in the chest than the doors miss: a builder asks");
            assertEquals(1, repairs.wishes(this.carpenter.actorId()).getFirst().missing(),
                "a successful count-only snapshot with no listed slots keeps the one-block fallback");
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void repeatedDoorReservedCellsReportOncePerMaterialRunAndReadAgainOnTheNextPass(
        @org.junit.jupiter.api.io.TempDir final java.nio.file.Path directory
    ) throws java.io.IOException {
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans);
        final var village = this.carpenter.villageKey();
        final var groundStates = List.of("minecraft:dirt", "minecraft:dirt", "minecraft:oak_planks",
            "minecraft:oak_planks", "minecraft:dirt");
        for (int i = 0; i < groundStates.size(); i++) {
            creeperCells(ground, village, List.of(new VillagerGroundDamageStore.Cell(this.world.worldId(), 11 + i, 63, 0, groundStates.get(i))));
        }
        final var repairs = this.repairs(plans, ground);
        this.groundStock(repairs, new int[]{2}, 2);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        final List<String> warnings = new java.util.ArrayList<>();
        final var logger = Logger.getLogger("test");
        final var messages = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord record) {
                if (record.getMessage().contains("cannot finish mending the ground")) warnings.add(record.getMessage());
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        final var path = directory.resolve("shortage.jfr");
        logger.addHandler(messages);
        try (var trace = new jdk.jfr.Recording()) {
            // Count full diagnostic projections in the real repair pass without instrumenting its production code.
            trace.enable("jdk.MethodTrace").with("filter", VillagerRepairs.class.getName() + "::reportShortage")
                .withThreshold(java.time.Duration.ZERO).withoutStackTrace();
            trace.start();
            repairs.tick(this.tick, capture, Set.of(), Map.of());
            repairs.tick(this.tick + VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
            trace.stop();
            trace.dump(path);
        } finally {
            logger.removeHandler(messages);
        }
        final String dirt = "Village " + village + " cannot finish mending the ground: needs minecraft:dirt x3";
        final String suffix = "; dirt comes from its dirt pit, which digs while its chests are short of it, so the ground waits"
            + " for what the pit brings up; its residents still miss 2 door blocks.";
        assertEquals(List.of(dirt+suffix), warnings, "only originally natural dirt is eligible; the old plank site is untouched");
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(repairs.wishes(this.carpenter.actorId()).isEmpty());
        final long reports = jdk.jfr.consumer.RecordingFile.readAllEvents(path).stream()
            .filter(event -> event.getEventType().getName().equals("jdk.MethodTrace"))
            .map(event -> (jdk.jfr.consumer.RecordedMethod) event.getValue("method"))
            .filter(method -> method.getType().getName().equals(VillagerRepairs.class.getName()) && method.getName().equals("reportShortage"))
            .count();
        assertEquals(1, reports, "one real damage assessment; the quiet 40-tick callback does not repeat it");
    }

    @Test
    void groundRepairLeavesTwoCarriedDoorBlocksButCanSpendASpareThird() {
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans, new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt"));
        final var repairs = this.repairs(plans, ground);
        repairs.doorReserve(new VillagerRepairs.DoorReserve() {
            @Override public int missingDoorBlocks(String village) { return 0; }
            @Override public int stock(String village, ItemKey item) { return 0; }
        });
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:dirt", 2);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);

        repairs.tick(this.tick, capture, Set.of(), Map.of());

        assertTrue(this.core.worldActions.submissions.isEmpty(), "the two recovered door blocks are already spoken for");
        // A plank is equivalent door stock. One dirt can now be spent while two blocks remain.
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 1);
        repairs.tick(this.tick + 400L, capture, Set.of(), Map.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "one extra block can mend the ground");
    }

    @Test
    void anInterveningPhysicalPlacementRechecksTheSameMaterialsShortage() {
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans, new VillagerGroundDamage.Removed(11,63,0,"minecraft:dirt"),
            new VillagerGroundDamage.Removed(12,63,0,"minecraft:stone"), new VillagerGroundDamage.Removed(13,63,0,"minecraft:dirt"));
        ground.smelters(village -> true);
        final var repairs = this.repairs(plans, ground);
        final int[] doors = {2};
        repairs.doorReserve(new VillagerRepairs.DoorReserve() {
            @Override public int missingDoorBlocks(String village) { return doors[0]; }
            @Override public int stock(String village, ItemKey item) { return 2; }
        });
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:stone", 1);
        this.core.worldActions.decide = request -> {
            doors[0] = 12;
            return null;
        };
        final var buffer = new java.io.ByteArrayOutputStream();
        final var output = new java.util.logging.StreamHandler(buffer, new java.util.logging.SimpleFormatter());
        final var logger = Logger.getLogger("test");
        logger.addHandler(output);
        try {
            repairs.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter, this.baker), Set.of(), Map.of());
        } finally {
            logger.removeHandler(output);
            output.close();
        }
        final var lines = buffer.toString(java.nio.charset.StandardCharsets.UTF_8).lines()
            .filter(line -> line.contains("cannot finish mending the ground")).toList();
        assertEquals(2, lines.size(), lines.toString());
        assertTrue(lines.getFirst().endsWith("still miss 2 door blocks."));
        assertTrue(lines.getLast().endsWith("still miss 12 door blocks."));
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(12, this.core.worldActions.last().target().x() - 0.5);
    }

    @Test
    void remainingBuildersAreReadAgainAfterAPlacementSubmissionChangesTheirCarriedGoods() {
        var plans = this.recorded(List.of());
        var ground = this.crater(plans, new VillagerGroundDamage.Removed(11,63,0,"minecraft:dirt"),
            new VillagerGroundDamage.Removed(12,63,0,"minecraft:dirt"));
        var repairs = this.repairs(plans,ground);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:dirt", 1);
        this.core.worldActions.decide = request -> {
            if (request.actorId().equals(this.carpenter.actorId())) {
                this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 1);
            }
            return null;
        };
        repairs.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter, this.baker), Set.of(), Map.of());
        assertEquals(List.of(this.carpenter.actorId(), this.baker.actorId()),
            this.core.worldActions.submissions.stream().map(request -> request.actorId()).toList());
        assertEquals(List.of(11,12), this.core.worldActions.submissions.stream()
            .map(request -> (int)Math.floor(request.target().x())).toList());
    }

    @Test
    void aBuilderFetchesForTheConnectedCraterAndPlacesFromItsRealLoad() {
        this.core.inventory.storageSlots.put(this.carpenter.actorId(),
            List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.empty())));
        final VillagerVillagePlans plans = this.recorded(List.of());
        final VillagerGroundDamage ground = this.crater(plans,
            new VillagerGroundDamage.Removed(10, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(12, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(12, 64, 0, "minecraft:grass_block"),
            new VillagerGroundDamage.Removed(19, 63, 0, "minecraft:dirt"));
        final VillagerRepairs repairs = this.repairs(plans, ground);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(this.tick, this.carpenter, this.baker);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(4, repairs.wishes(this.carpenter.actorId()).getFirst().missing());
        assertTrue(repairs.wishes(this.baker.actorId()).isEmpty());
        final var catalog = new VillagerVillageFeatureCatalog(
            (kind, at, x, y, z) -> new org.bukkit.Location(at, x + .5D, y, z + .5D));
        catalog.observe(this.carpenter.villageKey(), this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 8, 64, 0)), 0L);
        final var storehouse = new VillagerStorehouse(this.core.inventory, this.core.workOutcomes(), catalog,
            (at, x, y, z) -> Map.of(new ItemKey("minecraft:dirt"), 3),
            actor -> ai.epic.core.api.ApiResult.success(repairs.wishes(actor)), actor -> { }, Logger.getLogger("test"));
        storehouse.tick(this.tick, capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.transfers.size());
        assertEquals(3, this.core.inventory.transfers.getFirst().amount());
        this.core.inventory.completeTransfer();
        assertEquals(3, this.core.inventory.count(this.carpenter.actorId(), "minecraft:dirt"));
        for (int left = 3; left > 0; left--) {
            this.tick += left == 3 ? VillagerRepairs.CHECK_PERIOD_TICKS : 1;
            repairs.tick(this.tick, capture, Set.of(), Map.of());
            assertEquals(4 - left, this.core.worldActions.submissions.size(), "same builder continues on the next tick");
            assertTrue(repairs.wishes(this.carpenter.actorId()).isEmpty());
            final var action = this.core.worldActions.last();
            assertEquals(this.carpenter.actorId(), action.actorId());
            assertEquals(Optional.of("minecraft:dirt"), action.placedState());
            assertEquals(1, action.constraints().maximumChangedBlocks());
            this.core.worldActions.complete();
            this.blocks.put((int)Math.floor(action.target().x()) + "," + (int)Math.floor(action.target().y())
                + "," + (int)Math.floor(action.target().z()), "minecraft:dirt");
            this.core.inventory.carry(this.carpenter.actorId(), "minecraft:dirt", left - 1);
        }
    }

    @Test
    void aPartlyLoadedBuilderWithdrawsOnceBeforeMendingFromTheActualPartialDelivery() {
        final var actor = this.carpenter.actorId();
        final var dirt = new ItemKey("minecraft:dirt");
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans);
        final var cells = new java.util.ArrayList<ai.epic.villagers.plan.VillagerGroundDamageStore.Cell>();
        for (int x = 10; x < 50; x++) {
            cells.add(new ai.epic.villagers.plan.VillagerGroundDamageStore.Cell(this.world.worldId(), x, 63, 0, dirt.value()));
        }
        cells.add(new ai.epic.villagers.plan.VillagerGroundDamageStore.Cell(this.world.worldId(), 51, 63, 0, dirt.value()));
        creeperCells(ground, this.carpenter.villageKey(), cells);
        final var repairs = this.repairs(plans, ground);
        final int[] stock = {80};
        this.groundStock(repairs, stock, 4);
        this.keepDoorBlocks(actor);
        this.core.inventory.carry(actor, dirt.value(), 1);
        this.core.inventory.storageSlots.put(actor, List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.empty())));
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(0, this.core.worldActions.submissions.size(), "the builder collects before visiting the excavation");
        assertEquals(39, repairs.wishes(actor).getFirst().missing(), "the held block covers one cell, beyond the gap is another site");
        stock[0] = 12;
        assertEquals(8, repairs.wishes(actor).getFirst().missing(), "four real door blocks remain in the chest");
        final var storehouse = this.groundStorehouse(dirt, stock, repairs);
        storehouse.tick(this.tick, capture, Set.of(), Set.of());
        assertEquals(8, this.core.inventory.transfers.getFirst().amount());
        this.tick += 3 * VillagerRepairs.CHECK_PERIOD_TICKS;
        repairs.tick(this.tick, capture, Set.of(), Map.of("storehouse", storehouse.activeActorIds()));
        assertTrue(this.core.worldActions.submissions.isEmpty(), "an in-flight physical withdrawal owns the builder");
        this.core.inventory.completeTransfer(2);
        stock[0] -= 2;
        storehouse.tick(this.tick, capture, Set.of(), Set.of());
        for (int remaining = 3; remaining > 0; remaining--) {
            this.tick += remaining == 3 ? VillagerRepairs.CHECK_PERIOD_TICKS : 1;
            repairs.tick(this.tick, capture, Set.of(), Map.of());
            assertEquals(4 - remaining, this.core.worldActions.submissions.size());
            assertTrue(repairs.wishes(actor).isEmpty(), "one partial delivery already ends procurement");
            final var action = this.core.worldActions.last();
            assertEquals(actor, action.actorId());
            assertEquals(1, action.constraints().maximumChangedBlocks());
            this.core.worldActions.complete();
            this.blocks.put((int)Math.floor(action.target().x()) + ",63,0", dirt.value());
            this.core.inventory.carry(actor, dirt.value(), remaining - 1);
        }
        assertEquals(1, this.core.inventory.transfers.size());
    }

    @Test
    void aPartlyLoadedBuilderUsesItsOwnDirtIfNoSupplyCanBeCollected() {
        final var actor = this.carpenter.actorId();
        final var dirt = new ItemKey("minecraft:dirt");
        final var plans = this.recorded(List.of());
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        final var ground = this.crater(plans, new VillagerGroundDamage.Removed(10, 63, 0, dirt.value()),
            new VillagerGroundDamage.Removed(11, 63, 0, dirt.value()));
        final var repairs = this.repairs(plans, ground);
        this.core.inventory.carry(actor, dirt.value(), 1);
        this.core.inventory.storageSlots.put(actor, List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.empty())));
        final int[] stock = {3};
        this.groundStock(repairs, stock, 2);
        this.keepDoorBlocks(actor);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(1, repairs.wishes(actor).getFirst().missing());
        final var storehouse = this.groundStorehouse(dirt, stock, repairs);
        storehouse.tick(this.tick, capture, Set.of(), Set.of());
        this.core.inventory.failTransfer("approach_failed");
        this.tick += 3 * VillagerRepairs.CHECK_PERIOD_TICKS;
        storehouse.tick(this.tick, capture, Set.of(), Set.of());
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "a missed optional pickup cannot starve the mend");
        repairs.stop();
        stock[0] = 2;
        repairs.tick(++this.tick, capture, Set.of(), Map.of());
        assertEquals(2, this.core.worldActions.submissions.size(), "reserved-only stock never delays the carried block");
        assertTrue(repairs.wishes(actor).isEmpty());
    }

    @Test
    void topUpRespectsRealSlotHeadroomAndFullStackTransferCapacity() {
        final var actor = this.carpenter.actorId();
        final var dirt = new ItemKey("minecraft:dirt");
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans);
        final var cells = new java.util.ArrayList<ai.epic.villagers.plan.VillagerGroundDamageStore.Cell>();
        for (int x = 10; x < 100; x++) {
            cells.add(new ai.epic.villagers.plan.VillagerGroundDamageStore.Cell(this.world.worldId(), x, 63, 0, dirt.value()));
        }
        creeperCells(ground, this.carpenter.villageKey(), cells);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        final var repairs = this.repairs(plans, ground);
        this.groundStock(repairs, new int[]{90}, 0);
        this.keepDoorBlocks(actor);
        final var stack = new ai.epic.core.api.inventory.ItemStackSnapshot(dirt, 60, 64,
            java.util.OptionalInt.empty(), java.util.OptionalInt.empty(), false, Map.of(), true, Optional.empty(), Optional.empty(), Map.of());
        this.core.inventory.storageSlots.put(actor, List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.of(stack))));
        this.core.inventory.carry(actor, dirt.value(), 60);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(4, repairs.wishes(actor).getFirst().missing(), "only four physical spaces are available");
        repairs.stop();
        this.core.inventory.storageSlots.put(actor, List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.empty())));
        this.core.inventory.carry(actor, dirt.value(), 1);
        repairs.tick(++this.tick, capture, Set.of(), Map.of());
        assertEquals(64, repairs.wishes(actor).getFirst().missing(), "existing cargo does not shrink a full separate chest transfer");
        assertEquals(65, repairs.reservedGround(actor, dirt));
    }

    @Test
    void twoPartlyLoadedBuildersAskOnlyForTheBalanceOfTheirSharedSite() {
        final var dirt = new ItemKey("minecraft:dirt");
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans, new VillagerGroundDamage.Removed(10, 63, 0, dirt.value()),
            new VillagerGroundDamage.Removed(11, 63, 0, dirt.value()), new VillagerGroundDamage.Removed(12, 63, 0, dirt.value()),
            new VillagerGroundDamage.Removed(13, 63, 0, dirt.value()), new VillagerGroundDamage.Removed(14, 63, 0, dirt.value()));
        final var repairs = this.repairs(plans, ground);
        this.groundStock(repairs, new int[]{8}, 0);
        this.keepDoorBlocks(this.carpenter.actorId());
        this.keepDoorBlocks(this.baker.actorId());
        this.core.inventory.carry(this.carpenter.actorId(), dirt.value(), 1);
        this.core.inventory.carry(this.baker.actorId(), dirt.value(), 2);
        this.core.inventory.storageSlots.put(this.carpenter.actorId(),
            List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.empty())));
        repairs.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter, this.baker), Set.of(), Map.of());
        assertEquals(2, repairs.wishes(this.carpenter.actorId()).getFirst().missing());
        assertTrue(repairs.wishes(this.baker.actorId()).isEmpty());
        assertEquals(this.baker.actorId(), this.core.worldActions.last().actorId());
    }

    @Test
    void oneDecisionSharesConnectedComponentsAndDropsASettledBridgeWithoutJoiningPitLayers() {
        final var loads = new VillagerGroundRepairLoads();
        final var pit = List.of(new ai.epic.villagers.mining.VillagerDirtPitLayout.Cell(14, 63, 0, 0),
            new ai.epic.villagers.mining.VillagerDirtPitLayout.Cell(14, 62, 0, 1));
        loads.observe("village", 1, pit);
        final var points = new java.util.ArrayList<VillagerGroundRepairLoads.Point>();
        final var journal = new java.util.ArrayList<ai.epic.villagers.plan.VillagerGroundDamageStore.Cell>();
        for (int x = 8; x <= 16; x++) {
            points.add(new VillagerGroundRepairLoads.Point(x, 63, 0));
            journal.add(new ai.epic.villagers.plan.VillagerGroundDamageStore.Cell(this.world.worldId(), x, 63, 0,
                x == 9 ? "minecraft:sand" : "minecraft:dirt"));
        }
        final var groups = loads.groups("village", journal);
        final var dirt = new ItemKey("minecraft:dirt");
        final var first = groups.at(points.get(2), dirt);
        assertEquals(Set.copyOf(points.subList(2, 6)), first);
        org.junit.jupiter.api.Assertions.assertSame(first, groups.at(points.get(5), dirt), "a second builder reuses the exact original footprint");
        org.junit.jupiter.api.Assertions.assertSame(groups.item("minecraft:dirt"), groups.item("minecraft:dirt"));
        assertEquals(Set.of(points.get(6)), groups.at(points.get(6), dirt), "pit surface excludes lower and adjacent ground cells");
        final var lower = new VillagerGroundRepairLoads.Point(14, 62, 0);
        assertEquals(Set.of(lower), groups.at(lower, dirt));
        groups.settled(points.get(4));
        assertEquals(Set.of(points.get(2), points.get(3)), groups.at(points.get(2), dirt));
        assertEquals(Set.of(points.get(5)), groups.at(points.get(5), dirt));
        assertEquals(4, first.size(), "existing worker retains its original site and verifies each placement");
    }

    private VillagerStorehouse groundStorehouse(ItemKey dirt, int[] stock, VillagerRepairs repairs) {
        final var catalog = new VillagerVillageFeatureCatalog(
            (kind, at, x, y, z) -> new org.bukkit.Location(at, x + .5D, y, z + .5D));
        catalog.observe(this.carpenter.villageKey(), this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 8, 64, 0)), 0L);
        return new VillagerStorehouse(this.core.inventory, this.core.workOutcomes(), catalog,
            (at, x, y, z) -> Map.of(dirt, stock[0]), who -> ai.epic.core.api.ApiResult.success(repairs.wishes(who)),
            who -> { }, Logger.getLogger("test"));
    }

    /** Leaves the real door reserve on a partly loaded builder so the staged dirt is spare. */
    private void keepDoorBlocks(final ActorId builder) {
        this.core.inventory.carry(builder, "minecraft:oak_planks",
            ai.epic.villagers.role.VillagerNeedsPolicy.BARRICADE_BLOCKS_WANTED);
    }

    private void groundStock(final VillagerRepairs repairs, final int[] stock, final int doors) {
        repairs.doorReserve(new VillagerRepairs.DoorReserve() {
            public int missingDoorBlocks(String village) { return doors; }
            public int stock(String village, ItemKey item) { return stock[0]; }
        });
    }

    @Test
    void theSameBuildersGroundLoadSurvivesTemporaryPlacementPressure() {
        final var actor = this.carpenter.actorId();
        final var item = new ItemKey("minecraft:dirt");
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans);
        final var holes = new java.util.ArrayList<ai.epic.villagers.plan.VillagerGroundDamageStore.Cell>();
        for (int x = 10; x < 51; x++) {
            holes.add(new ai.epic.villagers.plan.VillagerGroundDamageStore.Cell(this.world.worldId(), x, 63, 0, item.value()));
        }
        creeperCells(ground, this.carpenter.villageKey(), holes);
        this.core.inventory.storageSlots.put(actor, List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.empty())));
        final var repairs = this.repairs(plans, ground);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(41, repairs.wishes(actor).getFirst().missing());
        this.core.inventory.carry(actor, item.value(), 41);
        assertEquals(41, repairs.reservedGround(actor, item), "pickup precedes the builder's next check");
        assertEquals(0, repairs.reservedGround(this.baker.actorId(), item));
        assertEquals(0, repairs.reservedGround(actor, new ItemKey("minecraft:sand")));
        this.core.worldActions.refusal = ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.UNAVAILABLE, "planning_paused_for_server_pressure", "fixture");
        this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(41, repairs.reservedGround(actor, item), "a pressure pause does not abandon the job or its load");
        assertTrue(repairs.activeActorIds().contains(actor), "ordinary digging cannot take a builder away during this backoff");
        assertEquals(1, this.core.worldActions.submissions.size());
        this.core.worldActions.refusal = null;
        repairs.tick(this.tick + VillagerRepairs.CHECK_PERIOD_TICKS, capture, Set.of(), Map.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "the existing pressure backoff remains in force");
        this.tick += VillagerMutations.PROVENANCE_RETRY_TICKS;
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(2, this.core.worldActions.submissions.size());
        assertEquals(this.core.worldActions.submissions.getFirst().target(), this.core.worldActions.last().target());
        this.core.worldActions.fail("approach_refused_planning_paused_for_server_pressure");
        repairs.tick(++this.tick, capture, Set.of(), Map.of());
        assertEquals(41, repairs.reservedGround(actor, item), "a pressure refusal during approach preserves the same reservation");
        this.tick += VillagerMutations.PROVENANCE_RETRY_TICKS;
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(3, this.core.worldActions.submissions.size());
        this.core.worldActions.complete();
        this.core.inventory.carry(actor, item.value(), 40);
        repairs.tick(++this.tick, capture, Set.of(), Map.of());
        assertEquals(40, repairs.reservedGround(actor, item));
        assertTrue(repairs.preempt(actor, ++this.tick));
        assertEquals(0, repairs.reservedGround(actor, item));
    }

    @Test
    void aLoadedBuilderWaitsThroughOneBusyObservationAndKeepsPlacingAcrossTheSameCrater() {
        final var actor = this.carpenter.actorId();
        final var dirt = new ItemKey("minecraft:dirt");
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans);
        final var cells = new java.util.ArrayList<ai.epic.villagers.plan.VillagerGroundDamageStore.Cell>();
        for (int x = 10; x < 45; x++) {
            cells.add(new ai.epic.villagers.plan.VillagerGroundDamageStore.Cell(this.world.worldId(), x, 63, 0, dirt.value()));
        }
        creeperCells(ground, this.carpenter.villageKey(), cells);
        this.core.inventory.storageSlots.put(actor, List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.empty())));
        final var repairs = this.repairs(plans, ground);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(35, repairs.wishes(actor).getFirst().missing());
        this.core.inventory.carry(actor, dirt.value(), 35);
        this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        this.core.worldActions.complete();
        this.blocks.put("10,63,0", dirt.value());
        this.core.inventory.carry(actor, dirt.value(), 34);
        // A passing observation suspends route submission for this pass. It never grants the digger those 34 items.
        repairs.tick(++this.tick, capture, Set.of(), Map.of("field work", Set.of(actor)));
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(34, repairs.reservedGround(actor, dirt));
        this.blocks.put("11,63,0", "minecraft:stone");
        for (int x = 12; x <= 14; x++) {
            this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
            repairs.tick(this.tick, capture, Set.of(), Map.of());
            final var request = this.core.worldActions.last();
            assertEquals(x, (int) Math.floor(request.target().x()));
            assertEquals(actor, request.actorId());
            assertEquals(1, request.constraints().maximumChangedBlocks());
            assertTrue(repairs.wishes(actor).isEmpty());
            assertTrue(repairs.reservedGround(actor, dirt) >= 32 - (x - 12));
            this.core.worldActions.complete();
            this.blocks.put(x + ",63,0", dirt.value());
            this.core.inventory.carry(actor, dirt.value(), 33 - (x - 12));
        }
        assertEquals(4, this.core.worldActions.submissions.size());
        assertTrue(this.core.inventory.transfers.isEmpty());
    }

    @Test
    void aCellFilledAfterThePreviousCommitDoesNotDropTheVisitBeforeTheNextOpenCell() {
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans,
            new VillagerGroundDamage.Removed(10, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(12, 63, 0, "minecraft:dirt"));
        final var actor = this.carpenter.actorId();
        final var dirt = new ItemKey("minecraft:dirt");
        this.core.inventory.carry(actor, dirt.value(), 3);
        final var repairs = this.repairs(plans, ground);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        this.core.worldActions.complete();
        this.blocks.put("10,63,0", dirt.value());
        this.blocks.put("11,63,0", "minecraft:stone");
        this.core.inventory.carry(actor, dirt.value(), 2);
        repairs.tick(++this.tick, capture, Set.of(), Map.of());
        assertEquals(2, this.core.worldActions.submissions.size());
        assertEquals(12, (int) Math.floor(this.core.worldActions.last().target().x()));
        this.core.worldActions.complete();
        this.core.inventory.carry(actor, dirt.value(), 1);
        repairs.tick(++this.tick, capture, Set.of(), Map.of());
        assertEquals(0, repairs.reservedGround(actor, dirt), "only the true surplus is free once the site is complete");
    }

    @Test
    void aDifferentBuildersBuildingJobDoesNotReleaseTheLoadedGroundBuilder() {
        this.blocks.put("0,64,0", "minecraft:oak_planks");
        this.blocks.put("1,64,0", "minecraft:oak_planks");
        this.blocks.put("2,64,0", "minecraft:oak_planks");
        final var plans = this.recorded(List.<int[]>of(new int[] {0, 64, 0, 2, 64, 0}));
        final var ground = this.crater(plans,
            new VillagerGroundDamage.Removed(10, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt"));
        final var actor = this.carpenter.actorId();
        this.core.inventory.carry(actor, "minecraft:dirt", 2);
        final var repairs = this.repairs(plans, ground);
        repairs.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter), Set.of(), Map.of());
        this.core.worldActions.complete();
        this.blocks.put("10,63,0", "minecraft:dirt");
        this.core.inventory.carry(actor, "minecraft:dirt", 1);
        this.blocks.remove("0,64,0");
        this.checkAfterCreeper(plans);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_planks", 1);
        creeperCells(ground, this.carpenter.villageKey(), List.of(new ai.epic.villagers.plan.VillagerGroundDamageStore.Cell(
            this.world.worldId(), 5, 63, 0, "minecraft:dirt")));
        repairs.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter, this.baker), Set.of(), Map.of());
        assertEquals(3, this.core.worldActions.submissions.size());
        assertTrue(this.core.worldActions.submissions.stream().anyMatch(request ->
            request.actorId().equals(this.baker.actorId()) && request.placedState().equals(Optional.of("minecraft:oak_planks"))));
        assertEquals(actor, this.core.worldActions.last().actorId());
        assertEquals(11, (int) Math.floor(this.core.worldActions.last().target().x()),
            "the closer cell at 5 is a different site from the one this builder supplied");
    }

    @Test
    void lowerCellOnApproachBackoffStillHoldsUpItsColumnWhileBuilderUsesItsLoadNextDoor() {
        var plans=recorded(List.of());
        var ground=crater(plans,
            new VillagerGroundDamage.Removed(10,62,0,"minecraft:dirt"),
            new VillagerGroundDamage.Removed(10,63,0,"minecraft:dirt"),
            new VillagerGroundDamage.Removed(11,63,0,"minecraft:dirt"));
        var actor=carpenter.actorId();
        var dirt=new ItemKey("minecraft:dirt");
        blocks.put("10,61,0","minecraft:stone");
        blocks.put("11,62,0","minecraft:stone");
        blocks.put("9,63,0","minecraft:stone");
        core.inventory.carry(actor,dirt.value(),3);
        var repairs=repairs(plans,ground);
        var capture=VillagerResidentViews.capture(tick,carpenter);
        repairs.tick(tick,capture,Set.of(),Map.of());
        assertEquals(62,(int)Math.floor(core.worldActions.last().target().y()));
        core.worldActions.fail("approach_blocked");
        repairs.tick(++tick,capture,Set.of(),Map.of());
        assertEquals(2,core.worldActions.submissions.size());
        assertEquals(11,(int)Math.floor(core.worldActions.last().target().x()),"adjacent shallower column has a real floor");
        assertEquals(63,(int)Math.floor(core.worldActions.last().target().y()));
        assertEquals(3,repairs.reservedGround(actor,dirt));
        assertTrue(core.inventory.transfers.isEmpty());
        core.worldActions.complete();
        blocks.put("11,63,0",dirt.value());
        core.inventory.carry(actor,dirt.value(),2);
        repairs.tick(++tick,capture,Set.of(),Map.of());
        assertEquals(2,core.worldActions.submissions.size(),"the refused lower cell is still missing");
        tick += VillagerRepairs.SKIP_TICKS;
        repairs.tick(tick,capture,Set.of(),Map.of());
        assertEquals(3,core.worldActions.submissions.size());
        assertEquals(62,(int)Math.floor(core.worldActions.last().target().y()));
        core.worldActions.complete();
        blocks.put("10,62,0",dirt.value());
        core.inventory.carry(actor,dirt.value(),1);
        repairs.tick(++tick,capture,Set.of(),Map.of());
        assertEquals(4,core.worldActions.submissions.size());
        assertEquals(10,(int)Math.floor(core.worldActions.last().target().x()));
        assertEquals(63,(int)Math.floor(core.worldActions.last().target().y()));
    }

    @Test
    void aNeighborWhoseApproachFailsKeepsItsCellBackoffButReleasesTheBuilderToAnotherCellOfTheSite() {
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans,
            new VillagerGroundDamage.Removed(10, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(12, 63, 0, "minecraft:dirt"));
        final var actor = this.carpenter.actorId();
        final var dirt = new ItemKey("minecraft:dirt");
        this.core.inventory.carry(actor, dirt.value(), 3);
        final var repairs = this.repairs(plans, ground);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        this.core.worldActions.complete();
        this.blocks.put("10,63,0", dirt.value());
        this.core.inventory.carry(actor, dirt.value(), 2);
        repairs.tick(++this.tick, capture, Set.of(), Map.of());
        this.core.worldActions.fail("approach_blocked");
        repairs.tick(++this.tick, capture, Set.of(), Map.of());
        assertEquals(3, this.core.worldActions.submissions.size());
        assertEquals(12, (int) Math.floor(this.core.worldActions.last().target().x()));
        assertEquals(2, repairs.reservedGround(actor, dirt));
        assertEquals(2, this.core.inventory.count(actor, dirt.value()));
    }

    @Test
    void aRefusedLowestCellGivesWayToTheVillagesNextCellAtOnceAndWaitsLongerEachTime() {
        // Live 2026-11-29 on the test server: Firholt's lowest cell 607,59,-1134 was refused no_interaction_standpoint nine times in
        // two hours, and its other dirt cell 607,62,-1089 was first offered at the very end.
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans,
            new VillagerGroundDamage.Removed(11, 60, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(20, 63, 0, "minecraft:dirt"));
        final var actor = this.carpenter.actorId();
        final var dirt = new ItemKey("minecraft:dirt");
        this.core.inventory.carry(actor, dirt.value(), 2);
        this.core.worldActions.decide = request -> (int) Math.floor(request.target().x()) != 11 ? null
            : ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.CONFLICT, "no_interaction_standpoint", "fixture");
        final var repairs = this.repairs(plans, ground);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        this.world.gameTime(50_000L);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(11, (int) Math.floor(this.core.worldActions.last().target().x()), "the lowest cell first");
        assertEquals(1, repairs.reservedGround(actor, dirt), "the refused cell's dirt stays assigned to its builder");

        this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(2, this.core.worldActions.submissions.size(), "the village's next cell at the next check, not the next game day");
        assertEquals(20, (int) Math.floor(this.core.worldActions.last().target().x()));
        assertEquals(actor, this.core.worldActions.last().actorId(), "with the dirt it fetched for the refused cell");
        this.core.worldActions.complete();
        this.blocks.put("20,63,0", dirt.value());
        this.core.inventory.carry(actor, dirt.value(), 1);

        this.world.gameTime(50_000L + VillagerRepairs.SKIP_TICKS - 1);
        this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(2, this.core.worldActions.submissions.size(), "the refused cell waits");
        this.world.gameTime(50_000L + VillagerRepairs.SKIP_TICKS);
        this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(3, this.core.worldActions.submissions.size(), "the first wait is 6,000 world ticks");
        assertEquals(11, (int) Math.floor(this.core.worldActions.last().target().x()));

        // Refused a second time in a row at 56,000: the wait is twice as long.
        this.world.gameTime(56_000L + VillagerRepairs.SKIP_TICKS);
        this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(3, this.core.worldActions.submissions.size(), "after two refusals in a row the cell waits longer");
        assertEquals(0, repairs.groundStatus(this.carpenter.villageKey())[1]);
        this.world.gameTime(56_000L + 2 * VillagerRepairs.SKIP_TICKS);
        this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(4, this.core.worldActions.submissions.size());
    }

    @Test
    void aFailedApproachGivesWayToTheVillagesNextCellInTheSamePass() {
        // Live 2026-11-29 on the test server: Stonefield's 796,64,597 failed its approach six times in two hours, each time ahead of
        // every other cell, and a resident had been killed on that errand.
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans,
            new VillagerGroundDamage.Removed(11, 60, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(20, 63, 0, "minecraft:dirt"));
        final var actor = this.carpenter.actorId();
        this.core.inventory.carry(actor, "minecraft:dirt", 2);
        final var repairs = this.repairs(plans, ground);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        this.world.gameTime(50_000L);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(11, (int) Math.floor(this.core.worldActions.last().target().x()));
        this.core.worldActions.fail("approach_timed_out");
        repairs.tick(++this.tick, capture, Set.of(), Map.of());
        assertEquals(2, this.core.worldActions.submissions.size(), "the village's next cell in the pass that learns of the failure");
        assertEquals(20, (int) Math.floor(this.core.worldActions.last().target().x()));
        assertEquals(actor, this.core.worldActions.last().actorId());
        assertArrayEquals(new int[] {2, 1}, repairs.groundStatus(this.carpenter.villageKey()), "the failed cell waits");
    }

    @Test
    void aRefusalThatIsNotAboutThePlaceMovesOnButDoesNotCountAgainstTheCell() {
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans,
            new VillagerGroundDamage.Removed(11, 60, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(20, 63, 0, "minecraft:dirt"));
        final var actor = this.carpenter.actorId();
        this.core.inventory.carry(actor, "minecraft:dirt", 2);
        this.core.worldActions.decide = request -> (int) Math.floor(request.target().x()) != 11 ? null
            : ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.UNAVAILABLE, "requests_saturated", "fixture");
        final var repairs = this.repairs(plans, ground);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(20, (int) Math.floor(this.core.worldActions.last().target().x()), "the village's next cell at the next check");
        this.core.worldActions.complete();
        this.blocks.put("20,63,0", "minecraft:dirt");
        this.core.inventory.carry(actor, "minecraft:dirt", 1);
        for (int again = 3; again <= 4; again++) {
            // Core's queue being full says nothing of the cell: each rest is the same 6,000 ticks, kept in memory only.
            repairs.damageFromMob(this.carpenter.villageKey());
            this.tick += VillagerRepairs.SKIP_TICKS;
            repairs.tick(this.tick, capture, Set.of(), Map.of());
            assertEquals(again, this.core.worldActions.submissions.size());
            assertEquals(11, (int) Math.floor(this.core.worldActions.last().target().x()));
        }
        assertEquals(1, repairs.groundStatus(this.carpenter.villageKey())[0]);
    }

    @Test
    void aCellClosedInOnAllSixSidesIsDroppedWithOneLineAndItsBuilderGoesOn() {
        // Live 2026-11-29 on the test server: Stonefield's 799,64,597, sealed on all six sides, was refused five times in two hours.
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans,
            new VillagerGroundDamage.Removed(11, 60, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(20, 63, 0, "minecraft:dirt"));
        for (String side : List.of("10,60,0", "12,60,0", "11,59,0", "11,61,0", "11,60,-1", "11,60,1")) {
            this.blocks.put(side, side.startsWith("11,59") ? "minecraft:stone" : "minecraft:dirt");
        }
        final var actor = this.carpenter.actorId();
        this.core.inventory.carry(actor, "minecraft:dirt", 2);
        this.core.worldActions.decide = request -> (int) Math.floor(request.target().x()) != 11 ? null
            : ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.CONFLICT, "no_interaction_standpoint", "fixture");
        final List<String> lines = new ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override public void publish(final java.util.logging.LogRecord record) { lines.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        Logger.getLogger("test").addHandler(handler);
        try {
            final var repairs = this.repairs(plans, ground);
            final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
            repairs.tick(this.tick, capture, Set.of(), Map.of());
            assertFalse(ground.kept(this.carpenter.villageKey(), 11, 60, 0), "nothing can be placed there, so it is no longer to mend");
            assertEquals(1, ground.count(this.carpenter.villageKey()));
            this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
            repairs.tick(this.tick, capture, Set.of(), Map.of());
            assertEquals(20, (int) Math.floor(this.core.worldActions.last().target().x()), "its builder goes on with its dirt");
            assertEquals(actor, this.core.worldActions.last().actorId());
            this.core.worldActions.complete();
            this.blocks.put("20,63,0", "minecraft:dirt");
            this.core.inventory.carry(actor, "minecraft:dirt", 1);
            this.world.gameTime(10L * VillagerRepairCadence.DAY);
            this.tick += VillagerRepairCadence.DAY;
            repairs.tick(this.tick, capture, Set.of(), Map.of());
            assertEquals(2, this.core.worldActions.submissions.size(), "the closed cell is never asked for again");
            assertEquals(1, lines.stream().filter(line -> line.startsWith("Ground at 11,60,0 in village ")
                && line.contains("closed in by full ground on all six sides")).count(), lines.toString());
            assertTrue(lines.stream().noneMatch(line -> line.contains("the cell waits")), "a dropped cell does not wait");
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void groundThatCarriesSomethingIsMendedBeforeLowerOpenGround() {
        // Live 2026-11-29 on the test server: Stonefield's sheep pen waited all day on cratered ground at y 82, last in a
        // lowest-first queue.
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans,
            new VillagerGroundDamage.Removed(11, 60, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(20, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(20, 62, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(30, 61, 0, "minecraft:dirt"));
        final var actor = this.carpenter.actorId();
        this.core.inventory.carry(actor, "minecraft:dirt", 4);
        final var repairs = this.repairs(plans, ground);
        repairs.groundSupports(village -> cell -> cell.x() == 20 && cell.y() == 63);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        final List<String> mended = new ArrayList<>();
        for (int left = 3; left >= 1; left--) {
            repairs.tick(this.tick, capture, Set.of(), Map.of());
            final var target = this.core.worldActions.last().target();
            final String at = (int) Math.floor(target.x()) + "," + (int) Math.floor(target.y()) + "," + (int) Math.floor(target.z());
            mended.add(at);
            this.core.worldActions.complete();
            this.blocks.put(at, "minecraft:dirt");
            this.core.inventory.carry(actor, "minecraft:dirt", left);
            this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
        }
        assertEquals(List.of("20,62,0", "20,63,0", "11,60,0"), mended,
            "the hole under the carrying cell, the carrying cell, and only then the lowest open ground");
    }

    @Test
    void aStoneNeedIsSizedToItsSiteAndStandsWhileASmelterHasItsOrder() {
        // Live 2026-11-29 on the test server: "Smelter Bella takes an order: 1 minecraft:stone", "waits: every furnace of its
        // village is taken", then "dropped: the receiver no longer wishes for it" five minutes later; 23 orders, 3 stone.
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans,
            new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:stone"),
            new VillagerGroundDamage.Removed(12, 63, 0, "minecraft:stone"),
            new VillagerGroundDamage.Removed(13, 63, 0, "minecraft:stone"),
            new VillagerGroundDamage.Removed(14, 63, 0, "minecraft:stone"),
            new VillagerGroundDamage.Removed(30, 63, 0, "minecraft:dirt"));
        final var repairs = this.repairs(plans, ground);
        this.groundStock(repairs, new int[] {0}, 0);
        final var actor = this.carpenter.actorId();
        final var village = this.carpenter.villageKey();
        this.core.inventory.storageSlots.put(actor,
            List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.empty())));
        // The smelting owner itself, reading the builder's need as the host's wishlists hand it over.
        final var smelting = new VillagerSmelting(
            this.core.inventory, this.core.worldActions, this.core.capabilities, this.core.workOutcomes(),
            new VillagerVillageFeatureCatalog((kind, at, x, y, z) -> new org.bukkit.Location(at, x + .5D, y, z + .5D)),
            new VillagerWorkstationBlocks(new VillagerWorkstationBlocks.Cells() {
                @Override public Optional<String> key(final World cellWorld, final int x, final int y, final int z) {
                    return Optional.of("minecraft:air");
                }

                @Override public boolean solid(final World cellWorld, final int x, final int y, final int z) {
                    return y < 64;
                }
            }, VillagerWorkstationBlocks.FURNACE),
            who -> ai.epic.core.api.ApiResult.success(repairs.wishes(who)), who -> { }, Instant::now, Logger.getLogger("test"));
        repairs.smelterOrders(smelting::ordered);
        final List<String> lines = new ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override public void publish(final java.util.logging.LogRecord record) { lines.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        Logger.getLogger("test").addHandler(handler);
        try {
            final var both = VillagerResidentViews.capture(this.tick, this.carpenter, this.baker);
            repairs.tick(this.tick, both, Set.of(), Map.of());
            assertEquals(4, repairs.wishes(actor).getFirst().missing(), "what its site of four stone cells needs, not one");
            assertTrue(repairs.wishes(this.baker.actorId()).isEmpty(), "one builder at a time asks while nobody has taken the order");
            smelting.tick(this.tick, both, Set.of(), Set.of());
            assertTrue(lines.stream().anyMatch(line -> line.contains("takes an order: 4 minecraft:stone")), lines.toString());

            long now = this.tick;
            for (int waits = 0; waits < 3; waits++) {
                now += VillagerRepairs.WAIT_TICKS;
                repairs.tick(now, both, Set.of(), Map.of());
                smelting.tick(now, both, Set.of(), Set.of());
            }
            assertFalse(repairs.wishes(actor).isEmpty(), "the need stands while the smelter has its order");
            assertEquals(4, repairs.wishes(actor).getFirst().missing());
            assertTrue(smelting.ordered(village, actor, repairs.wishes(actor).getFirst()), "and so the order stands");
            assertTrue(lines.stream().noneMatch(line -> line.contains("cannot finish mending the ground")
                || line.contains("no longer wishes for it")), lines.toString());

            // New damage brings a full pass: the stone being smelted is asked of no second builder, the dirt is.
            repairs.damageFromMob(village);
            now += VillagerRepairs.CHECK_PERIOD_TICKS;
            repairs.tick(now, both, Set.of(), Map.of());
            assertEquals(List.of(List.of(new ItemKey("minecraft:dirt"))),
                repairs.wishes(this.baker.actorId()).stream().map(wish -> wish.accepted()).toList(),
                "a need a smelter works on does not hold back the village's other cells");

            this.core.inventory.carry(actor, "minecraft:stone", 4);
            now += VillagerRepairs.CHECK_PERIOD_TICKS;
            repairs.tick(now, both, Set.of(), Map.of());
            assertEquals(1, this.core.worldActions.submissions.size(), "the stone came and is placed");
            assertEquals(Optional.of("minecraft:stone"), this.core.worldActions.last().placedState());
            assertEquals(actor, this.core.worldActions.last().actorId());
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void aStoneNeedNoSmelterTookStillRunsOutAndIsReported() {
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans, new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:stone"));
        final var repairs = this.repairs(plans, ground);
        this.groundStock(repairs, new int[] {0}, 0);
        repairs.smelterOrders((village, receiver, wish) -> false);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(1, repairs.wishes(this.carpenter.actorId()).getFirst().missing());
        repairs.tick(this.tick + VillagerRepairs.WAIT_TICKS, capture, Set.of(), Map.of());
        assertTrue(repairs.wishes(this.carpenter.actorId()).isEmpty(), "with no order taken the wait ends as before");
    }

    @Test
    void supplyRespectsASingleStackAndAFullInventory() {
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans);
        final var holes = new java.util.ArrayList<ai.epic.villagers.plan.VillagerGroundDamageStore.Cell>();
        for (int x = 0; x < 90; x++) {
            holes.add(new ai.epic.villagers.plan.VillagerGroundDamageStore.Cell(this.world.worldId(), x, 63, 0, "minecraft:dirt"));
        }
        creeperCells(ground, this.carpenter.villageKey(), holes);
        final var actor = this.carpenter.actorId();
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        final var empty = new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.empty());
        this.core.inventory.storageSlots.put(actor, List.of(empty));
        final var first = this.repairs(plans, ground);
        first.tick(this.tick, capture, Set.of(), Map.of());
        assertEquals(64, first.wishes(actor).getFirst().missing());
        first.stop();

        final var held = new ai.epic.core.api.inventory.ItemStackSnapshot(new ItemKey("minecraft:dirt"), 60, 64,
            java.util.OptionalInt.empty(), java.util.OptionalInt.empty(), false, Map.of(), true, Optional.empty(), Optional.empty(), Map.of());
        this.core.inventory.storageSlots.put(actor, List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.of(held))));
        final var inventory = this.core.inventory.snapshot(actor).value().orElseThrow();
        assertEquals(4, VillagerGroundRepairLoads.headroom(inventory, held.key()));
        assertEquals(0, VillagerGroundRepairLoads.headroom(inventory, new ItemKey("minecraft:stone")));
    }

    @Test
    void anInterruptedLoadResumesFromTheRemainingRealGoodsAndRechecksForeignWork() {
        final var plans = this.recorded(List.of());
        final var ground = this.crater(plans,
            new VillagerGroundDamage.Removed(10, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(11, 63, 0, "minecraft:dirt"),
            new VillagerGroundDamage.Removed(12, 63, 0, "minecraft:dirt"));
        final var actor = this.carpenter.actorId();
        this.core.inventory.carry(actor, "minecraft:dirt", 3);
        final var repairs = this.repairs(plans, ground);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter);
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        this.core.worldActions.complete();
        this.blocks.put("10,63,0", "minecraft:dirt");
        this.core.inventory.carry(actor, "minecraft:dirt", 2);
        repairs.tick(++this.tick, capture, Set.of(), Map.of());
        assertEquals(2, this.core.worldActions.submissions.size());
        assertTrue(repairs.preempt(actor, this.tick));
        assertFalse(repairs.activeActorIds().contains(actor));
        this.blocks.put("11,63,0", "minecraft:stone");
        repairs.stop();
        final var recovered = new VillagerGroundDamage(
            new ai.epic.villagers.plan.VillagerGroundDamageStore(this.database), plans::records, Logger.getLogger("test"));
        final var resumed = this.repairs(plans, recovered);
        resumed.tick(++this.tick, capture, Set.of(), Map.of());
        assertEquals(12, (int) Math.floor(this.core.worldActions.last().target().x()));
        assertEquals(3, this.core.worldActions.submissions.size());
        assertEquals(1, this.core.worldActions.cancelled.size());
        assertEquals(2, this.core.inventory.count(actor, "minecraft:dirt"), "resuming only submits the next placement");
        assertTrue(this.core.inventory.transfers.isEmpty());
    }

    @Test
    void groupsOneObservedShelfOnceAndRechecksChangedStockAtTheNextDecision() {
        final String village = this.carpenter.villageKey();
        final var caps = new ai.epic.villagers.economy.VillagerStorageCaps(Map.of("stone", 100, "sand", 100, "dirt", 64), 64);
        final var shelf = new HashMap<ItemKey, Integer>();
        final var cobble = new ItemKey("minecraft:cobblestone");
        final var granite = new ItemKey("minecraft:granite");
        final var sand = new ItemKey("minecraft:sand");
        final var dirt = new ItemKey("minecraft:dirt");
        final var rooted = new ItemKey("minecraft:rooted_dirt");
        final var tool = new ItemKey("minecraft:iron_pickaxe");
        shelf.putAll(Map.of(cobble, 55, granite, 55, sand, 80, dirt, 3, rooted, 66, tool, 1));
        final var catalog = new VillagerVillageFeatureCatalog((kind,w,x,y,z) -> new org.bukkit.Location(w,x+.5,y,z+.5));
        catalog.observe(village, this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 10, 64, 0)), 0);
        final boolean[] loaded = {true};
        final int[] contents = {0};
        final var chests = new VillagerChestReads(catalog, new VillagerStorehouse.ContentsReader() {
            public boolean loaded(World w, int x, int y, int z) { return loaded[0]; }
            public Map<ItemKey, Integer> contents(World w, int x, int y, int z) {
                contents[0]++;
                return shelf;
            }
        }, id -> this.world.world(), Logger.getAnonymousLogger());
        final int[] scans = {0};
        final java.util.function.Function<Map<ItemKey,Integer>,Map<ItemKey,Integer>> counted = observed ->
            new java.util.AbstractMap<>() {
                @Override public Set<Entry<ItemKey,Integer>> entrySet() { scans[0]++; return observed.entrySet(); }
                @Override public Integer get(Object item) { return observed.get(item); }
                @Override public boolean containsKey(Object item) { return observed.containsKey(item); }
            };
        final java.util.function.Supplier<VillagerPitFillStock> observe = () -> VillagerPitFillStock.observe(
            village, chests, caps::over, all -> caps.surplusIn(counted.apply(all)), () -> 64);
        final var original = observe.get();
        assertEquals(Optional.of(cobble.value()), original.chest(), "the original block-order tie favors cobblestone");
        assertEquals(10, original.spare(cobble), "only stock over the complete stone group cap");
        assertEquals(1, scans[0], "group the observed shelf once for the choice and its quantity");
        assertEquals(1, contents[0]);

        shelf.remove(granite);
        final var next = observe.get();
        assertEquals(Optional.of(sand.value()), next.chest(), "80 sand is the largest stock above the 64 reserve");
        assertEquals(0, next.spare(cobble));
        assertEquals(16, next.spare(sand));
        assertEquals(3, next.spare(dirt), "rooted dirt counts toward the cap but only three ordinary dirt are available");
        assertEquals(0, next.spare(tool));
        assertEquals(2, scans[0]);
        assertEquals(2, contents[0]);

        shelf.put(sand, 64);
        loaded[0] = false;
        final var last = observe.get();
        assertTrue(last.chest().isEmpty());
        assertEquals(0, last.spare(dirt));
        assertEquals(2, scans[0], "an unreadable chest cannot be indexed");
        loaded[0] = true;
        assertEquals(Optional.of(dirt.value()), last.chest(), "a new complete read can supply only dirt");
        assertEquals(3, last.spare(dirt));
        assertEquals(3, scans[0]);
        assertEquals(3, contents[0]);
    }

    @Test
    void checksGroupCapsOnlyForPitFillCandidatesAndRetainsAllGroupStock() {
        final String village = this.carpenter.villageKey();
        final var bread = new ItemKey("minecraft:bread");
        final var tool = new ItemKey("minecraft:iron_pickaxe");
        final var rooted = new ItemKey("minecraft:rooted_dirt");
        final var dirt = new ItemKey("minecraft:dirt");
        final var stone = new ItemKey("minecraft:cobblestone");
        final var sand = new ItemKey("minecraft:sand");
        final var chestStock = Map.of(dirt, 2, rooted, 48, stone, 68, sand, 64);
        final var storage = new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> new org.bukkit.Location(w, x + .5, y, z + .5));
        storage.observe(village, this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 10, 64, 0)), 0);
        final var chests = new VillagerChestReads(storage, new VillagerStorehouse.ContentsReader() {
            public boolean loaded(World w, int x, int y, int z) { return true; }
            public Map<ItemKey,Integer> contents(World w, int x, int y, int z) { return chestStock; }
        }, id -> this.world.world(), Logger.getAnonymousLogger());
        final var caps = new ai.epic.villagers.economy.VillagerStorageCaps(Map.of("dirt", 64, "stone", 128), 128);
        final var checked = new HashMap<ItemKey,Integer>();
        final var stock = VillagerPitFillStock.observe(village, chests, (all, item) -> {
            checked.merge(item, 1, Integer::sum);
            return caps.over(all, item);
        }, all -> {
            final var surplus = caps.surplusIn(all);
            return item -> {
                checked.merge(item, 1, Integer::sum);
                return surplus.applyAsInt(item);
            };
        }, () -> 64);
        // Rooted dirt is in the dirt cap group but cannot itself be used to fill the pit.
        assertEquals(Optional.of(dirt.value()), stock.carried(Map.of(bread, 20, tool, 1, rooted, 24, dirt, 4, stone, 3, sand, 2)));
        assertEquals(Map.of(dirt, 1, stone, 1, sand, 1), checked);
        assertEquals(0, stock.spare(dirt), "chest alone is under the dirt group cap");
        assertEquals(4, stock.spare(stone), "chest alone has four stone above the protected stack");
        assertEquals(0, stock.spare(sand), "a full reserved stack stays in the chest");
        assertEquals(0, stock.spare(tool));
        assertEquals(Map.of(dirt, 2, stone, 2, sand, 2), checked);
        assertEquals(Optional.empty(), stock.carried(Map.of(bread, 64, tool, 1)));
        assertEquals(Map.of(dirt, 2, stone, 2, sand, 2), checked);
    }

    private VillagerRepairs activeRepairs;

    /** Keeps an actual batch of original mob-removed blocks. Sparse fixture homes bound the supplied area. */
    private int creeperCells(VillagerGroundDamage damage, String key, List<VillagerGroundDamageStore.Cell> cells) {
        if (cells.isEmpty()) return 0;
        var first = cells.getFirst();
        var homes = cells.stream().map(c -> new ai.epic.villagers.subject.VillageBedOwnerKey(c.worldId(),
            c.x(), c.y(), c.z(), "carpenter", "male")).toList();
        var area = new VillagerResidentCapture.Village(key, world.world(),
            new org.bukkit.Location(world.world(), first.x(), first.y(), first.z()), homes);
        var removed = cells.stream().map(c -> new VillagerGroundDamage.Removed(c.x(), c.y(), c.z(), c.blockData())).toList();
        int accepted = damage.exploded(List.of(area), world.worldId(), removed);
        if (accepted != 0 && activeRepairs != null) activeRepairs.damageFromMob(key);
        return accepted;
    }

    private VillagerGroundDamage crater(final VillagerVillagePlans plans, final VillagerGroundDamage.Removed... removed) {
        final VillagerGroundDamage ground = new VillagerGroundDamage(
            new ai.epic.villagers.plan.VillagerGroundDamageStore(this.database), plans::records, Logger.getLogger("test"));
        ground.exploded(VillagerResidentViews.capture(this.tick, this.carpenter).villages().values(), this.world.worldId(), List.of(removed));
        return ground;
    }

    /** Known executing requests cancel successfully unless the test supplies a different Core result. */
    private static void cancellableRepairs(final VillagerCoreApiFixture fixture) {
        fixture.worldActions.cancelDecision = id -> fixture.worldActions.submissions.stream()
            .filter(request -> request.requestId().equals(id)).findFirst()
            .map(request -> ai.epic.core.api.ApiResult.success(new ai.epic.core.api.world.WorldActionStatus(
                id, request.actorId(), ai.epic.core.api.world.WorldActionState.FAILED, 0, "cancelled", Instant.now())))
            .orElse(null);
    }

    private VillagerRepairs repairs(final VillagerVillagePlans plans, final VillagerGroundDamage ground) {
        return this.repairs(plans, ground, this.cells);
    }

    private VillagerRepairs repairs(final VillagerVillagePlans plans, final VillagerGroundDamage ground,
                                   final VillagerVillagePlans.Cells terrain) {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        cancellableRepairs(this.core);
        return activeRepairs = new VillagerRepairs(
            this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(), plans, terrain,
            actorId -> { }, Instant::now, Logger.getLogger("test"), ground
        );
    }

    private VillagerVillagePlans recorded(final List<int[]> boxes) {
        recordedStates.clear();
        recordedStates.putAll(blocks);
        final VillagerVillagePlans plans = new VillagerVillagePlans(
            new VillagerVillagePlanStore(this.database), (structureWorld, x, z) -> boxes, this.cells,
            (bedWorld, x, y, z) -> false, Logger.getLogger("test")
        );
        plans.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter));
        return plans;
    }

    private final Map<String, String> recordedStates = new HashMap<>();

    /** The fixture explicitly supplies the pre-destruction states of the cells removed by its modeled creeper. */
    private void checkAfterCreeper(final VillagerVillagePlans plans) {
        var removed = new ArrayList<VillagerVillagePlans.Missing>();
        for (var e : recordedStates.entrySet()) {
            if (blocks.containsKey(e.getKey())) continue;
            var xyz = e.getKey().split(",");
            removed.add(new VillagerVillagePlans.Missing(Integer.parseInt(xyz[0]), Integer.parseInt(xyz[1]),
                Integer.parseInt(xyz[2]), e.getValue()));
        }
        plans.damage(carpenter.villageKey(), removed);
        this.tick += VillagerVillagePlans.CHECK_PERIOD_TICKS;
        plans.tick(this.tick, VillagerResidentViews.capture(this.tick, this.carpenter));
    }

    private VillagerRepairs repairs(final VillagerVillagePlans plans) {
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        cancellableRepairs(this.core);
        return activeRepairs = new VillagerRepairs(
            this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(), plans, this.cells,
            actorId -> { }, Instant::now, Logger.getLogger("test")
        );
    }
}
