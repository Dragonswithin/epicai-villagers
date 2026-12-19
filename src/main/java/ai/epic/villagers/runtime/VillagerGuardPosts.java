package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.core.api.capability.DefencePost;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.world.LadderColumn;
import ai.epic.core.api.world.RoofStance;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.SurveyedDoorway;
import ai.epic.villagers.behavior.VillagerConductPolicy;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.util.Vector;

/**
 * Posts the guards of an alarmed village at its gather building: up to {@link #ROOF_ARCHERS} on
 * its roof as crossbow archers, the rest at its door, holding the doorway and keeping the door
 * shut while the residents gather inside (raiders open wooden doors during a
 * raid, so a door guard closes it again; at least two archers go up the ladder to the roof). On
 * Hard every guard that can shoot goes on the roof and none holds the door: a lone door guard cannot outlast a
 * Hard raider's axe, so the raiders must be shot before they reach it, and the door is barricaded
 * instead. Only a guard carrying a crossbow or a bow, and arrows, is posted on the roof
 * ({@link #shoots}); one that cannot shoot holds the door, or on Hard is posted nowhere and keeps hunting the village's
 * threats (live 2026-11-15, Stonefield: two day guards with wooden swords stood on the roof while a zombie killed Lina
 * below) ({@link VillagerDoorBarricade}, run each pass from here, its residents reported as driven; 2026-10-28). The roof
 * post keeps to stances back from the edge: an edge stance over the door, tried in raid 9, left an
 * archer where a vindicator knocked it off the roof ({@link #roofPost}'s {@code coverDoor} is kept
 * for a building with a parapet).
 *
 * <p>While a village's alarm is up and it has a gather building ({@link VillagerGatherBuildings}),
 * each of its on-duty guards (called-up guards included) is given a Core defence post
 * ({@link DefencePost}, Core API 2.83). A posted guard keeps its role while the alarm holds, so a
 * guard called up later fills the roles still open instead of reshuffling them; otherwise guards
 * are taken in actor order. Once the building's ladder column is
 * complete ({@link VillagerLadderPrep#ready}), at most {@link #ROOF_ARCHERS} guards,
 * always leaving one for the door except on Hard, are posted on the column's top-out and the roof stances not
 * beside a drop, with no held door, and choose their crossbow over the band
 * {@link #ARCHER_BAND_MINIMUM_BLOCKS} to {@link #ARCHER_BAND_MAXIMUM_BLOCKS} (a raider at the
 * wall's foot is only a few blocks off); their role's weapon choice comes back when the post
 * ends. Every other guard is posted on the cells just inside one of the building's hand-openable
 * doorways (the survey's {@code postStances}), every such door held shut, spread over the
 * doorways. {@link VillagerGuardAreas} sends the post with the guard's area; Core then keeps the
 * guard on its cells, answering only what it reaches from them, and closes held doors between
 * strikes. This owner walks each posted guard to its own cell, the first archer to the top-out and
 * the second to the next roof stance, both up the ladder (live 2026-10-28: two archers sent to the
 * top-out stood on one cell) ({@code navigation().submit}, {@link #WALKS_PER_PASS} a pass, from the pass after it is
 * posted, once the host has preempted its patrol), again after
 * {@link #REWALK_TICKS} if it is found more than {@link #OFF_POST_BLOCKS} off it and not fighting;
 * a guard still held in bed is posted once the rhythm has stood it up; each village's posted
 * and waiting guards are logged whenever they change, and each walk to a post where it started,
 * whether Core accepted it, and how it ended. Once the alarm is down every walk is
 * cancelled and the posts are forgotten, so the guards' area-only defence is sent again.
 * Server-thread only.</p>
 */
public final class VillagerGuardPosts {
    static final int WALKS_PER_PASS = 4;
    static final long REWALK_TICKS = 100L;
    static final double OFF_POST_BLOCKS = 2.0D;
    static final int ROOF_ARCHERS = 2;
    static final double ARCHER_BAND_MINIMUM_BLOCKS = 3.0D;
    static final double ARCHER_BAND_MAXIMUM_BLOCKS = 14.0D;

