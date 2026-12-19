package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Real V journal/debt controls; native source/return facts are not fabricated as public Core receipts. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerPlayerHandoverCapsTest {
    static final ItemKey EMERALD=new ItemKey("minecraft:emerald"),DIRT=new ItemKey("minecraft:dirt");
    final Instant now=Instant.parse("2026-11-17T22:00:00Z");
    final UUID actorBody=UUID.randomUUID(),world=UUID.randomUUID(),character=UUID.randomUUID(),player=UUID.randomUUID();
    final ActorId actor=ActorId.random();
    final String stage="merchant_result";
    final VillagerResidentRequest request=new VillagerResidentRequest(VillagerDispositionService.HOLDER,actor,character,player,
        new VillagerRequestAction.Trade(List.of(new ExchangeLine(new ItemKey("minecraft:bread"),13)),List.of(new ExchangeLine(EMERALD,1))),100);
    VillagerPlayerItemAuthority authority;
    VillagerPlayerItemResults operations;
    VillagerPlayerItemAuthority.Intent original;
    VillagerPlayerHandoverCaps caps;
    void fixture(VillagerDatabase db)throws Exception {
        this.authority=new VillagerPlayerItemAuthority(db,()->now);this.operations=new VillagerPlayerItemResults(db);
        this.original=new VillagerPlayerItemAuthority.Intent(UUID.randomUUID(),request.holder(),actor,character,actorBody,world,"minecraft:overworld",player,
            VillagerPlayerItemAuthority.Act.MERCHANT_RESULT,now.plusSeconds(30),VillagerMerchantTerms.encode(request));
        assertTrue(authority.prepare(original));assertTrue(authority.decide(original,new VillagerPlayerItemAuthority.Evidence(original.act(),player,UUID.randomUUID()),true).orElseThrow().movementAuthorized());
        assertTrue(operations.begin(original,VillagerPlayerItemResults.operationId(original.offer(),stage),stage,
            VillagerRequestPolicy.residentGives(request.action()),VillagerRequestPolicy.playerGives(request.action())));
        this.caps=new VillagerPlayerHandoverCaps(db,authority,operations);
    }
    VillagerRequestId requestId(){return new VillagerRequestId(original.offer());}
    VillagerObligations ledger(VillagerDatabase db){var ledger=new VillagerObligations(new VillagerObligationStore(db),()->1000L,Logger.getLogger("handover-test"));ledger.uiRecovery(caps);return ledger;}

    @Test void retainedInputAndActorOwnEmeraldCannotCreateTwoPlayerCredits(VillagerDatabase db)throws Exception {
        fixture(db);assertTrue(caps.reserve(original.offer(),stage));var ledger=ledger(db);
        var operation=VillagerPlayerItemResults.operationId(original.offer(),stage);
        ledger.receiving(operation,requestId(),character,player,List.of(new VillagerObligations.Line(EMERALD,1,VillagerObligationStore.Purpose.PRICE)));
        var actorReads=new AtomicInteger();
        // Core's causal premise: debit threw BEFORE effect and original input1 remains owned by player.
        // Given that actual retained input is returned, V must add NO debt from the actor's unrelated1.
        ledger.settled(operation,VillagerObligations.Settled.REVIEW,identity->{actorReads.incrementAndGet();return Optional.of(Map.of(EMERALD,1));});
        assertEquals(0,actorReads.get());assertEquals(Map.of(),ledger.owedTo(character,Optional.of(player)));
        assertEquals(VillagerObligationStore.State.PENDING_IN,ledger.rows().getFirst().state());
        int actualRetainedInputReturn=1;assertEquals(1,actualRetainedInputReturn+ledger.owedTo(character,Optional.of(player)).getOrDefault(EMERALD,0));
        assertFalse(caps.allowsAdjustment(requestId(),EMERALD,1));
    }
    @Test void knownLegacyNonUiReviewStillLeansToPlayerWithinItsOriginalCap(VillagerDatabase db)throws Exception {
        fixture(db);var ledger=ledger(db);var legacy=VillagerRequestId.random();var exchange=new ai.epic.core.api.trade.ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(exchange,legacy,character,player,List.of(new VillagerObligations.Line(EMERALD,1,VillagerObligationStore.Purpose.PRICE)));
        ledger.settled(exchange,VillagerObligations.Settled.REVIEW,identity->Optional.of(Map.of(EMERALD,100)));
        assertEquals(Map.of(EMERALD,1),ledger.owedTo(character,Optional.of(player)),"actual legacy behavior and original cap are unchanged");
    }
    @Test void lostReservationAckRestartAndReplayedClaimsKeepOneOriginalBudget(VillagerDatabase db)throws Exception {
        fixture(db);assertTrue(caps.reserve(original.offer(),stage));var first=caps.reservations(original.offer());
        assertEquals(1,first.size());assertEquals(1,first.getFirst().maximum());assertEquals(1,first.getFirst().returnReserved());
        assertTrue(caps.reserve(original.offer(),stage));assertEquals(first,caps.reservations(original.offer()));
        var operation=VillagerPlayerItemResults.operationId(original.offer(),stage);
        ledger(db).receiving(operation,requestId(),character,player,List.of(new VillagerObligations.Line(EMERALD,1,VillagerObligationStore.Purpose.PRICE)));
        var restartedAuthority=new VillagerPlayerItemAuthority(db,()->now);
        assertEquals(VillagerPlayerItemAuthority.State.REVIEW_REQUIRED,restartedAuthority.get(original.offer()).orElseThrow().state());
        var restarted=new VillagerPlayerHandoverCaps(db,restartedAuthority,new VillagerPlayerItemResults(db));
        assertTrue(restarted.reserve(original.offer(),stage));assertEquals(first,restarted.reservations(original.offer()));
        assertFalse(restarted.allowsAdjustment(requestId(),EMERALD,1));assertFalse(restarted.allowsLegacyReview(requestId()));
        caps=restarted;var restartedDebt=ledger(db);
        restartedDebt.settled(operation,VillagerObligations.Settled.REVIEW,identity->{fail("Reloaded UI debt must not read actor stock");return Optional.empty();});
        assertEquals(Map.of(),restartedDebt.owedTo(character,Optional.of(player)));
        assertEquals(VillagerObligationStore.State.PENDING_IN,restartedDebt.rows().getFirst().state());
    }
    @Test void staleConcurrentOwnersAndNewStageNonceCannotDuplicateReservation(VillagerDatabase db)throws Exception {
        fixture(db);var second=new VillagerPlayerHandoverCaps(db,authority,operations);
        assertTrue(caps.reserve(original.offer(),stage));assertTrue(second.reserve(original.offer(),stage));
        assertEquals(caps.reservations(original.offer()),second.reservations(original.offer()));
        String nonceStage="different_stage";
        assertTrue(operations.begin(original,VillagerPlayerItemResults.operationId(original.offer(),nonceStage),nonceStage,
            VillagerRequestPolicy.residentGives(request.action()),VillagerRequestPolicy.playerGives(request.action())));
        assertFalse(second.reserve(original.offer(),nonceStage));
        assertEquals(1,caps.reservations(original.offer()).getFirst().maximum());
        assertFalse(caps.allowsAdjustment(requestId(),EMERALD,1));assertFalse(second.allowsAdjustment(requestId(),EMERALD,1));
    }
    @Test void failedReservationWriteStillBlocksLegacyReviewAndNeverInventsFreeCapacity(VillagerDatabase db)throws Exception {
        fixture(db);db.writeDurable(c->{try(var s=c.createStatement()){s.execute("CREATE TRIGGER reject_cap BEFORE INSERT ON player_handover_reservations BEGIN SELECT RAISE(ABORT,'cap write fault'); END");}});
        assertFalse(caps.reserve(original.offer(),stage));assertFalse(caps.allowsLegacyReview(requestId()));assertFalse(caps.allowsAdjustment(requestId(),EMERALD,1));
        var restarted=new VillagerPlayerHandoverCaps(db,new VillagerPlayerItemAuthority(db,()->now),new VillagerPlayerItemResults(db));
        assertFalse(restarted.allowsLegacyReview(requestId()));
        db.writeDurable(c->{try(var s=c.createStatement()){s.execute("DROP TRIGGER reject_cap");}});
        assertTrue(restarted.reserve(original.offer(),stage));assertEquals(1,restarted.reservations(original.offer()).size());
    }
    @Test void secondInputWriteFailureRollsBackWholeOriginalBill(VillagerDatabase db)throws Exception {
        var two=new VillagerResidentRequest(request.holder(),actor,character,player,new VillagerRequestAction.Trade(
            VillagerRequestPolicy.residentGives(request.action()),List.of(new ExchangeLine(DIRT,2),new ExchangeLine(EMERALD,1))),100);
        authority=new VillagerPlayerItemAuthority(db,()->now);operations=new VillagerPlayerItemResults(db);
        original=new VillagerPlayerItemAuthority.Intent(UUID.randomUUID(),two.holder(),actor,character,actorBody,world,"minecraft:overworld",player,
            VillagerPlayerItemAuthority.Act.MERCHANT_RESULT,now.plusSeconds(30),VillagerMerchantTerms.encode(two));
        assertTrue(authority.prepare(original));
        assertTrue(authority.decide(original,new VillagerPlayerItemAuthority.Evidence(original.act(),player,UUID.randomUUID()),true).orElseThrow().movementAuthorized());
        assertTrue(operations.begin(original,VillagerPlayerItemResults.operationId(original.offer(),stage),stage,
            VillagerRequestPolicy.residentGives(two.action()),VillagerRequestPolicy.playerGives(two.action())));
        caps=new VillagerPlayerHandoverCaps(db,authority,operations);
        db.writeDurable(c->{try(var s=c.createStatement()){s.execute("CREATE TRIGGER reject_second_cap BEFORE INSERT ON player_handover_reservations WHEN NEW.item='minecraft:emerald' BEGIN SELECT RAISE(ABORT,'second input fault'); END");}});
        assertFalse(caps.reserve(original.offer(),stage));
        assertEquals(0,db.read(c->{try(var s=c.createStatement();var rows=s.executeQuery("SELECT COUNT(*) FROM player_handover_reservations")){return rows.getInt(1);}}).intValue());
        assertFalse(caps.allowsLegacyReview(requestId()));assertFalse(caps.allowsAdjustment(requestId(),DIRT,1));
        db.writeDurable(c->{try(var s=c.createStatement()){s.execute("DROP TRIGGER reject_second_cap");}});
        assertTrue(caps.reserve(original.offer(),stage));assertEquals(2,caps.reservations(original.offer()).size());
        var reloaded=new VillagerPlayerHandoverCaps(db,new VillagerPlayerItemAuthority(db,()->now),new VillagerPlayerItemResults(db));
        assertEquals(new HashSet<>(caps.reservations(original.offer())),new HashSet<>(reloaded.reservations(original.offer())));
    }
    @Test void missingOriginalOperationOrChangedPriceCannotMintRecoveryBudget(VillagerDatabase db)throws Exception {
        fixture(db);assertFalse(caps.reserve(original.offer(),"never_recorded"));
        String wrongStage="changed_price";
        assertTrue(operations.begin(original,VillagerPlayerItemResults.operationId(original.offer(),wrongStage),wrongStage,
            VillagerRequestPolicy.residentGives(request.action()),List.of(new ExchangeLine(EMERALD,2))));
        assertFalse(caps.reserve(original.offer(),wrongStage));assertFalse(caps.allowsAdjustment(requestId(),EMERALD,1));
    }
    @Test void giftCloseNeverUsesTakeTermsAndChatCostNeverMasqueradesAsGift(VillagerDatabase db)throws Exception {
        fixture(db);
        // Use distinct character so the actual-act kernel's existing unresolved-character guard remains real.
        UUID other=UUID.randomUUID();var take=new VillagerResidentRequest(request.holder(),actor,other,player,new VillagerRequestAction.Take(List.of(new ExchangeLine(EMERALD,1))),100);
        var gift=new VillagerPlayerItemAuthority.Intent(UUID.randomUUID(),request.holder(),actor,other,actorBody,world,"minecraft:overworld",player,
            VillagerPlayerItemAuthority.Act.GIFT_CLOSE,now.plusSeconds(30),VillagerPlayerWorkTerms.encode(new VillagerPlayerWorkTerms.Work(take,List.of())));
        assertTrue(authority.prepare(gift));assertTrue(authority.decide(gift,new VillagerPlayerItemAuthority.Evidence(gift.act(),player,UUID.randomUUID()),true).orElseThrow().movementAuthorized());
        assertFalse(caps.reserve(gift.offer(),stage));assertFalse(caps.allowsLegacyReview(new VillagerRequestId(gift.offer())));
        UUID third=UUID.randomUUID();var chat=new VillagerPlayerItemAuthority.Intent(UUID.randomUUID(),request.holder(),actor,third,actorBody,world,"minecraft:overworld",player,
            VillagerPlayerItemAuthority.Act.CHAT_APPROVAL,now.plusSeconds(30),gift.exactTerms());
        assertTrue(authority.prepare(chat));assertFalse(caps.reserve(chat.offer(),stage));assertTrue(caps.allowsLegacyReview(new VillagerRequestId(chat.offer())));
    }
    @Test void corruptedOrPartialReservationNeverBecomesAdjustmentAuthority(VillagerDatabase db)throws Exception {
        fixture(db);assertTrue(caps.reserve(original.offer(),stage));
        db.writeDurable(c->{try(var s=c.createStatement()){s.execute("UPDATE player_handover_reservations SET return_reserved=0");}});
        var corrupt=new VillagerPlayerHandoverCaps(db,new VillagerPlayerItemAuthority(db,()->now),new VillagerPlayerItemResults(db));
        assertFalse(corrupt.allowsAdjustment(requestId(),EMERALD,1));assertFalse(corrupt.allowsLegacyReview(requestId()));
        assertFalse(corrupt.allowsLegacyReview(VillagerRequestId.random()),"unknown authority cannot silently be classified as legacy");
    }
}
