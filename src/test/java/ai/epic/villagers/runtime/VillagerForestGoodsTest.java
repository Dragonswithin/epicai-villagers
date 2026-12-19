package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.inventory.*;
import ai.epic.core.api.world.*;
import ai.epic.villagers.storage.*;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

/** Ground-drop identity and actual inventory transitions, including the spaced retries after a definite standing-place
 * refusal and a job that waits for its forester and goes on inside the drop window. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerForestGoodsTest {
    final VillagerTreeFellingTest fixture = new VillagerTreeFellingTest();
    final UUID entity = UUID.randomUUID();
    final ItemKey log = new ItemKey("minecraft:oak_log");
    PickupRequest captured;
    PickupRequestId pickup;
    PickupState state = PickupState.APPROACHING;
    boolean lost, noReceipt, cancelRefused;
    int calls, cancels, stanceRefusals;
    final List<ContainerTransferRequest> deposits = new ArrayList<>();
    ContainerTransferRequestId transferId;
    ContainerTransferState transferState = ContainerTransferState.APPROACHING;
    VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog((k,w,x,y,z) -> new org.bukkit.Location(w,x+.5,y,z+.5));

    InventoryService inventory() {
        return (InventoryService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{InventoryService.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "submitPickup" -> {
                        captured = (PickupRequest) args[0];
                        calls++;
                        if (stanceRefusals > 0) {
                            stanceRefusals--;
                            return ApiResult.failure(ApiOutcome.CONFLICT, "item_not_at_a_standing_place", "fixture");
                        }
                        pickup = new PickupRequestId(UUID.randomUUID());
                        if (lost) { throw new IllegalStateException("reply lost after native admission"); }
                        return ApiResult.accepted(pickup);
                    }
                    case "cancelPickup" -> {
                        cancels++;
                        if (cancelRefused) { return ApiResult.failure(ApiOutcome.CONFLICT, "pickup_committing", "fixture"); }
                        state = PickupState.CANCELLED;
                        return status();
                    }
                    case "pickupStatus" -> { return status(); }
                    case "pickupReceipt" -> {
                        if (noReceipt) { return ApiResult.failure(ApiOutcome.UNAVAILABLE, "receipt_pending", "fixture"); }
                        return ApiResult.success(new PickupReceipt(UUID.randomUUID(), pickup, fixture.view.actorId(),
                            entity, stack(3), 7, Instant.EPOCH));
                    }
                    case "submitContainerTransfer" -> {
                        deposits.add((ContainerTransferRequest) args[0]);
                        transferId = new ContainerTransferRequestId(UUID.randomUUID());
                        transferState = ContainerTransferState.APPROACHING;
                        return ApiResult.accepted(transferId);
                    }
                    case "containerTransferStatus" -> {
                        return ApiResult.success(new ContainerTransferStatus(transferId, fixture.view.actorId(), transferState,
                            "minecraft:overworld@12,64,0", deposits.getLast().amount(), "fixture", Instant.EPOCH));
                    }
                    case "containerTransferReceipt" -> {
                        var request = deposits.getLast();
                        var moved = new ItemStackSnapshot(request.item(), Math.min(64, request.amount()), 64,
                            OptionalInt.empty(), OptionalInt.empty(), false, Map.of(), true, Optional.empty(), Optional.empty(), Map.of());
                        return ApiResult.success(new ContainerTransferReceipt(UUID.randomUUID(), transferId, fixture.view.actorId(),
                            "minecraft:overworld@12,64,0", ContainerTransferDirection.DEPOSIT, moved, 8, Instant.EPOCH));
                    }
                    default -> { return method.invoke(fixture.core.inventory, args); }
                }
            });
    }

    ApiResult<PickupStatus> status() {
        return ApiResult.success(new PickupStatus(pickup, fixture.view.actorId(), state,
            Optional.of(entity), 3, "fixture", Instant.EPOCH));
    }

    ItemStackSnapshot stack(int count) {
        return new ItemStackSnapshot(log, count, 64, OptionalInt.empty(), OptionalInt.empty(),
            false, Map.of(), true, Optional.empty(), Optional.empty(), Map.of());
    }

    TreeFellingReceipt partial() {
        var original = fixture.receipt(TreeFellingState.FAILED,
            ai.epic.core.api.actor.ActorProviderKey.paperMannequin(fixture.intent.body()), true);
        var tool = original.cells().getFirst().outcome().orElseThrow().toolBefore();
        var drops = List.of(new TreeFellingCellReceipt.Drop(entity, TreeFellingCellReceipt.Added.ADDED, Optional.of(stack(3))),
            new TreeFellingCellReceipt.Drop(UUID.randomUUID(), TreeFellingCellReceipt.Added.REFUSED, Optional.of(stack(3))),
            new TreeFellingCellReceipt.Drop(UUID.randomUUID(), TreeFellingCellReceipt.Added.UNKNOWN, Optional.of(stack(3))));
        var nativeBreak = new TreeFellingCellReceipt.NativeBreak(true, Optional.of(true), drops, false, "partial");
        var outcome = new TreeFellingCellReceipt.Outcome(TreeFellingCellReceipt.State.REVIEW_REQUIRED, Optional.of("minecraft:air"),
            tool, Optional.of(tool), Optional.of(nativeBreak), true, true, "committed");
        return new TreeFellingReceipt(original.request(), original.requestId(), original.originalBody(),
            original.intentFingerprint(), original.planFingerprint(), original.state(), OptionalInt.of(2),
            List.of(new TreeFellingCellReceipt(0, fixture.intent.base(), "minecraft:oak_log[axis=y]", Optional.of(outcome))), false, Instant.EPOCH);
    }

    VillagerForestGoods goods() {
        return new VillagerForestGoods(inventory(), catalog, Logger.getLogger("goods-test"));
    }

    /** Collects what the goods owner logs from here on; the handler is removed by the test that asked for it. */
    private java.util.logging.Handler said(List<String> lines) {
        var handler = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord record) { lines.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        Logger.getLogger("goods-test").addHandler(handler);
        return handler;
    }

    @Test void collectsOnlyExactAddedGroundEntityEvenWhenFellingWasPartial(VillagerDatabase db) {
        fixture.setup(db);
        var goods = goods();
        assertTrue(goods.tick(fixture.intent, partial(), fixture.view, true, 1));
        assertEquals(Optional.of(entity), captured.exactItemEntity());
        assertEquals(Optional.of(log), captured.preferredItem());
        assertEquals(3, captured.maximumAmount());
        assertEquals(0, fixture.core.inventory.count(fixture.view.actorId(), log.value()));
        state = PickupState.COMPLETED;
        assertFalse(goods.tick(fixture.intent, partial(), fixture.view, true, 2));
        assertEquals(1, calls, "refused and UNKNOWN drops never become pickup requests");
        assertEquals(0, fixture.core.inventory.count(fixture.view.actorId(), log.value()), "receipt does not credit stock");
    }

    @Test void standingPlaceRefusalIsAskedAgainSpacedOutWhileTheDropWindowLasts(VillagerDatabase db) {
        fixture.setup(db);
        stanceRefusals = 3;
        var goods = goods();
        var receipt = partial();
        var lines = new ArrayList<String>();
        var handler = said(lines);
        try {
            assertTrue(goods.tick(fixture.intent, receipt, fixture.view, true, 1));
            assertEquals(1, calls);
            assertTrue(goods.tick(fixture.intent, receipt, fixture.view, true, VillagerForestGoods.DROP_SETTLE_TICKS));
            assertEquals(1, calls);

            long second = VillagerForestGoods.DROP_SETTLE_TICKS + 1;
            assertTrue(goods.tick(fixture.intent, receipt, fixture.view, true, second), "refused twice, the drop is still kept");
            assertEquals(Optional.of(entity), captured.exactItemEntity());
            assertEquals(2, calls);
            assertTrue(goods.tick(fixture.intent, receipt, fixture.view, true, second + VillagerForestGoods.DROP_RETRY_TICKS - 1));
            assertEquals(2, calls, "later attempts are spaced out");
            assertTrue(goods.tick(fixture.intent, receipt, fixture.view, true, second + VillagerForestGoods.DROP_RETRY_TICKS));
            assertEquals(3, calls);
            assertNull(pickup);

            assertTrue(goods.tick(fixture.intent, receipt, fixture.view, true, second + 2 * VillagerForestGoods.DROP_RETRY_TICKS));
            assertEquals(4, calls);
            assertEquals(Optional.of(entity), captured.exactItemEntity());
            assertNotNull(pickup, "the fourth request for the exact drop is admitted");
            assertEquals(1, lines.stream().filter(line -> line.contains("outcome=REFUSED code=item_not_at_a_standing_place")).count(),
                "the same refusal of the same drop is said once");
        } finally {
            Logger.getLogger("goods-test").removeHandler(handler);
        }
    }

    @Test void standingPlaceRetriesEndWithTheDropWindow(VillagerDatabase db) {
        fixture.setup(db);
        stanceRefusals = Integer.MAX_VALUE;
        var goods = goods();
        var receipt = partial();
        var lines = new ArrayList<String>();
        var handler = said(lines);
        try {
            long tick = 1;
            for (; tick < 1 + VillagerForestGoods.DROP_WINDOW_TICKS; tick += 10) {
                assertTrue(goods.tick(fixture.intent, receipt, fixture.view, true, tick), "the forester stays by the drop");
            }
            int asked = calls;
            assertTrue(asked > 2 && asked <= 2 + VillagerForestGoods.DROP_WINDOW_TICKS / VillagerForestGoods.DROP_RETRY_TICKS, "asked " + asked);
            assertFalse(goods.tick(fixture.intent, receipt, fixture.view, true, tick));
            assertTrue(goods.finished(fixture.intent.task()));
            assertFalse(goods.tick(fixture.intent, receipt, fixture.view, true, tick + 1_000));
            assertEquals(asked, calls, "nothing is asked once the window has passed");
            assertEquals(1, lines.stream().filter(line -> line.contains("left 1 drop(s)")).count());
        } finally {
            Logger.getLogger("goods-test").removeHandler(handler);
        }
    }

    @Test void aForesterTakenMidCollectionGoesOnWithItsExactDropInsideTheWindow(VillagerDatabase db) {
        fixture.setup(db);
        var goods = goods();
        assertTrue(goods.tick(fixture.intent, partial(), fixture.view, true, 1));
        assertEquals(1, calls);
        var first = pickup;

        assertFalse(goods.tick(fixture.intent, partial(), fixture.view, false, 2), "another owner has the forester");
        assertEquals(1, cancels);
        assertFalse(goods.finished(fixture.intent.task()), "the job waits; live 2026-11-29 it ended here and the logs were left");
        assertFalse(goods.tick(fixture.intent, partial(), fixture.view, false, 100));
        assertEquals(1, calls);

        state = PickupState.APPROACHING;
        assertTrue(goods.tick(fixture.intent, partial(), fixture.view, true, 200));
        assertEquals(2, calls, "the cancelled drop is asked for again");
        assertEquals(Optional.of(entity), captured.exactItemEntity());
        assertNotEquals(first, pickup);
        state = PickupState.COMPLETED;
        assertFalse(goods.tick(fixture.intent, partial(), fixture.view, true, 201));
        assertTrue(goods.finished(fixture.intent.task()));
        assertEquals(2, calls);
    }

    @Test void aJobStillWaitingForItsForesterWhenTheDropWindowPassesEnds(VillagerDatabase db) {
        fixture.setup(db);
        var goods = goods();
        assertFalse(goods.tick(fixture.intent, partial(), fixture.view, false, 1), "its forester is busy when the felling ends");
        assertFalse(goods.finished(fixture.intent.task()));
        assertFalse(goods.tick(fixture.intent, partial(), fixture.view, false, VillagerForestGoods.DROP_WINDOW_TICKS));
        assertFalse(goods.finished(fixture.intent.task()));

        assertFalse(goods.tick(fixture.intent, partial(), fixture.view, true, 1 + VillagerForestGoods.DROP_WINDOW_TICKS));
        assertTrue(goods.finished(fixture.intent.task()), "free again only after the window: nothing is asked");
        assertEquals(0, calls);
    }

    @Test void unknownReplyOrMissingReceiptNeverReissuesOrRefunds(VillagerDatabase db) {
        fixture.setup(db);
        lost = true;
        var goods = goods();
        assertFalse(goods.tick(fixture.intent, partial(), fixture.view, true, 1));
        assertFalse(goods.tick(fixture.intent, partial(), fixture.view, true, 2));
        assertEquals(1, calls);
        assertEquals(0, fixture.core.inventory.count(fixture.view.actorId(), log.value()));
    }

    @Test void deniedPolicyCancelsExactPickupAndCommitRefusalStaysBusy(VillagerDatabase db) {
        fixture.setup(db);
        var goods = goods();
        assertTrue(goods.tick(fixture.intent, partial(), fixture.view, true, 1));
        state = PickupState.COMMITTING;
        cancelRefused = true;
        assertTrue(goods.tick(fixture.intent, partial(), fixture.view, false, 2));
        assertEquals(1, cancels);
        cancelRefused = false;
        assertFalse(goods.stop(fixture.intent.task(), 3));
        assertEquals(1, calls);
        assertFalse(goods.finished(fixture.intent.task()), "a stopped job waits for its forester inside the drop window");
        state = PickupState.APPROACHING;
        assertTrue(goods.tick(fixture.intent, partial(), fixture.view, true, 4));
        assertEquals(2, calls);
        assertEquals(Optional.of(entity), captured.exactItemEntity());
    }

    @Test void missingPickupReceiptStopsWithoutInventedGoodsOrAnotherPickup(VillagerDatabase db) {
        fixture.setup(db);
        var goods = goods();
        assertTrue(goods.tick(fixture.intent, partial(), fixture.view, true, 1));
        noReceipt = true;
        state = PickupState.COMPLETED;
        assertFalse(goods.tick(fixture.intent, partial(), fixture.view, true, 2));
        assertFalse(goods.tick(fixture.intent, partial(), fixture.view, true, 3));
        assertEquals(1, calls);
        assertTrue(fixture.core.inventory.transfers.isEmpty());
    }

    @Test void realDepositsUseCurrentInventoryAndRetainEstablishedLogAndSeedReserves(VillagerDatabase db) {
        fixture.setup(db);
        fixture.core.inventory.carry(fixture.view.actorId(), "minecraft:oak_log", 20);
        fixture.core.inventory.carry(fixture.view.actorId(), "minecraft:oak_sapling", 18);
        catalog.observe("village-a", fixture.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, fixture.world.worldId(), 12,64,0)), 0);
        var goods = goods();
        assertTrue(goods.tick(fixture.intent, partial(), fixture.view, true, 1));
        state = PickupState.COMPLETED;
        assertTrue(goods.tick(fixture.intent, partial(), fixture.view, true, 2));
        for (int tick = 3; tick <= 4; tick++) {
            var request = deposits.getLast();
            assertEquals(ContainerTransferDirection.DEPOSIT, request.direction());
            int expected = request.item().equals(log) ? 16 : 2;
            assertEquals(expected, request.amount());
            int before = fixture.core.inventory.count(fixture.view.actorId(), request.item().value());
            fixture.core.inventory.carry(fixture.view.actorId(), request.item().value(), before-request.amount());
            transferState = ContainerTransferState.COMPLETED;
            assertEquals(tick == 3, goods.tick(fixture.intent, partial(), fixture.view, true, tick));
        }
        assertEquals(2, deposits.size());
        assertEquals(4, fixture.core.inventory.count(fixture.view.actorId(), "minecraft:oak_log"));
        assertEquals(16, fixture.core.inventory.count(fixture.view.actorId(), "minecraft:oak_sapling"));
    }

    @Test void ordinaryReserveKeepsFourLogsOfLargestFamilyAndSixteenRealSeeds() {
        var kept = VillagerForestGoods.surplus(Map.of(new ItemKey("minecraft:spruce_log"), 20,
            log, 2, new ItemKey("minecraft:spruce_sapling"), 18));
        assertEquals(16, kept.get(new ItemKey("minecraft:spruce_log")));
        assertEquals(2, kept.get(log));
        assertEquals(2, kept.get(new ItemKey("minecraft:spruce_sapling")));
    }
}
