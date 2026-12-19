package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.*;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerFoundItem;
import ai.epic.villagers.storage.VillagerDatabase;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises the actual SQLite inbox around Core's protected original and its owner-only release. */
final class VillagerFoundPropertyTest {
    @TempDir Path temp;
    final UUID player=UUID.randomUUID();
    final VillagerFoundInbox.Row row=new VillagerFoundInbox.Row(UUID.randomUUID(),player,new ActorId(UUID.randomUUID()),
        UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),-3,4,"Elsa",new ItemKey("minecraft:diamond_axe"),1,
        VillagerFoundInbox.Phase.PREPARED);
    final PluginKey holder=VillagerDispositionService.HOLDER;
    final List<VillagerFoundItem> shown=new ArrayList<>();
    int captures, reads, releases;
    boolean held, space, online=true;

    private VillagerFoundProperty service(VillagerDatabase db) {
        var nativeItem=new ItemStackSnapshot(row.item(),1,1,OptionalInt.of(17),OptionalInt.of(1561),false,
            Map.of("minecraft:efficiency",3),true,Optional.empty(),Optional.of("Grandmother's axe"),Map.of());
        var original=new HeldPlayerDrop(row.claim(),player,row.actor(),row.body(),row.world(),-3,4,nativeItem);
        InventoryService api=(InventoryService)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{ InventoryService.class },
            (proxy,method,args)-> {
                switch (method.getName()) {
                    case "holdPlayerDrop" -> { captures++; assertEquals(row.claim(),args[4]); held=true; return ApiResult.success(original); }
                    case "heldPlayerDrop" -> { reads++; assertEquals(row.claim(),args[4]); return held?ApiResult.success(original):
                        ApiResult.failure(ApiOutcome.NOT_FOUND,"not_held","Original not held."); }
                    case "returnHeldPlayerDrop" -> {
                        assertEquals(row.actor(),args[1]); assertEquals(player,args[2]); assertEquals(row.claim(),args[3]);
                        assertEquals(row.world(),args[4]); assertEquals(-3,args[5]); assertEquals(4,args[6]);
                        if (!space) return ApiResult.failure(ApiOutcome.UNAVAILABLE,"full","Player inventory is full.");
                        assertTrue(held); held=false; releases++; return ApiResult.success(true);
                    }
                    default -> throw new AssertionError("Unexpected custody or bag operation "+method.getName());
                }
            });
        return new VillagerFoundProperty(db,api,()->true,id->online,shown::add,Logger.getAnonymousLogger());
    }

    @Test void originalNamedAxeIsPrivateAndReturnedOnlyOnceAfterFullInventoryDisconnectAndReopen() throws Exception {
        var path=temp.resolve("v.sqlite");
        try (var db=VillagerDatabase.open(path)) {
            var owner=service(db);
            owner.find(row);
            owner.find(row);
            assertEquals(1,captures); assertEquals(1,shown.size()); assertEquals(row.claim(),shown.getFirst().claim());
            assertTrue(owner.pending(holder,UUID.randomUUID()).value().orElseThrow().isEmpty());
            assertTrue(owner.returnToPlayer(holder,UUID.randomUUID(),row.claim()).toCompletableFuture().join().value().isEmpty());
            assertEquals(VillagerFoundItem.State.PENDING_RETURN,owner.release(holder,player,row.claim()).value().orElseThrow().state());
            online=false;
            assertTrue(owner.release(holder,player,row.claim()).value().isEmpty());
            assertTrue(held); assertEquals(0,releases);
        }
        try (var db=VillagerDatabase.open(path)) {
            var resumed=service(db); online=true; space=true;
            var receipts=new ArrayList<VillagerFoundItem>();
            resumed.register(holder,receipts::add);
            resumed.visit(player);
            assertEquals(1,receipts.size()); assertEquals(VillagerFoundItem.State.RETURNED,receipts.getFirst().state());
            assertTrue(resumed.pending(holder,player).value().orElseThrow().isEmpty());
            assertEquals(VillagerFoundItem.State.RETURNED,resumed.release(holder,player,row.claim()).value().orElseThrow().state());
            resumed.visit(player);
            assertEquals(1,receipts.size());
            assertEquals(player,receipts.getFirst().player());
            assertEquals(row.claim(),receipts.getFirst().claim());
            assertEquals(1,releases); assertEquals(1,captures); assertFalse(held);
        }
    }

    @Test void interruptedAdmissionChecksExistingNativeCustodyAndNeverCapturesFromTheGroundDuringRecovery() throws Exception {
        try (var db=VillagerDatabase.open(temp.resolve("v.sqlite"))) {
            var inbox=new VillagerFoundInbox(db);
            assertTrue(inbox.reserve(row));
            var missing=new VillagerFoundInbox.Row(UUID.randomUUID(),player,row.actor(),row.character(),row.body(),
                row.world(),-3,4,"Elsa",row.item(),1,VillagerFoundInbox.Phase.PREPARED);
            var owner=service(db);
            held=true;
            assertEquals(row.claim(),owner.pending(holder,player).value().orElseThrow().getFirst().claim());
            assertEquals(0,captures); assertEquals(1,reads);
            assertEquals(VillagerFoundInbox.Phase.HELD,inbox.get(player,row.claim()).orElseThrow().phase());
            assertFalse(inbox.reserve(row));
            assertTrue(inbox.reserve(missing));
            // A genuinely unaccepted prospective row can only be dismissed through an original read.
            var absent=(InventoryService)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{ InventoryService.class },
                (p,m,args)-> { assertEquals("heldPlayerDrop",m.getName()); assertEquals(missing.claim(),args[4]);
                    return ApiResult.failure(ApiOutcome.NOT_FOUND,"not_held","No native custody."); });
            var resumed=new VillagerFoundProperty(db,absent,()->true,id->true,shown::add,Logger.getAnonymousLogger());
            assertEquals(List.of(row.claim()),resumed.pending(holder,player).value().orElseThrow().stream().map(VillagerFoundItem::claim).toList());
            assertEquals(VillagerFoundInbox.Phase.DISMISSED,inbox.get(player,missing.claim()).orElseThrow().phase());
        }
    }

    @Test void privatePresenterHasOneRegistrationAndFallbackKeepsStandaloneReturnAvailable() throws Exception {
        try (var db=VillagerDatabase.open(temp.resolve("v.sqlite"))) {
            var owner=service(db); var notices=new ArrayList<VillagerFoundItem>();
            var registration=owner.register(holder,notices::add).value().orElseThrow();
            assertTrue(owner.register(holder,notices::add).value().isEmpty());
            owner.find(row); assertEquals(1,notices.size()); assertTrue(shown.isEmpty());
            registration.close(); owner.visit(player);
            assertEquals(1,shown.size());
            owner.register(holder,i->false); owner.visit(player); assertEquals(2,shown.size());
        }
    }

    @Test void returningThroughTheOriginalCommandPresentsOnceAndFallbackHasNoReturnButton() throws Exception {
        try (var db=VillagerDatabase.open(temp.resolve("v.sqlite"))) {
            var owner=service(db);
            var presented=new ArrayList<VillagerFoundItem>();
            owner.register(holder,item -> {
                presented.add(item);
                return item.state() == VillagerFoundItem.State.HELD;
            });
            owner.find(row);
            space=true;
            var original=owner.release(holder,player,row.claim()).value().orElseThrow();
            assertEquals(original,owner.release(holder,player,row.claim()).value().orElseThrow());
            assertEquals(List.of(VillagerFoundItem.State.HELD,VillagerFoundItem.State.RETURNED),
                presented.stream().map(VillagerFoundItem::state).toList());
            assertEquals(List.of(original),shown);
            assertEquals(net.kyori.adventure.text.Component.text("Elsa: I put it down for you."),
                VillagerGroundFinds.standaloneMessage(original));
            assertTrue(VillagerGroundFinds.standaloneMessage(presented.getFirst()).children().stream()
                .anyMatch(child -> child.clickEvent() != null
                    && child.clickEvent().equals(net.kyori.adventure.text.event.ClickEvent.runCommand("/epicaivillagers return "+row.claim()))));
            assertEquals(1,releases);
        }
    }

    @Test void playerThrowWaitsForActualNativePickupDelayAndEndsWithoutScanningTheWorld() {
        assertEquals(20,VillagerGroundFinds.waitForNativePickup(30,10));
        assertEquals(10,VillagerGroundFinds.waitForNativePickup(10,30));
        assertEquals(0,VillagerGroundFinds.waitForNativePickup(0,40));
        assertEquals(5,VillagerGroundFinds.waitForNativePickup(32000,95));
        assertEquals(-1,VillagerGroundFinds.waitForNativePickup(32000,100));
    }
}
