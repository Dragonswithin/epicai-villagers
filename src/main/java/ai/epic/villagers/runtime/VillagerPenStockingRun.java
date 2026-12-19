package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.control.ControlRequestId;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.control.ControlState;
import ai.epic.core.api.control.EntityAction;
import ai.epic.core.api.control.EntityLeashSnapshot;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequest;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PickupState;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.villagers.runtime.VillagerPenStockingStore.Family;
import ai.epic.villagers.runtime.VillagerPenStockingStore.Pending;
import ai.epic.villagers.runtime.VillagerPenStockingStore.Session;
import ai.epic.villagers.runtime.VillagerPenStockingStore.Stage;
import ai.epic.villagers.runtime.VillagerPenStockingTruth.Attachment;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.plan.VillagerPlanBlocks;
import ai.epic.villagers.core.VillagerWorldPositions;
import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Advances one farmer's native stocking attempt on the server thread. The store records
 * intent before Core executes movement, gate, leash or pickup requests. After securing
 * the gate while the original animal is still leashed inside, the farmer releases it and
 * can recover only the item identified by Core's release receipt. A stopped attempt also
 * reconciles that exact drop after the gate closes, once the original worker is free.
 * Its cleanup pickup is bounded by its own request deadline. A confirmed reach
 * failure lets the same attempt retry either the exact recovered item or the original
 * detached animal within the original deadline.
 * A worker inside a closed pen opens its assigned gate before approaching an outside animal.
 * With the original lead attached, the farmer walks to the exterior entrance and waits for
 * the native animal on the gate side before requesting the interior route.
 * A forgotten release can finish gate cleanup from the original animal's native detached
 * state. A forgotten entry route uses the original worker and animal's current interior
 * positions and native attachment. A forgotten attach can advance only when the original
 * animal is attached to the current body of the same farmer. These recoveries supply no receipt.
 * An outside animal gets an arrival sample and one delayed server-thread sample of its native
 * movement and ticking state if it remains outside during approach alignment or after the farmer
 * enters. An outside lateral stall permits one grounded correction across the gate centerline.
 */
final class VillagerPenStockingRun {
    private static final ItemKey LEAD=new ItemKey("minecraft:lead");
    private static final long ATTEMPT_MILLIS=120_000L;
    private static final long STALL_SAMPLE_TICKS = 60;
    private final VillagerPenStockingStore store;
    private final ControlService control;
    private final NavigationService navigation;
    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final VillagerAnimalPenBuilding.Cells cells;
    private final Logger logger;
    private Session persisted;
    private Session state;
    private boolean finished;
    private boolean active;
    private String reason="not_advanced";
    private Stage sampledWaitStage;
    private String arrivalEvidence;
    private long arrivalTick;
    private boolean stallRecorded;
    private final java.util.Set<UUID> unsubmitted=new java.util.HashSet<>();

    VillagerPenStockingRun(final Session state, final VillagerPenStockingStore store, final ControlService control,
        final NavigationService navigation, final WorldActionService worldActions, final InventoryService inventory,
        final VillagerAnimalPenBuilding.Cells cells, final Logger logger) {
        this.state=state; this.persisted=state; this.store=store; this.control=control; this.navigation=navigation;
        this.worldActions=worldActions; this.inventory=inventory; this.cells=cells; this.logger=logger;
    }

    Session state() { return this.state; }
    boolean finished() { return this.finished; }
    boolean active() { return this.active; }
    String reason() { return this.reason; }

    void stop() {
        if (this.state.stopping()) return;
        this.cancelPending();
        this.commit(this.state.progress(this.state.stage(),this.state.pending(),true));
        this.active=false;
    }

