package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupReceipt;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PickupRequest;
import ai.epic.core.api.inventory.PlayerDropPickup;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.function.*;

/**
 * Rejudges a commissioned request on the server thread and records its actual one-use chat choice.
 * Merchant result-takes and gifts share the durable authority store but can be decided only by their
 * native event owners. A live, explicitly prepared free gift may be claimed by one directed player
 * drop before its chat button. Storage debit by chat and movement from the ground use distinct
 * receipts. Original operation recovery uses {@link VillagerPlayerItemResults}.
 */
final class VillagerPlayerApprovals {
    record Context(VillagerPlayerWorkTerms.Work work,UUID body,UUID world,String worldKey) { }
    private final VillagerEventSubscription subscription;
    private boolean active=true;
    private final Map<UUID, Map<UUID,VillagerPlayerOffer>> freeGifts = new HashMap<>();
    private final Map<UUID, GroundClaim> groundClaims = new HashMap<>();
    private final Map<UUID, PickupRequestId> groundPickups = new HashMap<>();
    private final Deque<GroundClaim> toRead = new ArrayDeque<>();
    private final Map<UUID, String> groundWaits = new HashMap<>();
    private final Map<UUID, Integer> groundReads = new HashMap<>();
    private final Set<UUID> freshGround = new HashSet<>();
    private final Set<UUID> observing = new HashSet<>();
    private VillagerRuntimeHost.WindowDelivery<VillagerAcceptedGiftReceipt> giftHistory;
    private final VillagerPlayerItemAuthority authority;
    private final VillagerPlayerItemResults results;
    private final VillagerPlayerHandoverCaps recovery;
    private final VillagerRequestRegistry registry;
    private final Function<VillagerResidentRequest,ApiResult<Context>> judge;
    private final Function<VillagerResidentRequest,Optional<VillagerRequestPolicy.Refusal>> possession;
    private final Predicate<VillagerPlayerItemAuthority.Intent> bound;
    private final BiFunction<VillagerResidentRequest,VillagerPlayerItemAuthority.Intent,ApiResult<VillagerRequestId>> accept;
    private final Supplier<Instant> clock;

