package ai.epic.villagers.runtime;

import ai.epic.core.api.control.HorseTamingSnapshot;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.role.VillagerLivestockKind;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Farmer breeding belongs to actual recorded closed pens; specialist work keeps its existing scope.
 * A penned mount is fed only on Core's native horse read: {@link #mountMayBreed} admits an adult,
 * riderless animal of the pen's kind that no player or other village owns.
 */
final class VillagerFarmerHerds {
    record Group(VillagerLivestockKind kind,List<VillagerAnimal> animals,Predicate<VillagerAnimal> current,boolean shear) { }
    private VillagerFarmerHerds() { }
    static List<Group> groups(final VillagerResidentView view,final List<VillagerAnimal> animals,
        final Function<VillagerResidentView,List<VillagerAnimalPenStore.Plan>> closedPens) {
        final var specialist=VillagerLivestockKind.keptBy(view.professionId());
        if(specialist.isPresent()) {
            final var kind=specialist.orElseThrow();
            return List.of(new Group(kind,animals.stream().filter(animal->animal.kind()==kind).toList(),animal->true,true));
        }
        if(!ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId())) { return List.of(); }
        final var admitted=closedPens.apply(view);
        return java.util.Arrays.stream(VillagerLivestockKind.values()).map(kind->{
            final Predicate<VillagerAnimal> current=animal->contains(closedPens.apply(view),view,kind,animal);
            return new Group(kind,animals.stream().filter(animal->contains(admitted,view,kind,animal)).toList(),current,false);
        }).filter(group->!group.animals().isEmpty()).toList();
    }
    /**
     * Whether a farmer may feed this penned mount to breed it. A horse must be tamed by a current body of
     * the farmer's village, because an untamed horse cannot breed and a player's is not the village's. A
     * camel needs no taming and its tamed flag proves no custody, so only a foreign owner refuses it.
     *
     * @param kind the pen's mount kind
     * @param read Core's current native read of the animal, empty when unavailable
     * @param animal the surveyed entity
     * @param world the pen's world
     * @param villageBodies the native bodies of the village's current residents
     */
    static boolean mountMayBreed(final VillagerLivestockKind kind,final Optional<HorseTamingSnapshot> read,final UUID animal,
        final UUID world,final Set<UUID> villageBodies) {
        if(!kind.mount() || read.isEmpty()) { return false; }
        final var horse=read.orElseThrow();
        if(!horse.target().equals(animal) || !horse.position().worldId().equals(world) || !horse.typeKey().equals(kind.entityType())
            || !horse.adult() || !horse.riders().isEmpty()) { return false; }
        final boolean ours=horse.owner().filter(villageBodies::contains).isPresent();
        return kind==VillagerLivestockKind.HORSE ? horse.tamed() && ours : ours || horse.owner().isEmpty();
    }
    private static boolean contains(final List<VillagerAnimalPenStore.Plan> pens,final VillagerResidentView view,
        final VillagerLivestockKind kind,final VillagerAnimal animal) {
        return animal.kind()==kind && pens.stream()
            .filter(plan->plan.village().equals(view.villageKey()) && plan.world().equals(view.world().getUID()) && plan.animal().equals(kind.entityType()))
            .anyMatch(plan->VillagerPenStockingTruth.inside(plan,VillagerWorldPositions.of(new org.bukkit.Location(view.world(),animal.x(),animal.y(),animal.z()))));
    }
}
