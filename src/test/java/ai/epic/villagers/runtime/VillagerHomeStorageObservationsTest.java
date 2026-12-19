package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.inventory.ContainerSnapshot;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySlotSnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemStackSnapshot;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.storage.VillagerDatabase;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class VillagerHomeStorageObservationsTest {
    @TempDir Path folder;
    private static final Logger LOG = Logger.getLogger("home-observations-test");
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView resident = VillagerResidentViews.view(world, 1, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private boolean intact = true;
    private boolean unavailable;
    private boolean swapDuringRead;
    private int reads;
    private int guards;
    private Instant at = Instant.parse("2026-11-21T23:00:00Z");
    private List<InventorySlotSnapshot> slots = complete(List.of());
    private VillagerPersonalStorageClaims.Claim claim;
    private final InventoryService inventory = (InventoryService) Proxy.newProxyInstance(InventoryService.class.getClassLoader(),
        new Class<?>[] {InventoryService.class}, (proxy, method, args) -> {
            if (method.getName().equals("placedStorage")) { guards++; return ApiResult.success(intact); }
            if (method.getName().equals("container")) {
                reads++;
                if (unavailable) return ApiResult.failure(ApiOutcome.UNAVAILABLE, "unloaded", "fixture");
                if (swapDuringRead) intact = false;
                return ApiResult.success(new ContainerSnapshot((String) args[2], claim.position(), slots, 10, at));
            }
            throw new AssertionError("Observation must not call " + method.getName());
        });

    private VillagerPersonalStorageClaims claims(VillagerDatabase database) {
        var claims = new VillagerPersonalStorageClaims(database, LOG);
        if (claims.forResident(resident).isEmpty()) {
            assertTrue(claims.reserve(resident, 3, 64, 1, UUID.randomUUID()));
            var reserved = claims.forResident(resident).orElseThrow();
            assertTrue(claims.confirm(reserved, new WorldActionReceipt(new WorldActionRequestId(reserved.placement()), resident.actorId(),
                WorldActionKind.PLACE_BLOCK, reserved.position(), "minecraft:air", "minecraft:chest", Map.of(VillagerPersonalStorageClaims.CHEST, -1), "fixture", at)));
        }
        claim = claims.forResident(resident).orElseThrow();
        return claims;
    }

    private static List<InventorySlotSnapshot> complete(List<InventorySlotSnapshot> occupied) {
        var result = new ArrayList<>(occupied);
        for (int i = occupied.size(); i < 27; i++) result.add(new InventorySlotSnapshot(i, Optional.empty()));
        return List.copyOf(result);
    }

    private static InventorySlotSnapshot slot(int index, String item, int amount) {
        return new InventorySlotSnapshot(index, Optional.of(new ItemStackSnapshot(new ItemKey("minecraft:" + item), amount, 64,
            OptionalInt.empty(), OptionalInt.empty(), false, Map.of(), true, Optional.empty(), Optional.empty(), Map.of())));
    }

    @Test void completeFirsthandCountsAreCanonicalAndEmptyIsDistinctFromUnknown() throws Exception {
        try (var database = VillagerDatabase.open(folder.resolve("villagers.db"))) {
            var claims = claims(database);
            var observed = new VillagerHomeStorageObservations(claims, database, inventory, LOG);
            assertEquals(ApiOutcome.UNAVAILABLE, observed.lastObserved(resident.resident()).outcome());
            observed.look(resident);
            assertTrue(observed.lastObserved(resident.resident()).value().orElseThrow().itemCounts().isEmpty());
            slots = complete(List.of(slot(0, "oak_log", 32), slot(1, "oak_log", 8), slot(2, "emerald", 3)));
            at = at.plusSeconds(30);
            observed.look(resident);
            var answer = observed.lastObserved(resident.resident()).value().orElseThrow();
            assertEquals(Map.of("minecraft:oak_log", 40, "minecraft:emerald", 3), answer.itemCounts());
            assertEquals(at, answer.observedAt()); assertEquals(resident.actorId(), answer.actorId());
            assertThrows(UnsupportedOperationException.class, () -> answer.itemCounts().put("minecraft:bread", 1));
        }
    }

    @Test void restartKeepsDatedKnowledgeWithoutRescanningAndKnownClaimLossInvalidatesIt() throws Exception {
        Path file = folder.resolve("villagers.db");
        try (var database = VillagerDatabase.open(file)) {
            var observed = new VillagerHomeStorageObservations(claims(database), database, inventory, LOG);
            slots = complete(List.of(slot(0, "bread", 5)));
            observed.look(resident);
        }
        int originalReads = reads, originalGuards = guards;
        unavailable = true;
        try (var database = VillagerDatabase.open(file)) {
            var claims = claims(database);
            var observed = new VillagerHomeStorageObservations(claims, database, inventory, LOG);
            var answer = observed.lastObserved(resident.resident()).value().orElseThrow();
            assertEquals(Map.of("minecraft:bread", 5), answer.itemCounts()); assertEquals(at, answer.observedAt());
            assertEquals(originalReads, reads); assertEquals(originalGuards, guards, "public lookup does no world read");
            var replacement = new VillagerResident(resident.resident().owner(), UUID.randomUUID(), "Replacement", VillagerScheduleKind.STANDARD, 0);
            assertEquals(ApiOutcome.UNAVAILABLE, observed.lastObserved(replacement).outcome());
            assertTrue(claims.retire(claim));
            assertEquals(ApiOutcome.UNAVAILABLE, observed.lastObserved(resident.resident()).outcome());
        }
    }

    @Test void partialDuplicateAndUnavailableNativeReadsRetainThePriorCompleteTime() throws Exception {
        try (var database = VillagerDatabase.open(folder.resolve("villagers.db"))) {
            var observed = new VillagerHomeStorageObservations(claims(database), database, inventory, LOG);
            slots = complete(List.of(slot(0, "emerald", 7))); observed.look(resident);
            var original = observed.lastObserved(resident.resident()).value().orElseThrow();
            at = at.plusSeconds(30); slots = List.of(); observed.look(resident);
            assertEquals(original, observed.lastObserved(resident.resident()).value().orElseThrow());
            var duplicate = new ArrayList<>(complete(List.of())); duplicate.set(26, new InventorySlotSnapshot(0, Optional.empty()));
            slots = duplicate; observed.look(resident);
            assertEquals(original, observed.lastObserved(resident.resident()).value().orElseThrow());
            unavailable = true; observed.look(resident);
            assertEquals(original, observed.lastObserved(resident.resident()).value().orElseThrow());
        }
    }

    @Test void noRemoteLookAndAReplacementInsideTheReadHookNeverBecomesKnowledge() throws Exception {
        try (var database = VillagerDatabase.open(folder.resolve("villagers.db"))) {
            var observed = new VillagerHomeStorageObservations(claims(database), database, inventory, LOG);
            var remote = new VillagerResidentView(resident.resident(), resident.snapshot(), resident.world(), world.location(50, 64, 50),
                resident.phase(), resident.onDuty(), resident.villageKey(), resident.villageCenter());
            observed.look(remote); assertEquals(0, reads); assertEquals(0, guards);
            slots = complete(List.of(slot(0, "emerald", 12))); swapDuringRead = true; observed.look(resident);
            assertEquals(ApiOutcome.UNAVAILABLE, observed.lastObserved(resident.resident()).outcome());
            assertEquals(1, reads); assertEquals(2, guards);
        }
    }
}