    VillagerPlayerApprovals(VillagerDatabase database,VillagerRequestRegistry registry,
        Function<VillagerResidentRequest,ApiResult<Context>> judge,
        Function<VillagerResidentRequest,Optional<VillagerRequestPolicy.Refusal>> possession,
        Predicate<VillagerPlayerItemAuthority.Intent> bound,
        BiFunction<VillagerResidentRequest,VillagerPlayerItemAuthority.Intent,ApiResult<VillagerRequestId>> accept,Supplier<Instant> clock) {
        this(new VillagerPlayerItemAuthority(database,clock),new VillagerPlayerItemResults(database),registry,judge,possession,bound,accept,clock);
    }
    VillagerPlayerApprovals(VillagerPlayerItemAuthority authority,VillagerPlayerItemResults results,VillagerRequestRegistry registry,
        Function<VillagerResidentRequest,ApiResult<Context>> judge,
        Function<VillagerResidentRequest,Optional<VillagerRequestPolicy.Refusal>> possession,
        Predicate<VillagerPlayerItemAuthority.Intent> bound,
        BiFunction<VillagerResidentRequest,VillagerPlayerItemAuthority.Intent,ApiResult<VillagerRequestId>> accept,Supplier<Instant> clock) {
        this.authority=authority;this.results=results;
        this.recovery=new VillagerPlayerHandoverCaps(results.database(),authority,results);
        this.registry=registry;this.judge=judge;this.possession=possession;this.bound=bound;this.accept=accept;this.clock=clock;
        this.subscription=registry.subscribe(this::ended);
        for (var entry : authority.pendingGroundGifts()) {
            try {
                var work = VillagerPlayerWorkTerms.decode(entry.intent().exactTerms());
                if (!(work.request().action() instanceof VillagerRequestAction.Take take) || take.items().size() != 1) continue;
                var line = take.items().getFirst();
                var evidence = entry.evidence().orElseThrow();
                var intent = entry.intent();
                if (!VillagerPlayerWorkTerms.bind(intent.offer(),work,intent.body(),intent.world(),intent.worldKey(),intent.expiresAt()).equals(intent)) continue;
                var claim = new GroundClaim(intent.offer(),evidence.event(),intent.actor(),line.item(),line.amount(),evidence.submittedTick().orElseThrow());
                groundClaims.put(claim.offer(),claim);
                toRead.addLast(claim);
            } catch (IOException invalidOriginal) {
                // Malformed original terms stay in review. Recovery never authorizes movement.
            }
        }
    }
    ApiResult<VillagerPlayerOffer> prepare(VillagerResidentRequest request) {
        if(!this.active||!this.authority.readable()||!this.results.readable()){return unavailable();}
        if(!VillagerDispositionService.HOLDER.equals(request.holder())){return denied();}
        if(VillagerRequestPolicy.playerGives(request.action()).isEmpty()){return ApiResult.failure(ApiOutcome.INVALID,"no_player_cost","This action needs no player-item approval.");}
        var judged=this.judge.apply(request);
        if(judged.value().isEmpty()){return ApiResult.failure(judged.outcome(),judged.code(),judged.message());}
        var context=judged.value().orElseThrow();
        try {
            var intent=VillagerPlayerWorkTerms.bind(UUID.randomUUID(),context.work(),context.body(),context.world(),context.worldKey(),clock.get().plusSeconds(VillagerRequestService.MAX_APPROVAL_SECONDS));
            if(!this.authority.prepare(intent)){return unavailable();}
            return ApiResult.success(new VillagerPlayerOffer(intent.offer(),request,intent.expiresAt()));
        }catch(IOException invalid){return unavailable();}
    }
    /** Only an expressly prepared free gift is eligible to receive the corresponding directed throw. */
    ApiResult<VillagerPlayerOffer> prepareGift(VillagerResidentRequest request) {
        if (!(request.action() instanceof VillagerRequestAction.Take take) || take.items().size() != 1) {
            return ApiResult.failure(ApiOutcome.INVALID, "single_free_gift_required", "One agreed gift line is required.");
        }
        pruneGifts();
        var prepared = prepare(request);
        prepared.value().ifPresent(offer -> freeGifts.computeIfAbsent(request.playerId(), id -> new HashMap<>()).put(offer.offerId(),offer));
        return prepared;
    }

    /** Retires only this holder's still-unclaimed free gift. No player vote or transfer occurs. */
    ApiResult<Boolean> withdrawGift(PluginKey holder, UUID offerId, UUID player) {
        if (!active || !authority.readable()) { return unavailable(); }
        var entry = chatOffer(offerId).orElse(null);
        if (entry == null) { return missing(); }
        if (!entry.intent().holder().equals(holder) || !entry.intent().player().equals(player)) { return denied(); }
        if (!freeGifts.getOrDefault(player,Map.of()).containsKey(offerId) || entry.state() != VillagerPlayerItemAuthority.State.OPEN) {
            return ApiResult.success(false);
        }
        if (!authority.abandonUnconsumed(offerId)) { return unavailable(); }
        forgetGift(player,offerId);
        return ApiResult.success(true);
    }

    /** Immutable claim on the same offer that a chat button could otherwise consume. */
    record GroundClaim(UUID offer, UUID itemEntity, ActorId actor, ItemKey item, int amount, long submittedTick) { }

    private void pruneGifts() {
        var now = clock.get();
        freeGifts.values().forEach(offers -> offers.values().removeIf(offer -> !now.isBefore(offer.expiresAt())
            || authority.get(offer.offerId()).filter(entry -> entry.state() == VillagerPlayerItemAuthority.State.OPEN).isEmpty()));
        freeGifts.values().removeIf(Map::isEmpty);
    }

