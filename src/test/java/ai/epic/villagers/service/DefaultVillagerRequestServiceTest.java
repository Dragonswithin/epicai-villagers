package ai.epic.villagers.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerEventSubscription;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerRequestState;
import ai.epic.villagers.api.VillagerRequestStatus;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.runtime.VillagerRequestRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link DefaultVillagerRequestService}: calls off the server thread and before the
 * runtime runs are refused with their codes, quotes and price lists are for Minds and need a line,
 * status reads and subscriptions go to the registry, and
 * a closed subscription hears no more ends.
 */
final class DefaultVillagerRequestServiceTest {
    private static final PluginKey MINDS = new PluginKey("epicai-minds");

    private final VillagerRequestRegistry registry = new VillagerRequestRegistry(Logger.getLogger("test"));

    @Test
    void refusesOffThreadAndBeforeTheRuntimeRuns() {
        final VillagerResidentRequest request = new VillagerResidentRequest(
            MINDS, ActorId.random(), UUID.randomUUID(), UUID.randomUUID(), new VillagerRequestAction.Stay(), 20);
        final DefaultVillagerRequestService offThread = new DefaultVillagerRequestService(this.registry, Optional::empty, () -> false);
        assertEquals("server_thread_required", offThread.submit(request).code());
        assertEquals("server_thread_required", offThread.status(VillagerRequestId.random()).code());

        final DefaultVillagerRequestService stopped = new DefaultVillagerRequestService(this.registry, Optional::empty, () -> true);
        assertEquals("villagers_runtime_not_started", stopped.submit(request).code());
        assertEquals("villagers_runtime_not_started", stopped.offer(MINDS, ActorId.random(), UUID.randomUUID()).code());
        assertEquals(ApiOutcome.INVALID, stopped.submit(null).outcome());
        assertEquals(ApiOutcome.INVALID, stopped.cancel(null, VillagerRequestId.random()).outcome());
        assertEquals("request_not_found", stopped.status(VillagerRequestId.random()).code());
    }

    @Test
    void playerApprovalMethodsUseActualThreadHolderAndRuntimeBoundary() {
        var actor=ActorId.random();var player=UUID.randomUUID();var offer=UUID.randomUUID();
        var request=new VillagerResidentRequest(MINDS,actor,UUID.randomUUID(),player,
            new VillagerRequestAction.Take(List.of(new ExchangeLine(new ItemKey("minecraft:emerald"),1))),100);
        var off=new DefaultVillagerRequestService(registry,Optional::empty,()->false);
        assertEquals("server_thread_required",off.prepareApproval(request).code());
        assertEquals("server_thread_required",off.decideApproval(MINDS,offer,player,ai.epic.villagers.api.VillagerPlayerDecision.AGREE).code());
        assertEquals("server_thread_required",off.approval(MINDS,offer,player).code());
        var stopped=new DefaultVillagerRequestService(registry,Optional::empty,()->true);
        assertEquals("villagers_runtime_not_started",stopped.prepareApproval(request).code());
        assertEquals("holder_not_allowed",stopped.approval(new PluginKey("other"),offer,player).code());
        assertEquals(ApiOutcome.INVALID,stopped.decideApproval(MINDS,offer,player,null).outcome());
    }

    @Test
    void quotesAndPricesAreForMindsWithLinesAndShareTheGate() {
        final ItemKey emerald = new ItemKey("minecraft:emerald");
        final List<ExchangeLine> one = List.of(new ExchangeLine(emerald, 1));
        final ActorId actor = ActorId.random();
        final UUID player = UUID.randomUUID();
        final DefaultVillagerRequestService offThread = new DefaultVillagerRequestService(this.registry, Optional::empty, () -> false);
        assertEquals("server_thread_required", offThread.quote(MINDS, actor, player, one, List.of()).code());
        assertEquals("server_thread_required", offThread.prices(MINDS, actor, player, emerald).code());

        final DefaultVillagerRequestService stopped = new DefaultVillagerRequestService(this.registry, Optional::empty, () -> true);
        assertEquals("quote_lines_required", stopped.quote(MINDS, actor, player, List.of(), List.of()).code());
        assertEquals(ApiOutcome.INVALID, stopped.quote(MINDS, actor, player, null, one).outcome());
        assertEquals(ApiOutcome.INVALID, stopped.prices(MINDS, actor, player, null).outcome());
        final PluginKey other = new PluginKey("other-plugin");
        assertEquals("holder_not_allowed", stopped.quote(other, actor, player, one, List.of()).code());
        assertEquals("holder_not_allowed", stopped.prices(other, actor, player, emerald).code());
        assertEquals("villagers_runtime_not_started", stopped.quote(MINDS, actor, player, one, List.of()).code());
        assertEquals("villagers_runtime_not_started", stopped.prices(MINDS, actor, player, emerald).code());
    }

    @Test
    void nativeGiftOpenAndAvailabilityRequireTheOriginalHolderAndServerThread() {
        var actor = ActorId.random();
        var player = UUID.randomUUID();
        var character = UUID.randomUUID();
        var stopped = new DefaultVillagerRequestService(this.registry, Optional::empty, () -> true);
        var worker = new DefaultVillagerRequestService(this.registry, Optional::empty, () -> false);
        assertEquals("server_thread_required", worker.giftAvailable(MINDS, actor, character, player).code());
        assertEquals("server_thread_required", worker.openGift(MINDS, actor, character, player).toCompletableFuture().join().code());
        assertEquals("holder_not_allowed", stopped.giftAvailable(new PluginKey("other"), actor, character, player).code());
        assertEquals("holder_not_allowed", stopped.openGift(new PluginKey("other"), actor, character, player).toCompletableFuture().join().code());
        assertEquals("villagers_runtime_not_started", stopped.openGift(MINDS, actor, character, player).toCompletableFuture().join().code());
        assertEquals("gift_parties_required", stopped.giftAvailable(MINDS, actor, null, player).code());
    }

    @Test
    void statusAndSubscriptionsReadTheRegistry() {
        final DefaultVillagerRequestService service = new DefaultVillagerRequestService(this.registry, Optional::empty, () -> true);
        final List<VillagerRequestStatus> heard = new ArrayList<>();
        final VillagerEventSubscription subscription = service.subscribe(heard::add);
        final VillagerRequestStatus first = this.registry.accept(new VillagerResidentRequest(
            MINDS, ActorId.random(), UUID.randomUUID(), UUID.randomUUID(), new VillagerRequestAction.Stay(), 20), 1L);

        assertEquals(VillagerRequestState.ACCEPTED, service.status(first.requestId()).value().orElseThrow().state());
        this.registry.end(first.requestId(), VillagerRequestState.EXPIRED, "expired", 21L);
        assertEquals(1, heard.size());
        assertEquals(21L, heard.getFirst().endedTick().orElseThrow());

        subscription.close();
        final VillagerRequestStatus second = this.registry.accept(new VillagerResidentRequest(
            MINDS, ActorId.random(), UUID.randomUUID(), UUID.randomUUID(), new VillagerRequestAction.Stay(), 20), 1L);
        this.registry.end(second.requestId(), VillagerRequestState.CANCELLED, "cancelled", 2L);
        assertEquals(1, heard.size());
    }
}
