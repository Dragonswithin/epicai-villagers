package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.perception.EndermanFocus;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.EntitySightSnapshot;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.behavior.VillagerThreatPolicy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiPredicate;
import org.bukkit.Location;

/**
 * Remembers the threats each village's lookouts can see, and those its residents report.
 *
 * <p>Guards act only on what a guard or a villager can see. A village's
 * lookouts are its on-duty guards (called-up guards included) and every awake resident. Every {@link #LOOK_PERIOD_TICKS} each lookout looks around through
 * Core's {@link PerceptionService#visibleEntities} (what its eyes could see by turning, 32 blocks out), at most
 * {@link #MAX_SCENES_PER_PASS} lookouts a pass. A seen entity that is not a Core actor or a
 * spectator is a threat when {@link VillagerThreatPolicy#isThreat} says so: a hostile mob guards
 * can reach, or a player the village holds hostile (the {@code hostilePlayer} test, player and
 * village key). It counts only inside the village's defended area ({@link VillagerDefendedArea},
 * which reaches every home of the village). A threat is remembered for
 * {@link #MEMORY_TICKS} after it was last seen, so a mob that steps behind a wall is still
 * answered. A threat a lookout sees before anyone in its village has is a {@link Sighting}: a
 * villager who saw it calls the guards, and a guard who saw it calls other guards for backup when
 * it needs them ({@link VillagerDangerCalls}); {@link #sightings} lists the pass's sightings. {@link #report} adds a threat a resident saw, as when a village turns hostile to a
 * player in front of a witness; it is remembered for {@link #REPORT_MEMORY_TICKS}, long enough
 * for an off-duty guard to be called up and stand up from bed. {@link #threats} lists a village's
 * threats nearest the center first. Server-thread only.</p>
 */
public final class VillagerThreatWatch {
    static final long LOOK_PERIOD_TICKS = 20L;
    static final int MAX_SCENES_PER_PASS = 8;
    static final long MEMORY_TICKS = 100L;
    static final long REPORT_MEMORY_TICKS = 400L;

    private final PerceptionService perception;
    private final BiPredicate<UUID, String> hostilePlayer;
    private final Map<String, Map<UUID, Seen>> seen = new HashMap<>();
    private final Map<ActorId, Long> nextLookTick = new HashMap<>();
    private List<Sighting> sightings = List.of();

    /**
     * Creates the watch.
     *
     * @param perception Core perception service for lookouts' scenes
     * @param hostilePlayer whether a player (entity id) is hostile to a village (key)
     */
    public VillagerThreatWatch(final PerceptionService perception, final BiPredicate<UUID, String> hostilePlayer) {
        this.perception = java.util.Objects.requireNonNull(perception, "perception");
        this.hostilePlayer = java.util.Objects.requireNonNull(hostilePlayer, "hostilePlayer");
    }

    /**
     * Looks through the eyes of the lookouts that are due, then forgets threats whose memory span
     * has passed.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @return scenes read this pass
     */
    public int tick(final long currentTick, final VillagerResidentCapture capture) {
        this.sightings = new ArrayList<>();
        if (!capture.complete()) {
            return 0;
        }
        final Map<String, VillagerResidentCapture.Village> villages = capture.villages();
        final List<VillagerResidentView> due = lookouts(capture).stream()
            .sorted(Comparator.comparingLong(view -> this.nextLookTick.getOrDefault(view.actorId(), 0L)))
            .toList();
        this.nextLookTick.keySet().retainAll(due.stream().map(VillagerResidentView::actorId).toList());
        int scenes = 0;
        for (VillagerResidentView lookout : due) {
            if (scenes >= MAX_SCENES_PER_PASS) {
                break;
            }
            if (currentTick < this.nextLookTick.getOrDefault(lookout.actorId(), 0L)) {
                continue;
            }
            this.nextLookTick.put(lookout.actorId(), currentTick + LOOK_PERIOD_TICKS);
            final ApiResult<EntitySightSnapshot> sight = this.perception.visibleEntities(lookout.actorId());
            scenes++;
            final VillagerResidentCapture.Village village = villages.get(lookout.villageKey());
            if (sight.succeeded() && village != null) {
                final VillagerDefendedArea area = village.defendedArea();
                sight.value().ifPresent(snapshot -> this.observe(lookout, area, snapshot, currentTick, capture));
            }
        }
        this.seen.keySet().retainAll(villages.keySet());
        for (Map<UUID, Seen> village : this.seen.values()) {
            village.values().removeIf(entry -> currentTick > entry.forgetTick());
        }
        this.sightings = List.copyOf(this.sightings);
        return scenes;
    }

    /** @return threats lookouts saw first in the latest pass, whose seers may call for guards */
    public List<Sighting> sightings() {
        return this.sightings;
    }

