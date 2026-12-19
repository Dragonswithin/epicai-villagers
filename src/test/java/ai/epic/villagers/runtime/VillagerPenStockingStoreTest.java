package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.villagers.runtime.VillagerPenStockingStore.Family;
import ai.epic.villagers.runtime.VillagerPenStockingStore.Pending;
import ai.epic.villagers.runtime.VillagerPenStockingStore.Session;
import ai.epic.villagers.runtime.VillagerPenStockingStore.Stage;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.storage.VillagerWorldReset;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/** Metadata never supplies an animal/lead or authorizes replay of an uncertain interaction. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerPenStockingStoreTest {
    @TempDir Path folder;
    private final UUID world=UUID.randomUUID();
    private final UUID actor=UUID.randomUUID();
    private final UUID identity=UUID.randomUUID();
    private final UUID animal=UUID.randomUUID();

    private VillagerAnimalPenStore.Plan pen(final VillagerDatabase database, final UUID world, final int x, final boolean built) throws IOException {
        final var plan=new VillagerAnimalPenStore.Plan(UUID.randomUUID(),world+":10:64:20",world,"minecraft:sheep",
            new VillagerAnimalPenLayout.Site(x,64,40),"minecraft:oak_fence","minecraft:oak_fence_gate",built,Optional.empty());
        new VillagerAnimalPenStore(database).save(plan);
        return plan;
    }
    private Session session(final VillagerAnimalPenStore.Plan pen, final UUID actor, final UUID animal) {
        return new Session(pen.id(),pen.world(),pen.village(),actor,this.identity,animal,Stage.ATTACH,Optional.empty(),false,100L);
    }

    @Test
    void unresolvedAndAcceptedSubmissionsStayDistinctAcrossRestart(final VillagerDatabase database) throws IOException {
        final var pen=this.pen(database,this.world,30,true);
        final var store=new VillagerPenStockingStore(database);
        final var initial=this.session(pen,this.actor,this.animal);
        store.insert(initial);
        final var intent=new Pending(Family.CONTROL,UUID.randomUUID(),Optional.empty(),200L);
        final var preparing=initial.progress(Stage.ATTACH,Optional.of(intent),false);
        store.save(initial,preparing);
        assertEquals(List.of(preparing),new VillagerPenStockingStore(database).load(),"unknown Core id is still an unresolved physical intent");
        final var accepted=preparing.progress(Stage.ATTACH,Optional.of(intent.accepted(UUID.randomUUID())),false);
        store.save(preparing,accepted);
        final var review=accepted.progress(Stage.REVIEW,accepted.pending(),true);
        store.save(accepted,review);
        assertEquals(List.of(review),new VillagerPenStockingStore(database).load());
        assertTrue(review.pending().flatMap(Pending::request).isPresent(),"review retains exact evidence, not a refund or new attachment");
    }

    @Test
    void twoPensCannotClaimOneAnimalOrWorker(final VillagerDatabase database) throws IOException {
        final var one=this.pen(database,this.world,30,true);
        final var two=this.pen(database,this.world,50,true);
        final var store=new VillagerPenStockingStore(database);
        final var first=this.session(one,this.actor,this.animal);
        store.insert(first);
        assertThrows(IOException.class,()->store.insert(this.session(two,UUID.randomUUID(),this.animal)));
        assertThrows(IOException.class,()->store.insert(this.session(two,this.actor,UUID.randomUUID())));
        assertEquals(List.of(first),store.load());
    }

    @Test
    void incompleteOrDifferentWorldPenCannotAuthorizeStocking(final VillagerDatabase database) throws IOException {
        final var incomplete=this.pen(database,this.world,30,false);
        final var store=new VillagerPenStockingStore(database);
        assertThrows(IOException.class,()->store.insert(this.session(incomplete,this.actor,this.animal)));
        final var complete=this.pen(database,this.world,50,true);
        final var wrong=new Session(complete.id(),UUID.randomUUID(),complete.village(),this.actor,this.identity,this.animal,
            Stage.ATTACH,Optional.empty(),false,100L);
        assertThrows(IOException.class,()->store.insert(wrong));
        assertTrue(store.load().isEmpty());
    }

    @Test
    void staleCallbacksAndNewCharactersCannotRewriteAnExistingPhysicalIntent(final VillagerDatabase database) throws IOException {
        final var store=new VillagerPenStockingStore(database);
        final var initial=this.session(this.pen(database,this.world,30,true),this.actor,this.animal);
        store.insert(initial);
        final var next=initial.progress(Stage.OPEN_GATE,Optional.empty(),false);
        store.save(initial,next);
        assertThrows(IOException.class,()->store.save(initial,initial.progress(Stage.ENTER,Optional.empty(),false)));
        assertThrows(IOException.class,()->store.delete(initial));
        final var replacement=new Session(next.pen(),next.world(),next.village(),next.actor(),UUID.randomUUID(),next.animal(),
            next.stage(),next.pending(),next.stopping(),next.startedMillis());
        assertThrows(IOException.class,()->store.save(next,replacement));
        assertEquals(List.of(next),store.load());
    }

    @Test
    void failedMetadataCommitPreservesThePreviousIntentForExactRetry(final VillagerDatabase database) throws IOException {
        final var store=new VillagerPenStockingStore(database);
        final var initial=this.session(this.pen(database,this.world,30,true),this.actor,this.animal);
        store.insert(initial);
        final var accepted=initial.progress(Stage.ATTACH,Optional.of(new Pending(Family.CONTROL,UUID.randomUUID(),Optional.of(UUID.randomUUID()),200L)),false);
        database.write(connection->{try(var sql=connection.createStatement()) {
            sql.execute("CREATE TRIGGER reject_stocking BEFORE UPDATE ON pen_stocking BEGIN SELECT RAISE(ABORT,'fixture'); END");
        }});
        assertThrows(IOException.class,()->store.save(initial,accepted));
        assertEquals(List.of(initial),store.load());
        database.write(connection->{try(var sql=connection.createStatement()) { sql.execute("DROP TRIGGER reject_stocking"); }});
        store.save(initial,accepted);
        assertEquals(List.of(accepted),store.load());
        store.delete(accepted);
        assertTrue(store.load().isEmpty());
    }

    @Test
    void automaticWorldReplacementDropsOnlyItsStockingIntents(final VillagerDatabase database) throws IOException {
        final var store=new VillagerPenStockingStore(database);
        store.insert(this.session(this.pen(database,this.world,30,true),this.actor,this.animal));
        final var other=this.session(this.pen(database,UUID.randomUUID(),30,true),UUID.randomUUID(),UUID.randomUUID());
        store.insert(other);
        VillagerWorldReset.run(database,this.folder,held->Set.of(this.world),Logger.getLogger("test"));
        assertEquals(List.of(other),store.load());
    }
}