    private void forgetGift(UUID player, UUID offerId) {
        var offers = freeGifts.get(player);
        if (offers != null) {
            offers.remove(offerId);
            if (offers.isEmpty()) freeGifts.remove(player);
        }
    }

    /**
     * Resolves the dropper's live offers against the complete bounded group of visible, eligible
     * native residents before any claim. Ambiguous terms leave the original with its player.
     * Only the unique match is rejudged and claimed, excluding a later chat inventory debit.
     */
    Optional<GroundClaim> ground(List<VillagerNativeWindowAuthority.Resident> nearby, UUID player, UUID originalDrop,
            ItemKey item, int available, long tick) {
        if (!active || !authority.readable() || !results.readable() || available <= 0) return Optional.empty();
        var offers = freeGifts.get(player);
        if (offers == null || offers.isEmpty()) return Optional.empty();
        var now = clock.get();
        VillagerPlayerOffer match = null;
        VillagerPlayerItemAuthority.Intent intent = null;
        for (var offer : offers.values()) {
            var request = offer.request();
            var line = ((VillagerRequestAction.Take) request.action()).items().getFirst();
            if (!line.item().equals(item) || !now.isBefore(offer.expiresAt())) continue;
            var entry = authority.get(offer.offerId()).orElse(null);
            if (entry == null || entry.state() != VillagerPlayerItemAuthority.State.OPEN
                || nearby.stream().noneMatch(resident -> resident.matches(entry.intent()))) continue;
            if (match != null || line.amount() > available) return Optional.empty();
            match = offer;
            intent = entry.intent();
        }
        if (match == null || !bound.test(intent)) return Optional.empty();
        var context = judge.apply(match.request()).value().orElse(null);
        if (context == null) return Optional.empty();
        try {
            var fresh = VillagerPlayerWorkTerms.bind(intent.offer(), context.work(), context.body(), context.world(),
                context.worldKey(), intent.expiresAt());
            if (!intent.equals(fresh)) { return Optional.empty(); }
        } catch (IOException invalid) { return Optional.empty(); }
        var admitted = authority.claimDrop(intent, originalDrop, tick);
        if (admitted.filter(VillagerPlayerItemAuthority.Admission::movementAuthorized).isEmpty()) { return Optional.empty(); }
        int amount = ((VillagerRequestAction.Take) match.request().action()).items().getFirst().amount();
        var claim = new GroundClaim(intent.offer(), originalDrop, intent.actor(), item, amount, tick);
        forgetGift(player,intent.offer());
        groundClaims.put(claim.offer(), claim);
        freshGround.add(claim.offer());
        return Optional.of(claim);
    }

    /** Connects the same holder-private journal as native windows. Missing publication leaves the original pending. */
    void giftHistory(VillagerRuntimeHost.WindowDelivery<VillagerAcceptedGiftReceipt> writer) { this.giftHistory = writer; }

    /** Called once by the original native throw. Every later pass only reads the permanent Core key. */
    void submitGround(GroundClaim claim, InventoryService inventory, LongSupplier now) {
        if (!active || !claim.equals(groundClaims.get(claim.offer())) || !freshGround.remove(claim.offer()) || !observing.add(claim.offer())) return;
        var request = originalPickup(claim);
        try {
            inventory.submitPlayerDropPickup(request).whenComplete((answer, error) ->
                observed(claim,request,answer,error,false,now));
        } catch (RuntimeException unknown) {
            observed(claim,request,null,unknown,false,now);
        }
    }

    /** One bounded original-key read per normal host pass, including after either plugin restarts. */
    void pollGround(InventoryService inventory, LongSupplier now) {
        if (!active || toRead.isEmpty() || observing.size() >= 4) return;
        var claim = toRead.removeFirst();
        if (!claim.equals(groundClaims.get(claim.offer())) || !observing.add(claim.offer())) return;
        var request = originalPickup(claim);
        try {
            inventory.playerDropPickup(request.submitter(), request.submissionKey().orElseThrow())
                .whenComplete((answer,error) -> observed(claim,request,answer,error,true,now));
        } catch (RuntimeException unknown) {
            observed(claim,request,null,unknown,true,now);
        }
    }

