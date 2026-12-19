package ai.epic.villagers.runtime;

import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.control.EntityLeashSnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.farm.VillagerFarmSites;
import java.io.IOException;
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

/**
 * Farmers acquire real animals for complete pens; Core owns every physical step.
 * The server-thread scheduler checks native leash state and prefers workers with confirmed carried leads before
 * reserving the next free farm turn. Existing work is allowed to finish. A durable
 * stocking intent owns the original worker and sheep until its run settles. Village and
 * enclosure surveys use the same bounded radius, height and natural stock rules.
 * A confirmed lead shortage stays available while the farmer sleeps until Core observes a carried lead
 * or a scheduled pen survey rules out its animal candidates with the original candidate chunk loaded.
 * Negative surveys retain four-read batches on the server thread until the same
 * candidate set is exhausted. Membership changes, incomplete enclosure reads and
 * shutdown discard that evidence. Only an eligible active farmer can start a physical run.
 */
final class VillagerPenStocking {
    private static final ItemKey LEAD=new ItemKey("minecraft:lead");
    private record Need(UUID identity,UUID plan,int candidateChunkX,int candidateChunkZ,List<VillagerWish> wishes) { }
    private final VillagerAnimalPenPlans plans;
    private final VillagerAnimalPenBuilding building;
    private final VillagerPenStockingStore store;
    private final EpicAiCoreApi api;
    private final VillagerHerdSurvey animals;
    private final VillagerAnimalPenBuilding.Cells cells;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<UUID,VillagerPenStockingRun> runs=new HashMap<>();
    private final Map<ActorId,Need> needs=new HashMap<>();
    private final Map<UUID,String> waits=new HashMap<>();
    private final Map<UUID,Long> resting=new HashMap<>();
    /** Candidates still to visit and exact native rejections from one stable-membership survey. */
    private record LeashSurvey(Set<UUID> members, Set<UUID> remaining, Set<UUID> rejected) { }
    private final Map<UUID,LeashSurvey> leashSurveys=new HashMap<>();
    private final Set<ActorId> active=new HashSet<>();
    private final Map<UUID,ActorId> ready=new HashMap<>();
    private boolean readable;
    private long nextCheck;
    private int nextPlan;

    VillagerPenStocking(final VillagerAnimalPenPlans plans, final VillagerAnimalPenBuilding building,
        final VillagerPenStockingStore store, final EpicAiCoreApi api, final VillagerHerdSurvey animals,
        final VillagerAnimalPenBuilding.Cells cells, final Consumer<ActorId> release,
        final Supplier<Instant> clock, final Logger logger) {
        this.plans=plans; this.building=building; this.store=store; this.api=api; this.animals=animals; this.cells=cells;
        this.release=release; this.clock=clock; this.logger=logger;
        try { for (var session:store.load()) { this.runs.put(session.pen(),this.run(session)); } this.readable=true; }
        catch (IOException failure) { logger.warning("Pen stocking intents could not be read; stocking waits: "+failure.getMessage()); }
    }

