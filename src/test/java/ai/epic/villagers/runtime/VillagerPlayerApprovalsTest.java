package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.*;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.PickupReceipt;
import ai.epic.core.api.inventory.PickupRequest;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PlayerDropPickup;
import java.lang.reflect.Proxy;
import java.util.concurrent.CompletableFuture;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.VillagerDatabase;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Checks actual producer and SQL failures, including the separation of chat decisions from native window acts. */
final class VillagerPlayerApprovalsTest {
    @TempDir Path directory;
    final AtomicReference<Instant> now=new AtomicReference<>(Instant.parse("2026-11-17T20:00:00Z"));
    final UUID player=UUID.randomUUID(),character=UUID.randomUUID(),world=UUID.randomUUID();
    UUID body=UUID.randomUUID();
    List<WorldPosition> targets=List.of();
    final ActorId actor=ActorId.random();
    final PluginKey holder=VillagerDispositionService.HOLDER;
    final VillagerRequestRegistry registry=new VillagerRequestRegistry(Logger.getLogger("approval-test"));
    VillagerDatabase database;
    VillagerPlayerApprovals owner;
    final Map<UUID,VillagerAcceptedGiftReceipt> deeds = new HashMap<>();
    boolean refuses,missingItems,loseAcceptReply;
    int accepted,privateReads,rejudges;
    Fixture fixture() throws Exception {
        database=VillagerDatabase.open(directory.resolve("state.db"));
        createOwner();return new Fixture();
    }
    void createOwner() {
        owner=new VillagerPlayerApprovals(database,registry,request->{rejudges++;
            if(refuses){return ApiResult.failure(ApiOutcome.CONFLICT,"village_alarmed","Actual owner policy refusal.");}
            return ApiResult.success(new VillagerPlayerApprovals.Context(new VillagerPlayerWorkTerms.Work(request,targets),body,world,"minecraft:overworld"));
        },request->{privateReads++;return missingItems?Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.CONFLICT,"player_lacks_items","The exact requested cost is not carried.")):Optional.empty();},
        intent->intent.body().equals(body)&&intent.world().equals(world),(request,intent)->{
            accepted++;
            if(loseAcceptReply){throw new IllegalStateException("lost acceptance reply");}
            var status=new VillagerRequestStatus(new VillagerRequestId(intent.offer()),holder,actor,character,player,request.action().kind(),
                VillagerRequestState.ACCEPTED,"accepted",Optional.empty(),10,110,OptionalLong.empty());
            if(!owner.accepted(intent,status)){return ApiResult.failure(ApiOutcome.UNAVAILABLE,"approval_result_unavailable","No retained result.");}
            registry.accept(request,10,new VillagerRequestId(intent.offer()),intent);return ApiResult.accepted(new VillagerRequestId(intent.offer()));
        },now::get);
        owner.giftHistory(receipt -> {
            var previous = deeds.putIfAbsent(receipt.operationId(), receipt);
            if (previous != null) assertEquals(previous,receipt);
        });
    }
    class Fixture {
        VillagerResidentRequest request(){return new VillagerResidentRequest(holder,actor,character,player,
            new VillagerRequestAction.Take(List.of(new ExchangeLine(new ItemKey("minecraft:emerald"),3))),100);}
        VillagerPlayerOffer offer(){return owner.prepare(request()).value().orElseThrow();}
        VillagerPlayerApproval agree(UUID id){return owner.decide(holder,id,player,VillagerPlayerDecision.AGREE).value().orElseThrow();}
        VillagerPlayerApproval read(UUID id){return owner.status(holder,id,player).value().orElseThrow();}
    }
    void trigger(String sql)throws Exception {database.writeDurable(connection->{try(var statement=connection.createStatement()){statement.execute(sql);}});}
    @Test void originalRequestAndExpiryAreBoundAndSameOfferReplaysWithoutWork()throws Exception {
        var f=fixture();var offer=f.offer();assertEquals(f.request(),offer.request());assertEquals(now.get().plusSeconds(60),offer.expiresAt());assertEquals(0,privateReads);
        var approved=f.agree(offer.offerId());assertEquals(VillagerPlayerApproval.State.SUBMITTED,approved.state());assertEquals(offer.offerId(),approved.requestId().orElseThrow().value());
        assertEquals(approved,f.agree(offer.offerId()));assertEquals(approved,f.read(offer.offerId()));assertEquals(1,accepted);assertEquals(1,privateReads);assertEquals(2,rejudges);
        assertEquals(ApiOutcome.UNAUTHORIZED,owner.decide(holder,offer.offerId(),UUID.randomUUID(),VillagerPlayerDecision.AGREE).outcome());
        assertEquals(ApiOutcome.UNAUTHORIZED,owner.status(new PluginKey("other"),offer.offerId(),player).outcome());
    }
    @Test void declineAndExpiredButtonNeverSubmitOrReadPockets()throws Exception {
        var f=fixture();var first=f.offer();assertEquals(VillagerPlayerApproval.State.DECLINED,owner.decide(holder,first.offerId(),player,VillagerPlayerDecision.DECLINE).value().orElseThrow().state());
        assertEquals(VillagerPlayerApproval.State.DECLINED,f.agree(first.offerId()).state());var second=f.offer();now.set(second.expiresAt());
        assertEquals(VillagerPlayerApproval.State.EXPIRED,f.agree(second.offerId()).state());assertEquals(0,accepted);assertEquals(1,privateReads);
    }
    @Test void currentAlarmBodyAndSpecificCostAreRejudgedWithoutEnumeration()throws Exception {
        var f=fixture();var first=f.offer();refuses=true;assertEquals("village_alarmed",f.agree(first.offerId()).code());assertEquals(VillagerPlayerApproval.State.REFUSED,f.read(first.offerId()).state());
        refuses=false;var second=f.offer();body=UUID.randomUUID();assertEquals("offer_changed",f.agree(second.offerId()).code());
        var third=f.offer();missingItems=true;assertEquals("player_lacks_items",f.agree(third.offerId()).code());assertEquals(0,accepted);assertEquals(1,privateReads);
    }
    @Test void prepareAndConsumeSqlFailuresNeverSubmit()throws Exception {
        var f=fixture();trigger("CREATE TRIGGER reject_prepare BEFORE INSERT ON player_item_authorizations BEGIN SELECT RAISE(ABORT,'prepare fault'); END");
        assertTrue(owner.prepare(f.request()).value().isEmpty());trigger("DROP TRIGGER reject_prepare");var offer=f.offer();
        trigger("CREATE TRIGGER reject_claim BEFORE UPDATE ON player_item_authorizations BEGIN SELECT RAISE(ABORT,'claim fault'); END");
        assertEquals(VillagerPlayerApproval.State.OFFERED,f.agree(offer.offerId()).state());assertEquals(0,accepted);
    }
    @Test void resultWriteFailureAfterConsumptionIsReviewAndCannotMintAnotherOffer()throws Exception {
        var f=fixture();var offer=f.offer();trigger("CREATE TRIGGER reject_result BEFORE INSERT ON player_item_results BEGIN SELECT RAISE(ABORT,'result fault'); END");
        assertEquals(VillagerPlayerApproval.State.REVIEW_REQUIRED,f.agree(offer.offerId()).state());assertEquals(1,accepted);
        assertEquals(VillagerPlayerApproval.State.REVIEW_REQUIRED,f.agree(offer.offerId()).state());assertTrue(owner.prepare(f.request()).value().isEmpty());
        createOwner();assertEquals(VillagerPlayerApproval.State.REVIEW_REQUIRED,f.read(offer.offerId()).state());assertEquals(1,accepted);
    }
    @Test void lostAcceptReplyAndReloadPreserveSameIdAndNeverReissue()throws Exception {
        var f=fixture();var offer=f.offer();loseAcceptReply=true;var answer=f.agree(offer.offerId());assertEquals(VillagerPlayerApproval.State.REVIEW_REQUIRED,answer.state());
        assertEquals(offer.offerId(),answer.requestId().orElseThrow().value());createOwner();assertEquals(VillagerPlayerApproval.State.REVIEW_REQUIRED,f.agree(offer.offerId()).state());assertEquals(1,accepted);
    }
    @Test void exactStageIsDurableBeforeNativeAndUnknownCannotResolveFromTerminalOwnerFlag()throws Exception {
        var f=fixture();var offer=f.offer();var approved=f.agree(offer.offerId());var intent=registry.authority(approved.requestId().orElseThrow()).orElseThrow();
        var op=VillagerPlayerItemResults.operationId(offer.offerId(),"taking");var lines=VillagerRequestPolicy.playerGives(f.request().action());
        assertTrue(owner.operation(intent,op,"taking",List.of(),lines));assertFalse(owner.operation(intent,op,"taking",List.of(),lines));
        registry.end(approved.requestId().orElseThrow(),VillagerRequestState.FAILED,"reply_unknown",20);
        assertEquals(VillagerPlayerApproval.State.REVIEW_REQUIRED,f.read(offer.offerId()).state());assertTrue(owner.prepare(f.request()).value().isEmpty());
        createOwner();assertEquals(VillagerPlayerApproval.State.REVIEW_REQUIRED,f.read(offer.offerId()).state());
    }
    @Test void knownExactNativeOutcomeThenTerminalOwnerReceiptSurvivesReloadAndFreesNextOffer()throws Exception {
        var f=fixture();var offer=f.offer();var approved=f.agree(offer.offerId());var intent=registry.authority(approved.requestId().orElseThrow()).orElseThrow();
        var op=VillagerPlayerItemResults.operationId(offer.offerId(),"taking");assertTrue(owner.operation(intent,op,"taking",List.of(),VillagerRequestPolicy.playerGives(f.request().action())));
        assertTrue(owner.settled(op));registry.end(approved.requestId().orElseThrow(),VillagerRequestState.COMPLETED,"exchange_completed",20);
        var known=f.read(offer.offerId());assertEquals(VillagerRequestState.COMPLETED,known.requestStatus().orElseThrow().state());createOwner();assertEquals(known,f.read(offer.offerId()));
        assertTrue(owner.prepare(f.request()).value().isPresent());assertEquals(1,accepted);
    }
    @Test void stoppedOwnerCannotAcceptOrServeStaleCallbacks()throws Exception {
        var f=fixture();var offer=f.offer();owner.close();
        assertTrue(owner.prepare(f.request()).value().isEmpty());
        assertTrue(owner.decide(holder,offer.offerId(),player,VillagerPlayerDecision.AGREE).value().isEmpty());
        assertTrue(owner.status(holder,offer.offerId(),player).value().isEmpty());assertEquals(0,accepted);
    }

    @Test void chatDecisionsNeverClaimOrExpireAnOpenNativeMenu() throws Exception {
        fixture();
        final var nativeAuthority = new VillagerPlayerItemAuthority(database, now::get);
        for (var act : List.of(VillagerPlayerItemAuthority.Act.MERCHANT_RESULT, VillagerPlayerItemAuthority.Act.GIFT_CLOSE)) {
            final var intent = new VillagerPlayerItemAuthority.Intent(UUID.randomUUID(), holder, actor, character,
                body, world, "minecraft:overworld", player, act, now.get().plusSeconds(60), "fixture-native-window");
            assertTrue(nativeAuthority.prepare(intent));
            owner.close();
            createOwner();
            assertEquals("approval_not_found", owner.status(holder, intent.offer(), player).code());
            for (var decision : VillagerPlayerDecision.values()) {
                assertEquals("approval_not_found", owner.decide(holder, intent.offer(), player, decision).code());
            }
            final var durable = new VillagerPlayerItemAuthority(database, now::get).get(intent.offer()).orElseThrow();
            assertEquals(VillagerPlayerItemAuthority.State.OPEN, durable.state());
            assertTrue(durable.evidence().isEmpty());
            assertTrue(nativeAuthority.abandonUnconsumed(intent.offer()));
        }
        assertEquals(0, accepted);
        assertEquals(0, privateReads);
    }
    @Test void operationSqlFailureAndCorruptResultRemainUnknownWithoutFreshAuthority()throws Exception {
        var f=fixture();var offer=f.offer();var approved=f.agree(offer.offerId());var intent=registry.authority(approved.requestId().orElseThrow()).orElseThrow();
        var op=VillagerPlayerItemResults.operationId(offer.offerId(),"taking");
        trigger("CREATE TRIGGER reject_operation BEFORE INSERT ON player_item_operations BEGIN SELECT RAISE(ABORT,'operation fault'); END");
        assertFalse(owner.operation(intent,op,"taking",List.of(),VillagerRequestPolicy.playerGives(f.request().action())));
        trigger("UPDATE player_item_results SET payload_hash='damaged'");createOwner();
        assertTrue(owner.status(holder,offer.offerId(),player).value().isEmpty());assertTrue(owner.prepare(f.request()).value().isEmpty());
    }

    @Test void changedOriginalTargetBillIsRefusedInsteadOfRetargeted()throws Exception {
        var f=fixture();targets=List.of(new WorldPosition(world,"minecraft:overworld",4,63,4,0,0));
        var request=new VillagerResidentRequest(holder,actor,character,player,new VillagerRequestAction.Plant(new ItemKey("minecraft:oak_sapling"),List.of(new ExchangeLine(new ItemKey("minecraft:oak_sapling"),1))),100);
        var offer=owner.prepare(request).value().orElseThrow();targets=List.of(new WorldPosition(world,"minecraft:overworld",5,63,4,0,0));
        assertEquals("offer_changed",f.agree(offer.offerId()).code());assertEquals(0,accepted);
    }
    private VillagerNativeWindowAuthority.Resident nativeRecipient() {
        return new VillagerNativeWindowAuthority.Resident(actor, character, body, world, "minecraft:overworld");
    }

    private ai.epic.core.api.inventory.PickupReceipt pickup(ai.epic.core.api.inventory.PickupRequestId request,
            ActorId receiver, UUID entity, ItemKey item, int units) {
        var stack = new ai.epic.core.api.inventory.ItemStackSnapshot(item, units, 64, OptionalInt.empty(),
            OptionalInt.empty(), false, Map.of(), true, Optional.empty(), Optional.empty(), Map.of());
        return new ai.epic.core.api.inventory.PickupReceipt(UUID.randomUUID(), request, receiver, entity, stack, 12, now.get());
    }

    @Test void originalRecipientWinsOverNearerFinderAndUnagreedPropertyStillReturnsThroughNearestFinder() throws Exception {
        var f = fixture();
        var other = new VillagerNativeWindowAuthority.Resident(ActorId.random(), UUID.randomUUID(), UUID.randomUUID(), world, "minecraft:overworld");
        var nearest = new VillagerGroundFinds.Finder("Nearer bystander",other,.25);
        var recipient = new VillagerGroundFinds.Finder("Original recipient",nativeRecipient(),1.75);
        var nearby = List.of(nearest, recipient);
        var bread = new ItemKey("minecraft:bread");
        var offerRequest = new VillagerResidentRequest(holder,actor,character,player,
            new VillagerRequestAction.Take(List.of(new ExchangeLine(bread,2))),120);
        var offer = owner.prepareGift(offerRequest).value().orElseThrow();
        var ordinary = VillagerGroundFinds.chooseFinder(nearby,owner,player,UUID.randomUUID(),
            new ItemKey("minecraft:stone_pickaxe"),1,10);
        assertEquals(nearest,ordinary.finder());
        assertTrue(ordinary.claim().isEmpty());
        assertEquals(VillagerPlayerApproval.State.OFFERED,f.read(offer.offerId()).state());
        int reads = rejudges;
        var original = UUID.randomUUID();
        var selected = VillagerGroundFinds.chooseFinder(nearby,owner,player,original,bread,4,11);
        assertEquals(recipient,selected.finder());
        var claim = selected.claim().orElseThrow();
        assertEquals(offer.offerId(),claim.offer());
        assertEquals(original,claim.itemEntity());
        assertEquals(2,claim.amount());
        assertEquals(reads+1,rejudges);
        assertEquals(VillagerPlayerApproval.State.SUBMITTED,f.agree(offer.offerId()).state());
        assertEquals(0,accepted);
        var pickup = new ai.epic.core.api.inventory.PickupRequestId(UUID.randomUUID());
        assertTrue(owner.groundSubmitted(claim,pickup));
        assertTrue(owner.groundResult(claim,pickup(pickup,actor,original,bread,2),20));
        assertEquals(2,f.read(offer.offerId()).requestStatus().orElseThrow().groundPickup().orElseThrow().amount());
        assertEquals(0,privateReads);
    }

    /** Records one native dispatch and serves the same physically completed original independently of Villagers' lifecycle. */
    private final class NativeGround {
        final PickupRequestId id = new PickupRequestId(UUID.randomUUID());
        final CompletableFuture<ApiResult<PlayerDropPickup>> admission = new CompletableFuture<>();
        PickupRequest original;
        PickupReceipt receipt;
        int submissions,reads;
        boolean wrongDonor;

        InventoryService service() {
            return (InventoryService) Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{InventoryService.class},
                (proxy,method,args) -> {
                    if (method.getName().equals("submitPlayerDropPickup")) {
                        submissions++;
                        assertEquals(1,submissions);
                        original = (PickupRequest) args[0];
                        receipt = pickup(id,original.actorId(),original.exactItemEntity().orElseThrow(),
                            original.preferredItem().orElseThrow(),original.maximumAmount());
                        return admission;
                    }
                    if (method.getName().equals("playerDropPickup")) {
                        reads++;
                        assertEquals(original.submitter(),args[0]);
                        assertEquals(original.submissionKey().orElseThrow(),args[1]);
                        var request = wrongDonor ? original.withPlayerDrop(UUID.randomUUID(), body, world) : original;
                        return CompletableFuture.completedFuture(ApiResult.success(new PlayerDropPickup(request,id,
                            PlayerDropPickup.State.COMPLETED,Optional.of(receipt),"completed")));
                    }
                    throw new AssertionError("Unexpected movement or property operation " + method.getName());
                });
        }
    }

    @Test void originalPickupAfterRestartPublishesItsNativeTimeAndRecoversAfterStatusCommitFailure() throws Exception {
        var f = fixture();
        var key = new ItemKey("minecraft:bread");
        var ask = new VillagerResidentRequest(holder,actor,character,player,new VillagerRequestAction.Take(List.of(new ExchangeLine(key,2))),100);
        var offer = owner.prepareGift(ask).value().orElseThrow();
        var entity = UUID.randomUUID();
        var claim = owner.ground(List.of(nativeRecipient()),player,entity,key,4,100).orElseThrow();
        var physical = new NativeGround();
        var core = physical.service();
        owner.submitGround(claim,core,() -> 100L);
        var acceptedAt = physical.receipt.completedAt();
        var operation = physical.receipt.receiptId();
        owner.close();
        database.close();
        now.set(acceptedAt.plusSeconds(900));
        database = VillagerDatabase.open(directory.resolve("state.db"));
        createOwner();
        owner.submitGround(claim,core,() -> 3L);
        assertEquals(1,physical.submissions);
        trigger("CREATE TRIGGER no_result BEFORE INSERT ON player_item_results BEGIN SELECT RAISE(ABORT,'after publication'); END");
        owner.pollGround(core,() -> 4L);
        var gift = deeds.get(operation);
        assertNotNull(gift);
        assertEquals(offer.offerId(),gift.offerId());
        assertEquals(player,gift.playerId());
        assertEquals(actor,gift.actorId());
        assertEquals(character,gift.identityId());
        assertEquals(body,gift.bodyId());
        assertEquals(world,gift.worldId());
        assertEquals(acceptedAt,gift.acceptedAt());
        assertEquals(List.of(new ExchangeLine(key,2)),gift.delivered());
        assertEquals(VillagerAcceptedGiftReceipt.Source.AGREED_GROUND_PICKUP,gift.source());
        assertTrue(gift.windowCloseEvent().isEmpty());
        assertEquals(new VillagerGroundPickup(physical.id,operation,entity,key,2),gift.groundPickup().orElseThrow());
        assertTrue(f.read(offer.offerId()).requestStatus().isEmpty());
        owner.close();
        trigger("DROP TRIGGER no_result");
        createOwner();
        owner.pollGround(core,() -> 7L);
        assertEquals("ground_gift_received",f.read(offer.offerId()).code());
        assertEquals(gift.groundPickup(),f.read(offer.offerId()).requestStatus().orElseThrow().groundPickup());
        assertEquals(Map.of(operation,gift),deeds);
        assertEquals(1,physical.submissions);
        assertEquals(2,physical.reads);
        assertTrue(physical.admission.complete(ApiResult.accepted(new PlayerDropPickup(physical.original,physical.id,
            PlayerDropPickup.State.PENDING,Optional.empty(),"admitted"))));
        owner.close(); createOwner();
        owner.pollGround(core,() -> 10L);
        assertEquals(2,physical.reads);
        assertEquals(0,accepted);
    }

    @Test void wrongDonorAndLegacyNonkeyedPendingOriginalNeverPublishOrIssueAnotherPickup() throws Exception {
        var f = fixture();
        var offer = owner.prepareGift(f.request()).value().orElseThrow();
        var entity = UUID.randomUUID();
        var claim = owner.ground(List.of(nativeRecipient()),player,entity,new ItemKey("minecraft:emerald"),3,15L).orElseThrow();
        var physical = new NativeGround();
        var core = physical.service();
        owner.submitGround(claim,core,() -> 20L);
        owner.close(); createOwner();
        physical.wrongDonor = true;
        owner.pollGround(core,() -> 1L);
        assertTrue(deeds.isEmpty());
        assertTrue(f.read(offer.offerId()).requestStatus().isEmpty());
        owner.pollGround(core,() -> 2L);
        assertEquals(1,physical.reads);
        trigger("UPDATE player_item_authorizations SET evidence_id='drop:" + entity + "' WHERE offer_id='" + offer.offerId() + "'");
        owner.close(); createOwner();
        physical.wrongDonor = false;
        owner.pollGround(core,() -> 3L);
        assertEquals(1,physical.reads);
        assertEquals(1,physical.submissions);
        assertTrue(deeds.isEmpty());
        assertEquals(VillagerPlayerApproval.State.REVIEW_REQUIRED,f.agree(offer.offerId()).state());
    }

    @Test void actualGroundGiftClosesOriginalOfferWithoutAnInventoryDebitAndColdReadsSameEvidence() throws Exception {
        var f = fixture();
        var offer = owner.prepareGift(f.request()).value().orElseThrow();
        var entity = UUID.randomUUID();
        var item = new ItemKey("minecraft:emerald");
        var claim = owner.ground(List.of(nativeRecipient()), player, entity, item, 5, 10).orElseThrow();
        assertEquals(3, claim.amount());
        assertTrue(owner.ground(List.of(nativeRecipient()), player, entity, item, 5, 11).isEmpty());
        assertEquals(VillagerPlayerApproval.State.SUBMITTED, f.agree(offer.offerId()).state());
        assertEquals(0, accepted);
        var request = new ai.epic.core.api.inventory.PickupRequestId(UUID.randomUUID());
        assertTrue(owner.groundSubmitted(claim, request));
        assertFalse(owner.groundResult(claim, pickup(request, actor, UUID.randomUUID(), item, 3), 20));
        assertFalse(owner.groundResult(claim, pickup(request, ActorId.random(), entity, item, 3), 20));
        assertFalse(owner.groundResult(claim, pickup(request, actor, entity, item, 1), 20));
        var other = new ai.epic.core.api.inventory.PickupRequestId(UUID.randomUUID());
        assertFalse(owner.groundSubmitted(claim, other));
        assertFalse(owner.groundResult(claim, pickup(other, actor, entity, item, 3), 20));
        var actual = pickup(request, actor, entity, item, 3);
        assertTrue(owner.groundResult(claim, actual, 20));
        assertFalse(owner.groundResult(claim, actual, 21));
        var settled = f.read(offer.offerId());
        var status = settled.requestStatus().orElseThrow();
        assertEquals(offer.offerId(), status.requestId().value());
        assertEquals(10, status.submittedTick());
        assertEquals(20, status.endedTick().orElseThrow());
        assertTrue(status.exchangeId().isEmpty());
        assertEquals("ground_gift_received", settled.code());
        assertEquals(new VillagerGroundPickup(request, actual.receiptId(), entity, item, 3), status.groundPickup().orElseThrow());
        createOwner();
        assertEquals(settled, f.agree(offer.offerId()));
        assertEquals(0, accepted);
        assertEquals(0, privateReads);
    }

    @Test void ordinaryPaidTakeAndAlreadyClickedDeclinedExpiredWrongOrAmbiguousGiftsCannotClaimProperty() throws Exception {
        var f = fixture();
        var item = new ItemKey("minecraft:emerald");
        var drop = UUID.randomUUID();
        f.offer(); // Paid information can have identical TAKE terms.
        assertTrue(owner.ground(List.of(nativeRecipient()), player, drop, item, 3, 10).isEmpty());
        var offer = owner.prepareGift(f.request()).value().orElseThrow();
        assertTrue(owner.ground(List.of(nativeRecipient()), player, drop, new ItemKey("minecraft:bread"), 3, 10).isEmpty());
        assertTrue(owner.ground(List.of(nativeRecipient()), UUID.randomUUID(), drop, item, 3, 10).isEmpty());
        assertTrue(owner.ground(List.of(nativeRecipient()), player, drop, item, 2, 10).isEmpty());
        var wrong = new VillagerNativeWindowAuthority.Resident(actor, character, UUID.randomUUID(), world, "minecraft:overworld");
        assertTrue(owner.ground(List.of(wrong), player, drop, item, 3, 10).isEmpty());
        var second = owner.prepareGift(f.request()).value().orElseThrow();
        assertTrue(owner.ground(List.of(nativeRecipient()), player, drop, item, 3, 10).isEmpty());
        owner.decide(holder, second.offerId(), player, VillagerPlayerDecision.DECLINE);
        f.agree(offer.offerId());
        assertTrue(owner.ground(List.of(nativeRecipient()), player, drop, item, 3, 10).isEmpty());
        assertEquals(1, accepted);
        registry.end(new VillagerRequestId(offer.offerId()), VillagerRequestState.COMPLETED, "exchange_completed", 20);
        owner.prepareGift(f.request()).value().orElseThrow();
        now.set(now.get().plusSeconds(61));
        assertTrue(owner.ground(List.of(nativeRecipient()), player, drop, item, 3, 70).isEmpty());
    }

    @Test void custodyFailureNeverCreatesASecondClaimOrThankYouAfterRestart() throws Exception {
        var f = fixture();
        var item = new ItemKey("minecraft:emerald");
        var offer = owner.prepareGift(f.request()).value().orElseThrow();
        var entity = UUID.randomUUID();
        var claim = owner.ground(List.of(nativeRecipient()), player, entity, item, 3, 10).orElseThrow();
        var request = new ai.epic.core.api.inventory.PickupRequestId(UUID.randomUUID());
        assertTrue(owner.groundSubmitted(claim, request));
        trigger("CREATE TRIGGER fail_ground_result BEFORE INSERT ON player_item_results BEGIN SELECT RAISE(ABORT,'receipt fault'); END");
        assertFalse(owner.groundResult(claim, pickup(request, actor, entity, item, 3), 20));
        createOwner();
        assertEquals(VillagerPlayerApproval.State.REVIEW_REQUIRED, f.agree(offer.offerId()).state());
        assertTrue(f.read(offer.offerId()).requestStatus().isEmpty());
        assertEquals(0, accepted);
    }

    @Test void definitiveZeroPickupIsRecordedWithoutPaymentOrSuccessfulGift() throws Exception {
        var f = fixture();
        var offer = owner.prepareGift(f.request()).value().orElseThrow();
        var claim = owner.ground(List.of(nativeRecipient()), player, UUID.randomUUID(), new ItemKey("minecraft:emerald"), 3, 10).orElseThrow();
        assertTrue(owner.groundFailed(claim, 16));
        createOwner();
        var result = f.agree(offer.offerId());
        assertEquals(VillagerPlayerApproval.State.REFUSED, result.state());
        assertTrue(result.requestStatus().orElseThrow().groundPickup().isEmpty());
        assertEquals("ground_gift_not_moved", result.code());
        assertEquals(0, accepted);
    }

    @Test void supersedingActualGiftAllowsOnlyTheNewOfferAndPreservesAnyOriginalClaim() throws Exception {
        var f = fixture();
        var old = owner.prepareGift(f.request()).value().orElseThrow();
        assertEquals(ApiOutcome.UNAUTHORIZED, owner.withdrawGift(holder, old.offerId(), UUID.randomUUID()).outcome());
        var paid = f.offer();
        assertFalse(owner.withdrawGift(holder, paid.offerId(), player).value().orElseThrow());
        assertTrue(owner.withdrawGift(holder, old.offerId(), player).value().orElseThrow());
        assertFalse(owner.withdrawGift(holder, old.offerId(), player).value().orElseThrow());
        assertEquals(VillagerPlayerApproval.State.EXPIRED, f.agree(old.offerId()).state());
        assertEquals(0, accepted);
        var next = owner.prepareGift(f.request()).value().orElseThrow();
        var claim = owner.ground(List.of(nativeRecipient()), player, UUID.randomUUID(), new ItemKey("minecraft:emerald"), 3, 10).orElseThrow();
        assertEquals(next.offerId(), claim.offer());
        assertFalse(owner.withdrawGift(holder, next.offerId(), player).value().orElseThrow());
        assertTrue(owner.groundFailed(claim, 11));
        assertEquals(VillagerPlayerApproval.State.REFUSED, f.read(next.offerId()).state());
        assertEquals(VillagerPlayerApproval.State.OFFERED, f.read(paid.offerId()).state());
    }

}
