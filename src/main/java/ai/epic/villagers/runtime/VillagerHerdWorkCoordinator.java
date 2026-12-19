package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.role.VillagerLivestockKind;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;

/**
 * Keeps each village's herds: shepherds and weavers shear their sheep and store the wool, and shepherds,
 * ranchers, and swineherds breed their animals while the herd is small. A weaver shears and breeds nothing
 * ({@link VillagerLivestockKind#shearsOnly}; "Weavers shear too"). Crop farmers breed
 * pairs inside their village's actual closed recorded pens, including a penned horse or camel
 * pair while fewer than {@link VillagerLivestockKind#MOUNT_PEN_LIMIT} of that kind live in the pen
 * and {@link VillagerFarmerHerds#mountMayBreed} admits both parents. All work uses Core's
 * entity interactions (API 2.45), pickups, and container transfers.
 *
 * <p>Core gates no entity interaction behind an operator switch, so this work runs only when
 * Villagers' own {@code livestock.enabled} setting is on. Each village's animals come from
 * {@link VillagerHerdSurvey} whenever the host surveys the village. A keeper
 * ({@code VillagerRolePolicyCatalog.isLivestockRole}) that is active, off duty, and free, and for
 * which Core reports entity interaction and pickup available, gets a session for its own kind
 * ({@link VillagerLivestockKind#keptBy}): for a shepherd or a weaver, up to {@link #MAX_SHORN_PER_SESSION}
 * sheep ready to shear, nearest it first; otherwise, but for a weaver, while fewer than {@link #MAX_HERD} of its
 * kind live around the village, the two nearest adults able to breed. Animals another session
 * tends are left to it, and every candidate is re-read before it is chosen. A keeper with no
 * work is looked at again after {@link #IDLE_RETRY_TICKS}, one that just worked after
 * {@link #SESSION_COOLDOWN_TICKS}, one whose start met another request still driving it after
 * {@link #RETRY_TICKS}. At most one session starts per pass; a session ends when its keeper
 * leaves its active phase or goes on duty, its stage clock stops while Core suspends the keeper
 * for a reflex episode, and the host may {@link #preempt} it for a conversation hold. Core walks
 * the keeper for every pending request; a session's end cancels it in Core (API 2.104), and only a
 * keeper whose request the cancel did not stop (Core committing it) stays counted as driven until
 * that request's end event or the stage timeout.
 * A farmer’s egg and a shearer’s wool pickups use Core’s current item-origin facts before
 * approach and at the native pickup event. Only the original keeper and drop are checked. A stopped session whose pickup
 * is still draining retains that last veto. Server-thread only.</p>
 */
public final class VillagerHerdWorkCoordinator implements Listener {
    static final long SESSION_COOLDOWN_TICKS = 200L;
    static final long IDLE_RETRY_TICKS = 600L;
    static final long RETRY_TICKS = 20L;
    static final int MAX_HERD = 8;
    static final int MAX_SHORN_PER_SESSION = 4;
    static final int MAX_CANDIDATES_PER_PASS = 2;
    private static final List<ActorCapability> HERD_WORK = List.of(
        ActorCapability.ENTITY_INTERACTION, ActorCapability.ITEM_PICKUP
    );

    private final boolean enabled;
    private final InventoryService inventory;
    private Function<ActorId,List<VisibleEntityFact>> dropOrigins = actor -> List.of();
    private VillagerFarmProducts.EggReader eggs=VillagerFarmProducts.paper();
    private final CapabilityService capabilities;
    private final VillagerWorkOutcomes workOutcomes;
    private final VillagerHerdSurvey survey;
    private final VillagerHerdSessionRunner runner;
    private final VillagerPenCulling culling;
    private final Map<String, List<VillagerAnimal>> herds = new HashMap<>();
    private final Map<ActorId, VillagerHerdSession> sessions = new LinkedHashMap<>();
    private final Map<ActorId, Drain> draining = new HashMap<>();
    private final Map<ActorId, Long> nextEligibleTick = new HashMap<>();
    private java.util.function.Function<VillagerResidentView,List<VillagerAnimalPenStore.Plan>> farmerPens=view->List.of();
    private Function<UUID,Optional<ai.epic.core.api.control.HorseTamingSnapshot>> mountReads = animal -> Optional.empty();
    private long lastPassTick = Long.MIN_VALUE;
    private VillagerResidentCapture lastCapture;

