package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.control.ControlService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Animals;

/**
 * Selects surplus adults in each farmer's closed pen on the server thread. Core owns
 * the fight and native drops. This owner rechecks the breeder reserve and retains
 * uncertain engagements until the original directed fight settles.
 */
final class VillagerPenCulling {
    private static final Set<String> FARM_KINDS=Set.of("minecraft:cow","minecraft:sheep","minecraft:pig","minecraft:chicken");
    private static final long MAX_TICKS=1200, REST_TICKS=200;
    record Animal(UUID id,boolean adult,boolean protectedAnimal,double x,double y,double z) { }
    @FunctionalInterface interface Reader { List<Animal> read(World world,VillagerAnimalPenStore.Plan pen); }
    private static final class Cull {
        final VillagerResidentView original;
        final VillagerAnimalPenStore.Plan pen;
        final UUID animal,body;
        final long started;
        boolean stopping;
        Cull(VillagerResidentView view,VillagerAnimalPenStore.Plan pen,UUID animal,long tick) {
            this.original=view;this.pen=pen;this.animal=animal;this.started=tick;
            this.body=VillagerResidentDirectory.providerEntityId(view.snapshot()).orElseThrow();
        }
    }
    private final ControlService control;
    private final Function<VillagerResidentView,List<VillagerAnimalPenStore.Plan>> pens;
    private final Map<ActorId,Cull> active=new HashMap<>();
    private final Map<UUID,Long> resting=new HashMap<>();
    private Reader animals=paper();
    private Predicate<VillagerResidentView> allowed=view->true;
    private long nowTick;
    VillagerPenCulling(ControlService control,Function<VillagerResidentView,List<VillagerAnimalPenStore.Plan>> pens) {
        this.control=control;this.pens=pens;
    }
    void animals(Reader reader){this.animals=Objects.requireNonNull(reader);}
    void allowed(Predicate<VillagerResidentView> policy){this.allowed=Objects.requireNonNull(policy);}
    Set<ActorId> actors(){return Set.copyOf(this.active.keySet());}
    Set<UUID> targets(){return this.active.values().stream().map(c->c.animal).collect(java.util.stream.Collectors.toUnmodifiableSet());}
    boolean preempt(ActorId actor){var cull=this.active.get(actor);if(cull==null){return false;}cull.stopping=true;this.resting.put(cull.pen.id(),this.nowTick+REST_TICKS);settle(actor,cull);return true;}
    void stop(){for(var actor:List.copyOf(this.active.keySet())){preempt(actor);}}

