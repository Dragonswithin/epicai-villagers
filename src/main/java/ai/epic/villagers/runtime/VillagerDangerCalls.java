package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.behavior.VillagerThreatPolicy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Has a villager who sees danger call the guards at once, and a guard who needs help call other
 * guards for backup (guards come only when a villager sees danger and calls
 * them, villagers do it right away, and guards are lookouts too).
 *
 * <p>Each pass, a resident other than a guard calls out in a line above its head, turned toward the
 * danger ({@link VillagerSpeech}), when it is the first in its village to see a threat
 * ({@link VillagerThreatWatch#sightings}), or when it starts to flee one (a {@code threat_flight}
 * episode naming it). A guard that is first to see a threat calls for backup when it needs it:
 * the threat takes more than one guard ({@link VillagerThreatPolicy#guardsNeeded}), it is already
 * fighting, or it saw more than one threat in the pass. A caller calls again only after
 * {@link #CALL_COOLDOWN_TICKS}, and a flight is called once. The call is the villager's side of the alarm: the same pass the threat is in the
 * village's watch or flight list, so the guard response sends a guard at it. Server-thread
 * only.</p>
 */
public final class VillagerDangerCalls {
    static final long CALL_COOLDOWN_TICKS = 200L;

    private final VillagerSpeech speech;
    private final Map<ActorId, Long> quietUntil = new HashMap<>();
    private final Set<Call> calledFlights = new HashSet<>();

    /**
     * Creates the calls.
     *
     * @param speech the residents' lines
     */
    public VillagerDangerCalls(final VillagerSpeech speech) {
        this.speech = java.util.Objects.requireNonNull(speech, "speech");
    }

    /**
     * Runs one pass.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param sightings threats residents saw first this pass
     * @param episodes open reflex episodes by resident
     * @return calls made this pass
     */
    public int tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final List<VillagerThreatWatch.Sighting> sightings,
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> episodes
    ) {
        if (!capture.complete()) {
            return 0;
        }
        int calls = 0;
        final Map<ActorId, Integer> seenBy = new HashMap<>();
        sightings.forEach(sighting -> seenBy.merge(sighting.caller(), 1, Integer::sum));
        for (VillagerThreatWatch.Sighting sighting : sightings) {
            if (sighting.byGuard() && !needsBackup(sighting, seenBy, episodes)) {
                continue;
            }
            final String line = sighting.byGuard() ? backupLine(sighting.entityTypeKey()) : line(sighting.entityTypeKey());
            if (this.call(sighting.caller(), sighting.entityId(), line, currentTick)) {
                calls++;
            }
        }
        final Set<Call> open = new HashSet<>();
        for (VillagerResidentView view : capture.residents()) {
            if (VillagerRolePolicyCatalog.isGuardRole(view.professionId())) {
                continue;
            }
            for (VillagerReflexEpisodes.Episode episode : episodes.getOrDefault(view.actorId(), List.of())) {
                if (episode.kind() != ReflexEpisodeKind.THREAT_FLIGHT || episode.threatEntity().isEmpty()) {
                    continue;
                }
                final Call flight = new Call(view.actorId(), episode.threatEntity().orElseThrow());
                open.add(flight);
                if (this.calledFlights.add(flight) && this.call(flight.caller(), flight.threat(), line(""), currentTick)) {
                    calls++;
                }
            }
        }
        this.calledFlights.retainAll(open);
        this.quietUntil.values().removeIf(until -> currentTick >= until);
        return calls;
    }

    /** Forgets every call. */
    public void stop() {
        this.quietUntil.clear();
        this.calledFlights.clear();
    }

    private boolean call(final ActorId caller, final UUID threat, final String line, final long currentTick) {
        if (currentTick < this.quietUntil.getOrDefault(caller, Long.MIN_VALUE)) {
            return false;
        }
        this.quietUntil.put(caller, currentTick + CALL_COOLDOWN_TICKS);
        return this.speech.say(caller, line, threat, currentTick);
    }

    /** A guard needs backup for a heavy threat, while it fights, or when it sees several at once. */
    private static boolean needsBackup(
        final VillagerThreatWatch.Sighting sighting,
        final Map<ActorId, Integer> seenBy,
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> episodes
    ) {
        final boolean fighting = episodes.getOrDefault(sighting.caller(), List.of()).stream()
            .anyMatch(episode -> episode.kind() == ReflexEpisodeKind.GUARD_ENGAGEMENT);
        return VillagerThreatPolicy.guardsNeeded(sighting.entityTypeKey()) > 1
            || fighting
            || seenBy.getOrDefault(sighting.caller(), 0) > 1;
    }

    /** What a guard shouts for backup. */
    static String backupLine(final String typeKey) {
        return VillagerThreatPolicy.PLAYER_TYPE.equals(typeKey) ? "Backup! Hostile player!" : "Backup! Over here!";
    }

    /** What a villager shouts for a kind of danger. */
    static String line(final String typeKey) {
        if (VillagerThreatPolicy.PLAYER_TYPE.equals(typeKey)) {
            return "Guards! Over here!";
        }
        if (typeKey.contains("zombie") || typeKey.contains("husk") || typeKey.contains("drowned")) {
            return "Zombies! Guards, help!";
        }
        if (typeKey.contains("pillager") || typeKey.contains("vindicator") || typeKey.contains("evoker")
            || typeKey.contains("ravager") || typeKey.contains("illusioner") || typeKey.contains("witch")
            || typeKey.contains("vex")) {
            return "Raiders! Guards, to arms!";
        }
        return "Help! Guards!";
    }

    private record Call(ActorId caller, UUID threat) {
    }
}