    /** Whether a guard carries a crossbow or a bow, and arrows, so it can shoot from a roof. */
    private java.util.function.Predicate<ActorId> shoots = actorId -> true;

    /** @param ranged whether a guard carries a crossbow or a bow, and arrows: only such a guard is posted on the roof */
    void shoots(final java.util.function.Predicate<ActorId> ranged) {
        this.shoots = java.util.Objects.requireNonNull(ranged, "ranged");
    }

    private final NavigationService navigation;
    private final ActorService actors;
    private final VillagerNavigationOutcomes outcomes;
    private final VillagerGatherBuildings buildings;
    private final Function<String, Optional<LadderColumn>> ladders;
    private final Logger logger;
    private final VillagerDoorBarricade barricade;
    private final Map<ActorId, Posting> postings = new HashMap<>();
    private final Map<String, String> reported = new HashMap<>();

    /**
     * Creates the owner.
     *
     * @param navigation Core navigation for the walk to a post
     * @param actors Core actor service for an archer's weapon band
     * @param outcomes request ends learned from Core events
     * @param buildings each village's gather building
     * @param ladders each village's complete ladder column ({@link VillagerLadderPrep#ready})
     * @param logger plugin logger for each village's posted and waiting guards
     */
    public VillagerGuardPosts(
        final NavigationService navigation,
        final ActorService actors,
        final VillagerNavigationOutcomes outcomes,
        final VillagerGatherBuildings buildings,
        final Function<String, Optional<LadderColumn>> ladders,
        final Logger logger
    ) {
        this(navigation, actors, outcomes, buildings, ladders, logger, null);
    }

    /**
     * Creates the owner with the door barricade a village on Hard puts up.
     *
     * @param navigation Core navigation for the walk to a post
     * @param actors Core actor service for an archer's weapon band
     * @param outcomes request ends learned from Core events
     * @param buildings each village's gather building
     * @param ladders each village's complete ladder column ({@link VillagerLadderPrep#ready})
     * @param logger plugin logger for each village's posted and waiting guards
     * @param barricade the door barricade, or null for none
     */
    VillagerGuardPosts(
        final NavigationService navigation,
        final ActorService actors,
        final VillagerNavigationOutcomes outcomes,
        final VillagerGatherBuildings buildings,
        final Function<String, Optional<LadderColumn>> ladders,
        final Logger logger,
        final VillagerDoorBarricade barricade
    ) {
        this.barricade = barricade;
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.actors = Objects.requireNonNull(actors, "actors");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.buildings = Objects.requireNonNull(buildings, "buildings");
        this.ladders = Objects.requireNonNull(ladders, "ladders");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Posts the guards of alarmed villages and walks them to their posts.
     *
     * @param currentTick server tick
     * @param capture the capture with called-up guards on duty
     * @param alarmed villages whose alarm is up
     * @param episodes open reflex episodes by resident
     * @param unavailable guards still held in bed
     * @return guards posted this pass, whose patrol the host preempts
     */
    public Set<ActorId> tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> episodes,
        final Set<ActorId> unavailable
    ) {
        if (!capture.complete()) {
            return Set.of();
        }
        this.reported.keySet().retainAll(alarmed);
        if (this.barricade != null) {
            final Set<ActorId> sparing = new java.util.HashSet<>(unavailable);
            sparing.addAll(episodes.keySet());
            sparing.addAll(this.postings.keySet());
            this.barricade.tick(currentTick, capture, alarmed, sparing);
        }
        final Map<ActorId, Posting> wanted = this.wanted(capture, alarmed, unavailable);
        for (ActorId actorId : Set.copyOf(this.postings.keySet())) {
            if (!wanted.containsKey(actorId)) {
                this.release(actorId);
            }
        }
        final Set<ActorId> posted = new HashSet<>();
        int walks = 0;
        for (Map.Entry<ActorId, Posting> entry : wanted.entrySet()) {
            final ActorId actorId = entry.getKey();
            Posting posting = this.postings.get(actorId);
            if (posting == null) {
                posted.add(actorId);
            } else if (!posting.post.equals(entry.getValue().post) || !posting.cell.equals(entry.getValue().cell)) {
                this.release(actorId);
                posting = null;
            }
            if (posting == null) {
                posting = entry.getValue();
                this.postings.put(actorId, posting);
                if (posting.archer) {
                    this.band(actorId, posting.professionId, true);
                }
            }
            if (posting.walk != null && this.outcomes.ended(posting.walk)) {
                final String ended = this.outcomes.outcome(posting.walk)
                    .map(outcome -> outcome.state().name().toLowerCase(java.util.Locale.ROOT) + " " + outcome.code())
                    .orElse("ended");
                this.logger.info("Guard " + posting.name + " walk to its " + (posting.archer ? "roof" : "door")
                    + " post " + cell(posting.cell) + ": " + ended + ".");
                this.outcomes.forget(posting.walk);
                posting.walk = null;
                posting.walkedTick = currentTick;
            }
            final boolean rested = posting.walkedTick == Long.MIN_VALUE || currentTick >= posting.walkedTick + REWALK_TICKS;
            if (walks < WALKS_PER_PASS && posting.walk == null && rested && !posted.contains(actorId)
                && !fighting(episodes.get(actorId))
                && this.offPost(capture, actorId, posting.cell)) {
                this.walk(capture, actorId, posting);
                walks++;
            }
        }
        return Set.copyOf(posted);
    }