    int tick(long tick,VillagerResidentCapture capture,boolean enabled,Set<ActorId> busy,Set<ActorId> reservedAnimalsOwners,
        Set<UUID> reservedAnimals,boolean admission) {
        this.nowTick=tick;
        for(var entry:Map.copyOf(this.active).entrySet()) {
            var actor=entry.getKey();var cull=entry.getValue();
            var view=capture.byActor(actor).orElse(null);
            if(!enabled||!capture.complete()||view==null||!eligible(view)||!same(view,cull)
                ||tick-cull.started>=MAX_TICKS||!current(view,cull.pen,cull.animal)) {cull.stopping=true;}
            try {
                var read=this.control.engagement(VillagerOwnership.PLUGIN_KEY,actor);
                if(read.outcome()==ApiOutcome.NOT_FOUND&&read.code().equals("not_engaged")) {
                    this.active.remove(actor);this.resting.put(cull.pen.id(),tick+REST_TICKS);continue;
                }
                if(read.value().isEmpty()){cull.stopping=true;}
                else if(!ownsFight(read.value().orElseThrow(),cull)) {
                    // A reflex/other owner took over: never disengage its different target.
                    this.active.remove(actor);this.resting.put(cull.pen.id(),tick+REST_TICKS);continue;
                }
            }catch(RuntimeException unknown){cull.stopping=true;}
            if(cull.stopping){this.resting.put(cull.pen.id(),tick+REST_TICKS);settle(actor,cull);}
        }
        if(!enabled||!capture.complete()||!admission){return 0;}
        for(var view:capture.residents().stream().sorted(Comparator.comparing(v->v.actorId().toString())).toList()) {
            if(!eligible(view)||busy.contains(view.actorId())||reservedAnimalsOwners.contains(view.actorId())||this.active.containsKey(view.actorId())){continue;}
            try {
                var engagement=this.control.engagement(VillagerOwnership.PLUGIN_KEY,view.actorId());
                if(engagement.outcome()!=ApiOutcome.NOT_FOUND||!engagement.code().equals("not_engaged")){continue;}
                for(var pen:this.pens.apply(view)) {
                    if(!owned(view,pen)||tick<this.resting.getOrDefault(pen.id(),0L)
                        ||this.active.values().stream().anyMatch(c->c.pen.id().equals(pen.id()))){continue;}
                    var adults=adults(view,pen);
                    var target=adults.stream().skip(2).filter(a->!reservedAnimals.contains(a.id())&&!targets().contains(a.id())).findFirst();
                    if(target.isEmpty()){continue;}
                    var cull=new Cull(view,pen,target.orElseThrow().id(),tick);
                    this.active.put(view.actorId(),cull); // Lost reply must retain its exact target for safe cancellation.
                    try {
                        var result=this.control.engage(VillagerOwnership.PLUGIN_KEY,view.actorId(),cull.animal);
                        if(result.value().isPresent()){return 1;}
                        cull.stopping=true;settle(view.actorId(),cull);
                    }catch(RuntimeException unknown){cull.stopping=true;}
                    this.resting.put(pen.id(),tick+REST_TICKS);return 0;
                }
            }catch(RuntimeException unavailable){/* no current animal/pen/engagement evidence, no new strike */}
        }
        return 0;
    }
    private boolean eligible(VillagerResidentView view) {
        try{return VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId())&&view.phase()==VillagerDailyPhase.ACTIVE&&!view.onDuty()
            &&view.snapshot().bindingAvailable()&&view.position()!=null&&VillagerResidentDirectory.providerEntityId(view.snapshot()).isPresent()
            &&Math.abs(view.position().getY()-view.villageCenter().getY())<=ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB&&this.allowed.test(view);
        }catch(RuntimeException unavailable){return false;}
    }
    private static boolean same(VillagerResidentView view,Cull cull) {
        return view.resident().identityId().equals(cull.original.resident().identityId())&&view.world().getUID().equals(cull.pen.world())
            &&VillagerResidentDirectory.providerEntityId(view.snapshot()).filter(cull.body::equals).isPresent();
    }
    private static boolean owned(VillagerResidentView view,VillagerAnimalPenStore.Plan pen) {
        return pen.built()&&pen.village().equals(view.villageKey())&&pen.world().equals(view.world().getUID())&&FARM_KINDS.contains(pen.animal());
    }
    private List<Animal> adults(VillagerResidentView view,VillagerAnimalPenStore.Plan pen) {
        return this.animals.read(view.world(),pen).stream().filter(a->a.adult()&&!a.protectedAnimal())
            .filter(a->Math.abs(a.y()-view.villageCenter().getY())<=ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB)
            .filter(a->VillagerFarmProducts.inside(pen,view.world(),a.x(),a.y(),a.z()))
            .sorted(Comparator.comparing(a->a.id().toString())).toList();
    }
    private boolean current(VillagerResidentView view,VillagerAnimalPenStore.Plan pen,UUID target) {
        try{return owned(view,pen)&&this.pens.apply(view).contains(pen)&&adults(view,pen).stream().skip(2).anyMatch(a->a.id().equals(target));}
        catch(RuntimeException unknown){return false;}
    }
    private void settle(ActorId actor,Cull cull) {
        try {
            var read=this.control.engagement(VillagerOwnership.PLUGIN_KEY,actor);
            if(read.outcome()==ApiOutcome.NOT_FOUND&&read.code().equals("not_engaged")){this.active.remove(actor);return;}
            if(read.value().isEmpty()){return;}
            if(!ownsFight(read.value().orElseThrow(),cull)){this.active.remove(actor);return;}
            var stop=this.control.disengage(VillagerOwnership.PLUGIN_KEY,actor);
            if(stop.succeeded()||stop.outcome()==ApiOutcome.NOT_FOUND&&stop.code().equals("not_engaged")){this.active.remove(actor);}
        }catch(RuntimeException unknown){/* retain draining ownership, never declare clean cancellation */}
    }
    private static boolean ownsFight(ai.epic.core.api.control.EngagementSnapshot fight,Cull cull) {
        return fight.directed() && fight.targetEntityId().equals(cull.animal);
    }
    static Reader paper() {
        return (world,pen)->{
            for(int x=pen.site().minX();x<=pen.site().minX()+6;x+=6){for(int z=pen.site().minZ();z<=pen.site().minZ()+6;z+=6){
                if(!world.isChunkLoaded(x>>4,z>>4)){throw new IllegalStateException("pen footprint unloaded");}
            }}
            return world.getNearbyEntities(new Location(world,pen.site().minX()+3.5,pen.site().feetY()+1,pen.site().minZ()+3.5),3.5,4,3.5,
                entity->entity instanceof Animals).stream().map(entity->(Animals)entity)
                .filter(a->a.isValid()&&!a.isDead()&&a.getType().getKey().toString().equals(pen.animal()))
                .map(a->{var at=a.getLocation();return new Animal(a.getUniqueId(),a.isAdult(),a.customName()!=null||a.isLeashed()||a.isInWater(),at.getX(),at.getY(),at.getZ());}).toList();
        };
    }
}
