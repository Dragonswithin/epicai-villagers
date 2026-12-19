package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.api.VillagerStanding;
import ai.epic.villagers.population.VillagerResidentDirectory;
import java.util.List;
import org.bukkit.Location;

/**
 * Matches a resident's own fresh Core entity sight to its recorded social standing. Player UUIDs and
 * resident character identities are separate. A visible resident is resolved through its stable
 * actor in the current capture, never by body UUID. Leisure alone chooses and submits a route.
 */
final class VillagerSocialSpace {
    private VillagerSocialSpace() { }

    static List<VisibleEntityFact> seen(final VillagerResidentView observer, final VillagerStanding standing,
        final VillagerResidentCapture capture, final PerceptionService perception, final long tick) {
        if (standing.dislikedPlayers().isEmpty() && standing.dislikedResidents().isEmpty()) {
            return List.of();
        }
        return perception.visibleEntities(observer.actorId()).value()
            .filter(sight -> sight.actorId().equals(observer.actorId()) && sight.capturedTick() <= tick && tick <= sight.staleAfterTick())
            .stream().flatMap(sight -> sight.entities().stream())
            .filter(fact -> !fact.spectator() && fact.position().worldId().equals(observer.world().getUID())
                && Math.abs(fact.position().y() - observer.position().getY()) <= VillagerResidentEncounters.MEET_RISE)
            .filter(fact -> fact.actorId().isPresent()
                ? capture.byActor(fact.actorId().orElseThrow()).filter(other -> !other.actorId().equals(observer.actorId())
                    && other.world() != null && other.world().equals(observer.world())
                    && standing.dislikedResidents().contains(other.resident().identityId())
                    && VillagerResidentDirectory.providerEntityId(other.snapshot()).filter(fact.entityId()::equals).isPresent()).isPresent()
                : fact.entityTypeKey().equals("minecraft:player") && standing.dislikedPlayers().contains(fact.entityId()))
            .toList();
    }

    static double nearest(final Location from, final List<VisibleEntityFact> people) {
        return people.stream().mapToDouble(person -> Math.hypot(from.getX() - person.position().x(),
            from.getZ() - person.position().z())).min().orElse(Double.POSITIVE_INFINITY);
    }

    /** Near people must get farther away from the first step. A route past a farther person must stay outside meeting distance. */
    static boolean clears(final Location from, final Location goal, final List<VisibleEntityFact> people) {
        final double dx = goal.getX() - from.getX();
        final double dz = goal.getZ() - from.getZ();
        final double lengthSquared = dx * dx + dz * dz;
        for (final VisibleEntityFact person : people) {
            final WorldPosition point = person.position();
            final double x = from.getX() - point.x();
            final double z = from.getZ() - point.z();
            final double dot = x * dx + z * dz;
            if (Math.hypot(x, z) <= VillagerResidentEncounters.MEET_BLOCKS) {
                if (dot < 0 || Math.hypot(x + dx, z + dz) <= VillagerResidentEncounters.MEET_BLOCKS) {
                    return false;
                }
            } else {
                final double closest = lengthSquared == 0 ? 0 : Math.clamp(-dot / lengthSquared, 0.0D, 1.0D);
                if (Math.hypot(x + closest * dx, z + closest * dz) <= VillagerResidentEncounters.MEET_BLOCKS) {
                    return false;
                }
            }
        }
        return true;
    }
}
