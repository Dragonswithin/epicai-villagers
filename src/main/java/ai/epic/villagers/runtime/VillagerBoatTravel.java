package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.actor.*;
import ai.epic.core.api.navigation.*;
import ai.epic.villagers.population.*;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.*;
import java.time.Instant;
import java.util.function.*;

/**
 * Lifecycle-owner vehicle permission, not a second navigation owner. Existing behavior owners admit
 * goals; Core chooses complete trips. A borrowed free boat or horse is never persisted as village property.
 * Grants and joins are transient and never supply boats or horses, steer, remount or invent native cleanup.
 * The server-thread owner retains the last unconfirmed withdrawal reply with its original binding until
 * Core confirms withdrawal or its actor registry confirms removal after an owner-required reply. Core's
 * actor removal forgets that grant. {@link VillagerRuntimeHost#stop()} reports a bounded sample of unresolved bindings.
 *
 * <p>The grant ({@link #BOATS}) names boats, chest boats and, since Core API 3.43, horses ("Build all
 * three, in order", HORSE in the residents' travel grant second): Core may then let a resident ride a loaded, tamed,
 * saddled, riderless horse at full health toward a goal an existing owner already admitted, when the ride beats the
 * walk, and the horse stays where the rider leaves it. Donkeys and mules are not granted. A carried-boat permission
 * still rides on the boat kinds.</p>
 */
final class VillagerBoatTravel {
    static final VehicleTravelGrant BOATS=new VehicleTravelGrant(Set.of(VehicleTravelKind.BOAT,VehicleTravelKind.CHEST_BOAT,VehicleTravelKind.HORSE),Optional.empty());
    private static final int SHUTDOWN_ACTOR_LIMIT = 4;
    private static final int SHUTDOWN_DETAIL_LIMIT = 256;
    private record Binding(UUID character,UUID body,UUID world) { }
    /** A withdrawal can only retire this binding after Core confirms it. Its last reply is for shutdown reporting. */
    private record Permission(Binding binding, VehicleTravelGrant grant, boolean withdrawing, String lastWithdrawal) {
        Permission(Binding binding, VehicleTravelGrant grant, boolean withdrawing) {
            this(binding, grant, withdrawing, "withdrawal=not_observed");
        }
    }
    private record Lease(UUID task,CarriedBoatPermission permission) { }
    private final Map<ActorId,Lease> carried=new HashMap<>();
    private final Supplier<Instant> clock;
    private final Predicate<VillagerResidentView> materialSafe;
    private final NavigationService navigation;
    private final Function<ActorId,ApiResult<ActorSnapshot>> snapshots;
    private final Function<ActorId,Optional<VillagerResident>> residents;
    private final Predicate<String> replacing;
    private final Map<ActorId,Permission> permissions=new HashMap<>();

    VillagerBoatTravel(NavigationService navigation,Function<ActorId,ApiResult<ActorSnapshot>> snapshots,
        Function<ActorId,Optional<VillagerResident>> residents,Predicate<String> replacing,
        Supplier<Instant> clock,Predicate<VillagerResidentView> materialSafe) {
        this.navigation=Objects.requireNonNull(navigation);this.snapshots=Objects.requireNonNull(snapshots);
        this.residents=Objects.requireNonNull(residents);this.replacing=Objects.requireNonNull(replacing);
        this.clock=Objects.requireNonNull(clock);this.materialSafe=Objects.requireNonNull(materialSafe);
    }

    /** Run before behavior admissions. Permission does not change any owner's existing task veto. */
    /** @return residents on a carried-boat task, whose Core trip continues through a rest */
    Set<ActorId> carryingActorIds() {
        return Set.copyOf(this.carried.keySet());
    }

