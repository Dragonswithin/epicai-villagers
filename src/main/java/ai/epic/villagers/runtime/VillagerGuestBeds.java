package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.control.BedSnapshot;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.time.Instant;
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

/** Real single-use guest-bed custody, supported host-floor placement and temporary sleeping reservations. Never a home. */
final class VillagerGuestBeds implements VillagerDailyRhythmCoordinator.GuestSleep {
    private final VillagerGuestBedStore store;
    private final ControlService control;
    private final InventoryService inventory;
    private final WorldActionService worldActions;
    private final VillagerGatherBuildings buildings;
    private final VillagerGuestBedFloors floors;
    private final Consumer<ActorId> release;
    private final Supplier<Set<UUID>> knownIdentities;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<UUID,VillagerGuestBedStore.Place> places = new HashMap<>();
    private final Map<UUID,Optional<BedSnapshot>> observed = new HashMap<>();
    private final Map<UUID,VillagerResidentView> residents = new HashMap<>();
    private final Map<String,ActorId> claimed = new HashMap<>();
    private record Check(long tick, String reason) { }
    private final Map<UUID,Check> checks = new HashMap<>();
    private boolean readable;
    private long nextCheck;
    private int nextHost;
    private long observedTick=Long.MIN_VALUE;

    VillagerGuestBeds(final VillagerGuestBedStore store, final ControlService control, final InventoryService inventory,
        final WorldActionService worldActions, final VillagerGatherBuildings buildings, final VillagerGuestBedFloors floors,
        final Supplier<Set<UUID>> knownIdentities, final Consumer<ActorId> release, final Supplier<Instant> clock, final Logger logger) {
        this.store=store; this.control=control; this.inventory=inventory; this.worldActions=worldActions;
        this.buildings=buildings; this.floors=floors; this.knownIdentities=knownIdentities; this.release=release; this.clock=clock; this.logger=logger;
        try {
            store.load().forEach(place -> this.places.put(place.identity(),place));
            this.readable=true;
        } catch (IOException failure) { logger.warning("Guest-bed custody could not be read: " + failure.getMessage()); }
    }

