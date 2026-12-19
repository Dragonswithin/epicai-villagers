package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.core.api.world.WorldActionStatus;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.economy.VillagerStorageCaps;
import ai.epic.villagers.mining.VillagerQuarryLayout;
import ai.epic.villagers.mining.VillagerQuarryStore;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.wall.VillagerWallPlan;
import ai.epic.villagers.wall.VillagerWallShape;
import ai.epic.villagers.wall.VillagerWallPalette;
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
 * Unit tests for {@link VillagerQuarry}: a village's miner gets a quarry outside the village and digs
 * its first cell with its pickaxe in hand, then picks up what it left; it stops for the day after its
 * budget; at a stone cap it keeps digging while ore has room and still picks the stone up, and stops once
 * every ore is at its cap too; it stores all it carries in the village chest and says so when no chest
 * has room; a pit cell Core finds no standpoint for is passed; snow lying on a pit cell is
 * broken first; a miner without a torch digs on past a torch cell, wishing for one, then goes back
 * and hangs it on a side wall; the
 * stair ends beside lava; a stair cell under a step cell still standing waits for that one, as
 * does one after the step before's feet cell, passed after a failed dig; an ore that is a step's
 * tread is never followed into; dirt it uncovers is followed while the chests take dirt; and a miner carrying cobblestone puts back a dug step's missing
 * tread before it digs on, or stores what it carries. A cobweb it uncovers is cut with its sword in hand, and left with
 * a line said once by a miner with no sword, which asks for a sword while a rod waits on string; after a start the
 * cells beside its dug cells are read for webs again. A preempt cancels a dig at once and leaves its
 * cell next; cancels a pickup at once with no rest, or leaves one Core is already committing to
 * finish with nothing after it and no rest;
 * lets a dig Core already commits count without its pickup; and changes nothing for an idle miner.
 * A break asks Core to leave a player's block alone: a player's block is left standing, and a break
 * Core cannot judge yet is tried again. After restart, a persisted layout intent holds its cell
 * until Core reports a matching terminal result. A review whose pickup Core no longer knows and whose item is gone is
 * retired with a record. A stair dug to its layout's last cell ends and a new stair, or a new site, follows; a step
 * whose tread is already open is not dug; a missing tread is put back in its own cell, and one with nothing to place
 * against, or that Core cannot reach in {@link VillagerQuarryProgress#TREAD_TRIES} tries (the fill, or the wall block
 * for it), ends its stair; a drop refused for where it lies is asked from no protected-ground stance; and the first
 * leg down after the walk to the mouth arrived is taken from the mouth.
 * A stand-in miner holds the best pickaxe it carries for the quarry; nobody else's is held.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerQuarryTest {
    /** Whether the cells not set read as not yet read from their save. */
    private boolean unread;
    private VillagerDatabase database;

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView miner = VillagerResidentViews.view(
        this.world, 10, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
    );
    private final Logger quarryLog = Logger.getAnonymousLogger();
    private final Map<String, String> blocks = new HashMap<>();
    private final Map<ItemKey, Integer> chest = new HashMap<>();
    private String ground = "minecraft:grass_block";
    private long tick = 1L;

    @BeforeEach
    void useTheDatabase(final VillagerDatabase testDatabase) {
        this.database = testDatabase;
    }

    @Test
    void explainsBothUnavailableMinersAndRateLimitsEach() throws IOException {
        final var second = VillagerResidentViews.view(this.world, 11, "miner", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var logs = new java.util.ArrayList<String>();
        this.quarryLog.addHandler(new java.util.logging.Handler() {
            @Override public void publish(final java.util.logging.LogRecord record) { logs.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        quarry.drivenBy(actor -> Optional.of(actor.equals(this.miner.actorId()) ? "a meal" : "a way out"));
        final var busy = Set.of(this.miner.actorId(), second.actorId());

        quarry.tick(this.tick, VillagerResidentViews.capture(this.tick, this.miner, second), Set.of(), busy);
        this.tick += VillagerQuarry.CHECK_PERIOD_TICKS;
        quarry.tick(this.tick, VillagerResidentViews.capture(this.tick, this.miner, second), Set.of(), busy);

        assertEquals(List.of("Miner Resident10 digs nothing: another owner drives it (a meal).",
            "Miner Resident11 digs nothing: another owner drives it (a way out)."), logs);
    }

    @Test
    void digsWithItsPickaxePicksUpAndStopsForTheDay() throws IOException {
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 2, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:dirt"));

        this.step(quarry);
        assertEquals(1, quarry.quarries().size());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(64.5D, this.core.worldActions.last().target().y(), 0.6D);
        assertEquals("minecraft:wooden_pickaxe", this.core.inventory.held.get(this.miner.actorId()).value());
        assertTrue(quarry.activeActorIds().contains(this.miner.actorId()));

        this.core.worldActions.completeBreak(List.of(this.drop("minecraft:dirt", 1)));
        this.step(quarry);
        assertEquals("minecraft:dirt", this.core.inventory.pickups.getLast().preferredItem().orElseThrow().value());
        this.core.inventory.completePickup(1);
        this.step(quarry);
        assertEquals(2, this.core.worldActions.submissions.size());
        this.core.worldActions.completeBreak(List.of(this.drop("minecraft:dirt", 1)));
        this.step(quarry);
        this.core.inventory.completePickup(1);
        this.step(quarry);
        this.step(quarry);
        assertEquals(2, this.core.worldActions.submissions.size(), "two blocks a day");
        assertEquals(2, quarry.quarries().values().iterator().next().next());
    }

    @Test
    void pitDropRefusedForFootingEntersReviewWithoutHoldingTheNextCut() throws IOException {
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 2, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.step(quarry);
        final var original = this.core.worldActions.last();
        final var dirt = this.drop("minecraft:dirt", 1);
        this.core.inventory.pickupRefusal = "item_not_at_a_standing_place";
        this.core.worldActions.completeBreak(List.of(dirt));

        this.step(quarry);

        final var store = new VillagerQuarryStore(this.database);
        assertEquals(List.of(new VillagerQuarryStore.OwedPickup(original.requestId(),
            this.miner.actorId(), dirt, Optional.empty())), store.loadUnsubmittedReviews("village-a"));
        assertTrue(store.loadPickups("village-a").isEmpty());
        assertEquals(2, this.core.worldActions.submissions.size());
        assertTrue(this.core.inventory.pickups.isEmpty());
    }

    @Test
    void aDropRefusedForWhereItLiesIsNotAskedAgainFromAProtectedGroundStance() throws IOException {
        // Live 2026-11-29 on the test server: six quarry pickups asked from a farmland-protected stance, which makes Core walk on
        // ground only, ended approach_failed_first=none on the stair, each costing the quarry its wait after a failure.
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 2, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.step(quarry);
        final var dirt = this.drop("minecraft:dirt", 1);
        // The exact drop lies loaded at the miner's feet on solid ground, where nearby footing is there to be chosen.
        this.world.floor(63, 0, 11);
        this.world.entities.put(dirt.entityId(), (org.bukkit.entity.Item) java.lang.reflect.Proxy.newProxyInstance(
            org.bukkit.entity.Item.class.getClassLoader(), new Class<?>[]{org.bukkit.entity.Item.class},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "isValid" -> true;
                case "getPickupDelay" -> 0;
                case "getLocation" -> this.miner.position();
                case "getItemStack" -> new org.bukkit.inventory.ItemStack(org.bukkit.Material.DIRT);
                default -> throw new UnsupportedOperationException(method.getName());
            }));
        this.core.inventory.pickupRefusal = "item_not_at_a_standing_place";
        this.core.worldActions.completeBreak(List.of(dirt));

        this.step(quarry);

        assertTrue(this.core.inventory.pickupStances.isEmpty(), "a quarry pickup carries no protected-ground set");
        assertTrue(this.core.inventory.pickups.isEmpty(), "the plain pickup alone is asked, and Core refuses it");
        assertEquals(2, this.core.worldActions.submissions.size(), "and the next cut is not held for it");
    }

    private ai.epic.core.api.world.WorldActionDrop drop(final String item, final int amount) {
        return new ai.epic.core.api.world.WorldActionDrop(java.util.UUID.randomUUID(),
            ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(this.miner.snapshot()).orElseThrow(),
            this.world.worldId(), new ItemKey(item), amount);
    }

    @Test
    void quarrySiteQueuesTheWholeUnreadFootprintBeforeReportingNoSite() {
        final var reads = new java.util.HashSet<String>();
        final var pending = new java.util.concurrent.atomic.AtomicBoolean(true);
        final var ground = new VillagerQuarrySites.Ground() {
            @Override public Optional<Integer> surface(World world, int x, int z) {
                throw new AssertionError("use the paired column read");
            }
            @Override public Optional<String> key(World world, int x, int y, int z) {
                throw new AssertionError("use the paired column read");
            }
            @Override public Surface readSurface(World world, int x, int z) {
                reads.add(x + "/" + z);
                return pending.get() ? MissingSurface.UNREAD : new SurfaceBlock(64, "minecraft:stone");
            }
        };
        final var sites = new VillagerQuarrySites(ground);
        final var awaiting = sites.search(this.world.world(), 0, 0, 48, Optional.empty(), site -> true);
        assertTrue(awaiting.site().isEmpty());
        assertTrue(awaiting.unread());
        for (int x = 76; x <= 82; x++) {
            for (int z = -3; z <= 3; z++) {
                assertTrue(reads.contains(x + "/" + z));
            }
        }

        pending.set(false);
        final var surveyed = sites.search(this.world.world(), 0, 0, 48, Optional.empty(), site -> true);
        assertFalse(surveyed.unread());
        assertEquals(79, surveyed.site().orElseThrow().x());
    }

    @Test
    void replacementLooksBesideBlockedCenterlinesPastTheWholeWall() {
        final var wall = new VillagerWallPlan(
            VillagerWallShape.TRIANGLE, VillagerWallPalette.PLAINS,
            List.of(wallColumn(20, 0), wallColumn(35, 7)));
        final var ground = new VillagerQuarrySites.Ground() {
            @Override public Optional<Integer> surface(World world, int x, int z) {
                return Optional.of(64);
            }
            @Override public Optional<String> key(World world, int x, int y, int z) {
                return Optional.of(x >= 39 && x <= 45 && z >= 1 && z <= 7 ? "minecraft:stone" : "minecraft:water");
            }
        };
        final var sites = new VillagerQuarrySites(ground);
        assertTrue(sites.choose(this.world.world(), 0, 0, 48, Optional.of(wall), site -> true).isEmpty());

        final var shifted = sites.searchReplacement(this.world.world(), 0, 0, 48, Optional.of(wall), site -> true);
        assertFalse(shifted.unread());
        final var site = shifted.site().orElseThrow();
        assertEquals(42, site.x());
        assertEquals(4, site.z());
        assertEquals(0, site.direction());
        assertTrue(sites.searchReplacement(this.world.world(), 0, 0, 48, Optional.of(wall), candidate -> false).site().isEmpty());
    }

    private static VillagerWallPlan.Column wallColumn(final int x, final int z) {
        return new VillagerWallPlan.Column(x, z, 65,
            VillagerWallPlan.Kind.WALL, false, 0);
    }

    @Test
    void quarryCollectsSeparateOriginalStacksAndLeavesForeignDirtAfterLoss() throws IOException {
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 2, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:dirt"));
        this.step(quarry);
        final var original = this.core.worldActions.last();
        assertTrue(original.trackBreakDrops());
        final var first = this.drop("minecraft:dirt", 1);
        final var second = this.drop("minecraft:dirt", 2);
        this.core.worldActions.completeBreak(List.of(first, second));
        this.step(quarry);
        assertEquals(first.entityId(), this.core.inventory.pickups.getFirst().exactItemEntity().orElseThrow());
        assertEquals(original.requestId(), this.core.inventory.pickups.getFirst().breakOrigin().orElseThrow());
        this.core.inventory.failPickup("break_origin_changed");
        this.step(quarry);
        final var request = this.core.inventory.pickups.getLast();
        assertEquals(original.requestId(), request.breakOrigin().orElseThrow());
        assertEquals(second.entityId(), request.exactItemEntity().orElseThrow());
        assertEquals(2, request.maximumAmount());
        this.core.inventory.completePickup(1);
        this.step(quarry);
        assertEquals(2, this.core.inventory.pickupsAsked);
        assertEquals(1, this.core.inventory.count(this.miner.actorId(), "minecraft:dirt"));
        assertEquals(1, quarry.quarries().get("village-a").next());
    }

    @Test
    void orderlyStopAdoptsOnlyTheExactStairBreakReceipt() throws IOException {
        final var quarry = this.openStairWithUnsettledBreak();
        final var original = this.core.worldActions.last();
        this.core.worldActions.completeBreak(List.of(this.drop("minecraft:cobblestone", 1)));

        quarry.stop();
        quarry.stop();

        final var stored = new VillagerQuarryStore(this.database).load().get("village-a");
        assertEquals(84, stored.next());
        assertFalse(stored.stairEnded());
        assertEquals(original, this.core.worldActions.last());
        assertTrue(this.core.inventory.pickups.isEmpty());
    }

    @Test
    void orderlyStopDoesNotAdoptAirWithoutTheOriginalReceipt() throws IOException {
        final var quarry = this.openStairWithUnsettledBreak();
        final var original = this.core.worldActions.last();
        this.core.worldActions.complete();
        this.core.worldActions.receipts.remove(original.requestId());

        quarry.stop();

        final var stored = new VillagerQuarryStore(this.database).load().get("village-a");
        assertEquals(83, stored.next());
        assertEquals(original, this.core.worldActions.last());
        assertTrue(this.core.inventory.pickups.isEmpty());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void orderlyStopSettlesOnlyAConfirmedOriginalPickup(boolean confirmed) throws IOException {
        final var quarry = this.openStairWithUnsettledBreak();
        final var item = this.drop("minecraft:cobblestone", 1);
        this.core.inventory.droppedItems.add(item.item());
        this.core.worldActions.completeBreak(List.of(item));
        this.step(quarry);
        final var store = new VillagerQuarryStore(this.database);
        final var original = store.loadPickups("village-a").getFirst();
        assertTrue(original.pickup().isPresent());
        if (confirmed) {
            this.core.inventory.completePickup(1);
        }

        quarry.stop();
        quarry.stop();

        assertEquals(confirmed ? List.of() : List.of(original), store.loadPickups("village-a"));
        assertEquals(1, this.core.inventory.pickups.size());
    }

    @Test
    void aRestartHoldsAnUnknownLayoutBreakAndAdoptsTheSameReceiptOnce() throws IOException {
        this.openStairWithUnsettledBreak();
        final var original = this.core.worldActions.last();
        final var store = new VillagerQuarryStore(this.database);
        final var restarted = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.step(restarted);
        assertEquals(83, restarted.quarries().get("village-a").next());
        assertEquals(original.requestId(), store.loadBreaks().get("village-a").request());
        assertEquals(1, this.core.worldActions.submissions.size(), "air cannot trigger replay or a new stair");

        this.core.worldActions.completeBreak(List.of());
        this.step(restarted);
        assertEquals(84, restarted.quarries().get("village-a").next());
        assertTrue(store.loadBreaks().values().stream().noneMatch(intent -> intent.request().equals(original.requestId())));
        assertEquals(1, this.core.worldActions.submissions.stream().filter(original::equals).count());
    }

    @Test
    void restartedQuarryAsksForTheExactOriginalDropBeforeAnotherCut() throws IOException {
        this.openStairWithUnsettledBreak();
        final var original = this.core.worldActions.last();
        final var item = this.drop("minecraft:cobblestone", 1);
        this.core.inventory.droppedItems.add(item.item());
        this.core.worldActions.completeBreak(List.of(item));

        final var restarted = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.step(restarted);

        final var request = this.core.inventory.pickups.getLast();
        assertEquals(original.requestId(), request.breakOrigin().orElseThrow());
        assertEquals(item.entityId(), request.exactItemEntity().orElseThrow());
        assertEquals(original.actorId(), request.actorId());
        assertEquals(1, this.core.worldActions.submissions.size(), "pickup goes before the next layout cut");
        assertEquals(84, restarted.quarries().get("village-a").next());
        final var owed = new VillagerQuarryStore(this.database).loadPickups("village-a").getFirst();
        assertEquals(item, owed.drop());
        assertEquals(this.core.inventory.lastPickupId(), owed.pickup().orElseThrow().value());
    }

    @Test
    void aMinerFreedOnTheReviewDeadlineCanStillCollectTheOriginalDrop() throws IOException {
        this.openStairWithUnsettledBreak();
        final var origin = this.core.worldActions.last();
        final var drop = this.drop("minecraft:dirt", 1);
        final var store = new VillagerQuarryStore(this.database);
        assertTrue(store.adoptLayoutBreak("village-a", store.loadBreaks().get("village-a"), List.of(drop)));
        this.core.inventory.droppedItems.add(drop.item());
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());

        assertTrue(quarry.recoverPickup("village-a", List.of(this.miner), Set.of(this.miner.actorId()), 1L));
        assertTrue(this.core.inventory.pickups.isEmpty());
        assertTrue(quarry.recoverPickup("village-a", List.of(this.miner), Set.of(),
            1L + VillagerQuarry.AFTER_FAILURE_TICKS));

        assertEquals(1, this.core.inventory.pickups.size());
        final var pickup = this.core.inventory.pickups.getFirst();
        assertEquals(Optional.of(origin.requestId()), pickup.breakOrigin());
        assertEquals(Optional.of(drop.entityId()), pickup.exactItemEntity());
        assertTrue(store.loadUnsubmittedReviews("village-a").isEmpty());
        assertEquals(this.core.inventory.lastPickupId(), store.loadPickups("village-a").getFirst().pickup().orElseThrow().value());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void aReviewedUnsubmittedDropCanBeRecoveredOnlyWhenItsExactEntityReturns(boolean originalAppears) throws IOException {
        this.openStairWithUnsettledBreak();
        final var original = this.core.worldActions.last();
        final var drop = this.drop("minecraft:dirt", 1);
        this.core.worldActions.completeBreak(List.of(drop));
        final var store = new VillagerQuarryStore(this.database);
        assertTrue(store.adoptLayoutBreak("village-a", store.loadBreaks().get("village-a"), List.of(drop)));
        store.reviewPickup("village-a", store.loadPickups("village-a").getFirst(), "original_drop_unavailable");
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.held(quarry);
        assertTrue(this.core.inventory.pickups.isEmpty());
        assertEquals(1, store.loadUnsubmittedReviews("village-a").size());

        final var item = (org.bukkit.entity.Item) java.lang.reflect.Proxy.newProxyInstance(
            org.bukkit.entity.Item.class.getClassLoader(), new Class<?>[]{org.bukkit.entity.Item.class},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "isValid" -> true;
                case "getPickupDelay" -> 0;
                case "getLocation" -> this.miner.position();
                case "getItemStack" -> new org.bukkit.inventory.ItemStack(org.bukkit.Material.DIRT);
                default -> throw new UnsupportedOperationException(method.getName());
            });
        this.world.entities.put(originalAppears ? drop.entityId() : UUID.randomUUID(), item);
        this.core.inventory.droppedItems.add(drop.item());
        this.step(quarry);
        if (!originalAppears) {
            assertTrue(this.core.inventory.pickups.isEmpty(), "the equal stack under a different entity id is not eligible");
            assertEquals(1, store.loadUnsubmittedReviews("village-a").size());
            return;
        }
        assertEquals(1, this.core.worldActions.submissions.size(), "the first free turn recovers loot before another cut");
        assertEquals(drop.entityId(), this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());
        assertEquals(original.requestId(), this.core.inventory.pickups.getLast().breakOrigin().orElseThrow());
        assertTrue(store.loadUnsubmittedReviews("village-a").isEmpty());
        this.core.inventory.completePickup(1);
        this.step(quarry);
        assertTrue(store.loadPickups("village-a").isEmpty());
        assertEquals(1, this.core.inventory.pickups.size());
    }

    @Test
    void aCompletedPickupRechecksNearbyReviewedLootBeforeAnotherCut() throws IOException {
        this.openStairWithUnsettledBreak();
        final var original = this.core.worldActions.last().requestId();
        final var old = this.drop("minecraft:cobblestone", 1);
        this.core.worldActions.completeBreak(List.of(old));
        final var store = new VillagerQuarryStore(this.database);
        assertTrue(store.adoptLayoutBreak("village-a", store.loadBreaks().get("village-a"), List.of(old)));
        store.reviewPickup("village-a", store.loadPickups("village-a").getFirst(), "original_drop_unavailable");
        final var seenAt = new java.util.concurrent.atomic.AtomicReference<>(this.miner.position().clone().add(20, 0, 0));
        final var originalItem = (org.bukkit.entity.Item) java.lang.reflect.Proxy.newProxyInstance(
            org.bukkit.entity.Item.class.getClassLoader(), new Class<?>[]{org.bukkit.entity.Item.class},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "isValid" -> true;
                case "getPickupDelay" -> 0;
                case "getLocation" -> seenAt.get();
                case "getItemStack" -> new org.bukkit.inventory.ItemStack(org.bukkit.Material.COBBLESTONE);
                default -> throw new UnsupportedOperationException(method.getName());
            });
        this.world.entities.put(old.entityId(), originalItem);
        this.core.inventory.droppedItems.add(old.item());
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.step(quarry);
        assertTrue(this.core.inventory.pickups.isEmpty());
        assertEquals(2, this.core.worldActions.submissions.size(), "the out-of-range drop leaves the next cut available");
        final var fresh = this.drop("minecraft:dirt", 1);
        this.core.inventory.droppedItems.add(fresh.item());
        this.core.worldActions.completeBreak(List.of(fresh));
        this.step(quarry);
        assertEquals(fresh.entityId(), this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());

        seenAt.set(this.miner.position());
        this.core.inventory.completePickup(1);
        this.step(quarry);
        assertEquals(2, this.core.worldActions.submissions.size(), "the pickup frees a fresh review before another cut");
        final var retry = this.core.inventory.pickups.getLast();
        assertEquals(original, retry.breakOrigin().orElseThrow());
        assertEquals(old.entityId(), retry.exactItemEntity().orElseThrow());
    }

    @Test
    void missingSubmittedPickupIsRetainedForReviewAndTheQuarryResumes() throws IOException {
        this.openStairWithUnsettledBreak();
        final var original = this.core.worldActions.last();
        final var drop = this.drop("minecraft:dirt", 1);
        this.core.worldActions.completeBreak(List.of(drop));
        final var store = new VillagerQuarryStore(this.database);
        final var intent = store.loadBreaks().get("village-a");
        assertTrue(store.adoptLayoutBreak("village-a", intent, List.of(drop)));
        final var lost = new PickupRequestId(UUID.randomUUID());
        store.recordPickup("village-a", original.requestId(), drop, lost);

        final var restarted = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.step(restarted);
        assertEquals(lost, store.loadPickups("village-a").getFirst().pickup().orElseThrow());
        assertEquals(1, this.core.worldActions.submissions.size());
        this.tick += VillagerQuarry.AFTER_FAILURE_TICKS;
        this.step(restarted);
        assertTrue(store.loadPickups("village-a").isEmpty());
        final var review = this.database.read(connection -> {
            try (var statement = connection.prepareStatement(
                "SELECT pickup_id, entity_id, amount, review_reason FROM quarry_pickup_owed WHERE request_id=?")) {
                statement.setString(1, original.requestId().value().toString());
                try (var row = statement.executeQuery()) {
                    return row.next() ? List.of(row.getString(1), row.getString(2), row.getString(3), row.getString(4)) : List.of();
                }
            }
        });
        assertEquals(List.of(lost.value().toString(), drop.entityId().toString(), "1", "original_pickup_unconfirmed"), review);
        final var restartedAgain = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.step(restartedAgain);
        assertEquals(2, this.core.worldActions.submissions.size(), "the reviewed pickup does not hold the next cut");
        assertTrue(this.core.inventory.pickups.isEmpty(), "the missing pickup is never replayed");
    }

    @Test
    void reviewedPickupAcceptsOnlyTheOriginalLateReceiptWithoutResubmitting() throws IOException {
        this.verifyLateReviewReceipt(1, false);
    }

    @Test
    void latePartialReviewReceiptKeepsOnlyTheOriginalRemainder() throws IOException {
        this.verifyLateReviewReceipt(2, false);
    }

    @Test
    void reviewedPickupFinishesLateConfirmedDebitWithoutNewCredit() throws IOException {
        this.verifyLateReviewReceipt(2, true);
    }

    @Test
    void aReviewWhosePickupCoreNoLongerKnowsAndWhoseItemIsGoneIsRetiredWithARecord() throws IOException {
        // "Retire with a record", after Stonefield's reviews only grew on the test server.
        this.openStairWithUnsettledBreak();
        final var origin = this.core.worldActions.last().requestId();
        final var drop = this.drop("minecraft:dirt", 1);
        this.core.worldActions.completeBreak(List.of(drop));
        final var store = new VillagerQuarryStore(this.database);
        assertTrue(store.adoptLayoutBreak("village-a", store.loadBreaks().get("village-a"), List.of(drop)));
        final var pickup = new PickupRequestId(UUID.randomUUID());
        store.recordPickup("village-a", origin, drop, pickup);
        store.reviewPickup("village-a", store.loadPickups("village-a").getFirst(), "original_pickup_unconfirmed");
        this.core.inventory.missingPickupLocator = pickup;
        final var restarted = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.step(restarted);
        assertTrue(store.loadSubmittedPickupReviews("village-a").isEmpty(), "not checked again");
        assertEquals(1, store.lostDrops("village-a"), "the row stays as the record");
        assertTrue(this.core.inventory.pickups.isEmpty(), "nothing is asked of Core, refunded or recreated");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2})
    void missingPickupLocatorRetriesOnlyTheExactStackUnderItsOriginalId(int loadedAmount) throws IOException {
        this.openStairWithUnsettledBreak();
        final var origin = this.core.worldActions.last().requestId();
        final var drop = this.drop("minecraft:dirt", 2);
        this.core.worldActions.completeBreak(List.of(drop));
        final var store = new VillagerQuarryStore(this.database);
        assertTrue(store.adoptLayoutBreak("village-a", store.loadBreaks().get("village-a"), List.of(drop)));
        final var pickup = new PickupRequestId(UUID.randomUUID());
        store.recordPickup("village-a", origin, drop, pickup);
        store.reviewPickup("village-a", store.loadPickups("village-a").getFirst(), "original_pickup_unconfirmed");
        this.core.inventory.missingPickupLocator = pickup;
        this.core.inventory.droppedItems.add(drop.item());
        final var item = (org.bukkit.entity.Item) java.lang.reflect.Proxy.newProxyInstance(
            org.bukkit.entity.Item.class.getClassLoader(), new Class<?>[]{org.bukkit.entity.Item.class},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "isValid" -> true;
                case "getPickupDelay" -> 0;
                case "getLocation" -> this.miner.position();
                case "getItemStack" -> new org.bukkit.inventory.ItemStack(org.bukkit.Material.DIRT, loadedAmount);
                default -> throw new UnsupportedOperationException(method.getName());
            });
        this.world.entities.put(drop.entityId(), item);
        final var restarted = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.step(restarted);
        assertEquals(pickup, store.loadSubmittedPickupReviews("village-a").getFirst().pickup().orElseThrow());
        if (loadedAmount != drop.amount()) {
            assertTrue(this.core.inventory.pickups.isEmpty());
            return;
        }
        assertEquals(pickup.value(), this.core.inventory.lastPickupId());
        assertEquals(origin, this.core.inventory.pickups.getFirst().breakOrigin().orElseThrow());
        assertEquals(drop.entityId(), this.core.inventory.pickups.getFirst().exactItemEntity().orElseThrow());
        this.core.inventory.completePickup(2);
        this.held(restarted);
        assertTrue(store.loadSubmittedPickupReviews("village-a").isEmpty());
        assertEquals(1, this.core.inventory.pickups.size());
    }

    private void verifyLateReviewReceipt(final int originalAmount, final boolean debitRequired) throws IOException {
        this.openStairWithUnsettledBreak();
        final var origin = this.core.worldActions.last().requestId();
        final var drop = this.drop("minecraft:dirt", originalAmount);
        this.core.worldActions.completeBreak(List.of(drop));
        final var store = new VillagerQuarryStore(this.database);
        assertTrue(store.adoptLayoutBreak("village-a", store.loadBreaks().get("village-a"), List.of(drop)));
        final var pickup = new PickupRequestId(UUID.randomUUID());
        store.recordPickup("village-a", origin, drop, pickup);
        store.reviewPickup("village-a", store.loadPickups("village-a").getFirst(), "original_pickup_unconfirmed");

        final var item = new ai.epic.core.api.inventory.ItemStackSnapshot(new ItemKey("minecraft:dirt"), 1, 64,
            java.util.OptionalInt.empty(), java.util.OptionalInt.empty(), false,
            Map.of(), false, Optional.empty(), Optional.empty(), Map.of());
        this.core.inventory.exposePickupReceipt(new ai.epic.core.api.inventory.PickupReceipt(
            UUID.randomUUID(), pickup, this.miner.actorId(), UUID.randomUUID(), item, 2, Instant.EPOCH));
        final var restarted = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.held(restarted);
        assertEquals(1, this.pickupObligations(origin), "foreign entity must leave the original obligation intact");

        final var exactReceipt = new ai.epic.core.api.inventory.PickupReceipt(
            UUID.randomUUID(), pickup, this.miner.actorId(), drop.entityId(), item, 2, Instant.EPOCH);
        if (debitRequired) {
            this.core.inventory.exposeCreditedPickup(exactReceipt);
        } else {
            this.core.inventory.exposePickupReceipt(exactReceipt);
        }
        this.tick += 5 * VillagerQuarry.CHECK_PERIOD_TICKS;
        this.held(restarted);
        assertTrue(store.loadSubmittedPickupReviews("village-a").isEmpty());
        final var remaining = store.loadUnsubmittedReviews("village-a");
        if (originalAmount == 1) {
            assertTrue(remaining.isEmpty());
            assertEquals(0, this.pickupObligations(origin));
        } else {
            assertEquals(1, remaining.size());
            final var owed = remaining.getFirst();
            assertEquals(origin, owed.origin());
            assertEquals(drop.entityId(), owed.drop().entityId());
            assertEquals(1, owed.drop().amount());
            assertTrue(owed.pickup().isEmpty());
            this.tick += 5 * VillagerQuarry.CHECK_PERIOD_TICKS;
            this.held(restarted);
            assertEquals(remaining, store.loadUnsubmittedReviews("village-a"),
                "the original receipt cannot settle the remainder a second time");
        }
        assertTrue(this.core.inventory.pickups.isEmpty(), "never submit a replacement pickup");
    }

    private int pickupObligations(final WorldActionRequestId origin) throws IOException {
        return this.database.read(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT COUNT(*) FROM quarry_pickup_owed WHERE request_id=?")) {
                statement.setString(1, origin.value().toString());
                try (var rows = statement.executeQuery()) {
                    rows.next();
                    return rows.getInt(1);
                }
            }
        });
    }

    @Test
    void aReviewDoesNotExpireTheNextOriginalDrop() throws IOException {
        this.openStairWithUnsettledBreak();
        final var original = this.core.worldActions.last();
        final var missing = this.drop("minecraft:dirt", 1);
        final var present = this.drop("minecraft:cobblestone", 1);
        this.core.worldActions.completeBreak(List.of(missing, present));
        final var store = new VillagerQuarryStore(this.database);
        final var intent = store.loadBreaks().get("village-a");
        assertTrue(store.adoptLayoutBreak("village-a", intent, List.of(missing, present)));
        final var lost = new PickupRequestId(UUID.randomUUID());
        store.recordPickup("village-a", original.requestId(), missing, lost);
        this.core.inventory.droppedItems.add(present.item());

        final var restarted = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.step(restarted);
        assertTrue(this.core.inventory.pickups.isEmpty());
        this.tick += VillagerQuarry.AFTER_FAILURE_TICKS;
        this.step(restarted);
        assertEquals(List.of(present), store.loadPickups("village-a").stream().map(VillagerQuarryStore.OwedPickup::drop).toList());
        final long secondWindowOpened = this.tick;
        this.held(restarted);
        assertTrue(this.core.inventory.pickups.isEmpty(), "the miner is still busy");
        assertEquals(List.of(present), store.loadPickups("village-a").stream().map(VillagerQuarryStore.OwedPickup::drop).toList(),
            "the second drop must remain pending even when no pickup can be submitted on its first turn");
        this.tick = secondWindowOpened + VillagerQuarry.AFTER_FAILURE_TICKS - 1;
        this.step(restarted);

        assertEquals(1, this.core.inventory.pickups.size());
        final var request = this.core.inventory.pickups.getFirst();
        assertEquals(original.requestId(), request.breakOrigin().orElseThrow());
        assertEquals(present.entityId(), request.exactItemEntity().orElseThrow());
        assertEquals(1, this.core.worldActions.submissions.size());
    }

    private VillagerQuarry openStairWithUnsettledBreak() throws IOException {
        this.openMouths(0);
        final var site = new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, 83, false);
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of("village-a", site));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.step(quarry);
        final var cell = VillagerQuarryLayout.cells(40, 0, 64, 0, 16).get(83);
        assertEquals(cell.x() + 0.5D, this.core.worldActions.last().target().x());
        assertEquals((double) cell.y(), this.core.worldActions.last().target().y());
        this.blocks.put(cell.x() + "," + cell.y() + "," + cell.z(), "minecraft:air");
        return quarry;
    }

    @Test
    void aCopperPickaxeLetsTheSameMinerCutAndCollectItsQueuedCopperOre() throws IOException {
        this.ground = "minecraft:stone";
        final var site = new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, 0, false);
        final var ore = new VillagerQuarryLayout.Cell(36, 64, -3, VillagerQuarryLayout.Part.BRANCH);
        final var store = new VillagerQuarryStore(this.database);
        store.save("village-a", site);
        store.ore("village-a", site, ore, true);
        this.blocks.put("36,64,-3", "minecraft:copper_ore");
        this.blocks.put("36,65,-3", "minecraft:stone");
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());

        this.step(quarry);
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(List.of(ore), store.loadOres().get("village-a"));

        this.core.inventory.carry(this.miner.actorId(), "minecraft:copper_pickaxe", 1);
        this.step(quarry);
        final var cut = this.core.worldActions.last();
        assertEquals(this.miner.actorId(), cut.actorId());
        assertEquals("minecraft:copper_ore", cut.expectedBlockKey());
        assertEquals("minecraft:copper_pickaxe", this.core.inventory.held.get(this.miner.actorId()).value());

        final var drop = this.drop("minecraft:raw_copper", 3);
        this.core.inventory.droppedItems.add(drop.item());
        this.blocks.put("36,64,-3", "minecraft:air");
        this.core.worldActions.completeBreak(List.of(drop));
        this.step(quarry);
        final var pickup = this.core.inventory.pickups.getLast();
        assertEquals(this.miner.actorId(), pickup.actorId());
        assertEquals(drop.entityId(), pickup.exactItemEntity().orElseThrow());
    }

    @Test
    void retriesExposedOreOnlyAfterTheNearbyLayoutCut() throws IOException {
        final var site = new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, 0, false);
        final var ore = new VillagerQuarryLayout.Cell(36, 64, -3, VillagerQuarryLayout.Part.BRANCH);
        final var store = new VillagerQuarryStore(this.database);
        store.save("village-a", site);
        store.ore("village-a", site, ore, true);
        this.blocks.put("36,64,-3", "minecraft:coal_ore");
        this.blocks.put("36,65,-3", "minecraft:stone");
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.worldActions.refusal = ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, "no_interaction_standpoint", "test");

        this.step(quarry);
        assertEquals("minecraft:coal_ore", this.core.worldActions.last().expectedBlockKey());
        assertEquals(List.of(ore), store.loadOres().get("village-a"));

        this.core.worldActions.refusal = null;
        this.step(quarry);
        final var opening = this.core.worldActions.last();
        assertEquals(37.5D, opening.target().x());
        this.step(quarry);
        assertEquals(2, this.core.worldActions.submissions.size());
        this.blocks.put("37,64,-3", "minecraft:air");
        this.core.worldActions.completeBreak(List.of());
        this.step(quarry);

        final var retry = this.core.worldActions.last();
        assertEquals("minecraft:coal_ore", retry.expectedBlockKey());
        assertEquals(36.5D, retry.target().x());
        assertEquals(1, quarry.quarries().get("village-a").next());
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:coal"));
        final var original = this.drop("minecraft:coal", 1);
        this.blocks.put("36,64,-3", "minecraft:air");
        this.core.worldActions.completeBreak(List.of(original));
        this.step(quarry);
        assertEquals(original.entityId(), this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());
        assertTrue(store.loadOres().isEmpty());
        final var owed = store.loadPickups("village-a");
        assertEquals(1, owed.size());
        assertEquals(original, owed.getFirst().drop());
        assertEquals(retry.requestId(), owed.getFirst().origin());
        assertTrue(owed.getFirst().pickup().isPresent());
        this.core.inventory.completePickup(1);
        this.step(quarry);
        assertTrue(store.loadPickups("village-a").isEmpty());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void retriesAnOriginalRefusedBranchDropAfterANearbyCut(boolean restart) throws IOException {
        final var quarrySite = new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, 0, false);
        final var branch = new VillagerQuarryLayout.Cell(36, 64, -3, VillagerQuarryLayout.Part.BRANCH);
        final var store = new VillagerQuarryStore(this.database);
        store.save("village-a", quarrySite);
        store.ore("village-a", quarrySite, branch, true);
        this.blocks.put("36,64,-3", "minecraft:coal_ore");
        this.blocks.put("36,65,-3", "minecraft:stone");
        final var logs = new java.util.ArrayList<String>();
        this.quarryLog.addHandler(new java.util.logging.Handler() {
            @Override public void publish(final java.util.logging.LogRecord record) { logs.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.step(quarry);
        final var request = this.core.worldActions.last();
        assertEquals("minecraft:coal_ore", request.expectedBlockKey());

        final var coal = this.drop("minecraft:coal", 1);
        this.core.inventory.pickupRefusal = "item_not_at_a_standing_place";
        this.blocks.put("36,64,-3", "minecraft:air");
        this.core.worldActions.completeBreak(List.of(coal));
        this.step(quarry);

        assertTrue(this.core.inventory.pickups.isEmpty());
        assertTrue(logs.contains("Quarry pickup refused: actor=" + this.miner.actorId() + " break=" + request.requestId().value()
            + " entity=" + coal.entityId() + " item=minecraft:coal spawned=1 code=item_not_at_a_standing_place"));

        final var reopenedStore = new VillagerQuarryStore(this.database);
        assertEquals(List.of(new VillagerQuarryStore.OwedPickup(request.requestId(),
            this.miner.actorId(), coal, Optional.empty())), reopenedStore.loadUnsubmittedReviews("village-a"));

        final var opening = this.core.worldActions.last();
        assertEquals(37.5D, opening.target().x());
        assertEquals(1, this.core.inventory.pickupsAsked);
        this.core.inventory.pickupRefusal = null;
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:coal"));
        this.blocks.put("37,64,-3", "minecraft:air");
        this.core.worldActions.completeBreak(List.of());
        final VillagerQuarry recovering;
        if (restart) {
            quarry.stop();
            this.world.entities.put(coal.entityId(), (org.bukkit.entity.Item) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.entity.Item.class.getClassLoader(), new Class<?>[]{org.bukkit.entity.Item.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "isValid" -> true;
                    case "getPickupDelay" -> 0;
                    case "getLocation" -> this.miner.position();
                    case "getItemStack" -> new org.bukkit.inventory.ItemStack(org.bukkit.Material.COAL);
                    default -> throw new UnsupportedOperationException(method.getName());
                }));
            recovering = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        } else {
            recovering = quarry;
        }
        this.step(recovering);

        assertTrue(reopenedStore.loadUnsubmittedReviews("village-a").isEmpty());
        assertTrue(reopenedStore.loadPickups("village-a").getFirst().pickup().isPresent());
        final var recovered = this.core.inventory.pickups.getLast();
        assertEquals(coal.entityId(), recovered.exactItemEntity().orElseThrow());
        assertEquals(request.requestId(), recovered.breakOrigin().orElseThrow());
        this.core.inventory.completePickup(1);
        this.step(recovering);
        assertTrue(reopenedStore.loadPickups("village-a").isEmpty());
        assertEquals(1, this.core.inventory.count(this.miner.actorId(), "minecraft:coal"));
    }

    @Test
    void retriesExactUpperStairDropAfterTheSameMinerCutsBelow() throws IOException {
        this.openMouths(0);
        final var cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final var upper = new VillagerQuarryLayout.Cell(42, 63, 0, VillagerQuarryLayout.Part.STAIR);
        final int at = cells.indexOf(upper);
        this.ground = "minecraft:stone";
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at + 2, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:cobblestone"));
        this.step(quarry);
        final var upperBreak = this.core.worldActions.last();
        assertEquals(63.0, upperBreak.target().y(), upperBreak.target().toString());
        final var upperDrop = this.drop("minecraft:cobblestone", 1);
        this.core.inventory.pickupRefusal = "item_not_at_a_standing_place";
        this.blocks.put("42,63,0", "minecraft:air");
        this.core.worldActions.completeBreak(List.of(upperDrop));
        this.step(quarry);
        assertEquals(1, this.core.inventory.pickupsAsked);
        assertTrue(this.core.inventory.pickups.isEmpty());
        final var lowerBreak = this.core.worldActions.last();
        assertEquals(62.0, lowerBreak.target().y(), lowerBreak.target().toString());

        this.core.inventory.pickupRefusal = null;
        final var lowerDrop = this.drop("minecraft:cobblestone", 1);
        this.blocks.put("42,62,0", "minecraft:air");
        this.core.worldActions.completeBreak(List.of(lowerDrop));
        this.step(quarry);
        assertEquals(lowerDrop.entityId(), this.core.inventory.pickups.getFirst().exactItemEntity().orElseThrow());
        this.core.inventory.completePickup(1);
        this.step(quarry);
        final var recovered = this.core.inventory.pickups.getLast();
        assertEquals(upperDrop.entityId(), recovered.exactItemEntity().orElseThrow());
        assertEquals(upperBreak.requestId(), recovered.breakOrigin().orElseThrow());
        this.core.inventory.completePickup(1);
        this.step(quarry);
        assertEquals(3, this.core.inventory.pickupsAsked);
        assertEquals(2, this.core.inventory.count(this.miner.actorId(), "minecraft:cobblestone"));
    }

    @Test
    void aResumedQuarryAdvancesWithoutPickingUpUnprovenOldSpoil() throws IOException {
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, 1, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:dirt"));
        this.step(quarry);
        this.core.worldActions.complete();
        this.step(quarry);
        assertEquals(0, this.core.inventory.pickupsAsked);
        assertEquals(2, quarry.quarries().get("village-a").next());
    }

    @Test
    void aCellNotReadYetIsWaitedForAndNeverEndsTheStair() throws IOException {
        // Live 2026-11-15: four miners idle on "the next cell waits"; the quarry now reads saves, and a cell with no usable
        // save yet is waited for, never taken for the stair's end.
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.step(quarry);
        assertEquals(1, quarry.quarries().size(), "the quarry was sited");
        final int dug = this.core.worldActions.submissions.size();
        this.unread = true;
        this.core.worldActions.complete();
        this.step(quarry);
        this.step(quarry);
        assertEquals(dug, this.core.worldActions.submissions.size(), "nothing dug on a cell not read");
        assertTrue(quarry.quarries().values().stream().noneMatch(VillagerQuarryStore.Quarry::stairEnded), "the stair has not ended");
        this.unread = false;
        for (int pass = 0; pass < 5 && this.core.worldActions.submissions.size() == dug; pass++) {
            this.step(quarry);
        }
        assertTrue(this.core.worldActions.submissions.size() > dug, "read, it is dug");
    }

    @Test
    void atTheStoneCapKeepsDiggingForOreAndStillPicksTheStoneUp() throws IOException {
        this.ground = "minecraft:stone";
        this.chest.put(new ItemKey("minecraft:cobblestone"), 64);
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS.with(Map.of("stone", 64), Optional.empty()), 20, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);

        this.step(quarry);
        assertEquals(1, this.core.worldActions.submissions.size());
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:cobblestone"));
        this.core.worldActions.completeBreak(List.of(this.drop("minecraft:cobblestone", 1)));
        this.step(quarry);
        assertEquals("minecraft:cobblestone", this.core.inventory.pickups.getLast().preferredItem().orElseThrow().value(),
            "over the cap it is still picked up, so nothing is lost");

        final Map<String, Integer> full = new HashMap<>(Map.of("stone", 64));
        for (String ore : List.of("coal", "minecraft:raw_iron", "minecraft:raw_copper", "minecraft:raw_gold", "minecraft:redstone",
            "minecraft:lapis_lazuli", "minecraft:diamond", "minecraft:emerald")) {
            full.put(ore, 0);
        }
        final VillagerQuarry stopped = this.quarry(VillagerStorageCaps.DEFAULTS.with(full, Optional.empty()), 20, Map.of());
        final int before = this.core.worldActions.submissions.size();
        this.step(stopped);
        assertEquals(before, this.core.worldActions.submissions.size(), "every cap is reached");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void quarryDepositPrefersVillageLevelAndKeepsOffLevelFallback(boolean villageChestUnavailable) throws IOException {
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.catalog.unreachable(this.catalog.features("village-a", VillagerVillageFeatureKind.STORAGE).getFirst());
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 30, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 10, 50, 0)
        ), 1L);
        if (villageChestUnavailable) {
            this.catalog.features("village-a", VillagerVillageFeatureKind.STORAGE).stream()
                .filter(chest -> chest.x() == 30).forEach(this.catalog::unreachable);
        }
        this.core.inventory.carry(this.miner.actorId(), "minecraft:dirt", 40);

        this.step(quarry);

        final var transfer = this.core.inventory.transfers.getLast();
        assertEquals(ContainerTransferDirection.DEPOSIT, transfer.direction());
        assertEquals(villageChestUnavailable ? 10.5D : 30.5D, transfer.container().x());
        assertEquals(40, transfer.amount());
    }

    @Test
    void aChestWithNoPlaceToStandByItIsPassedOverAWhile() throws IOException {
        // Live 2026-11-30, the test server: Firholt's chest at 649,65,-1097 refused the stand-in miner's deposits 22 times in two hours.
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:dirt", 40);
        this.core.inventory.transferRefusal = ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, VillagerQuarry.NO_STANDPOINT, "fixture");

        this.step(quarry);

        final var chest = this.catalog.features("village-a", VillagerVillageFeatureKind.STORAGE).getFirst();
        assertTrue(this.catalog.passedOver(chest), "the next deposit takes another chest");
    }

    @Test
    void storesAllItCarriesAndSaysSoWhenNoChestHasRoom() throws IOException {
        this.chest.put(new ItemKey("minecraft:dirt"), 100);
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:dirt", 40);

        this.step(quarry);
        assertEquals(ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
        assertEquals(40, this.core.inventory.transfers.getLast().amount(), "a cap stops the digging, not the storing");
        assertTrue(this.core.worldActions.submissions.isEmpty());

        final List<String> warned = new java.util.ArrayList<>();
        final Logger logger = this.quarryLog;
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                warned.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            this.core.inventory.failTransfer("container_transfer_failed_container_full");
            this.step(quarry);
            this.tick += VillagerQuarry.AFTER_FAILURE_TICKS;
            this.step(quarry);
            assertTrue(warned.stream().anyMatch(line -> line.contains("keeps what it carries: no chest of village")), warned.toString());
        } finally {
            logger.removeHandler(handler);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void aStairEndedByLavaStoresCarriedOreBeforeWaiting(boolean carryingCopper) throws IOException {
        this.openMouths(0);
        final VillagerQuarryStore.Quarry stair = new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, 83, false);
        final VillagerQuarryLayout.Cell first = VillagerQuarryLayout.cells(40, 0, 64, 0, 16).get(83);
        this.blocks.put((first.x() + 1) + "," + first.y() + "," + first.z(), "minecraft:lava");
        this.ground = "minecraft:stone";
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of("village-a", stair));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        final var copper = new ItemKey("minecraft:raw_copper");
        if (carryingCopper) this.core.inventory.carry(this.miner.actorId(), copper.value(), 3);

        this.step(quarry);
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(quarry.quarries().get("village-a").stairEnded());
        if (carryingCopper) {
            final var transfer = this.core.inventory.transfers.getFirst();
            assertEquals(ContainerTransferDirection.DEPOSIT, transfer.direction());
            assertEquals(copper, transfer.item());
            assertEquals(3, transfer.amount());
            assertEquals(12.5D, transfer.container().x());
        } else {
            assertTrue(this.core.inventory.transfers.isEmpty());
        }
    }

    @Test
    void anEndedStairIsFollowedByOneNewStairADayFromThePitsSidesNeverTowardTheVillage() throws IOException {
        this.openMouths(0, 1, 3);
        // Minds, as director, 2026-11-15: Sandwall's miner stood thirty times on "the stair has ended".
        final VillagerQuarryStore.Quarry stair = new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, 83, false);
        final VillagerQuarryLayout.Cell first = VillagerQuarryLayout.cells(40, 0, 64, 0, 16).get(83);
        this.blocks.put((first.x() + 1) + "," + first.y() + "," + first.z(), "minecraft:lava");
        this.ground = "minecraft:stone";
        this.world.time(5L * VillagerQuarryProgress.TICKS_PER_DAY);
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of("village-a", stair));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.step(quarry);
        assertTrue(quarry.quarries().get("village-a").stairEnded());

        this.step(quarry);
        VillagerQuarryStore.Quarry turned = quarry.quarries().get("village-a");
        assertEquals(1, turned.direction(), "the next side, beside the first stair");
        assertEquals(83, turned.next(), "on from the pit's floor");
        assertTrue(!turned.stairEnded());
        assertEquals(List.of(0, 1), turned.stairDirections(), "both stairs known, for a body's way up");
        this.step(quarry);
        assertEquals(VillagerQuarryLayout.cells(40, 0, 64, 1, 16).get(83).z() + 0.5D, this.core.worldActions.last().target().z(),
            "the new stair is dug");

        // Settle the exact submitted cut before constructing a saved ended-stair scenario.
        this.core.worldActions.complete();
        quarry.stop();
        // The new stair ends the same day: the next waits for tomorrow, and then goes the other side.
        final VillagerQuarryStore.Quarry endedToday = new VillagerQuarryStore.Quarry(40, 0, 64, 1, 16, 83, true, 0, 0b11, 5L);
        final VillagerQuarry same = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of("village-a", endedToday));
        this.step(same);
        assertEquals(1, same.quarries().get("village-a").direction(), "one new stair a game day");
        // A scenario's /time set rewinds the day time; the game time runs on and the next stair is not held back.
        this.world.time(1_000L);
        this.world.gameTime(6L * VillagerQuarryProgress.TICKS_PER_DAY);
        this.step(same);
        assertEquals(3, same.quarries().get("village-a").direction(), "the other side, never west toward the village");
        assertEquals(3, VillagerQuarryProgress.nextSide(new VillagerQuarryStore.Quarry(40, 0, 64, 1, 16, 83, true, 0, 0b11, 5L)).orElseThrow());
        assertTrue(VillagerQuarryProgress.nextSide(new VillagerQuarryStore.Quarry(40, 0, 64, 3, 16, 83, true, 0, 0b1011, 6L)).isEmpty(),
            "every side spent");
        assertEquals(List.of(0, 1, 3), new VillagerQuarryStore(this.database).load().get("village-a").stairDirections(), "and so it is stored");
    }

    @Test
    void aStairDugToItsLastCellEndsAndANewOneBeginsFromThePitsNextSide() throws IOException {
        // Live 2026-11-29 on the test server: Stonefield's stair reached cut 422 of 422 and its miner said "the quarry is dug out"
        // fifteen times to the end of the window; nothing had ended the stair, so no new stair or site followed.
        this.openMouths(0, 1, 3);
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        this.open(cells);
        this.ground = "minecraft:stone";
        final var said = new java.util.ArrayList<String>();
        this.quarryLog.addHandler(new java.util.logging.Handler() {
            @Override public void publish(final java.util.logging.LogRecord record) { said.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, cells.size(), false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);

        this.step(quarry);
        final VillagerQuarryStore.Quarry turned = quarry.quarries().get("village-a");
        assertEquals(1, turned.direction(), "a new stair from the pit's next side");
        assertEquals(83, turned.next(), "on from the pit's floor");
        assertFalse(turned.stairEnded());
        assertEquals(List.of(0, 1), new VillagerQuarryStore(this.database).load().get("village-a").stairDirections(), "and so it is stored");
        assertTrue(said.contains("Village village-a quarry stair ends at its last cell: it is dug to its bottom at y 16."), said.toString());
        assertTrue(said.stream().noneMatch(line -> line.contains("the quarry is dug out")), said.toString());

        this.step(quarry);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(VillagerQuarryLayout.cells(40, 0, 64, 1, 16).get(83).z() + 0.5D, this.core.worldActions.last().target().z(),
            "the new stair is dug");
    }

    @Test
    void aLastStairDugToItsLastCellLeavesItsQuarrySpentForANewSite() throws IOException {
        // The third stair of a pit reaches its bottom: with every side spent the village moves to a new site.
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 3, 16);
        this.open(cells);
        this.ground = "minecraft:stone";
        this.world.time(5L * VillagerQuarryProgress.TICKS_PER_DAY);
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 3, 16, cells.size(), false, 0, 0b1011, 4L)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        final List<int[]> kept = List.of(new int[] {32, -8, 48, 8});
        quarry.resiting(new VillagerQuarryResiting(this.core.survey, this.sites(), village -> kept, village -> Optional.empty(),
            Logger.getLogger("test")));

        this.step(quarry);
        assertTrue(quarry.quarries().get("village-a").stairEnded(), "the stair at its last cell has ended");
        for (int look = 0; look < 40 && quarry.quarries().get("village-a").x() == 40; look++) {
            this.step(quarry);
        }
        final VillagerQuarryStore.Quarry moved = quarry.quarries().get("village-a");
        assertTrue(moved.x() != 40 || moved.z() != 0, "moved to a new site");
        assertEquals(2, quarry.quarries("village-a").size(), "the dug-out quarry is kept among the village's quarries");
    }

    @Test
    void aSpentQuarryMovesToANewSiteClearOfWhatItKeepsClearAndAskedOfCoresBlockLog() throws IOException {
        // Minds, as director, 2026-11-15: when every side of its pit is spent, a new site outside the wall, sited by the same
        // keep-clear and provenance checks as a pit, inside the height band.
        final VillagerQuarryStore.Quarry spent = new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, 83, true, 0, 0b1011, 4L);
        this.world.time(5L * VillagerQuarryProgress.TICKS_PER_DAY);
        this.ground = "minecraft:stone";
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of("village-a", spent));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        final List<int[]> kept = List.of(new int[] {32, -8, 48, 8});
        quarry.resiting(new VillagerQuarryResiting(this.core.survey, this.sites(), village -> kept, village -> Optional.empty(),
            Logger.getLogger("test")));
        this.core.survey.activityPlayers = List.of(new ai.epic.core.api.world.PlayerBlockActivity("Sam", 12, 3,
            List.of("minecraft:oak_planks"), 0.0D, 64.0D, 0.0D, Instant.EPOCH, Instant.EPOCH, Optional.empty()));
        for (int look = 0; look < 4; look++) {
            this.step(quarry);
        }
        assertEquals(40, quarry.quarries().get("village-a").x(), "a site a player changed blocks near is refused");
        final ai.epic.core.api.world.BlockActivityRequest refused = this.core.survey.activityRequests.getFirst();

        this.core.survey.activityPlayers = List.of();
        for (int look = 0; look < 40 && quarry.quarries().get("village-a").x() == 40; look++) {
            this.step(quarry);
        }
        final VillagerQuarryStore.Quarry moved = quarry.quarries().get("village-a");
        assertTrue(moved.x() != 40 || moved.z() != 0, "moved to a new site");
        assertTrue(VillagerQuarryResiting.clear(moved, kept), "clear of what the village keeps clear");
        assertTrue(Math.abs(moved.x() - refused.centre().x()) > 1 || Math.abs(moved.z() - refused.centre().z()) > 1, "not the refused one");
        assertEquals(5L, moved.begunDay(), "no new stair of it follows the same day");
        assertEquals(2, quarry.quarries("village-a").size(), "the old quarry is kept, for its pit's keep-clear and its stairs' way up");
        assertEquals(40, quarry.quarries("village-a").getFirst().x());
    }

    @Test
    void withNoBlockLogASpentQuarryTakesNoNewSite() throws IOException {
        // Minds, as director, 2026-11-15: with no block log to ask (no CoreProtect), no new quarry site is taken.
        final VillagerQuarryStore.Quarry spent = new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, 83, true, 0, 0b1011, 4L);
        this.world.time(5L * VillagerQuarryProgress.TICKS_PER_DAY);
        this.ground = "minecraft:stone";
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of("village-a", spent));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        quarry.resiting(new VillagerQuarryResiting(this.core.survey, this.sites(), village -> List.of(new int[] {32, -8, 48, 8}),
            village -> Optional.empty(), Logger.getLogger("test")));
        this.core.survey.activityRefusal = "block_log_unavailable";
        for (int look = 0; look < 20; look++) {
            this.step(quarry);
        }
        assertEquals(40, quarry.quarries().get("village-a").x(), "no CoreProtect: it stays at its spent quarry");
        this.core.survey.activityRefusal = null;
        this.core.survey.activityState = ai.epic.core.api.world.BlockActivityState.FAILED;
        this.tick += VillagerQuarryResiting.REFUSED_SITE_TICKS;
        for (int look = 0; look < 20; look++) {
            this.step(quarry);
        }
        assertEquals(40, quarry.quarries().get("village-a").x(), "nor on a read that gives no answer");
    }

    @Test
    void aStairsFirstStepWaitsForThePitsMouthSoItsTopStanceIsOneBelowThePitFloor() throws IOException {
        // Minds, as director, 2026-11-15: Sandwall's miner Valerie dug a new stair's first step beside a pit cell left
        // standing; the step's stance lay two below the ground beside it and she was trapped in it for eight hours.
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int top = cells.indexOf(cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.STAIR).findFirst().orElseThrow());
        for (VillagerQuarryLayout.Cell pit : cells.subList(0, top)) {
            this.blocks.put(pit.x() + "," + pit.y() + "," + pit.z(), "minecraft:air");
        }
        final VillagerQuarryLayout.Cell mouth = VillagerQuarryLayout.mouth(40, 0, 64, 0).getFirst();
        assertEquals(List.of(41, 62, 0), List.of(mouth.x(), mouth.y(), mouth.z()), "beside the first step, at the pit floor's feet level");
        this.blocks.put(mouth.x() + "," + mouth.y() + "," + mouth.z(), "minecraft:sand");
        this.ground = "minecraft:stone";
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, top, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);

        this.step(quarry);
        assertEquals(List.of(mouth.x() + 0.5D, mouth.y() + 0.0D, mouth.z() + 0.5D), List.of(this.core.worldActions.last().target().x(),
            this.core.worldActions.last().target().y(), this.core.worldActions.last().target().z()),
            "the pit cell the first step is entered from, left standing, is dug before the step");
        assertEquals(top, quarry.quarries().get("village-a").next(), "the step stays next");
    }

    @Test
    void digsTheStepCellAboveAStairCellFirst() throws IOException {
        this.openMouths(0);
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int top = cells.indexOf(cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.STAIR).findFirst().orElseThrow());
        final VillagerQuarryLayout.Cell highest = cells.get(top);
        this.ground = "minecraft:stone";
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, top + 2, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);

        this.step(quarry);
        assertEquals(highest.y() + 0.0D, this.core.worldActions.last().target().y(), "the highest step cell still standing first");
        assertEquals(top + 2, quarry.quarries().get("village-a").next(), "the feet cell stays next");
    }

    @Test
    void digsAPassedFeetCellOfTheStepBeforeAgainFirst() throws IOException {
        this.openMouths(0);
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int top = cells.indexOf(cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.STAIR).findFirst().orElseThrow());
        for (int at = top; at < top + 2; at++) {
            this.blocks.put(cells.get(at).x() + "," + cells.get(at).y() + "," + cells.get(at).z(), "minecraft:air");
        }
        final VillagerQuarryLayout.Cell feet = cells.get(top + 2);
        this.blocks.put(feet.x() + "," + feet.y() + "," + feet.z(), "minecraft:stone");
        final VillagerQuarryLayout.Cell next = cells.get(top + 3);
        this.blocks.put(next.x() + "," + next.y() + "," + next.z(), "minecraft:stone");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, top + 3, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);

        this.step(quarry);
        assertEquals(List.of(feet.x() + 0.5D, feet.y() + 0.0D, feet.z() + 0.5D), List.of(this.core.worldActions.last().target().x(),
            this.core.worldActions.last().target().y(), this.core.worldActions.last().target().z()),
            "the step before's feet cell, passed after a failed dig, before the stair goes deeper");
    }

    @Test
    void aBranchCellWithNoPlaceToStandTakesTheRestOfItsArmWithIt() throws IOException {
        // Live 2026-11-29 on the test server: with 770,41..42,449 left standing, Dean walked from the mouth to each of the six
        // cells beyond them in turn and was refused every time; the other arm starts beside the stair and is not passed.
        this.openMouths(0);
        final var cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final var first = cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.BRANCH).findFirst().orElseThrow();
        final int arm = cells.indexOf(first);
        this.open(cells.subList(0, arm));
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, arm + 2, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.worldActions.refusal = ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, "no_interaction_standpoint", "test");

        this.step(quarry);
        this.arriveAtQuarryMouth(quarry);
        this.step(quarry);

        assertEquals(arm + 8, quarry.quarries().get("village-a").next(), "past the third cell and the five beyond it");
        assertTrue(!VillagerQuarryLayout.sameArm(40, 0, 0, first, cells.get(arm + 8)), "the other arm is not passed");
    }

    @Test
    void repairsTheSkippedStairBeforeOpeningItsBranch() throws IOException {
        this.openMouths(0);
        final var cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final var branch = cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.BRANCH)
            .findFirst().orElseThrow();
        final int branchIndex = cells.indexOf(branch);
        final var stair = cells.subList(0, branchIndex).stream()
            .filter(cell -> cell.part() == VillagerQuarryLayout.Part.STAIR).reduce((first, last) -> last).orElseThrow();
        for (var cell : cells.subList(0, branchIndex)) {
            if (cell.part() == VillagerQuarryLayout.Part.STAIR) {
                this.blocks.put(cell.x() + "," + cell.y() + "," + cell.z(), "minecraft:air");
            }
        }
        this.blocks.put(stair.x() + "," + stair.y() + "," + stair.z(), "minecraft:stone");
        this.blocks.put(branch.x() + "," + branch.y() + "," + branch.z(), "minecraft:stone");
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, branchIndex, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);

        this.step(quarry);
        this.arriveAtQuarryMouth(quarry);
        this.step(quarry);
        final var cut = this.core.worldActions.last();
        assertEquals(stair.x() + 0.5D, cut.target().x());
        assertEquals((double) stair.y(), cut.target().y());
        assertEquals(stair.z() + 0.5D, cut.target().z());
        assertEquals(branchIndex, quarry.quarries().get("village-a").next());
    }

    @Test
    void neverFollowsAVeinIntoAStepsTread() throws IOException {
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final VillagerQuarryLayout.Cell feet = new VillagerQuarryLayout.Cell(43, 60, 0, VillagerQuarryLayout.Part.STAIR);
        final int at = cells.indexOf(feet);
        this.open(cells.subList(0, at));
        this.blocks.put("43,59,0", "minecraft:coal_ore");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);

        this.step(quarry);
        assertEquals(60.0D, this.core.worldActions.last().target().y(), "the step's feet cell");
        this.core.worldActions.complete();
        this.blocks.put("43,60,0", "minecraft:air");
        for (int pass = 0; pass < 4 && this.core.worldActions.submissions.size() < 2; pass++) {
            this.step(quarry);
            if (!this.core.inventory.pickups.isEmpty()) {
                this.core.inventory.completePickup(1);
            }
        }
        assertEquals(2, this.core.worldActions.submissions.size(), "the miner digs on");
        assertTrue(this.core.worldActions.last().target().y() >= 60.0D, "the coal under the feet is the step's tread");
    }

    @Test
    void followsDirtItUncoversWhileTheChestsTakeDirt() throws IOException {
        // "miners can mine dirt and bring it to the surface", for a village with no dirt ground.
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final VillagerQuarryLayout.Cell feet = new VillagerQuarryLayout.Cell(43, 60, 0, VillagerQuarryLayout.Part.STAIR);
        final int at = cells.indexOf(feet);
        this.open(cells.subList(0, at));
        final java.util.Set<String> layout = new java.util.HashSet<>();
        cells.forEach(cell -> layout.add(cell.x() + "," + cell.y() + "," + cell.z()));
        VillagerQuarryLayout.floors(cells).forEach(cell -> layout.add(cell.x() + "," + cell.y() + "," + cell.z()));
        final String beside = java.util.stream.Stream.of("42,60,0", "44,60,0", "43,60,1", "43,60,-1", "43,61,0")
            .filter(key -> !layout.contains(key)).findFirst().orElseThrow();
        this.blocks.put(beside, "minecraft:dirt");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);

        this.step(quarry);
        this.core.worldActions.complete();
        this.blocks.put("43,60,0", "minecraft:air");
        for (int pass = 0; pass < 4 && this.core.worldActions.submissions.size() < 2; pass++) {
            this.step(quarry);
            if (!this.core.inventory.pickups.isEmpty()) {
                this.core.inventory.completePickup(1);
            }
        }
        final String[] dirt = beside.split(",");
        assertEquals(Double.parseDouble(dirt[0]) + 0.5D, this.core.worldActions.last().target().x(), "the dirt it uncovered comes next");
        assertEquals(Double.parseDouble(dirt[2]) + 0.5D, this.core.worldActions.last().target().z());
    }

    @Test
    void cutsACobwebItUncoversWithItsSword() throws IOException {
        // Minds, as director, 2026-11-14: with no player near no spider spawns, so a quarry's webs are a village's string.
        final String beside = this.webBesideTheFeetCell();
        final VillagerQuarry quarry = this.quarryAtTheFeetCell();
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:iron_sword", 1);
        this.step(quarry);
        this.core.worldActions.complete();
        this.blocks.put("43,60,0", "minecraft:air");
        final int countsBeforeTheWeb = this.core.inventory.aggregateReads.getOrDefault(this.miner.actorId(), 0);
        for (int pass = 0; pass < 4 && this.core.worldActions.submissions.size() < 2; pass++) {
            this.step(quarry);
            if (!this.core.inventory.pickups.isEmpty()) {
                this.core.inventory.completePickup(1);
            }
        }
        final String[] web = beside.split(",");
        assertEquals(Double.parseDouble(web[0]) + 0.5D, this.core.worldActions.last().target().x(), "the web it uncovered comes next");
        assertEquals(Double.parseDouble(web[2]) + 0.5D, this.core.worldActions.last().target().z());
        assertEquals("minecraft:cobweb", this.core.worldActions.last().expectedBlockKey());
        assertEquals("minecraft:iron_sword", this.core.inventory.held.get(this.miner.actorId()).value(), "cut with the sword in hand");
        assertTrue(this.core.inventory.aggregateReads.getOrDefault(this.miner.actorId(), 0) > countsBeforeTheWeb,
            "the sword check for the uncovered web reads quantities only");
        final var cut = this.core.worldActions.last();
        assertTrue(cut.trackBreakDrops());
        assertEquals("minecraft:iron_sword", cut.carriedItem().orElseThrow().value());
        final var drop = new ai.epic.core.api.world.WorldActionDrop(java.util.UUID.randomUUID(),
            ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(this.miner.snapshot()).orElseThrow(),
            cut.target().worldId(), VillagerWebString.STRING, 1);
        this.blocks.put(beside, "minecraft:air");
        this.core.inventory.droppedItems.add(VillagerWebString.STRING);
        this.core.worldActions.completeBreak(List.of(drop));
        this.step(quarry);
        final var originalPickup = this.core.inventory.pickups.getLast();
        assertEquals(Optional.of(cut.requestId()), originalPickup.breakOrigin());
        assertEquals(Optional.of(drop.entityId()), originalPickup.exactItemEntity());
        this.core.inventory.failPickup("origin_no_longer_available");
        final int previous = this.core.inventory.pickups.size();
        this.step(quarry);
        assertEquals(previous, this.core.inventory.pickups.size(), "a lost original does not become loose string");
    }

    @Test
    void requestsASwordForAnUncoveredWebWhileLeadStringIsShortAndCutsItOnceArmed() throws IOException {
        // A lead requires five string. The miner leaves the web until there is a shortage and still needs a sword.
        final String beside = this.webBesideTheFeetCell();
        final java.util.List<String> said = new java.util.ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                said.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        this.quarryLog.addHandler(handler);
        try {
            final VillagerQuarry quarry = this.quarryAtTheFeetCell();
            final int[] storedString = {5};
            quarry.swordForWebsWhere(villageKey -> VillagerRuntimeHost.needsGatheredString(false, true, storedString[0]));
            this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
            this.step(quarry);
            this.core.worldActions.complete();
            this.blocks.put("43,60,0", "minecraft:air");
            for (int pass = 0; pass < 4; pass++) {
                this.step(quarry);
                if (!this.core.inventory.pickups.isEmpty()) {
                    this.core.inventory.completePickup(1);
                }
            }
            assertTrue(this.core.worldActions.submissions.stream().noneMatch(action -> "minecraft:cobweb".equals(action.expectedBlockKey())));
            assertEquals(1, said.stream().filter(line -> line.contains("uncovers a cobweb") && line.contains("carries no sword")).count(),
                "said once: " + said);
            assertTrue(quarry.wishes(this.miner.actorId()).stream().noneMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:stone_sword"))),
                "no sword while nobody waits on string");
            storedString[0] = 4;
            assertEquals(1, quarry.wishes(this.miner.actorId()).stream()
                .filter(wish -> wish.accepted().contains(new ItemKey("minecraft:wooden_sword")) && wish.wanted() == 1).count(),
                "one sword while the lead order is short one string");

            this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_sword", 1);
            final int before = this.core.worldActions.submissions.size();
            for (int pass = 0; pass < 8 && this.core.worldActions.submissions.stream().skip(before)
                .noneMatch(action -> "minecraft:cobweb".equals(action.expectedBlockKey())); pass++) {
                this.core.worldActions.complete();
                if (!this.core.inventory.pickups.isEmpty()) {
                    this.core.inventory.completePickup(1);
                }
                this.step(quarry);
            }
            final String[] web = beside.split(",");
            assertEquals(Double.parseDouble(web[0]) + 0.5D, this.core.worldActions.last().target().x(), "armed, it cuts the web it left");
            assertEquals("minecraft:wooden_sword", this.core.inventory.held.get(this.miner.actorId()).value());
        } finally {
            this.quarryLog.removeHandler(handler);
        }
    }

    @Test
    void afterARestartReadsItsDugCellsForAWebAndCutsItWithItsSword() throws IOException {
        // Minds, as director, 2026-11-14: a web beside a dug cell is never uncovered again, so a start reads them anew.
        final String beside = this.webBesideTheFeetCell();
        this.blocks.put("43,60,0", "minecraft:air");
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int past = cells.indexOf(new VillagerQuarryLayout.Cell(43, 60, 0, VillagerQuarryLayout.Part.STAIR)) + 1;
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, past, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_sword", 1);
        this.step(quarry);
        final String[] web = beside.split(",");
        assertEquals("minecraft:cobweb", this.core.worldActions.last().expectedBlockKey(), "the web beside a dug cell is cut first");
        assertEquals(Double.parseDouble(web[0]) + 0.5D, this.core.worldActions.last().target().x());
    }

    /** Opens the quarry's cells before its feet cell at 43,60,0 and puts a cobweb beside that cell, off the layout. */
    private String webBesideTheFeetCell() {
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int at = cells.indexOf(new VillagerQuarryLayout.Cell(43, 60, 0, VillagerQuarryLayout.Part.STAIR));
        this.open(cells.subList(0, at));
        final java.util.Set<String> layout = new java.util.HashSet<>();
        cells.forEach(cell -> layout.add(cell.x() + "," + cell.y() + "," + cell.z()));
        VillagerQuarryLayout.floors(cells).forEach(cell -> layout.add(cell.x() + "," + cell.y() + "," + cell.z()));
        final String beside = java.util.stream.Stream.of("42,60,0", "44,60,0", "43,60,1", "43,60,-1", "43,61,0")
            .filter(key -> !layout.contains(key)).findFirst().orElseThrow();
        this.blocks.put(beside, "minecraft:cobweb");
        return beside;
    }

    private VillagerQuarry quarryAtTheFeetCell() throws IOException {
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int at = cells.indexOf(new VillagerQuarryLayout.Cell(43, 60, 0, VillagerQuarryLayout.Part.STAIR));
        return this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void unsupportedWetTreadRotatesOnlyAfterEveryFaceIsRead(boolean unreadFace) throws IOException {
        final var cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int at = cells.indexOf(new VillagerQuarryLayout.Cell(45, 58, 0, VillagerQuarryLayout.Part.STAIR)) + 1;
        this.open(cells.subList(0, at));
        for (String face : List.of("43,59,0", "43,60,0", "42,59,0", "44,59,0", "43,59,-1", "43,59,1")) {
            this.blocks.put(face, "minecraft:air");
        }
        this.blocks.put("43,58,0", "minecraft:water");
        if (unreadFace) this.blocks.put("43,59,1", VillagerSavedGround.UNSAVED);
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 4);

        this.step(quarry);

        final var saved = new VillagerQuarryStore(this.database).load().get("village-a");
        if (unreadFace) {
            assertEquals(0, saved.direction());
            assertEquals(at, saved.next());
            assertEquals(1, this.core.navigation.requestsFor(this.miner.actorId()).size());
        } else {
            assertEquals(1, saved.direction());
            assertEquals(Set.of(0, 1), Set.copyOf(saved.stairDirections()));
            assertTrue(this.core.navigation.requestsFor(this.miner.actorId()).isEmpty());
        }
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals("minecraft:air", this.blocks.get("43,59,0"));
    }

    @Test
    void putsBackADugStepsMissingTreadFirst() throws IOException {
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int at = cells.indexOf(new VillagerQuarryLayout.Cell(45, 58, 0, VillagerQuarryLayout.Part.STAIR)) + 1;
        this.open(cells.subList(0, at));
        this.blocks.put("43,59,0", "minecraft:air");
        this.blocks.put("43,58,0", "minecraft:air");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 4);

        this.step(quarry);
        this.arriveAtQuarryMouth(quarry);
        this.step(quarry);
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        // Live 2026-11-29 on the test server: aimed at the bottom of a hole six deep, Firholt's fill sent its miner into a cave.
        assertEquals(List.of(43.5D, 59.0D, 0.5D), List.of(this.core.worldActions.last().target().x(),
            this.core.worldActions.last().target().y(), this.core.worldActions.last().target().z()),
            "the tread's own cell, from the stair above, though the hole under it is two deep");
        assertEquals("minecraft:cobblestone", this.core.inventory.held.get(this.miner.actorId()).value());
        this.core.worldActions.complete();
        this.blocks.put("43,59,0", "minecraft:cobblestone");
        this.step(quarry);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind(), "with every tread back it digs on");
        assertEquals(at, quarry.quarries().get("village-a").next(), "filling leaves the quarry's next cell");
    }

    @Test
    void aStarvingMinerWithNoBlockTakesOneFromTheStairsWallForAMissingTread() throws IOException {
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int at = cells.indexOf(new VillagerQuarryLayout.Cell(45, 58, 0, VillagerQuarryLayout.Part.STAIR)) + 1;
        this.open(cells.subList(0, at));
        this.blocks.put("43,59,0", "minecraft:air");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 1,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        // It starves, so the host lets the quarry have it for the tread alone.
        quarry.repairOnly(Set.of(this.miner.actorId()));
        assertTrue(quarry.treadMissing("village-a", this.world.world()));

        this.step(quarry);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(List.of(44.5D, 60.0D, 1.5D), List.of(this.core.worldActions.last().target().x(),
            this.core.worldActions.last().target().y(), this.core.worldActions.last().target().z()),
            "beside the head of the step below the broken one, a niche and no hole in the way");

        this.blocks.put("43,59,0", "minecraft:cobblestone");
        final VillagerQuarry whole = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
        whole.repairOnly(Set.of(this.miner.actorId()));
        final int before = this.core.worldActions.submissions.size();
        this.step(whole);
        assertEquals(before, this.core.worldActions.submissions.size(), "with every tread in place a starving miner digs nothing");
    }

    @Test
    void aStarvingMinerDigsOutAStairCellThatClosedAgain() throws IOException {
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int at = cells.indexOf(new VillagerQuarryLayout.Cell(45, 58, 0, VillagerQuarryLayout.Part.STAIR)) + 1;
        this.open(cells.subList(0, at));
        this.blocks.put("43,61,0", "minecraft:gravel");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 1,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        quarry.repairOnly(Set.of(this.miner.actorId()));
        assertTrue(quarry.stairBroken("village-a", this.world.world()));

        this.step(quarry);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(List.of(43.5D, 61.0D, 0.5D), List.of(this.core.worldActions.last().target().x(),
            this.core.worldActions.last().target().y(), this.core.worldActions.last().target().z()));
    }

    @Test
    void aStepOverAnOpenTreadIsNotDugAndItsStairEnds() throws IOException {
        // Live 2026-11-29 on the test server: Firholt's step at 644,42,-1165 was dug over a tread already open six deep, a natural
        // cavity, and the stair could not be mended from then on.
        this.openMouths(0, 1);
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int at = cells.indexOf(new VillagerQuarryLayout.Cell(44, 61, 0, VillagerQuarryLayout.Part.STAIR));
        this.open(cells.subList(0, at));
        this.blocks.put("44,58,0", "minecraft:cave_air");
        this.ground = "minecraft:stone";
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);

        this.step(quarry);
        assertTrue(this.core.worldActions.submissions.isEmpty(), "no cell of the step over the hole is dug");
        assertTrue(this.core.navigation.requestsFor(this.miner.actorId()).isEmpty(), "and nobody is sent to it");
        assertTrue(quarry.quarries().get("village-a").stairEnded());
        assertEquals(at, quarry.quarries().get("village-a").next());

        this.step(quarry);
        assertEquals(1, quarry.quarries().get("village-a").direction(), "a new stair begins from the pit's next side");
    }

    @Test
    void aMissingTreadWithNothingToPlaceAgainstEndsItsStairAndANewOneBegins() throws IOException {
        this.openMouths(0, 1);
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int at = cells.indexOf(new VillagerQuarryLayout.Cell(45, 58, 0, VillagerQuarryLayout.Part.STAIR)) + 1;
        this.open(cells.subList(0, at));
        // The step's tread at 43,59,0 lies open over a cavity: nothing beside it or under it.
        for (String cave : List.of("43,59,0", "43,58,0", "43,57,0", "42,59,0", "44,59,0", "43,59,-1", "43,59,1")) {
            this.blocks.put(cave, "minecraft:cave_air");
        }
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 4);

        this.step(quarry);

        final var saved = new VillagerQuarryStore(this.database).load().get("village-a");
        assertEquals(1, saved.direction(), "the stair has ended and a new one begins from the pit's next side");
        assertEquals(Set.of(0, 1), Set.copyOf(saved.stairDirections()));
        assertTrue(this.core.worldActions.submissions.isEmpty(), "no block is asked into the cavity");
        assertTrue(this.core.navigation.requestsFor(this.miner.actorId()).isEmpty(), "and nobody is sent to it");
        assertFalse(quarry.stairBroken("village-a", this.world.world()));
    }

    @Test
    void aMissingTreadCoreCannotReachIsTriedAtItsOwnLevelThenEndsItsStairAndANewOneBegins() throws IOException {
        // Live 2026-11-29 on the test server: every fill of Firholt's broken step timed out on its approach, for as long as it stood.
        this.openMouths(0, 1);
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int at = cells.indexOf(new VillagerQuarryLayout.Cell(45, 58, 0, VillagerQuarryLayout.Part.STAIR)) + 1;
        this.open(cells.subList(0, at));
        for (String hole : List.of("43,59,0", "43,58,0", "43,57,0")) {
            this.blocks.put(hole, "minecraft:cave_air");
        }
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 4);

        this.step(quarry);
        this.arriveAtQuarryMouth(quarry);
        // A body standing in the cell is the moment's refusal, not the tread's: it costs the stair no try.
        this.core.worldActions.refusal = ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.CONFLICT, "target_obstructed", "test");
        this.step(quarry);
        this.tick += VillagerQuarry.AFTER_FAILURE_TICKS;
        for (int tried = 1; tried <= VillagerQuarryProgress.TREAD_TRIES; tried++) {
            // The first is refused outright for want of a stand point; the others time out on their approach.
            this.core.worldActions.refusal = tried > 1 ? null
                : ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.CONFLICT, "no_interaction_standpoint", "test");
            this.step(quarry);
            assertEquals(1 + tried, this.core.worldActions.submissions.size());
            assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
            assertEquals(59.0D, this.core.worldActions.last().target().y(), "the tread's own level: nobody is sent to the hole's floor");
            assertFalse(quarry.quarries().get("village-a").stairEnded());
            if (tried > 1) {
                this.core.worldActions.fail("approach_timed_out");
                this.step(quarry);
            }
            this.tick += VillagerQuarry.AFTER_FAILURE_TICKS;
        }
        assertTrue(quarry.quarries().get("village-a").stairEnded(), "after its tries the stair is given up");
        assertFalse(quarry.stairBroken("village-a", this.world.world()), "and its tread is no longer anyone's job");

        this.step(quarry);
        assertEquals(1, quarry.quarries().get("village-a").direction(), "a new stair begins from the pit's next side");
        assertEquals(1 + VillagerQuarryProgress.TREAD_TRIES, this.core.worldActions.submissions.stream()
            .filter(action -> action.kind() == WorldActionKind.PLACE_BLOCK).count(), "the fill is asked no more");
    }

    @Test
    void aWallBlockRefusedForAMissingTreadIsNotAskedForEver() throws IOException {
        // Live 2026-11-29 on the test server: Firholt's miner was refused the same enclosed wall block ninety times in a day.
        this.openMouths(0, 1);
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int at = cells.indexOf(new VillagerQuarryLayout.Cell(45, 58, 0, VillagerQuarryLayout.Part.STAIR)) + 1;
        this.open(cells.subList(0, at));
        this.blocks.put("43,59,0", "minecraft:air");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        final java.util.function.Predicate<WorldActionRequest> wall = action -> action.target().x() == 44.5D
            && action.target().y() == 60.0D && action.target().z() == 1.5D;
        this.core.worldActions.decide = action -> wall.test(action) ? ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, "no_interaction_standpoint", "test") : null;

        for (int look = 0; look < VillagerQuarryProgress.TREAD_TRIES + 3; look++) {
            this.step(quarry);
            this.tick += VillagerQuarry.AFTER_FAILURE_TICKS;
        }

        assertEquals(VillagerQuarryProgress.TREAD_TRIES, this.core.worldActions.submissions.stream().filter(wall).count(),
            "the wall block nobody can reach is asked its tries and no more");
        assertEquals(1, quarry.quarries().get("village-a").direction(), "the stair has ended and a new one begins");
        assertEquals(VillagerQuarryLayout.cells(40, 0, 64, 1, 16).get(83).z() + 0.5D, this.core.worldActions.last().target().z(),
            "and the new stair is dug");
    }

    @Test
    void putsBackAMissingTreadBeforeStoringWhatItCarries() throws IOException {
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int at = cells.indexOf(new VillagerQuarryLayout.Cell(45, 58, 0, VillagerQuarryLayout.Part.STAIR)) + 1;
        this.open(cells.subList(0, at));
        this.blocks.put("43,59,0", "minecraft:air");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 1,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, at, false)));
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:cobblestone", 40);

        this.step(quarry);
        this.arriveAtQuarryMouth(quarry);
        this.step(quarry);
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind(), "before a deposit of what it carries");
        assertEquals(59.0D, this.core.worldActions.last().target().y());
    }

    @Test
    void passesAPitCellCoreFindsNoStandpointFor() throws IOException {
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.worldActions.refusal = ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, "no_interaction_standpoint", "test");
        this.step(quarry);
        assertEquals(1, quarry.quarries().values().iterator().next().next());
    }

    @Test
    void anIntactCellAloneDoesNotReleaseAnOriginalBreakAfterRestart() throws IOException {
        final var first = this.openStairWithUnsettledBreak();
        final var store = new VillagerQuarryStore(this.database);
        final var original = store.loadBreaks().get("village-a");
        final var cell = original.target();
        first.stop();
        this.blocks.put(cell.x() + "," + cell.y() + "," + cell.z(), original.beforeBlock());
        this.core.worldActions.statuses.remove(original.request());
        final var reopened = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());

        this.step(reopened);
        this.step(reopened);
        assertEquals(original, store.loadBreaks().get("village-a"));
        assertEquals(original.nextCell(), store.load().get("village-a").next());
        assertEquals(1, this.core.worldActions.submissions.size());

        this.core.worldActions.fail("server_stopped");
        this.step(reopened);
        assertTrue(store.loadBreaks().isEmpty());
        assertEquals(original.nextCell(), store.load().get("village-a").next());
    }

    @Test
    void heldToolChangeRetriesTheSameUncutCell() throws IOException {
        final VillagerQuarry quarry = this.openStairWithUnsettledBreak();
        final var store = new VillagerQuarryStore(this.database);
        final var original = this.core.worldActions.last();
        final var cell = store.loadBreaks().get("village-a").target();
        this.blocks.put(cell.x() + "," + cell.y() + "," + cell.z(), original.expectedBlockKey());
        assertEquals(original.requestId(), store.loadBreaks().get("village-a").request());

        this.core.worldActions.fail("held_tool_changed");
        this.step(quarry);
        assertEquals(83, quarry.quarries().get("village-a").next());
        assertEquals(83, store.load().get("village-a").next());
        assertTrue(store.loadBreaks().isEmpty(), "the failed intent releases without advancing");
        assertEquals(1, this.core.worldActions.submissions.size());

        this.tick += VillagerQuarry.AFTER_FAILURE_TICKS;
        this.step(quarry);
        final var retry = this.core.worldActions.last();
        assertEquals(2, this.core.worldActions.submissions.size());
        assertEquals(original.target(), retry.target());
        assertNotEquals(original.requestId(), retry.requestId());
        assertEquals(retry.requestId(), store.loadBreaks().get("village-a").request());

        this.core.worldActions.completeBreak(List.of());
        this.step(quarry);
        assertEquals(84, store.load().get("village-a").next(), "only the successful retry advances");
        assertTrue(store.loadBreaks().isEmpty());
    }

    @Test
    void aDigLeavesAPlayersBlockStandingAndTriesAgainWhenCoreCannotJudgeYet() throws IOException {
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.step(quarry);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertTrue(this.core.worldActions.last().constraints().naturalBlocksOnly(), "a dig asks Core to leave a player's block alone");

        this.core.worldActions.fail("block_provenance_unknown");
        this.step(quarry);
        assertEquals(0, quarry.quarries().values().iterator().next().next(), "Core could not judge yet: the cell is not passed");
        this.tick += VillagerMutations.PROVENANCE_RETRY_TICKS;
        this.step(quarry);
        assertEquals(2, this.core.worldActions.submissions.size(), "the same dig is tried again");
        assertEquals(this.core.worldActions.submissions.getFirst().target(), this.core.worldActions.last().target());

        this.core.worldActions.fail("player_placed");
        this.step(quarry);
        assertEquals(1, quarry.quarries().values().iterator().next().next(), "a player's block stands; the quarry digs on past it");
    }

    @Test
    void breaksSnowCoverBeforeThePitCellUnderIt() throws IOException {
        final VillagerQuarryStore.Quarry fresh = new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, 0, false);
        this.blocks.put("37,65,-3", "minecraft:snow");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of("village-a", fresh));
        this.step(quarry);
        assertEquals("minecraft:snow", this.core.worldActions.last().expectedBlockKey());
        assertEquals(65.0D, Math.floor(this.core.worldActions.last().target().y()));
        this.core.worldActions.complete();
        this.blocks.put("37,65,-3", "minecraft:air");
        this.step(quarry);
        this.step(quarry);
        assertEquals("minecraft:grass_block", this.core.worldActions.last().expectedBlockKey());
        assertEquals(0, quarry.quarries().get("village-a").next(), "the snow was not a layout cell");
    }

    @Test
    void aWoodenPickaxeAtTheBottomOfAVillageWantingIronNeedsAStoneOne() throws IOException {
        // Live 2026-11-30, the test server: Firholt's stand-in miner Rachel waited at the stair's bottom with a wooden pickaxe.
        final int size = VillagerQuarryLayout.cells(40, 0, 64, 0, 16).size();
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, size, false)));
        quarry.ironBranchWhere(village -> true);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);

        this.step(quarry);
        final var need = quarry.wishes(this.miner.actorId()).stream()
            .filter(wish -> wish.purpose() == ai.epic.villagers.api.VillagerWishPurpose.TOOL).findFirst().orElseThrow();
        assertEquals(ai.epic.villagers.api.VillagerWishKind.NEED, need.kind(), "a need, so a village with unmet needs reaches it");
        assertEquals(new ItemKey("minecraft:stone_pickaxe"), need.accepted().getFirst());
        assertFalse(need.accepted().contains(new ItemKey("minecraft:wooden_pickaxe")));
        assertFalse(need.accepted().contains(new ItemKey("minecraft:golden_pickaxe")));

        quarry.ironBranchWhere(village -> false);
        this.step(quarry);
        assertTrue(quarry.wishes(this.miner.actorId()).isEmpty(), "no iron wanted, no better pickaxe needed");
    }

    @Test
    void digsOnPastATorchCellThenGoesBackToHangIt() throws IOException {
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int torchIndex = cells.indexOf(cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.TORCH).findFirst().orElseThrow());
        final VillagerQuarryLayout.Cell torch = cells.get(torchIndex);
        this.blocks.put(torch.x() + "," + torch.y() + "," + torch.z(), "minecraft:air");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, torchIndex, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);

        this.step(quarry);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind(), "no torch, so it digs on");
        assertEquals(torchIndex + 1, quarry.quarries().get("village-a").next(), "the torch cell is passed, owed");
        assertEquals(ai.epic.villagers.api.VillagerWishPurpose.LIGHT, quarry.wishes(this.miner.actorId()).getFirst().purpose());
        this.core.worldActions.complete();
        this.step(quarry);

        this.core.inventory.carry(this.miner.actorId(), "minecraft:torch", 4);
        for (int pass = 0; pass < 6 && this.core.worldActions.last().kind() != WorldActionKind.PLACE_BLOCK; pass++) {
            // The dig's pickup finishes first.
            this.core.worldActions.complete();
            this.step(quarry);
        }
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind(), "back to the owed torch");
        assertEquals(Optional.of(ai.epic.core.api.world.BlockSide.SOUTH), this.core.worldActions.last().placedAgainst());
        assertEquals("minecraft:torch", this.core.inventory.held.get(this.miner.actorId()).value());
        assertTrue(quarry.wishes(this.miner.actorId()).isEmpty());
        this.core.worldActions.complete();
        this.step(quarry);
        assertEquals(torchIndex + 1, quarry.quarries().get("village-a").next(), "hanging an owed torch leaves the next cell");
    }

    @Test
    void aStandInMinerHoldsItsBestPickaxeForTheQuarryAndNobodyElseDoes() throws IOException {
        // Live 2026-11-29 on the test server: Rachel, a stand-in miner, was handed a wooden pickaxe ("a stand-in miner needs a
        // pickaxe") and 38 seconds later paid for a shovel with it: her own role keeps no pickaxe.
        final VillagerResidentView weaver = VillagerResidentViews.view(
            this.world, 20, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 30, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final ItemKey wooden = new ItemKey("minecraft:wooden_pickaxe");
        final ItemKey stone = new ItemKey("minecraft:stone_pickaxe");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.inventory.carry(weaver.actorId(), wooden.value(), 1);
        this.core.inventory.carry(farmer.actorId(), wooden.value(), 1);
        final VillagerResidentCapture noMiner = VillagerResidentViews.capture(this.tick, weaver, farmer);
        assertTrue(VillagerQuarry.standInMiner(weaver, noMiner));
        assertTrue(quarry.reservedTools(weaver.actorId()).isEmpty(), "nobody stands in before the first check");

        quarry.tick(this.tick, noMiner, Set.of(), Set.of(weaver.actorId(), farmer.actorId()));
        this.tick += VillagerQuarry.CHECK_PERIOD_TICKS;
        assertEquals(Set.of(wooden), quarry.reservedTools(weaver.actorId()));
        assertTrue(quarry.reservedTools(farmer.actorId()).isEmpty(), "a neighbour's pickaxe is its own to trade");
        this.core.inventory.carry(weaver.actorId(), stone.value(), 1);
        assertEquals(Set.of(stone), quarry.reservedTools(weaver.actorId()), "the better one is held; the lesser is spare");

        // With a miner in the village nobody stands in, and the miner's own pickaxe is its role's to keep.
        this.core.inventory.carry(this.miner.actorId(), stone.value(), 1);
        quarry.tick(this.tick, VillagerResidentViews.capture(this.tick, this.miner, weaver, farmer), Set.of(),
            Set.of(this.miner.actorId(), weaver.actorId(), farmer.actorId()));
        assertTrue(quarry.reservedTools(weaver.actorId()).isEmpty());
        assertTrue(quarry.reservedTools(this.miner.actorId()).isEmpty());
    }

    @Test
    void aTorchCellWithNoWallBesideItWhoseTorchAlreadyStandsBelowOwesNothing() throws IOException {
        // Live 2026-11-30 on the test server, Stonefield's new stair: the torch cell had no wall beside it, so its torch goes on
        // the block below; one stood there already, and the quarry asked for it 27 times, target_not_replaceable.
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int torchIndex = cells.indexOf(cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.TORCH).findFirst().orElseThrow());
        final VillagerQuarryLayout.Cell torch = cells.get(torchIndex);
        this.blocks.put(torch.x() + "," + torch.y() + "," + torch.z(), "minecraft:air");
        for (int[] side : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
            this.blocks.put((torch.x() + side[0]) + "," + torch.y() + "," + (torch.z() + side[1]), "minecraft:air");
        }
        this.blocks.put(torch.x() + "," + (torch.y() - 1) + "," + torch.z(), "minecraft:torch");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, torchIndex + 1, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:torch", 4);

        this.step(quarry);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind(), "the torch stands already, so it digs");
        assertTrue(quarry.wishes(this.miner.actorId()).isEmpty(), "and wishes for no torch");
    }

    @Test
    void aTorchCoreRefusesToPlaceIsLeftAndNotAskedAgain() throws IOException {
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(40, 0, 64, 0, 16);
        final int torchIndex = cells.indexOf(cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.TORCH).findFirst().orElseThrow());
        final VillagerQuarryLayout.Cell torch = cells.get(torchIndex);
        this.blocks.put(torch.x() + "," + torch.y() + "," + torch.z(), "minecraft:air");
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, torchIndex + 1, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:torch", 4);
        this.core.worldActions.refusal = ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, "target_not_replaceable", "test");

        this.step(quarry);
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind(), "the owed torch is asked once");
        final int asked = this.core.worldActions.submissions.size();
        this.core.worldActions.refusal = null;
        this.tick += VillagerQuarry.AFTER_FAILURE_TICKS + 1;
        this.step(quarry);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind(), "then it is left and the miner digs");
        assertTrue(this.core.worldActions.submissions.size() > asked);
    }

    @Test
    void unloadedOwedTorchDoesNotPreemptTheNextCut() throws IOException {
        // The first torch is at x=47. The next cut is across the chunk boundary at x=48.
        final var cells = VillagerQuarryLayout.cells(44, 0, 64, 0, 16);
        final int torchIndex = cells.indexOf(cells.stream()
            .filter(cell -> cell.part() == VillagerQuarryLayout.Part.TORCH).findFirst().orElseThrow());
        final var torch = cells.get(torchIndex);
        final var cut = cells.get(torchIndex + 1);
        this.open(cells.subList(0, torchIndex + 1));
        this.world.unloadedChunks.add("2,0");
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(44, 0, 64, 0, 16, torchIndex + 1, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(this.miner.actorId(), "minecraft:torch", 4);

        this.step(quarry);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(cut.x() + 0.5, this.core.worldActions.last().target().x());
        this.world.unloadedChunks.clear();
        for (int pass = 0; pass < 6 && this.core.worldActions.last().kind() != WorldActionKind.PLACE_BLOCK; pass++) {
            this.core.worldActions.complete();
            this.step(quarry);
        }
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(torch.x() + 0.5, this.core.worldActions.last().target().x());
    }

    @Test
    void deepApproachStartsAtTheMouthBeforeRoutingToTheCut() {
        final var mouth = VillagerQuarryLayout.mouth(755, 498, 77, 3).getFirst();
        final var cut = new VillagerQuarryLayout.Cell(755, 39, 461, VillagerQuarryLayout.Part.STAIR);
        assertEquals(mouth, VillagerQuarry.approachGoal(new org.bukkit.Location(this.world.world(), 779.5, 68, 602.5), cut, mouth));
        assertEquals(cut, VillagerQuarry.approachGoal(new org.bukkit.Location(this.world.world(), 755.5, 75, 497.5), cut, mouth));
        assertEquals(cut, VillagerQuarry.approachGoal(new org.bukkit.Location(this.world.world(), 755.5, 43, 464.5), cut, mouth));
        // Live 2026-11-29 on the test server: after a pickup Dean stood in the column of its next cut and was sent up to the mouth.
        assertEquals(cut, VillagerQuarry.approachGoal(new org.bukkit.Location(this.world.world(), 755.3, 40, 461.2), cut, mouth),
            "standing in the cut's own column is on the stair");
        assertEquals(mouth, VillagerQuarry.approachGoal(new org.bukkit.Location(this.world.world(), 755.5, 62, 449.5), cut, mouth),
            "overland past the stair's end is not");
    }

    @Test
    void loadedDeepCutStartsAtTheStairEntrance() throws IOException {
        final int cursor = 263;
        final var cells = VillagerQuarryLayout.cells(755, 498, 77, 3, 16);
        final var mouth = VillagerQuarryLayout.mouth(755, 498, 77, 3).getFirst();
        this.open(cells.subList(0, cursor));
        for (final var floor : VillagerQuarryLayout.floors(cells)) {
            this.blocks.put(floor.x() + "," + floor.y() + "," + floor.z(), "minecraft:stone");
        }
        this.miner.position().setX(779.5);
        this.miner.position().setY(68.0);
        this.miner.position().setZ(602.5);
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(755, 498, 77, 3, 16, cursor, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);

        this.step(quarry);
        final var walk = this.core.navigation.requestsFor(this.miner.actorId()).getFirst();
        final var target = this.core.navigation.requests.get(walk).target();
        assertEquals(mouth.x() + 0.5D, target.x());
        assertEquals((double) mouth.y(), target.y());
        assertEquals(mouth.z() + 0.5D, target.z());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(ai.epic.core.api.navigation.SurfaceRoutePreference.PREFER_SURFACE,
            this.core.navigation.requests.get(walk).constraints().surfaceRoutePreference(), "the walk to the mouth is overland");

        this.miner.position().setX(target.x());
        // Core may accept a standable arrival projected above the requested mouth.
        this.miner.position().setY(target.y() + 3.0D);
        this.miner.position().setZ(target.z());
        assertTrue(quarry.activeActorIds().contains(this.miner.actorId()));
        this.core.navigation.arrive(walk);
        quarry.settleApproaches(this.tick);
        final var busy = quarry.activeActorIds();
        assertTrue(busy.isEmpty(), "The host must not snapshot the terminal walk as current work");
        quarry.tick(this.tick, VillagerResidentViews.capture(this.tick, this.miner), Set.of(), busy);
        // Live 2026-11-29 on the test server: a dig asked from the mouth for a cut forty below timed out with the miner overland.
        // The miner is walked down by known stair steps, twelve at a time, and digs once the cut is within Core's reach.
        final var feet = new java.util.ArrayList<Double>();
        for (int legs = 0; legs < 6 && this.core.worldActions.submissions.isEmpty(); legs++) {
            final var leg = this.core.navigation.requestsFor(this.miner.actorId()).getLast();
            final var step = this.core.navigation.requests.get(leg).target();
            assertEquals(ai.epic.core.api.navigation.SurfaceRoutePreference.DIRECT,
                this.core.navigation.requests.get(leg).constraints().surfaceRoutePreference(),
                "a leg below ground is asked direct: with the surface preference Core's first step is a surface frontier");
            feet.add(step.y());
            this.miner.position().setX(step.x());
            this.miner.position().setY(step.y());
            this.miner.position().setZ(step.z());
            this.core.navigation.arrive(leg);
            this.tick += VillagerQuarry.CHECK_PERIOD_TICKS;
            quarry.settleApproaches(this.tick);
            quarry.tick(this.tick, VillagerResidentViews.capture(this.tick, this.miner), Set.of(), quarry.activeActorIds());
        }
        assertEquals(List.of(mouth.y() - 12.0D, mouth.y() - 24.0D), feet, "two legs down the stair");
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(cells.get(cursor).z() + 0.5D, this.core.worldActions.last().target().z());
        assertEquals(cursor, quarry.quarries().get("village-a").next());
    }

    @Test
    void theFirstLegAfterTheMouthArrivalIsTakenFromTheMouthNotTheCapturesOlderPosition() throws IOException {
        // Live 2026-11-29 on the test server: Robert's walk to the mouth 769,81,489 arrived, and in the same pass he was sent
        // straight for the cut 769,16,424; that walk failed its planning limit four minutes later.
        final int cursor = 263;
        final var cells = VillagerQuarryLayout.cells(755, 498, 77, 3, 16);
        final var mouth = VillagerQuarryLayout.mouth(755, 498, 77, 3).getFirst();
        this.open(cells.subList(0, cursor));
        for (final var floor : VillagerQuarryLayout.floors(cells)) {
            this.blocks.put(floor.x() + "," + floor.y() + "," + floor.z(), "minecraft:stone");
        }
        this.miner.position().setX(779.5);
        this.miner.position().setY(68.0);
        this.miner.position().setZ(602.5);
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(755, 498, 77, 3, 16, cursor, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.step(quarry);
        final var walk = this.core.navigation.requestsFor(this.miner.actorId()).getFirst();

        // The walk arrives, but the capture still holds the position read while the miner was on its way.
        this.core.navigation.arrive(walk);
        quarry.settleApproaches(this.tick);
        quarry.tick(this.tick, VillagerResidentViews.capture(this.tick, this.miner), Set.of(), quarry.activeActorIds());

        assertTrue(this.core.worldActions.submissions.isEmpty(), "the cut forty below is not asked from the mouth");
        final var leg = this.core.navigation.requests.get(this.core.navigation.requestsFor(this.miner.actorId()).getLast()).target();
        assertEquals(List.of(mouth.x() + 0.5D, mouth.y() - 12.0D, mouth.z() - 12 + 0.5D), List.of(leg.x(), leg.y(), leg.z()),
            "the first leg down the stair, twelve steps below the mouth");
    }

    @Test
    void approachesUnloadedCutThenUsesItsLiveBlock() throws IOException {
        final var cell = VillagerQuarryLayout.cells(40, 0, 64, 0, 16).getFirst();
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20,
            Map.of("village-a", new VillagerQuarryStore.Quarry(40, 0, 64, 0, 16, 0, false)));
        this.core.inventory.carry(this.miner.actorId(), "minecraft:stone_pickaxe", 1);
        this.world.unloadedChunks.add((cell.x() >> 4) + "," + (cell.z() >> 4));

        this.step(quarry);
        final var walk = this.core.navigation.requestsFor(this.miner.actorId()).getFirst();
        assertEquals(cell.x() + 0.5D, this.core.navigation.requests.get(walk).target().x());
        assertEquals(0, quarry.quarries().get("village-a").next());
        assertTrue(this.core.worldActions.submissions.isEmpty());

        this.world.unloadedChunks.clear();
        this.blocks.put(cell.x() + "," + cell.y() + "," + cell.z(), "minecraft:dirt");
        this.core.navigation.arrive(walk);
        this.step(quarry);
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:dirt", this.core.worldActions.last().expectedBlockKey());
        assertEquals(0, quarry.quarries().get("village-a").next());
    }

    @Test
    void aMinerBetweenStepsStaysAtItsQuarryWorkForAShortWhile() throws IOException {
        // Live 2026-11-29 on the test server: between digs Stonefield's miner Dean was sent to its growing field.
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        assertTrue(quarry.sessionActorIds().isEmpty());
        this.step(quarry);
        assertEquals(Set.of(this.miner.actorId()), quarry.activeActorIds(), "a dig runs");
        this.step(quarry);
        assertEquals(Set.of(this.miner.actorId()), quarry.sessionActorIds());

        quarry.preempt(this.miner.actorId(), this.tick);
        quarry.tick(this.tick, VillagerResidentViews.capture(this.tick, this.miner), Set.of(), Set.of(this.miner.actorId()));
        assertEquals(Set.of(this.miner.actorId()), quarry.sessionActorIds(), "still its work just after its step ended");
        quarry.tick(this.tick + 3L * VillagerQuarry.SESSION_TICKS, VillagerResidentViews.capture(this.tick, this.miner), Set.of(), Set.of(this.miner.actorId()));
        assertTrue(quarry.sessionActorIds().isEmpty(), "a miner taken elsewhere is let go");
    }

    @Test
    void restartHoldsUnknownBreakAndReleasesMatchingPreMutationFailure() throws IOException {
        final String village = "village-a";
        final var quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.step(quarry);
        final var dig = this.core.worldActions.last();
        final var store = new VillagerQuarryStore(this.database);
        final var original = store.loadBreaks().get(village);
        assertEquals(dig.requestId(), original.request());

        this.core.worldActions.statuses.remove(dig.requestId());
        final var restored = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        assertTrue(restored.recoverBreak(village, this.tick));
        assertEquals(original, store.loadBreaks().get(village));
        assertEquals(original.nextCell(), restored.quarries().get(village).next());

        this.core.worldActions.statuses.put(dig.requestId(), new WorldActionStatus(
            dig.requestId(), dig.actorId(), WorldActionState.FAILED, 0, "break_stopped_before_mutation", Instant.EPOCH));
        assertFalse(restored.recoverBreak(village, this.tick));
        assertFalse(store.loadBreaks().containsKey(village));
        assertEquals(original.nextCell(), restored.quarries().get(village).next());
        assertTrue(store.loadPickups(village).isEmpty());
        assertEquals(1, this.core.worldActions.submissions.size());
    }

    @Test
    void aPreemptCancelsTheDigAndLeavesItsCellNext() throws IOException {
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:dirt"));
        this.step(quarry);
        final WorldActionRequest dig = this.core.worldActions.last();

        this.core.worldActions.cancelDecision = request -> {
            var cancelled = new ai.epic.core.api.world.WorldActionStatus(request, dig.actorId(),
                ai.epic.core.api.world.WorldActionState.FAILED, 0, "cancelled", Instant.EPOCH);
            this.core.worldActions.statuses.put(request, cancelled);
            return ApiResult.success(cancelled);
        };
        assertTrue(quarry.preempt(this.miner.actorId(), this.tick));
        assertEquals(List.of(dig.requestId()), this.core.worldActions.cancelled);
        assertTrue(quarry.activeActorIds().isEmpty(), "the dig ends at once");
        assertFalse(quarry.preempt(this.miner.actorId(), this.tick), "a second preempt finds nothing");
        this.held(quarry);
        assertEquals(1, this.core.worldActions.submissions.size());
        assertTrue(this.core.inventory.pickups.isEmpty());

        this.step(quarry);
        assertEquals(2, this.core.worldActions.submissions.size(), "no rest once the miner is free again");
        assertEquals(dig.target(), this.core.worldActions.last().target(), "the same cell");
        assertEquals(0, quarry.quarries().get("village-a").next());
    }

    @Test
    void aPreemptedPickupIsCancelledInCoreAndFreesTheMinerAtOnce() throws IOException {
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:dirt"));
        this.step(quarry);
        this.core.worldActions.completeBreak(List.of(this.drop("minecraft:dirt", 1)));
        this.step(quarry);
        assertEquals(1, this.core.inventory.pickups.size());

        assertTrue(quarry.preempt(this.miner.actorId(), this.tick));
        assertEquals(List.of(this.core.inventory.lastPickupId()), this.core.inventory.cancelled);
        assertTrue(quarry.activeActorIds().isEmpty());
        this.step(quarry);
        assertEquals(2, this.core.worldActions.submissions.size(), "a cancelled pickup costs no rest");
    }

    @Test
    void aPreemptedPickupCoreIsCommittingFinishesWithNothingAfterIt() throws IOException {
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:dirt"));
        this.step(quarry);
        this.core.worldActions.completeBreak(List.of(this.drop("minecraft:dirt", 1)));
        this.step(quarry);
        assertEquals(1, this.core.inventory.pickups.size());

        this.core.inventory.committing = true;
        assertTrue(quarry.preempt(this.miner.actorId(), this.tick));
        this.held(quarry);
        assertEquals(Set.of(this.miner.actorId()), quarry.activeActorIds(), "still driven until the pickup ends");

        this.core.inventory.failPickup("no_item");
        this.held(quarry);
        assertTrue(quarry.activeActorIds().isEmpty());
        assertEquals(1, this.core.worldActions.submissions.size(), "nothing more is submitted");

        this.step(quarry);
        assertEquals(2, this.core.worldActions.submissions.size(), "a failed preempted pickup costs no rest");
    }

    @Test
    void aDigCoreAlreadyCommitsCountsWithoutItsPickup() throws IOException {
        final VillagerQuarry quarry = this.quarry(this.committing(), VillagerStorageCaps.DEFAULTS, 20, Map.of());
        this.core.inventory.carry(this.miner.actorId(), "minecraft:wooden_pickaxe", 1);
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:dirt"));
        this.step(quarry);

        assertTrue(quarry.preempt(this.miner.actorId(), this.tick));
        this.held(quarry);
        assertEquals(Set.of(this.miner.actorId()), quarry.activeActorIds(), "still driven until Core reports the end");
        this.core.worldActions.complete();
        this.held(quarry);
        assertTrue(quarry.activeActorIds().isEmpty());
        assertTrue(this.core.inventory.pickups.isEmpty(), "no pickup follows a preempted dig");
        assertEquals(1, quarry.quarries().get("village-a").next(), "the dug cell is passed");
    }

    @Test
    void aPreemptWithoutAStepChangesNothing() throws IOException {
        final VillagerQuarry quarry = this.quarry(VillagerStorageCaps.DEFAULTS, 20, Map.of());
        assertFalse(quarry.preempt(this.miner.actorId(), this.tick));
        assertTrue(this.core.worldActions.cancelled.isEmpty());
        assertTrue(quarry.activeActorIds().isEmpty());
    }

    /** The fixture's world actions, except that a cancel finds the action already committing. */
    private WorldActionService committing() {
        final var actions = this.core.worldActions;
        return new WorldActionService() {
            @Override public ai.epic.core.api.world.TreeService trees(){return actions.trees();}
            @Override
            public ApiResult<WorldActionRequestId> submit(final WorldActionRequest request) {
                return actions.submit(request);
            }

            @Override
            public ApiResult<WorldActionStatus> status(final WorldActionRequestId requestId) {
                return actions.status(requestId);
            }

            @Override
            public ApiResult<WorldActionReceipt> receipt(final WorldActionRequestId requestId) {
                return actions.receipt(requestId);
            }

            @Override
            public ApiResult<WorldActionStatus> cancel(final PluginKey submitter, final WorldActionRequestId requestId) {
                actions.cancelled.add(requestId);
                return ApiResult.success(new WorldActionStatus(
                    requestId, actions.last().actorId(), WorldActionState.COMMITTING, 1.0D, "committing", Instant.now()));
            }
        };
    }

    /** Opens the pit cells each stair's first step is entered from, as a pit dug out leaves them. */
    private void openMouths(final int... directions) {
        for (int direction : directions) {
            for (VillagerQuarryLayout.Cell mouth : VillagerQuarryLayout.mouth(40, 0, 64, direction)) {
                this.blocks.put(mouth.x() + "," + mouth.y() + "," + mouth.z(), "minecraft:air");
            }
        }
    }

    private VillagerQuarry quarry(
        final VillagerStorageCaps caps,
        final int blocksPerDay,
        final Map<String, VillagerQuarryStore.Quarry> stored
    ) throws IOException {
        return this.quarry(this.core.worldActions, caps, blocksPerDay, stored);
    }

    private VillagerQuarry quarry(
        final WorldActionService worldActions,
        final VillagerStorageCaps caps,
        final int blocksPerDay,
        final Map<String, VillagerQuarryStore.Quarry> stored
    ) throws IOException {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        this.core.capabilities.enable(ActorCapability.ITEM_PICKUP);
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)
        ), 0L);
        final VillagerQuarryStore store = new VillagerQuarryStore(this.database);
        for (Map.Entry<String, VillagerQuarryStore.Quarry> entry : stored.entrySet()) {
            store.save(entry.getKey(), entry.getValue());
        }
        final VillagerStorehouse.ContentsReader contents = (chestWorld, x, y, z) -> Map.copyOf(this.chest);
        return new VillagerQuarry(
            this.core.navigation, this.core.outcomes(), worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(), this.catalog,
            new VillagerStorehouseStock(this.catalog, contents, caps, Logger.getLogger("test")),
            this.sites(),
            store, village -> Optional.empty(), actorId -> { }, blocksPerDay, Instant::now, this.quarryLog
        );
    }

    /** The quarry sites over this test's ground: level at 64, its blocks as set. */
    private VillagerQuarrySites sites() {
        return new VillagerQuarrySites(new VillagerQuarrySites.Ground() {
                @Override
                public Optional<Integer> surface(final World groundWorld, final int x, final int z) {
                    return Optional.of(64);
                }

                @Override
                public Optional<String> key(final World groundWorld, final int x, final int y, final int z) {
                    final String set = VillagerQuarryTest.this.blocks.get(x + "," + y + "," + z);
                    if (set == null && y <= 64 && VillagerQuarryTest.this.unread) {
                        return Optional.of(VillagerSavedGround.UNSAVED);
                    }
                    return Optional.of(set != null ? set : y > 64 ? "minecraft:air" : y == 64 ? VillagerQuarryTest.this.ground : "minecraft:stone");
                }
            });
    }

    /** Marks the cells as dug. */
    private void open(final List<VillagerQuarryLayout.Cell> cells) {
        cells.forEach(cell -> this.blocks.put(cell.x() + "," + cell.y() + "," + cell.z(), "minecraft:air"));
    }

    /** Completes the fake walk at the same mouth position requested by the quarry. */
    private void arriveAtQuarryMouth(final VillagerQuarry quarry) {
        final var walk = this.core.navigation.requestsFor(this.miner.actorId()).getFirst();
        final var mouth = this.core.navigation.requests.get(walk).target();
        this.miner.position().setX(mouth.x());
        this.miner.position().setY(mouth.y());
        this.miner.position().setZ(mouth.z());
        this.core.navigation.arrive(walk);
        quarry.settleApproaches(this.tick);
    }

    private void step(final VillagerQuarry quarry) {
        quarry.tick(this.tick, VillagerResidentViews.capture(this.tick, this.miner), Set.of(), Set.of());
        this.tick += VillagerQuarry.CHECK_PERIOD_TICKS;
    }

    /** One check while another owner, such as a conversation hold, has the miner. */
    private void held(final VillagerQuarry quarry) {
        final Set<ActorId> busy = Set.of(this.miner.actorId());
        quarry.tick(this.tick, VillagerResidentViews.capture(this.tick, this.miner), Set.of(), busy);
        this.tick += VillagerQuarry.CHECK_PERIOD_TICKS;
    }
}