    void tick(VillagerResidentCapture capture,boolean suspended) {
        if(suspended || !capture.complete()){stop();return;}
        final Map<ActorId,Binding> desired=new HashMap<>();
        for(var view:capture.residents()) {
            var lease=this.carried.get(view.actorId());
            if(lease!=null && (!lease.permission().expiresAt().isAfter(this.clock.get())||!materials(view))) {
                withdraw(view.actorId());
            }
            binding(view).ifPresent(value->desired.put(view.actorId(),value));
        }
        final Set<ActorId> handled=new HashSet<>();
        for(var entry:new ArrayList<>(this.permissions.entrySet())) {
            if(entry.getValue().withdrawing()||!entry.getValue().binding().equals(desired.get(entry.getKey()))) {
                withdraw(entry.getKey());handled.add(entry.getKey());
            }
        }
        for(var entry:desired.entrySet()) {
            if(this.permissions.containsKey(entry.getKey())||handled.contains(entry.getKey())){continue;}
            // A restarted owner cannot adopt an earlier claimed trip as a newly admitted task.
            final ApiResult<VehicleTripSnapshot> prior;
            try{prior=this.navigation.vehicleTrip(entry.getKey());}catch(RuntimeException failure){continue;}
            if(prior.value().isPresent()) {
                this.permissions.put(entry.getKey(),new Permission(entry.getValue(),BOATS,true));withdraw(entry.getKey());continue;
            }
            if(prior.outcome()!=ApiOutcome.NOT_FOUND){continue;}
            // Record uncertainty BEFORE the call: a lost reply must withdraw, never assume none.
            this.permissions.put(entry.getKey(),new Permission(entry.getValue(),BOATS,true));
            try {
                var granted=this.navigation.grantVehicleTravel(VillagerOwnership.PLUGIN_KEY,entry.getKey(),BOATS);
                if(granted.succeeded()&&granted.value().filter(BOATS::equals).isPresent()) {
                    this.permissions.put(entry.getKey(),new Permission(entry.getValue(),BOATS,false));
                }
            }catch(RuntimeException unknown){/* next pass must obtain a confirmed withdrawal */}
        }
    }

    boolean materials(VillagerResidentView view) {try{return this.materialSafe.test(view);}catch(RuntimeException unavailable){return false;}}

    /** Other keyed producers must clear actor-wide material permission before their own admission.
     * Refused/unknown replacement preserves the old grant, so neither permits a keyed goal. */
    static boolean loadedOnlyForKeyedGoal(NavigationService navigation,ActorId actor) {
        try {
            var result=navigation.grantVehicleTravel(VillagerOwnership.PLUGIN_KEY,actor,BOATS);
            return result.succeeded()&&result.value().filter(BOATS::equals).isPresent();
        }catch(RuntimeException unavailable){return false;}
    }

    /** Called only after a full keyed owner intent has been durably saved. */
    boolean allowCarried(UUID task,VillagerResidentView view,CarriedBoatPermission permission) {
        var held=this.permissions.get(view.actorId());var identity=binding(view);
        if(held==null||held.withdrawing()||identity.filter(held.binding()::equals).isEmpty()
            ||!permission.expiresAt().isAfter(this.clock.get())||!materials(view)){return false;}
        var lease=this.carried.get(view.actorId());if(lease!=null&&!lease.task().equals(task)){return false;}
        var grant=new VehicleTravelGrant(BOATS.kinds(),Optional.of(permission));
        this.permissions.put(view.actorId(),new Permission(held.binding(),held.grant(),true));
        try {
            var result=this.navigation.grantVehicleTravel(VillagerOwnership.PLUGIN_KEY,view.actorId(),grant);
            if(result.succeeded()&&result.value().filter(grant::equals).isPresent()) {
                this.permissions.put(view.actorId(),new Permission(held.binding(),grant,false));
                this.carried.put(view.actorId(),new Lease(task,permission));return true;
            }
        }catch(RuntimeException unknown){/* prior grant may survive; next pass must withdraw */}
        withdraw(view.actorId());return false;
    }
    void endCarried(UUID task,ActorId actor) {var lease=this.carried.get(actor);if(lease!=null&&lease.task().equals(task)){withdraw(actor);}}