    Set<ActorId> nextFarmTurn() {
        var result = new HashSet<>(this.ready.values());
        result.addAll(this.active);
        return Set.copyOf(result);
    }
    Set<ActorId> activeActorIds() { return Set.copyOf(this.active); }
    Set<UUID> reservedPlans() {
        return this.runs.entrySet().stream().filter(entry->!entry.getValue().reason().equals("gate_unavailable_or_changed"))
            .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
    List<VillagerWish> wishes(final ActorId actor) { return Optional.ofNullable(this.needs.get(actor)).map(Need::wishes).orElse(List.of()); }
    /** Whether a closed pen in this village has published a real lead shortage. */
    boolean awaitsLead(String village) {
        return this.needs.values().stream().anyMatch(need -> this.plans.plan(need.plan())
            .filter(plan -> plan.built() && plan.village().equals(village)).isPresent());
    }

    String lastWait(final UUID pen) { return this.waits.getOrDefault(pen,"not_checked"); }

    void tick(final long tick, final VillagerResidentCapture capture, final boolean enabled,
        final Set<String> alarmed, final Set<ActorId> busy, final Set<ActorId> edge) {
        this.active.clear();
        for (var entry:List.copyOf(this.runs.entrySet())) {
            final var run=entry.getValue();
            final var pen=this.plans.plan(entry.getKey());
            if (pen.isEmpty()) { run.stop(); this.waits.put(entry.getKey(),"recorded_pen_unavailable"); continue; }
            final var worker=capture.byActor(new ActorId(run.state().actor())).orElse(null);
            if (!enabled) { run.stop(); }
            if(pen.orElseThrow().wide() && (worker==null || this.animals.read(worker.world(),run.state().animal())
                .filter(animal->animal.stockable() && this.mountAvailable(animal,capture,pen.orElseThrow())).isEmpty())) { run.stop(); }
            final boolean free=capture.complete() && worker!=null && this.free(worker,alarmed,busy,edge);
            if (!capture.complete()) { this.waits.put(entry.getKey(),"resident_capture_incomplete"); continue; }
            run.advance(pen.orElseThrow(),worker,free,this.clock.get());
            this.waits.put(entry.getKey(),run.reason());
            if (run.active()) { this.active.add(new ActorId(run.state().actor())); }
            if (run.finished()) {
                this.logger.info("Farmer pen stocking "+entry.getKey()+" identity="+run.state().identity()+" animal="+run.state().animal()
                    +" ended "+run.reason()+"; no animal or lead inventory credited.");
                this.runs.remove(entry.getKey()); this.resting.put(entry.getKey(),tick+100);
            }
        }
        this.needs.entrySet().removeIf(entry -> !enabled || !capture.complete() || capture.byActor(entry.getKey())
            .filter(view -> this.keepsNeed(view,entry.getValue(),alarmed,edge)).isEmpty());
        this.ready.values().removeIf(actor -> !enabled || !capture.complete()
            || capture.byActor(actor).filter(view -> this.eligible(view,alarmed,edge)).isEmpty());
        if (!enabled || !capture.complete()) { this.leashSurveys.clear(); }
        if (!enabled || !this.readable || !this.plans.readable() || !capture.complete() || tick<this.nextCheck) { return; }
        this.nextCheck=tick+100;
        final var candidates=this.plans.all().stream().filter(plan->plan.built() && !this.runs.containsKey(plan.id()))
            .sorted(Comparator.comparing(plan->plan.id().toString())).toList();
        if (candidates.isEmpty()) { return; }
        final var pen=candidates.get(Math.floorMod(this.nextPlan++,candidates.size()));
        this.ready.remove(pen.id());
        if (tick<this.resting.getOrDefault(pen.id(),Long.MIN_VALUE)) { return; }
        final var village=capture.villages().get(pen.village());
        if (village==null || !village.world().getUID().equals(pen.world())) { this.waits.put(pen.id(),"current_village_unavailable"); return; }
        final var enclosure=this.building.enclosure(pen,village.world());
        if (enclosure!=VillagerAnimalPenBuilding.Enclosure.CLOSED) {
            this.leashSurveys.remove(pen.id());
            if (enclosure!=VillagerAnimalPenBuilding.Enclosure.UNAVAILABLE) this.clearNeed(pen.id());
            this.waits.put(pen.id(),enclosure==VillagerAnimalPenBuilding.Enclosure.UNAVAILABLE
                ? "physical_enclosure_unavailable" : "physical_enclosure_not_closed");
            return;
        }
        final var penCenter = new org.bukkit.Location(village.world(),
            pen.site().minX() + VillagerAnimalPenLayout.SIDE / 2.0D, pen.site().feetY(),
            pen.site().minZ() + VillagerAnimalPenLayout.SIDE / 2.0D);
        final var herdById = new java.util.LinkedHashMap<UUID, VillagerAnimal>();
        // Animals already inside still count toward fullness, even while too young or on cooldown.
        final java.util.function.Predicate<VillagerAnimal> relevant = animal -> animal.kind().entityType().equals(pen.animal())
            && (this.inside(pen,village.world(),animal) || canStock(animal));
        for (var center : List.of(village.center(), penCenter)) {
            for (var animal : this.animals.observe(village.world(), center, relevant)) {
                herdById.putIfAbsent(animal.entityId(), animal);
            }
        }
        final var herd = List.copyOf(herdById.values());
        final long inside=herd.stream().filter(animal->this.inside(pen,village.world(),animal)).count();
        if (inside>=2) {
            this.leashSurveys.remove(pen.id());
            this.waits.put(pen.id(),"actual_pair_already_inside"); this.clearNeed(pen.id()); return;
        }
        final Set<UUID> claimed=this.runs.values().stream().map(run->run.state().animal()).collect(java.util.stream.Collectors.toSet());
        final var eligibleOutside=herd.stream().filter(animal->canStock(animal) && (!animal.kind().mount() || this.mountAvailable(animal,capture,pen))).filter(animal->!claimed.contains(animal.entityId()))
            .filter(animal->this.plans.plans(pen.village()).stream().filter(VillagerAnimalPenStore.Plan::built).noneMatch(other->this.inside(other,village.world(),animal)))
            .toList();
        final boolean shortageSourceLoaded = this.needs.values().stream().filter(need -> need.plan().equals(pen.id()))
            .allMatch(need -> village.world().isChunkLoaded(need.candidateChunkX(), need.candidateChunkZ()));
        if (eligibleOutside.isEmpty()) {
            this.leashSurveys.remove(pen.id());
            if (shortageSourceLoaded) {
                this.waits.put(pen.id(),"no_real_unowned_adult_candidate");
                this.clearNeed(pen.id());
            } else this.waits.put(pen.id(),"lead_candidate_chunk_unavailable");
            return;
        }
        final var workers=capture.residents().stream().filter(view->view.villageKey().equals(pen.village()))
            .filter(view->this.eligible(view,alarmed,edge) && !this.active.contains(view.actorId()))
            .filter(view->this.runs.values().stream().noneMatch(run->run.state().actor().equals(view.actorId().value())))
            .filter(view->this.api.capabilities().availability(view.actorId(),ActorCapability.ENTITY_INTERACTION).value()
                .map(CapabilityAvailability::available).orElse(false))
            .sorted(Comparator.comparing((VillagerResidentView view) -> busy.contains(view.actorId()))
                .thenComparing(view -> view.resident().identityId().toString())).toList();
        if (workers.isEmpty() && this.needs.values().stream().noneMatch(need -> need.plan().equals(pen.id()))) {
            this.waits.put(pen.id(),"no_free_active_farmer"); return;
        }
        final var reference = workers.isEmpty() ? penCenter : workers.getFirst().position();
        final var outside=eligibleOutside.stream()
            .sorted(Comparator.comparingDouble((VillagerAnimal animal)->animal.horizontalDistanceSquared(reference.getX(),reference.getZ()))
                .thenComparing(animal->animal.entityId().toString())).toList();
        VillagerAnimal target=null;
        final Set<UUID> members=outside.stream().map(VillagerAnimal::entityId)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
        final var previous=this.leashSurveys.get(pen.id());
        final var survey=previous!=null && previous.members().equals(members) ? previous
            : new LeashSurvey(members,new HashSet<>(members),new HashSet<>());
        this.leashSurveys.put(pen.id(),survey);
        final var batch=outside.stream().filter(animal->survey.remaining().contains(animal.entityId())).limit(4).toList();
        for (var animal : batch) {
            survey.remaining().remove(animal.entityId());
            final var leash=this.api.control().leashSnapshot(animal.entityId()).value()
                .filter(snapshot -> snapshot.target().equals(animal.entityId()) && snapshot.position().worldId().equals(pen.world()))
                .orElse(null);
            if (leash == null || leash.state() == EntityLeashSnapshot.State.PENDING) continue;
            if (leash.state() == EntityLeashSnapshot.State.UNLEASHED
                && this.plans.plans(pen.village()).stream().filter(VillagerAnimalPenStore.Plan::built)
                    .noneMatch(other -> VillagerPenStockingTruth.inside(other, leash.position()))) {
                target=animal; break;
            }
            survey.rejected().add(animal.entityId());
        }
        if (target!=null || survey.remaining().isEmpty()) { this.leashSurveys.remove(pen.id()); }
        if (target==null) {
            if (survey.rejected().size() == members.size() && shortageSourceLoaded) {
                this.clearNeed(pen.id());
                this.waits.put(pen.id(),"no_real_unowned_adult_candidate");
            } else this.waits.put(pen.id(),"native_leash_state_not_available");
            return;
        }
        if (workers.isEmpty()) { this.waits.put(pen.id(),"no_free_active_farmer"); return; }
        VillagerResidentView selected = null;
        int leads = 0;
        boolean unreadableInventory = false;
        for (var candidate : workers) {
            final var inventory = this.api.inventory().snapshot(candidate.actorId()).value();
            if (inventory.isEmpty()) {
                unreadableInventory = true;
                continue;
            }
            final int count = inventory.orElseThrow().aggregateCounts().getOrDefault(LEAD, 0);
            if (selected == null || count > 0) {
                selected = candidate;
                leads = count;
            }
            if (leads > 0) break;
        }
        if (selected == null || (leads == 0 && unreadableInventory)) {
            this.waits.put(pen.id(), "inventory_unavailable");
            return;
        }
        final var view = selected;
        this.needs.entrySet().removeIf(entry->entry.getValue().plan().equals(pen.id()) && !entry.getKey().equals(view.actorId()));
        if (leads<1) {
            this.needs.put(view.actorId(),new Need(view.resident().identityId(),pen.id(),
                (int) Math.floor(target.x()) >> 4, (int) Math.floor(target.z()) >> 4,List.of(new VillagerWish(VillagerWishKind.NEED,
                VillagerWishPurpose.TOOL,List.of(LEAD),1,0,"a farmer needs a real lead to bring an existing animal into its village pen"))));
            this.waits.put(pen.id(),"waiting_for_real_unreserved_lead"); return;
        }
        this.clearNeed(pen.id());
        if (busy.contains(view.actorId())) {
            this.ready.put(pen.id(), view.actorId());
            this.waits.put(pen.id(),"awaiting_stocking_turn");
            return;
        }
        final var session=new VillagerPenStockingStore.Session(pen.id(),pen.world(),pen.village(),view.actorId().value(),
            view.resident().identityId(),target.entityId(),VillagerPenStockingStore.Stage.ATTACH,Optional.empty(),false,this.clock.get().toEpochMilli());
        try {
            this.store.insert(session);
            this.runs.put(pen.id(),this.run(session));
            this.active.add(view.actorId());
            this.release.accept(view.actorId());
            this.waits.put(pen.id(),"real_stocking_intent_saved");
        } catch (IOException failure) { this.waits.put(pen.id(),"intent_write_failed"); }
    }

    private boolean keepsNeed(VillagerResidentView view, Need need, Set<String> alarmed, Set<ActorId> edge) {
        return view.resident().identityId().equals(need.identity())
            && this.plans.plan(need.plan()).filter(plan -> plan.built() && plan.world().equals(view.world().getUID())
                && plan.village().equals(view.villageKey())).isPresent()
            && (this.eligible(view,alarmed,edge) || view.phase()!=VillagerDailyPhase.ACTIVE
                && VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId()) && !alarmed.contains(view.villageKey())
                && !edge.contains(view.actorId()))
            && this.api.inventory().aggregateCounts(view.actorId()).value()
                .map(items -> items.getOrDefault(LEAD, 0) == 0).orElse(true);
    }

