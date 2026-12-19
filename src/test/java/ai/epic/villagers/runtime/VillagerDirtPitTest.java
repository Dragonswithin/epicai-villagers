package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockActivityState;
import ai.epic.core.api.world.PlayerBlockActivity;
import ai.epic.core.api.world.WorldActionDrop;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.economy.VillagerStorageCaps;
import ai.epic.villagers.mining.VillagerDirtPitLayout;
import ai.epic.villagers.mining.VillagerDirtPitStore;
import ai.epic.villagers.plan.VillagerVillagePlanStore;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Checks original per-cell ground drops, a disappearing original, resumed pit progress and the digger's real deposit submissions alongside an active {@link VillagerRepairs} load.
 * A village short of dirt names a site, asks Core once who
 * changed blocks there, and begins its pit on an empty answer; a player found there refuses the
 * site and the next candidate is asked about; a block log Core cannot read takes the site, a read
 * Core is not ready for is asked again; at the dirt cap nothing is sited or dug; the miner digs the
 * pit's cells in order with its shovel in hand, picks the dirt up and stores what it can spare; a
 * player's block is passed and left; a spent pit remains open and later excavation still respects player activity.
 * Dirt and sand sites survive restart with their original geometry and never request backfill.
 * A village that digs nothing says why once for each reason: chests not short, a chest not read, its miner at its
 * quarry work, nobody free, and no site; a free resident digs while the miner is at its quarry work.
 * The pit's own digger holds its shovel for the pit while it has cells to dig; a helper holds none.
 * A pit whose next cell is not loaded has its chosen digger walked there with one Core navigation goal
 * ({@link VillagerDirtPitWalks}, over the Core navigation double): the walker is driven by the pit, nothing is broken
 * from afar, the dig follows on the pass that sees the arrival, a walk that fails, runs too long or arrives at ground
 * still not loaded rests the pit and says why once, and a hold, the end of the digger's day, an alarm and a stop cancel
 * the walk in Core; with no navigation service bound the village says its pit waits.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerDirtPitTest {
    private static final ItemKey DIRT = new ItemKey("minecraft:dirt");

    private VillagerDatabase database;
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView miner = VillagerResidentViews.view(
        this.world, 10, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
    );
    private final Map<String, String> blocks = new HashMap<>();
    private final Map<ItemKey, Integer> chest = new HashMap<>();
    private String below = "minecraft:dirt";
    /** Whether the village's chest is in a loaded chunk, so that its contents are a reading. */
    private boolean chestLoaded = true;
    /** Whether the ground from x 64 on, where the stored pits lie, is in chunks not loaded, so that no block there is read. */
    private boolean pitUnloaded;
    /** Residents whose patrol or feature visit the pit ended before a walk or a dig, in order. */
    private final List<ai.epic.core.api.actor.ActorId> released = new java.util.ArrayList<>();
    private long tick = 1L;

    @BeforeEach
    void useTheDatabase(final VillagerDatabase testDatabase) {
        this.database = testDatabase;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"minecraft:wooden_shovel", "minecraft:copper_shovel"})
    void sitesAsksCoreOnceAndDigsPicksUpAndStores(final String tool) {
        final VillagerDirtPit pit = this.pit();
        this.core.inventory.carry(this.miner.actorId(), tool, 1);
        this.core.inventory.droppedItems.add(DIRT);

        this.step(pit);
        assertEquals(1, this.core.survey.activityRequests.size(), "asked once for the site");
        assertEquals(VillagerBlockLogAsk.RADIUS_BLOCKS, this.core.survey.activityRequests.getFirst().radiusBlocks());
        assertTrue(pit.pits().isEmpty(), "no pit before Core answers");
        this.step(pit);
        final VillagerDirtPitStore.Pit begun = pit.pits().get(this.miner.villageKey()).getFirst();
        assertEquals(64, begun.surfaceY());
        assertTrue(Math.hypot(begun.x() - 10, begun.z()) > 48.0D, "outside the village");

        this.step(pit);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(begun.x() + 0.5D, this.core.worldActions.last().target().x());
        assertTrue(this.core.worldActions.last().constraints().naturalBlocksOnly(), "a player's dirt is left standing");
        assertEquals(tool, this.core.inventory.held.get(this.miner.actorId()).value());
        assertEquals(Set.of(this.miner.actorId()), pit.activeActorIds());
        final var original = this.core.worldActions.last();
        assertTrue(original.trackBreakDrops());
        final var dirt = this.drop(DIRT, 1);
        final UUID playerDirt = UUID.randomUUID();
        final Map<UUID, Integer> ground = new HashMap<>(Map.of(dirt.entityId(), 1, playerDirt, 16));
        this.core.worldActions.completeBreak(List.of(dirt));
        this.step(pit);
        final var pickup = this.core.inventory.pickups.getLast();
        assertEquals(original.requestId(), pickup.breakOrigin().orElseThrow());
        assertEquals(dirt.entityId(), pickup.exactItemEntity().orElseThrow());
        assertEquals(DIRT, pickup.preferredItem().orElseThrow());
        assertEquals(ground.remove(pickup.exactItemEntity().orElseThrow()).intValue(), pickup.maximumAmount());
        assertEquals(Map.of(playerDirt, 16), ground);
        this.core.inventory.completePickup(1);
        this.step(pit);
        assertEquals(2, this.core.worldActions.submissions.size());
        assertEquals(begun.x() + 1.5D, this.core.worldActions.last().target().x(), "the next cell along x");
        assertEquals(1, pit.pits().get(this.miner.villageKey()).getFirst().next());
        assertEquals(List.of(this.miner.villageKey() + ": dirt pit at " + begun.x() + ",64," + begun.z() + ", 1 of 60 cells done (dug or passed over)"),
            pit.lines(village -> village));
        assertEquals(1, this.core.survey.activityRequests.size());
    }

    @Test
    void collectsTheActualNativePitYieldAcrossMultipleEntitiesAndPartialCapacity() throws IOException {
        this.blocks.put("80,64,0", "minecraft:gravel");
        final var pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 0, 0, false, "minecraft:dirt"));
        this.step(pit);
        final var origin = this.core.worldActions.last().requestId();
        final ItemKey flint = new ItemKey("minecraft:flint");
        final var first = this.drop(flint, 3);
        final var second = this.drop(flint, 2);
        this.core.inventory.droppedItems.add(flint);
        this.core.worldActions.completeBreak(List.of(first, second));
        for (final var nativeStack : List.of(first, second)) {
            this.step(pit);
            final var request = this.core.inventory.pickups.getLast();
            assertEquals(origin, request.breakOrigin().orElseThrow());
            assertEquals(nativeStack.entityId(), request.exactItemEntity().orElseThrow());
            assertEquals(flint, request.preferredItem().orElseThrow());
            assertEquals(nativeStack.amount(), request.maximumAmount());
            this.core.inventory.completePickup(1);
        }
        this.step(pit);
        assertEquals(2, this.core.inventory.pickupsAsked);
        assertEquals(2, this.core.inventory.count(this.miner.actorId(), flint.value()));
        assertEquals(1, new VillagerDirtPitStore(this.database).load().get(this.miner.villageKey()).getFirst().next());
    }

    @Test
    void losingTheOriginalSandDuringApproachLeavesNearbySandAndContinuesTheSavedPit() throws IOException {
        final var sand = new ItemKey("minecraft:sand");
        this.blocks.put("81,64,0", sand.value());
        final var pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 1, 1, false, sand.value()));
        this.step(pit);
        final var origin = this.core.worldActions.last().requestId();
        final var originalSand = this.drop(sand, 1);
        this.core.inventory.droppedItems.add(sand);
        this.core.worldActions.completeBreak(List.of(originalSand));
        this.step(pit);
        final var request = this.core.inventory.pickups.getFirst();
        assertEquals(origin, request.breakOrigin().orElseThrow());
        assertEquals(originalSand.entityId(), request.exactItemEntity().orElseThrow());
        this.core.inventory.failPickup("item_gone");
        this.step(pit);
        this.tick += VillagerDirtPit.AFTER_FAILURE_TICKS;
        this.step(pit);
        assertEquals(1, this.core.inventory.pickupsAsked);
        assertEquals(0, this.core.inventory.count(this.miner.actorId(), sand.value()));
        assertEquals(82.5D, this.core.worldActions.last().target().x());
        assertEquals(2, new VillagerDirtPitStore(this.database).load().get(this.miner.villageKey()).getFirst().next());
    }

    @Test
    void oldPitWithAnAlreadyDugCellResumesWithoutClaimingOldSpoilByMaterial() throws IOException {
        this.blocks.put("81,64,0", "minecraft:air");
        this.core.inventory.droppedItems.add(DIRT);
        final var pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 1, 1, false, "minecraft:dirt"));
        this.step(pit);
        assertEquals(82.5D, this.core.worldActions.last().target().x());
        this.core.worldActions.complete(); // A completed break without retrievable native drop evidence.
        this.step(pit);
        assertEquals(0, this.core.inventory.pickupsAsked);
        assertEquals(83.5D, this.core.worldActions.last().target().x());
        assertEquals(3, new VillagerDirtPitStore(this.database).load().get(this.miner.villageKey()).getFirst().next());
    }

    @Test
    void aHoldDuringCommittingPickupLeavesTheRestOfTheOriginalYield() throws IOException {
        final var pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 0, 0, false, "minecraft:dirt"));
        this.step(pit);
        this.core.inventory.droppedItems.add(DIRT);
        this.core.worldActions.completeBreak(List.of(this.drop(DIRT, 1), this.drop(DIRT, 1)));
        this.step(pit);
        this.core.inventory.committing = true;
        assertTrue(pit.preempt(this.miner.actorId(), this.tick));
        this.core.inventory.completePickup(1);
        this.step(pit, Set.of(this.miner.actorId()), this.miner);
        assertEquals(1, this.core.inventory.pickupsAsked);
        assertEquals(1, this.core.inventory.count(this.miner.actorId(), DIRT.value()));
        assertTrue(pit.activeActorIds().isEmpty());
    }

    private WorldActionDrop drop(final ItemKey item, final int amount) {
        return new WorldActionDrop(UUID.randomUUID(),
            ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(this.miner.snapshot()).orElseThrow(),
            this.world.worldId(), item, amount);
    }

    @Test
    void aPlayerNearRefusesTheSiteAndTheNextIsAskedAbout() {
        final VillagerDirtPit pit = this.pit();
        this.core.survey.activityPlayers = List.of(new PlayerBlockActivity("Sam", 12, 3, List.of("minecraft:oak_planks"),
            0.0D, 64.0D, 0.0D, Instant.EPOCH, Instant.EPOCH, Optional.empty()));
        this.step(pit);
        this.step(pit);
        assertTrue(pit.pits().isEmpty());
        final var first = this.core.survey.activityRequests.getFirst().centre();
        this.core.survey.activityPlayers = List.of();
        this.tick += VillagerDirtPit.SITING_PERIOD_TICKS;
        this.step(pit);
        assertEquals(2, this.core.survey.activityRequests.size());
        final var second = this.core.survey.activityRequests.getLast().centre();
        assertFalse(first.x() == second.x() && first.z() == second.z(), "another candidate");
        this.step(pit);
        assertEquals(1, pit.pits().get(this.miner.villageKey()).size());
    }

    @Test
    void aLogCoreCannotReadTakesTheSite() {
        final VillagerDirtPit unread = this.pit();
        this.core.survey.activityRefusal = "block_log_unavailable";
        this.step(unread);
        assertEquals(1, unread.pits().get(this.miner.villageKey()).size(), "the block reads passed");
    }

    @Test
    void aReadCoreIsNotReadyForIsAskedAgain() {
        final VillagerDirtPit soon = this.pit();
        this.core.survey.activityRefusal = "block_activity_too_soon";
        this.step(soon);
        this.step(soon);
        assertTrue(soon.pits().isEmpty());
        assertTrue(this.core.survey.activityRequests.isEmpty());
        this.core.survey.activityRefusal = null;
        this.tick += 200L;
        this.step(soon);
        assertEquals(1, this.core.survey.activityRequests.size());
        this.step(soon);
        assertEquals(1, soon.pits().get(this.miner.villageKey()).size());
    }

    @Test
    void aFailedReadDoesNotRefuseASite() {
        final VillagerDirtPit failed = this.pit();
        this.core.survey.activityState = BlockActivityState.FAILED;
        this.step(failed);
        this.step(failed);
        assertEquals(1, failed.pits().get(this.miner.villageKey()).size());
    }

    @Test
    void atTheDirtCapNothingIsSitedOrDug() {
        this.chest.put(DIRT, 128);
        final VillagerDirtPit pit = this.pit();
        this.step(pit);
        this.step(pit);
        assertTrue(this.core.survey.activityRequests.isEmpty());
        assertTrue(pit.pits().isEmpty());
    }

    @Test
    void storesAllTheDirtItCanSpareAndTakesSandByHandButStoneOnlyWithAPickaxe() {
        this.chest.put(DIRT, 100);
        final VillagerDirtPit pit = this.pit();
        this.core.inventory.carry(this.miner.actorId(), "minecraft:dirt", 40);
        this.step(pit);
        assertEquals(ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
        assertEquals(38, this.core.inventory.transfers.getLast().amount(),
            "all it can spare of its 40, though the cap of 128 leaves room for 28: a cap stops the digging, not the storing");
        assertEquals(Optional.of(DIRT), VillagerDirtPit.yields("minecraft:grass_block", 0));
        assertEquals(Optional.of(new ItemKey("minecraft:sand")), VillagerDirtPit.yields("minecraft:sand", 0));
        assertEquals(Optional.of(new ItemKey("minecraft:clay_ball")), VillagerDirtPit.yields("minecraft:clay", 0));
        assertEquals(Optional.empty(), VillagerDirtPit.yields("minecraft:stone", 0), "no pickaxe, so the stone is left");
        assertEquals(Optional.of(new ItemKey("minecraft:cobblestone")), VillagerDirtPit.yields("minecraft:stone", 1));
        assertEquals(Optional.empty(), VillagerDirtPit.yields("minecraft:oak_planks", 4), "nothing a person builds with");
    }

    @Test
    void diggerKeepsItsAssignedRepairDirtAndCanStillDepositOtherMaterial() {
        this.chest.put(DIRT, 100);
        final var pit = this.pit();
        pit.repairLoad((actor, item) -> actor.equals(this.miner.actorId()) && item.equals(DIRT) ? 41 : 0);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:oak_planks", 2);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:dirt", 41);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:sand", 16);
        this.step(pit);
        final var deposit = this.core.inventory.transfers.getFirst();
        assertEquals(ContainerTransferDirection.DEPOSIT, deposit.direction());
        assertEquals("minecraft:sand", deposit.item().value());
        assertEquals(16, deposit.amount());
        this.core.inventory.completeTransfer();
        assertEquals(41, this.core.inventory.count(this.miner.actorId(), "minecraft:dirt"));
    }

    @Test
    void oneWithdrawalFeedsSuccessivePlacementsWithoutTheDiggerDepositingTheRemainder() {
        this.chest.put(DIRT, 100);
        final var pit = this.pit();
        final var actor = this.miner.actorId();
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.storageSlots.put(actor, List.of(new ai.epic.core.api.inventory.InventorySlotSnapshot(0, Optional.empty())));
        final var cells = new VillagerVillagePlans.Cells() {
            public Optional<String> blockData(final World world, final int x, final int y, final int z) {
                return Optional.of(blocks.getOrDefault(x + "," + y + "," + z, "minecraft:air"));
            }
            public boolean loaded(final World world, final int minX, final int minZ, final int maxX, final int maxZ) {
                return true;
            }
        };
        final var log = Logger.getLogger("test");
        final var plans = new VillagerVillagePlans(new VillagerVillagePlanStore(this.database), (w, x, z) -> List.of(),
            cells, (w, x, y, z) -> false, log);
        final var ground = new VillagerGroundDamage(null, plans::records, log);
        final var repairs = new VillagerRepairs(this.core.worldActions, this.core.inventory, this.core.capabilities,
            this.core.workOutcomes(), plans, cells, ignored -> { }, Instant::now, log, ground);
        final var storehouse = new VillagerStorehouse(this.core.inventory, this.core.workOutcomes(), this.catalog,
            (w, x, y, z) -> this.chest, worker -> ai.epic.core.api.ApiResult.success(repairs.wishes(worker)), ignored -> { }, log);
        pit.repairLoad(repairs::reservedGround);
        final var capture = VillagerResidentViews.capture(this.tick, this.miner);
        ground.exploded(capture.villages().values(), this.world.worldId(), java.util.stream.IntStream.range(10, 45)
            .mapToObj(x -> new VillagerGroundDamage.Removed(x, 63, 0, DIRT.value())).toList());
        repairs.damageFromMob(this.miner.villageKey());
        repairs.tick(this.tick, capture, Set.of(), Map.of());
        storehouse.tick(this.tick, capture, Set.of(), Set.of());
        assertEquals(35, this.core.inventory.transfers.getFirst().amount());
        assertEquals(ContainerTransferDirection.WITHDRAW, this.core.inventory.transfers.getFirst().direction());
        this.core.inventory.completeTransfer();
        for (int done = 0; done < 4; done++) {
            this.tick += VillagerRepairs.CHECK_PERIOD_TICKS;
            repairs.tick(this.tick, capture, Set.of(), Map.of());
            final var placed = this.core.worldActions.last();
            assertEquals(actor, placed.actorId());
            assertEquals(WorldActionKind.PLACE_BLOCK, placed.kind());
            assertEquals(10 + done, (int) Math.floor(placed.target().x()));
            this.core.worldActions.complete();
            this.blocks.put((10 + done) + ",63,0", DIRT.value());
            this.core.inventory.carry(actor, DIRT.value(), 34 - done);
            repairs.tick(++this.tick, capture, Set.of(), Map.of("field work", Set.of(actor)));
            // Let the independent deposit picker actually run, even without an external busy flag for the builder.
            pit.tick(this.tick, capture, Set.of(), Set.of());
            assertEquals(1, this.core.inventory.transfers.size(), "the one withdrawal remains the only chest request");
        }
    }

    @Test
    void aDiggersRealSurplusAboveItsAssignedLoadStillGoesToTheChest() {
        this.chest.put(DIRT, 100);
        final var pit = this.pit();
        pit.repairLoad((actor, item) -> item.equals(DIRT) ? 41 : 0);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:oak_planks", 2);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:dirt", 57);
        this.step(pit);
        final var deposit = this.core.inventory.transfers.getFirst();
        assertEquals(DIRT, deposit.item());
        assertEquals(16, deposit.amount());
        this.core.inventory.completeTransfer();
        assertEquals(41, this.core.inventory.count(this.miner.actorId(), "minecraft:dirt"));
    }

    @Test
    void aChestWithNoPlaceToStandByItIsPassedOverAWhile() throws IOException {
        // Live 2026-11-30, the test server: Firholt's digger was refused at one chest with no stand point again and again.
        this.chest.put(DIRT, 100);
        final VillagerDirtPit pit = this.pit();
        this.core.inventory.carry(this.miner.actorId(), "minecraft:dirt", 40);
        this.core.inventory.transferRefusal = ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, VillagerQuarry.NO_STANDPOINT, "fixture");

        this.step(pit);

        final var chest = this.catalog.features(this.miner.villageKey(), VillagerVillageFeatureKind.STORAGE).getFirst();
        assertTrue(this.catalog.passedOver(chest), "the next deposit takes another chest");
    }

    @Test
    void theStoringIsSaidOnlyOnceTheGoodsAreInTheChest() {
        // Live 2026-11-15, 22:49:56: "Digger Leon stores minecraft:dirt x2" was logged as Core was asked, while he stood
        // trapped 140 blocks from the chest; Core moves goods only once the body is there, and his walk could not get there.
        final List<String> lines = new java.util.ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                lines.add(record.getMessage());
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
            this.chest.put(DIRT, 100);
            final VillagerDirtPit pit = this.pit();
            this.core.inventory.carry(this.miner.actorId(), "minecraft:dirt", 40);
            this.step(pit);
            assertTrue(lines.stream().anyMatch(line -> line.contains(" goes to store minecraft:dirt x38 at 12,64,0")), lines.toString());
            assertFalse(lines.stream().anyMatch(line -> line.contains(" stored ")), "nothing is stored by the asking");
            this.core.inventory.failTransfer("approach_failed");
            this.step(pit);
            assertFalse(lines.stream().anyMatch(line -> line.contains(" stored ")), "nor by a walk that never got there");
            assertEquals(40, this.core.inventory.count(this.miner.actorId(), "minecraft:dirt"), "it still carries its dirt");

            this.tick += VillagerDirtPit.AFTER_FAILURE_TICKS;
            this.catalog.observe(this.miner.villageKey(), this.world.world(), List.of(
                new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 14, 64, 0)
            ), this.tick);
            this.step(pit);
            this.core.inventory.completeTransfer();
            this.step(pit);
            assertTrue(lines.stream().anyMatch(line -> line.contains(" stored minecraft:dirt x38 at ")), lines.toString());
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void aPlayersBlockIsPassedAndLeftAndAHoldCancelsADig() throws IOException {
        final VillagerDirtPit pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 0, 0, false, VillagerDirtPitLayout.DROP));
        this.step(pit);
        this.core.worldActions.fail("player_placed");
        this.step(pit);
        assertEquals(81.5D, this.core.worldActions.last().target().x(), "dug on around it");
        assertEquals(1, pit.pits().get(this.miner.villageKey()).getFirst().next());

        assertTrue(pit.preempt(this.miner.actorId(), this.tick));
        assertTrue(pit.activeActorIds().isEmpty());
        assertEquals(1, this.core.worldActions.cancelled.size());
        assertEquals(1, pit.pits().get(this.miner.villageKey()).getFirst().next(), "the cell is left for the next step");
        assertFalse(pit.preempt(this.miner.actorId(), this.tick));
    }

    @Test
    void aSpentPitRemainsOpenWhileTheVillageAsksForItsNextSite() throws IOException {
        this.below = "minecraft:stone";
        final VillagerDirtPit pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 25, 0, false, VillagerDirtPitLayout.DROP));
        this.step(pit);
        assertTrue(pit.pits().get(this.miner.villageKey()).getFirst().spent());
        assertTrue(pit.lines(village -> village).getFirst().endsWith(", spent"));
        this.step(pit);
        assertEquals(1, this.core.survey.activityRequests.size());
        assertTrue(this.core.worldActions.submissions.isEmpty());
    }

    @Test
    void spentPitsRemainRecordedWhenStockDemandJustifiesAnotherSafeSite() throws IOException {
        final VillagerDirtPit pit = this.stored(
            new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 60, 0, true, VillagerDirtPitLayout.DROP),
            new VillagerDirtPitStore.Pit(1, this.world.worldId(), 87, 0, 64, 60, 0, true, VillagerDirtPitLayout.DROP),
            new VillagerDirtPitStore.Pit(2, this.world.worldId(), 94, 0, 64, 60, 0, true, VillagerDirtPitLayout.DROP));
        this.step(pit);
        this.step(pit);
        this.step(pit);
        final var history = pit.pits().get(this.miner.villageKey());
        assertEquals(4, history.size());
        assertTrue(history.subList(0,3).stream().allMatch(VillagerDirtPitStore.Pit::spent));
        assertFalse(history.getLast().spent());
        assertTrue(this.core.worldActions.submissions.stream().noneMatch(request -> request.kind() == WorldActionKind.PLACE_BLOCK));
    }

    @Test
    void withNoBlockLogThreeSpentPitsGetNoFourth() throws IOException {
        // Minds, as director, 2026-11-15: a fourth pit only on the block log's own answer.
        final VillagerDirtPit three = this.stored(
            new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 60, 0, true, VillagerDirtPitLayout.DROP),
            new VillagerDirtPitStore.Pit(1, this.world.worldId(), 87, 0, 64, 60, 0, true, VillagerDirtPitLayout.DROP),
            new VillagerDirtPitStore.Pit(2, this.world.worldId(), 94, 0, 64, 60, 0, true, VillagerDirtPitLayout.DROP));
        this.core.survey.activityRefusal = "block_log_unavailable";
        this.tick += 1_000L;
        for (int look = 0; look < 6; look++) {
            this.step(three);
        }
        assertEquals(3, three.pits().get(this.miner.villageKey()).size(), "no CoreProtect: no fourth pit");
    }

    @Test
    void aFarSpentPitCountsTowardNoLimit() throws IOException {
        // "Stop counting far pits".
        final VillagerDirtPit pits = this.stored(
            new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 60, 0, true, VillagerDirtPitLayout.DROP),
            new VillagerDirtPitStore.Pit(1, this.world.worldId(), 87, 0, 64, 60, 0, true, VillagerDirtPitLayout.DROP),
            new VillagerDirtPitStore.Pit(2, this.world.worldId(), 94, 0, 64 + ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB + 8, 60, 0,
                true, VillagerDirtPitLayout.DROP));
        final int asked = this.core.survey.activityRequests.size();
        this.tick += 1_000L;
        this.step(pits);
        this.step(pits);
        assertEquals(asked + 1, this.core.survey.activityRequests.size(), "two unfilled within the band and one far: a third is sited");
    }

    @Test
    void aPitsCellsAreNeverGroundToMendAndPitsSurviveARestart() throws IOException {
        final VillagerDirtPit pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 7, 3, false, VillagerDirtPitLayout.DROP));
        assertTrue(pit.contains(this.miner.villageKey(), 82, 63, 2));
        assertFalse(pit.contains(this.miner.villageKey(), 86, 63, 2));
        assertFalse(pit.contains("another-village", 82, 63, 2));
        assertEquals(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 7, 3, false, VillagerDirtPitLayout.DROP),
            new VillagerDirtPitStore(this.database).load().get(this.miner.villageKey()).getFirst());

        final VillagerGroundDamage ground = new VillagerGroundDamage(null, (village, x, y, z) -> false, Logger.getLogger("test"));
        ground.ignoring(pit::contains);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.miner);
        assertEquals(0, ground.exploded(capture.villages().values(), this.world.worldId(),
            List.of(new VillagerGroundDamage.Removed(82, 63, 2, "minecraft:dirt"))));
    }

    @Test
    void aSpentSandPitKeepsItsExcavationAfterRestartWithoutAPlacementOrStockRequest() throws IOException {
        final String village = this.miner.villageKey();
        this.blocks.put("80,64,0", "minecraft:air");
        final var saved = new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 60, 0, true, "minecraft:sand");
        this.stored(saved);
        final var restored = this.pit();
        assertEquals(saved, restored.pits().get(village).getFirst());
        this.step(restored);
        assertTrue(restored.lines(key -> key).getFirst().endsWith(", spent"));
        assertEquals("minecraft:air", this.blocks.get("80,64,0"));
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(this.core.inventory.transfers.isEmpty());
    }

    @Test
    void readsAvailableShovelsOnceForTheAssignedWorkerAndNeverForABystander() throws IOException {
        final var actor = this.miner.actorId();
        final var identity = this.miner.resident().identityId();
        final var reserved = new ItemKey("minecraft:iron_shovel");
        final var ledger = new VillagerObligations(new VillagerObligationStore(this.database), () -> 0L, Logger.getLogger("test"));
        ledger.receiving(new ExchangeRequestId(UUID.randomUUID()), VillagerRequestId.random(), identity, UUID.randomUUID(),
            List.of(new VillagerObligations.Line(reserved, 1, VillagerObligationStore.Purpose.MATERIAL)));
        final var inventory = new VillagerObligationReads(ledger).inventory(this.core.inventory,
            id -> id.equals(actor) ? Optional.of(identity) : Optional.empty());
        new VillagerDirtPitStore(this.database).save(this.miner.villageKey(),
            new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 0, 0, false, VillagerDirtPitLayout.DROP));
        final var pit = this.pit(inventory);
        final var bystander = this.resident(20, "baker");
        this.step(pit, Set.of(actor, bystander.actorId()), this.miner, bystander);
        this.core.inventory.snapshotReads.clear();
        this.core.inventory.aggregateReads.clear();
        assertTrue(pit.wishes(bystander.actorId()).isEmpty());
        this.core.inventory.carry(actor, reserved.value(), 1);
        assertEquals(VillagerDirtPit.SHOVELS, pit.wishes(actor).getFirst().accepted());
        this.core.inventory.unreadable.add(actor);
        assertEquals(VillagerWishKind.WANT, pit.wishes(actor).getFirst().kind());
        this.core.inventory.unreadable.clear();
        for (ItemKey shovel : VillagerDirtPit.SHOVELS) {
            int owed = shovel.equals(reserved) ? 1 : 0;
            this.core.inventory.carry(actor, shovel.value(), owed + 1);
            assertTrue(pit.wishes(actor).isEmpty(), shovel.value());
            this.core.inventory.carry(actor, shovel.value(), owed);
        }
        assertEquals(1, this.core.inventory.count(actor, reserved.value()));
        assertEquals(Map.of(), this.core.inventory.snapshotReads, "a shovel wish needs no slots or components");
        // One read for the reserved shovel, one while unreadable, then one for each kind of shovel.
        assertEquals(Map.of(actor, VillagerDirtPit.SHOVELS.size() + 2), this.core.inventory.aggregateReads);
        assertTrue(this.core.worldActions.submissions.isEmpty(), "the held worker only stated a wish");
    }

    @Test
    void aDiggerWithoutAShovelWantsOne() throws IOException {
        final VillagerDirtPit pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 0, 0, false, VillagerDirtPitLayout.DROP));
        assertTrue(pit.wishes(this.miner.actorId()).isEmpty(), "nobody digs yet");
        this.step(pit);
        assertEquals(VillagerWishKind.WANT, pit.wishes(this.miner.actorId()).getFirst().kind());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_shovel", 1);
        assertTrue(pit.wishes(this.miner.actorId()).isEmpty());
    }

    @Test
    void thePitsOwnDiggerHoldsItsShovelForThePitWhileItHasCellsToDig() throws IOException {
        // Live 2026-11-29 on the test server: Stonefield's only miner, who also digs its dirt pit, paid for a stone pickaxe with his
        // wooden shovel, bought one back and paid with it again: no role keeps a shovel, so it counted as all spare.
        final VillagerResidentView baker = this.resident(20, "baker");
        final ItemKey wooden = new ItemKey("minecraft:wooden_shovel");
        final ItemKey stone = new ItemKey("minecraft:stone_shovel");
        final VillagerDirtPit pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 0, 0, false, VillagerDirtPitLayout.DROP));
        this.core.inventory.carry(this.miner.actorId(), wooden.value(), 1);
        this.core.inventory.carry(baker.actorId(), wooden.value(), 1);
        assertTrue(pit.reservedTools(this.miner.actorId()).isEmpty(), "nobody is known to dig before the first check");

        this.step(pit, Set.of(), this.miner, baker);
        assertEquals(Set.of(this.miner.actorId()), pit.activeActorIds());
        assertEquals(Set.of(wooden), pit.reservedTools(this.miner.actorId()));
        assertTrue(pit.reservedTools(baker.actorId()).isEmpty(), "who would only help out holds no shovel for the pit");
        // While its step runs the village is not looked at for a digger, and the shovel is still the pit's.
        this.step(pit, Set.of(), this.miner, baker);
        assertEquals(Set.of(wooden), pit.reservedTools(this.miner.actorId()));
        this.core.inventory.carry(this.miner.actorId(), stone.value(), 1);
        assertEquals(Set.of(stone), pit.reservedTools(this.miner.actorId()), "the one it takes in hand to dig");
        this.core.inventory.carry(this.miner.actorId(), stone.value(), 0);
        this.core.inventory.carry(this.miner.actorId(), wooden.value(), 0);
        assertTrue(pit.reservedTools(this.miner.actorId()).isEmpty());
        pit.stop();
        this.core.inventory.carry(this.miner.actorId(), wooden.value(), 1);
        assertTrue(pit.reservedTools(this.miner.actorId()).isEmpty(), "a stop forgets who digs");
    }

    @Test
    void theMinerDigsWhenFreeElseAnotherFreeResidentButNeverAGuard() throws IOException {
        final VillagerResidentView baker = this.resident(20, "baker");
        final VillagerResidentView guard = this.resident(30, "guard");
        final VillagerDirtPit pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 0, 0, false, VillagerDirtPitLayout.DROP));

        this.step(pit, Set.of(), this.miner, baker, guard);
        assertEquals(Set.of(this.miner.actorId()), pit.activeActorIds(), "the miner first, and one digger only");
        this.step(pit, Set.of(), this.miner, baker, guard);
        assertEquals(1, this.core.worldActions.submissions.size(), "nobody joins a step under way");
        assertTrue(pit.preempt(this.miner.actorId(), this.tick));

        this.tick += 1_000L;
        this.step(pit, Set.of(this.miner.actorId()), this.miner, baker, guard);
        assertEquals(Set.of(baker.actorId()), pit.activeActorIds(), "a free resident while the miner works elsewhere");
        assertTrue(pit.wishes(baker.actorId()).isEmpty(), "only the miner wants the shovel");
        assertFalse(pit.wishes(this.miner.actorId()).isEmpty());
        assertTrue(pit.preempt(baker.actorId(), this.tick));

        this.tick += 1_000L;
        this.step(pit, Set.of(this.miner.actorId(), baker.actorId()), this.miner, baker, guard);
        assertTrue(pit.activeActorIds().isEmpty(), "a guard does not dig, and nobody is taken from other work");
    }

    @Test
    void theStandInComesBeforeOtherResidents() {
        final VillagerResidentView baker = this.resident(20, "baker");
        final VillagerResidentView shepherd = this.resident(30, "shepherd");
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, shepherd);
        final VillagerResidentView standIn = VillagerQuarry.standInMiner(baker, capture) ? baker : shepherd;
        assertTrue(VillagerQuarry.standInMiner(standIn, capture));
        assertEquals(standIn.actorId(), VillagerDirtPit.digger(List.of(baker, shepherd), capture).orElseThrow().actorId());
        assertEquals(this.miner.actorId(), VillagerDirtPit.digger(List.of(baker, shepherd, this.miner),
            VillagerResidentViews.capture(1L, baker, shepherd, this.miner)).orElseThrow().actorId());
        assertTrue(VillagerDirtPit.digger(List.of(), capture).isEmpty());
    }

    @Test
    void theLastDiggerStoresItsDirtWhenThePitPassesOn() throws IOException {
        final VillagerResidentView baker = this.resident(20, "baker");
        final VillagerDirtPit pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 0, 0, false, VillagerDirtPitLayout.DROP));
        this.step(pit, Set.of(this.miner.actorId()), this.miner, baker);
        assertEquals(Set.of(baker.actorId()), pit.activeActorIds());
        assertTrue(pit.preempt(baker.actorId(), this.tick));
        this.core.inventory.carry(baker.actorId(), "minecraft:dirt", 3);

        // "Keep the turn": while the village is short the digger at the pit digs on, the miner free or not.
        this.tick += 1_000L;
        final int before = this.core.worldActions.submissions.size();
        this.step(pit, Set.of(), this.miner, baker);
        assertTrue(this.core.worldActions.submissions.size() > before, "it digs the next cell");
        assertEquals(baker.actorId(), this.core.worldActions.last().actorId(), "the baker keeps the turn");

        // Once the village no longer needs dirt it stores all it holds in one trip.
        assertTrue(pit.preempt(baker.actorId(), this.tick));
        this.chest.put(DIRT, 128);
        this.tick += 1_000L;
        this.step(pit, Set.of(), this.miner, baker);
        assertEquals(ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
        assertEquals(baker.actorId(), this.core.inventory.transfers.getLast().actorId());
        assertEquals(ai.epic.villagers.role.VillagerNeedsPolicy.spare("baker", Map.of(DIRT, 3), DIRT),
            this.core.inventory.transfers.getLast().amount(), "what it does not keep for its own door");
    }

    @Test
    void aVillageThatDigsNothingSaysWhyOnceForEachReason() throws IOException {
        // Live 2026-11-29 on the test server: Stonefield's pit dug nothing for 1 h 56 min and no line said why.
        final List<String> lines = this.idleLines();
        final VillagerResidentView baker = this.resident(20, "baker");
        final java.util.Set<ai.epic.core.api.actor.ActorId> atQuarry = new java.util.HashSet<>();
        this.chest.put(DIRT, 128);
        final VillagerDirtPit pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 0, 0, false, VillagerDirtPitLayout.DROP));
        pit.quarrySessions(() -> atQuarry);
        final String village = "Village " + this.miner.villageKey() + " digs no minecraft:dirt: ";

        this.step(pit, Set.of(), this.miner, baker);
        this.step(pit, Set.of(), this.miner, baker);
        assertEquals(List.of(village + "its chests are not short of it."), lines);

        this.chestLoaded = false;
        this.tick += VillagerStorehouseStock.REFRESH_TICKS;
        this.step(pit, Set.of(), this.miner, baker);
        this.step(pit, Set.of(), this.miner, baker);
        assertEquals(village + "not every chest of the village is read, so what they hold is not known.", lines.getLast());
        assertEquals(2, lines.size());

        this.chestLoaded = true;
        this.chest.put(DIRT, 0);
        this.tick += VillagerStorehouseStock.REFRESH_TICKS;
        atQuarry.add(this.miner.actorId());
        final Set<ai.epic.core.api.actor.ActorId> everybody = Set.of(this.miner.actorId(), baker.actorId());
        this.step(pit, everybody, this.miner, baker);
        this.step(pit, everybody, this.miner, baker);
        assertEquals(village + "its miner Resident10 is at its quarry work and no other resident is free.", lines.getLast());
        assertEquals(3, lines.size());

        atQuarry.clear();
        this.step(pit, everybody, this.miner, baker);
        this.step(pit, everybody, this.miner, baker);
        assertEquals(village + "other work or another owner has each of its residents who may dig.", lines.getLast());
        assertEquals(4, lines.size());

        // The miner at its quarry work is the host's to keep; any other free resident digs, as the header's rule says.
        atQuarry.add(this.miner.actorId());
        this.step(pit, Set.of(this.miner.actorId()), this.miner, baker);
        assertEquals(Set.of(baker.actorId()), pit.activeActorIds());
        assertEquals(4, lines.size(), "a village that digs says nothing of the kind");
    }

    @Test
    void aVillageWithNoSiteForItsPitSaysSoOnce() {
        final List<String> lines = this.idleLines();
        final VillagerDirtPit pit = this.pit();
        this.core.survey.activityPlayers = List.of(new PlayerBlockActivity("Sam", 12, 3, List.of("minecraft:oak_planks"),
            0.0D, 64.0D, 0.0D, Instant.EPOCH, Instant.EPOCH, Optional.empty()));
        this.step(pit);
        assertTrue(lines.isEmpty(), "a site is being asked about");
        this.step(pit);
        this.step(pit);
        assertEquals(List.of("Village " + this.miner.villageKey()
            + " digs no minecraft:dirt: it has no pit near its height and has found no site for one."), lines);
    }

    @Test
    void anUnloadedNextCellWalksTheDiggerToThePitAndBreaksNothingFromAfar() throws IOException {
        // Live 2026-11-30 on the test server: "Village ... digs no minecraft:dirt: its pit's next cell at 708,74,-1077 is not loaded.",
        // 142 such lines in two hours and four cells dug, the pits 50 to 90 blocks from the houses and nobody walked there.
        final List<String> lines = this.linesWith("dirt pit at 80,64,0");
        final VillagerDirtPit pit = this.farPit();

        this.step(pit);
        assertEquals(1, this.core.navigation.submissions.size(), "one durable goal");
        final var walk = this.core.navigation.submissions.getFirst();
        assertEquals(this.miner.actorId(), walk.actorId());
        assertEquals(82.5D, walk.target().x(), "beside the middle of the pit's stepped side");
        assertEquals(65.0D, walk.target().y(), "feet on the ground at the pit's rim");
        assertEquals(-0.5D, walk.target().z());
        assertEquals(VillagerTreeApproach.NEAR_BASE, walk.arrival(), "a place to stand near it, as by an unloaded root");
        assertEquals(ai.epic.core.api.navigation.NavigationPriority.ROUTINE, walk.priority());
        assertFalse(walk.constraints().allowWater(), "a dry village walk");
        assertEquals(List.of(this.miner.actorId()), this.released, "its patrol or stroll ends before the walk");
        assertTrue(this.core.worldActions.submissions.isEmpty(), "the cell cannot be read, so no break is asked");
        assertEquals(List.of("Digger Resident10 walks to its village's dirt pit at 80,64,0, whose next cell at 80,64,0 is not loaded"
            + " (actor=" + this.miner.actorId() + " walk=" + this.walk(0).value() + ")."), lines);

        // Whether the host counts the walker busy by the pit's own report or not, nothing is asked twice while it walks.
        this.step(pit, Set.of(this.miner.actorId()), this.miner);
        this.step(pit);
        assertEquals(1, this.core.navigation.submissions.size());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(this.core.navigation.cancelled.isEmpty());
        assertEquals(1, lines.size());
    }

    @Test
    void theWalkingDiggerIsDrivenByTheDirtPit() throws IOException {
        final VillagerResidentView baker = this.resident(20, "baker");
        final VillagerDirtPit pit = this.farPit();
        assertTrue(pit.activeActorIds().isEmpty());
        this.step(pit, Set.of(), this.miner, baker);
        assertEquals(Set.of(this.miner.actorId()), pit.activeActorIds(), "the miner walks, and the pit drives it");
        this.step(pit, Set.of(this.miner.actorId()), this.miner, baker);
        assertEquals(Set.of(this.miner.actorId()), pit.activeActorIds(), "one digger a village: nobody else is sent after it");
        assertEquals(1, this.core.navigation.submissions.size());
    }

    @Test
    void theDiggerThatArrivesDigsThePitsNextCellOnThatPass() throws IOException {
        final VillagerDirtPit pit = this.farPit();
        this.step(pit);
        // Core loads the ground round the body. The pass that sees the arrival still has the digger busy by the pit's
        // own report, as the host counts it; the dig is asked on that pass and not left to a later check.
        this.core.navigation.arrive(this.walk(0));
        this.pitUnloaded = false;
        this.step(pit, Set.of(this.miner.actorId()), this.miner);
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(this.miner.actorId(), this.core.worldActions.last().actorId());
        assertEquals(80.5D, this.core.worldActions.last().target().x(), "the pit's next cell");
        assertEquals(Set.of(this.miner.actorId()), pit.activeActorIds(), "now by its dig");
        assertEquals(1, this.core.navigation.submissions.size(), "one walk, and Core's own approach to the dig after it");
    }

    @Test
    void aDiggerThatArrivesAtAPitItsVillageNoLongerDigsBreaksNothing() throws IOException {
        final VillagerDirtPit pit = this.farPit();
        this.step(pit);
        // The chests reached their cap while it walked: a cap stops the digging, and an arrival does not start it.
        this.chest.put(DIRT, 128);
        this.tick += VillagerStorehouseStock.REFRESH_TICKS;
        this.core.navigation.arrive(this.walk(0));
        this.pitUnloaded = false;
        this.step(pit, Set.of(this.miner.actorId()), this.miner);
        this.step(pit);
        assertEquals(1, this.core.navigation.submissions.size());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(pit.activeActorIds().isEmpty());
    }

    @Test
    void aWalkThatDoesNotGetThereRestsThePitAndSaysWhyOnceForEachReason() throws IOException {
        final List<String> lines = this.linesWith("did not get it there");
        final String walked = "Digger Resident10's walk to its village's dirt pit at 80,64,0 did not get it there: ";
        final String rests = "; the pit rests 300 s before a walk goes there again.";
        final VillagerDirtPit pit = this.farPit();

        this.step(pit);
        this.core.navigation.failForWorldData(this.walk(0));
        final long failedAt = this.tick;
        this.step(pit);
        assertTrue(pit.activeActorIds().isEmpty(), "the walk is over");
        assertEquals(List.of(walked + "incomplete_world_data" + rests), lines, "with Core's own reason");
        this.tick = failedAt + VillagerDirtPit.AFTER_WALK_TICKS - VillagerDirtPit.CHECK_PERIOD_TICKS;
        this.step(pit);
        assertEquals(1, this.core.navigation.submissions.size(), "the pit rests: no walk goes there again yet");

        // After the rest it is walked again; a walk that ends the same way rests the pit again and says nothing new.
        this.step(pit);
        assertEquals(2, this.core.navigation.submissions.size());
        this.core.navigation.failForWorldData(this.walk(1));
        this.step(pit);
        this.step(pit);
        assertEquals(2, this.core.navigation.submissions.size());
        assertEquals(1, lines.size(), "the same reason is said once");

        // A walk that arrives where the ground is still not loaded rests the pit too, for another reason.
        this.tick += VillagerDirtPit.AFTER_WALK_TICKS;
        this.step(pit);
        assertEquals(3, this.core.navigation.submissions.size());
        this.core.navigation.arrive(this.walk(2));
        this.step(pit, Set.of(this.miner.actorId()), this.miner);
        this.step(pit);
        assertEquals(walked + "it arrived and the pit's next cell at 80,64,0 is still not loaded" + rests, lines.getLast());
        assertEquals(2, lines.size());
        assertEquals(3, this.core.navigation.submissions.size());
        assertTrue(this.core.worldActions.submissions.isEmpty());
    }

    @Test
    void aWalkThatRunsTooLongIsCancelledInCoreAndRestsThePit() throws IOException {
        final List<String> lines = this.linesWith("did not get it there");
        final VillagerDirtPit pit = this.farPit();
        this.step(pit);
        this.tick += VillagerDirtPitWalks.WALK_TIMEOUT_TICKS - 2 * VillagerDirtPit.CHECK_PERIOD_TICKS;
        this.step(pit, Set.of(this.miner.actorId()), this.miner);
        assertTrue(this.core.navigation.cancelled.isEmpty(), "not yet overdue");
        this.step(pit, Set.of(this.miner.actorId()), this.miner);
        assertEquals(List.of(this.walk(0)), this.core.navigation.cancelled, "Core would keep walking a request nobody follows");
        assertTrue(pit.activeActorIds().isEmpty());
        assertEquals(List.of("Digger Resident10's walk to its village's dirt pit at 80,64,0 did not get it there: it ran longer than"
            + " 120 s; the pit rests 300 s before a walk goes there again."), lines);
        this.step(pit);
        assertEquals(1, this.core.navigation.submissions.size(), "the pit rests");
    }

    @Test
    void aHoldCancelsTheWalkAndThePitDoesNotRestForIt() throws IOException {
        final VillagerDirtPit pit = this.farPit();
        this.step(pit);
        assertEquals(Set.of(this.miner.actorId()), pit.activeActorIds());

        assertTrue(pit.preempt(this.miner.actorId(), this.tick));
        assertEquals(List.of(this.walk(0)), this.core.navigation.cancelled, "cancelled in Core");
        assertTrue(pit.activeActorIds().isEmpty(), "the other owner has it at once");
        assertFalse(pit.preempt(this.miner.actorId(), this.tick));

        // While the other owner has it nobody is walked; once it is free again the pit asks at its next check.
        this.step(pit, Set.of(this.miner.actorId()), this.miner);
        assertEquals(1, this.core.navigation.submissions.size());
        this.step(pit);
        assertEquals(2, this.core.navigation.submissions.size(), "nothing rested");
    }

    @Test
    void theEndOfTheDiggersDayAnAlarmAndAStopCancelTheWalk() throws IOException {
        final List<String> lines = this.linesWith("Dirt pit walk in village");
        final String cut = "Dirt pit walk in village " + this.miner.villageKey() + " cut short: ";
        final VillagerDirtPit pit = this.farPit();

        this.step(pit);
        this.step(pit, Set.of(), VillagerResidentViews.withPhase(this.miner, VillagerDailyPhase.RETURNING_HOME, false));
        assertEquals(List.of(this.walk(0)), this.core.navigation.cancelled);
        assertTrue(pit.activeActorIds().isEmpty());
        assertEquals(List.of(cut + "its digger is no longer awake and off duty."), lines);

        this.step(pit);
        assertEquals(2, this.core.navigation.submissions.size(), "nothing rested: the next day's check walks it again");
        pit.tick(this.tick, VillagerResidentViews.capture(this.tick, this.miner), Set.of(this.miner.villageKey()), Set.of());
        assertEquals(List.of(this.walk(0), this.walk(1)), this.core.navigation.cancelled);
        assertEquals(cut + "its village's alarm is up or its errand is held.", lines.getLast());

        this.tick += VillagerDirtPit.CHECK_PERIOD_TICKS;
        this.step(pit);
        assertEquals(3, this.core.navigation.submissions.size());
        pit.stop();
        assertEquals(List.of(this.walk(0), this.walk(1), this.walk(2)), this.core.navigation.cancelled);
        assertTrue(pit.activeActorIds().isEmpty());
    }

    @Test
    void aWalkCoreRefusesRestsThePitAsARefusedDigDoesAndIsSaidOnce() throws IOException {
        final List<String> lines = this.linesWith("waits: Core refused");
        final VillagerDirtPit pit = this.farPit();
        // Another request still drives the digger: Core takes one navigation request an actor.
        this.core.navigation.submit(VillagerNavigationRequests.visit(this.miner.actorId(), this.world.location(12.5D, 64.0D, 0.5D),
            ai.epic.core.api.navigation.NavigationPriority.ROUTINE));
        this.step(pit);
        this.step(pit);
        assertEquals(2, this.core.navigation.submissions.size(), "the pit rests after the refusal");
        assertTrue(pit.activeActorIds().isEmpty());
        this.tick += VillagerDirtPit.AFTER_FAILURE_TICKS;
        this.step(pit);
        assertEquals(3, this.core.navigation.submissions.size(), "and asks again after it");
        assertEquals(List.of("Digger Resident10's walk to its village's dirt pit at 80,64,0 waits: Core refused"
            + " actor_navigation_active."), lines);
    }

    @Test
    void withNoNavigationServiceAVillageWhosePitIsNotLoadedSaysItWaits() throws IOException {
        final List<String> lines = this.idleLines();
        this.pitUnloaded = true;
        final VillagerDirtPit pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 0, 0, false, VillagerDirtPitLayout.DROP));
        this.step(pit);
        this.step(pit);
        assertEquals(List.of("Village " + this.miner.villageKey() + " digs no minecraft:dirt: its pit's next cell at 80,64,0 is not loaded."),
            lines);
        assertTrue(this.core.navigation.submissions.isEmpty());
        assertTrue(pit.activeActorIds().isEmpty());
    }

    /** A village's pit at 80,64,0 with nothing dug, in ground not loaded, and Core's navigation bound as the host binds it. */
    private VillagerDirtPit farPit() throws IOException {
        this.pitUnloaded = true;
        final VillagerDirtPit pit = this.stored(new VillagerDirtPitStore.Pit(0, this.world.worldId(), 80, 0, 64, 0, 0, false, VillagerDirtPitLayout.DROP));
        pit.navigation(this.core.navigation);
        return pit;
    }

    /** @return the miner's walk requests in the order Core took them */
    private ai.epic.core.api.navigation.NavigationRequestId walk(final int index) {
        return this.core.navigation.requestsFor(this.miner.actorId()).get(index);
    }

    /** The handler {@link #idleLines} or {@link #linesWith} added, taken off the shared test logger after the test. */
    private java.util.logging.Handler idleHandler;

    @org.junit.jupiter.api.AfterEach
    void stopCollectingIdleLines() {
        if (this.idleHandler != null) {
            Logger.getLogger("test").removeHandler(this.idleHandler);
        }
    }

    /** Collects the lines that say why a village digs nothing, until the test ends. */
    private List<String> idleLines() {
        return this.linesWith(" digs no ");
    }

    /** Collects the logged lines that hold a text, until the test ends; one collector a test. */
    private List<String> linesWith(final String text) {
        final List<String> lines = new java.util.ArrayList<>();
        this.idleHandler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                if (record.getMessage().contains(text)) {
                    lines.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger.getLogger("test").addHandler(this.idleHandler);
        return lines;
    }

    private VillagerResidentView resident(final int bedX, final String profession) {
        return VillagerResidentViews.view(this.world, bedX, profession, VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    }

    private VillagerDirtPit stored(final VillagerDirtPitStore.Pit... pits) throws IOException {
        final VillagerDirtPitStore store = new VillagerDirtPitStore(this.database);
        for (VillagerDirtPitStore.Pit pit : pits) {
            store.save(this.miner.villageKey(), pit);
        }
        return this.pit();
    }

    private VillagerDirtPit pit() {
        return this.pit(this.core.inventory);
    }

    private VillagerDirtPit pit(final InventoryService inventory) {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        this.core.capabilities.enable(ActorCapability.ITEM_PICKUP);
        this.catalog.observe(this.miner.villageKey(), this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        final VillagerStorehouse.ContentsReader contents = new VillagerStorehouse.ContentsReader() {
            @Override
            public Map<ItemKey, Integer> contents(final World chestWorld, final int x, final int y, final int z) {
                return Map.copyOf(VillagerDirtPitTest.this.chest);
            }

            @Override
            public boolean loaded(final World chestWorld, final int x, final int y, final int z) {
                return VillagerDirtPitTest.this.chestLoaded;
            }
        };
        final VillagerQuarrySites.Ground ground = new VillagerQuarrySites.Ground() {
            @Override
            public Optional<Integer> surface(final World groundWorld, final int x, final int z) {
                return Optional.of(64);
            }

            @Override
            public Optional<String> key(final World groundWorld, final int x, final int y, final int z) {
                if (VillagerDirtPitTest.this.pitUnloaded && x >= 64) {
                    return Optional.empty();
                }
                final String set = VillagerDirtPitTest.this.blocks.get(x + "," + y + "," + z);
                return Optional.of(set != null ? set : y > 64 ? "minecraft:air" : y == 64 ? "minecraft:grass_block" : VillagerDirtPitTest.this.below);
            }
        };
        return new VillagerDirtPit(
            this.core.worldActions, inventory, this.core.capabilities, this.core.workOutcomes(), this.catalog,
            new VillagerStorehouseStock(this.catalog, contents, VillagerStorageCaps.DEFAULTS, Logger.getLogger("test")),
            new VillagerDirtPitSites(ground), ground, new VillagerDirtPitStore(this.database), this.core.survey,
            village -> Optional.empty(), village -> List.of(), this.released::add, Instant::now, Logger.getLogger("test")
        );
    }

    private void step(final VillagerDirtPit pit) {
        this.step(pit, Set.of(), this.miner);
    }

    private void step(final VillagerDirtPit pit, final Set<ai.epic.core.api.actor.ActorId> busy, final VillagerResidentView... residents) {
        pit.tick(this.tick, VillagerResidentViews.capture(this.tick, residents), Set.of(), busy);
        this.tick += VillagerDirtPit.CHECK_PERIOD_TICKS;
    }
}
