package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.control.HorseTamingSnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Tests standing guard-material needs against each village crafter's current unreserved stock.
 * The bread case also verifies classification of the actual open wheat bill for hunger-break handovers.
 * Multi-home looks preserve the original wake barrier and authoritative within-home order;
 * each stable home is served once per forty ticks on a separate host appointment.
 * A standing gear decision reads quantities only from the crafter of the village whose guard wants materials.
 * Two waiting makers survey their original orders independently, then see goods delivered during dispatch.
 * A carpenter takes a miner's need for a pickaxe, wishes
 * for the logs it lacks, then crafts planks, sticks and a crafting table in its own grid, places the
 * table beside the workstation once Core's placement is available, crafts the wooden pickaxe at it,
 * and drops the order once it carries the pickaxe; a busy crafter keeps its order and notices what
 * it carries but starts no step; no order is taken for a receiver that already carries the tool,
 * though its wishlist still lists it; a miner's need for torches is made in the crafter's own
 * grid from coal and a stick; a builder's need for stairs is made from the logs the crafter
 * carries; a wooden hoe is swapped for a stone one only once the village has stone; only a baker
 * bakes, from wheat, for a hungry resident, or a farmer where the village has no baker. A busy baker checks
 * each neighbour's wishes once and offers spare food in capture order. No order is taken for what
 * another crafter already carries; an order outlives a pass
 * whose capture misses its crafter, but not
 * {@link VillagerCrafting#UNSEEN_TICKS} of them; residents of other roles never craft; nothing
 * is ordered in an alarmed village; and a carpenter, never a stand-in, takes a guard's want for a
 * shield, and once that order made no progress for {@link VillagerCrafting#ORDER_STALE_TICKS} it is
 * shelved and the guard's bow is tried next; and a miner's pickaxe comes before anything, then a
 * smelter's furnace before every other need, a crafter dropping an order that waits on materials for
 * either only when it would take that order itself, while a furnace whose order made no progress is
 * set aside a while for the next need; and a
 * crafter whose steps keep failing rests twice as long after each failure in a row; and a preempted
 * crafter's table placement and craft are cancelled at once, while a craft Core does not stop keeps
 * the crafter driven with no further step until Core ends it, an order with no step under way stands
 * through the hold and is finished by the same crafter, and a crafter without an order is
 * not preempted.
 * A crafter makes the planks its neighbours shut their doors with, of a wood the village holds a
 * log of, in one order for all of them, and none in a village without a log.
 * A farmer's penned, village-owned horse produces a saddle wish; a carpenter spends its own spare leather
 * and iron via the table craft, with a simulated Core receipt.
 * A village's crafter makes one spare bucket once its chests hold the iron and no bucket, and puts it in a chest.
 * The miner's pickaxe is food work where the village's plots wait on dirt, said once. With nobody's need waiting, a baker
 * bakes the village's spare wheat for its chests while they have room.
 * A rod order that lacks string asks for wool once its village's chests hold it and crafts the string by the recipe the
 * host named; a need for string is ordered only with wool there, said once; and wool a bed order under way asks for
 * funds no string order.
 */
final class VillagerCraftingTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView carpenter = VillagerResidentViews.view(
        this.world, 10, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView miner = VillagerResidentViews.view(
        this.world, 12, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
    );
    private final Map<String, String> blocks = new HashMap<>();
    private final List<ActorId> released = new ArrayList<>();
    private final Map<ActorId, Integer> wishReads = new HashMap<>();
    private final java.util.concurrent.atomic.AtomicReference<VillagerCrafting> crafters = new java.util.concurrent.atomic.AtomicReference<>();
    /** Wishes other owners add, such as a smelter's furnace. */
    private final Map<ActorId, List<VillagerWish>> extra = new HashMap<>();
    private final VillagerWishlists lists = new VillagerWishlists(
        this.core.inventory, actorId -> true, actorId -> java.util.stream.Stream.concat(
            this.crafters.get().wishes(actorId).stream(), this.extra.getOrDefault(actorId, List.of()).stream()).toList()
    );
    private final VillagerCrafting crafting = new VillagerCrafting(
        this.core.inventory,VillagerCraftFixture.dispatch(this.core), this.core.worldActions, this.core.capabilities, this.core.workOutcomes(), this.catalog,
        new VillagerWorkstationBlocks(new VillagerWorkstationBlocks.Cells() {
            @Override
            public Optional<String> key(final World cellWorld, final int x, final int y, final int z) {
                return Optional.of(VillagerCraftingTest.this.blocks.getOrDefault(x + "," + y + "," + z,
                    y < 64 ? "minecraft:dirt" : "minecraft:air"));
            }

            @Override
            public boolean solid(final World cellWorld, final int x, final int y, final int z) {
                return y < 64;
            }
        }),
        actor -> {
            this.wishReads.merge(actor, 1, Integer::sum);
            return this.lists.wishes(actor);
        }, this.released::add, Instant::now, Logger.getLogger("test")
    );
    private long tick = 1L;

    {
        this.crafters.set(this.crafting);
    }

    @Test
    void unassignedPenShortageMaturesWhileTheCrafterKeepsAnEarlierOrder() {
        var gate = new ItemKey("minecraft:oak_fence_gate");
        var pen = List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(gate), 1, 0, "the pen needs a gate"));
        var capture = VillagerResidentViews.capture(1, carpenter, miner);
        extra.put(miner.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(VillagerCrafting.FURNACE), 1, 0, "the miner needs a furnace")));
        core.inventory.carry(miner.actorId(), "minecraft:wooden_pickaxe", 1);
        core.inventory.carry(carpenter.actorId(), "minecraft:stick", 4);
        catalog.observe(carpenter.villageKey(), world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, world.worldId(), 20, 64, 0)), 0);
        blocks.put("20,64,0", "minecraft:crafting_table");

        lists.tick(tick, capture);
        step(capture);
        var held = crafting.currentOrderId(carpenter.actorId()).orElseThrow();
        assertTrue(crafting.orderEvidence(tick).stream().anyMatch(line -> line.contains("target=minecraft:furnace")));
        extra.put(miner.actorId(), List.of(extra.get(miner.actorId()).getFirst(), pen.getFirst()));
        crafting.penMaterialWishes(actor -> actor.equals(miner.actorId()) ? pen : List.of());
        long until = tick + VillagerLogWaits.WAIT_TICKS + 2 * VillagerCrafting.CHECK_PERIOD_TICKS;
        while (tick < until) stepHeld(capture);

        assertEquals(Optional.of(held), crafting.currentOrderId(carpenter.actorId()));
        var shortage = crafting.waitingLogDemand(carpenter.villageKey(), tick).orElseThrow();
        assertEquals(gate.value(), shortage.target());
        assertEquals(Set.of("minecraft:oak_log"), shortage.speciesRanks().keySet());

        crafting.penMaterialWishes(actor -> List.of());
        for (int pass = 0; pass < 4; pass++) stepHeld(capture);
        assertTrue(crafting.waitingLogDemand(carpenter.villageKey(), tick).isEmpty());
    }

    @Test
    void withdrawingTheLastLadderWishClearsItsForestryBillBeforeItCanMature() {
        var ladder = new ItemKey("minecraft:ladder");
        var capture = VillagerResidentViews.capture(1, carpenter);
        catalog.observe(carpenter.villageKey(), world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, world.worldId(), 20, 64, 0)), 0);
        blocks.put("20,64,0", "minecraft:crafting_table");
        core.inventory.carry(carpenter.actorId(), "minecraft:stick", 1);
        extra.put(carpenter.actorId(), List.of(new VillagerWish(
            VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(ladder), 3, 0, "a ladder column needs three")));
        lists.tick(1, capture);
        step(capture);
        assertTrue(crafting.orderEvidence(tick).stream().anyMatch(line -> line.contains("wood_wait=minecraft:ladder")));

        extra.remove(carpenter.actorId());
        for (int pass = 0; pass < 4; pass++) {
            lists.tick(tick, capture);
            step(capture);
        }

        assertTrue(crafting.orderEvidence(tick).stream().noneMatch(line -> line.contains("target=minecraft:ladder")));
        assertTrue(crafting.waitingLogDemand(carpenter.villageKey(), tick + VillagerLogWaits.WAIT_TICKS).isEmpty(),
            "the closed order cannot mature as a forestry request");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void villageChestCopperIsRequestedBeforeCraftingTheMinersPickaxe(final boolean replacingWood) {
        if (replacingWood) {
            this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        }
        final var copper = new ItemKey("minecraft:copper_ingot");
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)), 0);
        this.blocks.put("20,64,0", "minecraft:crafting_table");
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:stick", 2);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 3);
        this.crafting.villageCounts((resident, item) -> copper.equals(item) ? 3 : 0);
        final var capture = VillagerResidentViews.capture(1, this.carpenter, this.miner);
        this.lists.tick(1, capture);
        this.step(capture);
        assertTrue(this.crafting.orderEvidence(this.tick).stream().anyMatch(line -> line.contains("target=minecraft:copper_pickaxe")));
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.accepted().equals(List.of(copper)) && wish.missing() == 3));
        assertTrue(this.core.inventory.crafts.isEmpty(), "stock is not transferred merely by choosing the recipe");

        this.core.inventory.carry(this.carpenter.actorId(), copper.value(), 3);
        this.step(capture);
        assertEquals("minecraft:copper_pickaxe", this.core.inventory.crafts.getLast().recipe().value());
    }

    @Test
    void makesTheResidentsHomeChestThroughTheExistingNativeRecipePath() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)), 0);
        this.blocks.put("20,64,0", "minecraft:crafting_table");
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 8);
        this.extra.put(this.carpenter.actorId(), List.of(new VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            VillagerWishPurpose.BUILDING, List.of(VillagerPersonalStorageClaims.CHEST), 1, 0, "a resident needs its own chest in its home")));
        var capture = VillagerResidentViews.capture(1, this.carpenter);
        this.lists.tick(1, capture);
        this.step(capture);
        assertEquals("minecraft:chest", this.core.inventory.crafts.getLast().recipe().value());
        assertTrue(this.core.inventory.crafts.getLast().craftingTable().isPresent());
        this.core.inventory.completeCraft(Map.of("minecraft:oak_planks", -8, "minecraft:chest", 1));
        this.extra.clear();
        this.step(capture);
        assertEquals(1, this.core.inventory.count(this.carpenter.actorId(), "minecraft:chest"));
        assertEquals(0, this.core.inventory.count(this.carpenter.actorId(), "minecraft:oak_planks"));
        assertEquals(1, this.core.inventory.crafts.size());
    }

    @Test
    void privateVillageCrafterMakesAPennedHorseSaddleFromItsOwnSpareLeatherAndIron() {
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final UUID horse = UUID.randomUUID();
        final UUID owner = UUID.fromString(farmer.snapshot().providerKey().value());
        this.core.control.horses.put(horse, new HorseTamingSnapshot(horse,
            VillagerCoreApiFixture.position(8.5, 64, .5), VillagerHorseSaddling.HORSE,
            true, true, Optional.of(owner), 0, 100, List.of(), 1));
        final var pen = new VillagerAnimalPenStore.Plan(UUID.randomUUID(), farmer.villageKey(), this.world.worldId(),
            VillagerHorseSaddling.HORSE, new VillagerAnimalPenLayout.Site(5, 64, -3), "minecraft:oak_fence",
            "minecraft:oak_fence_gate", true, Optional.empty());
        final var saddling = new VillagerHorseSaddling(this.core.control, this.core.inventory, view -> List.of(horse),
            id -> Optional.of(false), actor -> {}, Logger.getLogger("test"));
        saddling.pens(view -> List.of(pen));
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter, farmer);
        for (final var resident : capture.residents()) {
            this.core.inventory.carry(resident.actorId(), "minecraft:bread", 16);
        }
        this.core.inventory.carry(farmer.actorId(), "minecraft:iron_hoe", 1);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:leather", 3);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:iron_ingot", 1);
        this.catalog.observe(farmer.villageKey(), this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)), 0);
        this.blocks.put("20,64,0", "minecraft:crafting_table");

        saddling.tick(this.tick, capture, true, Set.of(), Set.of(), true);
        final var wishes = saddling.wishes(farmer.actorId());
        assertEquals(1, wishes.size());
        assertEquals(VillagerWishKind.WANT, wishes.getFirst().kind());
        assertEquals(List.of(VillagerHorseSaddling.SADDLE), wishes.getFirst().accepted());
        this.extra.put(farmer.actorId(), wishes);
        this.lists.tick(this.tick, capture);
        this.step(capture);
        assertEquals(1, this.core.inventory.crafts.size());
        final var request = this.core.inventory.crafts.getFirst();
        assertEquals(this.carpenter.actorId(), request.actorId());
        assertEquals("minecraft:saddle", request.recipe().value());
        assertEquals(1, request.crafts());
        assertTrue(request.craftingTable().isPresent());
        assertEquals(0, this.core.inventory.count(this.carpenter.actorId(), "minecraft:saddle"));

        this.core.inventory.completeCraft(Map.of("minecraft:leather", -3, "minecraft:iron_ingot", -1,
            "minecraft:saddle", 1));
        this.step(capture);
        this.step(capture);
        assertEquals(0, this.core.inventory.count(this.carpenter.actorId(), "minecraft:leather"));
        assertEquals(0, this.core.inventory.count(this.carpenter.actorId(), "minecraft:iron_ingot"));
        assertEquals(1, this.core.inventory.count(this.carpenter.actorId(), "minecraft:saddle"));
        assertEquals(1, this.core.inventory.crafts.size(), "the persisting farmer wish must not duplicate the saddle");
        assertTrue(this.core.control.interactions.isEmpty(), "making a saddle is distinct from using it on a horse");
    }

    @Test
    void craftsAPitShovelWantAtTheActualTableThenStopsOrderingIt() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.blocks.put("20,64,0", "minecraft:crafting_table");
        for (VillagerResidentView resident : List.of(this.carpenter, this.miner)) {
            this.core.inventory.carry(resident.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED);
        }
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:torch", 1);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 1);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:stick", 2);
        this.extra.put(this.miner.actorId(), List.of(new VillagerWish(ai.epic.villagers.api.VillagerWishKind.WANT,
            VillagerWishPurpose.TOOL, VillagerDirtPit.SHOVELS, 1, 0, "a pit digger wants a shovel")));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(this.tick, capture);
        this.step(capture);
        assertEquals("minecraft:wooden_shovel", this.core.inventory.crafts.getLast().recipe().value());
        assertTrue(this.core.inventory.crafts.getLast().craftingTable().isPresent());
        this.core.inventory.completeCraft(Map.of("minecraft:oak_planks", -1, "minecraft:stick", -2, "minecraft:wooden_shovel", 1));
        this.step(capture);
        this.step(capture);
        assertEquals(1, this.core.inventory.crafts.size(), "the completed shovel covers the want until handed over");
        assertFalse(this.crafting.activeActorIds().contains(this.carpenter.actorId()));
    }

    @Test
    void makesAWoodenPickaxeFromLogsAndPlacesATableByTheWorkstation() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);

        this.step(capture);
        assertTrue(this.lists.wishes(this.carpenter.actorId()).value().orElseThrow().stream()
            .anyMatch(wish -> wish.purpose() == VillagerWishPurpose.BUILDING && wish.missing() == 3));
        assertTrue(this.core.inventory.crafts.isEmpty());

        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_log", 3);
        this.step(capture);
        assertEquals("minecraft:oak_planks", this.core.inventory.crafts.getLast().recipe().value());
        assertTrue(this.crafting.activeActorIds().contains(this.carpenter.actorId()));
        assertTrue(this.released.contains(this.carpenter.actorId()));
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).isEmpty());
        this.core.inventory.completeCraft(Map.of("minecraft:oak_log", -3, "minecraft:oak_planks", 12));

        this.step(capture);
        assertEquals("minecraft:stick", this.core.inventory.crafts.getLast().recipe().value());
        this.core.inventory.completeCraft(Map.of("minecraft:oak_planks", -2, "minecraft:stick", 4));

        this.step(capture);
        assertEquals("minecraft:crafting_table", this.core.inventory.crafts.getLast().recipe().value());
        this.core.inventory.completeCraft(Map.of("minecraft:oak_planks", -4, "minecraft:crafting_table", 1));

        this.step(capture);
        assertTrue(this.core.worldActions.submissions.isEmpty(), "Core's placement is off");

        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.tick += VillagerCrafting.AFTER_FAILURE_TICKS;
        this.step(capture);
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:crafting_table", this.core.inventory.held.get(this.carpenter.actorId()).value());
        assertEquals(21.5D, this.core.worldActions.last().target().x());
        this.core.worldActions.complete();
        this.blocks.put("21,64,0", "minecraft:crafting_table");
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:crafting_table", 0);

        this.step(capture);
        assertEquals("minecraft:wooden_pickaxe", this.core.inventory.crafts.getLast().recipe().value());
        assertTrue(this.core.inventory.crafts.getLast().craftingTable().isPresent());
        this.core.inventory.completeCraft(Map.of("minecraft:wooden_pickaxe", 1));

        this.step(capture);
        assertFalse(this.crafting.activeActorIds().contains(this.carpenter.actorId()));
        final int crafts = this.core.inventory.crafts.size();
        this.step(capture);
        assertTrue(this.crafting.currentOrderId(this.carpenter.actorId()).isEmpty(),
            "the original pickaxe covers its receiver during the handover wait");
        assertEquals(crafts, this.core.inventory.crafts.size(), "the carpenter carries the pickaxe, so it is not made twice");

        // Nobody takes it from the carpenter's hands: after its wait the pickaxe goes into the village's chest.
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        assertTrue(this.core.inventory.transfers.isEmpty());
        this.tick += VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS;
        this.step(capture);
        assertEquals(new ItemKey("minecraft:wooden_pickaxe"), this.core.inventory.transfers.getLast().item());
        assertEquals(ai.epic.core.api.inventory.ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
        // In the chest it is the storehouse's to hand out: the carpenter, carrying none now, makes no second one.
        this.core.inventory.completeTransfer();
        this.crafting.villageCounts((crafter, item) -> item.value().equals("minecraft:wooden_pickaxe") ? 1 : 0);
        this.step(capture);
        this.tick += VillagerCrafting.AFTER_FAILURE_TICKS;
        this.step(capture);
        this.step(capture);
        assertEquals(1L, this.core.inventory.crafts.stream().filter(craft -> craft.recipe().value().equals("minecraft:wooden_pickaxe")).count(),
            "one lies in the chest: " + this.core.inventory.crafts.stream().map(craft -> craft.recipe().value()).toList());
    }

    @Test
    void aSwordMadeForAGuardThatReachesTheChestIsKeptThereForThatGuardWhileItWishesForIt() {
        // "Night guards first": "Gear made for a guard is handed to that guard". Live 2026-11-29 on
        // the test server: boots and a helmet made for a night guard reached a chest and the first day guard there put them on.
        final VillagerResidentView guard = VillagerResidentViews.view(
            this.world, 14, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, false
        );
        final ItemKey sword = new ItemKey("minecraft:wooden_sword");
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        this.blocks.put("20,64,0", "minecraft:crafting_table");
        for (VillagerResidentView resident : List.of(this.carpenter, guard)) {
            this.core.inventory.carry(resident.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED);
        }
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 2);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:stick", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, guard);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertEquals("minecraft:wooden_sword", this.core.inventory.crafts.getLast().recipe().value());
        this.core.inventory.completeCraft(Map.of("minecraft:oak_planks", -2, "minecraft:stick", -1, "minecraft:wooden_sword", 1));
        this.step(capture);
        assertTrue(this.crafting.madeFor(this.carpenter.actorId(), guard.actorId(), sword));
        assertTrue(this.crafting.madeForAnother(this.carpenter.actorId(), this.miner.actorId(), sword), "it is no other resident's");
        assertFalse(this.crafting.madeForAnother(this.carpenter.actorId(), guard.actorId(), sword));
        assertEquals(Set.of(sword), this.crafting.madeGear(this.carpenter.actorId()), "nor the crafter's goods to sell");
        assertTrue(this.crafting.madeGear(guard.actorId()).isEmpty());
        assertTrue(this.crafting.madeGearShelf().empty(), "in the crafter's pockets it is for the hand-over");

        // Nobody takes it from the carpenter's hands: after its wait it goes to the chest, and stays the guard's there.
        this.tick += VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS;
        this.step(capture);
        assertEquals(sword, this.core.inventory.transfers.getLast().item());
        this.core.inventory.completeTransfer();
        final List<String> logged = this.logging(() -> this.step(capture));
        assertTrue(logged.stream().anyMatch(line -> line.equals("The minecraft:wooden_sword made in village village-a is in its chest at "
            + "12,64,0, kept for the resident it was made for.")), logged.toString());
        final VillagerMadeGearShelf shelf = this.crafting.madeGearShelf();
        assertEquals(1, shelf.keptForOthers(this.miner.actorId(), "12,64,0", sword), "another resident at the chest leaves it");
        assertEquals(0, shelf.keptForOthers(guard.actorId(), "12,64,0", sword), "the guard it was made for takes it");
        assertEquals(1, shelf.keptForOthers("village-a", this.miner.actorId(), sword));

        // Once the guard carries a sword it wishes for none, and the record is dropped at the crafters' next look.
        this.core.inventory.carry(guard.actorId(), "minecraft:wooden_sword", 1);
        this.lists.tick(this.tick + VillagerWishlists.REFRESH_TICKS, capture);
        this.tick += VillagerWishlists.REFRESH_TICKS;
        this.step(capture);
        assertTrue(shelf.empty(), "kept only while its wish stands");
    }

    @Test
    void aToolACrafterCarriesToNoPurposeGoesIntoTheChestOnceAfterItsWait() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter);
        this.lists.tick(1L, capture);
        // A hoe from before a restart: nobody remembers its making, and a carpenter has no use for one.
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:wooden_hoe", 1);
        assertEquals(java.util.Optional.of(new ItemKey("minecraft:wooden_hoe")),
            VillagerCraftingRules.idleGear(this.carpenter, capture, Map.of(new ItemKey("minecraft:wooden_hoe"), 1)));
        this.step(capture);
        assertTrue(this.core.inventory.transfers.isEmpty(), "a hand-over has its two minutes first");
        this.tick += VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS;
        this.step(capture);
        assertEquals(new ItemKey("minecraft:wooden_hoe"), this.core.inventory.transfers.getLast().item());
        assertEquals(ai.epic.core.api.inventory.ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
        // The deposit ends with the hoe still on it: it is not carried there a second time.
        this.core.inventory.completeTransfer();
        final int transfers = this.core.inventory.transfers.size();
        this.tick += VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS + VillagerCrafting.AFTER_FAILURE_TICKS;
        this.step(capture);
        this.step(capture);
        assertEquals(transfers, this.core.inventory.transfers.size());
    }

    @Test
    void idleGearDepositSkipsAChestWithAnImmediateMissingStandpoint() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 20, 64, 0)
        ), 0L);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter);
        this.lists.tick(1L, capture);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:wooden_hoe", 1);
        this.step(capture);
        this.core.inventory.transferRefusal = ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, "no_interaction_standpoint", "fixture");
        this.tick += VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS;
        this.step(capture);
        assertTrue(this.core.inventory.transfers.isEmpty());

        this.core.inventory.transferRefusal = null;
        this.tick += VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS + VillagerCrafting.AFTER_FAILURE_TICKS;
        this.step(capture);
        assertEquals(1, this.core.inventory.transfers.size());
        assertEquals(20.5D, this.core.inventory.transfers.getFirst().container().x());
    }

    @Test
    void aCrafterWhoseStepsKeepFailingRestsTwiceAsLongEachTime() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_log", 3);
        this.step(capture);
        assertEquals(1, this.core.inventory.crafts.size());

        this.core.inventory.failCraft("approach_failed_frontier_unresolved");
        this.step(capture);
        this.tick += VillagerCrafting.AFTER_FAILURE_TICKS;
        this.step(capture);
        assertEquals(2, this.core.inventory.crafts.size(), "the first failure rests the base wait");

        this.core.inventory.failCraft("approach_failed_frontier_unresolved");
        this.step(capture);
        this.tick += VillagerCrafting.AFTER_FAILURE_TICKS;
        this.step(capture);
        assertEquals(2, this.core.inventory.crafts.size(), "the second failure in a row rests twice as long");
        this.tick += VillagerCrafting.AFTER_FAILURE_TICKS;
        this.step(capture);
        assertEquals(3, this.core.inventory.crafts.size());

        this.core.inventory.completeCraft(Map.of("minecraft:oak_log", -3, "minecraft:oak_planks", 12));
        this.step(capture);
        assertEquals(4, this.core.inventory.crafts.size(), "a completed step starts the next at once");
    }

    @Test
    void onlyCraftersCraftAndNotInAnAlarm() {
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(farmer.actorId(), "minecraft:oak_log", 3);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_log", 3);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner, farmer);
        this.lists.tick(1L, capture);

        this.crafting.tick(1L, capture, Set.of("village-a"), Set.of());
        assertTrue(this.core.inventory.crafts.isEmpty());

        this.crafting.tick(1L + VillagerCrafting.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(2L, this.miner, farmer), Set.of(), Set.of());
        assertTrue(this.core.inventory.crafts.isEmpty());
    }

    @Test
    void aBusyCrafterKeepsItsOrderButStartsNoStep() {
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertFalse(this.crafting.wishes(this.carpenter.actorId()).isEmpty());

        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_log", 3);
        this.crafting.tick(this.tick, capture, Set.of(), Set.of(this.carpenter.actorId()));
        assertTrue(this.core.inventory.crafts.isEmpty(), "sheltering, so no craft starts");
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "but it sees it has the logs");
    }

    @Test
    void noOrderForAReceiverThatAlreadyCarriesTheTool() {
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "the wishlist still lags, Core's inventory does not");
    }

    @Test
    void makesTorchesForAMinerThatNeedsThem() {
        final VillagerWish torches = new VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED, VillagerWishPurpose.LIGHT,
            List.of(new ItemKey("minecraft:torch")), 4, 0, "a miner needs torches to light the mine");
        final VillagerWishlists withTorches = new VillagerWishlists(this.core.inventory, actorId -> true,
            actorId -> actorId.equals(this.miner.actorId()) ? List.of(torches) : List.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:coal", 1);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:stick", 1);
        final VillagerCrafting torchMaker = new VillagerCrafting(
            this.core.inventory,VillagerCraftFixture.dispatch(this.core), this.core.worldActions, this.core.capabilities, this.core.workOutcomes(), this.catalog,
            new VillagerWorkstationBlocks(new VillagerWorkstationBlocks.Cells() {
                @Override
                public Optional<String> key(final World cellWorld, final int x, final int y, final int z) {
                    return Optional.of("minecraft:air");
                }

                @Override
                public boolean solid(final World cellWorld, final int x, final int y, final int z) {
                    return false;
                }
            }),
            withTorches::wishes, this.released::add, Instant::now, Logger.getLogger("test")
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        withTorches.tick(1L, capture);

        torchMaker.tick(1L, capture, Set.of(), Set.of());
        assertEquals("minecraft:torch", this.core.inventory.crafts.getLast().recipe().value());
        assertTrue(this.core.inventory.crafts.getLast().craftingTable().isEmpty(), "a torch fits the crafter's own grid");
    }

    @Test
    void makesStairsForABuilderThatNeedsThem() {
        final VillagerWish stairs = new VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(new ItemKey("minecraft:spruce_stairs")), 2, 0, "a builder needs minecraft:spruce_stairs to repair the village");
        final VillagerWishlists withStairs = new VillagerWishlists(this.core.inventory, actorId -> true,
            actorId -> actorId.equals(this.miner.actorId()) ? List.of(stairs) : List.of());
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:spruce_log", 3);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        final VillagerCrafting stairMaker = new VillagerCrafting(
            this.core.inventory,VillagerCraftFixture.dispatch(this.core), this.core.worldActions, this.core.capabilities, this.core.workOutcomes(), this.catalog,
            new VillagerWorkstationBlocks(new VillagerWorkstationBlocks.Cells() {
                @Override
                public Optional<String> key(final World cellWorld, final int x, final int y, final int z) {
                    return Optional.of("minecraft:air");
                }

                @Override
                public boolean solid(final World cellWorld, final int x, final int y, final int z) {
                    return false;
                }
            }),
            withStairs::wishes, this.released::add, Instant::now, Logger.getLogger("test")
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        withStairs.tick(1L, capture);

        stairMaker.tick(1L, capture, Set.of(), Set.of());
        assertEquals("minecraft:spruce_planks", this.core.inventory.crafts.getLast().recipe().value(),
            "three logs: six planks for the stairs and four for a table");
        assertTrue(stairMaker.wishes(this.carpenter.actorId()).isEmpty());
    }

    @Test
    void aFarmerBakesWhereTheVillageHasNoBaker() {
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(farmer.actorId(), "minecraft:stone_hoe", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner, farmer);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(farmer.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:wheat"))), "the farmer bakes for the hungry");
    }

    @Test
    void aBreadOrderWaitingOnWheatTheVillageLacksKeepsTheFarmerFromNoField() {
        // Live 2026-11-15: Sandwall's only farmer held a bread order for wheat it has none of, and its plot waited on her.
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(farmer.actorId(), "minecraft:stone_hoe", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner, farmer);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(farmer.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:wheat"))), "it holds the order, waiting on wheat");
        assertTrue(this.crafting.bakersOwed().isEmpty(), "and is free for the field that grows it");
    }

    @Test
    void aFarmerBakerKeptByFieldWorkIsOwedToTheTableWhileAFoodNeedWaitsWithWheatAtHand() {
        // Minds, as director, 2026-11-15: at the 775 village its only farmer, its only baker, was taken by field work and
        // the plot between every two looks, and no bread order was taken in thirty minutes beside 120 wheat.
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(farmer.actorId(), "minecraft:stone_hoe", 1);
        // A log for the table the village lacks, so only the wheat decides.
        this.core.inventory.carry(farmer.actorId(), "minecraft:oak_log", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner, farmer);
        this.lists.tick(1L, capture);

        // No wheat anywhere: field work keeps it, since the field is where the wheat comes from.
        this.crafting.tick(this.tick, capture, Set.of(), Set.of(farmer.actorId()));
        this.tick += VillagerCrafting.CHECK_PERIOD_TICKS;
        assertTrue(this.crafting.bakersOwed().isEmpty(), "no wheat at hand, nobody owed");

        this.core.inventory.carry(farmer.actorId(), "minecraft:wheat", 3);
        final List<String> logged = this.logging(() -> {
            this.crafting.tick(this.tick, capture, Set.of(), Set.of(farmer.actorId()));
            this.tick += VillagerCrafting.CHECK_PERIOD_TICKS;
        });
        assertEquals(Set.of(farmer.actorId()), this.crafting.bakersOwed(), "kept by field work, owed to the table");
        assertTrue(this.crafting.wishes(farmer.actorId()).isEmpty(), "no order taken while another owner drives it");
        assertTrue(logged.stream().anyMatch(line -> line.startsWith("Baker Resident14 serves ") && line.contains("when it is free of another owner")),
            logged.toString());

        this.step(capture);
        assertEquals(Set.of(farmer.actorId()), this.crafting.bakersOwed(), "free, it takes the order and stays owed until it ends");
        assertTrue(this.logging(() -> this.step(capture)).stream().noneMatch(line -> line.startsWith("Baker ")),
            "the line is said once");
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(ai.epic.villagers.storage.VillagerTestDatabase.class)
    void aHeldBakerUsesFreshUnreservedFoodCountsToDecideWhetherToGiveSpareBread(
        final ai.epic.villagers.storage.VillagerDatabase database
    ) throws java.io.IOException {
        final var baker = VillagerResidentViews.view(world, 14, "baker", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var capture = VillagerResidentViews.capture(1, baker, miner);
        final var bread = new ItemKey("minecraft:bread");
        final int meal = ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED;
        final var need = new VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED, VillagerWishPurpose.FOOD,
            List.of(bread), meal, 0, "the miner needs food");
        final var ledger = new VillagerObligations(new VillagerObligationStore(database), () -> 0L, Logger.getLogger("test"));
        ledger.receiving(new ai.epic.core.api.trade.ExchangeRequestId(java.util.UUID.randomUUID()),
            ai.epic.villagers.api.VillagerRequestId.random(), baker.resident().identityId(), java.util.UUID.randomUUID(),
            List.of(new VillagerObligations.Line(bread, meal, VillagerObligationStore.Purpose.MATERIAL)));
        final var inventory = new VillagerObligationReads(ledger).inventory(core.inventory,
            actor -> capture.byActor(actor).map(view -> view.resident().identityId()));
        final var owner = new VillagerCrafting(inventory, VillagerCraftFixture.dispatch(core), core.worldActions,
            core.capabilities, core.workOutcomes(), catalog, new VillagerWorkstationBlocks(VillagerWorkstationBlocks.paper()),
            actor -> ai.epic.core.api.ApiResult.success(actor.equals(miner.actorId()) ? List.of(need) : List.of()),
            released::add, Instant::now, Logger.getLogger("test"));
        core.inventory.carry(baker.actorId(), bread.value(), 2 * meal);
        final var held = Set.of(baker.actorId());
        owner.tick(1, capture, Set.of(), held);
        assertTrue(owner.bakersOwed().isEmpty(), "the pending handover reserves the extra meal");
        core.inventory.carry(baker.actorId(), bread.value(), 3 * meal);
        core.inventory.unreadable.add(baker.actorId());
        owner.tick(1 + VillagerCrafting.CHECK_PERIOD_TICKS, capture, Set.of(), held);
        assertTrue(owner.bakersOwed().isEmpty(), "unreadable stock keeps the original empty fallback");
        core.inventory.unreadable.clear();
        owner.tick(1 + 2 * VillagerCrafting.CHECK_PERIOD_TICKS, capture, Set.of(), held);
        assertEquals(held, owner.bakersOwed(), "the remaining real extra meal is now available");
        assertTrue(core.inventory.crafts.isEmpty());
        assertEquals(0, core.inventory.snapshotReads.getOrDefault(baker.actorId(), 0), "this decision uses only material totals");
        assertTrue(core.inventory.aggregateReads.getOrDefault(baker.actorId(), 0) >= 3);
    }

    @Test
    void freeBakerSharesTheUnselectedOrderWishesForItsHoldAndDueExplanation() {
        final var baker = VillagerResidentViews.view(world, 14, "baker", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var first = VillagerResidentViews.view(world, 18, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.SLEEPING, false);
        final var second = VillagerResidentViews.view(world, 16, "guard", VillagerScheduleKind.NIGHT_GUARD,
            VillagerDailyPhase.SLEEPING, false);
        final var capture = VillagerResidentViews.capture(tick, first, baker, second);
        final int meal = ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED;
        core.inventory.carry(baker.actorId(), "minecraft:bread", 2 * meal);
        core.inventory.carry(baker.actorId(), "minecraft:cake", 1);
        lists.tick(tick, capture);
        final var initial = logging(() -> crafting.tick(tick, capture, Set.of(), Set.of()));
        assertEquals(Set.of(baker.actorId()), crafting.bakersOwed());
        assertTrue(initial.contains("Baker Resident14 takes no bread order: Resident18: the baker's own spare food covers it; "
            + "Resident16: the baker's own spare food covers it."), initial.toString());
        final var initialReads = Map.copyOf(wishReads);

        tick += VillagerWishlists.REFRESH_TICKS;
        core.inventory.counts.put(baker.actorId(), Map.of(new ItemKey("minecraft:bread"), meal,
            new ItemKey("minecraft:wheat"), 3, new ItemKey("minecraft:crafting_table"), 1));
        core.inventory.carry(first.actorId(), "minecraft:bread", meal);
        lists.tick(tick, capture);
        wishReads.clear();
        final var next = logging(() -> crafting.tick(tick, capture, Set.of(), Set.of()));
        assertTrue(next.contains("Crafter Resident14 takes an order: minecraft:bread for Resident16 (a resident needs food)."), next.toString());
        assertTrue(next.stream().noneMatch(line -> line.contains("takes no bread order")));
        assertEquals(Map.of(first.actorId(), 1, baker.actorId(), 1, second.actorId(), 1), initialReads,
            "a failed pick, a spare-food hold and a due explanation share one current read per receiver");
    }

    @Test
    void aBusyBakerSharesWishReadsButUsesCaptureOrderForSpareFoodAndRefreshesNextDecision() {
        final var baker = VillagerResidentViews.view(this.world, 14, "baker",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var guardA = VillagerResidentViews.view(this.world, 16, "guard",
            VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.SLEEPING, false);
        final var guardB = VillagerResidentViews.view(this.world, 18, "guard",
            VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.SLEEPING, false);
        final var guards = List.of(guardA, guardB).stream()
            .sorted(java.util.Comparator.comparing(view -> view.actorId().toString())).toList();
        final var first = guards.getLast();
        final var capture = VillagerResidentViews.capture(1L, first, baker, guards.getFirst());
        final int meal = ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED;
        this.core.inventory.carry(baker.actorId(), "minecraft:bread", 2 * meal);
        this.lists.tick(this.tick, capture);
        final List<String> log = this.logging(() -> this.crafting.tick(this.tick, capture, Set.of(), Set.of(baker.actorId())));
        assertTrue(log.stream().anyMatch(line -> line.startsWith("Baker Resident14 serves " + first.resident().identityName() + ",")
            && line.contains("the baker carries food to spare for it")), log.toString());
        final var oneLook = Map.of(baker.actorId(), 1, guardA.actorId(), 1, guardB.actorId(), 1);
        assertEquals(oneLook, this.wishReads);

        this.tick += VillagerWishlists.REFRESH_TICKS;
        for (var guard : guards) {
            this.core.inventory.carry(guard.actorId(), "minecraft:bread", meal);
        }
        this.lists.tick(this.tick, capture);
        this.wishReads.clear();
        this.crafting.tick(this.tick, capture, Set.of(), Set.of(baker.actorId()));
        assertTrue(this.crafting.bakersOwed().isEmpty(), "both neighbours have eaten");
        assertEquals(oneLook, this.wishReads);
        assertTrue(this.core.inventory.crafts.isEmpty());
    }

    @Test
    void aBakerKeptByFieldWorkIsLetGoWhenItsOwnSpareFoodCoversANeighboursNeed() {
        // Live 2026-11-15, 04:57-05:27: 775's Estelle "takes no bread order: the baker's own spare food covers it" for half an
        // hour while field work drove her, and the hand-overs give only from a free giver.
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(farmer.actorId(), "minecraft:stone_hoe", 1);
        this.core.inventory.carry(farmer.actorId(), "minecraft:wheat", 3);
        this.core.inventory.carry(farmer.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED * 2);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner, farmer);
        this.lists.tick(1L, capture);
        final List<String> logged = this.logging(() -> {
            this.crafting.tick(this.tick, capture, Set.of(), Set.of(farmer.actorId()));
            this.tick += VillagerCrafting.CHECK_PERIOD_TICKS;
        });
        assertEquals(Set.of(farmer.actorId()), this.crafting.bakersOwed(), "kept by field work, let go to hand over its spare food");
        assertTrue(logged.stream().anyMatch(line -> line.startsWith("Baker Resident14 serves ") && line.contains("when it is free of another owner")
            && line.contains("(the baker carries food to spare for it)")), logged.toString());

        // Live 2026-11-15, 09:14-09:44: let go 34 times, Estelle was taken again by field work in the same pass, before a
        // hand-over looked. Free now, it stays owed for the hand-over, for a while.
        final long freed = this.tick;
        while (this.tick < freed + VillagerBakersOwed.HOLD_TICKS) {
            this.crafting.tick(this.tick, capture, Set.of(), Set.of());
            assertEquals(Set.of(farmer.actorId()), this.crafting.bakersOwed(), "free, held for the hand-over at " + (this.tick - freed));
            this.tick += VillagerCrafting.CHECK_PERIOD_TICKS;
        }
        final List<String> ranOut = this.logging(() -> this.crafting.tick(this.tick, capture, Set.of(), Set.of()));
        assertTrue(this.crafting.bakersOwed().isEmpty(), "no hand-over started: it goes back to its work");
        assertTrue(ranOut.stream().anyMatch(line -> line.startsWith("Baker Resident14 stood free 30 s with food to spare for")),
            ranOut.toString());
        this.tick += VillagerCrafting.CHECK_PERIOD_TICKS;
        this.crafting.tick(this.tick, capture, Set.of(), Set.of());
        assertTrue(this.crafting.bakersOwed().isEmpty(), "and is not held again for a while");
    }

    @Test
    void swapsAWoodenHoeForAStoneOneOnlyOnceTheVillageHasStone() {
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(farmer.actorId(), "minecraft:wooden_hoe", 1);
        this.core.inventory.carry(farmer.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, farmer);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "no stone in the village, no swap");

        final java.util.concurrent.atomic.AtomicReference<VillagerCrafting> swapper = new java.util.concurrent.atomic.AtomicReference<>();
        final VillagerWishlists swapLists = new VillagerWishlists(this.core.inventory, actorId -> true, actorId -> swapper.get().wishes(actorId));
        swapper.set(new VillagerCrafting(
            this.core.inventory,VillagerCraftFixture.dispatch(this.core), this.core.worldActions, this.core.capabilities, this.core.workOutcomes(), this.catalog,
            new VillagerWorkstationBlocks(new VillagerWorkstationBlocks.Cells() {
                @Override
                public Optional<String> key(final World cellWorld, final int x, final int y, final int z) {
                    return Optional.of("minecraft:air");
                }

                @Override
                public boolean solid(final World cellWorld, final int x, final int y, final int z) {
                    return false;
                }
            }),
            swapLists::wishes, this.released::add, Instant::now, Logger.getLogger("test"), crafter -> true
        ));
        swapLists.tick(1L, capture);
        swapper.get().tick(1L, capture, Set.of(), Set.of());
        assertTrue(swapper.get().wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:cobblestone")) && wish.missing() == 2),
            "a stone hoe's head is two cobblestone");
    }

    @Test
    void onlyABakerBakesBreadForTheHungry() {
        final VillagerResidentView baker = VillagerResidentViews.view(
            this.world, 14, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner, baker);
        this.lists.tick(1L, capture);

        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "a carpenter bakes nothing");
        final var breadMaterial = this.crafting.wishes(baker.actorId()).stream()
            .filter(wish -> wish.accepted().contains(new ItemKey("minecraft:wheat")) && wish.missing() == 3)
            .findFirst().orElseThrow();
        assertTrue(this.crafting.foodWorkMaterial(baker.actorId(), breadMaterial),
            "the outstanding bread bill qualifies for a hunger-break handover");
        assertFalse(this.crafting.foodWorkMaterial(this.carpenter.actorId(), breadMaterial),
            "the same material does not qualify for someone without the order");
    }

    @Test
    void aFreeCrafterMakesWhatARepairWaitsOnForTheChests() {
        // Live 2026-12-01 on the test server: Wallbrook's open house waited on an oak door no crafter was ever asked for.
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        for (VillagerResidentView view : List.of(this.carpenter, this.miner)) {
            this.core.inventory.carry(view.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED);
        }
        final int[] held = {1};
        this.crafting.repairStock(village -> Set.of(new ItemKey("minecraft:oak_door")), (view, item) -> held[0]);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertFalse(this.crafting.orderHolders().contains(this.carpenter.actorId()), "the chests hold a door: none is made");

        held[0] = 0;
        final List<String> logged = this.logging(() -> this.step(capture));
        assertTrue(logged.stream().anyMatch(line -> line.contains("takes an order: minecraft:oak_door for its village's chests, which a repair waits on")),
            logged.toString());
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.reason().contains("minecraft:oak_door")), "it gathers the planks for it");
    }

    @Test
    void inAVillageWithNoCrafterAnyFreeResidentMakesWhatARepairWaitsOn() {
        // "Anyone crafts for repairs": live Wallbrook had bakers, farmers, guards and a miner, and no door.
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 30, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(farmer.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED);
        this.core.inventory.carry(farmer.actorId(), "minecraft:wooden_hoe", 1);
        this.crafting.repairStock(village -> Set.of(new ItemKey("minecraft:glass_pane"), new ItemKey("minecraft:oak_door")),
            (view, item) -> 0);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, farmer);
        this.lists.tick(1L, capture);
        final List<String> logged = this.logging(() -> this.step(capture));
        assertTrue(logged.stream().anyMatch(line -> line.contains("takes an order: minecraft:oak_door for its village's chests")),
            logged.toString());
        assertTrue(this.crafting.orderHolders().contains(farmer.actorId()));
        // A guard, off duty, takes one too, and keeps it while busy a moment (live: Wallbrook's door was dropped as its
        // maker stopped to talk).
        final VillagerResidentView guard = VillagerResidentViews.view(
            this.world, 32, "guard", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(guard.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED);
        final VillagerResidentCapture guards = VillagerResidentViews.capture(this.tick, guard);
        this.step(guards);
        assertTrue(this.crafting.orderHolders().contains(guard.actorId()), "a guard of a crafterless village takes one");
        this.crafting.tick(this.tick, guards, Set.of(), Set.of(guard.actorId()));
        this.tick += VillagerCrafting.CHECK_PERIOD_TICKS;
        assertTrue(this.crafting.orderHolders().contains(guard.actorId()), "busy a moment, it keeps its repair order");

        // With a carpenter in the village, another farmer takes no such order: the carpenter's own path makes it.
        final VillagerResidentView second = VillagerResidentViews.view(
            this.world, 31, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(second.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED);
        this.core.inventory.carry(second.actorId(), "minecraft:wooden_hoe", 1);
        final VillagerResidentCapture withCarpenter = VillagerResidentViews.capture(2L, second, this.carpenter);
        this.lists.tick(2L, withCarpenter);
        this.step(withCarpenter);
        assertFalse(this.crafting.orderHolders().contains(second.actorId()), "a village with a carpenter keeps crafting to it");
    }

    @Test
    void withNobodysNeedWaitingABakerBakesSpareWheatForTheChests() {
        // Minds, as director, 2026-11-15: Greenhollow held 206 wheat while its baker baked only for a resident's need.
        final VillagerResidentView baker = VillagerResidentViews.view(
            this.world, 14, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        for (VillagerResidentView view : List.of(this.carpenter, this.miner, baker)) {
            this.core.inventory.carry(view.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED);
        }
        final boolean[] room = {false};
        this.crafting.surplusBread((view, item) -> item.value().equals("minecraft:wheat") ? 30 : 0, view -> room[0]);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner, baker);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(baker.actorId()).isEmpty(), "no room for bread in the chests, no baking");

        room[0] = true;
        final List<String> logged = this.logging(() -> this.step(capture));
        assertTrue(logged.stream().anyMatch(line -> line.contains("Crafter Resident14 takes an order: 4 minecraft:bread for its village's chests")),
            logged.toString());
        assertTrue(this.crafting.wishes(baker.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:wheat"))), "it fetches the wheat");
        // It answers no resident's wish, and the baker carries bread of its own: the order is kept all the same.
        final List<String> later = this.logging(() -> {
            this.step(capture);
            this.step(capture);
        });
        assertTrue(later.stream().noneMatch(line -> line.contains("dropped")), later.toString());
        assertTrue(this.crafting.wishes(baker.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:wheat"))), "still fetching the wheat");
    }

    @Test
    void aFarmerWithAVillageBakerUnpacksHayForLivestockOnlyWhenFeedIsOwed() {
        final var farmer = VillagerResidentViews.view(this.world, 14, "farmer", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var baker = VillagerResidentViews.view(this.world, 16, "baker", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var capture = VillagerResidentViews.capture(1L, farmer, baker);
        final var feedOwed = new java.util.concurrent.atomic.AtomicBoolean();
        this.crafting.hayFeed(view -> view.actorId().equals(farmer.actorId()) && feedOwed.get());
        for (var resident : capture.residents()) {
            this.core.inventory.carry(resident.actorId(), "minecraft:bread", 4);
        }
        this.core.inventory.carry(farmer.actorId(), "minecraft:hay_block", 1);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.core.inventory.crafts.isEmpty());

        feedOwed.set(true);
        this.step(capture);
        final var craft = this.core.inventory.crafts.getLast();
        assertEquals(farmer.actorId(), craft.actorId());
        assertEquals("minecraft:wheat", craft.recipe().value());
        this.core.inventory.completeCraft(Map.of("minecraft:hay_block", -1, "minecraft:wheat", 9));
        this.step(capture);
        assertEquals(1, this.core.inventory.crafts.size());
        assertEquals(9, this.core.inventory.count(farmer.actorId(), "minecraft:wheat"));
        assertTrue(this.core.inventory.transfers.isEmpty());
    }

    @Test
    void packsOneBaleOnlyFromWheatAboveTheLooseReserve() {
        final var baker=VillagerResidentViews.view(this.world,14,"baker",VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE,false);
        final var capture=VillagerResidentViews.capture(1L,baker);
        this.core.inventory.carry(baker.actorId(),"minecraft:bread",ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED);
        this.core.inventory.carry(baker.actorId(),"minecraft:wheat",17);
        this.crafting.haySite(view -> Optional.of(VillagerCoreApiFixture.position(22.5,64,0.5)));
        this.catalog.observe(baker.villageKey(),this.world.world(),List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION,this.world.worldId(),20,64,0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE,this.world.worldId(),21,64,0)),0);
        this.blocks.put("20,64,0","minecraft:crafting_table");
        this.lists.tick(1L,capture);
        this.step(capture);
        assertTrue(this.core.inventory.crafts.isEmpty());

        this.core.inventory.carry(baker.actorId(),"minecraft:wheat",18);
        this.step(capture);
        assertEquals("minecraft:hay_block",this.core.inventory.crafts.getLast().recipe().value());
        this.core.inventory.completeCraft(Map.of("minecraft:wheat",-9,"minecraft:hay_block",1));
        this.step(capture);
        assertEquals("minecraft:hay_block",this.core.worldActions.last().carriedItem().orElseThrow().value());
        assertTrue(this.core.inventory.transfers.isEmpty());
        assertEquals(9,this.core.inventory.count(baker.actorId(),"minecraft:wheat"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void finishedHayCraftWaitsForTheBakerToBeFree(final boolean villageAlarm) {
        final var baker = VillagerResidentViews.view(this.world, 14, "baker", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var capture = VillagerResidentViews.capture(1L, baker);
        this.crafting.haySite(view -> Optional.of(VillagerCoreApiFixture.position(22.5, 64, 0.5)));
        this.catalog.observe(baker.villageKey(), this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)), 0L);
        this.blocks.put("20,64,0", "minecraft:crafting_table");
        this.core.inventory.carry(baker.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED);
        this.core.inventory.carry(baker.actorId(), "minecraft:wheat", 18);
        this.lists.tick(1L, capture);
        this.step(capture);
        this.core.inventory.completeCraft(Map.of("minecraft:wheat", -9, "minecraft:hay_block", 1));

        this.crafting.tick(this.tick, capture, villageAlarm ? Set.of(baker.villageKey()) : Set.of(),
            villageAlarm ? Set.of() : Set.of(baker.actorId()));
        this.tick += VillagerCrafting.CHECK_PERIOD_TICKS;
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(1, this.core.inventory.count(baker.actorId(), "minecraft:hay_block"));

        this.step(capture);
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(baker.actorId(), this.core.worldActions.last().actorId());
        assertEquals(1, hayCrafts());
    }

    @Test
    void newFeedDemandKeepsAPackedBaleAvailableInsteadOfStackingIt() {
        final var baker = VillagerResidentViews.view(this.world, 14, "baker", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var capture = VillagerResidentViews.capture(1L, baker);
        final var feedOwed = new java.util.concurrent.atomic.AtomicBoolean();
        this.crafting.hayFeed(view -> feedOwed.get());
        this.crafting.haySite(view -> Optional.of(VillagerCoreApiFixture.position(22.5, 64, 0.5)));
        this.catalog.observe(baker.villageKey(), this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)), 0);
        this.blocks.put("20,64,0", "minecraft:crafting_table");
        this.core.inventory.carry(baker.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED);
        this.core.inventory.carry(baker.actorId(), "minecraft:wheat", 18);
        this.lists.tick(1L, capture);

        this.step(capture);
        assertEquals(1, hayCrafts());
        feedOwed.set(true);
        this.core.inventory.completeCraft(Map.of("minecraft:wheat", -9, "minecraft:hay_block", 1));
        this.step(capture);
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(1, this.core.inventory.count(baker.actorId(), "minecraft:hay_block"));
        assertEquals(9, this.core.inventory.count(baker.actorId(), "minecraft:wheat"));

        feedOwed.set(false);
        this.step(capture);
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(1, hayCrafts());
    }

    @Test
    void stacksACarriedBaleWithoutACraftingTable() {
        final var baker = VillagerResidentViews.view(this.world, 14, "baker", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var capture = VillagerResidentViews.capture(1L, baker);
        final var target = VillagerCoreApiFixture.position(22.5, 64, 0.5);
        this.crafting.haySite(view -> Optional.of(target));
        this.core.inventory.carry(baker.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED);
        this.core.inventory.carry(baker.actorId(), "minecraft:hay_block", 1);
        this.lists.tick(1L, capture);

        this.step(capture);

        final var placement = this.core.worldActions.last();
        assertEquals(baker.actorId(), placement.actorId());
        assertEquals(target, placement.target());
        assertEquals("minecraft:hay_block", placement.carriedItem().orElseThrow().value());
        assertTrue(this.core.inventory.crafts.isEmpty());
        assertTrue(this.core.inventory.transfers.isEmpty());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"ordinary", "preempted", "timed_out"})
    void twoBakersShareOneRemainingPhysicalHaySlot(final String interruption) {
        final var first = VillagerResidentViews.view(this.world, 14, "baker", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var second = VillagerResidentViews.view(this.world, 15, "baker", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var capture = VillagerResidentViews.capture(this.tick, first, second);
        final var available = new java.util.concurrent.atomic.AtomicBoolean(true);
        this.crafting.haySite(view -> available.get()
            ? Optional.of(VillagerCoreApiFixture.position(22.5, 64, 0.5)) : Optional.empty());
        this.catalog.observe(first.villageKey(), this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)), 0);
        this.blocks.put("20,64,0", "minecraft:crafting_table");
        for (var baker : capture.residents()) {
            this.core.inventory.carry(baker.actorId(), "minecraft:bread", ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED);
            this.core.inventory.carry(baker.actorId(), "minecraft:wheat", 18);
        }
        this.lists.tick(this.tick, capture);

        this.step(capture);
        assertEquals(1, hayCrafts(), "only one baker packs for the last slot");
        this.core.inventory.completeCraft(Map.of("minecraft:wheat", -9, "minecraft:hay_block", 1));
        this.step(capture);
        assertEquals(1, this.core.worldActions.submissions.size());
        final var placement = this.core.worldActions.last();
        this.core.worldActions.cancelDecision = id -> ai.epic.core.api.ApiResult.success(
            new ai.epic.core.api.world.WorldActionStatus(id, placement.actorId(),
                ai.epic.core.api.world.WorldActionState.COMMITTING, 1.0, "committing", Instant.now()));
        if (interruption.equals("preempted")) {
            assertTrue(this.crafting.preempt(placement.actorId(), this.tick));
        } else if (interruption.equals("timed_out")) {
            this.tick += VillagerCrafting.STEP_TIMEOUT_TICKS;
        }
        this.step(capture);
        assertEquals(1, hayCrafts(), "the outstanding placement still owns the slot");

        available.set(false);
        this.core.worldActions.complete();
        this.step(capture);
        assertEquals(1, hayCrafts(), "a fresh read now sees the reserve at cap");
        assertEquals(1, this.core.worldActions.submissions.size());
        assertTrue(this.core.inventory.transfers.isEmpty(), "the bale goes to a stack");
    }

    @Test
    void directWheatOrderRequestsHayAndUsesTheNativeUnpackingRecipe() {
        final var baker = VillagerResidentViews.view(this.world, 16, "baker", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter, baker);
        final var wheat = new ItemKey("minecraft:wheat");
        final var hay = new ItemKey("minecraft:hay_block");
        for (var resident : capture.residents()) {
            this.core.inventory.carry(resident.actorId(), "minecraft:bread", 16);
        }
        this.extra.put(baker.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED,
            VillagerWishPurpose.BUILDING, List.of(wheat), 2, 0, "wheat for bread")));
        this.lists.tick(this.tick, capture);
        final List<String> waiting = this.logging(() -> {
            this.step(capture);
            this.step(capture);
        });
        assertTrue(this.crafting.currentOrderId(this.carpenter.actorId()).isEmpty(),
            "with no hay bale in the village no wheat order is taken: it could only ask for hay made of wheat");
        assertEquals(1L, waiting.stream().filter(line -> line.startsWith("Crafter " + this.carpenter.resident().identityName()
            + " takes no order for minecraft:wheat for " + baker.resident().identityName() + ": the hay bales")).count(),
            "said once, not at every look: " + waiting);

        this.crafting.villageCounts((crafter, item) -> item.equals(hay) ? 1 : 0);
        this.step(capture);
        assertTrue(this.crafting.wantsHay(this.carpenter.actorId()));
        final var materials = this.crafting.wishes(this.carpenter.actorId());
        assertEquals(List.of(hay), materials.getFirst().accepted());
        assertTrue(this.core.inventory.crafts.isEmpty());

        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:hay_block", 1);
        this.step(capture);
        assertEquals("minecraft:wheat", this.core.inventory.crafts.getFirst().recipe().value());
    }

    @Test
    void aRodOrderMakesItsStringFromTheVillagesWoolByTheRecipeTheHostNamed() {
        // Live 2026-11-29 on the test server: "Crafter Seth needs [2 string] for minecraft:fishing_rod", 68 such lines in a day and no
        // rod made. "Sheep's wool can be crafted into string".
        final ItemKey rod = new ItemKey("minecraft:fishing_rod");
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter, this.miner);
        for (var resident : capture.residents()) {
            this.core.inventory.carry(resident.actorId(), "minecraft:bread", 16);
        }
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:stick", 3);
        this.catalog.observe(this.carpenter.villageKey(), this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)), 0);
        this.blocks.put("20,64,0", "minecraft:crafting_table");
        this.extra.put(this.miner.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL,
            List.of(rod), 1, 0, "a fisherman needs a rod to fish")));
        final Map<String, Integer> chests = new HashMap<>();
        this.crafting.villageCounts((crafter, item) -> chests.getOrDefault(item.value(), 0));
        this.lists.tick(this.tick, capture);
        final String who = "Crafter " + this.carpenter.resident().identityName();

        final List<String> without = this.logging(() -> this.step(capture));
        assertTrue(without.contains(who + " needs [2 string] for minecraft:fishing_rod."), "no wool: string as before: " + without);
        assertEquals(List.of(ai.epic.villagers.role.VillagerCraftingRecipes.STRING), this.crafting.wishes(this.carpenter.actorId()).getFirst().accepted());

        chests.put("minecraft:brown_wool", 1);
        final List<String> with = this.logging(() -> this.step(capture));
        assertTrue(with.contains(who + " needs [1 wool] for minecraft:fishing_rod."), "wool in the chests: " + with);
        assertEquals(1, this.crafting.wishes(this.carpenter.actorId()).size());
        assertEquals(ai.epic.villagers.role.VillagerCraftingRecipes.WOOL, this.crafting.wishes(this.carpenter.actorId()).getFirst().accepted(),
            "the storehouse serves any colour");
        assertTrue(this.core.inventory.crafts.isEmpty());

        // The wool is fetched: the string is crafted in its own grid by the server's recipe, then the rod at the table.
        chests.clear();
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:brown_wool", 1);
        final var named = ai.epic.villagers.role.VillagerCraftingRecipes.stringRecipe();
        try {
            ai.epic.villagers.role.VillagerCraftingRecipes.stringRecipe(new ai.epic.core.api.inventory.RecipeKey("wool_to_string:string"));
            this.step(capture);
        } finally {
            ai.epic.villagers.role.VillagerCraftingRecipes.stringRecipe(named);
        }
        assertEquals(1, this.core.inventory.crafts.size());
        assertEquals("wool_to_string:string", this.core.inventory.crafts.getLast().recipe().value());
        assertEquals(1, this.core.inventory.crafts.getLast().crafts());
        assertTrue(this.core.inventory.crafts.getLast().craftingTable().isEmpty());
        this.core.inventory.completeCraft(Map.of("minecraft:brown_wool", -1, "minecraft:string", 4));
        this.step(capture);
        assertEquals("minecraft:fishing_rod", this.core.inventory.crafts.getLast().recipe().value());
        assertTrue(this.core.inventory.crafts.getLast().craftingTable().isPresent());
    }

    @Test
    void aStringNeedIsOrderedOnlyWithWoolThereAndABedOrderUnderWayKeepsItsWool() {
        final ItemKey string = ai.epic.villagers.role.VillagerCraftingRecipes.STRING;
        final ItemKey bed = new ItemKey("minecraft:white_bed");
        final var mason = VillagerResidentViews.view(this.world, 16, "stone_mason", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var capture = VillagerResidentViews.capture(this.tick, this.carpenter, this.miner, mason);
        for (var resident : capture.residents()) {
            this.core.inventory.carry(resident.actorId(), "minecraft:bread", 16);
            // Its door blocks, so that the log in the chests below is wanted for no door planks.
            this.core.inventory.carry(resident.actorId(), "minecraft:dirt", ai.epic.villagers.role.VillagerNeedsPolicy.BARRICADE_BLOCKS_WANTED);
        }
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.catalog.observe(this.carpenter.villageKey(), this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)), 0);
        this.blocks.put("20,64,0", "minecraft:crafting_table");
        final VillagerWish tripwire = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(string), 2, 0,
            "a mender needs string for a tripwire");
        this.extra.put(this.miner.actorId(), List.of(tripwire));
        final Map<String, Integer> chests = new HashMap<>();
        this.crafting.villageCounts((crafter, item) -> chests.getOrDefault(item.value(), 0));
        this.lists.tick(this.tick, capture);

        final List<String> waiting = this.logging(() -> {
            this.step(capture);
            this.step(capture);
        });
        assertTrue(this.crafting.orderHolders().isEmpty(), "no wool in the village: nobody takes the string order");
        final String line = "Crafter " + this.carpenter.resident().identityName() + " takes no order for minecraft:string for "
            + this.miner.resident().identityName() + ": the wool to make it from is neither in the village's chests nor in its own"
            + " pockets, so the need waits for wool from the sheep, or for string gathered or traded (a mender needs string for a tripwire).";
        assertEquals(1L, waiting.stream().filter(line::equals).count(), "said once, not at every look: " + waiting);

        // A bed is ordered first and asks for the chests' three white wool: the string order does not count them.
        this.extra.put(this.miner.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(bed), 1, 0, "a mender needs a bed for a house"), tripwire));
        chests.put("minecraft:white_wool", 3);
        chests.put("minecraft:oak_log", 1);
        this.lists.tick(this.tick, capture);
        this.step(capture);
        this.step(capture);
        assertEquals(Set.of(this.carpenter.actorId()), this.crafting.orderHolders(), "the bed, and no string of its wool");
        assertTrue(this.crafting.orderEvidence(this.tick).stream().anyMatch(order -> order.contains("target=minecraft:white_bed")));
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.accepted().equals(List.of(new ItemKey("minecraft:white_wool"))) && wish.missing() == 3));

        // A fourth wool is beyond the bed's three, and the other crafter makes the string of it.
        chests.put("minecraft:white_wool", 4);
        this.step(capture);
        assertEquals(Set.of(this.carpenter.actorId(), mason.actorId()), this.crafting.orderHolders());
        assertEquals(ai.epic.villagers.role.VillagerCraftingRecipes.WOOL, this.crafting.wishes(mason.actorId()).getFirst().accepted());
        assertEquals(1, this.crafting.wishes(mason.actorId()).getFirst().missing());
    }

    private long hayCrafts() {
        return this.core.inventory.crafts.stream().filter(craft -> craft.recipe().value().equals("minecraft:hay_block")).count();
    }

    @Test
    void makesNothingWhenAnotherCrafterCanSupplyThePickaxe() {
        final VillagerResidentView mason = VillagerResidentViews.view(
            this.world, 14, "stone_mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(mason.actorId(), "minecraft:wooden_pickaxe", 1);
        this.crafting.pickaxeSupply((giver, receiver, wish) ->
            giver.actorId().equals(mason.actorId()) && receiver.actorId().equals(this.miner.actorId()));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner, mason);
        this.lists.tick(1L, capture);

        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "the mason's pickaxe goes to the miner");
        assertTrue(this.core.inventory.crafts.isEmpty());
    }

    @Test
    void keepsTheExactOrderWhileItsReceiversWishlistIsUnavailable() {
        var both = VillagerResidentViews.capture(1L, carpenter, miner);
        var crafterOnly = VillagerResidentViews.capture(1L, carpenter);
        lists.tick(1L, both);
        step(both);
        var original = crafting.currentOrderId(carpenter.actorId()).orElseThrow();

        tick += VillagerWishlists.REFRESH_TICKS;
        lists.tick(tick, crafterOnly);
        assertEquals(ai.epic.core.api.ApiOutcome.UNAVAILABLE, lists.wishes(miner.actorId()).outcome());
        step(crafterOnly);
        assertEquals(Optional.of(original), crafting.currentOrderId(carpenter.actorId()));

        tick += VillagerWishlists.REFRESH_TICKS;
        core.inventory.carry(miner.actorId(), "minecraft:wooden_pickaxe", 1);
        lists.tick(tick, both);
        step(both);
        assertFalse(crafting.currentOrderId(carpenter.actorId()).filter(original::equals).isPresent());
    }

    @Test
    void keepsTheOrderWhileTheCrafterIsBrieflyUnseen() {
        final VillagerResidentCapture both = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        final VillagerResidentCapture minerOnly = VillagerResidentViews.capture(1L, this.miner);
        this.lists.tick(1L, both);
        this.step(both);
        assertFalse(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "the carpenter took the pickaxe order");

        this.step(minerOnly);
        assertFalse(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "a pass without the crafter keeps the order");

        this.tick += VillagerCrafting.UNSEEN_TICKS;
        this.step(minerOnly);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "a crafter missing that long loses it");
    }

    @Test
    void makesDoorPlanksOfAWoodTheVillageHasForEveryResidentThatMissesThem() {
        final VillagerResidentView weaver = VillagerResidentViews.view(
            this.world, 14, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:bread", 16);
        this.core.inventory.carry(weaver.actorId(), "minecraft:bread", 16);
        // A weaver needs shears now ("Weavers shear too"); this one has its own, so no order is for them.
        this.core.inventory.carry(weaver.actorId(), "minecraft:shears", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, weaver);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "a village without a log orders no planks");

        // The chests hold spruce logs: the planks are spruce, and one order covers both residents' four blocks.
        this.crafting.villageStock((crafter, item) -> item.value().equals("minecraft:spruce_log"));
        this.step(capture);
        final VillagerWish logs = this.crafting.wishes(this.carpenter.actorId()).getFirst();
        assertTrue(logs.accepted().contains(new ItemKey("minecraft:spruce_log")), logs.toString());
        assertEquals(1, logs.missing(), "one log makes the four planks two residents miss");
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:spruce_log", 1);
        this.lists.tick(1L + VillagerWishlists.REFRESH_TICKS, capture);
        this.step(capture);
        assertEquals("minecraft:spruce_planks", this.core.inventory.crafts.getLast().recipe().value());
        assertEquals(1, this.core.inventory.crafts.getLast().crafts());
    }

    @Test
    void doorPlanksAreOfAWoodTheVillageHoldsEnoughLogsOf() {
        // villagers-review on bafcce5: with a thing of one wood taking that wood's log only, the first wood with any log
        // could leave the order waiting on logs nobody has.
        final VillagerResidentView weaver = VillagerResidentViews.view(
            this.world, 14, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView mason = VillagerResidentViews.view(
            this.world, 16, "mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:bread", 16);
        this.core.inventory.carry(weaver.actorId(), "minecraft:bread", 16);
        this.core.inventory.carry(mason.actorId(), "minecraft:bread", 16);
        // One oak log and three birch logs in the village's chests.
        final Map<String, Integer> chests = Map.of("minecraft:oak_log", 1, "minecraft:birch_log", 3);
        this.crafting.villageStock((crafter, item) -> chests.getOrDefault(item.value(), 0) > 0);
        this.crafting.villageCounts((crafter, item) -> chests.getOrDefault(item.value(), 0));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, weaver, mason);
        this.lists.tick(1L, capture);
        this.step(capture);
        final List<VillagerWish> wished = this.crafting.wishes(this.carpenter.actorId());
        assertTrue(!wished.isEmpty() && wished.getFirst().accepted().contains(new ItemKey("minecraft:birch_log"))
            && !wished.getFirst().accepted().contains(new ItemKey("minecraft:oak_log")),
            "six door blocks take two logs: birch, which the chests hold three of, not the one oak: " + wished);
    }

    @Test
    void aVillageWithIronKeepsOneSpareBucketInItsChests() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 24, 64, 0)
        ), 0L);
        this.blocks.put("21,64,0", "minecraft:crafting_table");
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        final Map<String, Integer> chests = new HashMap<>();
        this.crafting.spareBucketStock((view, item) -> chests.getOrDefault(item.value(), 0));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "no iron in the chests, no spare bucket");

        chests.put("minecraft:iron_ingot", 3);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.accepted().equals(List.of(new ItemKey("minecraft:bucket"))) && wish.missing() == 1));
        this.lists.tick(this.tick + VillagerWishlists.REFRESH_TICKS, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:iron_ingot")) && wish.missing() == 3),
            "the keeper took its own need as an order and asks for the ingots: " + this.crafting.wishes(this.carpenter.actorId()));

        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:iron_ingot", 3);
        chests.clear();
        this.step(capture);
        assertEquals("minecraft:bucket", this.core.inventory.crafts.getLast().recipe().value());
        this.core.inventory.completeCraft(Map.of("minecraft:iron_ingot", -3, "minecraft:bucket", 1));
        this.step(capture);
        this.step(capture);
        this.step(capture);
        final var stored = this.core.inventory.transfers.getLast();
        assertEquals(ai.epic.core.api.inventory.ContainerTransferDirection.DEPOSIT, stored.direction());
        assertEquals(new ItemKey("minecraft:bucket"), stored.item());
        assertEquals(24.5D, stored.container().x());
        assertEquals(Set.of(this.carpenter.actorId()), this.crafting.activeActorIds());

        this.core.inventory.completeTransfer();
        chests.put("minecraft:bucket", 1);
        chests.put("minecraft:iron_ingot", 6);
        final int crafts = this.core.inventory.crafts.size();
        this.step(capture);
        this.step(capture);
        assertTrue(this.crafting.activeActorIds().isEmpty());
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "one is kept, however much iron there is");
        assertEquals(crafts, this.core.inventory.crafts.size());
    }

    @Test
    void anUnobservedBucketNeedBlocksTheNativeDepositRequestUntilTheWishlistIsKnown() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 24, 64, 0)
        ), 0L);
        this.core.inventory.carry(this.carpenter.actorId(), VillagerSpareBucket.BUCKET.value(), 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        final var capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);

        this.core.inventory.unreadable.add(this.miner.actorId());
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.core.inventory.transfers.isEmpty());

        this.core.inventory.unreadable.remove(this.miner.actorId());
        this.extra.put(this.miner.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED,
            VillagerWishPurpose.BUILDING, List.of(VillagerSpareBucket.BUCKET), 1, 0, "a dry farm needs water")));
        this.tick = 1L + VillagerWishlists.REFRESH_TICKS;
        this.lists.tick(this.tick, capture);
        this.step(capture);
        assertTrue(this.core.inventory.transfers.isEmpty());

        this.extra.remove(this.miner.actorId());
        this.step(capture);
        final var deposit = this.core.inventory.transfers.getFirst();
        assertEquals(1, this.core.inventory.transfers.size());
        assertEquals(VillagerSpareBucket.BUCKET, deposit.item());
        assertEquals(1, deposit.amount());
        assertEquals(24.5D, deposit.container().x());
    }

    private void step(final VillagerResidentCapture capture) {
        this.crafting.tick(this.tick, capture, Set.of(), Set.of());
        this.tick += VillagerCrafting.CHECK_PERIOD_TICKS;
    }

    /** One pass while a conversation hold, as the host passes it, keeps the carpenter busy. */
    private void stepHeld(final VillagerResidentCapture capture) {
        this.crafting.tick(this.tick, capture, Set.of(), Set.of(this.carpenter.actorId()));
        this.tick += VillagerCrafting.CHECK_PERIOD_TICKS;
    }

    @Test
    void aPreemptedCrafterHasItsTablePlacementCancelledAndIsFreeAtOnce() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:crafting_table", 1);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 3);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:stick", 2);
        this.step(capture);
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        final ai.epic.core.api.world.WorldActionRequestId placement = this.core.worldActions.last().requestId();

        assertTrue(this.crafting.preempt(this.carpenter.actorId(), this.tick));
        assertEquals(List.of(placement), this.core.worldActions.cancelled);
        assertTrue(this.crafting.activeActorIds().isEmpty());
        assertFalse(this.crafting.preempt(this.carpenter.actorId(), this.tick), "the order is already over");

        this.stepHeld(capture);
        assertEquals(1, this.core.worldActions.submissions.size(), "nothing starts while the hold lasts");
        assertTrue(this.core.inventory.crafts.isEmpty());

        this.step(capture);
        assertEquals(2, this.core.worldActions.submissions.size(), "once free, the order is taken again with no rest");
    }

    @Test
    void aPreemptedCraftIsCancelledInCoreAndFreesTheCrafterAtOnce() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_log", 3);
        this.step(capture);
        assertEquals("minecraft:oak_planks", this.core.inventory.crafts.getLast().recipe().value());

        assertTrue(this.crafting.preempt(this.carpenter.actorId(), this.tick));
        assertEquals(1, this.core.inventory.cancelled.size(), "the craft is cancelled in Core (API 2.104)");
        assertTrue(this.crafting.activeActorIds().isEmpty(), "the crafter is free in the same pass");
        this.step(capture);
        assertEquals(2, this.core.inventory.crafts.size(), "once the hold ends the order is taken again, with no rest");
        assertEquals("minecraft:oak_planks", this.core.inventory.crafts.getLast().recipe().value());
    }

    @Test
    void aPreemptedCrafterStaysDrivenWithNoFurtherStepUntilACraftCoreDoesNotStopEnds() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_log", 3);
        this.step(capture);
        assertEquals("minecraft:oak_planks", this.core.inventory.crafts.getLast().recipe().value());

        this.core.inventory.committing = true;
        assertTrue(this.crafting.preempt(this.carpenter.actorId(), this.tick));
        assertTrue(this.core.inventory.cancelled.isEmpty(), "Core did not stop the craft");
        this.core.inventory.committing = false;
        this.stepHeld(capture);
        assertEquals(Set.of(this.carpenter.actorId()), this.crafting.activeActorIds());
        this.core.inventory.completeCraft(Map.of("minecraft:oak_log", -3, "minecraft:oak_planks", 12));
        this.stepHeld(capture);
        assertTrue(this.crafting.activeActorIds().isEmpty());
        assertEquals(1, this.core.inventory.crafts.size(), "no further step of the cut-short order");

        this.step(capture);
        assertEquals("minecraft:stick", this.core.inventory.crafts.getLast().recipe().value(),
            "once the hold ends the order is taken again from what the craft made, with no rest");
    }

    @Test
    void anOrderWithNoStepUnderWayStandsThroughAHoldAndItsCrafterFinishesIt() {
        // Live 2026-11-29 on the test server: Willa bought seven oak logs and made planks and sticks, stopped to talk, and her
        // order was cut short; Faye took it from nothing. 34 orders ended so, and 15 fence orders made no fence.
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.blocks.put("20,64,0", "minecraft:crafting_table");
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.step(capture);
        final UUID order = this.crafting.currentOrderId(this.carpenter.actorId()).orElseThrow();
        assertFalse(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "the pickaxe order waits on its logs");

        // A passing chat takes the crafter while it waits; a trade then brings the logs.
        final List<String> logged = this.logging(() -> {
            assertFalse(this.crafting.preempt(this.carpenter.actorId(), this.tick), "nothing runs in Core: the order stands");
            this.stepHeld(capture);
            this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_log", 3);
            assertFalse(this.crafting.preempt(this.carpenter.actorId(), this.tick));
            this.stepHeld(capture);
        });
        assertTrue(logged.stream().noneMatch(line -> line.contains("cut short")), logged.toString());
        assertEquals(Optional.of(order), this.crafting.currentOrderId(this.carpenter.actorId()));
        assertTrue(this.core.inventory.crafts.isEmpty(), "no step starts while the hold lasts");
        assertTrue(this.crafting.activeActorIds().isEmpty());

        this.step(capture);
        assertEquals("minecraft:oak_planks", this.core.inventory.crafts.getLast().recipe().value());
        this.core.inventory.completeCraft(Map.of("minecraft:oak_log", -3, "minecraft:oak_planks", 12));
        this.step(capture);
        assertEquals("minecraft:stick", this.core.inventory.crafts.getLast().recipe().value());
        this.core.inventory.completeCraft(Map.of("minecraft:oak_planks", -2, "minecraft:stick", 4));
        // Between two steps another talk takes it: the planks and sticks it made stay its order's.
        this.stepHeld(capture);
        assertFalse(this.crafting.preempt(this.carpenter.actorId(), this.tick), "between two steps the order stands too");
        this.stepHeld(capture);
        assertEquals(Optional.of(order), this.crafting.currentOrderId(this.carpenter.actorId()));
        assertEquals(2, this.core.inventory.crafts.size());

        this.step(capture);
        assertEquals("minecraft:wooden_pickaxe", this.core.inventory.crafts.getLast().recipe().value());
        this.core.inventory.completeCraft(Map.of("minecraft:oak_planks", -3, "minecraft:stick", -2, "minecraft:wooden_pickaxe", 1));
        final List<String> made = this.logging(() -> this.step(capture));
        assertTrue(made.stream().anyMatch(line -> line.contains("made minecraft:wooden_pickaxe")), made.toString());
        assertTrue(this.crafting.currentOrderId(this.carpenter.actorId()).isEmpty(), "the same crafter finished the order");
    }

    @Test
    void aCrafterWithoutAnOrderIsNotPreempted() {
        assertFalse(this.crafting.preempt(this.carpenter.actorId(), 1L));
        assertTrue(this.crafting.activeActorIds().isEmpty());
        assertTrue(this.core.worldActions.cancelled.isEmpty());
    }

    @Test
    void aCrafterKeepsTheIngotItsOpenOrderTakesFromItsNeighbours() {
        // Live 2026-12-01 on the test server: Faye handed the first iron ingot meant for her shield to Shane 27 s after receiving it.
        final VillagerResidentView guard = VillagerResidentViews.view(
            this.world, 14, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final int food = ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED;
        this.core.inventory.carry(guard.actorId(), "minecraft:stone_sword", 1);
        this.core.inventory.carry(guard.actorId(), "minecraft:torch", 1);
        this.core.inventory.carry(guard.actorId(), "minecraft:bread", food);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:bread", food);
        assertTrue(this.crafting.reservedInputs(this.carpenter.actorId()).isEmpty(), "no order, nothing kept");
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, guard);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertEquals(Set.of(new ItemKey("minecraft:iron_ingot")), this.crafting.reservedInputs(this.carpenter.actorId()),
            "the shield's ingot is kept; its planks stay shareable");
    }

    @Test
    void aRestOrParkIsNoLackOfProgressAndAWakeWaitsForTheCrafters() {
        // Minds' scout, 2026-11-13: at the 22:14 wake eleven orders in seven villages were dropped as having made no progress.
        final VillagerResidentView guard = VillagerResidentViews.view(
            this.world, 14, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final int food = ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED;
        this.core.inventory.carry(guard.actorId(), "minecraft:stone_sword", 1);
        this.core.inventory.carry(guard.actorId(), "minecraft:torch", 1);
        this.core.inventory.carry(guard.actorId(), "minecraft:bread", food);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:bread", food);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, guard);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.crafting.ordersTaken());
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:iron_ingot"))), "a shield order is taken");

        // A rest of twice the stale time: no look runs, and the time is given back at the wake.
        this.tick += 2L * VillagerCrafting.ORDER_STALE_TICKS;
        this.crafting.idled(2L * VillagerCrafting.ORDER_STALE_TICKS);
        this.crafting.beforeOrders();
        assertTrue(!this.crafting.ordersTaken(), "no want is served before the crafters' next look");
        this.step(capture);
        assertTrue(this.crafting.ordersTaken());
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:iron_ingot"))), "the order outlives the rest");

        // A hold takes the crafter while its order waits: the order stands and its materials stay an open need, so no want
        // takes them (Minds' scout, 2026-11-14: each "cut short" of Raymond's hoe order freed its logs for barricade wants).
        final VillagerResidentCapture alone = VillagerResidentViews.capture(1L, this.carpenter);
        assertFalse(this.crafting.preempt(this.carpenter.actorId(), this.tick));
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:iron_ingot"))), "the standing order's need stands");

        // Working time still counts.
        this.tick += VillagerCrafting.ORDER_STALE_TICKS;
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .noneMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:iron_ingot"))), "and is dropped after the stale time of work");

        // A crafter held without an order at the crafters' look after a wake keeps wants waiting until it has looked, at
        // most a minute (Minds' scout, 2026-11-13: Raymond was in an encounter at 23:32:38 and three barricade wants took
        // his logs).
        this.crafting.beforeOrders();
        this.stepHeld(alone);
        assertTrue(!this.crafting.ordersTaken(), "held at the look: no want yet");
        this.tick += VillagerOrdersLook.WAIT_TICKS;
        this.stepHeld(alone);
        assertTrue(this.crafting.ordersTaken(), "but not for ever");
        this.crafting.beforeOrders();
        this.step(capture);
        assertTrue(this.crafting.ordersTaken(), "a free crafter's look takes the orders");
    }

    @Test
    void matureHomesKeepTheirFortyTickAppointmentsAndWakeStillUsesTheOriginalFullLook() {
        var a = homeMaker(30, "a");
        var b = homeMaker(31, "b");
        var c = homeMaker(32, "c");
        var d = homeMaker(33, "d");
        var homes = VillagerResidentViews.capture(1, d, b, a, c);
        var reordered = VillagerResidentViews.capture(11, c, a, b, d);
        List<String> inspected = new ArrayList<>();
        this.crafting.spareBucketStock((maker, item) -> {
            if (item.equals(VillagerSpareBucket.BUCKET)) inspected.add(maker.villageKey());
            return 0;
        });
        this.crafting.tick(1, homes, Set.of(), Set.of());
        assertEquals(List.of("d", "b", "a", "c"), inspected, "the first full look follows original capture order");
        assertTrue(this.crafting.ordersTaken());
        inspected.clear();
        for (int tick = 11; tick < 41; tick += 10) this.crafting.tick(tick, reordered, Set.of(), Set.of());
        assertTrue(inspected.isEmpty());
        for (int tick = 41; tick <= 111; tick += 10) {
            this.crafting.tick(tick, reordered, Set.of(), Set.of());
            assertEquals(List.of("a", "b", "c", "d").get((tick - 41) / 10 % 4), inspected.getLast());
        }
        assertEquals(List.of("a", "b", "c", "d", "a", "b", "c", "d"), inspected);
        this.crafting.beforeOrders();
        this.crafting.tick(115, homes, Set.of(), Set.of());
        assertFalse(this.crafting.ordersTaken(), "a partial round cannot release storehouse wants");
        inspected.clear();
        this.crafting.beforeOrders();
        this.crafting.tick(121, homes, Set.of(), Set.of(b.actorId()));
        assertEquals(List.of("d", "b", "a", "c"), inspected);
        assertFalse(this.crafting.ordersTaken(), "one held maker preserves the original wait");
        inspected.clear();
        this.crafting.tick(131, homes, Set.of(), Set.of());
        assertTrue(inspected.isEmpty(), "a held-wake retry waits for the original clock");
        this.crafting.tick(161, homes, Set.of(), Set.of());
        assertFalse(this.crafting.ordersTaken(), "home a's look cannot clear held home b");
        assertEquals(List.of("a"), inspected);
        for (int t = 171; t <= 201; t += 10) this.crafting.tick(t, homes, Set.of(), Set.of());
        assertTrue(this.crafting.ordersTaken(), "b really looked at 171, and the original global edge opened wants at 201");
        assertEquals(List.of("a", "b", "c", "d", "a"), inspected);
        inspected.clear();
        this.crafting.tick(211, VillagerResidentCapture.incomplete(211), Set.of(), Set.of());
        this.crafting.tick(251, reordered, Set.of(), Set.of());
        assertEquals(List.of("b"), inspected, "a late complete pass admits only its oldest due cohort");
        inspected.clear();
        this.crafting.stop();
        this.crafting.tick(1, reordered, Set.of(), Set.of());
        assertEquals(List.of("c", "a", "b", "d"), inspected, "no service deadline survives stop");
    }

    @Test
    void oneHeldMakerDoesNotReplayOtherHomesAndOnlyItsOwnRealLookCanOpenWants() {
        var a = homeMaker(30, "a");
        var b = homeMaker(31, "b");
        var c = homeMaker(32, "c");
        var d = homeMaker(33, "d");
        var capture = VillagerResidentViews.capture(1, a, b, c, d);
        List<String> reads = new ArrayList<>();
        this.crafting.spareBucketStock((maker, item) -> {
            if (item.equals(VillagerSpareBucket.BUCKET)) reads.add(maker.villageKey());
            return 0;
        });
        this.crafting.beforeOrders();
        for (int tick = 1; tick <= 721; tick += 10) {
            reads.clear();
            if (tick <= 81) this.crafting.holdWantsThrough(81);
            this.crafting.tick(tick, capture, Set.of(), tick < 691 ? Set.of(b.actorId()) : Set.of());
            List<String> expected = tick == 1 ? List.of("a", "b", "c", "d") : tick < 41 ? List.of()
                : List.of(List.of("a", "b", "c", "d").get((tick - 41) / 10 % 4));
            assertEquals(expected, reads, "ordinary home work at tick " + tick);
            assertEquals(tick == 721, this.crafting.ordersTaken(), "held through B's actual 691 look and until old global edge");
        }
    }

    @Test
    void deadlineServesOnlyANewAvailableMakerAndLeavesTheHeldOriginalAtItsMinuteCap() {
        var a = homeMaker(30, "a");
        var b = homeMaker(31, "b");
        var c = homeMaker(32, "c");
        var d = homeMaker(33, "d");
        var capture = VillagerResidentViews.capture(1, a, b, c, d);
        var held = Set.of(b.actorId());
        List<String> reads = new ArrayList<>();
        this.crafting.spareBucketStock((maker, item) -> {
            if (item.equals(VillagerSpareBucket.BUCKET)) reads.add(maker.villageKey());
            return 0;
        });
        for (int tick = 1; tick < 1201; tick += 10) {
            this.crafting.tick(tick, capture, Set.of(), held);
            assertFalse(this.crafting.ordersTaken());
        }
        var replacement = homeMaker(32, "c");
        assertEquals(c.actorId(), replacement.actorId());
        var changed = VillagerResidentViews.capture(1201, d, replacement, b, a);
        reads.clear();
        this.crafting.tick(1201, changed, Set.of(), held);
        assertTrue(this.crafting.ordersTaken(), "the original held maker reaches its cap at exactly 1200 ticks");
        assertEquals(List.of("c", "a"), reads, "only the unserved changed identity and A's normal cohort, in capture order");
        reads.clear();
        this.crafting.tick(1211, changed, Set.of(), held);
        this.crafting.tick(1221, changed, Set.of(), held);
        assertEquals(List.of("b"), reads, "the extra maker cannot do economic work twice twenty ticks apart");
        this.crafting.tick(1231, changed, Set.of(), held);
        this.crafting.tick(1241, changed, Set.of(), held);
        this.crafting.tick(1251, changed, Set.of(), held);
        this.crafting.tick(1261, changed, Set.of(), held);
        assertEquals(List.of("b", "d", "a", "b", "c"), reads, "the new character resumes its stable home deadline");
    }

    @Test
    void aSpareWishSurvivesAnotherHomesTurnAndCannotFollowAReplacementOrMove() {
        var a = homeMaker(30, "a");
        var b = homeMaker(31, "b");
        var homes = VillagerResidentViews.capture(1, a, b);
        Set<String> iron = new java.util.HashSet<>(Set.of("a", "b"));
        this.crafting.spareBucketStock((maker, item) ->
            item.equals(VillagerSpareBucket.IRON_INGOT) && iron.contains(maker.villageKey()) ? 3 : 0);
        this.crafting.tick(1, homes, Set.of(), Set.of());
        assertTrue(this.crafting.ordersTaken());
        assertTrue(bucketWish(a) && bucketWish(b));
        iron.clear();
        this.crafting.tick(41, homes, Set.of(), Set.of());
        assertFalse(bucketWish(a), "home a rereads its iron");
        assertTrue(bucketWish(b), "home b keeps its most recent real wish");
        var replacement = homeMaker(31, "b");
        assertEquals(b.actorId(), replacement.actorId());
        this.crafting.tick(42, VillagerResidentViews.capture(42, a, replacement), Set.of(), Set.of());
        assertFalse(bucketWish(replacement), "same slot with a different character cannot inherit its wish");
        iron.add("b");
        this.crafting.tick(51, VillagerResidentViews.capture(51, a, replacement), Set.of(), Set.of());
        assertTrue(bucketWish(replacement), "the current replacement can earn a wish in its own turn");
        var moved = new VillagerResidentView(replacement.resident(), replacement.snapshot(), replacement.world(),
            replacement.position(), replacement.phase(), false, "a", a.villageCenter());
        this.crafting.tick(61, VillagerResidentViews.capture(61, a, moved), Set.of(), Set.of());
        assertFalse(bucketWish(moved), "a live character moving home loses its former home's vote");
    }

    @Test
    void otherHomesKeepTheBusyBakersEarnedHoldUntilItsLookOrAnAlarm() {
        var a = homeMaker(30, "a");
        var resident = VillagerResidentViews.view(world, 32, "baker", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        var b = new VillagerResidentView(resident.resident(), resident.snapshot(), resident.world(), resident.position(),
            resident.phase(), false, "b", resident.villageCenter());
        var receiver = new VillagerResidentView(miner.resident(), miner.snapshot(), miner.world(), miner.position(),
            miner.phase(), false, "b", b.villageCenter());
        var capture = VillagerResidentViews.capture(1, a, b, receiver);
        var food = new VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED, VillagerWishPurpose.FOOD,
            List.of(new ItemKey("minecraft:bread")), ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED, 0, "the miner needs food");
        boolean[] hungry = {false};
        var work = new VillagerCrafting(core.inventory, VillagerCraftFixture.dispatch(core), core.worldActions,
            core.capabilities, core.workOutcomes(), catalog, new VillagerWorkstationBlocks(VillagerWorkstationBlocks.paper()),
            actor -> ai.epic.core.api.ApiResult.success(hungry[0] && actor.equals(receiver.actorId()) ? List.of(food) : List.of()),
            released::add, Instant::now, Logger.getLogger("test"));
        work.tick(1, capture, Set.of(), Set.of());
        assertTrue(work.ordersTaken());
        hungry[0] = true;
        core.inventory.carry(b.actorId(), "minecraft:bread", 3 * ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_NEEDED);
        var held = Set.of(b.actorId());
        work.tick(41, capture, Set.of(), held);
        assertTrue(work.bakersOwed().isEmpty(), "only home a has looked");
        work.tick(51, capture, Set.of(), held);
        assertEquals(held, work.bakersOwed(), "the busy baker owns spare food for this actual need");
        work.tick(81, capture, Set.of(), held);
        assertEquals(held, work.bakersOwed(), "home a cannot remove home b's earned hold");
        work.tick(82, capture, Set.of("b"), held);
        assertTrue(work.bakersOwed().isEmpty(), "the alarm releases the ordinary hold before b's scheduled look");
        assertTrue(core.inventory.crafts.isEmpty());
    }

    @Test
    void laterHomeRereadsTheReceiversNewToolBeforeAdvancingItsWaitingOrder() {
        var a = homeMaker(30, "a");
        var b = homeMaker(31, "b");
        var receiver = new VillagerResidentView(miner.resident(), miner.snapshot(), miner.world(), miner.position(),
            miner.phase(), miner.onDuty(), "b", b.villageCenter());
        var homes = VillagerResidentViews.capture(1, a, b, receiver);
        this.lists.tick(1, homes);
        this.crafting.tick(1, homes, Set.of(), Set.of());
        assertTrue(this.crafting.ordersTaken());
        assertTrue(this.crafting.orderHolders().contains(b.actorId()));
        this.crafting.tick(41, homes, Set.of(), Set.of());
        this.core.inventory.carry(receiver.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(b.actorId(), "minecraft:oak_log", 3);
        this.crafting.tick(51, homes, Set.of(), Set.of());
        assertFalse(this.crafting.orderHolders().contains(b.actorId()));
        assertTrue(this.core.inventory.crafts.isEmpty(), "the old order cannot pay for planks after its miner obtains a pickaxe");
    }

    private VillagerResidentView homeMaker(int bed, String home) {
        var view = VillagerResidentViews.view(world, bed, "carpenter", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        return new VillagerResidentView(view.resident(), view.snapshot(), view.world(), view.position(),
            view.phase(), false, home, view.villageCenter());
    }

    private boolean bucketWish(VillagerResidentView maker) {
        return this.crafting.wishes(maker.actorId()).stream().anyMatch(wish -> wish.preferred().equals(VillagerSpareBucket.BUCKET));
    }

    @Test
    void twoWaitingBakersShareOneVillageReadForAgingAndBothClocksResumeOnTheNextLook() {
        final var first = VillagerResidentViews.view(this.world, 14, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var second = VillagerResidentViews.view(this.world, 16, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var residents = VillagerResidentViews.capture(1L, first, second, this.miner, this.carpenter);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.lists.tick(1L, residents);
        this.crafting.tick(1, residents, Set.of(), Set.of(this.carpenter.actorId()));
        final var original = Set.of(first.actorId(), second.actorId());
        assertEquals(original, this.crafting.orderHolders(), "both bakers took real orders waiting for wheat");
        final List<String> reads = new ArrayList<>();
        final boolean[] whole = {false};
        this.crafting.chestsRead(village -> {
            reads.add(village);
            return whole[0];
        });
        final List<Integer> readsAtOriginalOrder = new ArrayList<>();
        this.crafting.fetching(actor -> {
            readsAtOriginalOrder.add(reads.size());
            return Optional.empty();
        });
        final var closed = Set.of("village-a");
        final long delayed = 1L + VillagerCrafting.ORDER_STALE_TICKS;
        this.crafting.tick(delayed, residents, closed, Set.of());
        assertEquals(original, this.crafting.orderHolders(), "an unread chest pauses both clocks");
        assertEquals(List.of(1, 1), readsAtOriginalOrder, "one physical village read through both original orders");
        assertEquals(List.of("village-a"), reads, "neither waiting baker has an idle item to send to storage");
        readsAtOriginalOrder.clear();
        reads.clear();
        whole[0] = true;
        this.crafting.tick(delayed + VillagerCrafting.ORDER_STALE_TICKS, residents, closed, Set.of());
        assertTrue(this.crafting.orderHolders().isEmpty(), "both original clocks now expire; closed village takes no new work");
        assertEquals(List.of(1, 1), readsAtOriginalOrder, "read the current village again at the new due look");
        assertTrue(this.core.inventory.crafts.isEmpty());
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(ai.epic.villagers.storage.VillagerTestDatabase.class)
    void standingGearReadsOnlyTheVillageCrafterWhoseGuardWantsMaterials(
        final ai.epic.villagers.storage.VillagerDatabase database
    ) throws java.io.IOException {
        final var guard = VillagerResidentViews.view(world, 14, "guard", VillagerScheduleKind.DAY_GUARD,
            VillagerDailyPhase.ACTIVE, true);
        final var neighbour = VillagerResidentViews.view(world, 90, "carpenter", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var other = new VillagerResidentView(neighbour.resident(), neighbour.snapshot(), world.world(),
            neighbour.position(), neighbour.phase(), false, "village-b", neighbour.position());
        final var capture = VillagerResidentViews.capture(1, carpenter, guard, other);
        final var string = new ItemKey("minecraft:string");
        final var wantsBow = new VillagerWish(ai.epic.villagers.api.VillagerWishKind.WANT, VillagerWishPurpose.WEAPON,
            List.of(new ItemKey("minecraft:bow")), 1, 0, "the guard wants a bow");
        final var wishes = new HashMap<ActorId, List<VillagerWish>>();
        wishes.put(guard.actorId(), List.of(wantsBow));
        final var obligations = new VillagerObligations(new VillagerObligationStore(database), () -> 0L, Logger.getLogger("test"));
        obligations.receiving(new ai.epic.core.api.trade.ExchangeRequestId(java.util.UUID.randomUUID()),
            ai.epic.villagers.api.VillagerRequestId.random(), carpenter.resident().identityId(), java.util.UUID.randomUUID(),
            List.of(new VillagerObligations.Line(string, 2, VillagerObligationStore.Purpose.MATERIAL)));
        final var inventory = new VillagerObligationReads(obligations).inventory(core.inventory,
            actor -> capture.byActor(actor).map(view -> view.resident().identityId()));
        final var work = new VillagerCrafting(inventory, VillagerCraftFixture.dispatch(core), core.worldActions,
            core.capabilities, core.workOutcomes(), catalog, new VillagerWorkstationBlocks(VillagerWorkstationBlocks.paper()),
            actor -> ai.epic.core.api.ApiResult.success(wishes.getOrDefault(actor, List.of())),
            released::add, Instant::now, Logger.getLogger("test"));
        final var busy = Set.of(carpenter.actorId(), other.actorId());
        core.inventory.carry(carpenter.actorId(), string.value(), 3);
        core.inventory.carry(other.actorId(), string.value(), 24);
        work.tick(1, capture, Set.of(), busy);
        assertEquals(List.of(string), work.wishes(carpenter.actorId()).stream().map(VillagerWish::preferred).toList());
        assertEquals(2, work.wishes(carpenter.actorId()).getFirst().missing());
        assertTrue(work.wishes(other.actorId()).isEmpty());

        final long period = VillagerCrafting.CHECK_PERIOD_TICKS;
        // Homes are staggered: the neighbouring village's ordinary look is the host pass ten ticks later.
        final long neighbourPass = 10L;
        core.inventory.carry(carpenter.actorId(), string.value(), 5);
        work.tick(1 + period, capture, Set.of(), busy);
        work.tick(1 + period + neighbourPass, capture, Set.of(), busy);
        assertTrue(work.wishes(carpenter.actorId()).isEmpty(), "the next check sees the two new string");
        core.inventory.unreadable.add(carpenter.actorId());
        work.tick(1 + 2 * period, capture, Set.of(), busy);
        work.tick(1 + 2 * period + neighbourPass, capture, Set.of(), busy);
        assertEquals(3, work.wishes(carpenter.actorId()).getFirst().missing(), "unreadable still counts as empty");
        wishes.clear();
        work.tick(1 + 3 * period, capture, Set.of(), busy);
        work.tick(1 + 3 * period + neighbourPass, capture, Set.of(), busy);
        assertTrue(work.wishes(carpenter.actorId()).isEmpty(), "withdrawing the bow wish clears the old standing need");
        assertTrue(core.inventory.crafts.isEmpty());
        // Each crafter has one ordinary bag read per forty-tick appointment. The gear decision adds
        // three quantity reads for this guard's crafter and leaves both full-read counts equal.
        final int otherFull = core.inventory.snapshotReads.getOrDefault(other.actorId(), 0);
        final int otherQuantities = core.inventory.aggregateReads.getOrDefault(other.actorId(), 0);
        assertEquals(4, otherFull + otherQuantities);
        assertEquals(otherFull, core.inventory.snapshotReads.getOrDefault(carpenter.actorId(), 0));
        assertEquals(otherQuantities + 3, core.inventory.aggregateReads.getOrDefault(carpenter.actorId(), 0));
    }

    @Test
    void aCarpenterArmsAGuardAndShelvesAWantItCannotFinish() {
        final VillagerResidentView guard = VillagerResidentViews.view(
            this.world, 14, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final int food = ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED;
        this.core.inventory.carry(guard.actorId(), "minecraft:stone_sword", 1);
        this.core.inventory.carry(guard.actorId(), "minecraft:torch", 1);
        this.core.inventory.carry(guard.actorId(), "minecraft:bread", food);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:bread", food);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, guard);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:iron_ingot"))), "a shield takes an iron ingot");

        // While the village's chests are not all read the stale clock stands still: nobody near is not "no iron".
        this.crafting.chestsRead(village -> false);
        this.tick += VillagerCrafting.ORDER_STALE_TICKS;
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:iron_ingot"))), "the order is kept while its chests are not read");
        this.crafting.chestsRead(village -> true);

        this.tick += VillagerCrafting.ORDER_STALE_TICKS;
        this.step(capture);
        this.tick += VillagerCrafting.AFTER_FAILURE_TICKS;
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:string"))), "the bow is tried next");

        final VillagerResidentView forester = VillagerResidentViews.view(
            this.world, 16, "forester", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(forester.actorId(), "minecraft:bread", food);
        this.core.inventory.carry(forester.actorId(), "minecraft:wooden_axe", 1);
        final VillagerResidentCapture standIn = VillagerResidentViews.capture(1L, forester, guard);
        assertTrue(VillagerCraftingRules.standInCrafter(forester, standIn));
        this.lists.tick(this.tick, standIn);
        this.step(standIn);
        assertTrue(this.crafting.wishes(forester.actorId()).isEmpty(), "a stand-in makes no guard gear");
    }

    @Test
    void aWaitingWantStandsThroughEveryHoldAndIsStillSetAsideInItsTime() {
        // Willow: a guard's shield wants iron nobody has; every trade encounter took her while the order waited. The order
        // stands through each, on its one clock.
        final VillagerResidentView guard = VillagerResidentViews.view(
            this.world, 14, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final int food = ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED;
        this.core.inventory.carry(guard.actorId(), "minecraft:stone_sword", 1);
        this.core.inventory.carry(guard.actorId(), "minecraft:torch", 1);
        this.core.inventory.carry(guard.actorId(), "minecraft:bread", food);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:bread", food);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, guard);
        this.lists.tick(1L, capture);
        this.step(capture);
        final java.util.function.BooleanSupplier shield = () -> this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:iron_ingot")));
        assertTrue(shield.getAsBoolean());
        for (int cut = 0; cut < 3; cut++) {
            this.tick += VillagerCrafting.ORDER_STALE_TICKS / 3;
            assertFalse(this.crafting.preempt(this.carpenter.actorId(), this.tick), "it only waits, so it stands");
            this.step(capture);
        }
        // Ten minutes of no progress in all, across three holds: set aside, and the next want is tried.
        this.tick += VillagerCrafting.AFTER_FAILURE_TICKS;
        this.step(capture);
        assertFalse(shield.getAsBoolean(), "the shield is set aside in its time: " + this.crafting.wishes(this.carpenter.actorId()));
    }

    @Test
    void twoWaitingCraftersSurveyOnceEachAndSeeDeliveryDuringTheFirstDispatch() {
        final var smith = VillagerResidentViews.view(world, 16, "blacksmith", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var residents = VillagerResidentViews.capture(1, carpenter, smith);
        final var makers = List.of(carpenter.actorId(), smith.actorId());
        final var cobble = new ItemKey("minecraft:cobblestone");
        final var furnace = furnaceNeed();
        world.set(20, 64, 0, org.bukkit.Material.CRAFTING_TABLE);
        catalog.observe("village-a", world.world(), List.of(new VillagerFeatureSighting(
            VillagerVillageFeatureKind.WORKSTATION, world.worldId(), 20, 64, 0)), 0);
        final var work = new VillagerCrafting(core.inventory, VillagerCraftFixture.dispatch(core), core.worldActions,
            core.capabilities, core.workOutcomes(), catalog, new VillagerWorkstationBlocks(VillagerWorkstationBlocks.paper()),
            actor -> ai.epic.core.api.ApiResult.success(List.of(furnace)), released::add, Instant::now, Logger.getLogger("test"));
        final List<ActorId> stockReads = new ArrayList<>();
        work.villageCounts((view, item) -> {
            if (item.equals(cobble)) stockReads.add(view.actorId());
            return 0;
        });
        work.tick(1, residents, Set.of(), Set.of());
        assertEquals(Set.copyOf(makers), work.orderHolders());
        for (var maker : makers) {
            assertTrue(work.wishes(maker).stream().anyMatch(wish -> wish.accepted().contains(cobble)));
        }
        stockReads.clear();
        core.inventory.snapshotReads.clear();
        work.tick(41, residents, Set.of(), Set.copyOf(makers));
        final var waitingReads = List.copyOf(stockReads);
        final var fullBagReads = Map.copyOf(core.inventory.snapshotReads);
        assertTrue(core.inventory.crafts.isEmpty());
        assertEquals(Set.copyOf(makers), work.orderHolders());

        core.inventory.carry(carpenter.actorId(), cobble.value(), 8);
        core.inventory.beforeCraftSubmit = request -> {
            if (request.actorId().equals(carpenter.actorId())) core.inventory.carry(smith.actorId(), cobble.value(), 8);
        };
        work.tick(81, residents, Set.of(), Set.of());
        final var requests = core.inventory.crafts;
        assertEquals(makers, requests.stream().map(request -> request.actorId()).toList());
        assertTrue(requests.stream().allMatch(request -> request.recipe().value().equals(VillagerCrafting.FURNACE.value())
            && request.craftingTable().isPresent()));
        assertTrue(core.inventory.transfers.isEmpty());
        System.out.println("waiting makers=" + makers.size() + " cobblestone stock surveys=" + waitingReads.size()
            + " full maker bag reads=" + fullBagReads.values().stream().mapToInt(Integer::intValue).sum()
            + " later furnace requests=" + requests.size());
        assertEquals(makers, waitingReads, "one stock survey per original waiting order");
        assertTrue(fullBagReads.isEmpty(), "reconsideration needs current unreserved material counts only");
    }

    @Test
    void aToolItCarriesGoesToTheChestWhileItsOnlyOrderWaitsOnWhatIsNowhere() {
        // Willow again: her bow order waits on string nobody has, and the wooden hoe in her pockets is of no use to her.
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        final VillagerResidentView guard = VillagerResidentViews.view(
            this.world, 14, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final int food = ai.epic.villagers.role.VillagerNeedsPolicy.FOOD_WANTED;
        this.core.inventory.carry(guard.actorId(), "minecraft:stone_sword", 1);
        this.core.inventory.carry(guard.actorId(), "minecraft:torch", 1);
        this.core.inventory.carry(guard.actorId(), "minecraft:bread", food);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:bread", food);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:wooden_hoe", 1);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, guard);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertFalse(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "it holds a want it cannot finish");
        assertTrue(this.core.inventory.transfers.isEmpty(), "a hand-over has its two minutes first");
        this.tick += VillagerIdleGoodsStoring.HAND_OVER_WAIT_TICKS;
        this.step(capture);
        assertEquals(new ItemKey("minecraft:wooden_hoe"), this.core.inventory.transfers.getLast().item(), "stored beside the stuck order");
        assertEquals(ai.epic.core.api.inventory.ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
    }

    @Test
    void aPickaxeComesBeforeAFurnace() {
        this.extra.put(this.carpenter.actorId(), List.of(furnaceNeed()));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.step(capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.reason().contains("wooden_pickaxe")), "stone waits on the miner's pickaxe");
    }

    @Test
    void aFurnaceComesBeforeAnOrderThatWaitsOnMaterials() {
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.extra.put(this.miner.actorId(), List.of(new VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            VillagerWishPurpose.BUILDING, List.of(new ItemKey("minecraft:oak_stairs")), 4, 0, "a builder needs minecraft:oak_stairs")));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.reason().contains("oak_stairs")), "the stairs wait on logs");

        this.extra.put(this.carpenter.actorId(), List.of(furnaceNeed()));
        this.lists.tick(1L + ai.epic.villagers.runtime.VillagerWishlists.REFRESH_TICKS, capture);
        this.step(capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.reason().contains("minecraft:furnace")), "the furnace first");
    }

    @Test
    void aFurnaceThatMadeNoProgressLetsTheNextNeedThrough() {
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.extra.put(this.carpenter.actorId(), List.of(furnaceNeed()));
        this.extra.put(this.miner.actorId(), List.of(new VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            VillagerWishPurpose.BUILDING, List.of(new ItemKey("minecraft:oak_stairs")), 4, 0, "a builder needs minecraft:oak_stairs")));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.reason().contains("minecraft:furnace")), "the furnace first, waiting on cobblestone");

        this.tick += VillagerCrafting.ORDER_STALE_TICKS;
        this.step(capture);
        this.tick += VillagerCrafting.AFTER_FAILURE_TICKS;
        this.step(capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.reason().contains("oak_stairs")), "the stairs meanwhile, not dropped for the furnace");

        this.tick += VillagerOrderChoice.NEED_SHELVED_TICKS;
        this.lists.tick(this.tick, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).stream()
            .anyMatch(wish -> wish.reason().contains("minecraft:furnace")), "the furnace again once set aside long enough");
    }

    @Test
    void anOrderIsNotDroppedForAPickaxeTheCrafterWouldNotMake() {
        final List<String> logged = new ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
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
        };
        Logger.getLogger("test").addHandler(handler);
        try {
            this.extra.put(this.carpenter.actorId(), List.of(furnaceNeed()));
            final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
            this.lists.tick(1L, capture);
            // The miner's wishlist still asks for a pickaxe it carries by now, so none is made for it.
            this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
            for (int pass = 0; pass < 4; pass++) {
                this.step(capture);
            }
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
        assertEquals(1L, logged.stream().filter(line -> line.contains("takes an order: minecraft:furnace")).count(),
            "taken once and kept");
        assertTrue(logged.stream().noneMatch(line -> line.contains("comes first")), "not dropped for a pickaxe nobody makes");
        assertEquals(1L, logged.stream().filter(line -> line.contains("needs [")).count(), "its materials named once");
    }

    private static VillagerWish toolNeed(final String item) {
        return new VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED, VillagerWishPurpose.TOOL,
            List.of(new ItemKey(item)), 1, 0, "a resident needs " + item);
    }

    private List<String> logging(final Runnable work) {
        final List<String> logged = new ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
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
        };
        Logger.getLogger("test").addHandler(handler);
        try {
            work.run();
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
        return logged;
    }

    @Test
    void theMinersPickaxeIsFoodWorkWhereThePlotsWaitOnDirt() {
        // Minds, as director, 2026-11-14: Sandwall held no dirt for its plots, and its starving crafter could be served
        // only its hoe or bread work, so its miner's pickaxe, its one way to dirt, waited.
        this.extra.put(this.miner.actorId(), List.of(toolNeed("minecraft:wooden_pickaxe")));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.step(capture);
        final List<ai.epic.villagers.api.VillagerWish> materials = this.crafting.wishes(this.carpenter.actorId());
        assertTrue(!materials.isEmpty(), "the pickaxe order wants its materials");
        assertTrue(materials.stream().noneMatch(wish -> this.crafting.foodWorkMaterial(this.carpenter.actorId(), wish)),
            "no food work while the village does not wait on dirt");
        this.crafting.dirtFoodWork(villageKey -> "village-a".equals(villageKey));
        final List<String> logged = this.logging(() -> {
            assertTrue(materials.stream().allMatch(wish -> this.crafting.foodWorkMaterial(this.carpenter.actorId(), wish)));
            assertTrue(materials.stream().allMatch(wish -> this.crafting.foodWorkMaterial(this.carpenter.actorId(), wish)));
        });
        assertEquals(1, logged.stream().filter(line -> line.contains("counts as food work")).count(), "said once: " + logged);
    }

    @Test
    void aHoeComesBeforeAPickaxeAndAFurnace() {
        // Nothing of any order is in the village, so the first of all is taken: the hoe.
        this.extra.put(this.carpenter.actorId(), List.of(furnaceNeed()));
        this.extra.put(this.miner.actorId(), List.of(toolNeed("minecraft:wooden_hoe")));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        assertTrue(!this.crafting.ordersTaken(), "no look yet since the state was cleared");
        final List<String> logged = this.logging(() -> this.step(capture));
        assertTrue(logged.stream().anyMatch(line -> line.contains("takes an order: minecraft:wooden_hoe")), logged.toString());
        assertTrue(this.crafting.ordersTaken());
        // The hoe's materials are the crafter's food work, which the storehouse serves one starving short of the edge.
        final List<ai.epic.villagers.api.VillagerWish> materials = this.crafting.wishes(this.carpenter.actorId());
        assertTrue(!materials.isEmpty() && materials.stream().allMatch(wish -> this.crafting.foodWorkMaterial(this.carpenter.actorId(), wish)),
            materials.toString());
        assertTrue(!this.crafting.foodWorkMaterial(this.carpenter.actorId(), furnaceNeed()), "its own furnace need is no food work");
        this.crafting.stop();
        assertTrue(!this.crafting.ordersTaken(), "cleared with the state");
    }

    @Test
    void whileEveryCrafterIsAtTheEdgeOneResidentMakesTheHoeAndNothingElse() {
        // Sandwall: its one crafter at the edge; a farmer needs a hoe; the miner, not at the edge, stands in for the hoe alone.
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 30, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.extra.put(farmer.actorId(), List.of(toolNeed("minecraft:wooden_hoe")));
        this.extra.put(this.miner.actorId(), List.of(furnaceNeed()));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner, farmer);
        this.lists.tick(1L, capture);
        final boolean[] edge = {true};
        this.crafting.edge(actorId -> edge[0] && actorId.equals(this.carpenter.actorId()));
        assertTrue(VillagerCraftingRules.edgeHoeStandIn(this.miner, capture, actorId -> actorId.equals(this.carpenter.actorId())));
        assertFalse(VillagerCraftingRules.edgeHoeStandIn(farmer, capture, actorId -> actorId.equals(this.carpenter.actorId())),
            "one who does not farm comes first");
        final List<String> logged = this.logging(() -> this.stepHeld(capture));
        assertTrue(logged.stream().anyMatch(line -> line.contains("stands in for village village-a's hoe")), logged.toString());
        assertTrue(logged.stream().anyMatch(line -> line.startsWith("Crafter Resident" + this.miner.resident().identityName().replace("Resident", "")
            + " takes an order: minecraft:wooden_hoe")), logged.toString());
        assertTrue(logged.stream().noneMatch(line -> line.contains("takes an order: minecraft:furnace")), "the hoe and nothing else");

        // The crafter is off the edge again: the stand-in lets its order go.
        edge[0] = false;
        final List<String> after = this.logging(() -> this.stepHeld(capture));
        assertTrue(after.stream().anyMatch(line -> line.contains("it no longer crafts for its village")), after.toString());
        assertTrue(this.crafting.wishes(this.miner.actorId()).isEmpty());
    }

    @Test
    void anOrderWhoseCrafterFetchesItsMaterialIsNotDroppedAsStuck() {
        // Raymond: his hoe order's logs are on their way from the chest when its ten minutes run out.
        this.extra.put(this.miner.actorId(), List.of(toolNeed("minecraft:wooden_hoe")));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        this.step(capture);
        final List<VillagerWish> materials = this.crafting.wishes(this.carpenter.actorId());
        assertFalse(materials.isEmpty(), "it waits on its materials");
        final ItemKey log = materials.getFirst().accepted().getFirst();
        final ItemKey[] fetching = {log};
        this.crafting.fetching(actorId -> actorId.equals(this.carpenter.actorId()) ? java.util.Optional.ofNullable(fetching[0]) : java.util.Optional.empty());
        this.tick += VillagerCrafting.ORDER_STALE_TICKS;
        this.step(capture);
        assertFalse(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "on its way for the log: kept");

        fetching[0] = null;
        this.tick += VillagerCrafting.ORDER_STALE_TICKS;
        this.step(capture);
        assertTrue(this.crafting.wishes(this.carpenter.actorId()).isEmpty(), "ten more minutes with nothing coming: dropped");
    }

    @Test
    void aCrafterKeptFromItsCutShortOrderSaysOnceWhoDrivesIt() {
        this.extra.put(this.miner.actorId(), List.of(toolNeed("minecraft:wooden_hoe")));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        // Only an order whose step is under way is cut short; one that waits stands.
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_log", 3);
        this.step(capture);
        assertTrue(this.crafting.activeActorIds().contains(this.carpenter.actorId()), "its planks are being crafted");
        assertTrue(this.crafting.preempt(this.carpenter.actorId(), this.tick));
        this.crafting.drivenBy(actorId -> java.util.Optional.of("its way down from a perch"));
        final List<String> logged = this.logging(() -> {
            this.stepHeld(capture);
            this.stepHeld(capture);
        });
        assertEquals(1L, logged.stream().filter(line -> line.equals("Crafter " + this.carpenter.resident().identityName()
            + " waits to take its order for minecraft:wooden_hoe again: it is driven by its way down from a perch.")).count(), logged.toString());
    }

    @Test
    void anOrderThatCanMoveIsTakenBeforeOneThatCannot() {
        // The miner carries a pickaxe and the logs an axe takes; the furnace's cobblestone is nowhere.
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:oak_log", 8);
        this.extra.put(this.carpenter.actorId(), List.of(furnaceNeed()));
        this.extra.put(this.miner.actorId(), List.of(toolNeed("minecraft:wooden_axe")));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        final List<String> logged = this.logging(() -> this.step(capture));
        assertTrue(logged.stream().anyMatch(line -> line.contains("takes an order: minecraft:wooden_axe")), logged.toString());
        assertTrue(logged.stream().noneMatch(line -> line.contains("minecraft:furnace")), "the furnace waits for cobblestone, in nobody's hands");
    }

    @Test
    void aStuckOrderGivesWayOnceAnotherCanMoveAndAMovingOneIsKept() {
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.extra.put(this.carpenter.actorId(), List.of(furnaceNeed()));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        final List<String> logged = this.logging(() -> {
            this.step(capture);
            this.step(capture);
            // A need arises whose wood a neighbour carries: the furnace, its cobblestone nowhere, gives way.
            this.extra.put(this.miner.actorId(), List.of(toolNeed("minecraft:wooden_axe")));
            this.core.inventory.carry(this.miner.actorId(), "minecraft:oak_log", 8);
            this.tick += VillagerWishlists.REFRESH_TICKS;
            this.lists.tick(this.tick, capture);
            this.step(capture);
            this.step(capture);
        });
        assertTrue(logged.stream().anyMatch(line -> line.contains("its materials are not in the village, and those for minecraft:wooden_axe are")),
            logged.toString());
        assertTrue(logged.stream().anyMatch(line -> line.contains("takes an order: minecraft:wooden_axe")));
        // The furnace, set aside, is not taken again at once when the axe is made, but is once its rest is over.
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_axe", 1);
        final List<String> after = this.logging(() -> {
            for (int pass = 0; pass < 4; pass++) {
                this.step(capture);
            }
        });
        assertTrue(after.stream().noneMatch(line -> line.contains("takes an order: minecraft:furnace")), after.toString());
        // With the wood gone nothing else can move, so once its rest is over the furnace is the first of all again.
        this.core.inventory.carry(this.miner.actorId(), "minecraft:oak_log", 0);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_log", 0);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:oak_planks", 0);
        this.core.inventory.carry(this.carpenter.actorId(), "minecraft:stick", 0);
        this.tick += VillagerOrderChoice.NEED_SHELVED_TICKS + VillagerCrafting.AFTER_FAILURE_TICKS;
        final List<String> later = this.logging(() -> {
            this.step(capture);
            this.step(capture);
        });
        assertTrue(later.stream().anyMatch(line -> line.contains("takes an order: minecraft:furnace")), later.toString());
    }

    @Test
    void anOrderWhoseMaterialsAreAtHandIsNotDroppedForAnEarlierOneThatCannotMove() {
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 8);
        // One log, for the table the furnace is made at; a hoe takes two.
        this.core.inventory.carry(this.miner.actorId(), "minecraft:oak_log", 1);
        this.extra.put(this.carpenter.actorId(), List.of(furnaceNeed()));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.lists.tick(1L, capture);
        final List<String> logged = this.logging(() -> {
            this.step(capture);
            this.step(capture);
            // A hoe is needed, but the village has not the wood for it: the furnace, whose stone and log a neighbour carries, stays.
            this.extra.put(this.miner.actorId(), List.of(toolNeed("minecraft:wooden_hoe")));
            this.tick += VillagerWishlists.REFRESH_TICKS;
            this.lists.tick(this.tick, capture);
            this.step(capture);
            this.step(capture);
        });
        assertEquals(1L, logged.stream().filter(line -> line.contains("takes an order: minecraft:furnace")).count(), logged.toString());
        assertTrue(logged.stream().noneMatch(line -> line.contains("dropped")), logged.toString());
    }

    private static VillagerWish furnaceNeed() {
        return new VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(VillagerCrafting.FURNACE), 1, 0, "a smelter keeps a furnace for the village");
    }

    @Test
    void dualRoleForesterUsesTheActualTableAndIngredientsForHerShelteringGuardsFirstSword() {
        var forester = VillagerResidentViews.view(world,8,"forester",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        var guard = VillagerResidentViews.view(world,9,"guard",VillagerScheduleKind.DAY_GUARD,VillagerDailyPhase.SLEEPING,false);
        var capture = VillagerResidentViews.capture(1L,forester,guard);
        catalog.observe("village-a",world.world(),List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION,world.worldId(),20,64,0)),0L);
        blocks.put("20,64,0","minecraft:crafting_table");
        core.inventory.carry(forester.actorId(),"minecraft:bread",8);
        core.inventory.carry(forester.actorId(),"minecraft:oak_planks",2);
        core.inventory.carry(forester.actorId(),"minecraft:stick",1);
        crafting.standInBakers(Set.of(forester.actorId()));
        lists.tick(tick,capture);
        crafting.tick(tick,capture,Set.of(),Set.of(forester.actorId()));
        assertTrue(core.inventory.crafts.isEmpty());
        assertFalse(crafting.bakersOwed().contains(forester.actorId()),"a weapon order is not a bread handover");
        tick += VillagerCrafting.CHECK_PERIOD_TICKS;
        step(capture);
        assertEquals(1,core.inventory.crafts.size());
        var craft = core.inventory.crafts.getFirst();
        assertEquals("minecraft:wooden_sword",craft.recipe().value());
        assertTrue(craft.craftingTable().isPresent());
        core.inventory.completeCraft(Map.of("minecraft:oak_planks",-2,"minecraft:stick",-1,"minecraft:wooden_sword",1));
        step(capture);
        assertEquals(1,core.inventory.count(forester.actorId(),"minecraft:wooden_sword"));
        assertEquals(8,core.inventory.count(forester.actorId(),"minecraft:bread"));
        assertEquals(0,core.inventory.count(guard.actorId(),"minecraft:wooden_sword"));
    }

    @Test
    void aFarmersStandInBakesWhereNoBakerLives() {
        // The hungry miner needs food; the carpenter makes none of it until it stands in for the farmer.
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.carpenter, this.miner);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.lists.tick(1L, capture);
        final List<String> before = this.logging(() -> this.step(capture));
        assertTrue(before.stream().noneMatch(line -> line.contains("minecraft:bread")), before.toString());

        this.crafting.standInBakers(Set.of(this.carpenter.actorId()));
        final List<String> standingIn = this.logging(() -> {
            this.step(capture);
            this.step(capture);
        });
        assertTrue(standingIn.stream().anyMatch(line -> line.contains("takes an order: minecraft:bread")), standingIn.toString());

        // With a baker in the village the stand-in bakes nothing.
        final VillagerResidentView baker = VillagerResidentViews.view(
            this.world, 14, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture withBaker = VillagerResidentViews.capture(1L, this.carpenter, this.miner, baker);
        final List<String> beside = this.logging(() -> {
            this.crafting.preempt(this.carpenter.actorId(), this.tick);
            this.step(withBaker);
            this.step(withBaker);
        });
        assertTrue(beside.stream().noneMatch(line -> line.contains("Crafter " + this.carpenter.resident().identityName() + " takes an order: minecraft:bread")),
            beside.toString());
    }

    @Test
    void aBakerKeepsItsBreadWhenAFurnaceWaits() {
        final VillagerResidentView baker = VillagerResidentViews.view(
            this.world, 14, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, this.miner);
        this.lists.tick(1L, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(baker.actorId()).stream().anyMatch(wish -> wish.reason().contains("bread")),
            "the hungry miner's bread waits on wheat");
        this.extra.put(this.miner.actorId(), List.of(new VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            VillagerWishPurpose.BUILDING, List.of(VillagerCrafting.FURNACE), 1, 0, "a smelter keeps a furnace for the village")));
        this.lists.tick(1L + ai.epic.villagers.runtime.VillagerWishlists.REFRESH_TICKS, capture);
        this.step(capture);
        assertTrue(this.crafting.wishes(baker.actorId()).stream().anyMatch(wish -> wish.reason().contains("bread")),
            "a baker never drops its bread for a furnace");
    }
}