    private PickupRequest originalPickup(GroundClaim claim) {
        var intent = authority.get(claim.offer()).orElseThrow().intent();
        return new PickupRequest(VillagerOwnership.PLUGIN_KEY,intent.actor(),Optional.of(claim.itemEntity()),
            Optional.of(claim.item()),VillagerGroundFinds.REACH,claim.amount(),Optional.empty(),
            Optional.of(new SubmissionKey("ground-gift:" + intent.offer())))
            .withPlayerDrop(intent.player(),intent.body(),intent.world());
    }

    /**
     * Settles one answer about a claimed drop. An unchecked failure while settling used to end the
     * completion callback with the claim still held and never read again, which left the offer CLAIMED
     * and reported as submitted for good; it is now named once and the claim is read again next pass.
     */
    private void observed(GroundClaim claim, PickupRequest request, ApiResult<PlayerDropPickup> answer,
            Throwable error, boolean read, LongSupplier now) {
        try {
            settle(claim, request, answer, error, read, now);
        } catch (RuntimeException failure) {
            waiting(claim, "settle_failed_" + failure.getClass().getSimpleName());
            observing.remove(claim.offer());
            if (active && claim.equals(groundClaims.get(claim.offer())) && !toRead.contains(claim)) toRead.addLast(claim);
        }
    }

    private void settle(GroundClaim claim, PickupRequest request, ApiResult<PlayerDropPickup> answer,
            Throwable error, boolean read, LongSupplier now) {
        if (!active || !observing.remove(claim.offer()) || !claim.equals(groundClaims.get(claim.offer()))) return;
        var original = answer == null || error != null ? null : answer.value().orElse(null);
        if (original != null && (!original.original().equals(request) || !groundSubmitted(claim,original.requestId()))
                || read && error == null && answer != null && answer.outcome() == ApiOutcome.NOT_FOUND) {
            // No confirmed transfer for this original. Preserve the durable claim for review.
            waiting(claim, original == null ? "pickup_not_found" : "pickup_original_differs");
            groundClaims.remove(claim.offer()); groundPickups.remove(claim.offer());
            return;
        }
        if (original != null) {
            if (original.state() == PlayerDropPickup.State.REJECTED && original.receipt().isEmpty()
                    && groundFailed(claim,now.getAsLong())) return;
            if (original.state() == PlayerDropPickup.State.COMPLETED && original.receipt().isPresent()
                    && groundResult(claim,original.receipt().get(),now.getAsLong())) return;
            if (original.state() == PlayerDropPickup.State.REVIEW) {
                waiting(claim, "pickup_needs_review");
                groundClaims.remove(claim.offer()); groundPickups.remove(claim.offer());
                return;
            }
        }
        // An answer that settles nothing is normal while the body walks to the item. One that keeps coming
        // is not: after a hundred reads the answer's own code or state is named once, since on the test server
        // (2026-11-22) two offers stayed CLAIMED this way with nothing logged.
        if (groundReads.merge(claim.offer(), 1, Integer::sum) == 100) {
            waiting(claim, "still_unsettled_" + (original != null
                ? "state_" + original.state() + (original.receipt().isPresent() ? "_with_receipt" : "_without_receipt")
                : error != null ? "error_" + error.getClass().getSimpleName()
                : answer == null ? "no_answer" : "answer_" + answer.code()));
        }
        toRead.addLast(claim);
    }

    /** Binds the single Core pickup returned by submission before observing any completion. */
    boolean groundSubmitted(GroundClaim claim, PickupRequestId pickup) {
        if (!active || pickup == null || !claim.equals(groundClaims.get(claim.offer()))) { return false; }
        var prior = groundPickups.putIfAbsent(claim.offer(), pickup);
        return prior == null || prior.equals(pickup);
    }

