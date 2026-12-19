package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.List;
import java.util.UUID;

/** Builds resident views and captures for coordinator tests without a reconciler. */
final class VillagerResidentViews {
    private VillagerResidentViews() {
    }

    static VillagerResidentView view(
        final VillagerWorldFixture world,
        final int bedX,
        final String profession,
        final VillagerScheduleKind schedule,
        final VillagerDailyPhase phase,
        final boolean onDuty
    ) {
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            world.worldId(), bedX, 64, 0, profession, "male"
        );
        final VillagerResident resident = new VillagerResident(
            owner, UUID.randomUUID(), "Resident" + bedX, schedule, 0L
        );
        final ActorSnapshot snapshot = VillagerCoreApiFixture.snapshot(
            owner.actorId(), owner.ownerKey(),
            VillagerCoreApiFixture.position(bedX + 0.5D, 64.0D, 0.5D), true, UUID.randomUUID()
        );
        return new VillagerResidentView(
            resident, snapshot, world.world(), world.location(bedX + 0.5D, 64.0D, 0.5D),
            phase, onDuty, "village-a", world.location(8.0D, 64.0D, 0.0D)
        );
    }

    static VillagerResidentCapture capture(final long tick, final VillagerResidentView... views) {
        return new VillagerResidentCapture(List.of(views), true, tick);
    }

    static VillagerResidentView withPhase(
        final VillagerResidentView view,
        final VillagerDailyPhase phase,
        final boolean onDuty
    ) {
        return new VillagerResidentView(
            view.resident(), view.snapshot(), view.world(), view.position(), phase, onDuty,
            view.villageKey(), view.villageCenter()
        );
    }
}
