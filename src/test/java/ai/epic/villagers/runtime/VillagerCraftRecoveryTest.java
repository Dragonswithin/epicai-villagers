package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.*;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.storage.VillagerDatabase;
import java.nio.file.Path;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class VillagerCraftRecoveryTest {
    @TempDir Path folder;
    final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    final UUID identity=UUID.randomUUID(),world=UUID.randomUUID(),player=UUID.randomUUID();
    final ActorId actor=ActorId.random();final VillagerRequestId request=VillagerRequestId.random();
    final ItemKey honey=new ItemKey("minecraft:honey_bottle"),glass=new ItemKey("minecraft:glass_bottle"),block=new ItemKey("minecraft:honey_block");
    VillagerObligationStore.Row row(Optional<UUID> payer,VillagerRequestId request,int amount) {
        return new VillagerObligationStore.Row(UUID.randomUUID(),identity,payer,honey,amount,VillagerObligationStore.State.OWED,Optional.empty(),Optional.of(request),
            payer.isPresent() ? VillagerObligationStore.Purpose.MATERIAL : VillagerObligationStore.Purpose.STORE,"",0,0,0,false);
    }
    VillagerObligations ledger(VillagerDatabase db) { return new VillagerObligations(new VillagerObligationStore(db),()->1_000_000L,Logger.getLogger("test")); }
    VillagerCraftDispatch dispatch(VillagerDatabase db,VillagerObligations ledger) {
        final var dispatch=new VillagerCraftDispatch(new VillagerCraftTasks(db,Logger.getLogger("test")),core.inventory,Logger.getLogger("test"));
        dispatch.accounting(ledger);ledger.craftPending(dispatch::unresolved,dispatch::readable);return dispatch;
    }
    CraftRequestId submit(VillagerCraftDispatch dispatch) {
        return dispatch.submit(world,identity,actor,"player",request.value(),VillagerCraftDispatch.context(Map.of("ordered",block.value(),
            "request","isolated request/material terms3player1store","targetCount","1")),new RecipeKey(block.value()),1,Optional.empty()).value().orElseThrow();
    }
    void seed(VillagerDatabase db) throws Exception {
        new VillagerObligationStore(db).change(List.of(new VillagerObligationStore.Step(row(Optional.of(player),request,3),false),
            new VillagerObligationStore.Step(row(Optional.empty(),request,1),false)));
        core.inventory.carry(actor,honey.value(),4);
    }
    @Test void exactObservedReceiptRecoversAfterCoreLossAndCreditsAllOutputsOnce() throws Exception {
        final var path=folder.resolve("villagers.db");final CraftRequestId id;
        try(var db=VillagerDatabase.open(path)) {
            seed(db);final var ledger=ledger(db);final var dispatch=dispatch(db,ledger);id=submit(dispatch);
            core.inventory.completeCraft(Map.of(honey.value(),-4,block.value(),1,glass.value(),4));
            assertTrue(dispatch.evidence(id.value()).isPresent()); // Crash before ledger use/owner acknowledgement.
        }
        core.inventory.forgetCraftRequests();
        try(var db=VillagerDatabase.open(path)) {
            final var ledger=ledger(db);final var dispatch=dispatch(db,ledger);
            assertTrue(ledger.due(Map.of(identity,Map.of(honey,4)),(who,payer)->true).isEmpty());
            dispatch.recover();dispatch.recover();
            assertEquals(Map.of(glass,3),ledger.owedTo(identity,Optional.of(player)));
            assertEquals(Map.of(),ledger.owedTo(identity,Optional.empty()));
            assertFalse(dispatch.unresolved(request));assertEquals(1,new VillagerObligationStore(db).loadCraftUses().size());
        }
        try(var db=VillagerDatabase.open(path)) {
            final var ledger=ledger(db);dispatch(db,ledger).recover();assertEquals(Map.of(glass,3),ledger.owedTo(identity,Optional.of(player)));
            assertEquals(1,new VillagerObligationStore(db).loadCraftUses().size());assertEquals(1,core.inventory.crafts.size());
        }
    }
    @Test void unknownCraftMaterialsAreHiddenAndNotAvailableToAnotherSamePlayerRefund() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            seed(db);final var ledger=ledger(db);final var dispatch=dispatch(db,ledger);final var id=submit(dispatch);
            core.inventory.craftStates.put(id.value(),CraftState.REVIEW_REQUIRED);dispatch.recover();
            assertEquals(Map.of(honey,4),ledger.hidden(identity),"uncertain ended craft materials never become spare via live-request exemption");
            final var other=VillagerRequestId.random();new VillagerObligationStore(db).change(List.of(new VillagerObligationStore.Step(row(Optional.of(player),other,1),false)));
            final var reloaded=ledger(db);dispatch(db,reloaded);
            assertTrue(reloaded.due(Map.of(identity,Map.of(honey,4)),(who,payer)->true).isEmpty(),"same player's other refund cannot take uncertain reserved materials");
            reloaded.due(Map.of(identity,Map.of(honey,5)),(who,payer)->false); // Ordinary approach cooldown resets when the player leaves.
            assertEquals(1,reloaded.due(Map.of(identity,Map.of(honey,5)),(who,payer)->true).size());
            assertTrue(new VillagerObligationStore(db).loadCraftUses().isEmpty());
        }
    }
}