    /**
     * Reports a guard's post.
     *
     * @param actorId guard actor
     * @return its door or roof post while its village is alarmed, otherwise empty
     */
    public Optional<DefencePost> post(final ActorId actorId) {
        return Optional.ofNullable(this.postings.get(actorId)).map(posting -> posting.post);
    }

    /**
     * Reports the cell a posted guard stands at.
     *
     * @param actorId guard actor
     * @return its own stance of its post while its village is alarmed, otherwise empty
     */
    public Optional<WorldPosition> cell(final ActorId actorId) {
        return Optional.ofNullable(this.postings.get(actorId)).map(posting -> posting.cell);
    }

    /**
     * Lists where a village's guards would be posted in a raid, without posting anyone: the stances
     * at each hand-openable doorway of its gather building and, where it has a ladder, on its roof.
     *
     * @param villageKey village cluster key
     * @return each stance with its kind, {@code raid door stance} or {@code raid roof stance}; empty
     *     for a village with no gather building
     */
    public List<Map.Entry<String, WorldPosition>> raidStances(final String villageKey) {
        final Optional<SurveyedBuilding> building = this.buildings.building(villageKey);
        if (building.isEmpty()) {
            return List.of();
        }
        final List<Map.Entry<String, WorldPosition>> stances = new ArrayList<>();
        building.orElseThrow().doorways().stream()
            .filter(doorway -> doorway.handOpenable() && !doorway.postStances().isEmpty())
            .forEach(doorway -> doorway.postStances().stream().limit(DefencePost.MAXIMUM_STANCES)
                .forEach(stance -> stances.add(Map.entry("raid door stance", stance))));
        this.ladders.apply(villageKey).map(column -> roofPost(column, building.orElseThrow(), false))
            .ifPresent(roof -> roof.stances().forEach(stance -> stances.add(Map.entry("raid roof stance", stance))));
        return List.copyOf(stances);
    }

    /**
     * @param currentTick server tick
     * @return residents that just broke a barricade block and are left to pick it up ({@link VillagerDoorBarricade#pickingUp})
     */
    public Set<ActorId> pickingUpBarricade(final long currentTick) {
        return this.barricade == null ? Set.of() : this.barricade.pickingUp(currentTick);
    }

    /** @return residents behind their own still-shut door, whom no errand takes, not even one for food ({@link VillagerDoorBarricade#shutIn}) */
    public Set<ActorId> shutIn() {
        return this.barricade == null ? Set.of() : this.barricade.shutIn();
    }