    void advance(final VillagerAnimalPenStore.Plan pen, final VillagerResidentView worker,
        final boolean canWork, final Instant now) {
        this.active=false;
        if (this.finished || !this.flush()) { return; }
        if (!this.state.pen().equals(pen.id()) || !this.state.world().equals(pen.world())) { this.reason="pen_identity_changed"; return; }
        final boolean same=worker!=null && worker.actorId().value().equals(this.state.actor())
            && worker.resident().identityId().equals(this.state.identity()) && worker.world().getUID().equals(this.state.world());
        if ((!canWork || !same || now.toEpochMilli()-this.state.startedMillis()>ATTEMPT_MILLIS) && !this.state.stopping()) {
            this.stop();
            if (!this.flush()) { return; }
        }
        if (this.state.pending().filter(work->this.unsubmitted.contains(work.intent())).isPresent()) {
            final UUID intent=this.state.pending().orElseThrow().intent();
            if (this.commit(this.state.progress(this.state.stage(),Optional.empty(),this.state.stopping()))) { this.unsubmitted.remove(intent); }
            return; // A known pre-submit SQL failure retries metadata, never a physical operation.
        }
        if (this.state.pending().isPresent() && !this.settlePending(pen,worker,now)) { return; }
        if (!this.flush()) { return; }
        final ApiResult<EntityLeashSnapshot> read=this.control.leashSnapshot(this.state.animal());
        final Attachment attachment=VillagerPenStockingTruth.attachment(this.state,worker,read);
        if (read.value().isEmpty() || !read.value().orElseThrow().target().equals(this.state.animal())
            || !read.value().orElseThrow().position().worldId().equals(this.state.world())) {
            this.reason="animal_native_state_unknown code="+read.code(); return;
        }
        final var animal=read.value().orElseThrow();
        if (animal.state()==EntityLeashSnapshot.State.PENDING) { this.reason="native_attachment_pending"; return; }
        final Optional<Gates> gate=this.gate(pen,worker);
        if (gate.isEmpty()) { this.reason="gate_unavailable_or_changed"; return; }
        if (attachment==Attachment.STALE_CHARACTER || attachment==Attachment.UNKNOWN) {
            // Never give a replacement the old character's action. Metadata can end only after
            // its known request terminated, a real detach/foreign holder, and a closed actual gate.
            if (animal.state()==EntityLeashSnapshot.State.UNLEASHED && gate.orElseThrow().allClosed()) { this.finish(); }
            else { this.reason="worker_identity_or_body_unavailable"; }
            return;
        }
        if (attachment==Attachment.FOREIGN && !this.state.stopping()) {
            if (!this.commit(this.state.progress(Stage.CLOSE_GATE,Optional.empty(),true))) { return; }
        }
        if (this.state.stopping() && this.state.stage()!=Stage.CLOSE_GATE) {
            if (!this.commit(this.state.progress(attachment==Attachment.OURS ? Stage.RELEASE : Stage.CLOSE_GATE,Optional.empty(),true))) { return; }
        }
        switch (this.state.stage()) {
            case ATTACH -> {
                if (attachment==Attachment.OURS) { this.commit(this.state.progress(Stage.OPEN_GATE,Optional.empty(),false)); }
                else if (attachment==Attachment.NONE && canWork) {
                    if (!gate.orElseThrow().allOpen() && worker.position()!=null
                        && (workerInGate(pen,worker) || VillagerPenStockingTruth.inside(pen,VillagerWorldPositions.of(worker.position())))
                        && !VillagerPenStockingTruth.inside(pen,animal.position())) {
                        this.changeGate(pen,worker,true,now);
                    } else {
                        this.interact(false,now);
                    }
                }
                else { this.reason="attachment_not_available"; }
            }
            case OPEN_GATE -> {
                if (attachment!=Attachment.OURS) { this.abandon(); }
                else if (gate.orElseThrow().allOpen()) { this.commit(this.state.progress(Stage.APPROACH_GATE,Optional.empty(),false)); }
                else if (canWork) { this.changeGate(pen,worker,true,now); }
            }
            case APPROACH_GATE, WAIT_AT_GATE, ALIGN_GATE, WAIT_AFTER_ALIGNMENT -> {
                if (attachment != Attachment.OURS) { this.abandon(); }
                else if (VillagerPenStockingTruth.inside(pen, animal.position())) {
                    this.commit(this.state.progress(Stage.RELEASE, Optional.empty(), false));
                } else if (!gate.orElseThrow().allOpen()) {
                    this.commit(this.state.progress(Stage.OPEN_GATE, Optional.empty(), false));
                } else if (this.state.stage() == Stage.APPROACH_GATE && canWork) {
                    this.walk(pen, worker, now);
                } else if (atExteriorEntrance(pen, animal.position())) {
                    this.commit(this.state.progress(Stage.ENTER, Optional.empty(), false));
                } else if (this.state.stage() == Stage.ALIGN_GATE && canWork) {
                    this.submitWalk(worker, now, session -> VillagerPenStockingRequests.alignGate(
                        session, pen, worker, animal.position().x()));
                } else {
                    this.active = canWork;
                    this.reason = "waiting_for_native_animal_at_gate_exterior";
                    this.observeOutsideAnimal(worker, animal, gate.orElseThrow());
                    if (canWork && this.state.stage() == Stage.WAIT_AT_GATE && this.stallRecorded
                        && atExteriorDepth(pen, animal.position())) {
                        this.commit(this.state.progress(Stage.ALIGN_GATE, Optional.empty(), false));
                    }
                }
            }
            case ENTER -> {
                if (attachment!=Attachment.OURS) { this.abandon(); }
                else if (VillagerPenStockingTruth.inside(pen,animal.position())) { this.commit(this.state.progress(Stage.RELEASE,Optional.empty(),false)); }
                else if (canWork && gate.orElseThrow().allOpen()) { this.walk(pen,worker,now); }
                else { this.reason="waiting_for_open_gate_or_free_worker"; }
            }
            case WAIT_FOR_ANIMAL -> {
                if (attachment!=Attachment.OURS) { this.abandon(); }
                else if (VillagerPenStockingTruth.inside(pen,animal.position())) { this.commit(this.state.progress(Stage.RELEASE,Optional.empty(),false)); }
                else {
                    this.reason="owner_arrived_animal_not_inside";
                    this.active=canWork;
                    this.observeOutsideAnimal(worker, animal, gate.orElseThrow());
                }
            }
            case RELEASE -> {
                if (attachment==Attachment.NONE || attachment==Attachment.FOREIGN) { this.commit(this.state.progress(Stage.CLOSE_GATE,Optional.empty(),this.state.stopping())); }
                else if (!canWork) { this.reason="release_waits_for_free_worker"; }
                else if (this.state.stopping()) { this.interact(true,now); }
                else if (!VillagerPenStockingTruth.inside(pen,animal.position())) {
                    final boolean closed=gate.orElseThrow().allClosed();
                    this.commit(this.state.progress(closed ? Stage.RELEASE : Stage.OPEN_GATE,Optional.empty(),closed));
                }
                else if (gate.orElseThrow().allClosed()) { this.interact(true,now); }
                else if (workerInGate(pen,worker)) { this.walk(pen,worker,now); }
                else { this.changeGate(pen,worker,false,now); }
            }
            case CLOSE_GATE -> {
                if (attachment==Attachment.OURS) { this.commit(this.state.progress(Stage.RELEASE,Optional.empty(),this.state.stopping())); }
                else if (gate.orElseThrow().allClosed()) {
                    if (!this.state.stopping() && !VillagerPenStockingTruth.inside(pen,animal.position())) {
                        this.commit(this.state.progress(Stage.CLOSE_GATE,Optional.empty(),true));
                        this.reason="released_animal_not_inside";
                    } else if (this.state.releasedLead().isEmpty()) {
                        this.finish();
                    } else if (canWork) {
                        this.recoverLead(worker,now);
                    } else {
                        this.reason="lead_pickup_waits_for_free_worker";
                    }
                }
                else if (canWork) {
                    if (workerInGate(pen,worker)) this.walk(pen,worker,now);
                    else this.changeGate(pen,worker,false,now);
                }
                else { this.reason="close_waits_for_free_worker"; }
            }
            case REVIEW -> this.reason="physical_intent_needs_reconciliation";
        }
    }

