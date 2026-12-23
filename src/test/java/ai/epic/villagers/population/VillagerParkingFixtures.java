package ai.epic.villagers.population;

import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.core.api.actor.ActorSpawnState;
import ai.epic.villagers.VillagerCoreApiFixture;
import java.io.IOException;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Test support: brings a {@link VillagerResidentParking} over Core fakes into the state in which an unpark could not bring one
 * resident back, for tests outside this package, whose clock setter is not theirs to call.
 */
public final class VillagerParkingFixtures {
    private VillagerParkingFixtures() {
    }

    /**
     * Parks everyone and unparks them again: Core brings back all but one resident, which it refuses once.
     *
     * @param core the Core fakes
     * @param parking the parking owner over them
     * @param missing the resident Core refuses
     * @param code why
     * @param clock the time its tries go by from now on, in milliseconds since the epoch
     * @throws IOException when the park or the unpark cannot be recorded
     */
    public static void unparkWithout(final VillagerCoreApiFixture core, final VillagerResidentParking parking,
        final VillagerResident missing, final String code, final LongSupplier clock) throws IOException {
        parking.clock(clock);
        parking.park(List::of);
        parking.unpark();
        parking.tick();
        for (ActorSpawnRequestId request : List.copyOf(core.mannequins.requests.keySet())) {
            if (core.mannequins.statuses.get(request).state() != ActorSpawnState.QUEUED) {
                continue;
            }
            if (core.mannequins.requests.get(request).ownerKey().equals(missing.owner().ownerKey())) {
                core.mannequins.fail(request, code);
            } else {
                core.mannequins.complete(request);
            }
        }
        parking.tick();
    }
}
