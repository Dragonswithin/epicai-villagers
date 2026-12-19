package ai.epic.villagers.runtime;

import java.util.Map;
import java.util.Objects;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Keeps each village's catalogued features and work places current: every
 * {@link #SURVEY_PERIOD_TICKS} per village it reads the village's features through
 * {@link VillagerVillageFeatureSurvey} into {@link VillagerVillageFeatureCatalog}, refreshes the
 * farm, forest and herd coordinators' field, woods and animals for it, and logs the counts.
 *
 * <p>Once given a sink ({@link #onChange}), each pass's sightings also go to
 * {@link VillagerFeatureChanges}, and every feature found or gone is told to the sink. A village
 * that leaves the capture is forgotten by the work coordinators too. The survey
 * reads blocks on the server thread through Bukkit ({@link VillagerVillageFeatureSurvey}); the
 * cadence lives in memory. Due villages are surveyed one per intervening server tick through
 * {@link VillagerSurveySchedule}. Between the same host passes, {@link VillagerCatalogUpkeep}
 * validates other feature kinds deferred by ordinary scoped reads. Restart begins a fresh round.
 * Server-thread only.</p>
 */
final class VillagerFeatureSurveys {
    static final long SURVEY_PERIOD_TICKS = 1_200L;

    private final VillagerVillageFeatureSurvey survey;
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerFarmWorkCoordinator farms;
    private final VillagerForestWorkCoordinator forests;
    private final VillagerHerdWorkCoordinator herds;
    private final VillagerRuntimeLog log;
    private final VillagerSurveySchedule schedule;
    private final VillagerCatalogUpkeep upkeep;
    private VillagerFeatureChanges changes;
    private VillagerVillageEventSink events;

    VillagerFeatureSurveys(
        final VillagerVillageFeatureSurvey survey,
        final VillagerVillageFeatureCatalog catalog,
        final VillagerFarmWorkCoordinator farms,
        final VillagerForestWorkCoordinator forests,
        final VillagerHerdWorkCoordinator herds,
        final VillagerRuntimeLog log, java.util.function.LongSupplier clock,
        java.util.function.BooleanSupplier allowed, VillagerSurveySchedule.Later later
    ) {
        this.survey = Objects.requireNonNull(survey, "survey");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.farms = Objects.requireNonNull(farms, "farms");
        this.forests = Objects.requireNonNull(forests, "forests");
        this.herds = Objects.requireNonNull(herds, "herds");
        this.log = Objects.requireNonNull(log, "log");
        this.schedule = new VillagerSurveySchedule(clock, allowed, later, this::observe);
        this.upkeep = new VillagerCatalogUpkeep(catalog, clock, allowed, later);
    }

    /**
     * Reports each surveyed feature found or gone after a village's first pass (the public village
     * events, {@link VillagerFeatureChanges}).
     *
     * @param labels plain labels for new features
     * @param sink where the changes go
     */
    void onChange(final VillagerVillageSnapshots.FeatureLabels labels, final VillagerVillageEventSink sink) {
        this.changes = new VillagerFeatureChanges(labels);
        this.events = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Retains the captured work catalogs and admits due surveys for the following interstitial ticks.
     *
     * @param currentTick server tick
     * @param capture the reconciled capture
     */
    void tick(final long currentTick, final VillagerResidentCapture capture) {
        if (!capture.complete()) {
            return;
        }
        final Map<String, VillagerResidentCapture.Village> villages = capture.villages();
        this.farms.retainVillages(villages.keySet());
        this.forests.retainVillages(villages.keySet());
        this.herds.retainVillages(villages.keySet());
        if (this.changes != null) {
            this.changes.retain(villages.keySet());
        }
        this.schedule.admit(currentTick, villages);
        this.upkeep.admit(currentTick);
    }

    /** Cancels pending reads on a failed pass, at rest, or when normal work is parked. */
    void suspend() {
        this.schedule.suspend();
        this.upkeep.suspend();
    }

    private boolean observe(VillagerResidentCapture.Village village, long currentTick) {
        if (org.bukkit.Bukkit.getWorld(village.world().getUID()) != village.world()) return false;
        final java.util.List<VillagerFeatureSighting> sightings =
            this.survey.observe(village.world(), village.center(), village.homesteads());
        this.catalog.observe(village.key(), village.world(), sightings, currentTick);
        if (this.changes != null) {
            for (VillagerFeatureChanges.Change change : this.changes.observe(village.key(), village.world(), sightings)) {
                this.events.feature(village.key(), change.place(), change.added());
            }
        }
        this.farms.observe(village.key(), village.world(), village.center());
        this.forests.observe(village.key(), village.world(), village.center(),currentTick);
        this.herds.observe(village.key(), village.world(), village.center());
        this.log.survey(
            village.key(), this.catalog.featureCount(village.key()), this.farms.fieldCells(village.key()),
            this.forests.rootCandidates(village.key()), this.herds.animals(village.key())
        );
        var event = new FeatureSurveyEvent();
        if (event.isEnabled()) {
            event.village = village.key();
            event.serverTick = currentTick;
            event.commit();
        }
        return true;
    }

    /** A recorder may enable this event to compare actual village observation ticks with host work. */
    @Name("ai.epic.villagers.FeatureSurvey")
    @Label("Completed village feature survey")
    @StackTrace(false)
    @Enabled(false)
    static final class FeatureSurveyEvent extends Event {
        String village;
        long serverTick;
    }

    /** Forgets the cadence, the catalogued features, and the features known for change reports. */
    void clear() {
        this.catalog.clear();
        if (this.changes != null) {
            this.changes.clear();
        }
        this.schedule.clear();
        this.upkeep.clear();
    }
}
