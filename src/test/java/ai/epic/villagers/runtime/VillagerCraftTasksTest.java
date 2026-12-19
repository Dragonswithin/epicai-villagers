package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.RecipeKey;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class VillagerCraftTasksTest {
    @TempDir Path folder;
    final UUID world=UUID.randomUUID(),identity=UUID.randomUUID(),ownerTask=UUID.randomUUID();
    final ActorId actor=new ActorId(UUID.randomUUID());
    final RecipeKey recipe=new RecipeKey("minecraft:cake");
    final String context="order=own-cake;target=minecraft:cake;amount=1;receiver=self;purpose=FOOD;want=true";
    final Optional<WorldPosition> table=Optional.of(new WorldPosition(world,"example:flat",10.5,65,20.5,90,0));
    VillagerCraftTasks store(VillagerDatabase db) { return new VillagerCraftTasks(db,Logger.getLogger("test")); }
    Optional<VillagerCraftTasks.Prepared> prepare(VillagerCraftTasks store) { return store.prepare(world,identity,actor,"ordinary",ownerTask,context,recipe,1,table); }

    @Test void exactPayloadAndStableKeySurviveRestartWithoutPermissionToSubmitAgain() throws Exception {
        final Path file=folder.resolve("villagers.db");final VillagerCraftTasks.Task task;
        try(var db=VillagerDatabase.open(file)) {
            final var first=prepare(store(db)).orElseThrow();assertTrue(first.newlyPersisted());task=first.task();
        }
        try(var db=VillagerDatabase.open(file)) {
            final var recovered=prepare(store(db)).orElseThrow();assertFalse(recovered.newlyPersisted());assertEquals(task,recovered.task());
            assertEquals(table,recovered.task().table());assertEquals(context,recovered.task().context());
        }
    }
    @Test void changedPayloadOrNewIncarnationCannotEvadeUnresolvedIntent() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            final var store=store(db);final var task=prepare(store).orElseThrow().task();
            assertTrue(store.prepare(world,identity,actor,"ordinary",ownerTask,context,recipe,2,table).isEmpty());
            assertTrue(store.prepare(world,UUID.randomUUID(),actor,"ordinary",ownerTask,context,recipe,1,table).isEmpty());
            assertTrue(store.prepare(world,identity,actor,"guest-bed",ownerTask,"different task",recipe,1,table).isEmpty());
            assertEquals(List.of(task),store.pending());
        }
    }
    @Test void failedInsertDoesNotAdoptIntentInMemoryOrPermitSubmission() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            db.write(c->{ try(var s=c.createStatement()) { s.execute("CREATE TRIGGER refuse_craft BEFORE INSERT ON craft_tasks BEGIN SELECT RAISE(ABORT,'injected intent failure'); END"); }});
            final var store=store(db);assertTrue(prepare(store).isEmpty());assertTrue(store.pending().isEmpty());assertTrue(store(db).pending().isEmpty());
        }
    }
    @Test void failedTerminalWritePreservesMemoryAndDiskThenOneRetryCanCommit() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            final var store=store(db);final var original=prepare(store).orElseThrow().task();
            db.write(c->{ try(var s=c.createStatement()) { s.execute("CREATE TRIGGER refuse_update BEFORE UPDATE ON craft_tasks BEGIN SELECT RAISE(ABORT,'injected update failure'); END"); }});
            assertFalse(store.state(original.id(),VillagerCraftTasks.State.REVIEW_REQUIRED,"unknown"));
            assertEquals(original,store.get(original.id()).orElseThrow());assertEquals(original,store(db).get(original.id()).orElseThrow());
            db.write(c->{ try(var s=c.createStatement()) { s.execute("DROP TRIGGER refuse_update"); }});
            assertTrue(store.state(original.id(),VillagerCraftTasks.State.REVIEW_REQUIRED,"unknown"));
            assertEquals(VillagerCraftTasks.State.REVIEW_REQUIRED,store(db).get(original.id()).orElseThrow().state());
        }
    }
    @Test void uncertainEvidenceCannotBeAcknowledgedOrResetToCreateAnotherKey() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            final var store=store(db);final var task=prepare(store).orElseThrow().task();
            assertTrue(store.state(task.id(),VillagerCraftTasks.State.REVIEW_REQUIRED,"Core evidence unavailable"));
            assertFalse(store.state(task.id(),VillagerCraftTasks.State.ACKNOWLEDGED,"pretend done"));
            assertFalse(store.state(task.id(),VillagerCraftTasks.State.PREPARED,"retry"));
            final var recovered=prepare(store).orElseThrow();assertFalse(recovered.newlyPersisted());assertEquals(task.key(),recovered.task().key());
        }
    }
    @Test void provenTerminalCanBeAcknowledgedAndOldKeyRemainsArchived() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            final var store=store(db);final var first=prepare(store).orElseThrow().task();
            assertTrue(store.state(first.id(),VillagerCraftTasks.State.FAILED,"Core proved precommit failure"));
            assertTrue(store.state(first.id(),VillagerCraftTasks.State.ACKNOWLEDGED,"owner chose next logical task"));
            final var next=prepare(store).orElseThrow();assertTrue(next.newlyPersisted());assertNotEquals(first.key(),next.task().key());
            assertEquals(VillagerCraftTasks.State.ACKNOWLEDGED,store(db).get(first.id()).orElseThrow().state());
        }
    }
    @Test void corruptArchiveFailsClosedInsteadOfTreatingItAsNoPriorTasks() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            prepare(store(db)).orElseThrow();db.write(c->{ try(var s=c.createStatement()) { s.execute("UPDATE craft_tasks SET payload=x'00'"); }});
            final var broken=store(db);assertFalse(broken.readable());assertTrue(prepare(broken).isEmpty());
        }
    }
    @Test void durableBoundaryUsesFullSyncAndRefusesNormalOuterTransaction() throws Exception {
        try(var db=VillagerDatabase.open(folder.resolve("villagers.db"))) {
            db.writeDurable(c->{ try(var s=c.createStatement();var r=s.executeQuery("PRAGMA synchronous")) { assertTrue(r.next());assertEquals(2,r.getInt(1)); }});
            final int restored=db.read(c->{ try(var s=c.createStatement();var r=s.executeQuery("PRAGMA synchronous")) { r.next();return r.getInt(1); }});assertEquals(1,restored);
            assertThrows(IOException.class,()->db.write(c->db.writeDurable(ignored->fail("nested durable callback must not run"))));
        }
    }
}
