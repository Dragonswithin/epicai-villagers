package ai.epic.villagers;

import static ai.epic.villagers.VillagerCoreApiFixture.failure;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.control.BedAction;
import ai.epic.core.api.control.BedInteractionRequest;
import ai.epic.core.api.control.ControlRequestId;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.control.ControlState;
import ai.epic.core.api.control.ControlStatus;
import ai.epic.core.api.control.EngagementSnapshot;
import ai.epic.core.api.control.EntityInteractionReceipt;
import ai.epic.core.api.control.EntityInteractionRequest;
import ai.epic.core.api.control.LookRequest;
import ai.epic.core.api.control.PlayerControlFrame;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Control double for holds, bed use, looks, and directed fights, part of
 * {@link VillagerCoreApiFixture}.
 *
 * <p>Bed use is refused {@code UNSUPPORTED} until a test sets {@link #bedUseSupported}; an
 * accepted {@code ENTER} reads {@code EXECUTING approaching_bed} and an accepted {@code WAKE}
 * {@code COMPLETED awake} until {@link #finishBed} records another outcome; a {@code WAKE} ends the
 * actor's {@code ENTER} still approaching as {@code FAILED bed_approach_cancelled_by_wake}, as Core
 * API 2.98 does. Looks are refused
 * {@code CONFLICT navigation_active} while {@link #lookRefusal} is set and otherwise kept per
 * actor until released; engagements are kept per actor until disengaged, and read back as a directed
 * fight through {@code engagement} once {@link #reportEngagements} is set. Entity interactions
 * are recorded and accepted unless {@link #interactionRefusal} is set; {@link #completeInteraction}
 * and {@link #failInteraction} publish the {@code CONTROL} event Core publishes when one ends; a
 * cancel of one (Core API 2.104) is recorded in {@link #cancelledInteractions}, publishes
 * {@code entity_interaction_failed_cancelled} and returns {@code CANCELLED}, and an id it never
 * accepted reads {@code NOT_FOUND}.
 * Player frames, eating, and interaction receipts are unsupported.</p>
 */
public final class FakeControl implements ControlService {
    public final Map<String, ai.epic.core.api.control.BedSnapshot> bedFacts = new HashMap<>();
    public boolean bedReadsUnavailable;
    public void bed(final ai.epic.core.api.control.BedSnapshot bed) {
        this.bedFacts.put(bedKey(bed.head()), bed);
        this.bedFacts.put(bedKey(bed.foot()), bed);
    }
    private static String bedKey(final ai.epic.core.api.WorldPosition at) {
        return at.worldId() + ":" + (int) Math.floor(at.x()) + ":" + (int) Math.floor(at.y()) + ":" + (int) Math.floor(at.z());
    }
    @Override public ApiResult<ai.epic.core.api.control.BedSnapshot> bedSnapshot(final ai.epic.core.api.WorldPosition at) {
        if (this.bedReadsUnavailable) { return failure(ApiOutcome.UNAVAILABLE, "bed_not_loaded", "fixture"); }
        final var bed = this.bedFacts.get(bedKey(at));
        return bed == null ? failure(ApiOutcome.NOT_FOUND, "bed_not_found", "fixture") : ApiResult.success(bed);
    }
    public final List<BedInteractionRequest> bedRequests = new ArrayList<>();
    public final Map<ControlRequestId, ControlStatus> bedStatuses = new LinkedHashMap<>();
    public final Map<ActorId, Boolean> holds = new HashMap<>();
    public final Map<ActorId, LookRequest> looks = new HashMap<>();
    public final List<ActorId> releasedLooks = new ArrayList<>();
    public final Map<ActorId, UUID> engagements = new HashMap<>();
    public final List<ActorId> disengaged = new ArrayList<>();
    /** Fault controls for directed combat admission/cancellation ownership. */
    public boolean loseEngageReply;
    public boolean refuseDisengage;
    public final List<EntityInteractionRequest> interactions = new ArrayList<>();
    /** Every entity interaction a caller cancelled, in order. */
    public final List<ControlRequestId> cancelledInteractions = new ArrayList<>();
    public boolean bedUseSupported;
    public boolean lookRefusal;
    /** Whether {@link #engagement} reports a directed fight for each actor in {@link #engagements}. */
    public boolean reportEngagements;
    /** False when the current target belongs to ordinary defensive combat. */
    public boolean directedEngagements = true;
    /** While set, every entity interaction is refused with it. */
    public ApiResult<ControlRequestId> interactionRefusal;
    private final FakeEvents events;
    private final List<ControlRequestId> interactionIds = new ArrayList<>();
    public final Map<ControlRequestId,ControlStatus> interactionStatuses=new HashMap<>();
    public final Map<ControlRequestId,EntityInteractionReceipt> interactionReceipts=new HashMap<>();
    public boolean interactionCancelPending;
    public java.util.function.Consumer<EntityInteractionRequest> afterInteractionSubmit=request->{};
    public final Map<UUID,ai.epic.core.api.control.HorseTamingSnapshot> horses=new HashMap<>();
    public ControlRequestId lastInteractionId() { return this.interactionIds.getLast(); }


    FakeControl(final FakeEvents events) {
        this.events = events;
    }

    /** Ends the newest entity interaction as completed. */
    public void completeInteraction() {
        this.events.publish(CoreEventKind.CONTROL, this.interactions.getLast().actorId(),
            this.interactionIds.getLast().value().toString(), "entity_interaction_completed");
    }

    /** Ends the newest entity interaction as failed. */
    public void failInteraction(final String detail) {
        this.events.publish(CoreEventKind.CONTROL, this.interactions.getLast().actorId(),
            this.interactionIds.getLast().value().toString(), "entity_interaction_failed_" + detail);
    }

    /** @return the id of the newest accepted bed request */
    public ControlRequestId lastBedRequestId() {
        return List.copyOf(this.bedStatuses.keySet()).getLast();
    }

    /** Records a bed request's later outcome. */
    public void finishBed(final ControlRequestId requestId, final ControlState state, final String detail) {
        final ControlStatus current = this.bedStatuses.get(requestId);
        this.bedStatuses.put(requestId, new ControlStatus(
            requestId, current.actorId(), state, detail, Instant.now()
        ));
    }

    /** Loaded actual leash evidence supplied by a physical lifecycle fixture; absent is unknown. */
    public final Map<UUID,ai.epic.core.api.control.EntityLeashSnapshot> leashes=new HashMap<>();
    public final List<UUID> leashReads=new ArrayList<>();

    @Override
    public ApiResult<ai.epic.core.api.control.EntityLeashSnapshot> leashSnapshot(final UUID target) {
        this.leashReads.add(target);
        final var found=this.leashes.get(target);
        return found==null ? failure(ApiOutcome.UNAVAILABLE,"entity_leash_unavailable","fixture") : ApiResult.success(found);
    }

    /** API3.15 fixture default: no horse fact has been configured; never invent a tame/owner. */
    @Override
    public ApiResult<ai.epic.core.api.control.HorseTamingSnapshot> horseSnapshot(final UUID target) {
        final var found=this.horses.get(target);
        return found==null ? failure(ApiOutcome.UNAVAILABLE,"horse_fixture_unconfigured","fixture") : ApiResult.success(found);
    }

    @Override
    public ApiResult<ActorId> setHeld(final PluginKey submitter, final ActorId actorId, final boolean held, final String reasonCode) {
        this.holds.put(actorId, held);
        return ApiResult.success(actorId);
    }

    @Override
    public ApiResult<EngagementSnapshot> engagement(final PluginKey submitter, final ActorId actorId) {
        final UUID target = this.engagements.get(actorId);
        if (!this.reportEngagements || target == null) {
            return failure(ApiOutcome.NOT_FOUND, "not_engaged", "fixture");
        }
        return ApiResult.success(new EngagementSnapshot(
            actorId, target, this.directedEngagements, false, true, 0, 0, 0, "none", 0, 0, 0, 0, false, false, 0
        ));
    }

    @Override
    public ApiResult<ControlRequestId> applyPlayerFrame(final PluginKey submitter, final ActorId actorId, final PlayerControlFrame frame) {
        return failure(ApiOutcome.UNSUPPORTED, "player_control_not_implemented", "fixture");
    }

    @Override
    public ApiResult<ActorId> releasePlayerControl(final PluginKey submitter, final ActorId actorId) {
        return failure(ApiOutcome.UNSUPPORTED, "player_control_not_implemented", "fixture");
    }

    @Override
    public ApiResult<ControlRequestId> submitBedInteraction(final BedInteractionRequest request) {
        if (!this.bedUseSupported) {
            return failure(ApiOutcome.UNSUPPORTED, "bed_use_not_implemented", "fixture");
        }
        this.bedRequests.add(request);
        final ControlRequestId requestId = ControlRequestId.random();
        final boolean enter = request.action() == BedAction.ENTER;
        if (!enter) {
            this.bedStatuses.replaceAll((id, status) -> status.actorId().equals(request.actorId())
                && status.state() == ControlState.EXECUTING
                ? new ControlStatus(id, status.actorId(), ControlState.FAILED, "bed_approach_cancelled_by_wake", Instant.now())
                : status);
        }
        this.bedStatuses.put(requestId, new ControlStatus(
            requestId,
            request.actorId(),
            enter ? ControlState.EXECUTING : ControlState.COMPLETED,
            enter ? "approaching_bed" : "awake",
            Instant.now()
        ));
        return ApiResult.accepted(requestId);
    }

    @Override
    public ApiResult<ActorId> look(final LookRequest request) {
        if (this.lookRefusal) {
            return failure(ApiOutcome.CONFLICT, "navigation_active", "a navigation request owns the facing");
        }
        this.looks.put(request.actorId(), request);
        return ApiResult.success(request.actorId());
    }

    @Override
    public ApiResult<ActorId> releaseLook(final PluginKey submitter, final ActorId actorId) {
        if (this.looks.remove(actorId) == null) {
            return failure(ApiOutcome.NOT_FOUND, "look_not_active", "no look is active");
        }
        this.releasedLooks.add(actorId);
        return ApiResult.success(actorId);
    }

    @Override
    public ApiResult<ActorId> engage(final PluginKey submitter, final ActorId actorId, final UUID targetEntityId) {
        this.engagements.put(actorId, targetEntityId);
        if(this.loseEngageReply){throw new IllegalStateException("lost directed engagement reply");}
        return ApiResult.success(actorId);
    }

    @Override
    public ApiResult<ActorId> disengage(final PluginKey submitter, final ActorId actorId) {
        if(this.refuseDisengage){return failure(ApiOutcome.UNAVAILABLE,"disengage_unavailable","fixture");}
        this.engagements.remove(actorId);
        this.disengaged.add(actorId);
        return ApiResult.success(actorId);
    }

    @Override
    public ApiResult<ControlRequestId> consume(final PluginKey submitter, final ActorId actorId) {
        return failure(ApiOutcome.UNSUPPORTED, "consume_unsupported", "fixture");
    }

    @Override
    public ApiResult<ControlRequestId> submitEntityInteraction(final EntityInteractionRequest request) {
        if (this.interactionRefusal != null) {
            return this.interactionRefusal;
        }
        final ControlRequestId requestId = ControlRequestId.random();
        this.interactions.add(request);
        this.interactionIds.add(requestId);
        this.interactionStatuses.put(requestId,new ControlStatus(requestId,request.actorId(),ControlState.EXECUTING,"approaching_entity",Instant.now()));
        this.afterInteractionSubmit.accept(request);
        return ApiResult.accepted(requestId);
    }

    @Override
    public ApiResult<ControlStatus> cancelEntityInteraction(final PluginKey submitter, final ControlRequestId requestId) {
        final int index = this.interactionIds.indexOf(requestId);
        if (index < 0) {
            return failure(ApiOutcome.NOT_FOUND, "entity_interaction_not_found", "fixture");
        }
        final ActorId actorId = this.interactions.get(index).actorId();
        this.cancelledInteractions.add(requestId);
        if(this.interactionCancelPending) { return ApiResult.success(new ControlStatus(requestId,actorId,ControlState.EXECUTING,"taming_cancel_pending",Instant.now())); }
        this.interactionStatuses.put(requestId,new ControlStatus(requestId,actorId,ControlState.CANCELLED,"cancelled",Instant.now()));
        this.events.publish(CoreEventKind.CONTROL, actorId, requestId.value().toString(), "entity_interaction_failed_cancelled");
        return ApiResult.success(new ControlStatus(requestId, actorId, ControlState.CANCELLED, "cancelled", Instant.EPOCH));
    }

    @Override
    public ApiResult<EntityInteractionReceipt> entityInteractionReceipt(final ControlRequestId requestId) {
        final var found=this.interactionReceipts.get(requestId);
        return found==null ? failure(ApiOutcome.UNSUPPORTED,"receipt_unsupported","fixture") : ApiResult.success(found);
    }

    @Override
    public ApiResult<ControlStatus> status(final ControlRequestId requestId) {
        final ControlStatus status = this.bedStatuses.containsKey(requestId) ? this.bedStatuses.get(requestId) : this.interactionStatuses.get(requestId);
        return status == null
            ? failure(ApiOutcome.NOT_FOUND, "control_request_not_found", "fixture")
            : ApiResult.success(status);
    }
}