    /** Accepts only Core's original, fully settled physical gift. A duplicate never starts new work. */
    boolean groundResult(GroundClaim claim, PickupReceipt receipt, long tick) {
        String mismatch = !active || !claim.equals(groundClaims.get(claim.offer())) ? "claim_not_current"
            : !receipt.requestId().equals(groundPickups.get(claim.offer())) ? "pickup_request_differs"
            : !receipt.actorId().equals(claim.actor()) ? "actor_differs"
            : !receipt.itemEntity().equals(claim.itemEntity()) ? "item_entity_differs"
            : !receipt.item().key().equals(claim.item()) ? "item_differs"
            : receipt.item().amount() != claim.amount() ? "amount_differs" : "";
        if (!mismatch.isEmpty()) { waiting(claim, mismatch); return false; }
        var pickup = new VillagerGroundPickup(receipt.requestId(), receipt.receiptId(), receipt.itemEntity(),
            receipt.item().key(), receipt.item().amount());
        if (giftHistory == null) { waiting(claim, "gift_history_unavailable"); return false; }
        var intent = authority.get(claim.offer()).orElseThrow().intent();
        var deed = new VillagerAcceptedGiftReceipt(receipt.receiptId(),intent.offer(),intent.player(),intent.actor(),
            intent.character(),intent.body(),intent.world(),receipt.completedAt(),List.of(new ExchangeLine(pickup.item(),pickup.amount())),
            VillagerAcceptedGiftReceipt.Source.AGREED_GROUND_PICKUP,Optional.empty(),Optional.of(pickup));
        try {
            giftHistory.append(deed);
        } catch (IOException unavailable) {
            waiting(claim, "gift_history_write_failed");
            return false;
        }
        boolean finished = finishGround(claim, tick, Optional.of(pickup));
        if (!finished) waiting(claim, "result_not_recorded");
        return finished;
    }

    /**
     * Names, once per offer and reason, why a physically completed ground gift has not been settled yet,
     * so that an offer left CLAIMED can be explained from the log. Codes only: no player, item or words.
     */
    private void waiting(GroundClaim claim, String reason) {
        if (reason.equals(groundWaits.put(claim.offer(), reason))) return;
        java.util.logging.Logger.getLogger("EpicAI Villagers.gifts").warning("[EpicAI Villagers] Ground gift "
            + claim.offer() + " is not settled: " + reason + ".");
    }

    /** Only the sender of the original request may report a definitive zero movement. Lost replies remain claimed. */
    boolean groundFailed(GroundClaim claim, long tick) {
        return active && claim.equals(groundClaims.get(claim.offer())) && finishGround(claim, tick, Optional.empty());
    }

    private boolean finishGround(GroundClaim claim, long tick, Optional<VillagerGroundPickup> pickup) {
        var entry = authority.get(claim.offer()).orElse(null);
        if (entry == null || (entry.state() != VillagerPlayerItemAuthority.State.CLAIMED
                && entry.state() != VillagerPlayerItemAuthority.State.REVIEW_REQUIRED)
            || entry.evidence().filter(e -> e.act() == VillagerPlayerItemAuthority.Act.PLAYER_DROP
                && e.event().equals(claim.itemEntity())).isEmpty()) { return false; }
        var intent = entry.intent();
        var state = pickup.isPresent() ? VillagerRequestState.COMPLETED : VillagerRequestState.FAILED;
        var result = new VillagerRequestStatus(new VillagerRequestId(claim.offer()), intent.holder(), intent.actor(),
            intent.character(), intent.player(), VillagerRequestKind.TAKE, state,
            pickup.isPresent() ? "ground_gift_received" : "ground_gift_not_moved",
            Optional.empty(), claim.submittedTick(), Math.max(claim.submittedTick(),tick), OptionalLong.of(tick), pickup);
        boolean recorded = results.finishGround(authority, intent, claim.itemEntity(), result);
        if (recorded) { groundClaims.remove(claim.offer()); groundPickups.remove(claim.offer()); freshGround.remove(claim.offer()); groundWaits.remove(claim.offer()); groundReads.remove(claim.offer()); }
        return recorded;
    }

