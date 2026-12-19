package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerCutShortOrders}: a cut-short order keeps its clock and is forgotten when taken again; a
 * rest shifts the clock; the held line is said once until the crafter is free; and a draining crafter is let go at its
 * step's timeout.
 */
final class VillagerCutShortOrdersTest {
    @Test
    void aCutShortOrderKeepsItsClockTheHeldLineIsSaidOnceAndADrainEnds() {
        final var core=new VillagerCoreApiFixture();
        final VillagerWorkOutcomes outcomes = core.workOutcomes();
        final VillagerCutShortOrders orders = new VillagerCutShortOrders(outcomes,VillagerCraftFixture.dispatch(core));
        final ActorId crafter = ActorId.random();
        final ActorId farmer = ActorId.random();
        orders.record(crafter, farmer, new ItemKey("minecraft:wooden_hoe"), 100L, List.of());
        orders.idled(50L);
        assertEquals(150L, orders.of(crafter).orElseThrow().progressTick(), "a rest moves the clock on");
        assertEquals(farmer, orders.take(crafter).orElseThrow().receiver());
        assertTrue(orders.of(crafter).isEmpty(), "taken again, it is forgotten");

        assertTrue(orders.sayHeldOnce(crafter));
        assertFalse(orders.sayHeldOnce(crafter), "said once");
        orders.free(crafter);
        assertTrue(orders.sayHeldOnce(crafter), "and again once it was free");

        final UUID craft = UUID.randomUUID();
        outcomes.watch(craft);
        orders.drainUntil(crafter, craft, 200L,false);
        assertTrue(orders.draining(crafter));
        final List<ActorId> completed = new ArrayList<>();
        orders.drain(199L, completed::add);
        assertTrue(orders.draining(crafter), "Core has not ended the craft and its time is not out");
        orders.drain(200L, completed::add);
        assertFalse(orders.draining(crafter), "let go at its step's timeout");
        assertTrue(completed.isEmpty(), "a craft with no end counts as no completed step");
    }
    @Test void actualCommittingCraftKeepsDrainingPastClockUntilCoreProvesItStopped() {
        final var core=new VillagerCoreApiFixture();final var dispatch=VillagerCraftFixture.dispatch(core);
        final var actor=ActorId.random();final var id=dispatch.submit(UUID.randomUUID(),UUID.randomUUID(),actor,"village",UUID.randomUUID(),
            "full logical test task",new ai.epic.core.api.inventory.RecipeKey("minecraft:oak_planks"),1,java.util.Optional.empty()).value().orElseThrow();
        core.inventory.committing=true;core.inventory.craftStates.put(id.value(),ai.epic.core.api.inventory.CraftState.COMMITTING);
        final var orders=new VillagerCutShortOrders(core.workOutcomes(),dispatch);orders.drainUntil(actor,id.value(),10,true);
        orders.drain(100,ignored->{});assertTrue(orders.draining(actor),"clock is not proof durable cancellation finished");
        core.inventory.committing=false;core.inventory.failCraft("cancelled");orders.drain(101,ignored->{});assertFalse(orders.draining(actor));
    }

}