    /**
     * Lists a village's remembered threats.
     *
     * @param villageKey village cluster key
     * @param center the village center
     * @return threats nearest the center first, each with the guards it takes
     */
    public List<VillagerDefenceAllocator.Threat> threats(final String villageKey, final Location center) {
        final List<VillagerDefenceAllocator.Threat> threats = new ArrayList<>();
        this.seen.getOrDefault(villageKey, Map.of()).forEach((entityId, entry) -> threats.add(
            new VillagerDefenceAllocator.Threat(
                entityId, entry.position().x(), entry.position().y(), entry.position().z(),
                VillagerThreatPolicy.guardsNeeded(entry.entityTypeKey())
            )
        ));
        threats.sort(Comparator.comparingDouble(threat -> horizontalSquared(threat.x(), threat.z(), center)));
        return threats;
    }

    /**
     * Adds a threat a resident saw.
     *
     * @param villageKey the resident's village
     * @param entityId the threat
     * @param entityTypeKey its entity type, such as {@code minecraft:player}
     * @param position where it was seen
     * @param currentTick server tick
     */
    public void report(
        final String villageKey,
        final UUID entityId,
        final String entityTypeKey,
        final WorldPosition position,
        final long currentTick
    ) {
        final long until = currentTick + REPORT_MEMORY_TICKS;
        this.remember(villageKey, entityId, new Seen(entityTypeKey, position, until, until));
    }

    /** Forgets every threat and look. */
    public void stop() {
        this.seen.clear();
        this.nextLookTick.clear();
        this.sightings = List.of();
    }

    /** On-duty guards and every awake resident with a known position. */
    private static List<VillagerResidentView> lookouts(final VillagerResidentCapture capture) {
        return capture.residents().stream()
            .filter(view -> view.onDuty() || (view.phase() != VillagerDailyPhase.SLEEPING && view.position() != null))
            .toList();
    }

    private void observe(
        final VillagerResidentView lookout,
        final VillagerDefendedArea area,
        final EntitySightSnapshot snapshot,
        final long currentTick,
        final VillagerResidentCapture capture
    ) {
        final Location center = area.center();
        for (VisibleEntityFact fact : snapshot.entities()) {
            if (fact.actorId().isPresent() || fact.spectator()
                || !fact.position().worldId().equals(center.getWorld().getUID())) {
                continue;
            }
            final boolean player = VillagerThreatPolicy.PLAYER_TYPE.equals(fact.entityTypeKey());
            final boolean hostilePlayer = player && this.hostilePlayer.test(fact.entityId(), lookout.villageKey());
            if (fact.entityTypeKey().equals("minecraft:enderman")
                && fact.endermanFocus().kind() == EndermanFocus.Kind.NONE) {
                final Map<UUID, Seen> known = this.seen.get(lookout.villageKey());
                if (known != null) {
                    known.computeIfPresent(fact.entityId(), (id, old) -> old.reportUntil() >= currentTick
                        ? new Seen(old.entityTypeKey(), old.position(), old.reportUntil(), old.reportUntil()) : null);
                }
                continue;
            }
            if (!VillagerThreatPolicy.isThreat(fact, hostilePlayer, actor -> capture.byActor(actor)
                    .filter(view -> view.villageKey().equals(lookout.villageKey())).isPresent())
                || !area.contains(fact.position().x(), fact.position().y(), fact.position().z())) {
                continue;
            }
            final boolean known = this.seen.getOrDefault(lookout.villageKey(), Map.of()).containsKey(fact.entityId());
            this.remember(lookout.villageKey(), fact.entityId(),
                new Seen(fact.entityTypeKey(), fact.position(), currentTick + MEMORY_TICKS, Long.MIN_VALUE));
            if (!known) {
                this.sightings.add(new Sighting(
                    lookout.actorId(), fact.entityId(), fact.entityTypeKey(),
                    VillagerRolePolicyCatalog.isGuardRole(lookout.professionId())
                ));
            }
        }
    }

    private static double horizontalSquared(final double x, final double z, final Location center) {
        final double dx = x - center.getX();
        final double dz = z - center.getZ();
        return dx * dx + dz * dz;
    }

    /** Keeps the newest position and the later of the two forget ticks. */
    private void remember(final String villageKey, final UUID entityId, final Seen sighting) {
        this.seen.computeIfAbsent(villageKey, ignored -> new HashMap<>()).merge(entityId, sighting, (old, fresh) ->
            new Seen(fresh.entityTypeKey(), fresh.position(), Math.max(old.forgetTick(), fresh.forgetTick()),
                Math.max(old.reportUntil(), fresh.reportUntil())));
    }

    /**
     * A threat a lookout saw before anyone in its village had.
     *
     * @param caller the resident that saw it
     * @param entityId the threat
     * @param entityTypeKey its entity type
     * @param byGuard whether the seer is a guard, who calls only for backup
     */
    public record Sighting(ActorId caller, UUID entityId, String entityTypeKey, boolean byGuard) {
    }

    /** Retains confirmed source lifetimes so a visibly calm mob cannot erase a separate direct report. */
    private record Seen(String entityTypeKey, WorldPosition position, long forgetTick, long reportUntil) {
    }
}
