package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.InventoryService;
import java.util.Objects;
import java.util.function.Predicate;

/** No held player/store/craft goods may be selected by Core's unrestricted native BoatItem selector. */
final class VillagerCarriedBoatMaterials {
    private final InventoryService raw,usable;
    private final Predicate<VillagerResidentView> accounting;
    VillagerCarriedBoatMaterials(InventoryService raw,InventoryService usable,Predicate<VillagerResidentView> accounting) {
        this.raw=Objects.requireNonNull(raw);this.usable=Objects.requireNonNull(usable);this.accounting=Objects.requireNonNull(accounting);
    }
    boolean allowed(VillagerResidentView view) {
        try {
            if(!this.accounting.test(view)){return false;}
            var rawRead=this.raw.snapshot(view.actorId());var usableRead=this.usable.snapshot(view.actorId());
            if(!rawRead.succeeded()||!usableRead.succeeded()||rawRead.value().isEmpty()||usableRead.value().isEmpty()){return false;}
            var whole=rawRead.value().orElseThrow();var free=usableRead.value().orElseThrow();
            return whole.actorId().equals(view.actorId())&&free.actorId().equals(view.actorId())&&whole.detailsComplete()&&free.detailsComplete()
                &&whole.checkpointSequence()==free.checkpointSequence()&&whole.aggregateCounts().equals(free.aggregateCounts());
        }catch(RuntimeException unavailable){return false;}
    }
}