    /** @return guards posted at the gather building */
    public Set<ActorId> activeActorIds() {
        if (this.barricade == null) {
            return Set.copyOf(this.postings.keySet());
        }
        final Set<ActorId> driven = new java.util.HashSet<>(this.postings.keySet());
        driven.addAll(this.barricade.activeActorIds());
        return Set.copyOf(driven);
    }

    /** Cancels every walk to a post, restores archers' weapon choice, and forgets the posts. */
    public void stop() {
        if (this.barricade != null) {
            this.barricade.stop();
        }
        Set.copyOf(this.postings.keySet()).forEach(this::release);
        this.reported.clear();
    }

    private Map<ActorId, Posting> wanted(
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> unavailable
    ) {
        final Map<ActorId, Posting> wanted = new HashMap<>();
        for (String villageKey : alarmed) {
            final Optional<SurveyedBuilding> building = this.buildings.building(villageKey);
            if (building.isEmpty()) {
                continue;
            }
            final List<SurveyedDoorway> doorways = building.orElseThrow().doorways().stream()
                .filter(doorway -> doorway.handOpenable() && !doorway.postStances().isEmpty())
                .toList();
            if (doorways.isEmpty()) {
                continue;
            }
            final List<WorldPosition> held = doorways.stream()
                .map(SurveyedDoorway::door)
                .limit(DefencePost.MAXIMUM_HELD_DOORS)
                .toList();
            final List<VillagerResidentView> onDuty = capture.residents().stream()
                .filter(view -> view.villageKey().equals(villageKey) && view.onDuty())
                .filter(view -> VillagerRolePolicyCatalog.isGuardRole(view.professionId()))
                .sorted(Comparator.comparing(view -> view.actorId().toString()))
                .toList();
            final List<VillagerResidentView> available = onDuty.stream()
                .filter(view -> !unavailable.contains(view.actorId()) || this.postings.containsKey(view.actorId()))
                .toList();
            final boolean hard = hard(capture, villageKey);
            final Optional<DefencePost> roof = this.ladders.apply(villageKey)
                .map(column -> roofPost(column, building.orElseThrow(), false));
            // Only a guard that can shoot goes on the roof (live 2026-11-15, Stonefield: on Hard both day guards stood on the
            // roof with wooden swords for a minute and a half while a zombie hunted Lina four blocks below, and she died).
            final List<VillagerResidentView> shooters = available.stream().filter(view -> this.shoots.test(view.actorId())).toList();
            final int archers = roof.isPresent() ? (hard
                ? shooters.size()
                : Math.min(ROOF_ARCHERS, Math.min(shooters.size(), available.size() - 1))) : 0;
            final List<VillagerResidentView> onRoof = this.keepRoles(shooters, archers).subList(0, archers);
            final List<VillagerResidentView> guards = new ArrayList<>(onRoof);
            // On Hard the door is barricaded, not held: a guard that cannot shoot is posted nowhere and keeps hunting the
            // village's threats in its area, as with no alarm.
            available.stream().filter(view -> !onRoof.contains(view) && !hard).forEach(guards::add);
            for (int index = 0; index < guards.size(); index++) {
                final VillagerResidentView guard = guards.get(index);
                if (index < archers) {
                    wanted.put(guard.actorId(), new Posting(
                        roof.orElseThrow(), roof.orElseThrow().stances().get(index % roof.orElseThrow().stances().size()), true, guard.professionId(),
                        guard.resident().identityName()
                    ));
                    continue;
                }
                final int door = index - archers;
                final SurveyedDoorway doorway = doorways.get(door % doorways.size());
                final List<WorldPosition> stances = doorway.postStances().stream()
                    .limit(DefencePost.MAXIMUM_STANCES)
                    .toList();
                wanted.put(guard.actorId(), new Posting(
                    new DefencePost(stances, held), stances.get((door / doorways.size()) % stances.size()),
                    false, guard.professionId(), guard.resident().identityName()
                ));
            }
            this.report(villageKey, guards, onDuty, available, archers);
        }
        return wanted;
    }