    /** Emits one joined trace for a sustained wait using the same native holder and target IDs. */
    private void observeOutsideAnimal(final VillagerResidentView worker, final EntityLeashSnapshot animal,
        final Gates gates) {
        if (this.sampledWaitStage != this.state.stage()) {
            this.sampledWaitStage = this.state.stage();
            this.arrivalEvidence = null;
            this.stallRecorded = false;
        }
        if (this.stallRecorded) return;
        if (this.arrivalEvidence == null) {
            this.arrivalTick = animal.tick();
            this.arrivalEvidence = this.outsideAnimalEvidence(worker, animal, gates);
        } else if (animal.tick() - this.arrivalTick >= STALL_SAMPLE_TICKS) {
            this.stallRecorded = true;
            this.logger.info("Farmer pen stocking stalled outside pen=" + this.state.pen() + " actor="
                + this.state.actor() + " animal=" + animal.target() + " stage=" + this.sampledWaitStage
                + " arrival={" + this.arrivalEvidence
                + "} delayed={" + this.outsideAnimalEvidence(worker, animal, gates) + "}");
        }
    }

    private String outsideAnimalEvidence(final VillagerResidentView worker, final EntityLeashSnapshot animal,
        final Gates gates) {
        final String position = "tick=" + animal.tick() + " holder=" + animal.holder().orElseThrow()
            + " farmer=" + worker.position() + " animalPosition=" + animal.position() + " openGates=" + gates.open();
        final var server = org.bukkit.Bukkit.getServer();
        final var entity = server == null ? null : server.getEntity(animal.target());
        if (!(entity instanceof org.bukkit.entity.Mob mob) || !mob.getWorld().getUID().equals(this.state.world())) {
            return position + " nativeMob=unavailable";
        }
        return position + " ticking=" + mob.isTicking() + " ageTicks=" + mob.getTicksLived()
            + " aware=" + mob.isAware() + " ai=" + mob.hasAI() + " frozen=" + mob.isFrozen()
            + " path=" + mob.getPathfinder().hasPath() + " velocity=" + mob.getVelocity()
            + " box=" + mob.getBoundingBox();
    }