    /** Confirm permission withdrawal only; this is never a declaration of native detachment. */
    void stop(){for(var actor:new ArrayList<>(this.permissions.keySet())){withdraw(actor);}}
    /** Summarizes still-pending bindings after stop without reading Core or issuing another grant. */
    Optional<String> unconfirmedWithdrawals() {
        int total = 0;
        var sample = new ArrayList<String>(SHUTDOWN_ACTOR_LIMIT);
        for (var entry : this.permissions.entrySet()) {
            var permission = entry.getValue();
            if (!permission.withdrawing()) continue;
            total++;
            if (sample.size() < SHUTDOWN_ACTOR_LIMIT) {
                String detail = permission.lastWithdrawal().replace("\r", "\\r").replace("\n", "\\n");
                if (detail.length() > SHUTDOWN_DETAIL_LIMIT) detail = detail.substring(0, SHUTDOWN_DETAIL_LIMIT) + "...";
                sample.add("actor=" + entry.getKey() + " body=" + permission.binding().body() + " " + detail);
            }
        }
        if (total == 0) return Optional.empty();
        String omitted = total > sample.size() ? " omitted=" + (total - sample.size()) : "";
        return Optional.of("Boat permission withdrawal remains unconfirmed for " + total + " actor(s) "
            + sample + omitted + ". Native trip cleanup remains unverified.");
    }
    private void withdraw(ActorId actor) {
        final var previous=this.permissions.get(actor);if(previous==null){return;}
        this.carried.remove(actor);
        this.permissions.put(actor,new Permission(previous.binding(),previous.grant(),true));
        final ApiResult<VehicleTravelGrant> result;
        try {
            result = this.navigation.grantVehicleTravel(VillagerOwnership.PLUGIN_KEY, actor, VehicleTravelGrant.none());
        } catch (RuntimeException unknown) {
            this.permissions.put(actor, new Permission(previous.binding(), previous.grant(), true,
                "exception=" + unknown.getClass().getName()));
            return;
        }
        String detail = "reply=absent";
        if (result != null) {
            if (result.succeeded() && result.value().filter(VehicleTravelGrant.none()::equals).isPresent()
                || result.outcome() == ApiOutcome.NOT_FOUND && result.code().equals("actor_not_found")) {
                this.permissions.remove(actor);
                return;
            }
            detail = "outcome=" + result.outcome() + " code=" + result.code();
            if (result.outcome() == ApiOutcome.UNAUTHORIZED && result.code().equals("vehicle_grant_owner_required")) {
                // Core checks ownership before replacing the grant, including for actors already removed.
                try {
                    var current = this.snapshots.apply(actor);
                    if (current != null && current.outcome() == ApiOutcome.NOT_FOUND && current.code().equals("actor_not_found")) {
                        this.permissions.remove(actor);
                        return;
                    }
                    detail += current == null ? " actor_lookup=absent" : " actor_lookup=" + current.outcome() + "/" + current.code();
                } catch (RuntimeException unknown) {
                    detail += " actor_lookup_exception=" + unknown.getClass().getName();
                }
            }
            if (result.succeeded()) detail += " returned_none=false";
        }
        this.permissions.put(actor, new Permission(previous.binding(), previous.grant(), true, detail));
    }

