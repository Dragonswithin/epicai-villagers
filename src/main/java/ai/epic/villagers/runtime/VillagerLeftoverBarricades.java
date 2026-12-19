package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.villagers.api.VillagerDailyPhase;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * Finds barricades left standing in doors nobody would open and has them opened, and says what that
 * look reads ({@link #tick}, {@link #describe}). A barricade's record lives in memory, and a park,
 * restart, death or time jump can forget it or remove whoever would open it; this owner reads the
 * door cells on the first eligible pass, then spreads regular follow-up checks across village host passes. It takes
 * for a barricade only a block {@link VillagerBarricadeLedger} holds as one a resident placed there, so
 * the earth of a door worldgen half buried is never broken as a barricade.
 *
 * <p>A door found is put among {@link VillagerHomeBarricades#records} with the village that found it,
 * opened block after block by the nearest awake resident through {@link VillagerBarricadeSteps}, and
 * given up into {@link VillagerHomeBarricades#abandoned} when Core will not have it broken. A village
 * whose alarm is up, or whose gather building's raid barricade is on record
 * ({@link VillagerDoorBarricade}), does not look. Each village's report is said once and again only
 * when it reads differently. Overlapping chest and bed search boxes share one read of each candidate
 * door cell within this inspection. The later protection and physical opening checks read current state.
 * Known openings and expired checks run on their first eligible pass. Only future routine deadlines
 * are staggered. A regular due discovery may read the world four to nine ticks after the host served
 * known openings. Current door cells and provenance are read at inspection; no cached negative
 * observation is used. If its callback misses, the next eligible host sees the overdue check. Server-thread only.</p>
 */
final class VillagerLeftoverBarricades {
    private final VillagerGatherBuildings buildings;
    private final VillagerHomeBarricades homes;
    private final VillagerShutDoors shutDoors;
    private VillagerDutyMaintenance phases;
    private Predicate<String> calm;

    void phaseMaintenance(VillagerDutyMaintenance phases, Predicate<String> calm) {
        this.phases = phases;
        this.calm = calm;
    }
    private final Logger logger;
    /** A village's places besides its beds near which a barricaded door is looked for, such as its chests. */
    private final Function<String, List<int[]>> places;
    /** What each village's last look for leftovers read, so it is said once and again only when it changes. */
    private final Map<String, String> leftoverReports = new HashMap<>();
    // When several villages first look together, spread only their next check within the final
    // quarter of the normal interval. Even the first transition waits at least 150 of 200 ticks.
    private static final int FOLLOWUP_SLOTS = 1 + (int) (VillagerDoorBarricade.LEFTOVER_CHECK_TICKS
        / (4 * VillagerRuntimeHost.PERIOD_TICKS));
    /** When each village next looks for a barricade left standing. */
    private final Map<String, Long> leftoverChecks = new HashMap<>();

    /**
     * @param buildings the surveyed buildings, whose doors are read
     * @param homes the door records a door found is put among
     * @param shutDoors reads doors near a chest or bed from the world
     * @param places a village's chests, near which doors are read
     * @param logger where a door found, opened or given up, and each village's report, are said
     */
    VillagerLeftoverBarricades(
        final VillagerGatherBuildings buildings,
        final VillagerHomeBarricades homes,
        final VillagerShutDoors shutDoors,
        final Function<String, List<int[]>> places,
        final Logger logger
    ) {
        this.buildings = Objects.requireNonNull(buildings, "buildings");
        this.homes = Objects.requireNonNull(homes, "homes");
        this.shutDoors = Objects.requireNonNull(shutDoors, "shutDoors");
        this.places = Objects.requireNonNull(places, "places");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** Forgets every look and report; doors already put among the records are the home owner's to forget. */
    void stop() {
        this.leftoverChecks.clear();
        this.leftoverReports.clear();
    }

    /**
     * Opens barricades left standing in doors nobody would open (live 2026-11-11 on the test server: the two
     * cells inside the only door of the house holding village 113's storehouse chest stayed dirt, the
     * room sealed, and every chest trip there timed out; that day had seven parks, restarts, a death
     * and time jumps, each of which forgets what was placed or removes whoever would open it). Every
     * {@link VillagerDoorBarricade#LEFTOVER_CHECK_TICKS} a village whose alarm is down reads the door cells of each of its
     * surveyed buildings, and of every door within {@link VillagerShutDoors#RADIUS_BLOCKS} of one of
     * its chests ({@code places}) or beds, from the world; a door that holds a barricade block, is no raid's or night's
     * barricade on record, and has no resident still in its night sleeping behind it is opened, block
     * after block, by the awake resident nearest it, from whichever side it stands. A door whose
     * break Core ends as protected ({@code block_change_cancelled} when a protection plugin cancels
     * it, {@code player_placed} once Core checks directed breaks), or refuses or fails
     * {@link VillagerDoorBarricade#LEFTOVER_ATTEMPTS} times, is left
     * alone until Villagers restarts, with one warning naming Core's code: whether a block may be
     * broken, such as one a player placed, is Core's to say. The gather
     * building's door after a raid a restart or park forgot is such a door, as is a home whose
     * residents are dead, replaced or outside.
     *
     * @param raidOnRecord whether a village's gather building has a raid barricade on record, so it does not look
     */
    void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> unavailable,
        final Predicate<String> raidOnRecord
    ) {
        final Set<String> asleep = sleepingDoors(capture);
        final var villages = capture.villages();
        for (VillagerResidentCapture.Village village : villages.values()) {
            final String key = village.key();
            if (alarmed.contains(key) || raidOnRecord.test(key)) {
                this.report(key, "does not look for barricades left standing: " + (alarmed.contains(key) ? "its alarm is up"
                    : "its gather building's barricade is on record"));
                continue;
            }
            // A leftover it has begun to open it keeps at, with whoever is nearest now.
            boolean opening = false;
            for (Map.Entry<String, VillagerBarricade> entry : List.copyOf(this.homes.records().entrySet())) {
                final VillagerBarricade home = entry.getValue();
                if (!key.equals(home.leftoverOf)) {
                    continue;
                }
                if (home.pending == null && home.failures > 0
                    && (home.failures >= VillagerDoorBarricade.LEFTOVER_ATTEMPTS || home.lastCode.contains("block_change_cancelled")
                        || VillagerMutations.playerPlaced(home.lastCode))) {
                    // Core's answer stands: a block it protects, such as one a player placed, is not Villagers' to break.
                    this.homes.records().remove(entry.getKey());
                    this.homes.abandoned().add(entry.getKey());
                    this.logger.warning("Village " + key + " leaves the blocks in the door at " + entry.getKey() + " alone: Core answered "
                        + home.lastCode + "; it is not tried again until Villagers restarts.");
                    continue;
                }
                opening = true;
                if (home.pending != null || currentTick < home.retryTick) {
                    continue;
                }
                final Optional<VillagerResidentView> opener = asleep.contains(entry.getKey()) ? Optional.empty()
                    : VillagerDoorBarricade.residents(key, capture, unavailable, home.cells.getFirst()).findFirst();
                if (opener.isEmpty()) {
                    home.retryTick = currentTick + VillagerDoorBarricade.RETRY_TICKS;
                } else if (!this.homes.openHome(home, opener.orElseThrow(), currentTick)) {
                    this.homes.records().remove(entry.getKey());
                    this.logger.info("Village " + key + " opened the barricade left in the door at " + entry.getKey() + ".");
                }
            }
            final Long due = this.leftoverChecks.get(key);
            if (opening || (due != null && currentTick < due)) {
                continue;
            }
            // Keep initial, overdue and already opening duties synchronous. Routine discovery itself
            // never opens anything. A door recorded between passes is first opened on the next
            // normal duty, the same earliest opening turn as for a door recorded here.
            if (due != null && due == currentTick && phases != null && phases.door(currentTick,
                    () -> calm.test(key) && !raidOnRecord.test(key)
                        && this.homes.records().values().stream().noneMatch(home -> key.equals(home.leftoverOf)),
                    now -> discover(now, currentTick, village, capture, sleepingDoors(capture)))) continue;
            discover(currentTick, currentTick, village, capture, asleep);
        }
    }

    private Set<String> sleepingDoors(VillagerResidentCapture capture) {
        final Set<String> asleep = new java.util.HashSet<>();
        for (VillagerResidentView view : capture.residents()) {
            if (VillagerDoorBarricade.inItsNight(view)) {
                this.homes.homeDoor(view).ifPresent(asleep::add);
            }
        }
        return asleep;
    }

    /** Reads actual doors and current protection at this inspection. Only the normal opener can submit a break. */
    private void discover(long currentTick, long scheduled, VillagerResidentCapture.Village village,
                          VillagerResidentCapture capture, Set<String> asleep) {
        final String key = village.key();
        final Long due = this.leftoverChecks.get(key);
        final long regular = scheduled + VillagerDoorBarricade.LEFTOVER_CHECK_TICKS;
        this.leftoverChecks.put(key, due != null && due == scheduled
            ? regular : nextFollowup(key, regular, capture.villages().keySet()));
        // Every door to read: the surveyed buildings' own, and any door near a chest or a bed, since the
        // survey does not see a house whose only doorway is blocked (live 2026-11-11: the sealed chest house).
        final Map<String, List<int[]>> doors = new java.util.LinkedHashMap<>();
        int surveyed = 0;
        for (SurveyedBuilding building : this.buildings.surveyed(key)) {
            final Optional<List<int[]>> cells = VillagerDoorBarricade.cells(building);
            if (cells.isPresent()) {
                surveyed++;
                doors.putIfAbsent(VillagerBarricade.index(cells.orElseThrow().getFirst()), cells.orElseThrow());
            }
        }
        final List<int[]> points = new ArrayList<>(this.places.apply(key));
        final List<int[]> sleepers = new ArrayList<>();
        for (VillagerResidentView view : capture.residents()) {
            if (view.villageKey().equals(key)) {
                final int[] bed = {view.resident().owner().bedX(), view.resident().owner().bedY(), view.resident().owner().bedZ()};
                points.add(bed);
                if (VillagerDoorBarricade.inItsNight(view)) {
                    sleepers.add(bed);
                }
            }
        }
        for (List<int[]> cells : this.shutDoors.nearPoints(village.world(), points)) {
            doors.putIfAbsent(VillagerBarricade.index(cells.getFirst()), cells);
        }
        int blocked = 0;
        int behindSleepers = 0;
        int givenUp = 0;
        VillagerBarricade found = null;
        String foundDoor = null;
        for (Map.Entry<String, List<int[]>> entry : doors.entrySet()) {
            final int[] first = entry.getValue().getFirst();
            if (!village.world().isChunkLoaded(first[0] >> 4, first[2] >> 4)) {
                continue;
            }
            // Only what a resident placed: earth at a door worldgen half buried is no barricade.
            final VillagerBarricade left = VillagerBarricade.left(entry.getValue(), null, village.world(), currentTick, this.homes.ledger());
            if (left.placed.isEmpty() || this.homes.records().containsKey(entry.getKey())) {
                continue;
            }
            blocked++;
            if (this.homes.abandoned().contains(entry.getKey())) {
                givenUp++;
            } else if (asleep.contains(entry.getKey()) || sleepers.stream().anyMatch(bed ->
                Math.abs(bed[0] - first[0]) <= VillagerShutDoors.RADIUS_BLOCKS && Math.abs(bed[2] - first[2]) <= VillagerShutDoors.RADIUS_BLOCKS)) {
                behindSleepers++;
            } else if (found == null) {
                found = left;
                foundDoor = entry.getKey();
            }
        }
        this.report(key, "looked for barricades left standing: " + surveyed + " surveyed doors and " + points.size()
            + " chests and beds read, " + blocked + " doors hold a barricade block (" + behindSleepers + " with a sleeper behind, "
            + givenUp + " given up)");
        if (found != null) {
            found.leftoverOf = key;
            this.homes.records().put(foundDoor, found);
            this.logger.warning("Village " + key + " found a barricade left standing in the door at " + foundDoor + " ("
                + String.join(", ", found.placed.values()) + "); the nearest awake resident opens it.");
        }
    }

    /** Selects the least occupied repeat slot after a first or overdue check, preferring the full interval. */
    private long nextFollowup(final String key, final long regular, final Set<String> villages) {
        final int[] load = new int[FOLLOWUP_SLOTS];
        for (final var check : this.leftoverChecks.entrySet()) {
            if (key.equals(check.getKey()) || !villages.contains(check.getKey())) continue;
            final long ahead = Math.floorMod(regular - check.getValue(), VillagerDoorBarricade.LEFTOVER_CHECK_TICKS);
            if (ahead % VillagerRuntimeHost.PERIOD_TICKS != 0) continue;
            final int slot = (int) (ahead / VillagerRuntimeHost.PERIOD_TICKS);
            if (slot < load.length) load[slot]++;
        }
        int best = 0;
        for (int slot = 1; slot < load.length; slot++) {
            if (load[slot] < load[best]) best = slot;
        }
        return regular - best * VillagerRuntimeHost.PERIOD_TICKS;
    }

    /** Whether a door's cell, as {@code x,y,z}, lies within 128 blocks across of a village's centre. */
    private static boolean nearVillage(final VillagerResidentCapture.Village village, final String door) {
        final String[] parts = door.split(",");
        final double dx = Integer.parseInt(parts[0]) - village.center().getX();
        final double dz = Integer.parseInt(parts[2]) - village.center().getZ();
        return dx * dx + dz * dz <= 128.0D * 128.0D;
    }

    /** Says what a village's look for leftovers read, once, and again only when it reads differently. */
    private void report(final String key, final String what) {
        if (!what.equals(this.leftoverReports.put(key, what))) {
            // Said whatever the activity switch is: it is how an operator tells "nothing found" from "never looked".
            (this.logger instanceof VillagerActivityLogger && this.logger.getParent() != null ? this.logger.getParent() : this.logger)
                .info("Village " + key + " " + what + ".");
        }
    }

    /**
     * Says, for an operator standing in a village, what the look for barricades left standing reads
     * there now ({@code /epicaivillagers barricades}): whether it looks at all, the village's last
     * report, every door near one of its chests or beds with the blocks on either side, the doors
     * of its surveyed buildings, and, when a cell is named, the blocks at and around it.
     *
     * @param village the village
     * @param capture the latest capture
     * @param alarmed villages whose alarm is up
     * @param cell a cell to read, or null
     * @param raidOnRecord whether a village's gather building has a raid barricade on record
     * @return the lines to show
     */
    List<String> describe(
        final VillagerResidentCapture.Village village,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final int[] cell,
        final Predicate<String> raidOnRecord
    ) {
        final String key = village.key();
        final List<String> lines = new ArrayList<>();
        lines.add("Village " + key + ": " + (alarmed.contains(key) ? "does not look, its alarm is up"
            : raidOnRecord.test(key) ? "does not look, its gather building's barricade is on record" : "looks every "
            + VillagerDoorBarricade.LEFTOVER_CHECK_TICKS + " ticks") + "; last report: " + this.leftoverReports.getOrDefault(key, "none yet") + ".");
        final List<int[]> chests = this.places.apply(key);
        final List<int[]> points = new ArrayList<>(chests);
        capture.residents().stream().filter(view -> view.villageKey().equals(key)).forEach(view -> points.add(
            new int[] {view.resident().owner().bedX(), view.resident().owner().bedY(), view.resident().owner().bedZ()}));
        lines.add(chests.size() + " chests " + chests.stream().map(VillagerBarricade::index).toList() + " and "
            + (points.size() - chests.size()) + " beds read; doors on record near it: " + this.homes.records().keySet().stream().filter(door -> nearVillage(village, door)).toList()
            + "; given up: " + this.homes.abandoned().stream().filter(door -> nearVillage(village, door)).toList() + "; sleepers in their night: "
            + capture.residents().stream().filter(view -> view.villageKey().equals(key) && VillagerDoorBarricade.inItsNight(view))
                .map(view -> view.resident().identityName() + " bed " + view.resident().owner().bedX() + "," + view.resident().owner().bedY()
                    + "," + view.resident().owner().bedZ()).toList()
            + "; resting by day: " + capture.residents().stream()
                .filter(view -> view.villageKey().equals(key) && view.phase() != VillagerDailyPhase.ACTIVE && !VillagerDoorBarricade.inItsNight(view))
                .map(view -> view.resident().identityName()).toList() + ".");
        final Set<String> doors = new java.util.LinkedHashSet<>();
        for (int[] point : points) {
            doors.addAll(this.shutDoors.describe(village.world(), point[0], point[1], point[2]));
        }
        doors.forEach(door -> lines.add(" " + door));
        for (SurveyedBuilding building : this.buildings.surveyed(key)) {
            VillagerDoorBarricade.cells(building).ifPresent(found -> lines.add(" surveyed door cells " + VillagerBarricade.index(found.getFirst()) + " "
                + village.world().getBlockAt(found.getFirst()[0], found.getFirst()[1], found.getFirst()[2]).getType().getKey() + " under "
                + village.world().getBlockAt(found.getLast()[0], found.getLast()[1], found.getLast()[2]).getType().getKey()));
        }
        if (cell != null) {
            for (int[] offset : new int[][] {{0, 0}, {1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                final int x = cell[0] + offset[0];
                final int z = cell[2] + offset[1];
                final boolean loaded = village.world().isChunkLoaded(x >> 4, z >> 4);
                lines.add(" cell " + x + "," + cell[1] + "," + z + ": " + (loaded
                    ? village.world().getBlockAt(x, cell[1], z).getBlockData().getAsString() + " under "
                        + village.world().getBlockAt(x, cell[1] + 1, z).getBlockData().getAsString()
                    : "chunk not loaded"));
            }
        }
        return lines;
    }
}