    private record Gates(java.util.List<Boolean> open) {
        boolean allOpen() { return this.open.stream().allMatch(Boolean::booleanValue); }
        boolean allClosed() { return this.open.stream().noneMatch(Boolean::booleanValue); }
        int next(boolean wanted) { for(int index=0;index<this.open.size();index++) { if(this.open.get(index)!=wanted) { return index; } } return -1; }
    }
    private Optional<Gates> gate(final VillagerAnimalPenStore.Plan pen, final VillagerResidentView worker) {
        if (worker==null || !worker.world().getUID().equals(pen.world())) { return Optional.empty(); }
        final java.util.List<Boolean> open=new java.util.ArrayList<>();
        for(var gate:pen.gates()) {
            final var data=this.cells.data(worker.world(),gate.x(),gate.y(),gate.z()).filter(value->VillagerPlanBlocks.key(value).equals(pen.gate()));
            if(data.isEmpty() || !data.orElseThrow().contains("open=true") && !data.orElseThrow().contains("open=false")) { return Optional.empty(); }
            open.add(data.orElseThrow().contains("open=true"));
        }
        return Optional.of(new Gates(java.util.List.copyOf(open)));
    }

    private void abandon() { this.commit(this.state.progress(Stage.CLOSE_GATE,Optional.empty(),true)); }

    private boolean prepare(final Family family, final Instant now) {
        final UUID intent=UUID.randomUUID();
        final boolean saved=this.commit(this.state.progress(this.state.stage(),Optional.of(new Pending(family,intent,
            family==Family.WORLD || family==Family.WORLD_SECOND_GATE ? Optional.of(intent) : Optional.empty(),now.toEpochMilli())),this.state.stopping()));
        if (!saved) { this.unsubmitted.add(intent); }
        return saved;
    }

