package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Exercises the per-character bedding schedule, native proposals and recovery of each resident's original receipt, and
 * the maintainer's "Bread first" rule on both sides of the food cap, with the cap read installed as the host installs it.
 */
@org.junit.jupiter.api.extension.ExtendWith(ai.epic.villagers.storage.VillagerTestDatabase.class)
final class VillagerGuestBedCraftingTest {
    private ai.epic.villagers.storage.VillagerDatabase database;
    @org.junit.jupiter.api.BeforeEach
    void database(final ai.epic.villagers.storage.VillagerDatabase database) { this.database=database; }
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView resident = VillagerResidentViews.view(this.world, 0, "forester", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);
    private final Set<UUID> placed = new HashSet<>();
    private boolean placeReadable = true;
    private boolean foodNeed;
    private boolean tablePresent = true;
    private boolean atHome = true;
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog((kind, world, x, y, z) ->
        new org.bukkit.Location(world, x + .5, y, z + .5));

    private VillagerGuestBedCrafting crafting() {
        return this.crafting(this.core.inventory);
    }

    private VillagerGuestBedCrafting crafting(final InventoryService inventory) {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 3, 64, 0)), 0);
        return new VillagerGuestBedCrafting(new VillagerGuestBedCraftProofs(this.database,Logger.getLogger("test")), inventory,VillagerCraftFixture.dispatch(this.core,this.database), this.core.worldActions, this.core.workOutcomes(), this.catalog,
            new VillagerWorkstationBlocks(new VillagerWorkstationBlocks.Cells() {
                @Override public Optional<String> key(final World world, final int x, final int y, final int z) {
                    return Optional.of(tablePresent && x == 3 && y == 64 && z == 1 ? "minecraft:crafting_table" : "minecraft:air");
                }
                @Override public boolean solid(final World world, final int x, final int y, final int z) { return y == 63; }
            }), identity -> this.placeReadable ? Optional.of(this.placed.contains(identity)) : Optional.empty(),
            village -> this.foodNeed, view -> this.atHome, actor -> { }, Instant::now, Logger.getLogger("test"));
    }

    private void tick(final VillagerGuestBedCrafting crafting, final long tick, final VillagerResidentView resident) {
        crafting.tick(tick, VillagerResidentViews.capture(tick, resident), Set.of(), Set.of());
    }

    private List<VillagerResidentView> roster(int size) {
        return java.util.stream.IntStream.range(0, size).mapToObj(index -> VillagerResidentViews.view(
            this.world, index, "forester", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false)).toList();
    }

    @Test
    void sixtyOneResidentsShareTenBeddingPassesWithoutExtraAdmissions() {
        final var crafting = crafting();
        final var residents = roster(61);
        final var reads = new java.util.ArrayList<Integer>();
        final var admissions = new java.util.ArrayList<Integer>();
        final var needs = new java.util.ArrayList<Long>();
        final var cycleWishes = new java.util.ArrayList<String>();
        for (var resident : residents) { this.core.inventory.carry(resident.actorId(), "minecraft:wheat", 26); }
        this.core.inventory.carry(residents.getFirst().actorId(), "minecraft:wheat", 27);
        for (int tick = 1; tick < 200; tick += 10) {
            if (tick == 101) { this.core.inventory.carry(residents.get(1).actorId(), "minecraft:wheat", 27); }
            int before = this.core.inventory.aggregateReads.values().stream().mapToInt(Integer::intValue).sum();
            int submitted = this.core.inventory.crafts.size();
            crafting.tick(tick, new VillagerResidentCapture(residents, true, tick), Set.of(), Set.of());
            reads.add(this.core.inventory.aggregateReads.values().stream().mapToInt(Integer::intValue).sum() - before);
            admissions.add(this.core.inventory.crafts.size() - submitted);
            needs.add(residents.stream().filter(view -> !crafting.wishes(view.actorId()).isEmpty()).count());
            if (tick == 91 || tick == 191) {
                final var ordered = new java.util.StringJoiner(",");
                for (int i = 0; i < residents.size(); i++) {
                    final var wishes = crafting.wishes(residents.get(i).actorId());
                    if (i < (tick == 91 ? 1 : 2)) { assertTrue(wishes.isEmpty()); ordered.add("-"); }
                    else {
                        assertEquals(List.of(new ItemKey("minecraft:wheat")), wishes.getFirst().accepted());
                        assertEquals(1, wishes.size());
                        assertEquals(1, wishes.getFirst().missing());
                        ordered.add(wishes.getFirst().accepted().getFirst().value() + "/" + wishes.getFirst().missing());
                    }
                }
                cycleWishes.add(ordered.toString());
            }
        }
        System.out.println("beddingCycleWishes=" + cycleWishes);
        System.out.println("beddingAggregateReads=" + reads + " admissions=" + admissions + " needs=" + needs);
        assertEquals(List.of(residents.getFirst().actorId(), residents.get(1).actorId()),
            this.core.inventory.crafts.stream().map(ai.epic.core.api.inventory.CraftRequest::actorId).toList());
        assertEquals(1, this.core.inventory.aggregateReads.get(residents.getFirst().actorId()).intValue());
        for (var view : residents.subList(1, 61)) { assertEquals(2, this.core.inventory.aggregateReads.get(view.actorId()).intValue()); }
        assertEquals(List.of(7,6,6,6,6,6,6,6,6,6, 6,6,6,6,6,6,6,6,6,6), reads);
    }

    @Test
    void aLateTablePlacementBlocksAnEarlyCraftForAFurtherHundredTicks() {
        final var crafting = crafting();
        final var residents = roster(10);
        final var first = residents.getFirst().actorId();
        final var last = residents.getLast().actorId();
        this.tablePresent = false;
        this.core.inventory.carry(last, "minecraft:wheat", 27);
        this.core.inventory.carry(last, "minecraft:crafting_table", 1);
        for (int tick = 1; tick <= 91; tick += 10) {
            crafting.tick(tick, new VillagerResidentCapture(residents, true, tick), Set.of(), Set.of());
            assertEquals(tick == 91 ? 1 : 0, this.core.worldActions.submissions.size());
        }
        assertEquals(last, this.core.worldActions.submissions.getFirst().actorId());
        this.tablePresent = true;
        this.core.inventory.carry(first, "minecraft:wheat", 27);
        for (int tick = 101; tick <= 191; tick += 10) {
            crafting.tick(tick, new VillagerResidentCapture(residents, true, tick), Set.of(), Set.of());
            assertTrue(this.core.inventory.crafts.isEmpty());
        }
        assertTrue(crafting.proofReport(residents.getFirst().resident().identityId()).contains("bedding_start_next_tick=191"));
        crafting.tick(201, new VillagerResidentCapture(residents, true, 201), Set.of(), Set.of());
        assertEquals(1, this.core.inventory.crafts.size());
        assertEquals(first, this.core.inventory.crafts.getFirst().actorId());
    }

    @Test
    void missedSlicesResumeWithSurvivingIdentitiesAndCurrentHolds() {
        final var crafting = crafting();
        final var old = roster(10);
        final var replacement = roster(10).get(2);
        final var returning = new java.util.ArrayList<>(old);
        returning.set(2, replacement);
        returning.remove(old.get(3));
        for (var view : old) { this.core.inventory.carry(view.actorId(), "minecraft:wheat", 27); }
        crafting.tick(1, new VillagerResidentCapture(old, true, 1), Set.of(), Set.of(old.getFirst().actorId()));
        crafting.tick(11, new VillagerResidentCapture(returning, false, 11), Set.of(), Set.of());
        crafting.tick(21, new VillagerResidentCapture(returning, true, 21), Set.of("village-a"), Set.of());
        assertTrue(crafting.proofReport(old.get(1).resident().identityId()).contains("village_alarmed"));
        // A replacement at the same bed cannot inherit the earlier census entry or its materials wish.
        crafting.tick(31, new VillagerResidentCapture(returning, true, 31), Set.of(), Set.of());
        crafting.tick(41, new VillagerResidentCapture(returning, true, 41), Set.of(), Set.of());
        assertFalse(this.core.inventory.aggregateReads.containsKey(replacement.actorId()));
        assertFalse(this.core.inventory.aggregateReads.containsKey(old.get(3).actorId()));
        this.core.inventory.carry(old.get(4).actorId(), "minecraft:wheat", 26);
        crafting.tick(51, new VillagerResidentCapture(returning, true, 51), Set.of(), Set.of());
        assertEquals(1, crafting.wishes(old.get(4).actorId()).getFirst().missing());
        // A late callback runs one surviving tail resident, without replaying several missed batches.
        crafting.tick(201, new VillagerResidentCapture(returning, true, 201), Set.of(), Set.of());
        assertEquals(1, this.core.inventory.crafts.size());
        assertEquals(old.get(5).actorId(), this.core.inventory.crafts.getFirst().actorId());
        crafting.tick(211, new VillagerResidentCapture(returning, true, 211), Set.of("village-a"), Set.of());
        assertFalse(crafting.activeActorIds().contains(old.get(5).actorId()), "alarm handling precedes ordinary inspection");
        crafting.stop();
        assertTrue(crafting.wishes(old.get(4).actorId()).isEmpty());
        crafting.tick(212, VillagerResidentViews.capture(212, replacement), Set.of(), Set.of());
        assertEquals(replacement.actorId(), this.core.inventory.crafts.getLast().actorId());
        assertEquals(2, this.core.inventory.crafts.size());
    }

    @Test
    void knownBusyRefusalKeepsTheOriginalIntentAcrossRestartAndStillHonoursFoodPriority() {
        this.core.inventory.carry(this.resident.actorId(),"minecraft:wheat",27);
        this.core.inventory.craftRefusal="crafting_active";
        this.tick(this.crafting(),1,this.resident);
        final var original=new VillagerCraftTasks(this.database,Logger.getLogger("test")).pending().getFirst();
        assertEquals(VillagerCraftTasks.State.REFUSED,original.state());
        assertTrue(this.core.inventory.crafts.isEmpty());
        final var restarted=this.crafting();
        this.core.inventory.craftRefusal=null;
        this.foodNeed=true;
        this.tick(restarted,101,this.resident);
        assertTrue(this.core.inventory.crafts.isEmpty(),"restart must not turn refused bedding into a food-priority bypass");
        this.foodNeed=false;
        this.tick(restarted,201,this.resident);
        assertEquals(1,this.core.inventory.crafts.size());
        assertEquals(original.key(),this.core.inventory.crafts.getFirst().submissionKey());
        assertEquals(original.id(),new VillagerCraftTasks(this.database,Logger.getLogger("test")).pending().getFirst().id());
    }

    @Test
    void underTheFoodCapTheSpareBedTakesNoWheatAndAtTheCapItDoesAsBefore() {
        // "Bread first". Live 2026-11-29 on the test server: all of Firholt's stored wheat went to spare-bed needs
        // ("Storehouse withdrawal started for Bella minecraft:wheat x16") and no bread was baked in six game days.
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 9, 64, 0)), 0);
        final var bread = new ItemKey("minecraft:bread");
        final var chest = new java.util.HashMap<ItemKey, Integer>(Map.of(bread, 20, new ItemKey("minecraft:wheat"), 40));
        final var stock = new VillagerStorehouseStock(this.catalog, (chestWorld, x, y, z) -> x == 9 ? Map.copyOf(chest) : Map.of(),
            ai.epic.villagers.economy.VillagerStorageCaps.DEFAULTS.with(Map.of("food", 32), Optional.empty()), Logger.getLogger("test"));
        final boolean[] guestStaying = {false};
        final long[] now = {0};
        final var crafting = this.crafting();
        // As the host wires it: the village's guests, its chest reads and the producers' pause at the food cap.
        crafting.breadFirst(view -> VillagerGuestBedCrafting.breadFirst(() -> guestStaying[0], true,
            stock.accepts(view.villageKey(), view.world(), VillagerStorehouseStock.FOOD, now[0])));
        final UUID identity = this.resident.resident().identityId();
        final var logged = new java.util.ArrayList<String>();
        final var handler = new java.util.logging.Handler() {
            @Override public void publish(final java.util.logging.LogRecord record) { logged.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        Logger.getLogger("test").addHandler(handler);
        try {
            // 20 food under a cap of 32: the wheat is for bread.
            this.core.inventory.carry(this.resident.actorId(), "minecraft:wheat", 26);
            this.tick(crafting, now[0] = 1, this.resident);
            assertTrue(crafting.wishes(this.resident.actorId()).isEmpty(), "no wheat need is published under the cap");
            assertTrue(crafting.proofReport(identity).contains("tick=1 wheat_goes_to_bread_under_food_cap"));
            this.core.inventory.carry(this.resident.actorId(), "minecraft:wheat", 27);
            this.tick(crafting, now[0] = 301, this.resident);
            assertTrue(this.core.inventory.crafts.isEmpty(), "nor is the wheat in its pockets packed for the bed");
            assertEquals(1, logged.stream().filter(line -> line.startsWith("Spare straw guest beds of village village-a wait")).count(),
                "said once, not every pass: " + logged);

            // A resident whose own bed is no home is a guest actually staying: the bedless-guest rule is not held back.
            guestStaying[0] = true;
            this.core.inventory.carry(this.resident.actorId(), "minecraft:wheat", 26);
            this.tick(crafting, now[0] = 601, this.resident);
            assertEquals(1, crafting.wishes(this.resident.actorId()).getFirst().missing(), "with a guest staying it asks as before");
            guestStaying[0] = false;
            this.tick(crafting, now[0] = 901, this.resident);
            assertTrue(crafting.wishes(this.resident.actorId()).isEmpty(), "the guest gone, the spare bed waits again");

            // 32 food reach the cap: the spare bed takes wheat as before.
            chest.put(bread, 32);
            this.tick(crafting, now[0] = 1_201, this.resident);
            assertEquals(List.of(new ItemKey("minecraft:wheat")), crafting.wishes(this.resident.actorId()).getFirst().accepted());
            assertEquals(1, crafting.wishes(this.resident.actorId()).getFirst().missing());
            this.core.inventory.carry(this.resident.actorId(), "minecraft:wheat", 27);
            this.tick(crafting, now[0] = 1_501, this.resident);
            assertEquals("minecraft:hay_block", this.core.inventory.crafts.getFirst().recipe().value());
            assertTrue(logged.stream().anyMatch(line -> line.startsWith("Spare straw guest beds of village village-a are made again")),
                logged.toString());
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void breadFirstHoldsOnlyTheBedKeptInCaseAndNeverOnAnUnreadStock() {
        assertTrue(VillagerGuestBedCrafting.breadFirst(() -> false, true, true), "under the cap, nobody staying: the bed waits");
        assertFalse(VillagerGuestBedCrafting.breadFirst(() -> { throw new AssertionError("no bed is read at the cap"); }, true, false),
            "at the cap the bed takes wheat as before");
        assertFalse(VillagerGuestBedCrafting.breadFirst(() -> true, true, true), "a guest actually staying gets its bed");
        assertFalse(VillagerGuestBedCrafting.breadFirst(() -> true, false, true));
        assertTrue(VillagerGuestBedCrafting.breadFirst(() -> false, false, false), "a stock not all read releases no wheat");
    }

    @Test
    void reportPreservesActualFoodAndBusyDecisionsWithoutReevaluatingOrStartingWork() {
        final var crafting=this.crafting();
        final UUID identity=this.resident.resident().identityId();
        this.core.inventory.carry(this.resident.actorId(),"minecraft:wheat",27);
        assertTrue(crafting.proofReport(identity).contains("last_craft_check=not_checked"));
        this.foodNeed=true;
        this.tick(crafting,1,this.resident);
        final String withheld=crafting.proofReport(identity);
        assertTrue(withheld.contains("tick=1 village_food_need"));
        this.foodNeed=false;
        assertEquals(withheld,crafting.proofReport(identity),"a report must not infer new eligibility from changed prerequisites");
        assertTrue(this.core.inventory.crafts.isEmpty());
        crafting.tick(101,VillagerResidentViews.capture(101,this.resident),Set.of(),Set.of(this.resident.actorId()));
        assertTrue(crafting.proofReport(identity).contains("tick=101 busy"));
        this.tick(crafting,201,this.resident);
        assertEquals(1,this.core.inventory.crafts.size());
        assertTrue(crafting.proofReport(identity).contains("tick=201 submit accepted=true"));
        crafting.proofReport(identity);
        assertEquals(1,this.core.inventory.crafts.size(),"repeated report must not submit another craft");
    }

    @Test
    void readsOnlyAvailableQuantitiesAndLeavesPlayerGoodsOutOfGuestBedding() throws java.io.IOException {
        final ActorId actor = this.resident.actorId();
        final UUID identity = this.resident.resident().identityId();
        final ItemKey wheat = new ItemKey("minecraft:wheat");
        final var obligations = new VillagerObligations(new VillagerObligationStore(this.database), () -> 0L, Logger.getLogger("test"));
        obligations.receiving(new ExchangeRequestId(UUID.randomUUID()), VillagerRequestId.random(), identity, UUID.randomUUID(),
            List.of(new VillagerObligations.Line(wheat, 1, VillagerObligationStore.Purpose.MATERIAL)));
        final var inventory = new VillagerObligationReads(obligations).inventory(this.core.inventory,
            id -> id.equals(actor) ? Optional.of(identity) : Optional.empty());
        final var crafting = this.crafting(inventory);

        this.core.inventory.carry(actor, wheat.value(), 27);
        this.tick(crafting, 1, this.resident);
        assertTrue(crafting.proofReport(identity).contains("materials_missing [wheat x1]"));
        assertTrue(this.core.inventory.crafts.isEmpty());

        this.core.inventory.carry(actor, wheat.value(), 28);
        this.tick(crafting, 101, this.resident);
        assertEquals(1, this.core.inventory.crafts.size());
        assertEquals("minecraft:hay_block", this.core.inventory.crafts.getFirst().recipe().value());
        assertEquals(3, this.core.inventory.crafts.getFirst().crafts());
        this.tick(crafting, 201, this.resident);
        assertTrue(crafting.proofReport(identity).contains("work_pending request="));
        assertEquals(1, this.core.inventory.crafts.size());
        assertTrue(this.core.inventory.snapshotReads.isEmpty(), "the bedding decision needs no individual slots or components");
        assertEquals(Map.of(actor, 2), this.core.inventory.aggregateReads);
    }

    @Test
    void reportDistinguishesUnknownInventoryFromActualMissingMaterial() {
        final var crafting=this.crafting();
        final UUID identity=this.resident.resident().identityId();
        this.core.inventory.unreadable.add(this.resident.actorId());
        this.tick(crafting,1,this.resident);
        assertTrue(crafting.proofReport(identity).contains("inventory_unavailable outcome=UNAVAILABLE code=actor_not_loaded"));
        this.core.inventory.unreadable.clear();
        this.core.inventory.carry(this.resident.actorId(),"minecraft:wheat",26);
        this.tick(crafting,101,this.resident);
        assertTrue(crafting.proofReport(identity).contains("tick=101 materials_missing [wheat x1]"));
        assertEquals(26,this.core.inventory.count(this.resident.actorId(),"minecraft:wheat"));
        assertTrue(this.core.inventory.crafts.isEmpty());
    }

    @Test
    void reportKeepsReturnHomeDecisionSeparateFromNewCharacterAndShutdown() {
        final var crafting=this.crafting();
        this.core.inventory.carry(this.resident.actorId(),"minecraft:wheat",27);
        this.atHome=false;
        this.tick(crafting,1,VillagerResidentViews.withPhase(this.resident,VillagerDailyPhase.RETURNING_HOME,false));
        assertTrue(crafting.proofReport(this.resident.resident().identityId()).contains("returning_home_not_at_home"));
        final var replacement=VillagerResidentViews.view(this.world,0,"forester",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        assertEquals(this.resident.actorId(),replacement.actorId());
        assertTrue(crafting.proofReport(replacement.resident().identityId()).contains("not_checked"),"reused actor is a new character");
        crafting.stop();
        assertTrue(crafting.proofReport(this.resident.resident().identityId()).contains("not_checked"));
    }

    @Test
    void ordinaryResidentCraftsOwnNativeChainFromRealWheatAndKeepsAllFourOutputs() {
        final var crafting = this.crafting();
        this.core.inventory.carry(this.resident.actorId(), "minecraft:wheat", 27);
        this.tick(crafting, 1, this.resident);
        assertEquals(this.resident.actorId(), this.core.inventory.crafts.getLast().actorId());
        assertEquals("minecraft:hay_block", this.core.inventory.crafts.getLast().recipe().value());
        assertEquals(3, this.core.inventory.crafts.getLast().crafts());
        this.core.inventory.completeCraftUnseen(Map.of("minecraft:wheat", -27, "minecraft:hay_block", 3));
        this.tick(crafting, 2, this.resident);
        assertTrue(crafting.activeActorIds().isEmpty(), "observed receipt settles even when its event was missed");
        this.tick(crafting, 102, this.resident);
        assertEquals("minecraft:straw_bed", this.core.inventory.crafts.getLast().recipe().value());
        assertEquals(1, this.core.inventory.crafts.getLast().crafts());
        this.core.inventory.completeCraft(Map.of("minecraft:hay_block", -3, "minecraft:straw_bed", 4));
        this.tick(crafting, 103, this.resident);
        this.tick(crafting, 203, this.resident);
        assertEquals(4, this.core.inventory.count(this.resident.actorId(), "minecraft:straw_bed"));
        assertEquals(2, this.core.inventory.crafts.size());
        assertTrue(crafting.wishes(this.resident.actorId()).isEmpty());
    }

    @Test
    void missingIngredientsBecomeOwnMaterialNeedsWithoutSupplyingAnything() {
        final var crafting = this.crafting();
        this.core.inventory.carry(this.resident.actorId(), "minecraft:wheat", 26);
        this.tick(crafting, 1, this.resident);
        assertEquals(1, crafting.wishes(this.resident.actorId()).getFirst().missing());
        assertEquals(List.of(new ItemKey("minecraft:wheat")), crafting.wishes(this.resident.actorId()).getFirst().accepted());
        assertTrue(this.core.inventory.crafts.isEmpty());
        assertEquals(26, this.core.inventory.count(this.resident.actorId(), "minecraft:wheat"));
    }

    @Test
    void sleepingOnDutyAlarmedBusyFoodNeedAndUnknownPlacedStockStartNoCraft() {
        for (int cause = 0; cause < 6; cause++) {
            final var crafting = this.crafting();
            this.core.inventory.carry(this.resident.actorId(), "minecraft:wheat", 27);
            this.foodNeed = cause == 4;
            this.placeReadable = cause != 5;
            final var view = VillagerResidentViews.withPhase(this.resident,
                cause == 0 ? VillagerDailyPhase.SLEEPING : VillagerDailyPhase.ACTIVE, cause == 1);
            crafting.tick(1, VillagerResidentViews.capture(1, view), cause == 2 ? Set.of("village-a") : Set.of(),
                cause == 3 ? Set.of(view.actorId()) : Set.of());
            assertTrue(this.core.inventory.crafts.isEmpty(), "cause=" + cause);
        }
    }

    @Test
    void actualPlacedSpareStopsReplenishmentAfterOwnCraftButLossRestartsTheNeed() {
        final var crafting=this.crafting();
        this.core.inventory.carry(this.resident.actorId(),"minecraft:hay_block",3);
        this.tick(crafting,1,this.resident);
        this.core.inventory.completeCraft(Map.of("minecraft:hay_block",-3,"minecraft:straw_bed",4));
        this.tick(crafting,2,this.resident);
        this.core.inventory.carry(this.resident.actorId(),"minecraft:straw_bed",0);
        this.placed.add(this.resident.resident().identityId());
        this.tick(crafting,102,this.resident);
        assertTrue(crafting.wishes(this.resident.actorId()).isEmpty());
        this.placed.clear();
        this.tick(crafting,202,this.resident);
        assertEquals(27,crafting.wishes(this.resident.actorId()).getFirst().missing());
    }

    @Test
    void anExistingRealSurfaceDoesNotPretendThatThisResidentCraftedIt() {
        final var crafting=this.crafting();
        this.placed.add(this.resident.resident().identityId());
        this.tick(crafting,1,this.resident);
        assertEquals(27,crafting.wishes(this.resident.actorId()).getFirst().missing());
        assertTrue(this.core.inventory.crafts.isEmpty());
    }

    @Test
    void preemptionWaitsForACommittingCraftAndNeverInventsARefund() {
        final var crafting = this.crafting();
        this.core.inventory.carry(this.resident.actorId(), "minecraft:wheat", 27);
        this.tick(crafting, 1, this.resident);
        this.core.inventory.committing = true;
        crafting.preempt(this.resident.actorId(), 2);
        assertTrue(crafting.activeActorIds().contains(this.resident.actorId()));
        assertEquals(27, this.core.inventory.count(this.resident.actorId(), "minecraft:wheat"));
        this.core.inventory.completeCraft(Map.of("minecraft:wheat", -27, "minecraft:hay_block", 3));
        this.tick(crafting, 3, this.resident);
        assertTrue(crafting.activeActorIds().isEmpty());
        assertEquals(0, this.core.inventory.count(this.resident.actorId(), "minecraft:wheat"));
        assertEquals(3, this.core.inventory.count(this.resident.actorId(), "minecraft:hay_block"));
    }
    @Test
    void guardMayPrepareItsSpareAfterShiftWhileAwakeAndStopsAtActualSleep() {
        final var guard=VillagerResidentViews.view(this.world,0,"guard",VillagerScheduleKind.DAY_GUARD,VillagerDailyPhase.RETURNING_HOME,false);
        final var crafting=this.crafting();
        this.core.inventory.carry(guard.actorId(),"minecraft:hay_block",3);
        this.tick(crafting,1,guard);
        assertEquals(guard.actorId(),this.core.inventory.crafts.getLast().actorId());
        assertEquals("minecraft:straw_bed",this.core.inventory.crafts.getLast().recipe().value());
        this.tick(crafting,2,VillagerResidentViews.withPhase(guard,VillagerDailyPhase.SLEEPING,false));
        assertTrue(crafting.activeActorIds().isEmpty());
        assertEquals(3,this.core.inventory.count(guard.actorId(),"minecraft:hay_block"));
        assertEquals(0,this.core.inventory.count(guard.actorId(),"minecraft:straw_bed"));
    }

    @Test
    void completedOwnReceiptSurvivesRestartWhileActualStockStillControlsReplenishment() {
        final var crafting=this.crafting();
        this.core.inventory.carry(this.resident.actorId(),"minecraft:hay_block",3);
        this.tick(crafting,1,this.resident);
        this.core.inventory.completeCraft(Map.of("minecraft:hay_block",-3,"minecraft:straw_bed",4));
        this.tick(crafting,2,this.resident);
        final var restarted=this.crafting();
        this.tick(restarted,1000,this.resident);
        assertEquals(1,this.core.inventory.crafts.size(),"observed own proof and actual four beds avoid duplicate work");
        this.core.inventory.carry(this.resident.actorId(),"minecraft:straw_bed",0);
        this.tick(restarted,1100,this.resident);
        assertEquals(27,restarted.wishes(this.resident.actorId()).getFirst().missing(),"a receipt is never physical bedding stock");
    }

    @Test
    void unobservedCraftAcrossCoreRestartBecomesUnknownWithoutRetryRefundOrBodyFreeze() {
        final var crafting=this.crafting();
        this.core.inventory.carry(this.resident.actorId(),"minecraft:wheat",27);
        this.tick(crafting,1,this.resident);
        this.core.inventory.forgetCraftRequests(); // Actual Core3.12 loses both completed/uncommitted request evidence.
        final var restarted=this.crafting();
        this.tick(restarted,1000,this.resident);
        this.tick(restarted,1100,this.resident);
        assertEquals(1,this.core.inventory.crafts.size());
        assertTrue(restarted.activeActorIds().isEmpty(),"only the unresolved craft task waits, not other resident behavior");
        assertTrue(restarted.wishes(this.resident.actorId()).isEmpty());
        assertEquals(27,this.core.inventory.count(this.resident.actorId(),"minecraft:wheat"));
    }

    @Test
    void observedCompletionIsRecordedBeforeAConversationPreemptsTheTask() {
        final var crafting=this.crafting();
        this.core.inventory.carry(this.resident.actorId(),"minecraft:hay_block",3);
        this.tick(crafting,1,this.resident);
        this.core.inventory.completeCraftUnseen(Map.of("minecraft:hay_block",-3,"minecraft:straw_bed",4));
        crafting.preempt(this.resident.actorId(),2);
        assertTrue(crafting.activeActorIds().isEmpty());
        assertTrue(new VillagerGuestBedCraftProofs(this.database,Logger.getLogger("test")).crafted(this.resident.resident().identityId()));
        assertEquals(4,this.core.inventory.count(this.resident.actorId(),"minecraft:straw_bed"));
    }

    @Test
    void physicallyCompletedButUnobservedCraftIsNotRepeatedWhenCoreLosesItsReceipt() {
        final var crafting=this.crafting();
        this.core.inventory.carry(this.resident.actorId(),"minecraft:hay_block",3);
        this.tick(crafting,1,this.resident);
        this.core.inventory.completeCraftUnseen(Map.of("minecraft:hay_block",-3,"minecraft:straw_bed",4));
        this.core.inventory.forgetCraftRequests();
        final var restarted=this.crafting();
        this.tick(restarted,1000,this.resident);
        this.tick(restarted,1100,this.resident);
        assertTrue(restarted.activeActorIds().isEmpty());
        assertEquals(1,this.core.inventory.crafts.size());
        assertEquals(4,this.core.inventory.count(this.resident.actorId(),"minecraft:straw_bed"));
        final var proofs=new VillagerGuestBedCraftProofs(this.database,Logger.getLogger("test"));
        assertTrue(proofs.blocked(this.resident.resident().identityId()));
        assertFalse(proofs.crafted(this.resident.resident().identityId()),"physical totals cannot prove whose craft made them");
    }

    @Test
    void failedReceiptWriteFreesBodyButBlocksDuplicateUntilExactProofCanBeSaved() throws java.io.IOException {
        final var crafting=this.crafting();
        this.core.inventory.carry(this.resident.actorId(),"minecraft:hay_block",3);
        this.tick(crafting,1,this.resident);
        this.database.write(connection -> { try (var statement=connection.createStatement()) {
            statement.execute("CREATE TRIGGER no_craft_ready BEFORE UPDATE ON guest_bed_crafts WHEN NEW.state='READY' "
                +"BEGIN SELECT RAISE(ABORT,'fixture'); END");
        }});
        this.core.inventory.completeCraftUnseen(Map.of("minecraft:hay_block",-3,"minecraft:straw_bed",4));
        this.tick(crafting,2,this.resident);
        this.tick(crafting,102,this.resident);
        assertTrue(crafting.activeActorIds().isEmpty());
        assertEquals(1,this.core.inventory.crafts.size());
        assertTrue(new VillagerGuestBedCraftProofs(this.database,Logger.getLogger("test")).blocked(this.resident.resident().identityId()));
        assertEquals(4,this.core.inventory.count(this.resident.actorId(),"minecraft:straw_bed"));
        this.database.write(connection -> { try (var statement=connection.createStatement()) { statement.execute("DROP TRIGGER no_craft_ready"); }});
        this.tick(crafting,202,this.resident);
        final var saved=new VillagerGuestBedCraftProofs(this.database,Logger.getLogger("test"));
        assertTrue(saved.crafted(this.resident.resident().identityId()));
        assertFalse(saved.blocked(this.resident.resident().identityId()));
        assertEquals(1,this.core.inventory.crafts.size());
    }

    @Test
    void persistedPreSubmitIntentWithoutCapturedCoreIdStaysUncertainAcrossRestart() {
        final var proofs=new VillagerGuestBedCraftProofs(this.database,Logger.getLogger("test"));
        assertTrue(proofs.begin(this.resident,new ai.epic.core.api.inventory.RecipeKey("minecraft:straw_bed"),1).isPresent());
        this.core.inventory.carry(this.resident.actorId(),"minecraft:hay_block",3);
        final var restarted=this.crafting();
        this.tick(restarted,1000,this.resident);
        assertTrue(this.core.inventory.crafts.isEmpty());
        assertTrue(restarted.activeActorIds().isEmpty());
        assertEquals(3,this.core.inventory.count(this.resident.actorId(),"minecraft:hay_block"));
    }

    @Test
    void exactCraftBindingRejectsAnotherRequestOrReplacementCharacterBeforeAcceptingItsOwnReceipt() {
        final var crafting=this.crafting();
        this.core.inventory.carry(this.resident.actorId(),"minecraft:hay_block",3);
        this.tick(crafting,1,this.resident);
        final var proofs=new VillagerGuestBedCraftProofs(this.database,Logger.getLogger("test"));
        final var pending=proofs.pending().getFirst();
        this.core.inventory.completeCraftUnseen(Map.of("minecraft:hay_block",-3,"minecraft:straw_bed",4));
        final var receipt=this.core.inventory.craftReceipt(pending.request().orElseThrow()).value().orElseThrow();
        final var unrelated=new ai.epic.core.api.inventory.CraftReceipt(new ai.epic.core.api.inventory.CraftRequestId(UUID.randomUUID()),
            receipt.actorId(),receipt.recipe(),receipt.crafted(),receipt.made(),receipt.consumed(),receipt.inventoryCheckpoint(),receipt.completedAt());
        assertFalse(proofs.completed(this.resident,pending.intent(),VillagerCraftEvidence.observed(unrelated)));
        final var replacement=VillagerResidentViews.view(this.world,0,"forester",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        assertEquals(this.resident.actorId(),replacement.actorId());
        assertFalse(proofs.completed(replacement,pending.intent(),VillagerCraftEvidence.observed(receipt)));
        assertFalse(proofs.crafted(replacement.resident().identityId()));
        assertTrue(proofs.completed(this.resident,pending.intent(),VillagerCraftEvidence.observed(receipt)));
        assertTrue(proofs.crafted(this.resident.resident().identityId()));
    }

    @Test
    void nativeBedProofRejectsWrongPhysicalIngredientsEvenWithMatchingRecipeAndRequest() {
        final var crafting=this.crafting();
        this.core.inventory.carry(this.resident.actorId(),"minecraft:hay_block",3);
        this.tick(crafting,1,this.resident);
        final var proofs=new VillagerGuestBedCraftProofs(this.database,Logger.getLogger("test"));
        final var pending=proofs.pending().getFirst();
        this.core.inventory.completeCraftUnseen(Map.of("minecraft:dirt",-3,"minecraft:straw_bed",4));
        final var receipt=this.core.inventory.craftReceipt(pending.request().orElseThrow()).value().orElseThrow();
        assertFalse(proofs.completed(this.resident,pending.intent(),VillagerCraftEvidence.observed(receipt)));
        assertTrue(proofs.blocked(this.resident.resident().identityId()));
        assertFalse(proofs.crafted(this.resident.resident().identityId()));
    }

}