    /**
     * Creates the coordinator.
     *
     * @param enabled whether livestock work runs at all
     * @param control Core control service for entity interactions
     * @param inventory Core inventory service for pickups, hand selection, and transfers
     * @param capabilities Core capability service
     * @param workOutcomes interaction, pickup, and transfer ends learned from Core events
     * @param survey animal discovery and live re-reads
     * @param features shared feature catalog naming the village storage
     */
    public VillagerHerdWorkCoordinator(
        final boolean enabled,
        final ControlService control,
        final InventoryService inventory,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes workOutcomes,
        final VillagerHerdSurvey survey,
        final VillagerVillageFeatureCatalog features
    ) {
        this.enabled = enabled;
        this.inventory=Objects.requireNonNull(inventory,"inventory");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.workOutcomes = Objects.requireNonNull(workOutcomes, "workOutcomes");
        this.survey = Objects.requireNonNull(survey, "survey");
        this.runner = new VillagerHerdSessionRunner(
            Objects.requireNonNull(control, "control"),
            Objects.requireNonNull(inventory, "inventory"),
            workOutcomes,
            survey,
            Objects.requireNonNull(features, "features")
        );
        this.culling=new VillagerPenCulling(control,view->this.farmerPens.apply(view));
    }

    /** Actual loaded/closed pen read supplied by the existing construction owner. */
    void farmerPens(final java.util.function.Function<VillagerResidentView,List<VillagerAnimalPenStore.Plan>> reader) {
        this.farmerPens=Objects.requireNonNull(reader,"reader");
    }

    /** Core's native horse read for penned mounts. Without it no mount is fed. */
    void mountReads(final Function<UUID,Optional<ai.epic.core.api.control.HorseTamingSnapshot>> reader) {
        this.mountReads = Objects.requireNonNull(reader);
    }

    /** Rechecked before each parent's feed: the village's current bodies and the animal's native owner. */
    private boolean mountMayBreed(final VillagerResidentView keeper,final VillagerLivestockKind kind,final VillagerAnimal animal) {
        final var capture=this.lastCapture;
        if(capture==null) { return false; }
        final Set<UUID> bodies=capture.residents().stream().filter(view->view.villageKey().equals(keeper.villageKey()))
            .flatMap(view->ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(view.snapshot()).stream())
            .collect(java.util.stream.Collectors.toSet());
        return VillagerFarmerHerds.mountMayBreed(kind,this.mountReads.apply(animal.entityId()),animal.entityId(),keeper.world().getUID(),bodies);
    }

    void dropOrigins(final Function<ActorId,List<VisibleEntityFact>> reader) {
        this.dropOrigins = Objects.requireNonNull(reader);
    }

    /** Revalidates the original keeper's exact drop before Core commits the Paper pickup. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLivestockPickup(final EntityPickupItemEvent event) {
        if (this.sessions.isEmpty() && this.draining.isEmpty()
            || event.getEntity().getType() != org.bukkit.entity.EntityType.MANNEQUIN) {
            return;
        }
        if (!this.allowsLivestockPickup(ActorProviderKey.paperMannequin(event.getEntity().getUniqueId()),
            event.getItem().getUniqueId(), event.getItem().getOwner() != null)) {
            event.setCancelled(true);
        }
    }

    boolean allowsLivestockPickup(final ActorProviderKey body, final UUID item, final boolean owned) {
        for (var session : this.sessions.values()) {
            if (session.isLivestockPickup(body, item)) {
                try {
                    return !owned && session.pickupCurrent();
                } catch (RuntimeException unreadable) {
                    return false;
                }
            }
        }
        return this.draining.values().stream().noneMatch(drain -> drain.session().isLivestockPickup(body, item));
    }

    void eggs(final VillagerFarmProducts.EggReader reader) { this.eggs=Objects.requireNonNull(reader,"reader"); }
    void cullingAnimals(final VillagerPenCulling.Reader reader){this.culling.animals(reader);}
    void cullingAllowed(final java.util.function.Predicate<VillagerResidentView> policy){this.culling.allowed(policy);}

    /**
     * Records a village's animals from a fresh survey.
     *
     * @param villageKey village cluster key
     * @param world loaded world
     * @param center village center
     */
    public void observe(final String villageKey, final World world, final Location center) {
        if (!this.enabled) {
            return;
        }
        final List<VillagerAnimal> found = this.survey.observe(world, center);
        if (found.isEmpty()) {
            this.herds.remove(villageKey);
        } else {
            this.herds.put(villageKey, found);
        }
    }