    private Optional<Binding> binding(VillagerResidentView view) {
        try {
            final var resident=this.residents.apply(view.actorId());
            if(resident.isEmpty()||!resident.orElseThrow().identityId().equals(view.resident().identityId())
                ||!resident.orElseThrow().owner().equals(view.resident().owner())||this.replacing.test(resident.orElseThrow().bedSlotKey())){return Optional.empty();}
            final var current=this.snapshots.apply(view.actorId()).value();
            if(current.isEmpty()){return Optional.empty();}
            final var snapshot=current.orElseThrow();
            if(!snapshot.actorId().equals(view.actorId())||!snapshot.ownerKey().equals(resident.orElseThrow().owner().ownerKey())
                ||!snapshot.ownerKey().namespace().equals(VillagerOwnership.PLUGIN_KEY.value())||!snapshot.bindingAvailable()
                ||snapshot.lifecycleState()!=ActorLifecycleState.ACTIVE&&snapshot.lifecycleState()!=ActorLifecycleState.HELD){return Optional.empty();}
            final var body=VillagerResidentDirectory.providerEntityId(snapshot);
            if(body.isEmpty()||!body.equals(VillagerResidentDirectory.providerEntityId(view.snapshot()))
                ||snapshot.position().filter(p->p.worldId().equals(view.world().getUID())).isEmpty()){return Optional.empty();}
            return Optional.of(new Binding(resident.orElseThrow().identityId(),body.orElseThrow(),view.world().getUID()));
        }catch(RuntimeException unavailable){return Optional.empty();}
    }

    /** Read-only exact join. Missing/uncertain progress never means arrival or clean detachment. */
    ApiResult<VehicleTripSnapshot> trip(VillagerResidentView view) {
        final var permission=this.permissions.get(view.actorId());final var current=binding(view);
        if(permission==null||permission.withdrawing()||current.filter(permission.binding()::equals).isEmpty()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE,"resident_boat_identity_unconfirmed","No confirmed current character/body grant.");
        }
        try {
            var result=this.navigation.vehicleTrip(view.actorId());if(result.value().isEmpty()){return result;}
            var trip=result.value().orElseThrow();
            if(!trip.actorId().equals(view.actorId())||!trip.riderBodyId().equals(permission.binding().body())
                ||!trip.goal().worldId().equals(permission.binding().world())||!trip.currentGrant().equals(permission.grant())) {
                return ApiResult.failure(ApiOutcome.UNAVAILABLE,"resident_boat_trip_mismatch","Trip does not match this current character/body/world grant.");
            }
            var root=this.navigation.status(trip.requestId());
            if(root.value().filter(status->status.actorId().equals(view.actorId())&&status.requestId().equals(trip.requestId())
                &&status.target().equals(trip.goal())).isEmpty()) {
                return ApiResult.failure(ApiOutcome.UNAVAILABLE,"resident_boat_root_unconfirmed","Original navigation root is unavailable or mismatched.");
            }
            return result;
        }catch(RuntimeException unavailable){return ApiResult.failure(ApiOutcome.UNAVAILABLE,"resident_boat_trip_unavailable","Current native trip evidence is unavailable.");}
    }

    /** Bounded operator evidence only; never creates, grants or controls a trip. */
    List<String> report(VillagerResidentView view) {
        final var permission=this.permissions.get(view.actorId());
        final String header="Boat travel character="+view.resident().identityId()+" actor="+view.actorId()
            +" grant="+(permission==null?"none":permission.withdrawing()?"withdrawal_unconfirmed":permission.grant().carried().isPresent()?"BOAT,CHEST_BOAT,HORSE,KEYED_CARRIED":"BOAT,CHEST_BOAT,HORSE");
        var read=trip(view);if(read.value().isEmpty()){return List.of(header,"Current trip="+read.code()+"; no arrival or detachment inferred.");}
        var trip=read.value().orElseThrow();
        return List.of(header,"root="+trip.requestId()+" body="+trip.riderBodyId()+" vehicle="+trip.vehicleEntityId()+" kind="+trip.kind()+" phase="+trip.phase(),
            "vehicle_position="+trip.vehiclePosition().map(p->p.x()+"/"+p.y()+"/"+p.z()).orElse("UNKNOWN")
                +" navigation_child="+trip.navigationChild()+" interaction_child="+trip.interactionChild()+" captured_tick="+trip.capturedTick()+"; ordinary root status owns goal completion");
    }
}
