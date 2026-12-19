package ai.epic.villagers.runtime;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.Raid;
import org.bukkit.World;

/**
 * Reports the villages a vanilla raid is under way in, so each stays in hiding for the whole raid
 * (residents stay inside the gather building and guards on their posts until the
 * raid ends; a player starts a raid, and one that stalls waits for the next player to clear it).
 *
 * <p>Each pass reads the ongoing raids of every world a village lies in through the
 * {@link RaidCenters} boundary ({@link #paper}: {@code World#getRaids} with
 * {@code Raid.RaidStatus.ONGOING}, the pause between waves included) and maps each raid's center
 * to the villages whose defended area contains it. {@link VillagerVillageAlert} keeps those
 * villages alarmed. A replacement checks the ongoing raids directly against its durable homes, including when nobody survives to appear in a capture. Nothing here points a guard at a raider: guards still fight only what they or
 * villagers see. Each raid's start and end in a village is logged. Server-thread only.</p>
 */
public final class VillagerRaidWatch {
    /** Reads the centers of a world's ongoing raids. */
    @FunctionalInterface
    public interface RaidCenters {
        /**
         * Lists ongoing raids.
         *
         * @param world a loaded world
         * @return the center of each raid in it that is still ongoing
         */
        List<Location> ongoing(World world);
    }

    private final RaidCenters raids;
    private final Logger logger;
    private Set<String> raiding = Set.of();

    /**
     * Creates the watch.
     *
     * @param raids reads ongoing raid centers
     * @param logger plugin logger for raids starting and ending in a village
     */
    public VillagerRaidWatch(final RaidCenters raids, final Logger logger) {
        this.raids = Objects.requireNonNull(raids, "raids");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @return the Paper reader: each ongoing raid's center */
    public static RaidCenters paper() {
        return world -> world.getRaids().stream()
            .filter(raid -> raid.getStatus() == Raid.RaidStatus.ONGOING)
            .map(Raid::getLocation)
            .toList();
    }

    /**
     * Finds the villages with a raid under way.
     *
     * @param capture latest resident capture
     * @return village keys whose defended area holds an ongoing raid's center
     */
    public Set<String> tick(final VillagerResidentCapture capture) {
        if (!capture.complete()) {
            return this.raiding;
        }
        final Map<UUID, List<Location>> centers = new HashMap<>();
        final Set<String> now = new HashSet<>();
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final List<Location> ongoing = centers.computeIfAbsent(
                village.world().getUID(), ignored -> this.raids.ongoing(village.world())
            );
            if (ongoing.stream().anyMatch(center -> village.defendedArea().contains(center))) {
                now.add(village.key());
            }
        }
        now.stream().filter(key -> !this.raiding.contains(key)).forEach(key ->
            this.logger.info("Village " + key + " is raided: its residents stay in hiding until the raid ends."));
        this.raiding.stream().filter(key -> !now.contains(key)).forEach(key ->
            this.logger.info("Village " + key + " raid is over."));
        this.raiding = Set.copyOf(now);
        return this.raiding;
    }

    /** Reads current Paper raids without refreshing duty, loading terrain, or broadcasting an alarm.
     * Materializes the candidate village's recorded home geometry only when its world actually has an ongoing raid. */
    public boolean atReplacement(final World world,
        final java.util.function.Supplier<List<ai.epic.villagers.subject.VillageBedOwnerKey>> homes) {
        final List<Location> ongoing = this.raids.ongoing(world);
        if (ongoing.isEmpty()) {
            return false;
        }
        final var owners = homes.get();
        if (owners.isEmpty()) {
            return true;
        }
        final var members = owners.stream().map(owner ->
            new VillagerVillageClusterSupport.Member(owner.actorId(), owner, world)).toList();
        final var area = VillagerDefendedArea.around(VillagerVillageClusterSupport.averageCenter(members), owners);
        return ongoing.stream().anyMatch(area::contains);
    }

    /** Forgets the raids seen. */
    public void stop() {
        this.raiding = Set.of();
    }
}
