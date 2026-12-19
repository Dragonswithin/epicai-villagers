package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.world.BuildingSurvey;
import ai.epic.core.api.world.BuildingSurveyId;
import ai.epic.core.api.world.BuildingSurveyRequest;
import ai.epic.core.api.world.BuildingSurveyState;
import ai.epic.core.api.world.LadderColumn;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.SurveyedDoorway;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * Chooses each village's gather building, where its residents shelter and its guards hold in a
 * raid (chosen automatically, with no operator override).
 *
 * <p>Each village is surveyed through Core's building survey ({@code survey().surveyBuildings},
 * Core API 2.82) around its center out to {@link #SURVEY_RADIUS_BLOCKS}, sized for one of its
 * residents: first when the village is seen, then every {@link #SURVEY_PERIOD_TICKS}, after
 * {@link #RETRY_TICKS} when a survey fails or is refused, and on the next pass when
 * {@link #refresh} asks (once a ladder column has been built). At most one survey is submitted a pass;
 * Core accepts it (an {@code ACCEPTED} or successful result carrying its id), runs it off the
 * server thread, and this owner polls it; a survey that ends without a result is logged. {@link #choose} keeps a building
 * that has a hand-openable door and a roof to stand on, and prefers one within
 * {@link #DEFENSIBLE_DISTANCE_BLOCKS} of the center over every farther one. Then, among those with room inside for every
 * resident it prefers one with a buildable ladder column ({@link #buildable}), so archers can reach
 * its roof, then the fewest doorways, then the most interior stances, then the nearest to the
 * center; where none has room for all, as in a desert village of small houses, it takes the
 * roomiest, then one with a buildable column, and {@link VillagerRallyPoints} gathers only as many
 * residents as it holds. Core reports a
 * building only when its interior is proven sealed, so unread sections
 * ({@code unknownSections > 0}) mean more buildings may exist: then the earlier choice is kept
 * when the new survey did not see it. Every building the latest completed survey reported is kept
 * too ({@link #surveyed}), and while a survey leaves sections unread, every earlier building it did
 * not see ({@link #merged}), so {@link VillagerDoorwayClearing}, the home barricades and lights find
 * each resident's home door. The
 * choice and those buildings live in memory; a restart surveys again.
 * {@link #atGatheringPlace} tells encounters whether two residents meet at the well or in this building. Server-thread
 * only.</p>
 */
public final class VillagerGatherBuildings {
    static final double SURVEY_RADIUS_BLOCKS = 48.0D;
    static final int SURVEY_MAXIMUM_BUILDINGS = 16;
    static final long SURVEY_PERIOD_TICKS = 72_000L;
    static final long RETRY_TICKS = 1_200L;
    /**
     * A building no farther than this from the village center is preferred over every farther one,
     * so the guards posted at it stand where a raid fights (live 2026-10-28: the taiga village's
     * gather building, 72 blocks from its center, left its archers with nothing in reach while
     * raiders killed residents in the open).
     */
    static final double DEFENSIBLE_DISTANCE_BLOCKS = 24.0D;

    private final WorldSurveyService survey;
    private final Logger logger;
    private final Map<String, SurveyedBuilding> chosen = new HashMap<>();
    private final Map<String, List<SurveyedBuilding>> surveyed = new HashMap<>();
    private final Map<String, BuildingSurveyId> pending = new HashMap<>();
    private final Map<String, Long> nextSurveyTick = new HashMap<>();

    /**
     * Creates the owner.
     *
     * @param survey Core building survey service
     * @param logger plugin logger for each new choice
     */
    public VillagerGatherBuildings(final WorldSurveyService survey, final Logger logger) {
        this.survey = Objects.requireNonNull(survey, "survey");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Polls running surveys and submits one that is due.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture) {
        if (!capture.complete()) {
            return;
        }
        final Map<String, VillagerResidentCapture.Village> villages = capture.villages();
        this.chosen.keySet().retainAll(villages.keySet());
        this.surveyed.keySet().retainAll(villages.keySet());
        this.pending.keySet().retainAll(villages.keySet());
        this.nextSurveyTick.keySet().retainAll(villages.keySet());
        for (Map.Entry<String, BuildingSurveyId> entry : Map.copyOf(this.pending).entrySet()) {
            this.poll(entry.getKey(), entry.getValue(), capture, currentTick);
        }
        for (VillagerResidentCapture.Village village : villages.values()) {
            if (!this.pending.containsKey(village.key())
                && currentTick >= this.nextSurveyTick.getOrDefault(village.key(), Long.MIN_VALUE)
                && this.submit(village, capture, currentTick)) {
                return;
            }
        }
    }

    /** How near the meeting well two residents meet "at" it, in blocks. */
    static final double GATHERING_BLOCKS = 8.0D;

    /**
     * Whether a point of a village is a gathering place, for encounters: within {@link #GATHERING_BLOCKS} of its meeting
     * well, or inside its gather building with a block's margin.
     *
     * @param catalog the villages' features, for the well
     * @param villageKey village cluster key
     * @param point a point of the village
     * @return whether it is at a gathering place
     */
    boolean atGatheringPlace(final VillagerVillageFeatureCatalog catalog, final String villageKey, final org.bukkit.Location point) {
        final boolean atWell = catalog.nearest(villageKey, ai.epic.villagers.api.VillagerVillageFeatureKind.MEETING_WELL, point)
            .filter(well -> point.getWorld() != null && point.getWorld().getUID().equals(well.worldId()))
            .map(well -> well.target().distanceSquared(point) <= GATHERING_BLOCKS * GATHERING_BLOCKS).orElse(false);
        return atWell || this.building(villageKey).filter(building -> point.getWorld() != null
            && point.getWorld().getUID().equals(building.minimum().worldId())).map(building ->
            point.getX() >= building.minimum().x() - 1 && point.getX() <= building.maximum().x() + 2
                && point.getY() >= building.minimum().y() - 1 && point.getY() <= building.maximum().y() + 1
                && point.getZ() >= building.minimum().z() - 1 && point.getZ() <= building.maximum().z() + 2).orElse(false);
    }

    /**
     * Reports a village's gather building.
     *
     * @param villageKey village cluster key
     * @return the chosen building, or empty before a survey found one
     */
    public Optional<SurveyedBuilding> building(final String villageKey) {
        return Optional.ofNullable(this.chosen.get(villageKey));
    }

    /**
     * Reports every building the latest completed survey of a village found.
     *
     * @param villageKey village cluster key
     * @return those buildings, or none before a survey completed
     */
    public List<SurveyedBuilding> surveyed(final String villageKey) {
        return this.surveyed.getOrDefault(villageKey, List.of());
    }

    /**
     * Reports whether a village has a gather building.
     *
     * @param villageKey village cluster key
     * @return true once a survey chose one
     */
    public boolean has(final String villageKey) {
        return this.chosen.containsKey(villageKey);
    }

    /**
     * Asks for a village's next survey on the coming pass, as after its ladder column was built.
     *
     * @param villageKey village cluster key
     */
    public void refresh(final String villageKey) {
        if (!this.pending.containsKey(villageKey)) {
            this.nextSurveyTick.put(villageKey, Long.MIN_VALUE);
        }
    }

    /** Forgets every choice, surveyed building and running survey. */
    public void stop() {
        this.chosen.clear();
        this.surveyed.clear();
        this.pending.clear();
        this.nextSurveyTick.clear();
    }

    /**
     * Chooses a gather building.
     *
     * @param surveyed buildings the latest survey found
     * @param residents how many residents the village has
     * @param unknownSections sections the survey could not read
     * @param previous the earlier choice, if any
     * @return among the buildings with a hand-openable door and a roof, those near the center when
     *     any are: the best that has room for everyone, otherwise the roomiest
     */
    static Optional<SurveyedBuilding> choose(
        final List<SurveyedBuilding> surveyed,
        final int residents,
        final int unknownSections,
        final Optional<SurveyedBuilding> previous
    ) {
        final List<SurveyedBuilding> candidates = new ArrayList<>(surveyed);
        previous.filter(earlier -> unknownSections > 0 && surveyed.stream().noneMatch(found -> sameBuilding(found, earlier)))
            .ifPresent(candidates::add);
        final List<SurveyedBuilding> usable = candidates.stream()
            .filter(building -> building.doorways().stream().anyMatch(SurveyedDoorway::handOpenable))
            .filter(building -> !building.roofStances().isEmpty() && !building.stances().isEmpty())
            .toList();
        final Comparator<SurveyedBuilding> roomiest = Comparator.comparingInt(SurveyedBuilding::interiorStances).reversed();
        final Comparator<SurveyedBuilding> nearest = Comparator.comparingDouble(SurveyedBuilding::centerDistance);
        final Comparator<SurveyedBuilding> fewestDoors = Comparator.comparingInt(building -> building.doorways().size());
        final Comparator<SurveyedBuilding> climbable = Comparator.comparing(
            building -> building.ladderColumns().stream().noneMatch(VillagerGatherBuildings::buildable)
        );
        final List<SurveyedBuilding> central = usable.stream()
            .filter(building -> building.centerDistance() <= DEFENSIBLE_DISTANCE_BLOCKS)
            .toList();
        final List<SurveyedBuilding> pool = central.isEmpty() ? usable : central;
        return pool.stream()
            .filter(building -> building.interiorStances() >= residents)
            .min(climbable.thenComparing(fewestDoors).thenComparing(roomiest).thenComparing(nearest))
            .or(() -> pool.stream().min(roomiest.thenComparing(climbable).thenComparing(fewestDoors).thenComparing(nearest)));
    }

    /**
     * Whether a guard can build a ladder column from the ground: its rungs reach no higher than a
     * body standing at its foot can place.
     *
     * @param column a column the survey reported
     * @return true when its reach from the ground covers every rung
     */
    static boolean buildable(final LadderColumn column) {
        return column.fromGround() >= column.cells().size();
    }

    private void poll(
        final String villageKey,
        final BuildingSurveyId id,
        final VillagerResidentCapture capture,
        final long currentTick
    ) {
        final Optional<BuildingSurvey> read = this.survey.buildingSurvey(id).value();
        if (read.isPresent() && read.orElseThrow().state() == BuildingSurveyState.SURVEYING) {
            return;
        }
        this.pending.remove(villageKey);
        if (read.isEmpty() || read.orElseThrow().state() == BuildingSurveyState.FAILED) {
            this.logger.warning("Village " + villageKey + " building survey " + id.value() + " ended without a result: "
                + read.map(BuildingSurvey::detail).orElse("unreadable") + "; retrying later.");
            this.nextSurveyTick.put(villageKey, currentTick + RETRY_TICKS);
            return;
        }
        this.nextSurveyTick.put(villageKey, currentTick + SURVEY_PERIOD_TICKS);
        final BuildingSurvey result = read.orElseThrow();
        this.surveyed.put(villageKey, merged(this.surveyed.getOrDefault(villageKey, List.of()), result));
        final int residents = (int) capture.residents().stream()
            .filter(view -> view.villageKey().equals(villageKey))
            .count();
        final Optional<SurveyedBuilding> previous = Optional.ofNullable(this.chosen.get(villageKey));
        final Optional<SurveyedBuilding> choice = choose(result.buildings(), residents, result.unknownSections(), previous);
        choice.ifPresentOrElse(building -> this.chosen.put(villageKey, building), () -> this.chosen.remove(villageKey));
        if (!Objects.equals(previous.map(VillagerGatherBuildings::bounds), choice.map(VillagerGatherBuildings::bounds))) {
            this.logger.info(choice.map(building -> "Village " + villageKey + " gather building: "
                    + cell(building.minimum()) + " to " + cell(building.maximum())
                    + ", doors=" + building.doorways().size() + " at " + cell(building.doorways().getFirst().door())
                    + ", interior=" + building.interiorStances() + ", roof=" + building.roofStances().size()
                    + ", room for " + Math.min(building.interiorStances(), residents) + " of " + residents
                    + " (" + result.buildings().size() + " buildings surveyed, " + result.unknownSections() + " sections unread).")
                .orElse("Village " + villageKey + " has no gather building: " + result.buildings().size()
                    + " buildings surveyed, none with a hand-openable door and a roof."));
        }
    }

    private boolean submit(
        final VillagerResidentCapture.Village village,
        final VillagerResidentCapture capture,
        final long currentTick
    ) {
        final Optional<ActorId> sizedFor = capture.residents().stream()
            .filter(view -> view.villageKey().equals(village.key()) && view.position() != null)
            .map(VillagerResidentView::actorId)
            .findFirst();
        if (sizedFor.isEmpty()) {
            return false;
        }
        final ApiResult<BuildingSurveyId> submitted = this.survey.surveyBuildings(new BuildingSurveyRequest(
            VillagerOwnership.PLUGIN_KEY, sizedFor.orElseThrow(), VillagerWorldPositions.of(village.center()),
            SURVEY_RADIUS_BLOCKS, SURVEY_MAXIMUM_BUILDINGS
        ));
        if (submitted.value().isPresent()) {
            this.pending.put(village.key(), submitted.value().orElseThrow());
        } else {
            this.nextSurveyTick.put(village.key(), currentTick + RETRY_TICKS);
        }
        return true;
    }

    /**
     * The buildings a village keeps after a survey: what it found, plus, while it left sections
     * unread, every earlier building it did not see and none of its finds overlaps, since it may lie
     * in those sections (Core, 2026-10-28: a survey right after a restart read fewer sections and
     * dropped houses whose residents then read as homeless).
     */
    static List<SurveyedBuilding> merged(final List<SurveyedBuilding> earlier, final BuildingSurvey result) {
        final List<SurveyedBuilding> kept = new ArrayList<>(result.buildings());
        if (result.unknownSections() > 0) {
            earlier.stream()
                .filter(old -> result.buildings().stream().noneMatch(found -> overlaps(found, old)))
                .forEach(kept::add);
        }
        return List.copyOf(kept);
    }

    private static boolean overlaps(final SurveyedBuilding first, final SurveyedBuilding second) {
        return first.minimum().x() <= second.maximum().x() && second.minimum().x() <= first.maximum().x()
            && first.minimum().y() <= second.maximum().y() && second.minimum().y() <= first.maximum().y()
            && first.minimum().z() <= second.maximum().z() && second.minimum().z() <= first.maximum().z();
    }

    private static boolean sameBuilding(final SurveyedBuilding first, final SurveyedBuilding second) {
        return bounds(first).equals(bounds(second));
    }

    private static String bounds(final SurveyedBuilding building) {
        return cell(building.minimum()) + "/" + cell(building.maximum());
    }

    private static String cell(final WorldPosition position) {
        return (int) Math.floor(position.x()) + "," + (int) Math.floor(position.y()) + "," + (int) Math.floor(position.z());
    }
}