    private void interact(final boolean release, final Instant now) {
        if (!release && this.inventory.snapshot(new ActorId(this.state.actor())).value()
            .map(snapshot->snapshot.aggregateCounts().getOrDefault(LEAD,0)>0).orElse(false)==false) {
            this.reason="real_unreserved_lead_unavailable"; return;
        }
        if (!this.prepare(Family.CONTROL,now)) { return; }
        if (!release && !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY,new ActorId(this.state.actor()),Optional.of(LEAD)).succeeded()) {
            this.refused("real_lead_unavailable"); return;
        }
        final var result=this.control.submitEntityInteraction(VillagerPenStockingRequests.animal(this.state,release));
        this.accepted(result.value().map(ControlRequestId::value),result.code());
    }

    private void recoverLead(final VillagerResidentView worker, final Instant now) {
        final var entity=org.bukkit.Bukkit.getEntity(this.state.releasedLead().orElseThrow());
        if (!(entity instanceof org.bukkit.entity.Item item) || !item.getWorld().equals(worker.world())
            || !item.getItemStack().equals(new org.bukkit.inventory.ItemStack(org.bukkit.Material.LEAD))
            || item.getOwner()!=null || item.getThrower()!=null) {
            this.finish();
            return;
        }
        if (item.getPickupDelay()>0) {
            this.active=true;
            this.reason="waiting_for_native_lead_pickup_delay";
            return;
        }
        if (!this.prepare(Family.PICKUP,now)) { return; }
        final var result=this.inventory.submitPickup(new PickupRequest(VillagerOwnership.PLUGIN_KEY,worker.actorId(),
            this.state.releasedLead(),Optional.of(LEAD),16,1,Optional.empty(),Optional.empty()));
        this.accepted(result.value().map(PickupRequestId::value),result.code());
    }

    private void changeGate(final VillagerAnimalPenStore.Plan pen, final VillagerResidentView worker, final boolean open, final Instant now) {
        final var gates=this.gate(pen,worker);
        if(gates.isEmpty()) { this.reason="gate_unavailable_or_changed";return; }
        final int index=gates.orElseThrow().next(open);
        if(index<0) { return; }
        if (!this.prepare(index==0 ? Family.WORLD : Family.WORLD_SECOND_GATE,now)) { return; }
        final var result=this.worldActions.submit(VillagerPenStockingRequests.gate(this.state,pen,worker,open,now));
        this.accepted(result.value().map(WorldActionRequestId::value),result.code());
    }

    private void walk(final VillagerAnimalPenStore.Plan pen, final VillagerResidentView worker, final Instant now) {
        this.submitWalk(worker, now, session -> session.stage() == Stage.APPROACH_GATE
            ? VillagerPenStockingRequests.approachGate(session, pen, worker)
            : VillagerPenStockingRequests.enter(session, pen, worker));
    }

    private void submitWalk(final VillagerResidentView worker, final Instant now,
        final java.util.function.Function<Session, ai.epic.core.api.navigation.NavigationRequest> request) {
        // Carried permission is actor-wide. An unrelated old GO_TO lease must never allow this
        // different persisted stocking key to consume a boat, even after uncertain withdrawal.
        if(!VillagerBoatTravel.loadedOnlyForKeyedGoal(this.navigation,worker.actorId())) {
            this.reason="carried_permission_withdrawal_unconfirmed";return;
        }
        if (!this.prepare(Family.NAVIGATION,now)) { return; }
        final var result = this.navigation.submit(request.apply(this.state));
        this.accepted(result.value().map(NavigationRequestId::value),result.code());
    }

    private void accepted(final Optional<UUID> id, final String code) {
        if (id.isEmpty()) { this.refused("submission_refused "+code); return; }
        final var next=this.state.progress(this.state.stage(),Optional.of(this.state.pending().orElseThrow().accepted(id.orElseThrow())),this.state.stopping());
        // A physical acceptance cannot be forgotten if saving its id fails. Retry metadata only.
        this.state=next;
        if (this.flush()) { this.active=true; this.reason="accepted "+code; }
    }

    private void refused(final String why) {
        this.commit(this.state.progress(Stage.CLOSE_GATE,Optional.empty(),true));
        this.reason=why;
    }

    private boolean settlePending(final VillagerAnimalPenStore.Plan pen, final VillagerResidentView worker, final Instant now) {
        final var pending=this.state.pending().orElseThrow();
        if (pending.family()==Family.PICKUP) { return this.settleLeadPickup(pending,now); }
        if (pending.request().isEmpty()) { this.reason="submission_outcome_unknown"; return false; }
        final boolean cleanup = this.state.stage()==Stage.RELEASE || this.state.stage()==Stage.CLOSE_GATE;
        if ((this.state.stopping() && !cleanup) || now.toEpochMilli()-pending.sinceMillis()>ATTEMPT_MILLIS) {
            this.cancelPending();
        }
        final UUID request=pending.request().orElseThrow();
        final ActorId actor=new ActorId(this.state.actor());
        final boolean matching=switch (pending.family()) {
            case CONTROL -> this.state.stage()==Stage.ATTACH || this.state.stage()==Stage.RELEASE;
            case NAVIGATION -> this.state.stage()==Stage.APPROACH_GATE || this.state.stage()==Stage.ALIGN_GATE
                || this.state.stage()==Stage.ENTER || cleanup;
            case PICKUP -> false;
            case WORLD,WORLD_SECOND_GATE -> this.state.stage()==Stage.ATTACH
                || this.state.stage()==Stage.OPEN_GATE || cleanup;
        };
        if (!matching) { this.reason="pending_stage_mismatch"; return false; }
        boolean completed=false, failed=false;
        Optional<UUID> releasedLead=this.state.releasedLead();
        switch (pending.family()) {
            case CONTROL -> {
                final var report=this.control.status(new ControlRequestId(request));
                if (report.outcome()==ApiOutcome.NOT_FOUND && report.code().equals("control_request_not_found")) {
                    final var leash=this.control.leashSnapshot(this.state.animal());
                    if (this.state.stage()==Stage.RELEASE && this.originalAnimalDetached(leash)) {
                        return this.commit(this.state.progress(Stage.CLOSE_GATE,Optional.empty(),this.state.stopping()));
                    }
                    if (this.state.stage()==Stage.ATTACH && VillagerPenStockingTruth.attachment(this.state,worker,leash)==Attachment.OURS) {
                        final var next=this.state.stopping() ? Stage.RELEASE : Stage.OPEN_GATE;
                        return this.commit(this.state.progress(next,Optional.empty(),this.state.stopping()));
                    }
                }
                final var status=report.value();
                if (status.isEmpty() || !status.orElseThrow().actorId().equals(actor) || !status.orElseThrow().requestId().value().equals(request)) { this.reason="interaction_status_unknown"; return false; }
                final var state=status.orElseThrow().state();
                failed=state==ControlState.FAILED || state==ControlState.CANCELLED;
                completed=state==ControlState.COMPLETED;
                if (state == ControlState.FAILED && this.state.stage() == Stage.ATTACH && !this.state.stopping()
                    && "target_out_of_reach".equals(status.orElseThrow().detailCode())
                    && VillagerPenStockingTruth.attachment(this.state, worker,
                        this.control.leashSnapshot(this.state.animal())) == Attachment.NONE) {
                    return this.commit(this.state.progress(Stage.ATTACH, Optional.empty(), false));
                }
                if (completed) {
                    final var receipt=this.control.entityInteractionReceipt(new ControlRequestId(request)).value();
                    final EntityAction expected=this.state.stage()==Stage.RELEASE ? EntityAction.RELEASE_LEAD : EntityAction.USE_HELD_ITEM;
                    if (receipt.isEmpty() || !receipt.orElseThrow().actorId().equals(actor) || !receipt.orElseThrow().requestId().value().equals(request)
                        || !receipt.orElseThrow().target().equals(Optional.of(this.state.animal())) || receipt.orElseThrow().action()!=expected
                        || (expected==EntityAction.USE_HELD_ITEM ? !receipt.orElseThrow().effect().equals("leashed")
                            : !RELEASE_EFFECTS.contains(receipt.orElseThrow().effect()))) {
                        this.reason="interaction_receipt_unknown_or_mismatched"; return false;
                    }
                    if (expected==EntityAction.RELEASE_LEAD) {
                        releasedLead=receipt.orElseThrow().releasedLeadItem();
                    }
                    this.logger.info("Farmer pen stocking "+this.state.pen()+" identity="+this.state.identity()+" actual interaction: "+receipt.orElseThrow());
                }
            }
            case NAVIGATION -> {
                final var report=this.navigation.status(new NavigationRequestId(request));
                if (report.outcome()==ApiOutcome.NOT_FOUND && report.code().equals("navigation_request_not_found")) {
                    if (this.state.stage()==Stage.ENTER && this.originalPairInside(pen,worker)) {
                        return this.commit(this.state.progress(Stage.WAIT_FOR_ANIMAL,Optional.empty(),this.state.stopping()));
                    }
                    if (cleanup && worker!=null && worker.position()!=null
                        && worker.actorId().value().equals(this.state.actor())
                        && worker.world().getUID().equals(this.state.world())
                        && worker.resident().identityId().equals(this.state.identity()) && !workerInGate(pen,worker)) {
                        return this.commit(this.state.progress(this.state.stage(),Optional.empty(),this.state.stopping()));
                    }
                }
                final var status=report.value();
                if (status.isEmpty() || !status.orElseThrow().actorId().equals(actor) || !status.orElseThrow().requestId().value().equals(request)) { this.reason="route_status_unknown"; return false; }
                completed=status.orElseThrow().state()==NavigationState.ARRIVED;
                failed=status.orElseThrow().state()==NavigationState.FAILED || status.orElseThrow().state()==NavigationState.CANCELLED;
            }
            case WORLD,WORLD_SECOND_GATE -> {
                final var status=this.worldActions.status(new WorldActionRequestId(request)).value();
                if (status.isEmpty() || !status.orElseThrow().actorId().equals(actor) || !status.orElseThrow().requestId().value().equals(request)
                    || status.orElseThrow().state()==WorldActionState.REVIEW_REQUIRED) {
                    this.reason="gate_status_unknown_or_review"; return false;
                }
                completed=status.orElseThrow().state()==WorldActionState.COMPLETED;
                failed=status.orElseThrow().state()==WorldActionState.FAILED;
                if (completed) {
                    final var receipt=this.worldActions.receipt(new WorldActionRequestId(request)).value();
                    final int index=pending.family()==Family.WORLD_SECOND_GATE ? 1 : 0;
                    if(index>=pen.gates().size()) { this.reason="gate_intent_target_unavailable";return false; }
                    final var gate=pen.gates().get(index);
                    if (receipt.isEmpty() || !receipt.orElseThrow().actorId().equals(actor) || !receipt.orElseThrow().requestId().value().equals(request)
                        || receipt.orElseThrow().kind()!=ai.epic.core.api.world.WorldActionKind.USE_BLOCK
                        || !receipt.orElseThrow().target().worldId().equals(this.state.world())
                        || (int)Math.floor(receipt.orElseThrow().target().x())!=gate.x()
                        || (int)Math.floor(receipt.orElseThrow().target().y())!=gate.y()
                        || (int)Math.floor(receipt.orElseThrow().target().z())!=gate.z()) { this.reason="gate_receipt_unknown_or_mismatched"; return false; }
                }
            }
        }
        if (failed) { return this.commit(this.state.progress(Stage.RELEASE,Optional.empty(),true)); }
        if (!completed) { this.active=true; this.reason="physical_step_active"; return false; }
        final Stage next=switch(this.state.stage()) {
            case ATTACH -> this.state.stopping() ? Stage.RELEASE
                : pending.family()==Family.CONTROL ? Stage.OPEN_GATE : Stage.ATTACH;
            case OPEN_GATE -> this.state.stopping() ? Stage.RELEASE : pen.wide() ? Stage.OPEN_GATE : Stage.APPROACH_GATE;
            case APPROACH_GATE -> Stage.WAIT_AT_GATE;
            case ALIGN_GATE -> Stage.WAIT_AFTER_ALIGNMENT;
            case ENTER -> Stage.WAIT_FOR_ANIMAL;
            case RELEASE -> pending.family()==Family.CONTROL ? Stage.CLOSE_GATE : Stage.RELEASE;
            case CLOSE_GATE -> Stage.CLOSE_GATE;
            default -> Stage.REVIEW;
        };
        final boolean savedRelease = this.state.stage()==Stage.RELEASE && releasedLead.isPresent();
        final boolean persisted = this.commit(this.state.progress(next,Optional.empty(),this.state.stopping()).withReleasedLead(releasedLead));
        // Keep the worker reserved until the next duty acts on the durable lead and gate state.
        if (persisted && savedRelease) this.active=true;
        return persisted && !savedRelease;
    }
    /** A grounded-side sample keeps the animal clear of the corner before the worker crosses. */
    static boolean atExteriorEntrance(final VillagerAnimalPenStore.Plan pen,
        final ai.epic.core.api.WorldPosition position) {
        final double gateX = pen.site().minX() + 3.5;
        return atExteriorDepth(pen, position)
            && Math.abs(position.x() - gateX) <= (pen.wide() ? 2.25 : 1.75);
    }

    private static boolean atExteriorDepth(final VillagerAnimalPenStore.Plan pen,
        final ai.epic.core.api.WorldPosition position) {
        final double northEdge = pen.site().minZ();
        return position.worldId().equals(pen.world())
            && Math.abs(position.y() - pen.site().feetY()) <= 0.75
            && position.z() >= northEdge - 7.0 && position.z() <= northEdge - 0.75;
    }

    private static boolean workerInGate(VillagerAnimalPenStore.Plan pen, VillagerResidentView worker) {
        final var at = worker.position();
        return at != null && pen.gates().stream().anyMatch(gate ->
            at.getBlockX() == gate.x() && at.getBlockZ() == gate.z()
                && Math.abs(at.getY() - gate.y()) < 1.5D);
    }

    private boolean originalPairInside(VillagerAnimalPenStore.Plan pen,VillagerResidentView worker) {
        if (worker==null || worker.position()==null
            || !VillagerPenStockingTruth.inside(pen,VillagerWorldPositions.of(worker.position()))) return false;
        final var read=this.control.leashSnapshot(this.state.animal());
        return VillagerPenStockingTruth.attachment(this.state,worker,read)==Attachment.OURS
            && VillagerPenStockingTruth.inside(pen,read.value().orElseThrow().position());
    }

    private boolean originalAnimalDetached(ApiResult<EntityLeashSnapshot> leash) {
        return leash.value().filter(animal ->
            animal.target().equals(this.state.animal()) && animal.position().worldId().equals(this.state.world())
                && animal.state()==EntityLeashSnapshot.State.UNLEASHED).isPresent();
    }

    private boolean settleLeadPickup(final Pending pending, final Instant now) {
        if (this.state.stage()!=Stage.CLOSE_GATE) {
            this.reason="pending_stage_mismatch";
            return false;
        }
        final boolean expired=now.toEpochMilli()-pending.sinceMillis()>ATTEMPT_MILLIS;
        if (pending.request().isPresent()) {
            final var request=new PickupRequestId(pending.request().orElseThrow());
            if (expired) { this.cancelPending(); }
            final var status=this.inventory.pickupStatus(request).value();
            if (status.isPresent()) {
                final var pickup=status.orElseThrow();
                if (!pickup.actorId().value().equals(this.state.actor())) {
                    this.reason="lead_pickup_actor_mismatch";
                    return false;
                }
                if (pickup.state()==PickupState.COMPLETED) {
                    final var receipt=this.inventory.pickupReceipt(request).value();
                    if (receipt.isEmpty() || !receipt.orElseThrow().actorId().equals(pickup.actorId())
                        || !this.state.releasedLead().equals(Optional.of(receipt.orElseThrow().itemEntity()))
                        || !receipt.orElseThrow().item().key().equals(LEAD) || receipt.orElseThrow().item().amount()!=1) {
                        this.reason="lead_pickup_receipt_unknown_or_mismatched";
                        return false;
                    }
                    this.logger.info("Farmer pen stocking "+this.state.pen()+" recovered released lead "+receipt.orElseThrow());
                } else if (pickup.state()==PickupState.FAILED && "item_out_of_reach".equals(pickup.detailCode())
                    && !this.state.stopping() && this.state.releasedLead().equals(pickup.itemEntity())) {
                    if (this.commit(this.state.progress(Stage.CLOSE_GATE,Optional.empty(),false))) {
                        this.active=true;
                        this.reason="retry_original_released_lead";
                    }
                    return false;
                } else if (pickup.state()!=PickupState.CANCELLED && pickup.state()!=PickupState.FAILED) {
                    this.active=true;
                    this.reason="lead_pickup_active";
                    return false;
                }
            } else if (!expired) {
                this.reason="lead_pickup_status_unknown";
                return false;
            }
        } else if (!expired) {
            this.reason="lead_pickup_submission_unknown";
            return false;
        }
        return this.commit(this.state.progress(Stage.CLOSE_GATE,Optional.empty(),this.state.stopping()).withReleasedLead(Optional.empty()));
    }

    private static final java.util.Set<String> RELEASE_EFFECTS=java.util.Set.of("unleashed_drop_requested","unleashed_without_drop");

    private void cancelPending() {
        this.state.pending().filter(work->work.request().isPresent()).ifPresent(work->{
            final UUID request=work.request().orElseThrow();
            switch(work.family()) {
                case PICKUP -> this.inventory.cancelPickup(VillagerOwnership.PLUGIN_KEY,new PickupRequestId(request));
                case CONTROL -> this.control.cancelEntityInteraction(VillagerOwnership.PLUGIN_KEY,new ControlRequestId(request));
                case NAVIGATION -> this.navigation.cancel(VillagerOwnership.PLUGIN_KEY,new ActorId(this.state.actor()),new NavigationRequestId(request));
                case WORLD,WORLD_SECOND_GATE -> this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY,new WorldActionRequestId(request));
            }
        });
    }

    private boolean commit(final Session next) { this.state=next; return this.flush(); }
    private boolean flush() {
        if (this.state.equals(this.persisted)) { return true; }
        try { this.store.save(this.persisted,this.state); this.persisted=this.state; return true; }
        catch (IOException failure) { this.reason="metadata_write_failed"; return false; }
    }
    private void finish() {
        try {
            this.store.delete(this.persisted); this.finished=true;
            this.reason=this.state.stopping() ? "stopped_no_owned_leash_gate_closed" : "actual_detached_gate_closed";
        } catch (IOException failure) { this.reason="completion_metadata_write_failed"; }
    }
}
