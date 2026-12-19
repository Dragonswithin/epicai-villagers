package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.population.VillagerResident;
import java.util.Objects;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * One live resident as observed in a reconciliation pass, with the village it belongs to and
 * the Villagers-owned daily phase it is in; behavior coordinators read only this view.
 *
 * @param resident roster character
 * @param snapshot Core snapshot captured in the pass
 * @param world loaded world holding the resident's bed
 * @param position last known position when it lies in that world, otherwise null
 * @param phase daily phase at capture time
 * @param onDuty whether a guard rhythm is inside its active window
 * @param villageKey stable village cluster key
 * @param villageCenter shared village center
 */
public record VillagerResidentView(
    VillagerResident resident,
    ActorSnapshot snapshot,
    World world,
    Location position,
    VillagerDailyPhase phase,
    boolean onDuty,
    String villageKey,
    Location villageCenter
) {
    /** Validates the required fields. */
    public VillagerResidentView {
        Objects.requireNonNull(resident, "resident");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(villageKey, "villageKey");
        Objects.requireNonNull(villageCenter, "villageCenter");
    }

    /** @return the Core actor identity */
    public ActorId actorId() {
        return this.snapshot.actorId();
    }

    /** @return the resident's profession identifier */
    public String professionId() {
        return this.resident.owner().professionId();
    }
}
