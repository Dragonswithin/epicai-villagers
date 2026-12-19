package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.inventory.ContainerSlotRole;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.RecipeKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.role.VillagerCraftingRecipes;
import ai.epic.villagers.role.VillagerSmeltingRecipes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerSmelting}: a blacksmith takes a builder's need for glass, wishes for
 * the sand and fuel it lacks, then puts the sand in the furnace's input slot and coal in its fuel
 * slot, takes the glass out once it has cooked, and drops the order once it carries it; a village
 * with no furnace by its workstation keeps needing one with no order; and a preempted smelter's
 * furnace placement and input transfer are cancelled at once, while an input transfer Core is
 * already committing keeps the smelter driven with no further step until
 * {@link VillagerSmelting#STEP_TIMEOUT_TICKS} passes; a preempted smelter whose batch is in the furnace keeps its order, finishes its fuel
 * transfer, takes no step while busy and takes the output once free; and a smelter without an
 * order is not preempted. Also a stand-in, which smelts only its own iron and charcoal and keeps a furnace from
 * its first order on, and a smith's stock order: raw iron no order needs is smelted until the chests hold
 * {@link VillagerSmelting#INGOT_STOCK} ingots, and the ingots are put into a storage chest. And what another batch
 * left in the furnace is taken out before an order's input goes in. Cooking tests cover an emerging
 * food emergency, original chest and furnace approaches, committed partial batches and ordinary meal withdrawals.
 * Durable orders can use another furnace while an earlier candidate holds someone else's raw input or output.
 * Stock decisions observe each resident's current wishes and leave ingots available for a resident who needs them.
 */
final class VillagerSmeltingTest {
    private static final ItemKey GLASS = new ItemKey("minecraft:glass");
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView smith = VillagerResidentViews.view(
        this.world, 10, "blacksmith", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView builder = VillagerResidentViews.view(
        this.world, 12, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
    );
    private final List<VillagerWish> smithWishes = new ArrayList<>();
    private final List<ActorId> wishlistReads = new ArrayList<>();
    private final List<VillagerWish> builderWishes = new ArrayList<>(List.of(new VillagerWish(
        VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(GLASS), 2, 0, "a builder needs minecraft:glass to repair the village"
    )));
    private final java.util.Set<Integer> furnaceColumns = new java.util.HashSet<>(java.util.Set.of(21));
    private final VillagerSmelting smelting = new VillagerSmelting(
        this.core.inventory, this.core.worldActions, this.core.capabilities, this.core.workOutcomes(), this.catalog,
        new VillagerWorkstationBlocks(new VillagerWorkstationBlocks.Cells() {
            @Override
            public Optional<String> key(final World cellWorld, final int x, final int y, final int z) {
                return Optional.of(furnaceColumns.contains(x) && y == 64 && z == 0 ? "minecraft:furnace" : "minecraft:air");
            }

            @Override
            public boolean solid(final World cellWorld, final int x, final int y, final int z) {
                return y < 64;
            }
        }, VillagerWorkstationBlocks.FURNACE),
        actorId -> {
            this.wishlistReads.add(actorId);
            return ApiResult.success(actorId.equals(this.builder.actorId()) ? List.copyOf(this.builderWishes)
                : actorId.equals(this.smith.actorId()) ? List.copyOf(this.smithWishes) : List.of());
        },
        actorId -> { }, Instant::now, Logger.getLogger("test")
    );
    private final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.smith, this.builder);
    private long tick = 1L;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void suppliesItsOwnTorchOrderWithCharcoalBeforeAnUnfundedStoneOrder(final boolean lateWish) {
        final var torch = new ItemKey("minecraft:torch");
        final var stick = new ItemKey("minecraft:stick");
        final var charcoal = new ItemKey("minecraft:charcoal");
        final var recipes = VillagerCraftingRecipes.plan(torch, 4, Map.of(stick, 1), false);
        final var materials = VillagerCrafting.materialWishes(torch,
            assertInstanceOf(VillagerCraftingRecipes.Gather.class, recipes));
        this.builderWishes.clear();
        this.builderWishes.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(new ItemKey("minecraft:stone")), 1, 0, "a builder needs stone"));
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:spruce_log", 1);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:spruce_planks", 1);
        if (lateWish) {
            this.step();
            assertTrue(this.core.inventory.transfers.isEmpty());
            assertTrue(this.smelting.wishes(this.smith.actorId()).stream()
                .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:cobblestone"))));
        }
        this.smithWishes.addAll(materials);
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:spruce_log", 1, ContainerSlotRole.INPUT);
        this.core.inventory.completeTransfer();
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:spruce_planks", 1, ContainerSlotRole.FUEL);
        this.core.inventory.completeTransfer();
        this.step();
        this.tick += VillagerSmeltingRecipes.TICKS_PER_ITEM;
        this.step();
        this.expectTransfer(ContainerTransferDirection.WITHDRAW, charcoal.value(), 1, ContainerSlotRole.OUTPUT);
        this.core.inventory.completeTransfer();
        assertEquals(1, this.core.inventory.count(this.smith.actorId(), charcoal.value()));
        assertEquals(new VillagerCraftingRecipes.Craft(
            new RecipeKey("minecraft:torch"), 1, false),
            VillagerCraftingRecipes.plan(torch, 4, Map.of(stick, 1, charcoal, 1), false));
    }

    @Test
    void anOrderThatOnlyWaitsForItsInputStandsWhenAnotherOwnerTakesItsSmelter() {
        // Live 2026-11-30 on the test server: 17 stone and beef orders "cut short: another owner has the smelter" in two hours, and
        // 2 of 36 smelting orders made. An order with no step under way stands, as a charcoal order already did.
        this.builderWishes.clear();
        this.builderWishes.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(new ItemKey("minecraft:stone")), 1, 0, "a builder needs stone"));
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.step();
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:cobblestone"))), "the stone order is taken and waits for cobblestone");
        assertTrue(!this.smelting.preempt(this.smith.actorId(), this.tick), "a waiting stone order is not ended by another owner");
        this.stepHeld();
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:cobblestone"))), "and still asks for its cobblestone while the smith is held");
    }

    @Test
    void charcoalWhoseReceiverNoLongerWishesForItIsFinishedForTheChests() {
        // Live 2026-11-29 on the test server, Stonefield: 36 charcoal orders dropped in two days as the torch order moved on.
        final var charcoal = new ItemKey("minecraft:charcoal");
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 24, 64, 0)
        ), 0L);
        this.builderWishes.clear();
        this.builderWishes.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(new ItemKey("minecraft:coal"), charcoal), 1, 0, "a crafter needs coal to make minecraft:torch"));
        this.step();
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream().anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:spruce_log"))),
            "the charcoal order is taken and waits for a log");

        this.builderWishes.clear();
        this.step();
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream().anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:spruce_log"))),
            "the order stands though nobody wishes for the charcoal now");
        // Live 2026-11-29 on the test server: the chest trip for its log, and each trade or talk, cut the waiting order short.
        assertTrue(!this.smelting.preempt(this.smith.actorId(), this.tick), "a waiting charcoal order is not ended by another owner");
        this.stepHeld();
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream().anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:spruce_log"))),
            "and still asks for its log while the smith is held");
        this.core.inventory.carry(this.smith.actorId(), "minecraft:spruce_log", 1);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:spruce_planks", 1);
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:spruce_log", 1, ContainerSlotRole.INPUT);
        this.core.inventory.completeTransfer();
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:spruce_planks", 1, ContainerSlotRole.FUEL);
        this.core.inventory.completeTransfer();
        this.step();
        this.tick += VillagerSmeltingRecipes.TICKS_PER_ITEM;
        this.step();
        this.expectTransfer(ContainerTransferDirection.WITHDRAW, charcoal.value(), 1, ContainerSlotRole.OUTPUT);
        this.core.inventory.completeTransfer();
        assertEquals(1, this.core.inventory.count(this.smith.actorId(), charcoal.value()), "the charcoal is made all the same");
        this.step();
        this.step();
        final var stored = this.core.inventory.transfers.getLast();
        assertEquals(ContainerTransferDirection.DEPOSIT, stored.direction());
        assertEquals(charcoal, stored.item());
        assertEquals(24.5D, stored.container().x(), "into the storage chest");
    }

    @Test
    void charcoalFinishedForTheChestsReservesItsFurnaceAsAStockOrder(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        // Live 2026-11-29 on the test server: with saved furnace orders on, the batch refused charcoal bound for a chest, and the
        // refusal left the host's tick 187 times in a two-hour window; that charcoal was never made.
        final var charcoal = new ItemKey("minecraft:charcoal");
        try (var db = ai.epic.villagers.storage.VillagerDatabase.open(folder.resolve("charcoal.db"))) {
            this.catalog.observe("village-a", this.world.world(), List.of(
                new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0),
                new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 24, 64, 0)
            ), 0L);
            this.builderWishes.clear();
            this.builderWishes.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
                List.of(new ItemKey("minecraft:coal"), charcoal), 1, 0, "a crafter needs coal to make minecraft:torch"));
            final var journal = new VillagerCookingJournal(db);
            this.smelting.durableCooking(journal);
            this.step();
            this.builderWishes.clear();
            this.step();
            this.core.inventory.carry(this.smith.actorId(), "minecraft:spruce_log", 1);
            this.core.inventory.carry(this.smith.actorId(), "minecraft:spruce_planks", 1);
            this.step();
            assertEquals(1, journal.active().size(), "the furnace is reserved for the charcoal nobody wishes for now");
            final var batch = journal.active().getFirst().plan();
            assertEquals(VillagerCookingBatch.Destination.MATERIAL_STOCK, batch.destination());
            assertEquals(charcoal, batch.cooked());
            assertEquals(new ItemKey("minecraft:spruce_log"), batch.raw());
            assertEquals(1, batch.requested());
            assertEquals(24, batch.storage().x(), "bound for the storage chest");
            assertTrue(batch.recipient().isEmpty());
            this.smelting.stop();
        }
    }

    @Test
    void requestsAStockedLogForCharcoalWhileAnUnfundedStoneOrderWaits() {
        final var coal = new ItemKey("minecraft:coal");
        final var charcoal = new ItemKey("minecraft:charcoal");
        final var log = new ItemKey("minecraft:spruce_log");
        this.builderWishes.clear();
        this.builderWishes.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(new ItemKey("minecraft:stone")), 1, 0, "a builder needs stone"));
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:spruce_planks", 1);
        this.step();
        this.smithWishes.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(coal, charcoal), 1, 0, "a crafter needs fuel for torches"));
        this.smelting.stock((view, item) -> Integer.MAX_VALUE);
        this.step();
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:cobblestone"))));
        this.smelting.availableInput((view, items) -> items.contains(log));

        this.step();
        assertTrue(this.core.inventory.transfers.isEmpty(), "stock must arrive before the furnace can take it");
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(log) && wish.missing() == 1));
        this.core.inventory.carry(this.smith.actorId(), log.value(), 1);
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, log.value(), 1, ContainerSlotRole.INPUT);
    }

    @Test
    void smeltsGlassFromSandAtTheVillageFurnace() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.step();
        assertEquals(Set.of(List.of(new ItemKey("minecraft:sand"), new ItemKey("minecraft:red_sand")), VillagerSmeltingRecipes.fuels()),
            Set.copyOf(this.smelting.wishes(this.smith.actorId()).stream().map(VillagerWish::accepted).toList()));

        this.core.inventory.carry(this.smith.actorId(), "minecraft:sand", 2);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:coal", 1);
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:sand", 2, ContainerSlotRole.INPUT);
        this.core.inventory.completeTransfer();
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:coal", 1, ContainerSlotRole.FUEL);
        this.core.inventory.completeTransfer();
        this.step();
        final int transfers = this.core.inventory.transfers.size();
        this.step();
        assertEquals(transfers, this.core.inventory.transfers.size(), "the glass is still cooking");

        this.tick += 2 * VillagerSmeltingRecipes.TICKS_PER_ITEM;
        this.step();
        this.expectTransfer(ContainerTransferDirection.WITHDRAW, "minecraft:glass", 2, ContainerSlotRole.OUTPUT);
        this.core.inventory.completeTransfer();
        this.step();
        this.step();
        assertTrue(this.smelting.activeActorIds().isEmpty());
        assertTrue(this.smelting.wishes(this.smith.actorId()).isEmpty());
        assertEquals(transfers + 1, this.core.inventory.transfers.size(), "the smith carries the glass, so nothing more is smelted");
    }

    @Test
    void whatAnotherBatchLeftInTheFurnaceIsTakenOutFirst() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        final java.util.Map<ContainerSlotRole, java.util.Map.Entry<ItemKey, Integer>> left = new java.util.EnumMap<>(ContainerSlotRole.class);
        left.put(ContainerSlotRole.INPUT, java.util.Map.entry(new ItemKey("minecraft:oak_log"), 3));
        left.put(ContainerSlotRole.FUEL, java.util.Map.entry(new ItemKey("minecraft:coal"), 5));
        this.smelting.furnaceSlots((slotWorld, x, y, z) -> left);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:sand", 2);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:coal", 1);
        this.step();
        this.step();
        this.expectTransfer(ContainerTransferDirection.WITHDRAW, "minecraft:oak_log", 3, ContainerSlotRole.INPUT);
        left.remove(ContainerSlotRole.INPUT);
        this.core.inventory.completeTransfer();
        this.step();
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:sand", 2, ContainerSlotRole.INPUT);
        assertEquals(2, this.core.inventory.transfers.size(), "coal left in the fuel slot is the fuel this order burns and stays");
    }

    @Test
    void aVillageWithoutAFurnaceKeepsNeedingOneWithNoOrder() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 40, 64, 0)
        ), 0L);
        this.builderWishes.clear();
        this.step();
        assertEquals(List.of(List.of(new ItemKey("minecraft:furnace"))),
            this.smelting.wishes(this.smith.actorId()).stream().map(VillagerWish::accepted).toList(),
            "no order, yet a furnace is needed: none stands by the workstation at 40,64,0");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"iron", "copper"})
    void aStandInSmeltsItsOwnToolOrBucketIngots(final String metal) {
        final VillagerResidentView miner = VillagerResidentViews.view(
            this.world, 14, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final ItemKey ingot = new ItemKey("minecraft:" + metal + "_ingot");
        final List<VillagerWish> minerWishes = new ArrayList<>(List.of(new VillagerWish(
            VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(GLASS), 2, 0, "glass"
        )));
        final VillagerSmelting standIn = new VillagerSmelting(
            this.core.inventory, this.core.worldActions, this.core.capabilities, this.core.workOutcomes(), this.catalog,
            new VillagerWorkstationBlocks(new VillagerWorkstationBlocks.Cells() {
                @Override
                public Optional<String> key(final World cellWorld, final int x, final int y, final int z) {
                    return Optional.of("minecraft:air");
                }

                @Override
                public boolean solid(final World cellWorld, final int x, final int y, final int z) {
                    return y < 64;
                }
            }, VillagerWorkstationBlocks.FURNACE),
            actorId -> ApiResult.success(actorId.equals(miner.actorId()) ? List.copyOf(minerWishes) : List.of()),
            actorId -> { }, Instant::now, Logger.getLogger("test")
        );
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        final VillagerResidentCapture village = VillagerResidentViews.capture(1L, miner, this.builder);
        standIn.tick(1L, village, Set.of(), Set.of());
        assertTrue(standIn.wishes(miner.actorId()).isEmpty(), "glass takes a smith, and without an order no furnace is asked for");

        // Two ingots carried toward three for a tool or bucket are not a finished order: the stand-in is its own receiver.
        minerWishes.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL, List.of(ingot), 3, 2, "a crafter needs ingots"));
        this.core.inventory.carry(miner.actorId(), "minecraft:" + metal + "_ingot", 2);
        standIn.tick(1L + VillagerSmelting.CHECK_PERIOD_TICKS, village, Set.of(), Set.of());
        final List<List<ItemKey>> wished = standIn.wishes(miner.actorId()).stream().map(VillagerWish::accepted).toList();
        assertTrue(wished.contains(List.of(new ItemKey("minecraft:raw_" + metal))), "raw ore for the ingot still missing: " + wished);
        standIn.tick(1L + 2 * VillagerSmelting.CHECK_PERIOD_TICKS, village, Set.of(), Set.of());
        assertTrue(standIn.wishes(miner.actorId()).stream().anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:furnace"))),
            "with an order taken the stand-in keeps its village a furnace");
    }

    @Test
    void stockOrdersReadEachNeighbourOnceAndRespectTheirCurrentNeedAtTheNextDecision() {
        final ItemKey ingot = new ItemKey("minecraft:iron_ingot");
        final List<ItemKey> accepted = List.of(new ItemKey("minecraft:bucket"), ingot);
        final List<ActorId> neighbours = List.of(this.smith.actorId(), this.builder.actorId()).stream()
            .sorted(java.util.Comparator.comparing(ActorId::toString)).toList();
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 24, 64, 0)), 0L);
        this.builderWishes.clear();
        this.smelting.stock((view, item) -> 0);
        this.step();
        assertEquals(neighbours, this.wishlistReads, "an idle smith checks all original residents once");
        assertTrue(this.core.inventory.transfers.isEmpty());

        this.core.inventory.carry(this.smith.actorId(), ingot.value(), 1);
        this.builderWishes.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL, accepted, 1, 0, "bucket or iron"));
        this.wishlistReads.clear();
        this.step();
        assertEquals(neighbours, this.wishlistReads);
        assertTrue(this.core.inventory.transfers.isEmpty(), "the carried ingot is needed by a neighbour");

        this.builderWishes.set(0, new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.TOOL, accepted, 1, 0, "spare materials"));
        this.wishlistReads.clear();
        this.step();
        assertEquals(neighbours, this.wishlistReads);
        assertEquals(1, this.core.inventory.transfers.size());
        final var deposit = this.core.inventory.transfers.getFirst();
        assertEquals(ContainerTransferDirection.DEPOSIT, deposit.direction());
        assertEquals(ingot, deposit.item());
        assertEquals(1, deposit.amount());
        assertEquals(24.5D, deposit.container().x());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"iron", "copper"})
    void aSmithSmeltsUnneededOreUpToTheVillageStockTarget(final String metal) {
        final String ore = "minecraft:raw_" + metal;
        final String ingot = "minecraft:" + metal + "_ingot";
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 24, 64, 0)
        ), 0L);
        this.builderWishes.clear();
        final boolean testingIron = metal.equals("iron");
        final String otherMetal = testingIron ? "copper" : "iron";
        final String otherIngot = "minecraft:" + otherMetal + "_ingot";
        final java.util.Map<String, Integer> chests = new java.util.HashMap<>(java.util.Map.of(
            ore, 4, ingot, 7, "minecraft:raw_" + otherMetal, 4, otherIngot, testingIron ? 7 : 9));
        this.smelting.stock((view, item) -> chests.getOrDefault(item.value(), 0));
        this.step();
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream().anyMatch(wish -> wish.accepted().equals(List.of(new ItemKey(ore)))
            && wish.wanted() == 2), "two ingots are lacking of the nine kept, so two raw ore are asked for: " + this.smelting.wishes(this.smith.actorId()));

        this.core.inventory.carry(this.smith.actorId(), ore, 2);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:coal", 1);
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, ore, 2, ContainerSlotRole.INPUT);
        this.core.inventory.completeTransfer();
        this.step();
        this.core.inventory.completeTransfer();
        this.step();
        this.tick += 2 * VillagerSmeltingRecipes.TICKS_PER_ITEM;
        this.step();
        this.expectTransfer(ContainerTransferDirection.WITHDRAW, ingot, 2, ContainerSlotRole.OUTPUT);
        this.core.inventory.completeTransfer();
        this.step();
        this.step();
        final var stored = this.core.inventory.transfers.getLast();
        assertEquals(ContainerTransferDirection.DEPOSIT, stored.direction());
        assertEquals(new ItemKey(ingot), stored.item());
        assertEquals(24.5D, stored.container().x(), "into the storage chest, not the furnace");
        this.core.inventory.completeTransfer();
        chests.put(ingot, 9);
        chests.put(otherIngot, 9);
        chests.put(ore, 2);
        final int transfers = this.core.inventory.transfers.size();
        this.step();
        this.step();
        assertEquals(transfers, this.core.inventory.transfers.size(), "nine ingots are kept; the ore left is not smelted");
        assertTrue(this.smelting.activeActorIds().isEmpty());
    }

    @Test
    void rawMeatInTheChestsIsCookedOnlyWhileNobodyIsAtTheEdge() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 24, 64, 0)
        ), 0L);
        final java.util.Map<String, Integer> chests = new java.util.HashMap<>(java.util.Map.of("minecraft:beef", 5, "minecraft:coal", 2));
        final boolean[] atTheEdge = {true};
        this.builderWishes.clear();
        this.smelting.cooking((view, item) -> chests.getOrDefault(item.value(), 0), village -> !atTheEdge[0]);
        this.step();
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream().noneMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:beef"))),
            "someone is at the edge: the meat is theirs, raw");

        atTheEdge[0] = false;
        this.tick += VillagerSmelting.AFTER_FAILURE_TICKS;
        this.step();
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream().anyMatch(wish -> wish.accepted().equals(List.of(new ItemKey("minecraft:beef")))
            && wish.wanted() == 5), "it asks for the five beef to cook: " + this.smelting.wishes(this.smith.actorId()));

        this.core.inventory.carry(this.smith.actorId(), "minecraft:beef", 5);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:coal", 1);
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:beef", 5, ContainerSlotRole.INPUT);
        this.core.inventory.completeTransfer();
        this.step();
        this.core.inventory.completeTransfer();
        this.step();
        this.tick += 5 * VillagerSmeltingRecipes.TICKS_PER_ITEM;
        this.step();
        this.expectTransfer(ContainerTransferDirection.WITHDRAW, "minecraft:cooked_beef", 5, ContainerSlotRole.OUTPUT);
        this.core.inventory.completeTransfer();
        this.step();
        this.step();
        final var stored = this.core.inventory.transfers.getLast();
        assertEquals(ContainerTransferDirection.DEPOSIT, stored.direction());
        assertEquals(new ItemKey("minecraft:cooked_beef"), stored.item());
        assertEquals(5, stored.amount());
        assertEquals(24.5D, stored.container().x(), "into the storage chest");
    }

    private final java.util.concurrent.atomic.AtomicBoolean cookingSafe = new java.util.concurrent.atomic.AtomicBoolean(true);

    private void villageWithSurplusFish() {
        this.builderWishes.clear();
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 24, 64, 0)
        ), 0L);
        final var cod = new ItemKey("minecraft:cod");
        this.smelting.cooking((view, item) -> {
            final var held = this.core.inventory.snapshot(view.actorId()).value().orElseThrow().aggregateCounts();
            return item.equals(cod) ? Math.max(0, 5 - held.getOrDefault(cod, 0)) : 0;
        }, village -> this.cookingSafe.get());
        this.core.inventory.carry(this.smith.actorId(), "minecraft:coal", 1);
    }

    @Test
    void hungerReleasesAnExistingCookingWishBeforeAnyMoreRawFoodIsTaken() {
        this.villageWithSurplusFish();
        this.step();
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream()
            .anyMatch(wish -> wish.preferred().equals(new ItemKey("minecraft:cod"))));
        this.cookingSafe.set(false);
        assertTrue(this.smelting.wishes(this.smith.actorId()).isEmpty(), "the next store or gift lookup sees the emergency");
        this.core.inventory.carry(this.smith.actorId(), "minecraft:cod", 5);
        this.step();
        assertTrue(this.core.inventory.transfers.isEmpty(), "the cook leaves the fish available");
        this.cookingSafe.set(true);
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:cod", 5, ContainerSlotRole.INPUT);
    }

    @Test
    void hungerStopsTheOriginalApproachToTheFurnaceBeforeItTakesTheFish() {
        this.villageWithSurplusFish();
        this.core.inventory.carry(this.smith.actorId(), "minecraft:cod", 5);
        this.step();
        this.cookingSafe.set(false);
        this.step();
        assertEquals(1, this.core.inventory.cancelled.size());
        assertTrue(this.smelting.activeActorIds().isEmpty());
        this.step();
        assertEquals(1, this.core.inventory.transfers.size());
        assertEquals(5, this.core.inventory.snapshot(this.smith.actorId()).value().orElseThrow().aggregateCounts().get(new ItemKey("minecraft:cod")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void hungerStopsTheCookingIngredientChestTripAndPreservesAPersonalMealTrip(final boolean forCooking) {
        this.villageWithSurplusFish();
        this.step();
        final var cod = new ItemKey("minecraft:cod");
        final var meal = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.FOOD, List.of(cod), 5, 0, "food to eat");
        final var store = new VillagerStorehouse(this.core.inventory, this.core.workOutcomes(), this.catalog,
            (world, x, y, z) -> java.util.Map.of(cod, 5),
            actor -> ApiResult.success(forCooking ? this.smelting.wishes(actor) : List.of(meal)), actor -> {}, Logger.getLogger("test"));
        store.onWithdrawalStarted(this.smelting::ingredientFetch);
        store.tick(this.tick, this.capture, Set.of(), Set.of(this.builder.actorId()));
        final var pickup = this.core.inventory.transfers.getLast();
        assertEquals(ContainerTransferDirection.WITHDRAW, pickup.direction());
        assertEquals(cod, pickup.item());
        assertEquals(5, pickup.amount());
        this.cookingSafe.set(false);
        this.step();
        assertEquals(forCooking ? Set.of() : Set.of(this.smith.actorId()), store.activeActorIds());
        assertEquals(forCooking ? 1 : 0, this.core.inventory.cancelled.size());
    }

    @Test
    void anInputAlreadyCommittingFeedsOnlyItsOriginalBatchWhenHungerArrives() {
        this.villageWithSurplusFish();
        this.core.inventory.carry(this.smith.actorId(), "minecraft:cod", 5);
        this.step();
        this.core.inventory.committing = true;
        this.cookingSafe.set(false);
        this.step();
        assertEquals(Set.of(this.smith.actorId()), this.smelting.activeActorIds());
        assertEquals(1, this.core.inventory.transfers.size());
        this.core.inventory.completeTransfer(2);
        this.core.inventory.committing = false;
        this.core.inventory.transferStatusUnavailable = true;
        this.step();
        assertEquals(1, this.core.inventory.transfers.size(), "the completed event alone does not state the moved amount");
        assertEquals(Set.of(this.smith.actorId()), this.smelting.activeActorIds());
        this.core.inventory.transferStatusUnavailable = false;
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:coal", 1, ContainerSlotRole.FUEL);
        this.core.inventory.completeTransfer();
        this.step();
        this.tick += 2 * VillagerSmeltingRecipes.TICKS_PER_ITEM;
        this.step();
        this.expectTransfer(ContainerTransferDirection.WITHDRAW, "minecraft:cooked_cod", 2, ContainerSlotRole.OUTPUT);
        this.core.inventory.completeTransfer();
        this.step();
        final var deposited = this.core.inventory.transfers.getLast();
        assertEquals(ContainerTransferDirection.DEPOSIT, deposited.direction());
        assertEquals(new ItemKey("minecraft:cooked_cod"), deposited.item());
        assertEquals(2, deposited.amount());
        assertEquals(24.5D, deposited.container().x());
        this.core.inventory.completeTransfer();
        this.step();
        assertEquals(4, this.core.inventory.transfers.size());
    }

    @Test
    void aNewlySurveyedFurnaceCannotReceiveFuelForAnAlreadyLoadedFoodOrder() {
        this.villageWithSurplusFish();
        this.core.inventory.carry(this.smith.actorId(), "minecraft:cod", 5);
        this.step();
        assertEquals(21.5D,this.core.inventory.transfers.getLast().container().x());
        this.core.inventory.completeTransfer();
        this.furnaceColumns.add(19);
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT,"minecraft:coal",1,ContainerSlotRole.FUEL);
        assertEquals(21.5D,this.core.inventory.transfers.getLast().container().x(),"the same original furnace receives the fuel");
        this.core.inventory.completeTransfer();
        this.step();
        this.furnaceColumns.remove(21);
        this.tick += 5 * VillagerSmeltingRecipes.TICKS_PER_ITEM;
        this.step();
        assertEquals(2,this.core.inventory.transfers.size(),"an identical output in a different furnace is not this cook's");
    }

    @Test
    void normalCookingReservesItsOriginalCharacterBodyFurnaceAndFoodChestBeforeAnyPhysicalIntake(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        try (var db = ai.epic.villagers.storage.VillagerDatabase.open(folder.resolve("village.db"))) {
            var journal = new VillagerCookingJournal(db);
            this.smelting.durableCooking(journal);
            this.villageWithSurplusFish();
            this.core.inventory.carry(this.smith.actorId(),"minecraft:cod",5);
            this.step();
            var order = journal.active().getFirst();
            assertTrue(order.plan().matches(this.smith));
            assertEquals(this.smith.resident().identityId(),order.plan().character());
            assertEquals(new ai.epic.core.api.world.BlockCoordinate(21,64,0),order.plan().furnace());
            assertEquals(new ai.epic.core.api.world.BlockCoordinate(24,64,0),order.plan().storage());
            assertEquals(5,order.plan().requested());
            assertTrue(this.core.inventory.transfers.isEmpty(),"normal cooking never calls an unguarded physical input");
            this.smelting.stop();
        }
    }

    @Test
    void aCookReservesTheFirstFreeFurnaceWithoutClearingOtherPeoplesSlots(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        this.villageWithSurplusFish();
        this.furnaceColumns.addAll(Set.of(18, 19));
        this.core.inventory.carry(this.smith.actorId(), "minecraft:cod", 5);
        this.smelting.furnaceSlots((w, x, y, z) -> switch (x) {
            case 18 -> Map.of(ContainerSlotRole.INPUT, Map.entry(new ItemKey("minecraft:cod"), 2));
            case 19 -> Map.of(ContainerSlotRole.OUTPUT, Map.entry(new ItemKey("minecraft:cooked_cod"), 3));
            default -> Map.of(ContainerSlotRole.FUEL, Map.entry(new ItemKey("minecraft:coal"), 1));
        });
        try (var db = ai.epic.villagers.storage.VillagerDatabase.open(folder.resolve("village.db"))) {
            final var journal = new VillagerCookingJournal(db);
            this.smelting.durableCooking(journal);
            this.step();
            assertEquals(1, journal.active().size(), "the third actual furnace has a free input and output");
            final var original = journal.active().getFirst().plan();
            assertEquals(new ai.epic.core.api.world.BlockCoordinate(21, 64, 0), original.furnace());
            assertEquals(VillagerCookingBatch.Destination.FOOD_STOCK, original.destination());
            assertEquals(5, original.requested());
            assertTrue(this.core.inventory.transfers.isEmpty(), "the occupied slots were left in place");
        }
    }

    @Test
    void aCookingWishWaitsForUsableSlotsAndChecksThemAgainWhenItsFishArrives(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        this.villageWithSurplusFish();
        this.furnaceColumns.add(19);
        final var blocked = new java.util.HashSet<>(this.furnaceColumns);
        final var cod = new ItemKey("minecraft:cod");
        this.smelting.furnaceSlots((w, x, y, z) -> blocked.contains(x)
            ? Map.of(ContainerSlotRole.INPUT, Map.entry(cod, 1)) : Map.of());
        try (var db = ai.epic.villagers.storage.VillagerDatabase.open(folder.resolve("village.db"))) {
            final var journal = new VillagerCookingJournal(db);
            this.smelting.durableCooking(journal);
            this.step();
            assertTrue(this.smelting.wishes(this.smith.actorId()).isEmpty(), "occupied furnaces cannot start a food fetch");
            blocked.remove(19);
            this.step();
            assertTrue(this.smelting.wishes(this.smith.actorId()).stream().anyMatch(wish -> wish.preferred().equals(cod)));
            assertTrue(journal.active().isEmpty());
            this.core.inventory.carry(this.smith.actorId(), cod.value(), 5);
            blocked.add(19);
            this.step();
            assertTrue(journal.active().isEmpty(), "the former candidate acquired another batch");
            blocked.remove(21);
            this.step();
            assertEquals(1, journal.active().size());
            assertEquals(new ai.epic.core.api.world.BlockCoordinate(21, 64, 0), journal.active().getFirst().plan().furnace());
            assertTrue(this.core.inventory.transfers.isEmpty());
        }
    }

    @Test
    void aSmithsOwnMissingIronForABucketBindsItsRecipientAndOriginalRealOreRecipeWithoutAStockChest(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        try (var db = ai.epic.villagers.storage.VillagerDatabase.open(folder.resolve("smith.db"))) {
            this.builderWishes.clear();
            var iron = new ItemKey("minecraft:iron_ingot");
            this.smithWishes.add(new VillagerWish(VillagerWishKind.NEED,VillagerWishPurpose.BUILDING,List.of(iron),3,1,"iron for a bucket"));
            this.furnaceColumns.add(19);
            this.smelting.furnaceSlots((w, x, y, z) -> x == 19
                ? Map.of(ContainerSlotRole.OUTPUT, Map.entry(iron, 2)) : Map.of());
            this.catalog.observe("village-a",this.world.world(),List.of(
                new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION,this.world.worldId(),20,64,0)),0);
            this.core.inventory.carry(this.smith.actorId(),iron.value(),1);
            this.core.inventory.carry(this.smith.actorId(),"minecraft:raw_iron",2);
            this.core.inventory.carry(this.smith.actorId(),"minecraft:coal",1);
            var journal = new VillagerCookingJournal(db);
            this.smelting.durableCooking(journal);
            this.step();
            var batch = journal.active().getFirst().plan();
            assertEquals(VillagerCookingBatch.Destination.SELF,batch.destination());
            assertEquals(new ai.epic.core.api.world.BlockCoordinate(21, 64, 0), batch.furnace());
            assertEquals(2,batch.requested());
            assertEquals(this.smith.resident().identityId(),batch.character());
            assertTrue(batch.chest().isEmpty());
            assertEquals("minecraft:iron_ingot_from_smelting_raw_iron",batch.input().furnaceBatch().orElseThrow().recipeKey());
            assertTrue(this.core.inventory.transfers.isEmpty());
            this.smelting.stop();
        }
    }

    @Test
    void aBuildersGlassOrderPersistsTheOriginalReceiverWithoutUsingAStockChest(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        try (var db = ai.epic.villagers.storage.VillagerDatabase.open(folder.resolve("repair.db"))) {
            this.catalog.observe("village-a",this.world.world(),List.of(
                new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION,this.world.worldId(),20,64,0)),0);
            this.core.inventory.carry(this.smith.actorId(),"minecraft:sand",2);
            this.core.inventory.carry(this.smith.actorId(),"minecraft:coal",1);
            var journal = new VillagerCookingJournal(db);
            this.smelting.durableCooking(journal);
            this.smelting.directedHandovers(this.core.navigation,(giver,receiver) -> true);
            this.step();
            var original = journal.active().getFirst().plan();
            assertEquals(VillagerCookingBatch.Destination.NEIGHBOUR,original.destination());
            assertEquals(VillagerCookingBatch.Recipient.of(this.builder),original.recipient());
            assertEquals(VillagerWishPurpose.BUILDING,original.purpose());
            assertEquals(GLASS,original.cooked());
            assertEquals(2,original.requested());
            assertTrue(original.chest().isEmpty());
            assertTrue(this.core.inventory.transfers.isEmpty());
            this.smelting.stop();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"iron", "copper"})
    void aNineIngotStockOrderKeepsTheOriginalFurnaceRecipeAndVillageChest(
            String metal, @org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        final var ore = new ItemKey("minecraft:raw_" + metal);
        final var ingot = new ItemKey("minecraft:" + metal + "_ingot");
        try (var db = ai.epic.villagers.storage.VillagerDatabase.open(folder.resolve("stock.db"))) {
            this.builderWishes.clear();
            this.catalog.observe("village-a",this.world.world(),List.of(
                new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION,this.world.worldId(),20,64,0),
                new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE,this.world.worldId(),24,64,0)),0);
            this.smelting.stock((view,item) -> 0);
            this.core.inventory.carry(this.smith.actorId(), ore.value(), 9);
            this.core.inventory.carry(this.smith.actorId(),"minecraft:coal",2);
            var journal = new VillagerCookingJournal(db);
            this.smelting.durableCooking(journal);
            this.step();
            var batch = journal.active().getFirst().plan();
            assertEquals(VillagerCookingBatch.Destination.MATERIAL_STOCK,batch.destination());
            assertEquals(9,batch.requested());
            assertEquals(21, batch.furnace().x());
            assertEquals(24, batch.storage().x());
            assertEquals(ore, batch.raw());
            assertEquals(ingot, batch.cooked());
            assertEquals(ingot.value() + "_from_smelting_raw_" + metal, batch.link(Optional.empty()).recipeKey());
            assertTrue(batch.matches(this.smith));
            assertTrue(this.smelting.reservedOutput(this.smith.actorId()).contains(ingot));
            assertTrue(this.core.inventory.transfers.isEmpty());
            this.smelting.stop();
        }
    }

    @Test
    void anOriginalColdStationIsReservedEvenWhileItsSlotsLookEmpty(@org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        final var file = folder.resolve("villagers.db");
        final var other = java.util.UUID.randomUUID();
        try (var db = ai.epic.villagers.storage.VillagerDatabase.open(file)) {
            var ledger = new VillagerCookingJournal(db);
            var batch = new VillagerCookingBatch(other,new ai.epic.core.api.actor.ActorId(other),other,other,
                "different-village",this.world.worldId(),"minecraft:overworld",
                new ai.epic.core.api.world.BlockCoordinate(21,64,0),new ai.epic.core.api.world.BlockCoordinate(24,64,0),
                new ItemKey("minecraft:cod"),new ItemKey("minecraft:cooked_cod"),5);
            ledger.reserve(batch);
            ledger.prepare(batch,VillagerCookingJournal.Role.INPUT,batch.input());
            ledger.finish(batch,VillagerCookingJournal.Phase.REVIEW);
        }
        try (var db = ai.epic.villagers.storage.VillagerDatabase.open(file)) {
            this.smelting.cookingStations(new VillagerCookingStations(new VillagerCookingJournal(db), Logger.getAnonymousLogger()));
            this.villageWithSurplusFish();
            this.core.inventory.carry(this.smith.actorId(),"minecraft:cod",5);
            this.step();
            assertTrue(this.core.inventory.transfers.isEmpty(),"another village and an empty input slot do not release the reserved furnace");
            this.furnaceColumns.add(19);
            this.step();
            this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:cod", 5, ContainerSlotRole.INPUT, 19.5D);
        }
    }

    @Test
    void aStandingOvenCooksThePayableFishWhenTheVillageHasOnlyOnePlank() {
        this.villageWithSurplusFish();
        this.smelting.cooking((resident,item) -> 0,village -> true);
        this.core.inventory.carry(this.smith.actorId(),"minecraft:coal",0);
        this.core.inventory.carry(this.smith.actorId(),"minecraft:oak_planks",1);
        this.core.inventory.carry(this.smith.actorId(),"minecraft:salmon",9);
        this.step();
        assertEquals(1,this.core.inventory.transfers.size());
        this.expectTransfer(ContainerTransferDirection.DEPOSIT,"minecraft:salmon",1,ContainerSlotRole.INPUT);
    }

    @Test
    void samePlanksInChestAndPocketFundOneBatchAndOnlyTheMissingThreeAreFetched() {
        this.villageWithSurplusFish();
        var planks = new ItemKey("minecraft:oak_planks");
        this.smelting.cooking((resident,item) -> item.equals(planks) ? 3 : 0,village -> true);
        this.core.inventory.carry(this.smith.actorId(),"minecraft:coal",0);
        this.core.inventory.carry(this.smith.actorId(),planks.value(),3);
        this.core.inventory.carry(this.smith.actorId(),"minecraft:salmon",8);
        this.step();
        var fuel = this.smelting.wishes(this.smith.actorId()).getFirst();
        assertEquals(List.of(planks),fuel.accepted());
        assertEquals(3,fuel.missing());
        this.core.inventory.carry(this.smith.actorId(),planks.value(),6);
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT,"minecraft:salmon",8,ContainerSlotRole.INPUT);
    }

    @Test
    void eightFishNeedOneRealChestCoalAndNoOtherFuel() {
        this.villageWithSurplusFish();
        var coal = new ItemKey("minecraft:coal");
        this.smelting.cooking((resident,item) -> item.equals(coal) ? 1 : 0,village -> true);
        this.core.inventory.carry(this.smith.actorId(),coal.value(),0);
        this.core.inventory.carry(this.smith.actorId(),"minecraft:salmon",8);
        this.step();
        var fuel = this.smelting.wishes(this.smith.actorId()).getFirst();
        assertEquals(List.of(coal),fuel.accepted());
        assertEquals(1,fuel.missing());
    }

    @Test
    void cookingIsTakenBeforeAnotherOrder() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        // The builder's glass waits as in every test here; with meat and fuel in the chests the meat is cooked first.
        this.smelting.cooking((view, item) -> item.value().equals("minecraft:porkchop") ? 4 : item.value().equals("minecraft:coal") ? 1 : 0,
            village -> true);
        this.step();
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream().anyMatch(wish -> wish.accepted().equals(List.of(new ItemKey("minecraft:porkchop")))),
            "food before glass: " + this.smelting.wishes(this.smith.actorId()));
        assertTrue(this.smelting.wishes(this.smith.actorId()).stream().noneMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:sand"))));
    }

    @Test
    void nothingIsCookedWithoutAStandingFurnaceOrFuel() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.builderWishes.clear();
        // Meat and a furnace, but no fuel anywhere.
        this.smelting.cooking((view, item) -> item.value().equals("minecraft:mutton") ? 3 : 0, village -> true);
        this.step();
        assertTrue(this.smelting.wishes(this.smith.actorId()).isEmpty(), "no fuel in pockets or chests: nothing is asked for: "
            + this.smelting.wishes(this.smith.actorId()));
    }

    private void expectTransfer(final ContainerTransferDirection direction, final String item, final int amount, final ContainerSlotRole slot) {
        this.expectTransfer(direction, item, amount, slot, 21.5D);
    }

    private void expectTransfer(ContainerTransferDirection direction, String item, int amount, ContainerSlotRole slot, double x) {
        final ContainerTransferRequest transfer = this.core.inventory.transfers.getLast();
        assertEquals(direction, transfer.direction());
        assertEquals(item, transfer.item().value());
        assertEquals(amount, transfer.amount());
        assertEquals(Optional.of(slot), transfer.slot());
        assertEquals(x, transfer.container().x());
    }

    @Test
    void aPreemptedSmelterHasItsFurnacePlacementCancelledAndIsFreeAtOnce() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 40, 64, 0)
        ), 0L);
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:furnace", 1);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:sand", 2);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:coal", 1);
        this.step();
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        final WorldActionRequestId placement = this.core.worldActions.last().requestId();

        assertTrue(this.smelting.preempt(this.smith.actorId(), this.tick));
        assertEquals(List.of(placement), this.core.worldActions.cancelled);
        assertTrue(this.smelting.activeActorIds().isEmpty());
        assertFalse(this.smelting.preempt(this.smith.actorId(), this.tick), "the order is already over");

        this.stepHeld();
        assertEquals(1, this.core.worldActions.submissions.size(), "nothing starts while the hold lasts");
        assertTrue(this.core.inventory.transfers.isEmpty());
    }

    @Test
    void aPreemptedSmeltersInputTransferIsCancelledInCoreAndFreesItAtOnce() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:sand", 2);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:coal", 1);
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:sand", 2, ContainerSlotRole.INPUT);

        assertTrue(this.smelting.preempt(this.smith.actorId(), this.tick));
        assertEquals(1, this.core.inventory.cancelled.size(), "the input transfer is cancelled in Core (API 2.104)");
        assertTrue(this.smelting.activeActorIds().isEmpty());
    }

    @Test
    void aPreemptedSmelterStaysDrivenWithNoFurtherStepUntilATransferCoreIsCommittingTimesOut() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:sand", 2);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:coal", 1);
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:sand", 2, ContainerSlotRole.INPUT);

        this.core.inventory.committing = true;
        assertTrue(this.smelting.preempt(this.smith.actorId(), this.tick));
        this.stepHeld();
        assertEquals(Set.of(this.smith.actorId()), this.smelting.activeActorIds());

        this.tick += VillagerSmelting.STEP_TIMEOUT_TICKS;
        this.stepHeld();
        assertTrue(this.smelting.activeActorIds().isEmpty());
        assertEquals(1, this.core.inventory.transfers.size(), "no further step of the cut-short order");
    }

    @Test
    void aPreemptedSmelterKeepsItsLoadedBatchAndTakesTheOutputOnceFree() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 20, 64, 0)
        ), 0L);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:sand", 2);
        this.core.inventory.carry(this.smith.actorId(), "minecraft:coal", 1);
        this.step();
        this.core.inventory.completeTransfer();
        this.step();
        this.expectTransfer(ContainerTransferDirection.DEPOSIT, "minecraft:coal", 1, ContainerSlotRole.FUEL);

        assertFalse(this.smelting.preempt(this.smith.actorId(), this.tick), "the sand is in the furnace: the order stays");
        assertEquals(Set.of(this.smith.actorId()), this.smelting.activeActorIds(), "Core still runs the fuel transfer");
        this.core.inventory.completeTransfer();
        this.stepHeld();
        assertTrue(this.smelting.activeActorIds().isEmpty());
        assertFalse(this.smelting.preempt(this.smith.actorId(), this.tick), "a loaded batch with nothing pending stays too");

        this.tick += 2 * VillagerSmeltingRecipes.TICKS_PER_ITEM;
        this.stepHeld();
        assertEquals(2, this.core.inventory.transfers.size(), "no output is taken while the hold lasts");
        assertTrue(this.smelting.activeActorIds().isEmpty());

        this.step();
        this.expectTransfer(ContainerTransferDirection.WITHDRAW, "minecraft:glass", 2, ContainerSlotRole.OUTPUT);
    }

    @Test
    void aSmelterWithoutAnOrderIsNotPreempted() {
        assertFalse(this.smelting.preempt(this.smith.actorId(), 1L));
        assertTrue(this.smelting.activeActorIds().isEmpty());
        assertTrue(this.core.worldActions.cancelled.isEmpty());
    }

    private void step() {
        this.smelting.tick(this.tick, this.capture, Set.of(), Set.of());
        this.tick += VillagerSmelting.CHECK_PERIOD_TICKS;
    }

    /** One pass while a conversation hold, as the host passes it, keeps the smith busy. */
    private void stepHeld() {
        this.smelting.tick(this.tick, this.capture, Set.of(), Set.of(this.smith.actorId()));
        this.tick += VillagerSmelting.CHECK_PERIOD_TICKS;
    }
}
