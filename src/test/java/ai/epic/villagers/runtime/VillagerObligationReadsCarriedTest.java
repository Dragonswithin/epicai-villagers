package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * {@link VillagerObligationReads#inventory} answers Core API 3.44's {@code carried} read of a resident's pockets with
 * what its character owes left out, as {@code snapshot} does, so goods owed to a player never look spare while the
 * resident is away without a body.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerObligationReadsCarriedTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();

    @Test
    void whatACharacterOwesIsLeftOutOfWhatItCarries(final VillagerDatabase database) throws IOException {
        final var farmer = VillagerResidentViews.view(this.world, 10, "farmer", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        final var capture = VillagerResidentViews.capture(1L, farmer);
        final var ledger = new VillagerObligations(new VillagerObligationStore(database), () -> 1L, Logger.getLogger("test"));
        final ItemKey oak = new ItemKey("minecraft:oak_log");
        ledger.receiving(new ExchangeRequestId(UUID.randomUUID()), VillagerRequestId.random(), farmer.resident().identityId(),
            UUID.randomUUID(), List.of(new VillagerObligations.Line(oak, 2, VillagerObligationStore.Purpose.MATERIAL)));
        final var inventory = new VillagerObligationReads(ledger).inventory(this.core.inventory,
            id -> capture.byActor(id).map(view -> view.resident().identityId()));
        this.core.inventory.carry(farmer.actorId(), oak.value(), 5);

        final var carried = inventory.carried(farmer.actorId()).value().orElseThrow();
        assertEquals(3, carried.inventory().aggregateCounts().get(oak), "two of the five are owed");
        assertFalse(carried.bodiless());
    }
}
