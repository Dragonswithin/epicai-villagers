package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.villagers.VillagerWorldFixture;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class VillagerStoreCustomerWaitTest {
    private final VillagerWorldFixture world=new VillagerWorldFixture();

    @Test
    void waitingAnchorIsClonedAndKeepsTheSameInclusiveThreeDimensionalLeash() {
        final var wait=new VillagerStoreCustomerWait();
        final var player=this.world.location(1,64,0);
        assertTrue(wait.present(this.world.location(0,64,0),Optional.of(player),48));
        player.setX(49);
        assertTrue(wait.present(this.world.location(100,64,0),Optional.of(player),48));
        player.setY(64.1);
        assertFalse(wait.present(this.world.location(100,64,0),Optional.of(player),48),"vertical separation is not silently ignored");
        player.setX(-48); player.setY(64);
        assertFalse(wait.present(this.world.location(100,64,0),Optional.of(player),48),"mutating a Location did not move the stored meeting");
    }

    @Test
    void missingPlayerWrongWorldOrNoPriorMeetingCannotQualifyAsWaiting() {
        final var wait=new VillagerStoreCustomerWait();
        final var seller=this.world.location(100,64,0);
        assertFalse(wait.present(seller,Optional.of(this.world.location(1,64,0)),48));
        assertFalse(wait.present(seller,Optional.empty(),48));
        assertTrue(wait.present(seller,Optional.of(this.world.location(99,64,0)),48));
        final var other=new VillagerWorldFixture(UUID.randomUUID());
        assertFalse(wait.present(seller,Optional.of(other.location(99,64,0)),48));
    }
}
