package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.villagers.*;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.*;
import java.time.Instant;
import java.util.*;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VillagerTestDatabase.class)
final class VillagerCarriedGoToRunnerTest {
    final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    final VillagerWorldFixture world=new VillagerWorldFixture();
    final VillagerResidentView view=VillagerResidentViews.view(world,10,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final VillagerRequestRegistry registry=new VillagerRequestRegistry(Logger.getLogger("test"));
    final UUID player=UUID.randomUUID();
    final VillagerVillageFeatureCatalog catalog=new VillagerVillageFeatureCatalog((kind,w,x,y,z)->new Location(w,x,y,z));
    final VillagerRequestRunner runner=new VillagerRequestRunner(registry,core.navigation,core.outcomes(),core.api().trades(),core.workOutcomes(),core.control,core.perception,
        new VillagerRequestPlaces(catalog,(kind,w,x,y,z)->new Location(w,x,y,z)),id->Optional.of(world.location(14,64,0)),id->true,Logger.getLogger("test"));
    VillagerCarriedBoatTasks tasks;
    VillagerCarriedBoatDispatch carried;
    void setup(VillagerDatabase db){
        world.floor(63,-40,80);var boats=new VillagerBoatTravel(core.navigation,actor->ApiResult.success(view.snapshot()),actor->Optional.of(view.resident()),key->false,Instant::now,v->true);
        boats.tick(VillagerResidentViews.capture(1,view),false);tasks=new VillagerCarriedBoatTasks(db);
        carried=new VillagerCarriedBoatDispatch(tasks,boats,core.navigation,Instant::now,id->registry.live(new VillagerRequestId(id)).isPresent());runner.carriedNavigation(carried);
    }
    VillagerRequestId accept(VillagerRequestAction action){return registry.accept(new VillagerResidentRequest(new PluginKey("epicai-minds"),view.actorId(),view.resident().identityId(),player,action,200),0).requestId();}
    @Test void actualGoToRunnerUsesThePersistedKeyAndSettlesOnlyTheOriginalRoot(VillagerDatabase db)throws Exception {
        setup(db);var id=accept(new VillagerRequestAction.GoTo(new VillagerRequestPlace.Home()));runner.tick(1,VillagerResidentViews.capture(1,view),Set.of(),Set.of());
        var task=tasks.get(id.value()).orElseThrow();var root=task.root().orElseThrow();assertEquals(task.request(),core.navigation.requests.get(root));
        core.navigation.arrive(root);runner.tick(2,VillagerResidentViews.capture(2,view),Set.of(),Set.of());
        assertEquals(VillagerRequestState.COMPLETED,registry.status(id).orElseThrow().state());assertEquals(VillagerCarriedBoatTasks.State.CLOSED,tasks.get(id.value()).orElseThrow().state());
    }
    @Test void existingSleepVetoRunsBeforeAnyCarriedTaskPermissionOrGoal(VillagerDatabase db)throws Exception {
        setup(db);var id=accept(new VillagerRequestAction.GoTo(new VillagerRequestPlace.Home()));
        var asleep=VillagerResidentViews.withPhase(view,VillagerDailyPhase.SLEEPING,false);runner.tick(1,VillagerResidentViews.capture(1,asleep),Set.of(),Set.of());
        assertEquals(VillagerRequestState.FAILED,registry.status(id).orElseThrow().state());assertTrue(tasks.all().isEmpty());assertTrue(core.navigation.submissions.isEmpty());
        assertTrue(core.navigation.vehicleGrantCalls.stream().noneMatch(c->c.grant().carried().isPresent()));
    }
    @Test void comeHereDoesNotSilentlyBecomeAnotherCarriedProducer(VillagerDatabase db)throws Exception {
        setup(db);accept(new VillagerRequestAction.ComeHere());runner.tick(1,VillagerResidentViews.capture(1,view),Set.of(),Set.of());
        assertTrue(core.navigation.submissions.getLast().submissionKey().isEmpty());assertTrue(tasks.all().isEmpty());
    }
}
