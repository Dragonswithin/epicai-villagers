package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.inventory.ContainerSlotRole;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.FurnaceBatch;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.storage.VillagerDatabase;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercises the real cold dispatcher and SQLite journal using separately retained original Core observations. A fuel,
 * output or storage step Core refused keeps the order and is asked again under a further key after its wait; three
 * refusals in a row, or a step that cannot be built, retire the order at once with a record and free its furnace;
 * a movement Core cannot account for still goes to review.
 */
final class VillagerCookingRecoveryTest {
    private final ai.epic.villagers.VillagerCoreApiFixture route = new ai.epic.villagers.VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView resident = VillagerResidentViews.view(world,10,"blacksmith",VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE,false);
    private final VillagerResidentView receiver = VillagerResidentViews.view(world,12,"carpenter",VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE,false);
    private Optional<VillagerResidentView> receiverHere = Optional.of(receiver);
    private ai.epic.core.api.inventory.ExactActorDelivery.Receipt originalDelivery;
    private boolean ignoreFirstDeliveryAnswer;
    private int submittedDeliveries;
    private int receiverNeeds = 9;
    private final UUID body = VillagerResidentDirectory.providerEntityId(resident.snapshot()).orElseThrow();
    private VillagerCookingBatch batch = new VillagerCookingBatch(UUID.randomUUID(),resident.actorId(),resident.resident().identityId(),
        body,resident.villageKey(),world.worldId(),"minecraft:overworld",new BlockCoordinate(2,64,5),new BlockCoordinate(5,64,5),
        new ItemKey("minecraft:cod"),new ItemKey("minecraft:cooked_cod"),5);
    private final Map<SubmissionKey,ExactContainerTransfer.Receipt> nativeReceipts = new HashMap<>();
    private final List<ExactContainerTransfer.Request> submissions = new ArrayList<>();
    private final String cookedHash = "c".repeat(64);
    private final List<ContainerTransferRequestId> cancellations = new ArrayList<>();
    private boolean testFuel;
    private final Map<ItemKey,Integer> chestFuel = new HashMap<>();
    private int carriedCoal = 1;
    private Optional<ai.epic.villagers.role.VillagerSmeltingRecipes.CookingFuel> requestedFuel = Optional.empty();
    private boolean interfere;
    private boolean unavailable;
    private int nativeProduct;
    private long tick;
    /** The furnace slot whose next submissions Core refuses before anything moves; empty names the chest deposit. */
    private Optional<ContainerSlotRole> refusedSlot = Optional.empty();
    private int refusalsLeft;
    private ExactContainerTransfer.State refusedAs = ExactContainerTransfer.State.REFUSED;
    private boolean fuelStockUnreadable;

    private ExactContainerTransfer.Receipt settled(ExactContainerTransfer.Request request, int units) {
        var output = request.slot().equals(Optional.of(ContainerSlotRole.OUTPUT));
        var part = new ExactContainerTransfer.Source(output ? ExactContainerTransfer.Area.CONTAINER : ExactContainerTransfer.Area.ACTOR_STORAGE,
            output ? 2 : 0, request.slot().equals(Optional.of(ContainerSlotRole.INPUT)) ? "a".repeat(64) : cookedHash,units);
        return new ExactContainerTransfer.Receipt(request,new ContainerTransferRequestId(UUID.randomUUID()),body,ExactContainerTransfer.State.COMPLETED,
            List.of(part),OptionalLong.of(99),Optional.of(Instant.EPOCH),"complete");
    }

