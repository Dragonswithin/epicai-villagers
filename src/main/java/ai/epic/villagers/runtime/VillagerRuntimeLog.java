package ai.epic.villagers.runtime;

import ai.epic.villagers.population.VillagerPopulationCoordinator;
import ai.epic.villagers.population.VillagerReplacementCoordinator;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Logger;

/**
 * Writes the runtime host's operator log lines without repeating an unchanged one: lifecycle lines
 * and warnings to the plugin's logger, survey and per-pass update lines to the residents' activity
 * log ({@link VillagerActivityLogger}), which is off unless an operator turns it on.
 *
 * <p>{@link #reconciliation} warns once per distinct registry-listing failure and once per change
 * in the deferred count, and reports each pass that adopted a resident or updated a resident's
 * residency or presentation; releasing the holds Core leaves after every arrival happens many
 * times a minute and is reported at {@code FINE} only; {@link #survey} reports each village's
 * survey counts once per change; {@link #roam} reports visit state at {@code FINE} and warns once per distinct submission refusal; {@link #pass}
 * prints the one "runtime ready" line after the first complete reconciliation, and afterwards an
 * update line for each pass in which a coordinator changed something. Holds only the last line
 * of each kind it wrote. Server-thread only, called from {@link VillagerRuntimeHost}'s pass.</p>
 */
final class VillagerRuntimeLog {
    private final Logger logger;
    private final Logger activity;
    private boolean readyLogged;
    private String lastReconciliationCode = "";
    private int lastDeferred = -1;
    private String lastRoamRejection = "";
    private final Map<String, String> lastSurvey = new HashMap<>();

    /**
     * @param logger the plugin's logger, for lifecycle lines and warnings
     * @param activity the residents' activity log, for survey and update lines
     */
    VillagerRuntimeLog(final Logger logger, final Logger activity) {
        this.logger = Objects.requireNonNull(logger, "logger");
        this.activity = Objects.requireNonNull(activity, "activity");
    }

    /**
     * One pass's coordinator summaries, as the host gathered them.
     *
     * @param reconciliation this pass's reconciliation, or null when none ran
     * @param patrols guard patrols
     * @param rhythms daily rhythm
     * @param response guard response
     * @param alert village alarms and guard call-ups
     * @param guardAreas guards whose defended area Core accepted this pass
     * @param homesClaimed residents whose bed claim Core accepted this pass
     * @param upkeep guard meals
     * @param sheltering shelter from rain and alarms
     * @param farming farm work
     * @param foresting forest work
     * @param herding herd work
     * @param visits feature itineraries
     * @param deals trades between residents
     * @param fill population fill, or null when none ran
     * @param replacement death replacement, or null when none ran
     * @param pendingReplacements replacement debts outstanding
     * @param pendingPopulation population provisions outstanding
     */
    record Pass(
        VillagerResidentReconciler.ReconciliationSummary reconciliation,
        VillagerGuardPatrolCoordinator.PatrolSummary patrols,
        VillagerDailyRhythmCoordinator.RhythmSummary rhythms,
        VillagerGuardResponseCoordinator.ResponseSummary response,
        VillagerVillageAlert.AlertSummary alert,
        int guardAreas,
        int homesClaimed,
        VillagerMealBreaks.UpkeepSummary upkeep,
        VillagerShelterCoordinator.ShelterSummary sheltering,
        VillagerFarmWorkCoordinator.FarmSummary farming,
        VillagerForestWorkCoordinator.ForestSummary foresting,
        VillagerHerdWorkCoordinator.HerdSummary herding,
        VillagerFeatureRoamCoordinator.RoamSummary visits,
        VillagerNeighbourTrades.Summary deals,
        VillagerPopulationCoordinator.PopulationSummary fill,
        ai.epic.villagers.population.VillagerReplacementSummary replacement,
        int pendingReplacements,
        int pendingPopulation
    ) {
        boolean changed() {
            return this.patrols.changed() || this.rhythms.changed() || this.response.dispatched() > 0
                || this.alert.changed() || this.guardAreas > 0 || this.homesClaimed > 0 || this.upkeep.changed()
                || this.sheltering.changed() || this.farming.changed() || this.foresting.changed()
                || this.herding.changed() || this.deals.changed()
                || (this.fill != null && this.fill.spawned() > 0)
                || (this.replacement != null && this.replacement.spawned() > 0);
        }
    }

    void reconciliation(final VillagerResidentReconciler.ReconciliationSummary summary) {
        if (!summary.listingComplete()) {
            if (!summary.code().equals(this.lastReconciliationCode)) {
                this.lastReconciliationCode = summary.code();
                this.logger.warning("EpicAI Villagers cannot read the Core actor registry yet: " + summary.code());
            }
            return;
        }
        this.lastReconciliationCode = "";
        if (summary.adopted() > 0 || summary.residencyUpdated() > 0 || summary.presentationUpdated() > 0) {
            this.logger.info(
                "EpicAI Villagers reconciliation: managed=" + summary.managed()
                    + " unbound=" + summary.unbound()
                    + " adopted=" + summary.adopted()
                    + " released=" + summary.released()
                    + " residencyUpdated=" + summary.residencyUpdated()
                    + " presentationUpdated=" + summary.presentationUpdated() + "."
            );
        } else if (summary.released() > 0) {
            this.logger.fine("EpicAI Villagers released " + summary.released() + " stray Core hold(s).");
        }
        if (summary.deferred() != this.lastDeferred) {
            this.lastDeferred = summary.deferred();
            if (summary.deferred() > 0) {
                this.logger.warning(
                    "EpicAI Villagers reconciliation remains incomplete: deferred=" + summary.deferred() + "."
                );
            }
        }
    }

