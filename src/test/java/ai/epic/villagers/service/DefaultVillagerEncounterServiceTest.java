package ai.epic.villagers.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerDeal;
import ai.epic.villagers.api.VillagerDealId;
import ai.epic.villagers.api.VillagerDealOutcome;
import ai.epic.villagers.api.VillagerEncounter;
import ai.epic.villagers.api.VillagerEncounterCause;
import ai.epic.villagers.api.VillagerEncounterEvent;
import ai.epic.villagers.api.VillagerEncounterEventKind;
import ai.epic.villagers.api.VillagerEncounterId;
import ai.epic.villagers.api.VillagerEncounterParty;
import ai.epic.villagers.api.VillagerEncounterService;
import ai.epic.villagers.api.VillagerEventSubscription;
import ai.epic.villagers.runtime.VillagerEngagementRegistry;
import ai.epic.villagers.runtime.VillagerResidentEncounters;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link DefaultVillagerEncounterService}: calls off the server thread or before the
 * runtime runs are refused, only EpicAI-Minds may extend and only within range, an unknown encounter
 * is {@code NOT_FOUND}, and every event the runtime reports is replayed in order and delivered to
 * listeners, a failing listener not stopping the others; and each character's last final deals are
 * kept newest first, an agreed deal only once it is final.
 */
final class DefaultVillagerEncounterServiceTest {
    private final VillagerResidentEncounters runtime = new VillagerResidentEncounters(
        new VillagerEngagementRegistry(), actorId -> 0.5D, view -> Optional.empty(), (village, point) -> false, point -> false,
        () -> 0.0D, Logger.getLogger("test"));
    private boolean serverThread = true;
    private Optional<VillagerResidentEncounters> host = Optional.of(this.runtime);
    private final DefaultVillagerEncounterService service = new DefaultVillagerEncounterService(
        () -> this.host, () -> 50L, () -> Instant.EPOCH, () -> this.serverThread, Logger.getLogger("test"));

    @Test
    void playerMembershipRequiresMindsTheServerThreadBoundedTicksAndTheOriginalEncounter() {
        final var minds = VillagerEncounterService.HOLDER;
        final var id = VillagerEncounterId.random();
        final var player = UUID.randomUUID();
        final var actor = new ActorId(UUID.randomUUID());
        final var unknown = UUID.randomUUID();
        assertEquals(ApiOutcome.UNAUTHORIZED, this.service.join(new PluginKey("other-plugin"), id, actor, player, 100).outcome());
        assertEquals(ApiOutcome.INVALID, this.service.join(minds, id, actor, player, 0).outcome());
        assertEquals(ApiOutcome.INVALID, this.service.renewJoin(minds, unknown, player, 36001).outcome());
        assertEquals(ApiOutcome.NOT_FOUND, this.service.join(minds, id, actor, player, 100).outcome());
        assertEquals(ApiOutcome.NOT_FOUND, this.service.joinStatus(minds, unknown, player).outcome());
        assertEquals(ApiOutcome.NOT_FOUND, this.service.leaveJoin(minds, unknown, player).outcome());
        this.host = Optional.empty();
        assertEquals("villagers_runtime_not_started", this.service.joinStatus(minds, unknown, player).code());
        this.serverThread = false;
        assertEquals("server_thread_required", this.service.leaveJoin(minds, unknown, player).code());
    }

    @Test
    void refusesOffThreadBeforeTheRuntimeAndOutsideTheHolderOrRange() {
        assertTrue(this.service.current().value().orElseThrow().isEmpty());
        final VillagerEncounterId unknown = VillagerEncounterId.random();
        assertEquals("encounter_not_found", this.service.get(unknown).code());
        assertEquals("encounter_not_found", this.service.extend(VillagerEncounterService.HOLDER, unknown, 100).code());
        assertEquals(ApiOutcome.UNAUTHORIZED, this.service.extend(new PluginKey("other-plugin"), unknown, 100).outcome());
        assertEquals("extension_out_of_range", this.service.extend(VillagerEncounterService.HOLDER, unknown, 0).code());
        assertEquals("extension_out_of_range",
            this.service.extend(VillagerEncounterService.HOLDER, unknown, VillagerEncounterService.MAX_ENCOUNTER_TICKS + 1).code());
        this.host = Optional.empty();
        assertEquals("villagers_runtime_not_started", this.service.current().code());
        this.serverThread = false;
        assertEquals("server_thread_required", this.service.current().code());
        assertEquals("server_thread_required", this.service.extend(VillagerEncounterService.HOLDER, unknown, 100).code());
    }