    private InventoryService inventory() {
        return (InventoryService)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{InventoryService.class},(proxy,method,args) -> {
            return switch (method.getName()) {
                case "exactActorDelivery" -> CompletableFuture.completedFuture(originalDelivery == null
                    ? ApiResult.failure(ApiOutcome.NOT_FOUND,"exact_actor_delivery_not_found","absent") : ApiResult.success(originalDelivery));
                case "submitExactActorDelivery" -> {
                    assertNull(originalDelivery,"a settled original cannot be replayed");
                    var original=(ai.epic.core.api.inventory.ExactActorDelivery.Request)args[0];
                    assertEquals(batch.actor(),original.giver());
                    assertEquals(batch.body(),original.giverBody());
                    assertEquals(receiver.actorId(),original.receiver());
                    assertEquals(VillagerCookingBatch.Recipient.of(receiver).orElseThrow().body(),original.receiverBody());
                    assertEquals(cookedHash,original.componentSha256());
                    assertEquals(batch.cooked(),original.item());
                    assertEquals(2,original.amount());
                    submittedDeliveries++;
                    originalDelivery=new ai.epic.core.api.inventory.ExactActorDelivery.Receipt(original,UUID.randomUUID(),
                        ai.epic.core.api.inventory.ExactActorDelivery.State.COMPLETED,
                        List.of(new ExactContainerTransfer.Source(ExactContainerTransfer.Area.ACTOR_STORAGE,4,cookedHash,original.amount())),
                        OptionalLong.of(15),OptionalLong.of(28),Optional.of(Instant.EPOCH),"delivered");
                    if (ignoreFirstDeliveryAnswer) { yield new CompletableFuture<>(); }
                    yield CompletableFuture.completedFuture(ApiResult.success(originalDelivery));
                }
                case "exactContainerTransfer" -> {
                    var original = nativeReceipts.get((SubmissionKey)args[1]);
                    yield CompletableFuture.completedFuture(original == null
                        ? ApiResult.failure(ApiOutcome.NOT_FOUND,"exact_container_not_found","absent") : ApiResult.success(original));
                }
                case "cancelContainerTransfer" -> {
                    var operation = (ContainerTransferRequestId)args[1];
                    var key = batch.key("input");
                    var original = nativeReceipts.get(key);
                    assertEquals(original.operation(),operation);
                    cancellations.add(operation);
                    nativeReceipts.put(key,new ExactContainerTransfer.Receipt(original.original(),operation,body,
                        ExactContainerTransfer.State.REFUSED,List.of(),OptionalLong.empty(),Optional.empty(),"cancelled"));
                    yield ApiResult.failure(ApiOutcome.NOT_FOUND,"refused_after_cancel","terminal now");
                }
                case "snapshot" -> {
                    var fixture = new ai.epic.villagers.VillagerCoreApiFixture();
                    fixture.inventory.carry(resident.actorId(),"minecraft:coal",carriedCoal);
                    yield fixture.inventory.snapshot(resident.actorId());
                }
                case "furnaceBatch" -> {
                    var input = nativeReceipts.get(batch.key("input"));
                    assertNotNull(input);
                    if (unavailable) {
                        yield CompletableFuture.completedFuture(ApiResult.failure(ApiOutcome.UNAVAILABLE,"furnace_station_unloaded","unloaded"));
                    }
                    int collected = nativeReceipts.values().stream().filter(row -> row.original().slot().equals(Optional.of(ContainerSlotRole.OUTPUT)))
                        .flatMap(row -> row.sources().stream()).mapToInt(ExactContainerTransfer.Source::moved).sum();
                    int loaded = input.sources().getFirst().moved();
                    var status = interfere ? new FurnaceBatch.Status(input,FurnaceBatch.State.REVIEW,0,0,0,0,false,"furnace_batch_interfered")
                        : new FurnaceBatch.Status(input,collected == loaded ? FurnaceBatch.State.COMPLETE : FurnaceBatch.State.ACTIVE,
                            loaded-nativeProduct,nativeProduct,collected,nativeProduct-collected,!testFuel || nativeReceipts.values().stream().anyMatch(row -> row.state() == ExactContainerTransfer.State.COMPLETED
                                && row.original().slot().equals(Optional.of(ContainerSlotRole.FUEL))),"observed");
                    yield CompletableFuture.completedFuture(ApiResult.success(status));
                }
                case "submitExactContainerTransfer" -> {
                    var request = (ExactContainerTransfer.Request)args[0];
                    assertFalse(nativeReceipts.containsKey(request.key()),"a completed original was repeated");
                    submissions.add(request);
                    if (refusalsLeft > 0 && request.slot().equals(refusedSlot) && !request.key().equals(batch.key("input"))) {
                        refusalsLeft--;
                        var none = new ExactContainerTransfer.Receipt(request,new ContainerTransferRequestId(UUID.randomUUID()),body,
                            refusedAs,List.of(),OptionalLong.empty(),Optional.empty(),"no_interaction_standpoint");
                        nativeReceipts.put(request.key(),none);
                        yield CompletableFuture.completedFuture(ApiResult.success(none));
                    }
                    int moved = Math.min(request.amount(),request.slot().isEmpty() ? 1 : 2);
                    var result = settled(request,moved);
                    nativeReceipts.put(request.key(), result);
                    yield CompletableFuture.completedFuture(ApiResult.success(result));
                }
                default -> throw new AssertionError("Unexpected physical operation: " + method);
            };
        });
    }

    /** Each invocation reopens actual SQLite and discards all local callback/permission caches. */
    private void reopen(Path file, boolean free, boolean mayCook) throws Exception {
        reopen(file,free,mayCook,1);
    }

    /** As {@link #reopen(Path,boolean,boolean)}, with the same handover and recovery advanced {@code passes} times. */
    private void reopen(Path file, boolean free, boolean mayCook, int passes) throws Exception {
        try (var db = VillagerDatabase.open(file)) {
            var journal = new VillagerCookingJournal(db);
            var stations = new VillagerCookingStations(journal,Logger.getAnonymousLogger());
            try (var recovery = new VillagerCookingRecovery(journal,stations,inventory(),actor -> {},Logger.getAnonymousLogger(),(view,item) -> {
                    if (fuelStockUnreadable) { throw new IllegalArgumentException("fuel bill outside the original order"); }
                    return chestFuel.getOrDefault(item,0);
                })) {
                if (batch.destination()==VillagerCookingBatch.Destination.NEIGHBOUR) {
                    var handover=new VillagerSmeltHandover(inventory(),route.navigation,actor -> ApiResult.success(List.of(
                        new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,batch.purpose(),
                            List.of(batch.cooked()),receiverNeeds,0,"material for the original workpiece"))),
                        (giver,recipient) -> true,actor -> {});
                    var present=new ArrayList<VillagerResidentView>(); present.add(resident); receiverHere.ifPresent(present::add);
                    handover.context(new VillagerResidentCapture(present,true,tick),Set.of(),Set.of());
                    recovery.handover(handover);
                }
                for (int pass=0;pass<passes;pass++) {
                    for (var retained : stations.unsettled()) {
                        recovery.advance(retained,Optional.of(resident),free,mayCook,tick+=40);
                        requestedFuel = recovery.needsFuel(batch.actor());
                    }
                }
            }
        }
    }

    private void seed(Path file) throws Exception {
        try (var db = VillagerDatabase.open(file)) {
            var journal = new VillagerCookingJournal(db);
            journal.reserve(batch);
            journal.prepare(batch,VillagerCookingJournal.Role.INPUT,batch.input());
        }
    }

    @Test
    void recoversActualPartialInputAndClaimsAndShelvesOnlyOriginalComponentsAcrossRestarts(@TempDir Path temp) throws Exception {
        var file = temp.resolve("world.db");
        seed(file);
        // Core completed two of five items, then Villagers stopped before adopting the result.
        nativeReceipts.put(batch.key("input"),settled(batch.input(),2));
        unavailable = true;
        for (int i=0;i<3;i++) { reopen(file,false,false); }
        assertTrue(submissions.isEmpty());
        unavailable = false;
        nativeProduct = 2;
        reopen(file,false,false);
        assertTrue(submissions.isEmpty(),"a loaded batch waits through busy or sleep");
        for (int step=0;step<12;step++) { reopen(file,true,false); }
        assertEquals(3,submissions.size());
        var collected = submissions.getFirst();
        assertEquals(2,collected.amount());
        assertEquals(Optional.of(ContainerSlotRole.OUTPUT),collected.slot());
        assertEquals(batch.position(batch.furnace()),collected.container());
        assertEquals(Optional.of(nativeReceipts.get(batch.key("input")).operation()),collected.furnaceBatch().orElseThrow().inputOperation());
        assertEquals(List.of(2,1),submissions.subList(1,3).stream().map(ExactContainerTransfer.Request::amount).toList());
        for (var shelf : submissions.subList(1,3)) {
            assertEquals(Optional.of(cookedHash),shelf.componentSha256());
            assertEquals(batch.position(batch.storage()),shelf.container());
            assertTrue(shelf.furnaceBatch().isEmpty());
        }
        try (var db = VillagerDatabase.open(file)) {
            var journal = new VillagerCookingJournal(db);
            assertTrue(journal.active().isEmpty());
            var complete = journal.movements(batch);
            assertEquals(2,complete.stream().filter(move -> move.role() == VillagerCookingJournal.Role.STORAGE).mapToInt(VillagerCookingJournal.Move::moved).sum());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"iron, MATERIAL_STOCK", "iron, SELF", "copper, MATERIAL_STOCK"})
    void nineOriginalIngotsRecoverIntoOnlyTheirDesignatedStockChestOrOwnWorkersBag(
            String metal, VillagerCookingBatch.Destination destination, @TempDir Path temp) throws Exception {
        var file = temp.resolve("stock.db");
        final var raw = new ItemKey("minecraft:raw_" + metal);
        final var ingot = new ItemKey("minecraft:" + metal + "_ingot");
        batch = new VillagerCookingBatch(batch.id(),batch.actor(),batch.character(),batch.body(),batch.village(),batch.world(),batch.worldKey(),
            batch.furnace(),destination == VillagerCookingBatch.Destination.SELF ? Optional.empty() : batch.chest(),
            raw, ingot, 9, destination, ai.epic.villagers.api.VillagerWishPurpose.BUILDING);
        seed(file);
        nativeReceipts.put(batch.key("input"),settled(batch.input(),9));
        nativeProduct = 9;
        for (int step=0;step<70;step++) { reopen(file,true,false); }
        int stored = destination == VillagerCookingBatch.Destination.SELF ? 0 : 9;
        try (var db = VillagerDatabase.open(file)) {
            var journal = new VillagerCookingJournal(db);
            assertTrue(journal.active().isEmpty());
            var moves = journal.movements(batch);
            assertEquals(9,moves.stream().filter(move -> move.role() == VillagerCookingJournal.Role.OUTPUT)
                .mapToInt(VillagerCookingJournal.Move::moved).sum());
            assertEquals(stored,moves.stream().filter(move -> move.role() == VillagerCookingJournal.Role.STORAGE)
                .mapToInt(VillagerCookingJournal.Move::moved).sum());
            for (var move : moves) {
                if (move.role() == VillagerCookingJournal.Role.STORAGE) {
                    assertEquals(batch.position(batch.storage()), move.request().container());
                    assertEquals(ingot, move.request().item());
                }
                if (move.role() == VillagerCookingJournal.Role.OUTPUT) {
                    assertEquals(ingot, move.request().item());
                    assertEquals(ingot.value() + "_from_smelting_raw_" + metal,
                        move.request().furnaceBatch().orElseThrow().recipeKey());
                }
            }
            assertTrue(moves.stream().filter(move -> move.role() == VillagerCookingJournal.Role.OUTPUT)
                .allMatch(move -> move.request().furnaceBatch().orElseThrow().inputOperation().orElseThrow().equals(
                    nativeReceipts.get(batch.key("input")).operation())));
        }
    }

    private void seedNeighboursGlass(Path file) throws Exception {
        batch = new VillagerCookingBatch(batch.id(),batch.actor(),batch.character(),batch.body(),batch.village(),batch.world(),batch.worldKey(),
            batch.furnace(),Optional.empty(),new ItemKey("minecraft:sand"),new ItemKey("minecraft:glass"),2,
            VillagerCookingBatch.Destination.NEIGHBOUR,ai.epic.villagers.api.VillagerWishPurpose.BUILDING,VillagerCookingBatch.Recipient.of(receiver));
        seed(file);
        nativeReceipts.put(batch.key("input"),settled(batch.input(),2));
        nativeProduct=2;
    }

    @Test
    void lostNeighbourDeliveryAnswerIsReconciledAfterReopenWhileTheOriginalReceiverIsOffline(@TempDir Path temp) throws Exception {
        var file=temp.resolve("repair-glass.db");
        seedNeighboursGlass(file);
        ignoreFirstDeliveryAnswer=true;
        for (int i=0;i<15 && originalDelivery==null;i++) { reopen(file,true,true); }
        assertNotNull(originalDelivery);
        receiverHere=Optional.empty();
        for (int i=0;i<4;i++) { reopen(file,true,true); }
        assertEquals(1,submittedDeliveries);
        assertEquals(1,submissions.size(),"there was one native furnace output and no chest withdrawal or deposit");
        try (var db=VillagerDatabase.open(file)) {
            var journal=new VillagerCookingJournal(db);
            assertTrue(journal.active().isEmpty());
            var verified=db.read(c -> {
                try (var st=c.prepareStatement("SELECT operation_id,amount FROM smelt_deliveries WHERE batch_id=?")) {
                    st.setString(1,batch.id().toString());
                    try (var rows=st.executeQuery()) { assertTrue(rows.next()); assertEquals(2,rows.getInt(2)); return rows.getString(1); }
                }
            });
            assertEquals(originalDelivery.operation().toString(),verified);
        }
    }

    @Test
    void anotherResidentAtTheSameBedCannotReceiveTheOriginalRepairGlass(@TempDir Path temp) throws Exception {
        var file=temp.resolve("changed-recipient.db");
        seedNeighboursGlass(file);
        receiverHere=Optional.of(VillagerResidentViews.view(world,12,"carpenter",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false));
        assertEquals(receiver.actorId(),receiverHere.get().actorId());
        assertNotEquals(receiver.resident().identityId(),receiverHere.get().resident().identityId());
        for (int i=0;i<10;i++) { reopen(file,true,true); }
        assertEquals(0,submittedDeliveries);
        try (var db=VillagerDatabase.open(file)) {
            assertEquals(VillagerCookingJournal.Phase.REVIEW,new VillagerCookingJournal(db).active().getFirst().phase());
        }
    }

    @Test
    void aDistantBuilderIsApproachedBeforeTheOriginalGlassCanBeHandedOver(@TempDir Path temp) throws Exception {
        var file = temp.resolve("approach-recipient.db");
        seedNeighboursGlass(file);
        receiverHere = Optional.of(new VillagerResidentView(receiver.resident(),receiver.snapshot(),receiver.world(),
            world.location(22.5,64,0.5),receiver.phase(),receiver.onDuty(),receiver.villageKey(),receiver.villageCenter()));
        for (int i=0;i<15 && route.navigation.submissions.isEmpty();i++) { reopen(file,true,true); }
        assertEquals(List.of(batch.actor()),route.navigation.submissions.stream().map(request -> request.actorId()).toList());
        assertEquals(0,submittedDeliveries);
        receiverHere=Optional.of(receiver);
        for (int i=0;i<10;i++) { reopen(file,true,true); }
        assertEquals(1,submittedDeliveries);
    }

    @Test
    void anotherSourceMeetingTheOriginalNeedStopsAnExtraDirectedHandover(@TempDir Path temp) throws Exception {
        var file=temp.resolve("already-met.db");
        seedNeighboursGlass(file);
        receiverNeeds=1;
        for (int i=0;i<10;i++) { reopen(file,true,true); }
        assertEquals(0,submittedDeliveries);
        assertEquals(1,submissions.size());
        try (var db=VillagerDatabase.open(file)) {
            var journal=new VillagerCookingJournal(db);
            assertEquals(VillagerCookingJournal.Phase.ACTIVE,journal.active().getFirst().phase());
            assertEquals(1,journal.remainingDeliveries(batch,journal.movements(batch)).size());
        }
    }

    @Test
    void aProductItsReceiverStoppedNeedingIsKeptByItsSmelterAndItsFurnaceFreedAfterFiveMinutes(@TempDir Path temp) throws Exception {
        // Live 2026-12-03 on the test server: charcoal and a copper ingot taken out for receivers who no longer needed them held both
        // of Stonefield's furnaces for days, and no iron was smelted.
        var file=temp.resolve("no-longer-needed.db");
        seedNeighboursGlass(file);
        receiverNeeds=1;
        for (int i=0;i<10;i++) { reopen(file,true,true); }
        final int passes=(int)(VillagerSmeltHandover.UNWANTED_TICKS/40);
        reopen(file,true,true,passes-5);
        try (var db=VillagerDatabase.open(file)) {
            assertEquals(VillagerCookingJournal.Phase.ACTIVE,new VillagerCookingJournal(db).active().getFirst().phase(),
                "short of five minutes the delivery still waits");
        }
        reopen(file,true,true,passes+5);
        assertEquals(0,submittedDeliveries,"nothing was handed to a receiver that did not need it");
        try (var db=VillagerDatabase.open(file)) {
            var journal=new VillagerCookingJournal(db);
            assertTrue(journal.active().isEmpty(),"the order no longer holds its furnace or its smelter");
            var stations=new VillagerCookingStations(journal,Logger.getAnonymousLogger());
            assertFalse(stations.reserved(batch.world(),new VillagerWorkstationBlocks.Cell(batch.furnace().x(),batch.furnace().y(),
                batch.furnace().z())));
            assertTrue(stations.forActor(batch.actor()).isEmpty());
            var record=db.read(c -> {
                try (var st=c.prepareStatement("SELECT detail FROM smelt_reviews WHERE batch_id=?")) {
                    st.setString(1,batch.id().toString());
                    try (var rows=st.executeQuery()) { assertTrue(rows.next()); return rows.getString(1); }
                }
            });
            assertTrue(record.contains("no longer needs") && record.endsWith("retired with a record"),record);
        }
    }

    @Test
    void replacedFurnaceCannotPayAnOriginalCookingOrderEvenWhenTheSameFishIsPresent(@TempDir Path temp) throws Exception {
        var file = temp.resolve("review.db");
        seed(file);
        nativeReceipts.put(batch.key("input"),settled(batch.input(),2));
        interfere = true;
        nativeProduct = 2;
        for (int step=0;step<4;step++) { reopen(file,true,true); }
        assertTrue(submissions.isEmpty());
        try (var db = VillagerDatabase.open(file)) {
            assertEquals(VillagerCookingJournal.Phase.REVIEW,new VillagerCookingJournal(db).active().getFirst().phase());
        }
    }

    private VillagerCookingJournal.Phase phase(VillagerCookingJournal journal) throws Exception {
        return journal.orders(false).stream().filter(order -> order.plan().id().equals(batch.id())).findFirst().orElseThrow().phase();
    }

    private List<String> stepKeys() {
        return submissions.stream().map(request -> request.key().value().substring(("cook/" + batch.id() + "/").length())).toList();
    }

    @Test
    void aRefusedOutputStepKeepsTheOrderAndIsAskedAgainUnderANewKeyOnlyAfterItsWait(@TempDir Path temp) throws Exception {
        // Live 2026-11-29 on the test server: a refused step sent Morgan's copper order to review at 21:38:56 ("Core could not
        // confirm the original movement") and Stonefield's furnace at 800,72,580 was free again only at 22:00:46.
        var file = temp.resolve("refused-output.db");
        seed(file);
        nativeReceipts.put(batch.key("input"),settled(batch.input(),2));
        nativeProduct = 2;
        refusedSlot = Optional.of(ContainerSlotRole.OUTPUT);
        refusalsLeft = 2;
        try (var db = VillagerDatabase.open(file)) {
            var journal = new VillagerCookingJournal(db);
            var stations = new VillagerCookingStations(journal,Logger.getAnonymousLogger());
            try (var recovery = new VillagerCookingRecovery(journal,stations,inventory(),actor -> {},Logger.getAnonymousLogger(),(view,item) -> 0)) {
                long now = 0;
                while (submissions.isEmpty() && now < 400) { recovery.advance(stations.unsettled().getFirst(),Optional.of(resident),true,true,now += 40); }
                assertEquals(List.of("output/0"),stepKeys());
                assertEquals(VillagerCookingJournal.Phase.ACTIVE,phase(journal),"Core said nothing moved: no review, the order is kept");
                assertTrue(stations.reserved(batch.world(),new VillagerWorkstationBlocks.Cell(2,64,5)));
                final long refusedAt = now;
                while (now + 40 < refusedAt + VillagerCookingRecovery.REFUSED_RETRY_TICKS) {
                    recovery.advance(stations.unsettled().getFirst(),Optional.of(resident),true,true,now += 40);
                }
                assertEquals(1,submissions.size(),"the step is not asked again before its wait is over");
                for (int pass = 0; pass < 80 && !stations.unsettled().isEmpty(); pass++) {
                    recovery.advance(stations.unsettled().getFirst(),Optional.of(resident),true,true,now += 40);
                }
                assertEquals(List.of("output/0","output/0/again/1","output/0/again/2"),stepKeys().subList(0,3),
                    "Core answers a repeated key with its refusal, so each attempt has its own");
                assertEquals(VillagerCookingJournal.Phase.DONE,phase(journal),"the same order finished once the step went through");
                var moves = journal.movements(batch);
                assertEquals(2,moves.stream().filter(move -> move.state().equals(Optional.of(ExactContainerTransfer.State.REFUSED))).count(),
                    "the refused attempts stay on record");
                assertEquals(2,moves.stream().filter(move -> move.role() == VillagerCookingJournal.Role.STORAGE)
                    .mapToInt(VillagerCookingJournal.Move::moved).sum());
            }
        }
    }

    @Test
    void aRefusedStorageStepIsAskedAgainAcrossARestartAndTheFoodReachesItsChest(@TempDir Path temp) throws Exception {
        var file = temp.resolve("refused-storage.db");
        seed(file);
        nativeReceipts.put(batch.key("input"),settled(batch.input(),2));
        nativeProduct = 2;
        refusalsLeft = 1;
        for (int step=0;step<14;step++) { reopen(file,true,true); }
        var shelves = stepKeys().stream().filter(key -> key.startsWith("store/")).toList();
        assertEquals(3,shelves.size(),shelves.toString());
        assertEquals(shelves.get(0) + "/again/1",shelves.get(1));
        try (var db = VillagerDatabase.open(file)) {
            var journal = new VillagerCookingJournal(db);
            assertEquals(VillagerCookingJournal.Phase.DONE,phase(journal));
            assertEquals(2,journal.movements(batch).stream().filter(move -> move.role() == VillagerCookingJournal.Role.STORAGE)
                .mapToInt(VillagerCookingJournal.Move::moved).sum());
        }
    }

    @Test
    void threeRefusedFuelStepsInARowRetireTheOrderAtOnceWithARecordAndFreeItsFurnace(@TempDir Path temp) throws Exception {
        var file = temp.resolve("refused-fuel.db");
        seed(file);
        nativeReceipts.put(batch.key("input"),settled(batch.input(),2));
        testFuel = true;
        refusedSlot = Optional.of(ContainerSlotRole.FUEL);
        refusalsLeft = 9;
        // Each reopening is a restart, which forgets the wait: the refusals themselves are what the journal counts.
        for (int step=0;step<16;step++) { reopen(file,true,true); }
        assertEquals(List.of("fuel/0","fuel/0/again/1","fuel/0/again/2"),stepKeys(),"three refusals in a row and no fourth attempt");
        try (var db = VillagerDatabase.open(file)) {
            var journal = new VillagerCookingJournal(db);
            assertTrue(journal.active().isEmpty(),"neither active nor in review: nothing keeps the furnace");
            assertEquals(VillagerCookingJournal.Phase.CANCELLED,phase(journal));
            var stations = new VillagerCookingStations(journal,Logger.getAnonymousLogger());
            var furnace = new VillagerWorkstationBlocks.Cell(2,64,5);
            assertFalse(stations.reserved(batch.world(),furnace),"the furnace is free in minutes, not after a game day");
            assertTrue(stations.forActor(batch.actor()).isEmpty());
            assertEquals(Optional.of(batch),stations.leftBy(batch.world(),furnace),"the next smelter clears what it still holds");
            var record = db.read(c -> {
                try (var st=c.prepareStatement("SELECT retired_ms,detail FROM smelt_reviews WHERE batch_id=?")) {
                    st.setString(1,batch.id().toString());
                    try (var rows=st.executeQuery()) { assertTrue(rows.next(),"retired with the record a retired review gets"); rows.getLong(1); assertFalse(rows.wasNull()); return rows.getString(2); }
                }
            });
            assertTrue(record.contains("refused") && record.contains("fuel step (no_interaction_standpoint)") && record.endsWith("retired with a record"),record);
            assertEquals(2,journal.movements(batch).getFirst().moved(),"the original input and every refused movement stay as they are");
        }
    }

    @Test
    void aMovementCoreCannotAccountForStillGoesToReview(@TempDir Path temp) throws Exception {
        var file = temp.resolve("unconfirmed-output.db");
        seed(file);
        nativeReceipts.put(batch.key("input"),settled(batch.input(),2));
        nativeProduct = 2;
        refusedSlot = Optional.of(ContainerSlotRole.OUTPUT);
        refusedAs = ExactContainerTransfer.State.REVIEW;
        refusalsLeft = 1;
        for (int step=0;step<8;step++) { reopen(file,true,true); }
        assertEquals(List.of("output/0"),stepKeys(),"no further attempt while Core cannot say what moved");
        try (var db = VillagerDatabase.open(file)) {
            assertEquals(VillagerCookingJournal.Phase.REVIEW,new VillagerCookingJournal(db).active().getFirst().phase());
        }
    }

    @Test
    void anOrderWhoseStepCannotBeBuiltEndsWithItsReasonInsteadOfLeavingThePass(@TempDir Path temp) throws Exception {
        var file = temp.resolve("unbuildable.db");
        seed(file);
        nativeReceipts.put(batch.key("input"),settled(batch.input(),2));
        testFuel = true;
        carriedCoal = 0;
        fuelStockUnreadable = true;
        // The IllegalArgumentException a step's terms raise must not escape: it once ended the host's pass for every village.
        for (int step=0;step<6;step++) { reopen(file,true,true); }
        assertTrue(submissions.isEmpty());
        try (var db = VillagerDatabase.open(file)) {
            var journal = new VillagerCookingJournal(db);
            assertTrue(journal.active().isEmpty(),"the order is ended, and its furnace free");
            assertEquals(VillagerCookingJournal.Phase.CANCELLED,phase(journal));
            var reason = db.read(c -> {
                try (var st=c.prepareStatement("SELECT detail FROM smelt_reviews WHERE batch_id=? AND retired_ms IS NOT NULL")) {
                    st.setString(1,batch.id().toString());
                    try (var rows=st.executeQuery()) { assertTrue(rows.next()); return rows.getString(1); }
                }
            });
            assertTrue(reason.contains("its next step cannot be built (fuel bill outside the original order)"),reason);
        }
    }

    @Test
    void fuelAfterRestartUsesOnlyItsConfirmedOriginalInputAndIsNeverIssuedTwice(@TempDir Path temp) throws Exception {
        var file = temp.resolve("unlit.db");
        seed(file);
        var input = settled(batch.input(),2);
        nativeReceipts.put(batch.key("input"),input);
        testFuel = true;
        for (int step=0;step<7;step++) { reopen(file,true,true); }
        assertEquals(1,submissions.size());
        var fuel = submissions.getFirst();
        assertEquals(Optional.of(ContainerSlotRole.FUEL),fuel.slot());
        assertEquals(batch.position(batch.furnace()),fuel.container());
        assertEquals(new ItemKey("minecraft:coal"),fuel.item());
        assertEquals(1,fuel.amount());
        assertEquals(Optional.of(input.operation()),fuel.furnaceBatch().orElseThrow().inputOperation());
        assertEquals(batch.key("input"),fuel.furnaceBatch().orElseThrow().inputKey());
    }

    @Test
    void aColdLoadedBatchRequestsExactlyOneAffordablePlankAndKeepsAllItsOriginalRawFish(@TempDir Path temp) throws Exception {
        var file = temp.resolve("limited-fuel.db");
        seed(file);
        nativeReceipts.put(batch.key("input"),settled(batch.input(),5));
        testFuel = true;
        carriedCoal = 0;
        var planks = new ItemKey("minecraft:birch_planks");
        chestFuel.put(planks,1);
        for (int step=0;step<3;step++) { reopen(file,true,false); }
        var fuel = requestedFuel.orElseThrow();
        assertEquals(1,fuel.items());
        assertEquals(planks,fuel.fuel().item());
        assertEquals(1,fuel.fuel().count());
        assertEquals(0,fuel.carried());
        assertTrue(submissions.isEmpty(),"an empty hand does not dispatch a fuel transfer");
        try (var db = VillagerDatabase.open(file)) {
            assertEquals(5,new VillagerCookingJournal(db).movements(batch).getFirst().moved());
        }
    }

    @Test
    void anInterruptedInputKeepsItsCancellationAcrossRestartAndCancelsOnlyTheAlreadyAdmittedOriginal(@TempDir Path temp)
            throws Exception {
        var file = temp.resolve("approach.db");
        seed(file);
        var id = new ContainerTransferRequestId(UUID.randomUUID());
        nativeReceipts.put(batch.key("input"),new ExactContainerTransfer.Receipt(batch.input(),id,body,
            ExactContainerTransfer.State.PENDING,List.of(),OptionalLong.empty(),Optional.empty(),"approaching"));
        try (var db = VillagerDatabase.open(file)) {
            var journal = new VillagerCookingJournal(db);
            var stations = new VillagerCookingStations(journal,Logger.getAnonymousLogger());
            try (var recovery = new VillagerCookingRecovery(journal,stations,inventory(),actor -> {},Logger.getAnonymousLogger(),(view,item) -> chestFuel.getOrDefault(item,0))) {
                assertTrue(recovery.preempt(batch.actor()));
            }
        }
        for (int step=0;step<4;step++) { reopen(file,true,true); }
        assertEquals(List.of(id),cancellations);
        assertTrue(submissions.isEmpty());
        try (var db = VillagerDatabase.open(file)) {
            var journal = new VillagerCookingJournal(db);
            assertTrue(journal.active().isEmpty());
            assertEquals(Optional.of(id.value()),journal.movements(batch).getFirst().operation());
        }
    }

    @Test
    void anEmptyOriginalAtRestartKeepsAllRawFoodForTheVillageEmergency(@TempDir Path temp) throws Exception {
        var file = temp.resolve("emergency.db");
        seed(file);
        reopen(file,true,false);
        reopen(file,true,true);
        assertTrue(submissions.isEmpty());
        try (var db = VillagerDatabase.open(file)) {
            assertTrue(new VillagerCookingJournal(db).active().isEmpty());
        }
    }
}
