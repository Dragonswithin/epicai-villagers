package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.plan.VillagerPlanBlocks;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Farmers build recorded physical pens with carried materials and Core-authorized operations.
 * On the server thread a fully supplied, supported plan can claim the next free farm-work turn.
 * Pending placements retain their existing receipt, cancellation and settlement ownership. A verified
 * commit retains the farm turn until the next supported scan can decide whether work remains.
 *
 * <p>A gate read open is shut by a farmer only once it has stood open for {@link #GATE_OPEN_TICKS}. Core opens a gate
 * for a body walking through and shuts it behind that body, so a gate open for a moment is a walk in progress, and
 * claiming the walker to shut it ends the walk that would have taken it out (live 2026-11-29: Stonefield's farmer was
 * sent to its sheep pen's gate 11 times in two minutes, each use finding the gate already shut, and stayed inside
 * 34 minutes). Until then the pen keeps its built mark and nobody is claimed.</p>
 */
final class VillagerAnimalPenBuilding {
    interface Cells { Optional<String> data(World world,int x,int y,int z); }
    private static final Set<String> AIR=Set.of("minecraft:air","minecraft:cave_air","minecraft:void_air");
    /** How long a gate must stand open before a farmer is sent to shut it: longer than a walk holds one open. */
    static final long GATE_OPEN_TICKS=200L;
    private static final Set<String> VEGETATION=Set.of("minecraft:short_grass","minecraft:tall_grass","minecraft:fern","minecraft:large_fern");
    private record Step(WorldActionKind kind,int x,int y,int z,String expected,Optional<ItemKey> item,Optional<String> state,Optional<ItemKey> needed) { }
    private record Scan(Optional<Step> step,Map<ItemKey,Integer> missing,String blocked) { }
    /** One plan’s material bill, which may be read while its farmer is busy. */
    private record Need(UUID identity,UUID plan,List<VillagerWish> wishes) { }

    private final VillagerAnimalPenPlans plans;
    private final VillagerAnimalPenSites sites;
    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final CapabilityService capabilities;
    private final Cells cells;
    private final Supplier<Set<UUID>> knownIdentities;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<ActorId,Need> needs=new HashMap<>();
    private final Set<ActorId> active=new HashSet<>();
    private final Set<ActorId> ready=new HashSet<>();
    private final Set<UUID> unsubmitted=new HashSet<>();
    private final Map<UUID,Long> restUntil=new HashMap<>();
    private final Map<UUID,String> said=new HashMap<>();
    /** The tick each pen's gate was first read open in its present unbroken spell, by plan. */
    private final Map<UUID,Long> gateOpenSince=new HashMap<>();
    private long nextCheck;
    private java.util.function.Supplier<Set<UUID>> stocking=Set::of;
    void stocking(final java.util.function.Supplier<Set<UUID>> plans) { this.stocking=java.util.Objects.requireNonNull(plans,"plans"); }
    /** Current physical enclosure result from server-thread reads of already loaded terrain. */
    enum Enclosure { CLOSED, UNAVAILABLE, OPEN }

    boolean closedEnclosure(final VillagerAnimalPenStore.Plan plan, final World world) {
        return this.enclosure(plan,world)==Enclosure.CLOSED;
    }

    Enclosure enclosure(final VillagerAnimalPenStore.Plan plan, final World world) {
        final var support=this.sites.support(world,plan.site(),plan.wide());
        if (support==VillagerAnimalPenSites.Support.UNAVAILABLE) return Enclosure.UNAVAILABLE;
        if (support==VillagerAnimalPenSites.Support.CHANGED) return Enclosure.OPEN;
        final var scan=this.scan(world,plan);
        if (scan.blocked().equals("unloaded_fence_line")) return Enclosure.UNAVAILABLE;
        if (!scan.blocked().isEmpty() || scan.step().isPresent()) return Enclosure.OPEN;
        for (var gate:plan.gates()) {
            final var data=this.cells.data(world,gate.x(),gate.y(),gate.z());
            if (data.isEmpty()) return Enclosure.UNAVAILABLE;
            final String observed=data.orElseThrow();
            if (!VillagerPlanBlocks.key(observed).equals(plan.gate()) || !observed.contains("open=false")) {
                return Enclosure.OPEN;
            }
        }
        return Enclosure.CLOSED;
    }

    VillagerAnimalPenBuilding(final VillagerAnimalPenPlans plans, final VillagerAnimalPenSites sites,
        final WorldActionService worldActions, final InventoryService inventory, final CapabilityService capabilities,
        final Cells cells, final Supplier<Set<UUID>> knownIdentities, final Consumer<ActorId> release,
        final Supplier<Instant> clock, final Logger logger) {
        this.plans=plans; this.sites=sites; this.worldActions=worldActions; this.inventory=inventory; this.capabilities=capabilities;
        this.cells=cells; this.knownIdentities=knownIdentities; this.release=release; this.clock=clock; this.logger=logger;
    }

    static Cells paper() {
        return (world,x,y,z)->world.isChunkLoaded(x>>4,z>>4) && y>=world.getMinHeight() && y<world.getMaxHeight()
            ? Optional.of(world.getBlockAt(x,y,z).getBlockData().getAsString()) : Optional.empty();
    }

    Set<ActorId> nextFarmTurn() {
        var result = new HashSet<>(this.ready);
        result.addAll(this.active);
        return Set.copyOf(result);
    }

    Set<ActorId> activeActorIds() { return Set.copyOf(this.active); }
    List<VillagerWish> wishes(final ActorId actor) { return Optional.ofNullable(this.needs.get(actor)).map(Need::wishes).orElse(List.of()); }
    String lastWait(final UUID plan) { return this.said.getOrDefault(plan,"none_recorded"); }

    void tick(final long tick, final VillagerResidentCapture capture, final boolean enabled,
        final Set<String> alarmed, final Set<ActorId> busy, final Set<ActorId> atTheEdge) {
        this.active.clear();
        for (var plan:this.plans.all()) {
            if (plan.work().isEmpty()) { continue; }
            if (!enabled) {
                this.cancel(plan,tick);
                if (this.plans.plan(plan.id()).orElseThrow().work().isEmpty()) { continue; }
            }
            final var work=plan.work().orElseThrow();
            if (this.settle(plan,tick)) { continue; }
            final ActorId actor=new ActorId(work.actor());
            final var view=capture.byActor(actor).filter(found->found.resident().identityId().equals(work.identity()));
            if (!enabled || capture.complete() && (view.isEmpty() || view.orElseThrow().phase()!=VillagerDailyPhase.ACTIVE
                || view.orElseThrow().onDuty() || alarmed.contains(plan.village()) || atTheEdge.contains(actor)
                || busy.contains(actor)) || this.clock.get().toEpochMilli()-work.submittedAtMillis()>120_000L) {
                this.cancel(plan,tick);
            }
        }
        final var known=this.knownIdentities.get();
        this.needs.values().removeIf(need->!known.contains(need.identity()) || this.plans.all().stream()
            .noneMatch(plan->plan.id().equals(need.plan()) && !plan.built()));
        if (!enabled || !capture.complete()) this.ready.clear();
        if (!enabled) { this.needs.clear(); return; }
        if (!this.plans.readable() || !capture.complete() || tick<this.nextCheck) { return; }
        this.nextCheck=tick+20;
        this.ready.clear();
        for (var village:capture.villages().values().stream().sorted(Comparator.comparing(VillagerResidentCapture.Village::key)).toList()) {
            for (var plan:this.plans.plans(village.key())) {
                if (this.stocking.get().contains(plan.id())) { continue; }
                if (!plan.world().equals(village.world().getUID()) || plan.work().isPresent() || tick<this.restUntil.getOrDefault(plan.id(),Long.MIN_VALUE)) { continue; }
                if (Math.abs(plan.site().feetY()-village.center().getY())>VillagerFarmSites.MAX_CLIMB) { this.say(plan,"outside_current_height_band"); continue; }
                if (!this.sites.supported(village.world(),plan.site(),plan.wide())) { this.say(plan,"support_unavailable_or_changed"); continue; }
                final Scan scan=this.scan(village.world(),plan);
                if (!scan.blocked().isEmpty()) { this.say(plan,scan.blocked()); continue; }
                final boolean gateOpen=scan.step().map(step->step.kind()==WorldActionKind.USE_BLOCK).orElse(false);
                if (!gateOpen) { this.gateOpenSince.remove(plan.id()); }
                else if (tick<this.gateOpenSince.computeIfAbsent(plan.id(),id->tick)+GATE_OPEN_TICKS) { continue; }
                if (scan.step().isEmpty()) {
                    if (!plan.built() && this.plans.built(plan,true)) {
                        this.logger.info("Farmer pen "+plan.id()+" for "+plan.animal()+" is observed enclosed with its gate shut; no inventory credit.");
                    }
                    continue;
                }
                if (plan.built() && !this.plans.built(plan,false)) { continue; }
                final java.util.function.Predicate<VillagerResidentView> freeToBuild =
                    view -> !busy.contains(view.actorId()) && !this.active.contains(view.actorId());
                final var worker=capture.residents().stream().filter(view->view.villageKey().equals(village.key()))
                    .filter(view->VillagerRolePolicyCatalog.isCropFarmerRole(view.resident().owner().professionId()))
                    .filter(view->view.phase()==VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position()!=null
                        && Math.abs(view.position().getY()-village.center().getY())<=VillagerFarmSites.MAX_CLIMB)
                    .filter(view->!alarmed.contains(village.key()) && !atTheEdge.contains(view.actorId()))
                    .filter(view->this.capabilities.availability(view.actorId(),ActorCapability.BLOCK_PLACEMENT).value()
                        .map(CapabilityAvailability::available).orElse(false))
                    .min(Comparator.comparing((VillagerResidentView view) -> !freeToBuild.test(view))
                        .thenComparing(view -> view.resident().identityId().toString()));
                if (worker.isEmpty()) { this.say(plan,"no_free_active_farmer"); continue; }
                final var view=worker.orElseThrow();
                final var carried=this.inventory.snapshot(view.actorId()).value();
                if (carried.isEmpty()) { this.say(plan,"inventory_unavailable"); continue; }
                final var held=carried.orElseThrow().aggregateCounts();
                final List<VillagerWish> missing=scan.missing().entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.comparing(ItemKey::value)))
                    .filter(entry->held.getOrDefault(entry.getKey(),0)<entry.getValue())
                    .map(entry->new VillagerWish(VillagerWishKind.NEED,VillagerWishPurpose.BUILDING,List.of(entry.getKey()),entry.getValue(),
                        held.getOrDefault(entry.getKey(),0),"a farmer needs real fence and gate materials for its village's animal pen")).toList();
                this.needs.entrySet().removeIf(entry->entry.getValue().plan().equals(plan.id()) && !entry.getKey().equals(view.actorId()));
                this.needs.put(view.actorId(),new Need(view.resident().identityId(),plan.id(),missing));
                if (!freeToBuild.test(view)) {
                    if (missing.isEmpty() && carried.orElseThrow().detailsComplete()) this.ready.add(view.actorId());
                    this.say(plan,"no_free_active_farmer");
                    continue;
                }
                final var step=scan.step().orElseThrow();
                if (step.needed().isPresent() && held.getOrDefault(step.needed().orElseThrow(),0)<=0) { this.say(plan,"waiting_for_real_materials"); continue; }
                this.request(view,plan,step,tick);
                return; // One physical submission per pass; never a catch-up construction burst.
            }
        }
    }

    /** An unknown/review result pauses this plan, without claiming the resident's free body. */
    private boolean settle(final VillagerAnimalPenStore.Plan plan, final long tick) {
        final var work=plan.work().orElseThrow();
        if (this.unsubmitted.contains(work.request())) {
            if (this.plans.work(plan,Optional.empty())) { this.unsubmitted.remove(work.request()); }
            return true;
        }
        final var id=new WorldActionRequestId(work.request());
        final var status=this.worldActions.status(id);
        if (status.value().isEmpty()) { this.say(plan,"pending_result_unknown code="+status.code()); return true; }
        final var state=status.value().orElseThrow();
        if (!state.actorId().value().equals(work.actor())) { this.say(plan,"pending_actor_mismatch"); return true; }
        if (state.state()==WorldActionState.FAILED) {
            this.restUntil.put(plan.id(),tick+100);
            this.plans.work(plan,Optional.empty());
            this.say(plan,"step_failed "+state.detailCode());
            return true;
        }
        if (state.state()==WorldActionState.COMPLETED) {
            final var receipt=this.worldActions.receipt(id).value();
            if (receipt.isEmpty()) { this.say(plan,"completed_receipt_unavailable"); return true; }
            final var done=receipt.orElseThrow();
            if (!done.actorId().value().equals(work.actor()) || !done.requestId().equals(id) || !done.target().worldId().equals(plan.world())
                || !plan.site().contains((int)Math.floor(done.target().x()),(int)Math.floor(done.target().z()))
                || done.target().y()<plan.site().feetY() || done.target().y()>plan.site().feetY()+1) {
                this.say(plan,"completed_receipt_mismatch"); return true;
            }
            if (this.plans.work(plan,Optional.empty())) {
                this.ready.add(done.actorId());
                this.logger.info("Farmer pen "+plan.id()+" actual committed step: "+done);
            }
            return true;
        }
        if (state.state()==WorldActionState.REVIEW_REQUIRED) { this.say(plan,"pending_core_review_required"); return true; }
        this.active.add(new ActorId(work.actor()));
        return false;
    }

    private void request(final VillagerResidentView view, final VillagerAnimalPenStore.Plan plan, final Step step, final long tick) {
        final UUID request=UUID.randomUUID();
        final var work=new VillagerAnimalPenStore.Work(request,view.actorId().value(),view.resident().identityId(),this.clock.get().toEpochMilli());
        if (!this.plans.work(plan,Optional.of(work))) { return; }
        if (step.item().isPresent() && !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY,view.actorId(),step.item()).succeeded()) {
            this.unsubmitted.add(request);
            if (this.plans.work(plan,Optional.empty())) { this.unsubmitted.remove(request); }
            return;
        }
        this.release.accept(view.actorId());
        final var submitted=this.worldActions.submit(new WorldActionRequest(new WorldActionRequestId(request),view.actorId(),step.kind(),
            VillagerWorldPositions.blockCenter(view.world(),step.x(),step.y(),step.z()),step.item(),step.expected(),
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY,view.snapshot().ownerKey(),Set.of(step.kind()),
                "villagers_animal_pen",this.clock.get().plusSeconds(90)),
            step.kind()==WorldActionKind.BREAK_BLOCK ? VillagerMutations.forAction(step.kind(),step.expected()) : MutationConstraints.strictSingleBlock(),
            true,step.kind()==WorldActionKind.USE_BLOCK ? Optional.of(false) : Optional.empty(),Optional.empty(),Optional.empty(),step.state()));
        if (submitted.value().isPresent()) {
            this.active.add(view.actorId());
            this.said.remove(plan.id());
            this.logger.info("Farmer "+view.resident().identityName()+" asks Core to "+step.kind()+" for animal pen "+plan.id()
                +" at "+step.x()+","+step.y()+","+step.z()+" request="+request+"; submission is not a committed fence.");
        } else {
            this.unsubmitted.add(request);
            if (this.plans.work(plan,Optional.empty())) { this.unsubmitted.remove(request); }
            this.restUntil.put(plan.id(),tick+100);
            this.say(plan,"submission_refused "+submitted.code());
        }
    }

    private void cancel(final VillagerAnimalPenStore.Plan plan, final long tick) {
        if (plan.work().isEmpty()) { return; }
        final var work=plan.work().orElseThrow();
        final var ended=this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY,new WorldActionRequestId(work.request())).value();
        if (ended.map(value->value.state()==WorldActionState.FAILED).orElse(false)) {
            this.plans.work(plan,Optional.empty());
            this.active.remove(new ActorId(work.actor()));
            this.restUntil.put(plan.id(),tick+100);
        }
    }

    void preempt(final ActorId actor, final long tick) {
        this.plans.all().stream().filter(plan->plan.work().map(work->work.actor().equals(actor.value())).orElse(false))
            .forEach(plan->this.cancel(plan,tick));
    }

    void stop() {
        this.ready.clear();
        for (var plan:this.plans.all()) { this.cancel(plan,0); }
        this.needs.clear(); this.active.clear(); this.gateOpenSince.clear();
    }

    private Scan scan(final World world, final VillagerAnimalPenStore.Plan plan) {
        final Map<ItemKey,Integer> missing=new HashMap<>();
        Step first=null;
        for (var block:plan.perimeter().stream().sorted(Comparator.comparing(block->block.part()==VillagerAnimalPenLayout.Part.GATE)).toList()) {
            final var read=this.cells.data(world,block.x(),block.y(),block.z());
            final var above=this.cells.data(world,block.x(),block.y()+1,block.z());
            if (read.isEmpty() || above.isEmpty()) { return new Scan(Optional.empty(),Map.of(),"unloaded_fence_line"); }
            final String current=VillagerPlanBlocks.key(read.orElseThrow()),head=VillagerPlanBlocks.key(above.orElseThrow());
            final String wanted=block.part()==VillagerAnimalPenLayout.Part.GATE ? plan.gate() : plan.fence();
            if (!AIR.contains(head) && !VEGETATION.contains(head)) { return new Scan(Optional.empty(),Map.of(),"fence_headroom_obstructed"); }
            if (current.equals(wanted)) {
                if (block.part()==VillagerAnimalPenLayout.Part.GATE && read.orElseThrow().contains("open=true") && first==null) {
                    first=new Step(WorldActionKind.USE_BLOCK,block.x(),block.y(),block.z(),wanted,Optional.empty(),Optional.empty(),Optional.empty());
                }
                continue;
            }
            if (!AIR.contains(current) && !VEGETATION.contains(current)) { return new Scan(Optional.empty(),Map.of(),"fence_cell_obstructed"); }
            final ItemKey item=new ItemKey(wanted);
            missing.merge(item,1,Integer::sum);
            if (first==null) {
                first=!AIR.contains(head) ? new Step(WorldActionKind.BREAK_BLOCK,block.x(),block.y()+1,block.z(),head,Optional.empty(),Optional.empty(),Optional.of(item))
                    : !AIR.contains(current) ? new Step(WorldActionKind.BREAK_BLOCK,block.x(),block.y(),block.z(),current,Optional.empty(),Optional.empty(),Optional.of(item))
                    : new Step(WorldActionKind.PLACE_BLOCK,block.x(),block.y(),block.z(),current,Optional.of(item),
                        block.part()==VillagerAnimalPenLayout.Part.GATE ? Optional.of(wanted+"[facing=south,in_wall=false,open=false,powered=false]") : Optional.empty(),Optional.of(item));
            }
        }
        return new Scan(Optional.ofNullable(first),Map.copyOf(missing),"");
    }

    private void say(final VillagerAnimalPenStore.Plan plan, final String reason) {
        if (!reason.equals(this.said.put(plan.id(),reason))) { this.logger.info("Farmer pen "+plan.id()+" of village "+plan.village()+" waits: "+reason+"."); }
    }
}