    ApiResult<VillagerPlayerApproval> decide(PluginKey holder,UUID offer,UUID player,VillagerPlayerDecision decision) {
        if(!this.active){return unavailable();}
        if(!this.authority.readable()){return unavailable();}
        var entry=this.chatOffer(offer).orElse(null);
        if(entry==null){return missing();}
        if(!entry.intent().holder().equals(holder)||!entry.intent().player().equals(player)){return denied();}
        if(entry.state()!=VillagerPlayerItemAuthority.State.OPEN){return status(holder,offer,player);}
        var intent=entry.intent();
        if(decision==VillagerPlayerDecision.DECLINE) {
            var answer=this.authority.decide(intent,new VillagerPlayerItemAuthority.Evidence(intent.act(),player,UUID.randomUUID()),false);
            return answer.isPresent()?status(holder,offer,player):unavailable();
        }
        try {
            var work=VillagerPlayerWorkTerms.decode(intent.exactTerms());
            var judged=this.judge.apply(work.request());
            if(judged.value().isEmpty()){return this.refuse(intent,judged.code());}
            var context=judged.value().orElseThrow();
            var fresh=VillagerPlayerWorkTerms.bind(offer,context.work(),context.body(),context.world(),context.worldKey(),intent.expiresAt());
            if(!fresh.equals(intent)||!this.bound.test(intent)){return this.refuse(intent,"offer_changed");}
            var refusal=this.possession.apply(work.request());
            if(refusal.isPresent()){return this.refuse(intent,refusal.orElseThrow().code());}
            var claimed=this.authority.decide(fresh,new VillagerPlayerItemAuthority.Evidence(intent.act(),player,UUID.randomUUID()),true);
            if(claimed.isEmpty()){return status(holder,offer,player);}
            if(!claimed.orElseThrow().movementAuthorized()){return status(holder,offer,player);}
            // Consumption is durable before acceptance; any exception/lost reply leaves this SAME offer in REVIEW.
            final ApiResult<VillagerRequestId> submitted=this.accept.apply(work.request(),intent);
            if(submitted.value().isEmpty()) {
                var refused=new VillagerRequestStatus(new VillagerRequestId(offer),holder,intent.actor(),intent.character(),player,
                    work.request().action().kind(),VillagerRequestState.FAILED,submitted.code(),Optional.empty(),0,0,OptionalLong.of(0));
                if(this.results.save(intent,refused)&&!this.results.unresolved(offer)){this.authority.refuse(offer);}
            }
            return status(holder,offer,player);
        }catch(IOException|RuntimeException failure){return status(holder,offer,player);}
    }
    ApiResult<VillagerPlayerApproval> status(PluginKey holder,UUID offer,UUID player) {
        if(!this.active||!this.authority.readable()||!this.results.readable()){return unavailable();}
        var entry=this.chatOffer(offer).orElse(null);if(entry==null){return missing();}
        if(!entry.intent().holder().equals(holder)||!entry.intent().player().equals(player)){return denied();}
        final var id=new VillagerRequestId(offer);
        var known=this.registry.status(id).or(()->this.results.result(offer));
        final VillagerPlayerApproval.State state=switch(entry.state()) {
            case OPEN -> clock.get().isBefore(entry.intent().expiresAt())?VillagerPlayerApproval.State.OFFERED:VillagerPlayerApproval.State.EXPIRED;
            case REFUSED -> VillagerPlayerApproval.State.REFUSED;
            case DECLINED -> VillagerPlayerApproval.State.DECLINED;
            case EXPIRED -> VillagerPlayerApproval.State.EXPIRED;
            case RESOLVED -> known.isPresent()?VillagerPlayerApproval.State.SUBMITTED:VillagerPlayerApproval.State.REVIEW_REQUIRED;
            case CLAIMED -> this.registry.live(id).isPresent() || groundClaims.containsKey(offer)?VillagerPlayerApproval.State.SUBMITTED:VillagerPlayerApproval.State.REVIEW_REQUIRED;
            case REVIEW_REQUIRED -> VillagerPlayerApproval.State.REVIEW_REQUIRED;
        };
        boolean consumed=entry.evidence().isPresent()&&entry.state()!=VillagerPlayerItemAuthority.State.DECLINED;
        return ApiResult.success(new VillagerPlayerApproval(offer,state,consumed?Optional.of(id):Optional.empty(),
            consumed?known:Optional.empty(),state==VillagerPlayerApproval.State.REVIEW_REQUIRED?"approval_review_required":known.map(VillagerRequestStatus::outcomeCode).orElse(state.name().toLowerCase(Locale.ROOT))));
    }
    private Optional<VillagerPlayerItemAuthority.Entry> chatOffer(final UUID offer) {
        return this.authority.get(offer).filter(entry -> entry.intent().act() == VillagerPlayerItemAuthority.Act.CHAT_APPROVAL);
    }
    private ApiResult<VillagerPlayerApproval> refuse(VillagerPlayerItemAuthority.Intent intent,String code) throws IOException {
        var claimed=this.authority.decide(intent,new VillagerPlayerItemAuthority.Evidence(intent.act(),intent.player(),UUID.randomUUID()),true);
        if(claimed.filter(VillagerPlayerItemAuthority.Admission::movementAuthorized).isPresent()) {
            var work=VillagerPlayerWorkTerms.decode(intent.exactTerms());
            var status=new VillagerRequestStatus(new VillagerRequestId(intent.offer()),intent.holder(),intent.actor(),intent.character(),intent.player(),
                work.request().action().kind(),VillagerRequestState.FAILED,code,Optional.empty(),0,0,OptionalLong.of(0));
            if(this.results.save(intent,status)){this.authority.refuse(intent.offer());}
        }
        return this.status(intent.holder(),intent.offer(),intent.player());
    }
    boolean accepted(VillagerPlayerItemAuthority.Intent intent,VillagerRequestStatus status){return this.results.save(intent,status);}
    boolean bound(VillagerPlayerItemAuthority.Intent intent) {
        var entry=this.authority.get(intent.offer()).orElse(null);
        return this.active&&entry!=null&&entry.state()==VillagerPlayerItemAuthority.State.CLAIMED&&entry.intent().equals(intent)&&this.bound.test(intent);
    }
    boolean operation(VillagerPlayerItemAuthority.Intent intent,ExchangeRequestId id,String stage,List<ExchangeLine> resident,List<ExchangeLine> player) {
        if(!this.bound(intent)||!this.results.begin(intent,id,stage,resident,player)){return false;}
        return intent.act()==VillagerPlayerItemAuthority.Act.CHAT_APPROVAL||this.recovery.reserve(intent.offer(),stage);
    }
    VillagerPlayerHandoverCaps recovery(){return this.recovery;}
    boolean settled(ExchangeRequestId id){return this.results.settle(id);}
    private void ended(VillagerRequestStatus status) {
        var entry=this.chatOffer(status.requestId().value()).orElse(null);if(entry==null){return;}
        if(this.results.save(entry.intent(),status)&&!this.results.unresolved(entry.intent().offer())){this.authority.resolve(entry.intent().offer());}
    }
    void close(){
        this.active=false;this.subscription.close();
        freeGifts.clear(); groundClaims.clear(); groundPickups.clear(); toRead.clear(); observing.clear(); freshGround.clear(); groundWaits.clear(); groundReads.clear();
    }
    private static <T> ApiResult<T> unavailable(){return ApiResult.failure(ApiOutcome.UNAVAILABLE,"approval_unavailable","Original player-item authority or result is unavailable; do not reissue.");}
    private static <T> ApiResult<T> missing(){return ApiResult.failure(ApiOutcome.NOT_FOUND,"approval_not_found","No such chat approval is retained.");}
    private static <T> ApiResult<T> denied(){return ApiResult.failure(ApiOutcome.UNAUTHORIZED,"approval_not_held","Only the original holder and player may decide or read this offer.");}
}
