package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(VillagerTestDatabase.class)
final class VillagerAnimalPenStoreTest {
    private VillagerDatabase database;
    private final UUID world=UUID.randomUUID();
    @BeforeEach void database(final VillagerDatabase database) { this.database=database; }

    private VillagerAnimalPenStore.Plan plan() {
        return new VillagerAnimalPenStore.Plan(UUID.randomUUID(),this.world+":10:64:20",this.world,"minecraft:sheep",
            new VillagerAnimalPenLayout.Site(30,64,40),"minecraft:oak_fence","minecraft:oak_fence_gate",false,Optional.empty());
    }

    @Test
    void reservationAndCompletionSurviveNewReaderWithoutCreditingItemsOrAnimals() throws IOException {
        final var plan=this.plan();
        new VillagerAnimalPenStore(this.database).save(plan);
        assertEquals(List.of(plan),new VillagerAnimalPenStore(this.database).load());
        new VillagerAnimalPenStore(this.database).save(plan.finished());
        assertEquals(List.of(plan.finished()),new VillagerAnimalPenStore(this.database).load());
    }

    @Test
    void identityReuseCannotSilentlyMovePhysicalReservationOrChangeSpecies() throws IOException {
        final var store=new VillagerAnimalPenStore(this.database);
        final var original=this.plan();
        store.save(original);
        final var moved=new VillagerAnimalPenStore.Plan(original.id(),original.village(),original.world(),original.animal(),
            new VillagerAnimalPenLayout.Site(50,64,40),original.fence(),original.gate(),true,Optional.empty());
        assertThrows(IOException.class,()->store.save(moved));
        final var changed=new VillagerAnimalPenStore.Plan(original.id(),original.village(),original.world(),"minecraft:cow",
            original.site(),original.fence(),original.gate(),true,Optional.empty());
        assertThrows(IOException.class,()->store.save(changed));
        assertEquals(List.of(original),store.load(),"both rejected writes leave persisted footprint untouched");
    }

    @Test
    void conflictingPlanCannotReserveSamePhysicalFootprintTwice() throws IOException {
        final var store=new VillagerAnimalPenStore(this.database);
        final var original=this.plan();
        store.save(original);
        assertThrows(IOException.class,()->store.save(this.plan()));
        assertEquals(List.of(original),store.load());
    }
}