    /**
     * Counts a village's animals from its latest survey.
     *
     * @param villageKey village cluster key
     * @return sheep, cows, and pigs found; zero while livestock work is off
     */
    public int animals(final String villageKey) {
        return this.herds.getOrDefault(villageKey, List.of()).size();
    }

    /**
     * Forgets the herds of villages no longer observed.
     *
     * @param villageKeys villages in the latest capture
     */
    public void retainVillages(final Set<String> villageKeys) {
        this.herds.keySet().retainAll(villageKeys);
    }

    /**
     * Runs one pass.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param busy actors another coordinator or owner currently drives
     * @param suspended actors whose request Core has suspended for an open reflex episode
     * @param submissionAllowed whether this pass may start a session
     * @return the pass summary
     */
    public HerdSummary tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<ActorId> busy,
        final Set<ActorId> suspended,
        final boolean submissionAllowed
    ) {
        this.lastCapture=capture.complete() ? capture : null;
        final long elapsed = this.lastPassTick == Long.MIN_VALUE ? 0L : Math.max(0L, currentTick - this.lastPassTick);
        this.lastPassTick = currentTick;
        this.drain(currentTick);
        if (!this.enabled || !capture.complete()) {
            this.culling.stop();
            return new HerdSummary(this.sessions.size(), 0, 0);
        }
        int completed = 0;
        for (VillagerHerdSession session : List.copyOf(this.sessions.values())) {
            final VillagerResidentView view = capture.byActor(session.actorId).orElse(null);
            if (view == null || !view.resident().identityId().equals(session.identity) || view.phase() != VillagerDailyPhase.ACTIVE || view.onDuty()) {
                this.end(session, currentTick);
            } else if (suspended.contains(session.actorId)) {
                session.deadlineTick += elapsed;
            } else {
                this.runner.advance(session, currentTick);
                if (session.stage == VillagerHerdSession.Stage.DONE) {
                    this.end(session, currentTick);
                    completed++;
                }
            }
        }
        final Set<UUID> reservedAnimals=new HashSet<>();
        this.sessions.values().forEach(session->reservedAnimals.addAll(session.animals));
        final int culled=this.culling.tick(currentTick,capture,this.enabled,busy,Set.copyOf(this.sessions.keySet()),reservedAnimals,submissionAllowed);
        final int started=culled>0 ? culled : submissionAllowed ? this.admit(currentTick,capture,busy) : 0;
        return new HerdSummary(this.activeActorIds().size(), started, completed);
    }

    /**
     * @return keepers whose session a neighbour's trade may cut short now ({@code VillagerNeighbourTrades}):
     *     those at field work proper (tend), not collecting drops or on a chest trip, and
     *     not those Core still walks for an ended session
     */
    public Set<ActorId> interruptibleActorIds() {
        final Set<ActorId> open = new HashSet<>();
        for (VillagerHerdSession session : this.sessions.values()) {
            if (session.stage == VillagerHerdSession.Stage.TEND) {
                open.add(session.actorId);
            }
        }
        return Set.copyOf(open);
    }

    /** @return keepers with a session, and those Core still walks for an ended session */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new HashSet<>(this.sessions.keySet());
        active.addAll(this.culling.actors());
        active.addAll(this.draining.keySet());
        return Set.copyOf(active);
    }

    /**
     * @return keepers a Core request that walks them still carries, in a session or after it
     *     ended without a cancel stopping it; a resident request on one is refused
     *     {@code resident_busy} until it ends, while a conversation hold ends the session and so
     *     cancels the request
     */
    public Set<ActorId> carriedActorIds() {
        final Set<ActorId> carried = new HashSet<>(this.draining.keySet());
        carried.addAll(this.culling.actors());
        this.sessions.values().stream().filter(this.runner::carries).forEach(session -> carried.add(session.actorId));
        return Set.copyOf(carried);
    }

    /**
     * Ends a keeper's session because another owner, such as a conversation hold, now has it.
     *
     * @param actorId keeper actor
     * @param currentTick server tick
     * @return true when a session was ended
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final boolean culled=this.culling.preempt(actorId);
        final VillagerHerdSession session = this.sessions.get(actorId);
        if (session == null) {
            return culled;
        }
        this.end(session, currentTick);
        return true;
    }

    /** Ends every session and forgets herds. */
    public void stop() {
        this.culling.stop();
        List.copyOf(this.sessions.values()).forEach(session ->
            this.runner.release(session).ifPresent(this.workOutcomes::forget)
        );
        this.sessions.clear();
        this.draining.values().forEach(drain -> this.workOutcomes.forget(drain.requestId()));
        this.draining.clear();
        this.herds.clear();
        this.nextEligibleTick.clear();
        this.lastPassTick = Long.MIN_VALUE;
        this.lastCapture=null;
    }

    /** Real empty buckets for the native three-milk cake bill, ordered through the ordinary village wishlist. */
    public List<ai.epic.villagers.api.VillagerWish> wishes(final ActorId actor) {
        if(!this.enabled || this.lastCapture==null) { return List.of(); }
        final var view=this.lastCapture.byActor(actor).orElse(null);
        if(view==null || !VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId())) { return List.of(); }
        final var read=this.inventory.aggregateCounts(actor);
        if(read.value().isEmpty() || this.farmerPens.apply(view).stream().noneMatch(pen->pen.village().equals(view.villageKey())
            && pen.world().equals(view.world().getUID()) && pen.animal().equals("minecraft:cow"))) { return List.of(); }
        final var counts=read.value().orElseThrow();
        final int wanted=3-counts.getOrDefault(VillagerFarmProducts.MILK,0),held=counts.getOrDefault(VillagerFarmProducts.BUCKET,0);
        return wanted>held ? List.of(new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            ai.epic.villagers.api.VillagerWishPurpose.BUILDING,List.of(VillagerFarmProducts.BUCKET),wanted,held,
            "a farmer needs real empty buckets to milk its closed-pen cows for cake")) : List.of();
    }

    /** A ready, owned breeding pair needs real wheat before the ordinary feeding run. */
    boolean wantsHayFeed(VillagerResidentView keeper) {
        if (!this.enabled || !VillagerRolePolicyCatalog.isCropFarmerRole(keeper.professionId())
            || keeper.position()==null || this.activeActorIds().contains(keeper.actorId())) return false;
        final var read=this.inventory.aggregateCounts(keeper.actorId()).value();
        if (read.isEmpty() || read.orElseThrow().getOrDefault(VillagerSurplusBread.WHEAT,0)>=2) return false;
        final var groups=VillagerFarmerHerds.groups(keeper,this.herds.getOrDefault(keeper.villageKey(),List.of()),this.farmerPens);
        return groups.stream().anyMatch(group -> !group.kind().mount()
            && group.kind().feed().contains(VillagerSurplusBread.WHEAT)
            && group.animals().size()<MAX_HERD
            && group.animals().stream().filter(animal -> animal.breedable() && group.current().test(animal))
                .limit(2).count()==2);
    }

    private int admit(final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> busy) {
        final Set<ActorId> active = this.activeActorIds();
        final List<VillagerResidentView> candidates = capture.residents().stream()
            .filter(view -> VillagerRolePolicyCatalog.isLivestockRole(view.professionId()) || VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId()))
            .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty())
            .filter(view -> !busy.contains(view.actorId()) && !active.contains(view.actorId()))
            .filter(view -> currentTick >= this.nextEligibleTick.getOrDefault(view.actorId(), 0L))
            .filter(view -> this.herds.containsKey(view.villageKey()) || VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId()))
            .sorted(Comparator.comparing(view -> view.actorId().toString()))
            .limit(MAX_CANDIDATES_PER_PASS)
            .toList();
        for (VillagerResidentView keeper : candidates) {
            final VillagerHerdSession session = this.herdWorkAvailable(keeper.actorId()) ? this.plan(keeper) : null;
            if (session == null) {
                this.nextEligibleTick.put(keeper.actorId(), currentTick + IDLE_RETRY_TICKS);
                continue;
            }
            final VillagerHerdSessionRunner.Start start = this.runner.start(session, currentTick);
            if (start == VillagerHerdSessionRunner.Start.STARTED) {
                this.sessions.put(keeper.actorId(), session);
                this.nextEligibleTick.remove(keeper.actorId());
                return 1;
            }
            this.end(session, currentTick);
            this.nextEligibleTick.put(keeper.actorId(), currentTick
                + (start == VillagerHerdSessionRunner.Start.RETRY ? RETRY_TICKS : IDLE_RETRY_TICKS));
        }
        return 0;
    }

    /** Sheep to shear, or a pair to breed while the herd is small, or null when there is no work. */
    private VillagerHerdSession plan(final VillagerResidentView keeper) {
        final Set<UUID> reserved = new HashSet<>();
        reserved.addAll(this.culling.targets());
        this.sessions.values().forEach(session -> reserved.addAll(session.animals));
        final Location from = keeper.position() == null ? keeper.villageCenter() : keeper.position();
        if(VillagerRolePolicyCatalog.isCropFarmerRole(keeper.professionId())) {
            final var product=this.products(keeper,from,reserved);
            if(product!=null) { return product; }
        }
        for(var group:VillagerFarmerHerds.groups(keeper,this.herds.getOrDefault(keeper.villageKey(),List.of()),this.farmerPens)) {
            final var kind=group.kind();
            if(group.shear() && kind.shorn()) {
                final var sheep=this.nearestReady(keeper,group.animals(),reserved,from,animal->animal.shearable() && group.current().test(animal),MAX_SHORN_PER_SESSION);
                if(!sheep.isEmpty()) { return this.session(keeper,from,kind,true,sheep,group.current()); }
            }
            // A weaver shears and does no more: no pair is fed, and no wheat is taken from the chests for one.
            if(VillagerLivestockKind.shearsOnly(keeper.professionId())) { continue; }
            if(group.animals().size()>=(kind.mount() ? VillagerLivestockKind.MOUNT_PEN_LIMIT : MAX_HERD)) { continue; }
            final java.util.function.Predicate<VillagerAnimal> current=kind.mount()
                ? group.current().and(animal->this.mountMayBreed(keeper,kind,animal)) : group.current();
            final var pair=this.nearestReady(keeper,group.animals(),reserved,from,animal->animal.breedable() && current.test(animal),2);
            if(pair.size()==2) { return this.session(keeper,from,kind,false,pair,current); }
        }
        return null;
    }

    /** One actual egg or up to three real bucket fills for the native cake bill. */
    private VillagerHerdSession products(final VillagerResidentView keeper,final Location from,final Set<UUID> reserved) {
        final var snapshot=this.inventory.snapshot(keeper.actorId());
        if(snapshot.value().isEmpty()) { return null; }
        final var counts=snapshot.value().orElseThrow().aggregateCounts();
        final var pens=this.farmerPens.apply(keeper).stream().filter(pen->pen.village().equals(keeper.villageKey())
            && pen.world().equals(keeper.world().getUID())).toList();
        if(VillagerFarmProducts.eggNeeded(counts)) {
            for(var pen:pens) {
                if(!pen.animal().equals("minecraft:chicken")) { continue; }
                final var candidates = this.eggs.eggs(keeper.world(), pen);
                if (candidates.isEmpty()) { continue; }
                final var scene = this.dropOrigins.apply(keeper.actorId());
                for(var egg:candidates) {
                    if(reserved.contains(egg.id()) || !VillagerFarmProducts.availableEgg(scene, egg)
                        || !VillagerFarmProducts.inside(pen,keeper.world(),egg.x(),egg.y(),egg.z())) { continue; }
                    final var session=this.session(keeper,from,VillagerLivestockKind.CHICKEN,false,List.of(egg.id()),animal->false);
                    session.product=VillagerHerdSession.Product.EGG;
                    session.dropItem=egg.item();session.dropEntity=egg.id();
                    session.productCurrent=()->this.farmerPens.apply(keeper).contains(pen) && this.eggs.read(keeper.world(),egg.id())
                        .filter(now->now.id().equals(egg.id()) && now.item().equals(egg.item())
                            && VillagerFarmProducts.inside(pen,keeper.world(),now.x(),now.y(),now.z())
                            && VillagerFarmProducts.availableEgg(this.dropOrigins.apply(keeper.actorId()), now)).isPresent();
                    return session;
                }
            }
        }
        if(VillagerFarmProducts.milkNeeded(counts)) {
            for(var group:VillagerFarmerHerds.groups(keeper,this.herds.getOrDefault(keeper.villageKey(),List.of()),this.farmerPens)) {
                if(group.kind()!=VillagerLivestockKind.COW) { continue; }
                final var cows=this.nearestReady(keeper,group.animals(),reserved,from,animal->animal.milkable() && group.current().test(animal),1);
                if(cows.isEmpty()) { continue; }
                final int fills=Math.min(3-counts.getOrDefault(VillagerFarmProducts.MILK,0),counts.getOrDefault(VillagerFarmProducts.BUCKET,0));
                final var session=this.session(keeper,from,VillagerLivestockKind.COW,false,
                    java.util.Collections.nCopies(fills,cows.getFirst()),group.current());
                session.product=VillagerHerdSession.Product.MILK;return session;
            }
        }
        return null;
    }

    private List<UUID> nearestReady(
        final VillagerResidentView keeper,
        final List<VillagerAnimal> herd,
        final Set<UUID> reserved,
        final Location from,
        final java.util.function.Predicate<VillagerAnimal> ready,
        final int limit
    ) {
        return herd.stream()
            .filter(animal -> !reserved.contains(animal.entityId()))
            .map(animal -> this.survey.read(keeper.world(), animal.entityId()))
            .flatMap(Optional::stream)
            .filter(animal -> animal.withinBand(keeper.villageCenter().getY()))
            .filter(ready)
            .sorted(Comparator.comparingDouble(animal -> animal.horizontalDistanceSquared(from.getX(), from.getZ())))
            .limit(limit)
            .map(VillagerAnimal::entityId)
            .toList();
    }

    private VillagerHerdSession session(
        final VillagerResidentView keeper,
        final Location from,
        final VillagerLivestockKind kind,
        final boolean shearing,
        final List<UUID> animals,
        final java.util.function.Predicate<VillagerAnimal> admissible
    ) {
        return new VillagerHerdSession(
            keeper.snapshot().providerKey(), () -> this.dropOrigins.apply(keeper.actorId()),
            keeper.actorId(), keeper.resident().identityId(), keeper.resident().owner().ownerKey(), keeper.villageKey(), keeper.villageCenter().getY(), keeper.world(),
            from, kind, shearing, animals, admissible, VillagerRolePolicyCatalog.isCropFarmerRole(keeper.professionId())
        );
    }

    private boolean herdWorkAvailable(final ActorId actorId) {
        for (ActorCapability capability : HERD_WORK) {
            final boolean available = this.capabilities.availability(actorId, capability).value()
                .map(CapabilityAvailability::available)
                .orElse(false);
            if (!available) {
                return false;
            }
        }
        return true;
    }

    private void end(final VillagerHerdSession session, final long currentTick) {
        this.runner.release(session).ifPresent(requestId -> this.draining.put(
            session.actorId, new Drain(requestId, currentTick + VillagerHerdSessionRunner.STAGE_TIMEOUT_TICKS, session)
        ));
        this.sessions.remove(session.actorId);
        this.nextEligibleTick.put(session.actorId, currentTick + SESSION_COOLDOWN_TICKS);
    }

    /** Lets a keeper go once Core's request for its ended session has ended. */
    private void drain(final long currentTick) {
        this.draining.entrySet().removeIf(entry -> {
            final Drain drain = entry.getValue();
            if (this.workOutcomes.outcome(drain.requestId()).isEmpty() && currentTick < drain.untilTick()) {
                return false;
            }
            this.workOutcomes.forget(drain.requestId());
            return true;
        });
    }

    /** A request Core still walks a keeper for after its session ended. */
    private record Drain(UUID requestId, long untilTick, VillagerHerdSession session) {
    }

    /**
     * One pass's outcome.
     *
     * @param activeSessions work sessions in progress after the pass
     * @param started sessions started this pass
     * @param completed sessions that finished their work this pass
     */
    public record HerdSummary(int activeSessions, int started, int completed) {
        /** @return whether anything changed this pass */
        public boolean changed() {
            return this.started > 0 || this.completed > 0;
        }
    }
}