    /**
     * Whether a village's world is on Hard, where every guard goes up as an archer and none holds the
     * door (live 2026-10-28: a raider dealing 15.4 a blow through iron armour killed a lone door guard
     * in two blows, under 2 seconds, with no heal landing, while the roof archers shot raiders dead).
     */
    private static boolean hard(final VillagerResidentCapture capture, final String villageKey) {
        final VillagerResidentCapture.Village village = capture.villages().get(villageKey);
        return village != null && village.world().getDifficulty() == org.bukkit.Difficulty.HARD;
    }

    /**
     * Orders a village's guards so the first {@code archers} take the roof: those already on it
     * first, then guards not yet posted, then door guards only if the roof is still short; the
     * door guards follow, those already at the door first, so a posted guard keeps its role and its
     * door cell when another guard is called up.
     */
    private List<VillagerResidentView> keepRoles(final List<VillagerResidentView> guards, final int archers) {
        final List<VillagerResidentView> onRoof = new ArrayList<>();
        final List<VillagerResidentView> atDoor = new ArrayList<>();
        final List<VillagerResidentView> fresh = new ArrayList<>();
        for (VillagerResidentView guard : guards) {
            final Posting posting = this.postings.get(guard.actorId());
            (posting == null ? fresh : posting.archer ? onRoof : atDoor).add(guard);
        }
        final List<VillagerResidentView> roof = new ArrayList<>();
        for (List<VillagerResidentView> pool : List.of(onRoof, fresh, atDoor)) {
            pool.stream().limit(Math.max(0, archers - roof.size())).forEach(roof::add);
        }
        final List<VillagerResidentView> ordered = new ArrayList<>(roof);
        for (List<VillagerResidentView> pool : List.of(onRoof, atDoor, fresh)) {
            pool.stream().filter(guard -> !roof.contains(guard)).forEach(ordered::add);
        }
        return ordered;
    }

    /**
     * The column's top-out first; on Hard next the roof's edge stance nearest above the building's
     * first hand-openable door, so the second archer looks down on the doorway (live 2026-10-28:
     * with every archer back from the edge, a vindicator at the door's foot was out of their sight
     * and killed the residents inside); then the roof stances not beside a drop, with no held door.
     */
    static DefencePost roofPost(final LadderColumn column, final SurveyedBuilding building, final boolean coverDoor) {
        final List<WorldPosition> stances = new ArrayList<>();
        stances.add(column.topOut());
        if (coverDoor) {
            building.doorways().stream().filter(SurveyedDoorway::handOpenable).findFirst()
                .flatMap(doorway -> building.roofStances().stream()
                    .filter(RoofStance::besideDrop)
                    .map(RoofStance::stance)
                    .filter(stance -> !stance.equals(column.topOut()))
                    .min(Comparator.comparingDouble(stance -> horizontalDistanceSquared(stance, doorway.door()))))
                .ifPresent(stances::add);
        }
        building.roofStances().stream()
            .filter(stance -> !stance.besideDrop())
            .map(RoofStance::stance)
            .filter(stance -> !stance.equals(column.topOut()))
            .limit(DefencePost.MAXIMUM_STANCES - (long) stances.size())
            .forEach(stances::add);
        return new DefencePost(List.copyOf(stances), List.of());
    }

    private static double horizontalDistanceSquared(final WorldPosition left, final WorldPosition right) {
        final double dx = left.x() - right.x();
        final double dz = left.z() - right.z();
        return dx * dx + dz * dz;
    }

    /**
     * Logs a village's posted guards, those posted nowhere that hunt its threats (on Hard, a guard that cannot shoot), and
     * those still held in bed, whenever they change (live 2026-11-15, 22:44: three guards with no bow were said to wait in
     * bed while they killed eight monsters).
     */
    private void report(
        final String villageKey,
        final List<VillagerResidentView> posted,
        final List<VillagerResidentView> onDuty,
        final List<VillagerResidentView> available,
        final int archers
    ) {
        final String line = "roof=" + posted.subList(0, Math.max(0, archers)).stream()
                .map(view -> view.resident().identityName()).toList()
            + " door=" + posted.subList(Math.max(0, archers), posted.size()).stream()
                .map(view -> view.resident().identityName()).toList()
            + " hunting, no bow and arrows=" + available.stream().filter(view -> !posted.contains(view))
                .map(view -> view.resident().identityName()).toList()
            + " waiting in bed=" + onDuty.stream().filter(view -> !posted.contains(view) && !available.contains(view))
                .map(view -> view.resident().identityName()).toList();
        if (!line.equals(this.reported.put(villageKey, line))) {
            this.logger.info("Village " + villageKey + " guard posts: " + line + ".");
        }
    }

