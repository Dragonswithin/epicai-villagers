package ai.epic.villagers.population;

import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSummary;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.villagers.core.VillagerActorListing;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Finds the residents Core has no actor for and nobody is bringing back, and hands each over to be put back as itself.
 *
 * <p>A resident on the roster keeps its bed, whatever Core lists ({@link VillagerPopulationSurvey}), so one Core has lost
 * would otherwise leave its bed empty for good. Core reports a registered actor whose body is missing, and
 * {@link VillagerReplacementCoordinator#recordBodyMissing} answers that; it does not report a record it refused at its
 * start, or an actor removed by another hand. Each {@link #tick} compares the roster with Core's complete listing. A
 * resident missing from it for {@link #LOST_AFTER_TICKS} is handed over, which in the plugin queues it at
 * {@link VillagerReplacementCoordinator#putBack}: the same character comes back at a dawn, carrying nothing.</p>
 *
 * <p>The host names who is followed already: a resident an unpark could not bring back
 * ({@link VillagerResidentParking#bringsBack}), one with a debt at its bed, a traveller or trader on the road, a bed still
 * being provisioned, and a visiting seller ({@link VillagerResidentRoster#visitingSeller}). An incomplete listing says
 * nothing about anybody. How long someone has been missing is known in memory only and starts over with a restart. The host
 * runs this only while the villages are awake. Server-thread only.</p>
 */
public final class VillagerLostResidents {
    /**
     * How long Core must have listed no actor for a resident, in server ticks: as for a traveller
     * ({@code VillagerRelocations}), and long enough for an owner that removes an actor to remove its roster row too.
     */
    static final long LOST_AFTER_TICKS = 600L;

    private final ActorService actors;
    private final VillagerResidentRoster roster;
    private final Predicate<VillagerResident> followed;
    private final Consumer<VillagerResident> lost;
    private final Map<UUID, Long> missingSince = new HashMap<>();

    /**
     * @param actors Core's actor service
     * @param roster the resident roster
     * @param followed whether another owner brings a resident back, or it has no actor on purpose
     * @param lost has a lost resident put back as itself
     */
    public VillagerLostResidents(final ActorService actors, final VillagerResidentRoster roster,
        final Predicate<VillagerResident> followed, final Consumer<VillagerResident> lost) {
        this.actors = Objects.requireNonNull(actors, "actors");
        this.roster = Objects.requireNonNull(roster, "roster");
        this.followed = Objects.requireNonNull(followed, "followed");
        this.lost = Objects.requireNonNull(lost, "lost");
    }

    /**
     * Compares the roster with Core once.
     *
     * @param currentTick the server tick
     */
    public void tick(final long currentTick) {
        final VillagerActorListing listing = VillagerActorListing.read(this.actors);
        if (!listing.complete()) {
            return;
        }
        final Set<OwnerKey> listed = listing.actors().stream().map(ActorSummary::ownerKey).collect(Collectors.toSet());
        final Set<UUID> missing = new HashSet<>();
        for (VillagerResident resident : this.roster.all()) {
            if (listed.contains(resident.owner().ownerKey()) || this.followed.test(resident)) {
                continue;
            }
            missing.add(resident.identityId());
            if (currentTick - this.missingSince.computeIfAbsent(resident.identityId(), ignored -> currentTick) >= LOST_AFTER_TICKS) {
                // Counted afresh: one that could not be queued now is handed over again after the same time.
                this.missingSince.put(resident.identityId(), currentTick);
                this.lost.accept(resident);
            }
        }
        this.missingSince.keySet().retainAll(missing);
    }
}
