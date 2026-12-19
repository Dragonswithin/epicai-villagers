package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.*;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.storage.VillagerDatabase;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Domain recovery/isolation controls. Core owns native item custody and replacement checks. */
final class VillagerPersonalStorageTest {
    @TempDir Path folder;
    private static final Logger LOG = Logger.getLogger("personal-storage-test");
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private VillagerResidentView host = VillagerResidentViews.view(world, 1, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final Map<ItemKey, Integer> chest = new HashMap<>();
    private final Map<SubmissionKey, ExactContainerTransfer.Receipt> originals = new HashMap<>();
    private final List<ExactContainerTransfer.Request> submitted = new ArrayList<>();
    private final Map<ActorId, List<VillagerWish>> wishes = new HashMap<>();
    private boolean intact = true;
    private boolean unknown;
    private boolean pending;
    private boolean cold;
    private boolean loseReply;
    private boolean refuseHeld;
    private VillagerPersonalStorageSites.Cell onlySite;
    private final InventoryService inventory = (InventoryService) Proxy.newProxyInstance(InventoryService.class.getClassLoader(),
        new Class<?>[] {InventoryService.class}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "selectHeldItem": return refuseHeld ? ApiResult.failure(ApiOutcome.CONFLICT, "item_busy", "fixture") : method.invoke(core.inventory, args);
                case "placedStorage": return unknown ? ApiResult.failure(ApiOutcome.UNAVAILABLE, "unloaded", "fixture") : ApiResult.success(intact);
                case "container": {
                    var slots = new ArrayList<ai.epic.core.api.inventory.InventorySlotSnapshot>();
                    int index = 0;
                    for (var entry : chest.entrySet()) if (entry.getValue() > 0) {
                        slots.add(new ai.epic.core.api.inventory.InventorySlotSnapshot(index++, Optional.of(new ai.epic.core.api.inventory.ItemStackSnapshot(
                            entry.getKey(), entry.getValue(), 64, OptionalInt.empty(), OptionalInt.empty(), false, Map.of(), true,
                            Optional.empty(), Optional.empty(), Map.of()))));
                    }
                    while (index < 27) slots.add(new ai.epic.core.api.inventory.InventorySlotSnapshot(index++, Optional.empty()));
                    var request = core.worldActions.last();
                    return ApiResult.success(new ai.epic.core.api.inventory.ContainerSnapshot((String)args[2], request.target(), slots, 1, Instant.EPOCH));
                }
                case "exactContainerTransfer": {
                    var receipt = originals.get((SubmissionKey) args[1]);
                    if (receipt != null && cold && receipt.state() == ExactContainerTransfer.State.PENDING) {
                        receipt = new ExactContainerTransfer.Receipt(receipt.original(), receipt.operation(), receipt.body(),
                            ExactContainerTransfer.State.REVIEW, List.of(), OptionalLong.empty(), Optional.empty(), "cold_unknown");
                    }
                    return CompletableFuture.completedFuture(receipt == null
                        ? ApiResult.failure(ApiOutcome.NOT_FOUND, "exact_container_not_found", "fixture") : ApiResult.success(receipt));
                }
                case "submitExactContainerTransfer": {
                    var request = (ExactContainerTransfer.Request) args[0];
                    assertTrue(request.placedStorage().isPresent(), "every private transfer must bind its original chest");
                    submitted.add(request);
                    var original = originals.computeIfAbsent(request.key(), ignored -> move(request));
                    if (loseReply) return CompletableFuture.completedFuture(ApiResult.failure(ApiOutcome.UNAVAILABLE, "reply_lost", "fixture"));
                    return CompletableFuture.completedFuture(ApiResult.success(original));
                }
                default: return method.invoke(core.inventory, args);
            }
        });

    private ExactContainerTransfer.Receipt move(ExactContainerTransfer.Request request) {
        var operation = new ContainerTransferRequestId(UUID.randomUUID());
        var body = UUID.fromString(host.snapshot().providerKey().value());
        if (!intact || pending) return new ExactContainerTransfer.Receipt(request, operation, body,
            pending ? ExactContainerTransfer.State.PENDING : ExactContainerTransfer.State.REFUSED,
            List.of(), OptionalLong.empty(), Optional.empty(), pending ? "approaching" : "container_replaced");
        boolean withdraw = request.direction() == ContainerTransferDirection.WITHDRAW;
        int held = withdraw ? chest.getOrDefault(request.item(), 0) : core.inventory.count(request.actor(), request.item().value());
        int amount = Math.min(held, request.amount());
        if (amount == 0) return new ExactContainerTransfer.Receipt(request, operation, body, ExactContainerTransfer.State.REFUSED,
            List.of(), OptionalLong.empty(), Optional.empty(), "empty");
        chest.merge(request.item(), withdraw ? -amount : amount, Integer::sum);
        core.inventory.carry(request.actor(), request.item().value(), core.inventory.count(request.actor(), request.item().value()) + (withdraw ? amount : -amount));
        return new ExactContainerTransfer.Receipt(request, operation, body, ExactContainerTransfer.State.COMPLETED,
            List.of(new ExactContainerTransfer.Source(withdraw ? ExactContainerTransfer.Area.CONTAINER : ExactContainerTransfer.Area.ACTOR_STORAGE,
                0, "a".repeat(64), amount)), OptionalLong.of(2), Optional.of(Instant.EPOCH), "completed");
    }

    private VillagerPersonalStorageSites sites() {
        return new VillagerPersonalStorageSites(new VillagerPersonalStorageSites.Cells() {
            public Optional<String> key(World ignored, VillagerPersonalStorageSites.Cell cell) {
                if (cell.y() == 64 && cell.z() == 0 && (cell.x() == 1 || cell.x() == 2)) return Optional.of("minecraft:red_bed");
                return Optional.of("minecraft:air");
            }
            public boolean support(World ignored, VillagerPersonalStorageSites.Cell cell) { return cell.y() == 63; }
            public boolean roof(World ignored, VillagerPersonalStorageSites.Cell cell) { return onlySite == null || onlySite.equals(cell); }
        });
    }

    private VillagerGatherBuildings buildings() {
        var result = new VillagerGatherBuildings(core.survey, LOG);
        result.tick(1, capture(1));
        core.survey.complete(core.survey.last(), List.of(VillagerGatherBuildingsTest.building(0, 1, 20, 2, true, true)), 0);
        result.tick(2, capture(2));
        return result;
    }

    private VillagerResidentCapture capture(long tick) { return VillagerResidentViews.capture(tick, host); }

    private VillagerPersonalStorage storage(VillagerDatabase database, VillagerPersonalStorageClaims claims) {
        return new VillagerPersonalStorage(claims, database, inventory, core.worldActions, buildings(), sites(),
            actor -> Set.of(), actor -> ApiResult.success(wishes.getOrDefault(actor, List.of())), actor -> {}, Instant::now, LOG);
    }

    private void tick(VillagerPersonalStorage storage, long tick) { storage.tick(tick, capture(tick), Set.of(), Set.of()); }

    private VillagerPersonalStorageClaims.Claim placed(VillagerDatabase database) {
        var claims = new VillagerPersonalStorageClaims(database, LOG);
        core.inventory.carry(host.actorId(), "minecraft:chest", 1);
        try (var storage = storage(database, claims)) {
            tick(storage, 10);
            var request = core.worldActions.last();
            assertTrue(request.bindStorage());
            assertFalse(claims.communal(world.worldId(), (int) request.target().x(), (int) request.target().y(), (int) request.target().z()));
            var receipt = new WorldActionReceipt(request.requestId(), host.actorId(), request.kind(), request.target(),
                "minecraft:air", "minecraft:chest", Map.of(VillagerPersonalStorageClaims.CHEST, -1), "fixture", Instant.EPOCH);
            core.worldActions.receipts.put(request.requestId(), receipt);
            core.inventory.carry(host.actorId(), "minecraft:chest", 0);
            tick(storage, 11);
            return claims.forResident(host).orElseThrow();
        }
    }

    @Test void privateDepositAndLaterOwnRetrievalSurviveARealDatabaseReopen() throws Exception {
        var file = folder.resolve("storage.db");
        VillagerPersonalStorageClaims.Claim original;
        try (var database = VillagerDatabase.open(file)) {
            original = placed(database);
            assertEquals(VillagerPersonalStorageClaims.State.OWNED, original.state());
            var claims = new VillagerPersonalStorageClaims(database, LOG);
            core.inventory.carry(host.actorId(), "minecraft:emerald", 9);
            try (var storage = storage(database, claims)) {
                tick(storage, 100); tick(storage, 110); tick(storage, 120);
                assertEquals(0, core.inventory.count(host.actorId(), "minecraft:emerald"));
                assertEquals(9, chest.get(EMERALD));
                tick(storage, 130);
                assertEquals(1, submitted.size(), "a confirmed original is never submitted again");
            }
        }
        try (var database = VillagerDatabase.open(file)) {
            var claims = new VillagerPersonalStorageClaims(database, LOG);
            assertEquals(original, claims.forResident(host).orElseThrow());
            assertFalse(claims.communal(world.worldId(), original.x(), original.y(), original.z()));
            wishes.put(host.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
                List.of(EMERALD), 4, 0, "an existing work supply")));
            try (var storage = storage(database, claims)) {
                tick(storage, 200); tick(storage, 210); tick(storage, 220);
                assertEquals(4, core.inventory.count(host.actorId(), "minecraft:emerald"));
                assertEquals(5, chest.get(EMERALD));
                assertEquals(original.placement(), submitted.getLast().placedStorage().orElseThrow().value());
                assertEquals(2, submitted.size());
            }
            assertTrue(new VillagerPersonalStorageMoves(database).pending().isEmpty());
        }
    }

    @Test void anOperatorsTestWishGivesNothingAndLetsTheOrdinaryPassWithdrawFromTheOwnChestOnce() throws Exception {
        try (var database = VillagerDatabase.open(folder.resolve("lever.db"))) {
            placed(database);
            var claims = new VillagerPersonalStorageClaims(database, LOG);
            core.inventory.carry(host.actorId(), "minecraft:emerald", 9);
            try (var storage = storage(database, claims)) {
                tick(storage, 100); tick(storage, 110); tick(storage, 120);
                assertEquals(9, chest.get(EMERALD));
                assertTrue(storage.testWish(host, Optional.of(EMERALD), 0).getFirst().contains("refused"));
                assertTrue(storage.testWish(host, Optional.of(EMERALD), 3).getFirst().contains("wants to carry 3"));
                assertEquals(0, core.inventory.count(host.actorId(), "minecraft:emerald"), "the lever gives nothing");
                assertEquals(9, chest.get(EMERALD), "and moves nothing itself");
                tick(storage, 2000); tick(storage, 2010); tick(storage, 2020); // past the rest that follows every move
                assertEquals(3, core.inventory.count(host.actorId(), "minecraft:emerald"));
                assertEquals(6, chest.get(EMERALD));
                final int after = submitted.size();
                tick(storage, 5000);
                assertTrue(storage.testWish(host, Optional.empty(), 0).getFirst().contains("No storage test wish"), "met, the wish ended by itself");
                assertTrue(submitted.size() - after <= 1, "no second withdrawal follows");
                assertTrue(chest.get(EMERALD) >= 6);
            }
        }
    }

    @Test void aReplacementCharacterCannotInheritTheSameActorsPersonalChest() throws Exception {
        try (var database = VillagerDatabase.open(folder.resolve("storage.db"))) {
            var original = placed(database);
            chest.put(EMERALD, 6);
            var old = host.resident();
            host = new VillagerResidentView(new VillagerResident(old.owner(), UUID.randomUUID(), "Replacement", old.scheduleKind(), 0),
                host.snapshot(), host.world(), host.position(), host.phase(), host.onDuty(), host.villageKey(), host.villageCenter());
            var claims = new VillagerPersonalStorageClaims(database, LOG);
            assertTrue(claims.forResident(host).isEmpty());
            assertFalse(claims.communal(world.worldId(), original.x(), original.y(), original.z()));
            try (var storage = storage(database, claims)) {
                tick(storage, 100);
                assertEquals(1, storage.wishes(host.actorId()).getFirst().missing());
                assertTrue(submitted.isEmpty()); assertEquals(6, chest.get(EMERALD));
            }
        }
    }

    @Test void ambiguousPlacementOrAChestLookalikeNeverCreatesAnOwnedContainer() throws Exception {
        try (var database = VillagerDatabase.open(folder.resolve("storage.db"))) {
            var claims = new VillagerPersonalStorageClaims(database, LOG);
            var id = UUID.randomUUID();
            assertTrue(claims.reserve(host, 3, 64, 3, id));
            var claim = claims.forResident(host).orElseThrow();
            assertFalse(claims.confirm(claim, new WorldActionReceipt(new WorldActionRequestId(id), host.actorId(),
                ai.epic.core.api.world.WorldActionKind.PLACE_BLOCK, claim.position(), "minecraft:chest", "minecraft:chest",
                Map.of(), "player_lookalike", Instant.EPOCH)));
            var reloaded = new VillagerPersonalStorageClaims(database, LOG);
            try (var storage = storage(database, reloaded)) {
                tick(storage, 10);
                assertTrue(submitted.isEmpty()); assertTrue(core.worldActions.submissions.isEmpty());
                assertFalse(reloaded.communal(world.worldId(), 3, 64, 3));
            }
        }
    }

    @Test void unknownOrReplacedContainerNeverMovesOrCreditsGoods() throws Exception {
        try (var database = VillagerDatabase.open(folder.resolve("storage.db"))) {
            var original = placed(database);
            var claims = new VillagerPersonalStorageClaims(database, LOG);
            core.inventory.carry(host.actorId(), "minecraft:emerald", 7);
            try (var storage = storage(database, claims)) {
                unknown = true; tick(storage, 100);
                unknown = false; intact = false; tick(storage, 200);
                assertTrue(submitted.isEmpty()); assertEquals(7, core.inventory.count(host.actorId(), "minecraft:emerald"));
                assertTrue(chest.isEmpty());
                assertFalse(claims.communal(world.worldId(), original.x(), original.y(), original.z()));
            }
        }
    }

    @Test void aLostSubmissionReplyUsesTheSameOriginalWithoutASecondTransfer() throws Exception {
        try (var database = VillagerDatabase.open(folder.resolve("storage.db"))) {
            placed(database);
            var claims = new VillagerPersonalStorageClaims(database, LOG);
            core.inventory.carry(host.actorId(), "minecraft:emerald", 8);
            try (var storage = storage(database, claims)) {
                loseReply = true;
                tick(storage, 100); tick(storage, 110); tick(storage, 120); tick(storage, 130);
                assertEquals(8, chest.get(EMERALD)); assertEquals(0, core.inventory.count(host.actorId(), "minecraft:emerald"));
                assertEquals(1, submitted.size()); assertTrue(new VillagerPersonalStorageMoves(database).pending().isEmpty());
            }
        }
    }

    @Test void coldPendingTransferStaysForReviewAndCannotBeReissued() throws Exception {
        try (var database = VillagerDatabase.open(folder.resolve("storage.db"))) {
            placed(database);
            core.inventory.carry(host.actorId(), "minecraft:emerald", 10);
            var claims = new VillagerPersonalStorageClaims(database, LOG);
            try (var storage = storage(database, claims)) {
                pending = true; tick(storage, 100); tick(storage, 110);
                assertEquals(1, submitted.size());
            }
            cold = true;
            try (var storage = storage(database, new VillagerPersonalStorageClaims(database, LOG))) {
                tick(storage, 200); tick(storage, 210); tick(storage, 2000);
                assertEquals(1, submitted.size()); assertTrue(chest.isEmpty());
                assertEquals(10, core.inventory.count(host.actorId(), "minecraft:emerald"));
                assertEquals(VillagerPersonalStorageMoves.State.REVIEW, new VillagerPersonalStorageMoves(database).pending().getFirst().state());
            }
        }
    }

    @Test void aFreshUnsubmittedMoveCannotAttachToAReboundBodyAndDoesNotKeepItBusy() throws Exception {
        try (var database = VillagerDatabase.open(folder.resolve("storage.db"))) {
            placed(database);
            core.inventory.carry(host.actorId(), "minecraft:emerald", 6);
            try (var storage = storage(database, new VillagerPersonalStorageClaims(database, LOG))) {
                tick(storage, 100); // Original prepared durably, but no Core operation admitted yet.
                assertTrue(submitted.isEmpty()); assertTrue(storage.activeActorIds().contains(host.actorId()));
                var newBody = VillagerCoreApiFixture.snapshot(host.actorId(), host.resident().owner().ownerKey(),
                    host.snapshot().position().orElseThrow(), true, UUID.randomUUID());
                host = new VillagerResidentView(host.resident(), newBody, host.world(), host.position(), host.phase(), host.onDuty(), host.villageKey(), host.villageCenter());
                tick(storage, 110);
                assertTrue(submitted.isEmpty()); assertTrue(storage.activeActorIds().isEmpty());
                assertTrue(new VillagerPersonalStorageMoves(database).pending().isEmpty());
                tick(storage, 2000); tick(storage, 2010);
                assertEquals(1, submitted.size()); assertEquals(6, chest.get(EMERALD));
            }
        }
    }

    @Test void aProvenPreSubmitFailureReleasesTheOnlyHomeCellAcrossRestart() throws Exception {
        var file = folder.resolve("storage.db");
        onlySite = new VillagerPersonalStorageSites.Cell(3, 64, 3);
        core.inventory.carry(host.actorId(), "minecraft:chest", 1);
        try (var database = VillagerDatabase.open(file)) {
            var claims = new VillagerPersonalStorageClaims(database, LOG);
            try (var storage = storage(database, claims)) {
                refuseHeld = true; tick(storage, 10);
                assertTrue(core.worldActions.submissions.isEmpty()); assertTrue(claims.all().isEmpty());
                assertTrue(claims.communal(world.worldId(), 3, 64, 3));
            }
        }
        try (var database = VillagerDatabase.open(file)) {
            var claims = new VillagerPersonalStorageClaims(database, LOG);
            try (var storage = storage(database, claims)) {
                refuseHeld = false; tick(storage, 100);
                assertEquals(1, core.worldActions.submissions.size());
                assertEquals(3.5, core.worldActions.last().target().x()); assertEquals(3.5, core.worldActions.last().target().z());
                assertFalse(claims.communal(world.worldId(), 3, 64, 3));
            }
        }
    }

    @Test void theCarriedHomeChestIsReservedBeforePlacementWithoutChangingItsPhysicalCount() throws Exception {
        try (var database = VillagerDatabase.open(folder.resolve("storage.db"))) {
            core.inventory.carry(host.actorId(), "minecraft:chest", 1);
            try (var storage = storage(database, new VillagerPersonalStorageClaims(database, LOG))) {
                storage.observe(capture(10));
                assertEquals(Set.of(VillagerPersonalStorageClaims.CHEST), storage.reserved(host.actorId()));
                assertEquals(1, core.inventory.count(host.actorId(), "minecraft:chest"));
                assertTrue(core.worldActions.submissions.isEmpty());
            }
        }
    }
}