    private boolean free(final VillagerResidentView view, final Set<String> alarmed, final Set<ActorId> busy, final Set<ActorId> edge) {
        return !busy.contains(view.actorId()) && eligible(view, alarmed, edge);
    }

    private static boolean canStock(VillagerAnimal animal) {
        return animal.kind().mount() ? animal.stockable() : animal.breedable();
    }

    private boolean eligible(VillagerResidentView view, Set<String> alarmed, Set<ActorId> edge) {
        return VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId()) && view.phase()==VillagerDailyPhase.ACTIVE && !view.onDuty()
            && view.position()!=null && view.snapshot().bindingAvailable() && Math.abs(view.position().getY()-view.villageCenter().getY())<=VillagerFarmSites.MAX_CLIMB
            && !alarmed.contains(view.villageKey()) && !edge.contains(view.actorId());
    }
    boolean mountAvailable(final VillagerAnimal animal,final VillagerResidentCapture capture,final VillagerAnimalPenStore.Plan pen) {
        final var nativeHorse=this.api.control().horseSnapshot(animal.entityId()).value();
        if(nativeHorse.isEmpty()) { return false; }
        final var horse=nativeHorse.orElseThrow();
        if(!horse.target().equals(animal.entityId()) || !horse.position().worldId().equals(pen.world())
            || !horse.typeKey().equals(pen.animal()) || !horse.adult() || !horse.riders().isEmpty()) { return false; }
        // Camel tamed=true proves no ownership. Only actual empty owner or this current village's actual body is admissible.
        return horse.owner().isEmpty() || capture.residents().stream().filter(view->view.villageKey().equals(pen.village()) && view.world().getUID().equals(pen.world()))
            .flatMap(view->ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(view.snapshot()).stream())
            .anyMatch(body->horse.owner().equals(Optional.of(body)));
    }
    private boolean inside(final VillagerAnimalPenStore.Plan pen, final org.bukkit.World world, final VillagerAnimal animal) {
        return VillagerPenStockingTruth.inside(pen,VillagerWorldPositions.of(new org.bukkit.Location(world,animal.x(),animal.y(),animal.z())));
    }
    private VillagerPenStockingRun run(final VillagerPenStockingStore.Session session) {
        return new VillagerPenStockingRun(session,this.store,this.api.control(),this.api.navigation(),this.api.worldActions(),this.api.inventory(),this.cells,this.logger);
    }
    private void clearNeed(final UUID plan) { this.needs.values().removeIf(need->need.plan().equals(plan)); }
    void preempt(final ActorId actor) { this.runs.values().stream().filter(run->run.state().actor().equals(actor.value())).forEach(VillagerPenStockingRun::stop); this.needs.remove(actor); }
    void stop() { this.runs.values().forEach(VillagerPenStockingRun::stop); this.needs.clear(); this.active.clear(); this.ready.clear(); this.leashSurveys.clear(); }
}
