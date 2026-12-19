package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.perception.EntitySightSnapshot;
import ai.epic.core.api.perception.SightLine;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Holds a village's errand at the place where a mob or a player killed the resident on it, so that the next in
 * line is not sent straight after (Minds, 2026-11-13: three residents of one village went down one slope in
 * forty-one minutes, each sent by the turn rule within minutes of the last one's death).
 *
 * <p>The host reports a death by a hostile cause ({@link #hostile}) with the village, the errand the resident was
 * on ({@link #QUARRY}, {@link #DIRT_PIT}, {@link #TRADE} or {@link #BUILDING}; a death on no errand holds nothing),
 * where it died and who it was ({@link #died}). The errand is then held for that village, the role itself is not:
 * its owner is told the village as it is told an alarmed one, and starts nothing there. The hold lasts until a
 * guard of the village, awake and standing within {@link #WITNESS_BLOCKS} of the place by day, sees no hostile
 * within {@link #CLEAR_BLOCKS} of it in a current, complete Core entity observation and has a clear
 * sight line to the death site. The second dawn still ends a hold without a witness.
 * Starvation, a fall, drowning and suffocation say nothing about hostiles at a place and hold nothing. Nothing is
 * done in the errand's place meanwhile; every {@link #REMIND_TICKS} a held errand says why nobody is sent. A hold is
 * kept in the {@code held_errands} table, since a restart must not send the next one down, and its beginning and
 * its end are each written as a plain line with the place and who died there. Which errand each resident was on is
 * noted every pass by the host ({@link #on}) and remembered {@link #ERRAND_MEMORY_TICKS}, in memory, so a death
 * reported a little after the owner let the resident go still holds its errand ({@link #lastErrand}). Server-thread
 * only.</p>
 */
final class VillagerErrandHolds {
    static final String QUARRY = "the quarry";
    static final String DIRT_PIT = "the dirt pit";
    static final String TRADE = "a trader's trip";
    static final String BUILDING = "building";
    /**
     * Damage kinds that mean a mob or a player killed: Core gives a death's damage type key and no killer, and an
     * arrow or an explosion carries no "mob" in its name (live 2026-11-13: two residents shot by skeletons and one
     * blown up by a creeper).
     */
    static final Set<String> HOSTILE = Set.of("mob_attack", "mob_attack_no_aggro", "mob_projectile", "arrow", "trident", "explosion",
        "player_explosion", "player_attack", "fireball", "unattributed_fireball", "wither_skull", "sonic_boom", "sting", "thorns",
        "magic", "indirect_magic", "spit", "wind_charge", "mace_smash");

    static final long CHECK_TICKS = 200L;
    /** How long after a resident was last seen on an errand its death still holds that errand, in ticks. */
    static final long ERRAND_MEMORY_TICKS = 2_400L;
    static final long REMIND_TICKS = 6_000L;
    static final long DAY_TICKS = 24_000L;
    /** The part of a world's day in which a guard's look counts, in day ticks. */
    static final long DAY_UNTIL_TICK = 12_000L;
    /** How near the place a guard must stand to be its witness, in blocks. */
    static final double WITNESS_BLOCKS = 16.0D;
    /** How far from the place a hostile keeps it held, in blocks. */
    static final double CLEAR_BLOCKS = 16.0D;

    /** One hold: the errand, where and who, and the world's full time at which it ends unseen. */
    record Hold(String villageKey, String errand, UUID worldId, double x, double y, double z, String who, long untilFullTime) {
    }

    private final VillagerDatabase database;
    private final java.util.Map<ai.epic.core.api.actor.ActorId, String> lastErrand = new java.util.HashMap<>();
    private final java.util.Map<ai.epic.core.api.actor.ActorId, Long> lastErrandTick = new java.util.HashMap<>();
    private final Function<ActorId, ApiResult<EntitySightSnapshot>> sights;
    private final BiFunction<ActorId, WorldPosition, ApiResult<SightLine>> sightLine;
    private final Logger logger;
    private final List<Hold> holds = new ArrayList<>();
    private long nextCheckTick = Long.MIN_VALUE;
    private long nextRemindTick = Long.MIN_VALUE;

    /**
     * Creates the owner and takes up the holds kept from before a restart.
     *
     * @param database the open database, null to keep nothing (tests)
     * @param sights Core's entity observation from a guard
     * @param sightLine Core's exact line from that guard to the death site
     * @param logger plugin logger
     */
    VillagerErrandHolds(
        final VillagerDatabase database,
        final Function<ActorId, ApiResult<EntitySightSnapshot>> sights,
        final BiFunction<ActorId, WorldPosition, ApiResult<SightLine>> sightLine,
        final Logger logger
    ) {
        this.database = database;
        this.sights = Objects.requireNonNull(sights, "sights");
        this.sightLine = Objects.requireNonNull(sightLine, "sightLine");
        this.logger = Objects.requireNonNull(logger, "logger");
        if (database != null) {
            try {
                this.holds.addAll(database.read(connection -> {
                    final List<Hold> kept = new ArrayList<>();
                    try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT village_key, errand, world_id, x, y, z, who, until_full_time FROM held_errands ORDER BY village_key, errand");
                        ResultSet row = statement.executeQuery()) {
                        while (row.next()) {
                            kept.add(new Hold(row.getString("village_key"), row.getString("errand"), UUID.fromString(row.getString("world_id")),
                                row.getDouble("x"), row.getDouble("y"), row.getDouble("z"), row.getString("who"), row.getLong("until_full_time")));
                        }
                    }
                    return kept;
                }));
                this.holds.forEach(hold -> VillagerActivityLogger.plain(logger).info("Village " + hold.villageKey() + " still holds " + hold.errand() + " since " + hold.who()
                    + " was killed at " + point(hold) + ", kept from before the restart."));
            } catch (IOException failure) {
                logger.warning("Errand holds not read (" + failure.getMessage() + "); no errand is held from before the restart.");
            }
        }
    }

    /**
     * @param damageTypeKey a death's damage type, as Core gives it, with or without its namespace
     * @return whether a mob or a player killed
     */
    static boolean hostile(final String damageTypeKey) {
        final String kind = damageTypeKey == null ? "" : damageTypeKey.substring(damageTypeKey.indexOf(':') + 1);
        return HOSTILE.contains(kind);
    }

    /**
     * Notes the errand beyond the wall each of an owner's residents is on now.
     *
     * @param residents those the owner drives now
     * @param errand {@link #QUARRY}, {@link #DIRT_PIT}, {@link #TRADE} or {@link #BUILDING}
     * @param currentTick server tick
     */
    void on(final Set<ai.epic.core.api.actor.ActorId> residents, final String errand, final long currentTick) {
        for (ai.epic.core.api.actor.ActorId actorId : residents) {
            this.lastErrand.put(actorId, errand);
            this.lastErrandTick.put(actorId, currentTick);
        }
    }

    /**
     * @param actorId a resident
     * @param currentTick server tick
     * @return the errand it was last noted on, within {@link #ERRAND_MEMORY_TICKS}
     */
    java.util.Optional<String> lastErrand(final ai.epic.core.api.actor.ActorId actorId, final long currentTick) {
        final Long at = this.lastErrandTick.get(actorId);
        return at != null && currentTick - at <= ERRAND_MEMORY_TICKS ? java.util.Optional.ofNullable(this.lastErrand.get(actorId))
            : java.util.Optional.empty();
    }

    /**
     * Holds an errand for a village after a mob or a player killed the resident on it.
     *
     * @param villageKey its village
     * @param errand the errand it was on
     * @param worldId where it died
     * @param x where it died
     * @param y where it died
     * @param z where it died
     * @param who its name
     * @param fullTime the world's full time now
     */
    void died(
        final String villageKey, final String errand, final UUID worldId, final double x, final double y, final double z, final String who,
        final long fullTime
    ) {
        this.holds.removeIf(hold -> hold.villageKey().equals(villageKey) && hold.errand().equals(errand));
        // Over at the second dawn after the death, seen or not.
        final Hold hold = new Hold(villageKey, errand, worldId, x, y, z, who, (Math.floorDiv(fullTime, DAY_TICKS) + 2L) * DAY_TICKS);
        this.holds.add(hold);
        this.save();
        this.logger.warning("Village " + villageKey + " holds " + errand + ": " + who + " was killed on it at " + point(hold)
            + ". Nobody is sent on it until a guard of the village has seen that place clear by day, or the second dawn; nothing is done in its place.");
    }

    /**
     * Ends each hold a guard of its village now sees clear by day, and each whose time is over; and says, every
     * {@link #REMIND_TICKS}, why nobody is sent on a held errand.
     *
     * @param currentTick server tick
     * @param capture the latest capture
     */
    void tick(final long currentTick, final VillagerResidentCapture capture) {
        if (this.holds.isEmpty() || currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_TICKS;
        final List<Hold> over = new ArrayList<>();
        for (Hold hold : this.holds) {
            final List<VillagerResidentView> there = capture.residents().stream()
                .filter(view -> view.position() != null && view.world().getUID().equals(hold.worldId())).toList();
            String why = null;
            // One with more than two days to run was made before the world's clock was set back, and counts as over.
            if (there.stream().anyMatch(view -> view.world().getFullTime() >= hold.untilFullTime()
                || hold.untilFullTime() - view.world().getFullTime() > 2L * DAY_TICKS)) {
                why = "its time is over, though no guard saw it clear";
            } else {
                why = there.stream()
                    .filter(view -> view.villageKey().equals(hold.villageKey())
                        && ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isGuardRole(view.professionId())
                        && (view.onDuty() || view.phase() == ai.epic.villagers.api.VillagerDailyPhase.ACTIVE)
                        && Math.floorMod(view.world().getTime(), DAY_TICKS) < DAY_UNTIL_TICK
                        && distance(hold, view.position().getX(), view.position().getY(), view.position().getZ()) <= WITNESS_BLOCKS)
                    .filter(view -> this.witnessedClear(view, hold, currentTick))
                    .findFirst()
                    .map(view -> "guard " + view.resident().identityName() + " sees it clear")
                    .orElse(null);
            }
            if (why != null) {
                over.add(hold);
                VillagerActivityLogger.plain(this.logger).info("Village " + hold.villageKey() + " takes up " + hold.errand() + " again: "
                    + why + ", at " + point(hold) + " where " + hold.who() + " was killed.");
            }
        }
        if (!over.isEmpty()) {
            this.holds.removeAll(over);
            this.save();
        }
        if (currentTick >= this.nextRemindTick) {
            this.nextRemindTick = currentTick + REMIND_TICKS;
            this.holds.forEach(hold -> this.logger.info("Village " + hold.villageKey() + " sends nobody on " + hold.errand() + ": it is held since "
                + hold.who() + " was killed at " + point(hold) + "; no guard has yet seen that place clear by day."));
        }
    }

    /** A witness needs a clear ray to body height at the saved site and a usable entity read. */
    private boolean witnessedClear(final VillagerResidentView guard, final Hold hold, final long currentTick) {
        final var target = new WorldPosition(hold.worldId(), guard.world().getKey().toString(),
            hold.x(), hold.y() + 0.8D, hold.z(), 0.0F, 0.0F);
        return this.sightLine.apply(guard.actorId(), target).value().filter(SightLine::clear)
            .flatMap(ray -> this.sights.apply(guard.actorId()).value().filter(scene -> {
                final double radius = Math.min(scene.coverage().horizontalRadiusBlocks(),
                    scene.coverage().verticalRadiusBlocks());
                return scene.actorId().equals(guard.actorId()) && scene.coverage().completeWithinBounds()
                    && scene.capturedTick() <= currentTick && currentTick <= scene.staleAfterTick()
                    && ray.distanceBlocks() + 0.8D + CLEAR_BLOCKS <= radius;
            }))
            .filter(scene -> scene.entities().stream().noneMatch(fact -> Boolean.parseBoolean(fact.traits().get("hostile"))
                && distance(hold, fact.position().x(), fact.position().y(), fact.position().z()) <= CLEAR_BLOCKS))
            .isPresent();
    }

    private static double distance(final Hold hold, final double x, final double y, final double z) {
        return Math.sqrt((hold.x() - x) * (hold.x() - x) + (hold.y() - y) * (hold.y() - y) + (hold.z() - z) * (hold.z() - z));
    }

    /**
     * @param errand an errand
     * @return the villages for which it is held now
     */
    Set<String> villages(final String errand) {
        return this.holds.stream().filter(hold -> hold.errand().equals(errand)).map(Hold::villageKey).collect(Collectors.toUnmodifiableSet());
    }

    private void save() {
        if (this.database == null) {
            return;
        }
        final List<Hold> rows = List.copyOf(this.holds);
        try {
            this.database.write(connection -> {
                try (PreparedStatement clear = connection.prepareStatement("DELETE FROM held_errands")) {
                    clear.executeUpdate();
                }
                try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO held_errands (village_key, errand, world_id, x, y, z, who, until_full_time) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                    for (Hold hold : rows) {
                        insert.setString(1, hold.villageKey());
                        insert.setString(2, hold.errand());
                        insert.setString(3, hold.worldId().toString());
                        insert.setDouble(4, hold.x());
                        insert.setDouble(5, hold.y());
                        insert.setDouble(6, hold.z());
                        insert.setString(7, hold.who());
                        insert.setLong(8, hold.untilFullTime());
                        insert.executeUpdate();
                    }
                }
            });
        } catch (IOException failure) {
            this.logger.warning("Errand holds not kept (" + failure.getMessage() + "); they do not outlive a restart.");
        }
    }

    private static String point(final Hold hold) {
        return (int) Math.floor(hold.x()) + "," + (int) Math.floor(hold.y()) + "," + (int) Math.floor(hold.z());
    }
}