    Optional<Boolean> placedSpare(final UUID identity) {
        if (!this.readable) { return Optional.empty(); }
        if (!this.places.containsKey(identity)) { return Optional.of(false); }
        return this.observed.getOrDefault(identity,Optional.empty()).map(bed -> true);
    }

    Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new HashSet<>();
        this.places.values().stream().filter(place -> !place.committed()).forEach(place -> {
            final var resident=this.residents.get(place.identity());
            if (resident!=null) { active.add(resident.actorId()); }
        });
        return Set.copyOf(active);
    }

    void observe(final VillagerResidentCapture capture) {
        if (!capture.complete() || !this.readable || capture.capturedTick()==this.observedTick) { return; }
        this.observedTick=capture.capturedTick();
        this.residents.clear();
        capture.residents().forEach(view -> this.residents.put(view.resident().identityId(),view));
        final Set<UUID> identities=this.knownIdentities.get();
        this.checks.keySet().retainAll(identities);
        for (var place : List.copyOf(this.places.values())) {
            if (!identities.contains(place.identity())) { this.remove(place.identity()); continue; }
            if (!this.residents.containsKey(place.identity())) { this.observed.put(place.identity(),Optional.empty()); continue; }
            this.refresh(place);
        }
    }

    void tick(final long tick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy) {
        if (!capture.complete() || !this.readable) { return; }
        this.observe(capture);
        this.residents.values().stream().filter(view -> view.phase()==VillagerDailyPhase.SLEEPING || view.onDuty()
            || alarmed.contains(view.villageKey())).forEach(view -> this.preempt(view.actorId(),tick));
        if (tick<this.nextCheck) { return; }
        this.nextCheck=tick+100;
        final var hosts=capture.residents();
        for (int scanned=0; scanned<hosts.size(); scanned++) {
            final var view=hosts.get(Math.floorMod(this.nextHost++,hosts.size()));
            final UUID identity=view.resident().identityId();
            if (this.places.containsKey(identity)) { this.checked(identity,tick,"has_custody"); continue; }
            final Optional<SurveyedBuilding> house=this.house(view);
            if (house.isEmpty()) { this.checked(identity,tick,"no_surveyed_house"); continue; }
            if (this.adopt(view,house.orElseThrow())) { this.checked(identity,tick,"adopted_actual_bed"); break; }
            if (view.phase()==VillagerDailyPhase.SLEEPING || view.onDuty()
                || view.phase()==VillagerDailyPhase.RETURNING_HOME && !this.atHome(view) || busy.contains(view.actorId()) || alarmed.contains(view.villageKey())) {
                this.checked(identity,tick,"withheld phase="+view.phase()+" duty="+view.onDuty()+" busy="+busy.contains(view.actorId())
                    +" alarm="+alarmed.contains(view.villageKey())+" at_home="+this.atHome(view));
                break;
            }
            final var carriedResult=this.inventory.snapshot(view.actorId());
            final var carriedRead=carriedResult.value();
            final int carried=carriedRead.map(snapshot -> snapshot.aggregateCounts().getOrDefault(VillagerGuestBedCrafting.STRAW_BED,0)).orElse(0);
            if (carried<=0) { this.checked(identity,tick,carriedRead.isEmpty() ? "carried_stock_unavailable outcome="+carriedResult.outcome()+" code="+bounded(carriedResult.code()) : "no_available_carried_bed"); break; }
            final var owner=view.resident().owner();
            final Set<VillagerGuestBedFloors.Cell> reserved=new HashSet<>();
            this.places.values().stream().filter(place -> place.world().equals(owner.worldUuid())).forEach(place -> {
                reserved.add(place.site().foot()); reserved.add(place.site().head());
            });
            final var chosen=this.floors.choose(view.world(),house.orElseThrow(),
                new VillagerGuestBedFloors.Cell(owner.bedX(),owner.bedY(),owner.bedZ()),reserved);
            this.checked(identity,tick,this.floors.lastDecision(view.world(),new VillagerGuestBedFloors.Cell(owner.bedX(),owner.bedY(),owner.bedZ())));
            chosen.ifPresent(site -> this.place(view,site,tick));
            break; // One eligible host-floor search per pass, rotated even when its candidates fail.
        }
    }

    private static String cell(final WorldPosition at) { return (int)Math.floor(at.x())+"/"+(int)Math.floor(at.y())+"/"+(int)Math.floor(at.z()); }
    private static String bounded(final String text) { return text.length()<=96 ? text : text.substring(0,96); }

    private void checked(final UUID identity, final long tick, final String reason) { this.checks.put(identity,new Check(tick,reason)); }

    List<String> report(final VillagerResidentView view) {
        final UUID identity=view.resident().identityId();
        final var stockRead=this.inventory.snapshot(view.actorId());
        final var stock=stockRead.value().map(snapshot -> Integer.toString(snapshot.aggregateCounts().getOrDefault(VillagerGuestBedCrafting.STRAW_BED,0)))
            .orElse("unknown outcome="+stockRead.outcome()+" code="+bounded(stockRead.code()));
        final var custody=this.places.get(identity);
        final var check=this.checks.get(identity);
        final var house=this.house(view);
        return List.of("Bedding "+view.resident().identityName()+" actor="+view.actorId()+" identity="+identity
            +" phase="+view.phase()+" on_duty="+view.onDuty()+" bedding_capture_tick="+(this.observedTick==Long.MIN_VALUE ? "none" : Long.toString(this.observedTick)),
            "carried_available="+stock+" custody="+(!this.readable ? "unavailable" : custody==null ? "none" : custody.committed() ? "committed "+custody.site() : "pending "+custody.site()+" request="+custody.request().map(Object::toString).orElse("none"))
                +" cached_house="+house.map(value -> value.minimum()+".."+value.maximum()+" doors="+value.doorways().size()+" inside="+value.doorways().stream().limit(4)
                    .map(door -> cell(door.inside())).toList()).orElse("none"),
            "last_placement_check="+(check==null ? "not_checked" : "tick="+check.tick()+" "+check.reason())
                +"; a report never advances the host/floor search or starts work");
    }

    private void refresh(final VillagerGuestBedStore.Place place) {
        final var view=this.residents.get(place.identity());
        final var read=this.control.bedSnapshot(this.position(view,place.site().foot()));
        final Optional<BedSnapshot> actual=read.value().filter(bed -> bed.blockKey().equals("minecraft:straw_bed")
            && sameCell(bed.foot(),place.world(),place.site().foot()) && bed.facing()==place.site().facing());
        this.observed.put(place.identity(),actual);
        if (actual.isPresent()) {
            if (!place.committed() && place.request().isPresent()) {
                final var receipt=this.worldActions.receipt(new WorldActionRequestId(place.request().orElseThrow())).value()
                    .filter(value -> value.actorId().equals(view.actorId()) && value.kind()==WorldActionKind.PLACE_BLOCK
                        && sameCell(value.target(),place.world(),place.site().foot()) && value.afterBlockKey().equals("minecraft:straw_bed")
                        && value.inventoryDelta().getOrDefault(VillagerGuestBedCrafting.STRAW_BED,0)==-1);
                if (receipt.isPresent() && this.save(new VillagerGuestBedStore.Place(place.identity(),place.world(),place.site(),place.request(),true))) {
                    this.logger.info("Native straw guest-bed placement receipt and both actual halves confirmed: "+receipt.orElseThrow());
                }
            }
            return;
        }
        if (read.outcome()==ApiOutcome.UNAVAILABLE) { return; } // Unknown is never absence, stock or a refund.
        if (!place.committed() && place.request().isPresent()) {
            final var id=new WorldActionRequestId(place.request().orElseThrow());
            final var status=this.worldActions.status(id);
            final var receipt=this.worldActions.receipt(id);
            if (receipt.value().isPresent()) {
                this.logger.info("Guest straw-bed placement committed then is no longer usable; no refund: " + receipt.value().orElseThrow());
            } else if (!status.value().map(value -> value.state()==WorldActionState.FAILED).orElse(false)
                && !(status.outcome()==ApiOutcome.NOT_FOUND && receipt.outcome()==ApiOutcome.NOT_FOUND)) {
                return; // Pending/uncertain/unsupported evidence never authorizes a second placement.
            }
        }
        // Loaded non-bed/incomplete/replaced native halves prove this is no usable spare. Never restore consumed bedding.
        this.remove(place.identity());
    }

    private boolean adopt(final VillagerResidentView view, final SurveyedBuilding house) {
        for (var cell:this.floors.existing(view.world(),house,view.resident().owner().bedY())) {
            final var read=this.control.bedSnapshot(this.position(view,cell)).value().filter(bed -> bed.blockKey().equals("minecraft:straw_bed"));
            if (read.isEmpty()) { continue; }
            final BedSnapshot bed=read.orElseThrow();
            if (this.places.values().stream().anyMatch(place -> sameCell(bed.foot(),place.world(),place.site().foot()))) { continue; }
            final var foot=new VillagerGuestBedFloors.Cell((int)bed.foot().x(),(int)bed.foot().y(),(int)bed.foot().z());
            final var site=new VillagerGuestBedFloors.Site(foot,bed.facing());
            if (!this.floors.supported(view.world(),foot) || !this.floors.supported(view.world(),site.head())) { continue; }
            final var adopted=new VillagerGuestBedStore.Place(view.resident().identityId(),bed.foot().worldId(),
                site,Optional.empty(),true);
            if (this.save(adopted)) {
                this.observed.put(adopted.identity(),Optional.of(bed));
                this.logger.info(view.resident().identityName()+" keeps an existing real straw guest bed at "+bed.foot()+"; no items created.");
                return true;
            }
        }
        return false;
    }

    private void place(final VillagerResidentView view, final VillagerGuestBedFloors.Site site, final long tick) {
        final Optional<String> air=this.floors.placementAir(view.world(),site);
        if (air.isEmpty()) { this.checked(view.resident().identityId(),tick,"placement_cells_changed_since_selection"); return; }
        // Recheck both cells and preserve the actual loaded air variant for Core CAS.
        this.release.accept(view.actorId());
        final UUID id=UUID.randomUUID();
        final var intent=new VillagerGuestBedStore.Place(view.resident().identityId(),view.world().getUID(),site,Optional.of(id),false);
        if (!this.save(intent)) { this.checked(intent.identity(),tick,"custody_write_failed"); return; }
        // Durable reservation precedes physical submission, avoiding a duplicate after restart.
        final var held=this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY,view.actorId(),Optional.of(VillagerGuestBedCrafting.STRAW_BED));
        if (!held.succeeded()) {
            this.remove(intent.identity());
            this.checked(intent.identity(),tick,"held_item_refused outcome="+held.outcome()+" code="+bounded(held.code()));
            return;
        }
        final var submitted=this.worldActions.submit(new WorldActionRequest(new WorldActionRequestId(id),view.actorId(),WorldActionKind.PLACE_BLOCK,
            this.position(view,site.foot()),Optional.of(VillagerGuestBedCrafting.STRAW_BED),air.orElseThrow(),
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY,view.resident().owner().ownerKey(),Set.of(WorldActionKind.PLACE_BLOCK),
                "villagers_guest_bed",this.clock.get().plusSeconds(90)),new MutationConstraints(true,false,true,true,2),true,
            Optional.empty(),Optional.empty(),Optional.empty(),Optional.of(site.placedState())));
        if (submitted.value().isEmpty()) { this.remove(intent.identity()); }
        this.checked(intent.identity(),tick,"placement_submit accepted="+submitted.value().isPresent()+" outcome="+submitted.outcome()
            +" code="+bounded(submitted.code())+" intent_id="+id);
        this.logger.info(view.resident().identityName()+" places its native straw guest bed on its house floor at "+site
            +" request="+id+" outcome="+submitted.code()+"; actual receipt/halves decide completion.");
    }

    @Override public Optional<WorldPosition> bed(final VillagerResidentView guest, final VillagerDailyRhythmCoordinator.GuestPlace place) {
        if (!this.readable) { return Optional.empty(); }
        final Optional<SurveyedBuilding> house=this.buildings.surveyed(guest.villageKey()).stream()
            .filter(building -> contains(building,place.at().getX(),place.at().getY(),place.at().getZ())).findFirst();
        if (house.isEmpty()) { return Optional.empty(); }
        return this.places.values().stream().filter(VillagerGuestBedStore.Place::committed)
            .filter(stored -> stored.world().equals(guest.world().getUID()) && contains(house.orElseThrow(),stored.site().foot().x(),stored.site().foot().y(),stored.site().foot().z()))
            .flatMap(stored -> this.control.bedSnapshot(this.position(guest,stored.site().foot())).value()
                .filter(bed -> sameCell(bed.foot(),stored.world(),stored.site().foot()) && bed.facing()==stored.site().facing()).stream())
            .filter(bed -> bed.blockKey().equals("minecraft:straw_bed") && !bed.occupied() && !bed.destroysOnUse())
            .filter(bed -> this.supported(guest,bed))
            .filter(bed -> !this.claimed.containsKey(key(bed.foot())) || this.claimed.get(key(bed.foot())).equals(guest.actorId()))
            .min(Comparator.comparingDouble(bed -> Math.hypot(bed.head().x()-place.at().getX(),bed.head().z()-place.at().getZ())))
            .map(BedSnapshot::head);
    }

    @Override public boolean claim(final ActorId guest, final WorldPosition target) {
        final var read=this.control.bedSnapshot(target).value().filter(bed -> bed.blockKey().equals("minecraft:straw_bed")
            && !bed.occupied() && !bed.destroysOnUse() && this.places.values().stream()
                .anyMatch(stored -> stored.committed() && sameCell(bed.foot(),stored.world(),stored.site().foot())));
        if (read.isEmpty()) { return false; }
        final var view=this.residents.values().stream().filter(resident -> resident.actorId().equals(guest)).findFirst();
        if (view.isEmpty() || !this.supported(view.orElseThrow(),read.orElseThrow())) { return false; }
        final String key=key(read.orElseThrow().foot());
        final ActorId other=this.claimed.get(key);
        if (other!=null && !other.equals(guest)) { return false; }
        this.claimed.entrySet().removeIf(entry -> entry.getValue().equals(guest) && !entry.getKey().equals(key));
        this.claimed.put(key,guest);
        return true;
    }
    @Override public void retain(final Set<ActorId> held) { this.claimed.values().removeIf(actor -> !held.contains(actor)); }

    boolean preempt(final ActorId actor, final long tick) {
        final var pending=this.residents.values().stream().filter(view -> view.actorId().equals(actor)).findFirst()
            .map(view -> this.places.get(view.resident().identityId())).filter(place -> !place.committed() && place.request().isPresent());
        if (pending.isEmpty()) { return false; }
        final var place=pending.orElseThrow();
        this.refresh(place);
        final var current=this.places.get(place.identity());
        if (current==null || current.committed()) { return true; }
        if (VillagerCoreCancels.worldAction(this.worldActions,place.request().orElseThrow())) { this.remove(place.identity()); }
        return true;
    }
    void stop() { this.activeActorIds().forEach(actor -> this.preempt(actor,0)); this.claimed.clear(); this.nextCheck=0; this.observedTick=Long.MIN_VALUE; }

    boolean atHome(final VillagerResidentView view) {
        return view.position()!=null && this.house(view).filter(building -> contains(building,
            view.position().getX(),view.position().getY(),view.position().getZ())).isPresent();
    }

    private Optional<SurveyedBuilding> house(final VillagerResidentView view) {
        final var owner=view.resident().owner();
        return this.buildings.surveyed(view.villageKey()).stream().filter(building -> contains(building,owner.bedX(),owner.bedY(),owner.bedZ()))
            .min(Comparator.comparingDouble(building -> (building.maximum().x()-building.minimum().x())*(building.maximum().z()-building.minimum().z())));
    }
    private boolean supported(final VillagerResidentView view, final BedSnapshot bed) {
        return this.floors.supported(view.world(),new VillagerGuestBedFloors.Cell((int)bed.foot().x(),(int)bed.foot().y(),(int)bed.foot().z()))
            && this.floors.supported(view.world(),new VillagerGuestBedFloors.Cell((int)bed.head().x(),(int)bed.head().y(),(int)bed.head().z()));
    }
    private WorldPosition position(final VillagerResidentView view, final VillagerGuestBedFloors.Cell cell) {
        return VillagerWorldPositions.blockCenter(view.world(),cell.x(),cell.y(),cell.z());
    }
    private static boolean contains(final SurveyedBuilding house, final double x, final double y, final double z) {
        return x>=house.minimum().x() && x<=house.maximum().x() && y>=house.minimum().y() && y<=house.maximum().y()
            && z>=house.minimum().z() && z<=house.maximum().z();
    }
    private static boolean sameCell(final WorldPosition at, final UUID world, final VillagerGuestBedFloors.Cell cell) {
        return at.worldId().equals(world) && (int)Math.floor(at.x())==cell.x() && (int)Math.floor(at.y())==cell.y() && (int)Math.floor(at.z())==cell.z();
    }
    private static String key(final WorldPosition at) { return at.worldId()+":"+(int)Math.floor(at.x())+":"+(int)Math.floor(at.y())+":"+(int)Math.floor(at.z()); }
    private boolean save(final VillagerGuestBedStore.Place place) {
        try { this.store.save(place); this.places.put(place.identity(),place); return true; }
        catch (IOException failure) { this.logger.warning("Guest-bed custody was not written: "+failure.getMessage()); return false; }
    }
    private void remove(final UUID identity) {
        try { this.store.remove(identity); this.places.remove(identity); this.observed.remove(identity); this.checks.remove(identity); }
        catch (IOException failure) { this.logger.warning("Guest-bed custody was not cleared: "+failure.getMessage()); }
    }
}