    /**
     * Reports what one village's survey found, when it differs from that village's last report.
     *
     * @param villageKey village cluster key
     * @param features catalogued features
     * @param fieldCells farmland and trampled cells
     * @param trees fellable trees
     * @param animals tended animals
     */
    void survey(final String villageKey, final int features, final int fieldCells, final int trees, final int animals) {
        final String counts = "features=" + features + " fieldCells=" + fieldCells + " treeRootCandidates=" + trees
            + " animals=" + animals;
        if (!counts.equals(this.lastSurvey.put(villageKey, counts))) {
            this.activity.info("EpicAI Villagers survey of village " + villageKey + ": " + counts + ".");
        }
    }

    /** Startup and enabled fine visits expose the current count. Unpublished summaries need no world scan. */
    boolean reportsRoamFeatureCount() {
        return !this.readyLogged || this.logger.isLoggable(java.util.logging.Level.FINE);
    }

    void roam(final VillagerFeatureRoamCoordinator.RoamSummary summary) {
        if (summary.changed() && summary.rejected() == 0) {
            this.logger.fine(
                "Village visit state: eligible=" + summary.roamers()
                    + " active=" + summary.activeVisits()
                    + " knownFeatures=" + summary.knownFeatures()
                    + " submitted=" + summary.submitted()
                    + " arrived=" + summary.arrived()
                    + " completed=" + summary.completed()
                    + " cancelled=" + summary.cancelled() + "."
            );
        }
        if (summary.rejected() == 0) {
            return;
        }
        final String rejection = summary.rejectionCode() + ":" + summary.rejectionMessage();
        if (rejection.equals(this.lastRoamRejection)) {
            return;
        }
        this.lastRoamRejection = rejection;
        // Core's pause for server pressure is expected under load and ends by itself: said, but no warning.
        this.logger.log(
            VillagerMutations.paused(summary.rejectionCode()) ? java.util.logging.Level.INFO : java.util.logging.Level.WARNING,
            "Village visit submission remains pending: " + summary.rejectionCode() + " " + summary.rejectionMessage()
        );
    }

    void pass(final Pass pass) {
        if (!this.readyLogged) {
            if (pass.reconciliation() == null || !pass.reconciliation().listingComplete()) {
                return;
            }
            this.readyLogged = true;
            this.logger.info(
                "EpicAI Villagers runtime ready: managed=" + pass.reconciliation().managed()
                    + " unbound=" + pass.reconciliation().unbound()
                    + " adopted=" + pass.reconciliation().adopted()
                    + " guards=" + pass.patrols().guards()
                    + " activePatrols=" + pass.patrols().activePatrols()
                    + " roamers=" + pass.visits().roamers()
                    + " knownFeatures=" + pass.visits().knownFeatures()
                    + " homeTrips=" + pass.rhythms().activeHomeTrips()
                    + " pendingReplacements=" + pass.pendingReplacements()
                    + " pendingPopulation=" + pass.pendingPopulation() + "."
            );
        } else if (pass.changed()) {
            this.activity.info(
                "EpicAI Villagers runtime update: patrolsSubmitted=" + pass.patrols().submitted()
                    + " patrolsCompleted=" + pass.patrols().completed()
                    + " patrolsCancelled=" + pass.patrols().cancelled()
                    + " homeTripsStarted=" + pass.rhythms().homeTripsStarted()
                    + " bedEntries=" + pass.rhythms().bedEntries()
                    + " wakes=" + pass.rhythms().wakes()
                    + " guardsDispatched=" + pass.response().dispatched()
                    + " threatPlacesUncovered=" + pass.response().uncovered()
                    + " guardsCalledUp=" + pass.alert().calledUp()
                    + " guardsStoodDown=" + pass.alert().stoodDown()
                    + " villagesAlarmed=" + pass.alert().alarmedVillages()
                    + " guardAreasSet=" + pass.guardAreas()
                    + " homesClaimed=" + pass.homesClaimed()
                    + " guardMeals=" + pass.upkeep().mealsStarted().size()
                    + " shelteredFromRain=" + pass.sheltering().fromRain()
                    + " shelteredFromAttack=" + pass.sheltering().fromAttack()
                    + " farmSessionsStarted=" + pass.farming().started()
                    + " forestSessionsStarted=" + pass.foresting().started()
                    + " herdSessionsStarted=" + pass.herding().started()
                    + " dealsStruck=" + pass.deals().struck() + "/" + pass.deals().struckTotal()
                    + " dealsNotStruck=" + pass.deals().refused() + "/" + pass.deals().refusedTotal()
                    + " dealsFailed=" + pass.deals().failed() + "/" + pass.deals().failedTotal()
                    + " populationSpawned=" + (pass.fill() == null ? 0 : pass.fill().spawned())
                    + " replacementsSpawned=" + (pass.replacement() == null ? 0 : pass.replacement().spawned()) + "."
            );
        }
    }
}
