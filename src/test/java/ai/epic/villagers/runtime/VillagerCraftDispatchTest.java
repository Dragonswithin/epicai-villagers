package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.*;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.storage.VillagerDatabase;
import java.nio.file.Path;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises durable craft receipts and exact-checkpoint pickaxe recipient recovery. */
final class VillagerCraftDispatchTest {
    @TempDir Path folder;
    final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    final UUID world=UUID.randomUUID(),identity=UUID.randomUUID(),job=UUID.randomUUID();
    final ActorId actor=ActorId.random();
    final RecipeKey recipe=new RecipeKey("minecraft:oak_planks");
    final String context=VillagerCraftDispatch.context(Map.of("target","minecraft:wooden_pickaxe","receiver","self","materials","log1","provider","actual-fixture-body"));
    VillagerCraftDispatch dispatcher(VillagerDatabase db) { return new VillagerCraftDispatch(new VillagerCraftTasks(db,Logger.getLogger("test")),core.inventory,Logger.getLogger("test")); }
    ai.epic.core.api.ApiResult<CraftRequestId> submit(VillagerCraftDispatch dispatch) { return dispatch.submit(world,identity,actor,"village",job,context,recipe,1,Optional.empty()); }
    void complete() { core.inventory.carry(actor,"minecraft:oak_log",1);core.inventory.completeCraft(Map.of("minecraft:oak_log",-1,"minecraft:oak_planks",4)); }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"wooden_pickaxe, false, TOOL", "copper_pickaxe, true, TOOL", "copper_sword, true, WEAPON"})
    void restoresOnlyTheDirectedRecipientAtTheSavedInventoryCheckpoint(String target, boolean upgrade, String purpose) throws Exception {
        final var file = folder.resolve("villagers.db");
        final var receiver = ActorId.random();
        final var pickaxe = new ItemKey("minecraft:" + target);
        final var accepted = upgrade
            ? List.of(new ItemKey("minecraft:" + target.replace("copper_", "stone_")), pickaxe)
            : List.of(pickaxe);
        final var delivery = VillagerCraftDispatch.context(Map.of("target", pickaxe.value(),
            "receiver", receiver.value().toString(), "want", Boolean.toString(upgrade), "purpose", purpose,
            "accepted", accepted.toString(),
            "provider", "maker-body", "village", "test-village"));
        final long checkpoint;
        try (var db = VillagerDatabase.open(file)) {
            final var dispatch = dispatcher(db);
            final var request = dispatch.submit(world, identity, actor, "village", job, delivery,
                new RecipeKey(pickaxe.value()), 1, Optional.empty()).value().orElseThrow();
            core.inventory.carry(actor, "minecraft:oak_planks", 3);
            core.inventory.completeCraft(Map.of("minecraft:oak_planks", -3, pickaxe.value(), 1));
            checkpoint = dispatch.evidence(request.value()).orElseThrow().checkpoint();
            assertTrue(dispatch.ack(request.value()));
        }
        try (var db = VillagerDatabase.open(file)) {
            final var current = new InventorySnapshot(actor, List.of(), Map.of(), Map.of(pickaxe, 1),
                true, checkpoint, java.time.Instant.EPOCH);
            final var dispatch = dispatcher(db);
            assertEquals(receiver, dispatch.readSavedGear(actor, current).orElseThrow().receiver());
            assertTrue(dispatch.readSavedGear(actor, current).isEmpty());

            final var changed = new InventorySnapshot(actor, List.of(), Map.of(), Map.of(pickaxe, 1),
                true, checkpoint + 1, java.time.Instant.EPOCH);
            assertTrue(dispatcher(db).readSavedGear(actor, changed).isEmpty());
            assertEquals(1, core.inventory.crafts.size());
        }
    }

    @Test void fullTaskIsDurableBeforeExternalSubmissionAndRepeatedPollDoesNotCallCore() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            core.inventory.beforeCraftSubmit=request->{
                final var loaded=new VillagerCraftTasks(db,Logger.getLogger("test")).pending().getFirst();
                assertEquals(context,loaded.context());assertEquals(job,loaded.ownerTask());assertEquals(request.submissionKey(),loaded.key());
            };
            final var dispatch=dispatcher(db);final var id=submit(dispatch).value().orElseThrow();
            assertEquals(id,submit(dispatch).value().orElseThrow());assertEquals(1,core.inventory.crafts.size());
            assertTrue(dispatch.poll(id.value()).isEmpty());
        }
    }
    @Test void lostReplyAndRestartRecoverOnlyOriginalDerivedIdAndNeverResubmit() throws Exception {
        final var file=folder.resolve("villagers.db");final CraftRequestId id;
        try(var db=VillagerDatabase.open(file)) {
            core.inventory.loseCraftSubmitReply=true;id=submit(dispatcher(db)).value().orElseThrow();assertEquals(1,core.inventory.crafts.size());
        }
        try(var db=VillagerDatabase.open(file)) {
            final var dispatch=dispatcher(db);assertEquals(id,submit(dispatch).value().orElseThrow());assertEquals(1,core.inventory.crafts.size());
            complete();assertTrue(dispatch.poll(id.value()).orElseThrow().completed());assertTrue(dispatch.ack(id.value()));
            assertEquals(1,core.inventory.crafts.size());
        }
    }
    @Test void observedBusyRefusalRetriesSameKeyWithDurableAttemptBoundary() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            core.inventory.craftRefusal="crafting_active";final var dispatch=dispatcher(db);
            assertTrue(submit(dispatch).value().isEmpty());
            final var original=new VillagerCraftTasks(db,Logger.getLogger("test")).pending().getFirst();
            assertEquals(VillagerCraftTasks.State.REFUSED,original.state());
            assertTrue(submit(dispatch).value().isEmpty());
            assertEquals(original.key(),new VillagerCraftTasks(db,Logger.getLogger("test")).pending().getFirst().key());
            core.inventory.craftRefusal=null;
            core.inventory.beforeCraftSubmit=request->{
                final var persisted=new VillagerCraftTasks(db,Logger.getLogger("test")).pending().getFirst();
                assertEquals(VillagerCraftTasks.State.PREPARED,persisted.state());assertEquals(original.key(),request.submissionKey());
            };
            final var id=submit(dispatch).value().orElseThrow();assertEquals(CraftRequestId.forSubmission(VillagerOwnership.PLUGIN_KEY,original.key()),id);
            assertEquals(1,core.inventory.crafts.size());
        }
    }
    @Test void preparingAndCommittingIncludingDurableCancelAreStillActive() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            final var dispatch=dispatcher(db);final var id=submit(dispatch).value().orElseThrow();
            for(var state:List.of(CraftState.PREPARING,CraftState.COMMITTING)) {
                core.inventory.craftStates.put(id.value(),state);assertTrue(dispatch.poll(id.value()).isEmpty());
            }
            core.inventory.cancelCraftPreparing=true;assertTrue(dispatch.cancelAndPoll(id.value()).isEmpty());
            assertFalse(dispatch.ack(id.value()));
            core.inventory.cancelCraftPreparing=false;core.inventory.failCraft("cancelled");
            assertFalse(dispatch.poll(id.value()).orElseThrow().completed());assertTrue(dispatch.ack(id.value()));
        }
    }
    @Test void reviewRequiredOrMissingArchiveNeverAuthorizesAnotherKey() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            final var dispatch=dispatcher(db);final var id=submit(dispatch).value().orElseThrow();
            core.inventory.craftStates.put(id.value(),CraftState.REVIEW_REQUIRED);assertFalse(dispatch.poll(id.value()).orElseThrow().completed());
            assertEquals("craft_review_required",submit(dispatch).code());assertFalse(dispatch.ack(id.value()));
            core.inventory.forgetCraftRequests();assertEquals("craft_review_required",submit(dispatch).code());
            assertEquals(1,core.inventory.crafts.size());assertEquals(1,new VillagerCraftTasks(db,Logger.getLogger("test")).pending().size());
        }
    }
    @Test void actualSecondaryOutputsAndRawReceiptSurviveCoreEvidenceLoss() throws Exception {
        final var file=folder.resolve("villagers.db");final CraftRequestId id;final String raw;
        try(var db=VillagerDatabase.open(file)) {
            final var dispatch=dispatcher(db);id=submit(dispatch).value().orElseThrow();
            core.inventory.carry(actor,"minecraft:oak_log",1);
            core.inventory.completeCraft(Map.of("minecraft:oak_log",-1,"minecraft:oak_planks",4,"minecraft:bucket",3));
            final var evidence=dispatch.evidence(id.value()).orElseThrow();raw=evidence.raw();assertTrue(dispatch.ack(id.value()));
        }
        core.inventory.forgetCraftRequests();
        try(var db=VillagerDatabase.open(file)) {
            final var evidence=dispatcher(db).evidence(id.value()).orElseThrow();assertEquals(raw,evidence.raw());
            assertEquals(Map.of(new ItemKey("minecraft:oak_planks"),4,new ItemKey("minecraft:bucket"),3),evidence.made());
            assertEquals(Map.of(new ItemKey("minecraft:oak_log"),1),evidence.consumed());
            assertEquals(1,core.inventory.crafts.size());
        }
    }
    @Test void receiptWriteFailureKeepsIntentWithoutResubmissionThenRetriesExactEvidence() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            final var dispatch=dispatcher(db);final var id=submit(dispatch).value().orElseThrow();complete();
            db.write(c->{try(var sql=c.createStatement()) { sql.execute("CREATE TRIGGER fail_evidence BEFORE UPDATE ON craft_tasks BEGIN SELECT RAISE(ABORT,'evidence failure'); END"); }});
            assertTrue(dispatch.evidence(id.value()).isEmpty());assertEquals(1,core.inventory.crafts.size());
            assertTrue(submit(dispatch).value().isEmpty());assertEquals(1,core.inventory.crafts.size());
            db.write(c->{try(var sql=c.createStatement()) { sql.execute("DROP TRIGGER fail_evidence"); }});
            assertEquals(4,dispatch.evidence(id.value()).orElseThrow().made().get(new ItemKey("minecraft:oak_planks")));
            assertTrue(dispatch.ack(id.value()));assertEquals(1,core.inventory.crafts.size());
        }
    }
    @Test void failedIntentInsertNeverCallsCoreAndForeignReceiptNeverBecomesEvidence() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            db.write(c->{try(var sql=c.createStatement()) { sql.execute("CREATE TRIGGER no_intent BEFORE INSERT ON craft_tasks BEGIN SELECT RAISE(ABORT,'intent failure'); END"); }});
            assertTrue(submit(dispatcher(db)).value().isEmpty());assertTrue(core.inventory.crafts.isEmpty());
            db.write(c->{try(var sql=c.createStatement()) { sql.execute("DROP TRIGGER no_intent"); }});
            final var dispatch=dispatcher(db);final var id=submit(dispatch).value().orElseThrow();complete();
            final var exact=core.inventory.craftReceipt(id).value().orElseThrow();
            core.inventory.craftReceiptOverride=new CraftReceipt(id,ActorId.random(),exact.recipe(),exact.crafted(),exact.made(),exact.consumed(),exact.inventoryCheckpoint(),exact.completedAt());
            assertTrue(dispatch.evidence(id.value()).isEmpty());assertFalse(dispatch.ack(id.value()));
            assertEquals(VillagerCraftTasks.State.REVIEW_REQUIRED,new VillagerCraftTasks(db,Logger.getLogger("test")).pending().getFirst().state());
        }
    }
}
