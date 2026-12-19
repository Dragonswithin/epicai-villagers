package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Keeps every errand off a resident that stands behind its own home's door while that door still
 * holds a barricade block by day, until the door is open, for at most {@link #HOLD_TICKS} (Minds,
 * 2026-11-13, as director: no errand is asked of a resident whose own door is barricaded; the
 * barricade comes down first, or the errand waits).
 *
 * <p>Live 2026-11-13 on the test server, at the wake after a player joined: Sandwall's carpenter Raymond was
 * given the opening of his house's door while he stood twelve blocks away, and the door's record
 * waited on his walk for most of a minute; meanwhile his housemate Alina, standing inside beside the
 * blocked door, was sent to the storehouse chest three times and twice elsewhere, and every walk
 * failed out of the sealed house. {@link VillagerDoorBarricade} reads, each pass, which awake
 * residents stand behind which still-shut door ({@link #update}); this owner keeps them from other
 * owners while the door is opened, which the barricade's own pass still may ask of them. A door that
 * stays shut past {@link #HOLD_TICKS}, one Core will not let them break or one a housemate still
 * sleeps behind, frees them again with one line, since the hold must not become a cage of its own; the hold's start is
 * one line a door too.
 * State lives in memory; server-thread only.</p>
 */
final class VillagerShutInHold {
    /** How long residents behind one shut door are kept from errands while it is opened, in ticks: one minute. */
    static final long HOLD_TICKS = 1_200L;

    private final Logger logger;
    /** When each door, as {@code x,y,z}, was first seen shut with an awake resident behind it. */
    private final Map<String, Long> since = new HashMap<>();
    /** Doors whose hold has run out and been said, until they are open or nobody stands behind them. */
    private final Set<String> said = new HashSet<>();
    private Set<ActorId> held = Set.of();

    /** @param logger told once a door that stays shut past the hold frees its residents */
    VillagerShutInHold(final Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Takes this pass's reading.
     *
     * @param currentTick server tick
     * @param behind each still-shut door, as {@code x,y,z}, with the awake residents behind it by name
     * @return the residents now kept from every other owner
     */
    Set<ActorId> update(final long currentTick, final Map<String, Map<ActorId, String>> behind) {
        this.since.keySet().retainAll(behind.keySet());
        this.said.retainAll(behind.keySet());
        final Set<ActorId> keep = new HashSet<>();
        for (Map.Entry<String, Map<ActorId, String>> door : behind.entrySet()) {
            final boolean begun = !this.since.containsKey(door.getKey());
            final long first = this.since.computeIfAbsent(door.getKey(), ignored -> currentTick);
            if (begun) {
                // Said once a door, so a watch shows whom the hold reached (villagers-scout, 2026-11-14: no line said whether
                // Anita, behind a door of a house no survey sees, was held).
                this.logger.info(door.getValue().values().stream().sorted().toList() + " stand behind their own door at " + door.getKey()
                    + ", which still holds a barricade block: no errand is asked of them until it is open, " + HOLD_TICKS / 20L
                    + " s at most.");
            }
            if (currentTick - first < HOLD_TICKS) {
                keep.addAll(door.getValue().keySet());
            } else if (this.said.add(door.getKey())) {
                this.logger.info("The door at " + door.getKey() + " still holds a barricade block after " + HOLD_TICKS / 20L
                    + " s: " + door.getValue().values().stream().sorted().toList() + " behind it may be given errands again.");
            }
        }
        this.held = Set.copyOf(keep);
        return this.held;
    }

    /** @return the residents the last reading keeps from every other owner */
    Set<ActorId> held() {
        return this.held;
    }

    /** Forgets every door. */
    void stop() {
        this.since.clear();
        this.said.clear();
        this.held = Set.of();
    }
}