    private boolean offPost(final VillagerResidentCapture capture, final ActorId actorId, final WorldPosition cell) {
        return capture.byActor(actorId)
            .map(view -> view.position() == null
                || view.position().toVector().distance(new Vector(cell.x(), cell.y(), cell.z())) > OFF_POST_BLOCKS)
            .orElse(false);
    }

    private void walk(final VillagerResidentCapture capture, final ActorId actorId, final Posting posting) {
        final VillagerResidentView view = capture.byActor(actorId).orElseThrow();
        final Location target = new Location(view.world(), posting.cell.x(), posting.cell.y(), posting.cell.z());
        final ApiResult<NavigationRequestId> result = this.navigation.submit(
            VillagerNavigationRequests.visit(actorId, target, NavigationPriority.ROUTINE)
        );
        if (result.outcome() == ApiOutcome.ACCEPTED || result.succeeded()) {
            posting.walk = result.value().orElseThrow();
            this.outcomes.watch(posting.walk);
        }
        this.logger.info("Guard " + posting.name + " walks to its " + (posting.archer ? "roof" : "door") + " post "
            + cell(posting.cell) + " from " + (view.position() == null ? "unknown" : cell(ai.epic.villagers.core.VillagerWorldPositions.of(view.position())))
            + ": " + (posting.walk == null ? "refused " + result.code() : "accepted") + ".");
    }

    private static String cell(final WorldPosition position) {
        return (int) Math.floor(position.x()) + "," + (int) Math.floor(position.y()) + "," + (int) Math.floor(position.z());
    }

    private void release(final ActorId actorId) {
        final Posting posting = this.postings.remove(actorId);
        if (posting == null) {
            return;
        }
        if (posting.walk != null) {
            if (!this.outcomes.ended(posting.walk)) {
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, posting.walk);
                this.logger.info("Guard " + posting.name + " walk to its " + (posting.archer ? "roof" : "door")
                    + " post " + cell(posting.cell) + ": cancelled at stand-down, not arrived.");
            }
            this.outcomes.forget(posting.walk);
        }
        if (posting.archer) {
            this.band(actorId, posting.professionId, false);
        }
    }

    /** Gives an archer its roof band, or gives its role's weapon choice back. */
    private void band(final ActorId actorId, final String professionId, final boolean archer) {
        final var role = VillagerConductPolicy.weaponChoice(professionId);
        this.actors.setWeaponChoice(VillagerOwnership.PLUGIN_KEY, actorId, archer
            ? role.withBand(ARCHER_BAND_MINIMUM_BLOCKS, ARCHER_BAND_MAXIMUM_BLOCKS)
            : role);
    }

    private static boolean fighting(final List<VillagerReflexEpisodes.Episode> open) {
        return open != null && open.stream().anyMatch(episode -> episode.kind() == ReflexEpisodeKind.GUARD_ENGAGEMENT);
    }

    /** One guard's post, the cell it walks to, whether it is a roof archer, and its walk there. */
    private static final class Posting {
        private final DefencePost post;
        private final WorldPosition cell;
        private final boolean archer;
        private final String professionId;
        private final String name;
        private NavigationRequestId walk;
        private long walkedTick = Long.MIN_VALUE;

        private Posting(
            final DefencePost post,
            final WorldPosition cell,
            final boolean archer,
            final String professionId,
            final String name
        ) {
            this.post = post;
            this.cell = cell;
            this.archer = archer;
            this.professionId = professionId;
            this.name = name;
        }
    }
}