    @Test
    void replaysAndDeliversEventsPastAFailingListener() {
        final List<VillagerEncounterEvent> heard = new ArrayList<>();
        this.service.subscribe(event -> {
            throw new IllegalStateException("listener failure");
        });
        final VillagerEventSubscription subscription = this.service.subscribe(heard::add);
        final VillagerEncounter encounter = new VillagerEncounter(VillagerEncounterId.random(), "village-a",
            new VillagerEncounterParty(new ActorId(UUID.randomUUID()), UUID.randomUUID()),
            new VillagerEncounterParty(new ActorId(UUID.randomUUID()), UUID.randomUUID()),
            VillagerEncounterCause.PASSING, 40L, 200L);
        this.service.encounter(VillagerEncounterEventKind.STARTED, encounter, Optional.empty());
        this.service.encounter(VillagerEncounterEventKind.ENDED, encounter, Optional.of(VillagerEncounterService.END_EXPIRED));
        assertEquals(2, heard.size());
        assertEquals(Optional.of("expired"), heard.getLast().endReason());
        assertEquals(List.of(2L), this.service.recent(1L, 10).stream().map(VillagerEncounterEvent::sequence).toList());
        subscription.close();
        this.service.encounter(VillagerEncounterEventKind.STARTED, encounter, Optional.empty());
        assertEquals(2, heard.size());
        assertEquals(3, this.service.recent(0L, 10).size());
        assertEquals(150L, encounter.ticksLeft(50L));
    }

    @Test
    void keepsEachCharactersLastFinalDealsNewestFirst() {
        final VillagerEncounterParty seller = new VillagerEncounterParty(new ActorId(UUID.randomUUID()), UUID.randomUUID());
        final VillagerEncounterParty buyer = new VillagerEncounterParty(new ActorId(UUID.randomUUID()), UUID.randomUUID());
        final VillagerEncounter encounter = new VillagerEncounter(VillagerEncounterId.random(), "village-a", seller, buyer,
            VillagerEncounterCause.TRADE, 40L, 200L);
        final List<ExchangeLine> bread = List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 4));
        final List<ExchangeLine> stone = List.of(new ExchangeLine(new ItemKey("minecraft:cobblestone"), 6));
        final VillagerDeal agreed = new VillagerDeal(VillagerDealId.random(), "village-a", encounter.encounterId(), seller, buyer,
            bread, stone, VillagerDealOutcome.AGREED, "agreed", 3, 4, 7, 45L, Optional.empty());
        this.service.encounter(VillagerEncounterEventKind.DEAL, encounter.withDeal(agreed), Optional.empty());
        assertTrue(this.service.deals(seller.identityId()).value().orElseThrow().isEmpty(), "an agreed deal is not final");

        final VillagerDeal struck = agreed.ended(VillagerDealOutcome.STRUCK, "struck", 50L);
        this.service.encounter(VillagerEncounterEventKind.DEAL, encounter.withDeal(struck), Optional.empty());
        assertEquals(List.of(struck), this.service.deals(seller.identityId()).value().orElseThrow());
        assertEquals(List.of(struck), this.service.deals(buyer.identityId()).value().orElseThrow());
        assertEquals(Optional.of(struck), this.service.recent(0L, 10).getLast().encounter().deal());

        for (int index = 0; index < VillagerEncounterService.DEAL_HISTORY; index++) {
            this.service.encounter(VillagerEncounterEventKind.DEAL, encounter.withDeal(new VillagerDeal(
                VillagerDealId.random(), "village-a", encounter.encounterId(), seller, buyer, bread, List.of(),
                VillagerDealOutcome.NO_DEAL, "price_too_low", 1, 3, 0, 60L + index, Optional.of(60L + index))), Optional.empty());
        }
        final List<VillagerDeal> kept = this.service.deals(buyer.identityId()).value().orElseThrow();
        assertEquals(VillagerEncounterService.DEAL_HISTORY, kept.size());
        assertEquals(60L + VillagerEncounterService.DEAL_HISTORY - 1, kept.getFirst().decidedTick());
        assertTrue(kept.stream().noneMatch(struck::equals), "the oldest falls out");
        assertTrue(this.service.deals(UUID.randomUUID()).value().orElseThrow().isEmpty());
        assertEquals("identity_required", this.service.deals(null).code());
        this.serverThread = false;
        assertEquals("server_thread_required", this.service.deals(buyer.identityId()).code());
    }
}
