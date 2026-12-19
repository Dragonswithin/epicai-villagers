package ai.epic.villagers.runtime;

import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.world.*;
import ai.epic.villagers.api.*;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.role.VillagerWorkTool;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Instant;
import java.util.*;
import java.util.function.*;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;

/** Resident forestry over public evidence and durable native roots; Core approaches, digs and cuts.
 * Exact drops use normal pickup/storage. The terminal cut reports whether its original actor can collect. Each confirmed native seed placement is offered with its original receipt
 * until the growth owner has persisted or recognized it. Routine loaded-world tree pages and
 * waiting replant observations can run between passes under {@link VillagerForestSurveySchedule}.
 * Only the original host pass arbitrates workers, polls native work and admits cuts or planting.
 * {@link VillagerForestSeeds} collects exact native decay drops for an eligible short seed bill.
 * {@link VillagerTreeReplantStand} owns the non-mutating departure from occupied root cells.
 * Mature crafting waits prioritize saved survey hints and rank eligible roots by the recipe's outstanding logs.
 * Admission checks the current actor’s unresolved tasks after availability and retry gates;
 * stand-in policy runs only after the original owner/body obligation is clear. A confirmed
 * absent Core request releases the worker for disjoint trees on this boot. Its original
 * graph stays reserved in durable review and is checked again after restart.
 * Candidate ranking excludes any graph intersecting a durable reservation and reports screening counts.
 * A verified zero-cell standpoint or retained-root refusal, a closed unloaded-root submission, or a failed
 * walk to a root defers overlapping candidates; {@link VillagerTreeDeferrals} lengthens the wait with each
 * refusal of a base and restores the counts from the saved no-mutation fellings at start.
 * A chosen root whose ground within {@link #STAND_MARGIN} blocks of its base is not all loaded is walked to first
 * ({@link VillagerTreeApproach}); the walking
 * forester is reported as driven here, plants nothing meanwhile, and its felling is chosen again on arrival.
 * A loaded base with a natural leaf on top and no side open of leaves (a bush) has one side's leaves broken first,
 * one a turn ({@link VillagerBushOpening}); the forester is driven here meanwhile, the tree is chosen again once a
 * leaf is broken, and a break that fails defers the base like a refused felling.
 * A felling's goods are collected inside Core's drop window; {@link VillagerTreeFellingTasks#closeCollection}
 * then closes the record durably, and a start neither collects for nor announces the end of a closed record
 * or one whose receipt is older than that window.
 * {@link VillagerTreeReplantReasons} says why a forester owing saplings plants none.
 * On a closed submission turn, eligible foresters with mature demand can be held
 * out of new dirt-pit work until the next felling appointment.
 * A live original can reuse its all-log protection check while its plan and planting ledger
 * are unchanged. Poll cancellation, terminal results, suspension and shutdown release that proof. */
public final class VillagerForestWorkCoordinator {
    static final int MIN_STANDING_TREES = 4;
    static final long IDLE_RETRY_TICKS = 600L;
    /** Blocks around a tree's base whose chunks must be loaded before its felling is asked: a hand's reach and a step. */
    static final int STAND_MARGIN = 6;
    private final VillagerTreeSurvey survey;
    private final VillagerTreeFellingTasks tasks;
    private final VillagerTreeFellingEvidence evidence;
    private final VillagerTreeFelling felling;
    private final VillagerTreeReplantSteps steps;
    private final VillagerTreeReplanting planting;
    private final VillagerTreePlantReads plantReads;
    private final Function<VillagerTreeFellingIntent, VillagerTreeReplantPolicy.Decision> scope;
    private VillagerForestSurveySchedule phases;
    private final VillagerForestGoods goods;
    private final VillagerForestSeeds seeds;
    private final VillagerTreeReplantStand replantStand;
    private final VillagerTreeApproach approach;
    private final VillagerBushOpening bushes;
    private final VillagerTreeDeferrals deferrals = new VillagerTreeDeferrals();
    private final VillagerTreeReplantReasons replantReasons;
    /** The last refusal of a walk each forester was told, so it is said once per change. */
    private final Map<ActorId, String> walkRefusals = new HashMap<>();
    private final Function<String, List<VillagerTree>> hints;
    private final Function<String, List<GroundColumnFact>> ground;
    private final Predicate<VillagerResidentView> logsFull;
    private final Consumer<ActorId> claim;
    private final Logger logger;
    private final VillagerTreeRules rules;
    private final BiPredicate<VillagerResidentView, VillagerResidentCapture> standIn;
    private final Supplier<Instant> clock;
    private final Map<ActorId, Long> retry = new HashMap<>();
    private final Map<String, AdmissionRead> lastAdmission = new HashMap<>();
    private boolean admissionOpen;
    private final Set<ActorId> active = new HashSet<>(), allowed = new HashSet<>();
    private final Map<UUID, VillagerTreeRules.Clear> clearCuts = new HashMap<>();
    private final Set<UUID> releasedCuts = new HashSet<>();
    private final Set<WorldActionRequestId> announcedPlants = new HashSet<>();
    private final Map<String, List<VillagerTree>> oldStumps;
    private BiFunction<String, Long, Optional<VillagerLogWaits.Demand>> orders = (v, t) -> Optional.empty();
    private Predicate<String> woodsRead = v -> false;
    private ToIntFunction<String> reach = v -> VillagerSavedTrees.RADIUS_BLOCKS;
    private Consumer<String> widerWoods = village -> {};
    private BiPredicate<String, WorldActionReceipt> planted = (v, receipt) -> false;

    VillagerForestWorkCoordinator(
        EpicAiCoreApi core, VillagerDatabase database, VillagerVillageFeatureCatalog catalog,
        Function<String, List<VillagerTree>> hints, Function<String, List<GroundColumnFact>> ground,
        Predicate<VillagerResidentView> logsFull, Consumer<ActorId> claim, Logger logger,
        VillagerTreeRules rules, BiPredicate<VillagerResidentView, VillagerResidentCapture> standIn,
        Function<VillagerTreeFellingIntent, VillagerTreeReplantPolicy.Decision> scope, Supplier<Instant> clock
    ) {
        this.hints = hints;
        this.ground = ground;
        this.logsFull = logsFull;
        this.claim = claim;
        this.logger = logger;
        this.rules = rules;
        this.standIn = standIn;
        this.clock = clock;
        this.scope = scope;
        this.survey = new VillagerTreeSurvey(core.survey());
        this.tasks = new VillagerTreeFellingTasks(database);
        this.evidence = new VillagerTreeFellingEvidence(this.tasks);
        var tools = new VillagerWorkTools(core.inventory());
        this.felling = new VillagerTreeFelling(this.tasks, this.evidence, core.worldActions().trees(),
            core.actors()::snapshot, id -> tools.holdTool(id, VillagerWorkTool.AXE::matches), logger::info);
        this.steps = new VillagerTreeReplantSteps(database, this.tasks);
        if (this.steps.orphans() > 0) {
            logger.info("Replanting passes over " + this.steps.orphans() + " saved denial(s) or step(s) whose felling is no longer on record.");
        }
        if (!this.steps.readable()) {
            logger.warning("The replanting records cannot be read; no forester replants until they can.");
        }
        this.approach = new VillagerTreeApproach(core.navigation());
        this.bushes = new VillagerBushOpening(core.worldActions(), clock, logger);
        // A forester walking to a far root has Core's one route: a planting step asked meanwhile would only be refused.
        this.planting = new VillagerTreeReplanting(this.tasks, this.steps, core.worldActions(), core.inventory(),
            this.evidence, v -> this.allowed.contains(v.actorId()) && !this.approach.walking(v.actorId()), clock,
            core.actors()::snapshot, scope);
        this.plantReads = new VillagerTreePlantReads(core.survey());
        this.goods = new VillagerForestGoods(core.inventory(), catalog, logger);
        this.seeds = new VillagerForestSeeds(core.worldActions().trees(), core.inventory(), logger);
        this.replantStand = new VillagerTreeReplantStand(core.navigation());
        this.replantReasons = new VillagerTreeReplantReasons(logger);
        this.deferrals.restore(this.tasks.all(), this.evidence::receipt);
        Map<String, List<VillagerTree>> legacy = Map.of();
        try {
            legacy = new VillagerStumpStore(database).load();
        } catch (java.io.IOException unavailable) {
            logger.warning("Old stump evidence unavailable; no inferred felling completion or planting.");
        }
        this.oldStumps = legacy;
    }

    public void observe(String village, World world, Location center, long tick) {
        this.survey.observe(village, world.getUID(), world.getKey().toString(),
            this.ground.apply(village), this.hints.apply(village), tick);
    }

    /** Registers product-only log waits. Each such wait accepts any forester tree species. */
    public void logOrders(BiFunction<String, Long, Optional<String>> orders) {
        Objects.requireNonNull(orders);
        logDemands((village, tick) -> orders.apply(village, tick).map(target -> new VillagerLogWaits.Demand(target, List.of())));
    }

    /** Registers server-thread reads of the crafter's product and exact outstanding log wishes. */
    void logDemands(BiFunction<String, Long, Optional<VillagerLogWaits.Demand>> orders) {
        this.orders = Objects.requireNonNull(orders);
    }

    public void woodsRead(Predicate<String> read) {
        this.woodsRead = Objects.requireNonNull(read);
    }

    public void treeReach(ToIntFunction<String> reach) {
        this.reach = Objects.requireNonNull(reach);
    }

    /** Connects unmet wood bills to the host's bounded saved-woods survey. */
    /** @param waiting whether a resident waits on a block read, before which the tree survey and replant checks send no page */
    void yieldSurveyReads(java.util.function.BooleanSupplier waiting) {
        this.survey.yieldReads(waiting);
        this.plantReads.yieldReads(waiting);
    }

    void widerWoods(Consumer<String> request) {
        this.widerWoods = Objects.requireNonNull(request);
    }

    /** Optional server-thread fixture view of the exact replant decision and current actor feet. */
    private java.util.function.BiConsumer<VillagerResidentView, VillagerTreeReplanting.Progress> replantObservation =
        (view, result) -> {};

    void onReplantObservation(java.util.function.BiConsumer<VillagerResidentView, VillagerTreeReplanting.Progress> observer) {
        replantObservation = Objects.requireNonNull(observer);
    }

    void onSeedCollected(java.util.function.BiConsumer<UUID, ai.epic.core.api.inventory.PickupReceipt> observer) {
        this.seeds.onCollected(observer);
    }

    void onPlanted(BiPredicate<String, WorldActionReceipt> planted) {
        this.planted = Objects.requireNonNull(planted);
    }

    public int rootCandidates(String village) {
        return this.survey.candidates(village).size();
    }

    /** Whether {@link #rootCandidates} is a count yet: the village's woods are read and its trees were looked at
     * ({@link VillagerTreeSurvey#surveyed}). Before that zero means "not read", which relief by trader must not take for
     * "no tree to fell" ({@link VillagerReliefFacts}). */
    public boolean treesSurveyed(String village) {
        return this.woodsRead.test(village) && this.survey.surveyed(village);
    }

    /** Gives the private fixture the observed root groups before policy screening. */
    String proofRootGroups(String village) {
        return this.survey.candidates(village).stream().map(candidate -> {
            var root = candidate.root();
            var cells = root.bases().stream().sorted(VillagerTreeBaseSurvey.ORDER)
                .map(cell -> cell.x() + "/" + cell.y() + "/" + cell.z()).collect(java.util.stream.Collectors.joining("+"));
            return root.log() + "/" + root.shape() + "/" + cells;
        }).sorted().collect(java.util.stream.Collectors.joining(","));
    }

    /** Read-only evidence of the most recent production admission decision for a village. */
    private record AdmissionRead(long tick, ActorId actor, String reason) {}

    private String admissionOutcome(VillagerTreeFellingIntent intent, VillagerTreeFelling.Progress progress) {
        return " base=" + intent.base().x() + "/" + intent.base().y() + "/" + intent.base().z()
            + " species=" + intent.selected().log() + " request=" + intent.request().requestId().value()
            + " result=" + progress.code();
    }

    public String treesLine(String village, Location center) {
        var checked = this.lastAdmission.get(village);
        return "tree root candidates=" + rootCandidates(village) + " woods_read=" + this.woodsRead.test(village)
            + " reach=" + this.reach.applyAsInt(village) + "; native root/provenance/reach verification required"
            + "; submit_open=" + this.admissionOpen
            + "; last_choice=" + (checked == null ? "none" : checked.reason() + " actor=" + checked.actor() + " tick=" + checked.tick())
            + "; legacy_unclassified_stumps=" + this.oldStumps.getOrDefault(village, List.of()).size();
    }

    public void retainVillages(Set<String> villages) {
        this.survey.retain(villages);
        this.lastAdmission.keySet().retainAll(villages);
    }

    void phaseSurveys(VillagerSurveySchedule.Later later, LongSupplier ticks, Predicate<World> current) {
        suspendSurveys();
        phases = new VillagerForestSurveySchedule(later, ticks, current, survey, scope, plantReads::prepare);
    }

    void suspendSurveys() {
        clearCuts.clear();
        if (phases != null) {
            phases.suspend();
            plantReads.stop();
        }
    }

    public ForestSummary tick(long tick, VillagerResidentCapture capture, Set<ActorId> busy,
                              Set<ActorId> suspended, boolean submit, Set<String> alarms, Set<ActorId> edge) {
        this.survey.woodRanks(village -> this.orders.apply(village, tick)
            .filter(demand -> !demand.materials().isEmpty())
            .map(VillagerLogWaits.Demand::speciesRanks).orElseGet(Map::of));
        if (this.phases == null) this.survey.tick(tick);
        else this.phases.begin(tick, capture);
        this.tasks.retryMetadataOnly();
        this.steps.retryMetadataOnly();
        this.allowed.clear();
        if (capture.complete()) {
            capture.residents().stream().filter(view -> available(view, busy, suspended, alarms, edge))
                .forEach(view -> this.allowed.add(view.actorId()));
        }
        this.active.clear();
        this.deferrals.begin(tick, this.clock.get());
        followWalks(tick, capture);
        followOpenings(tick);
        int completed = 0;
        for (var task : this.tasks.all()) {
            if (task.state() != VillagerTreeFellingTasks.State.CLOSED_UNSUBMITTED
                && task.state() != VillagerTreeFellingTasks.State.NO_MUTATION) {
                completed += advance(task, tick, capture, alarms, edge);
            }
        }
        this.admissionOpen = submit && capture.complete() && this.tasks.readable();
        int started = this.admissionOpen ? admit(tick, capture) : 0;
        if (this.phases != null) this.phases.schedule(tick, capture);
        this.replantReasons.say();
        return new ForestSummary(this.active.size(), started, completed);
    }

    /** Leaves an eligible forester out of new dirt-pit work when only the shared submission turn held felling. */
    Set<ActorId> deferredDirtPitWorkers(long tick, VillagerResidentCapture capture) {
        if (this.admissionOpen || !this.tasks.readable() || this.allowed.isEmpty()) return Set.of();
        return capture.residents().stream()
            .filter(view -> VillagerRolePolicyCatalog.isForesterRole(view.professionId()))
            .filter(view -> canTry(view, tick))
            .filter(view -> this.orders.apply(view.villageKey(), tick).isPresent() && !this.logsFull.test(view))
            .map(VillagerResidentView::actorId)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private boolean canTry(VillagerResidentView view, long tick) {
        return this.allowed.contains(view.actorId()) && !this.active.contains(view.actorId())
            && tick >= this.retry.getOrDefault(view.actorId(), 0L)
            && !this.tasks.hasUnsettledRoot(view, this.releasedCuts);
    }

    private boolean available(VillagerResidentView view, Set<ActorId> busy, Set<ActorId> suspended,
                              Set<String> alarms, Set<ActorId> edge) {
        return view.snapshot().bindingAvailable() && VillagerResidentDirectory.providerEntityId(view.snapshot()).isPresent()
            && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && !alarms.contains(view.villageKey())
            && !edge.contains(view.actorId()) && !suspended.contains(view.actorId()) && !busy.contains(view.actorId());
    }

    private int advance(VillagerTreeFellingTasks.Entry task, long tick, VillagerResidentCapture capture,
                        Set<String> alarms, Set<ActorId> edge) {
        var intent = task.intent();
        var view = capture.byActor(intent.actor()).orElse(null);
        boolean own = view != null && intent.sameOwnerBody(view);
        int completed = 0;
        if (!this.releasedCuts.contains(intent.task())) {
            var previous = this.clearCuts.remove(intent.task());
            boolean stop = !own || !this.allowed.contains(intent.actor());
            var progress = this.felling.poll(intent.task(), stop, () -> protectedIntentStillFree(intent, previous));
            this.deferPhysicalRefusal(intent, progress, tick);
            if (!progress.driving()) this.clearCuts.remove(intent.task());
            if (progress.driving()) { this.active.add(intent.actor()); }
            if (progress.originalAbsent()) {
                this.releasedCuts.add(intent.task());
                this.logger.info("Tree felling " + intent.task() + " original " + task.expectedId().value()
                    + " absent in Core; original tree remains reserved, worker may fell a different tree.");
            }
            if (progress.receipt().filter(receipt -> this.tasks.collectionClosed(intent.task()) || pastDropWindow(receipt)).isPresent()) {
                // Live 2026-11-29 on the test server: every start announced about 180 saved fellings of earlier days as ended and
                // asked Core for each of their drops again (485 pickups refused item_not_found in four seconds). A record
                // already closed, or a receipt read longer ago than Core keeps a drop apart, has nothing left to collect:
                // the felling is settled for this start unsaid, and the record is closed if it was not.
                this.releasedCuts.add(intent.task());
                this.tasks.closeCollection(intent.task());
            } else if (progress.receipt().isPresent()) {
                var receipt = progress.receipt().orElseThrow();
                this.releasedCuts.add(intent.task());
                if (receipt.state() == TreeFellingState.COMPLETED) {
                    completed++;
                    this.deferrals.forget(intent.topology().world(), intent.base());
                    this.seeds.completed(intent, tick);
                    this.survey.invalidate(intent.village(), receipt.cells().stream()
                        .map(TreeFellingCellReceipt::cell).collect(java.util.stream.Collectors.toSet()));
                }
                this.logger.info("Tree felling " + intent.task() + " ended " + receipt.state()
                    + "; exact cells/drops retained, no inventory credit; collection="
                    + (!own ? "original_body_unavailable" : !this.allowed.contains(intent.actor()) ? "worker_unavailable" : "allowed"));
            }
        }
        boolean available = own && this.allowed.contains(intent.actor()) && !this.active.contains(intent.actor());
        if (this.replantStand.poll(intent, tick, available) || this.seeds.poll(intent.task(), tick, available)) {
            this.active.add(intent.actor());
            return completed;
        }
        var retained = this.evidence.receipt(intent.task());
        if (retained.isPresent() && !this.tasks.collectionClosed(intent.task())
            && collect(intent, retained.orElseThrow(), view, own, tick)) {
            this.active.add(intent.actor());
            return completed;
        }
        // Goods may drive a native action. The already verified receipt only admits consideration;
        // replanting independently reads the journal after mutable scope/cell callbacks before driving a step.
        if (retained.filter(VillagerTreeFellingEvidence::completed).isEmpty()) { return completed; }
        var prepared = this.phases == null ? null : this.phases.take(tick, intent);
        final boolean forbiddenBefore = this.steps.denied(intent.task());
        var result = this.planting.tick(intent.task(), view,
            () -> this.plantReads.current(intent, tick, prepared == VillagerTreeReplantPolicy.Decision.ALLOW),
            new VillagerTreeReplanting.Admission(capture.complete(), edge, alarms), prepared);
        if (view != null) replantObservation.accept(view, result);
        this.replantReasons.note(intent, own ? view : null, result, forbiddenBefore);
        if (this.phases != null && (result.code().equals("waiting_for_current_owner_policy")
                || result.code().equals("waiting_for_all_real_usable_seeds")) && this.steps.steps(intent.task()).isEmpty()) {
            this.phases.request(intent, own);
        }
        if (result.driving() || (available && result.code().equals("waiting_for_actor_off_all_root_cells")
            && this.replantStand.leave(intent, view, tick)) || (available && result.code().equals("waiting_for_all_real_usable_seeds")
            && this.seeds.find(intent, tick, result.confirmedPlantReceipts()))) {
            this.active.add(intent.actor());
        }
        for (var step : this.steps.steps(intent.task())) {
            if (step.state() == VillagerTreeReplantSteps.State.COMPLETED
                && !this.announcedPlants.contains(step.request().requestId())
                && this.planted.test(intent.village(), step.receipt().orElseThrow())) {
                this.announcedPlants.add(step.request().requestId());
            }
        }
        return completed;
    }

    /** Keeps intersecting candidate graphs out of ranking under the same rule as durable admission. */
    static Set<VillagerTreeBasePolicy.Key> reservedCandidates(List<VillagerTreeBasePolicy.Candidate> candidates,
                                                              List<VillagerTreeFellingTasks.Entry> entries) {
        final Set<VillagerTreeBasePolicy.Key> reserved = new HashSet<>();
        for (var entry : entries) {
            if (!entry.state().reservesRoot()) continue;
            var intent = entry.intent();
            reserved.add(new VillagerTreeBasePolicy.Key(intent.topology().world(),
                intent.topology().worldKey(), intent.selected()));
            for (var candidate : candidates) {
                if (intent.overlaps(candidate.topology(), candidate.root())) reserved.add(candidate.key());
            }
        }
        return reserved;
    }

    private void deferPhysicalRefusal(VillagerTreeFellingIntent intent, VillagerTreeFelling.Progress progress, long tick) {
        boolean physicalFailure = progress.code().equals("no_interaction_standpoint")
            || progress.code().equals(VillagerTreeFelling.RETAINED_ROOT_REFUSAL);
        if (progress.code().equals(VillagerTreeFelling.UNLOADED_ROOT_CLOSED)
            || (physicalFailure && progress.receipt().filter(receipt -> receipt.state() == TreeFellingState.FAILED
                && receipt.mutationEvidenceComplete() && receipt.cells().isEmpty()).isPresent())) {
            this.deferrals.refuse(intent.topology().world(), intent.base(), intent.topology().logs(), tick);
        }
    }

    private int admit(long tick, VillagerResidentCapture capture) {
        if (this.allowed.isEmpty()) return 0;
        for (var view : capture.residents().stream().sorted(Comparator.comparing(v -> v.actorId().value())).toList()) {
            if (!canTry(view, tick)
                || !(VillagerRolePolicyCatalog.isForesterRole(view.professionId()) || this.standIn.test(view, capture))) {
                continue;
            }
            this.retry.put(view.actorId(), tick + IDLE_RETRY_TICKS);
            var candidates = this.survey.candidates(view.villageKey());
            var reserved = reservedCandidates(candidates, this.tasks.all());
            var demand = this.orders.apply(view.villageKey(), tick);
            var ready = candidates.stream().filter(candidate -> !this.deferrals.waiting(candidate, tick)).toList();
            var screening = " physical_deferred=" + (candidates.size() - ready.size());
            var choice = VillagerTreeBasePolicy.choose(view.world().getUID(), view.world().getKey().toString(), ready,
                (world, key, cell) -> protection(view.villageKey(), world, cell, candidates), reserved,
                view.villageCenter().getX(), view.villageCenter().getY(), view.villageCenter().getZ(),
                view.position() == null ? view.villageCenter().getX() : view.position().getX(),
                view.position() == null ? view.villageCenter().getZ() : view.position().getZ(),
                this.logsFull.test(view), demand);
            this.lastAdmission.put(view.villageKey(), new AdmissionRead(tick, view.actorId(), choice.reason() + choice.screeningReport() + screening));
            if (!"log_cap".equals(choice.reason()) && this.woodsRead.test(view.villageKey())
                    && demand.filter(order -> choice.chosen()
                        .filter(tree -> order.speciesRanks().containsKey(tree.root().log())).isEmpty()).isPresent()) {
                this.widerWoods.accept(view.villageKey());
            }
            if (choice.chosen().isEmpty()) { continue; }
            var selected = choice.chosen().orElseThrow();
            var bill = VillagerTreeBasePolicy.replant(selected.key(), cell -> true);
            var intent = VillagerTreeFellingIntent.plan(UUID.randomUUID(), view, choice, selected.root().first(), bill,
                new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.snapshot().ownerKey(),
                    Set.of(WorldActionKind.BREAK_BLOCK), "villagers/forester-tree", this.clock.get().plusSeconds(300)));
            if (this.tasks.conflicts(intent)) {
                this.lastAdmission.put(view.villageKey(), new AdmissionRead(tick, view.actorId(),
                    choice.reason() + " base=" + intent.base().x() + "/" + intent.base().y() + "/" + intent.base().z()
                        + " species=" + intent.selected().log() + " result=tree_owner_reserved_overlap" + choice.screeningReport() + screening));
                continue;
            }
            if (!groundLoaded(view.world(), intent.base())) {
                // Live 2026-11-29 on the test server: Core refused "base=871,68,617 UNAVAILABLE target_not_loaded" five times and
                // felled that tree later, once the forester happened to stand near; 43 such refusals in two hours.
                // Live 2026-11-30: with the base's own chunk loaded and a neighbour not, 30 of 39 fellings failed at
                // once with no_interaction_standpoint, each a tree 35 or more blocks from its forester.
                if (walkTo(view, intent, tick, choice.reason(), choice.screeningReport() + screening)) return 1;
                continue;
            }
            var leaf = view.position() == null ? Optional.<BlockCoordinate>empty()
                : this.bushes.sealingLeaf(view.world(), intent.base(), view.position().getX(), view.position().getZ());
            if (leaf.isPresent()) {
                // Live 2026-11-30 on the test server: 11 jungle bushes, each a log sealed in leaves, refused Anna's fellings at once.
                this.claim.accept(view.actorId());
                var refused = this.bushes.open(view, intent, leaf.orElseThrow(), tick);
                this.lastAdmission.put(view.villageKey(), new AdmissionRead(tick, view.actorId(), choice.reason() + " base="
                    + intent.base().x() + "/" + intent.base().y() + "/" + intent.base().z() + " result="
                    + refused.map(code -> "bush_leaf_" + code).orElse("opening_bush") + choice.screeningReport() + screening));
                if (refused.isEmpty()) {
                    this.active.add(view.actorId());
                    return 1;
                }
                this.deferrals.refuse(intent.topology().world(), intent.base(), intent.topology().logs(), tick);
                continue;
            }
            this.claim.accept(view.actorId());
            var progress = this.felling.start(intent, view, this.clock.get());
            this.deferPhysicalRefusal(intent, progress, tick);
            this.lastAdmission.put(view.villageKey(), new AdmissionRead(tick, view.actorId(),
                choice.reason() + admissionOutcome(intent, progress) + choice.screeningReport() + screening));
            if (progress.driving()) { this.active.add(view.actorId()); }
            if (this.tasks.get(intent.task()).isPresent()) { return 1; }
        }
        return 0;
    }

    /** Sends the forester toward a chosen root whose ground is not all loaded; its felling is chosen again once it stands there. */
    private boolean walkTo(VillagerResidentView view, VillagerTreeFellingIntent intent, long tick, String reason, String screening) {
        this.claim.accept(view.actorId());
        var walk = this.approach.start(view, intent, tick);
        this.lastAdmission.put(view.villageKey(), new AdmissionRead(tick, view.actorId(),
            reason + " base=" + intent.base().x() + "/" + intent.base().y() + "/" + intent.base().z() + " species=" + intent.selected().log()
                + " result=" + (walk.value().isPresent() ? "walking_to_unloaded_root" : "walk_" + walk.code()) + screening));
        if (walk.value().isEmpty()) {
            if (!walk.code().equals(this.walkRefusals.put(view.actorId(), walk.code()))) {
                this.logger.info("Forester " + view.resident().identityName() + " cannot walk to the tree at " + at(intent.base())
                    + ", whose ground is not loaded: " + walk.code() + ".");
            }
            return false;
        }
        this.walkRefusals.remove(view.actorId());
        this.active.add(view.actorId());
        this.logger.info("Forester " + view.resident().identityName() + " walks to the tree at " + at(intent.base())
            + ", whose ground is not loaded.");
        return true;
    }

    /** Follows each bush leaf break: a running one is forest work, a broken leaf opens the forester's next turn at once,
     * and one that failed makes that tree wait like a refused felling. */
    private void followOpenings(long tick) {
        for (var polled : this.bushes.poll(tick)) {
            var opening = polled.opening();
            switch (polled.end()) {
                case RUNNING -> this.active.add(opening.actor());
                case BROKEN -> this.retry.remove(opening.actor());
                case FAILED -> this.deferrals.refuse(opening.intent().topology().world(), opening.intent().base(),
                    opening.intent().topology().logs(), tick);
            }
        }
    }

    /** Replaces the bush opening's block reader, for tests. */
    void bushReads(VillagerBushOpening.Blocks blocks) { this.bushes.blocks(blocks); }

    /** Follows each walk to a far root: one still running is forest work, an arrival opens the forester's next turn at once,
     * and a failed walk, or an arrival that left the base unloaded, makes that root wait like a refused felling. */
    private void followWalks(long tick, VillagerResidentCapture capture) {
        for (var actor : this.approach.actors()) {
            var view = capture.byActor(actor).orElse(null);
            var end = this.approach.poll(actor, view, this.allowed.contains(actor), tick);
            var walk = end.walk();
            var who = "Forester " + (view == null ? actor.value().toString() : view.resident().identityName());
            if (end.state() == VillagerTreeApproach.State.WALKING) {
                this.active.add(actor);
            } else if (end.state() == VillagerTreeApproach.State.FAILED && view != null
                && groundLoaded(view.world(), walk.base())) {
                // The walk's goal is the trunk's own cell, where no body stands, so Core ends it failed once it has read
                // that column (goal_column_holds_no_stance): the forester is near enough that the tree's ground is
                // loaded, and the felling, which finds its own stand point, is asked as after an arrival (live
                // 2026-11-30 on the test server: all four of Petra's walks ended so, and each tree was then left to wait).
                this.retry.remove(actor);
            } else if (end.state() == VillagerTreeApproach.State.FAILED) {
                this.deferrals.refuse(walk.world(), walk.base(), walk.logs(), tick);
                this.logger.info(who + "'s walk to the tree at " + at(walk.base()) + " ended without success: " + end.code()
                    + "; that tree waits.");
            } else if (end.state() == VillagerTreeApproach.State.ARRIVED && view != null) {
                if (groundLoaded(view.world(), walk.base())) {
                    this.retry.remove(actor);
                } else {
                    this.deferrals.refuse(walk.world(), walk.base(), walk.logs(), tick);
                    this.logger.info(who + " stands by the tree at " + at(walk.base()) + ", whose ground is still not loaded; that tree waits.");
                }
            }
        }
    }

    /**
     * Whether every chunk within {@link #STAND_MARGIN} blocks of the base is loaded: Core seeks the felling's stand
     * point beside the trunk and finds none across a column it cannot read, so a loaded base alone is not enough.
     */
    static boolean groundLoaded(World world, BlockCoordinate base) {
        for (int cx = (base.x() - STAND_MARGIN) >> 4; cx <= (base.x() + STAND_MARGIN) >> 4; cx++) {
            for (int cz = (base.z() - STAND_MARGIN) >> 4; cz <= (base.z() + STAND_MARGIN) >> 4; cz++) {
                if (!world.isChunkLoaded(cx, cz)) return false;
            }
        }
        return true;
    }

    private static String at(BlockCoordinate cell) {
        return cell.x() + "," + cell.y() + "," + cell.z();
    }

    /** Advances one felling's goods, and closes its record once that job has ended. */
    private boolean collect(VillagerTreeFellingIntent intent, TreeFellingReceipt receipt, VillagerResidentView view, boolean own, long tick) {
        boolean collecting = this.goods.tick(intent, receipt, view, own && this.allowed.contains(intent.actor()), tick);
        if (this.goods.finished(intent.task()) && this.tasks.closeCollection(intent.task())) this.goods.forget(intent.task());
        return collecting;
    }

    /** Whether Core read this receipt longer ago than it keeps a tree's drops apart, at twenty ticks a second; a felling
     * that ends now never is. */
    private boolean pastDropWindow(TreeFellingReceipt receipt) {
        return receipt.observedAt().plusMillis(VillagerForestGoods.DROP_WINDOW_TICKS * 50L).isBefore(this.clock.get());
    }

    private boolean protectedIntentStillFree(VillagerTreeFellingIntent intent, VillagerTreeRules.Clear previous) {
        try {
            if (!intent.authorization().expiresAt().isAfter(this.clock.get()) || !this.rules.protectionReadable()) return false;
            var inputs = previous;
            if (!this.rules.stillCurrent(inputs, intent)) {
                inputs = this.rules.inputs(intent);
                var kind = Arrays.stream(VillagerTreeKind.values())
                    .filter(k -> k.log().value().equals(intent.selected().log())).findFirst();
                if (kind.isEmpty()) return false;
                boolean protectedLog = intent.topology().logs().stream().anyMatch(cell -> this.rules.spared(intent.village(),
                    new VillagerTree(intent.topology().world(), cell.x(), cell.y(), cell.z(), kind.orElseThrow(), 1, cell.x(), cell.z())));
                if (protectedLog || (inputs != null && !this.rules.stillCurrent(inputs, intent))) return false;
            }
            if (!intent.authorization().expiresAt().isAfter(this.clock.get())) return false;
            if (inputs != null) this.clearCuts.put(intent.task(), inputs);
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private VillagerTreeBasePolicy.Protection protection(String village, UUID world, BlockCoordinate root,
                                                         List<VillagerTreeBasePolicy.Candidate> all) {
        if (!this.rules.protectionReadable()) { return VillagerTreeBasePolicy.Protection.UNKNOWN; }
        for (var candidate : all) {
            if (!candidate.root().bases().contains(root)) { continue; }
            var kind = Arrays.stream(VillagerTreeKind.values())
                .filter(k -> k.log().value().equals(candidate.root().log())).findFirst();
            if (kind.isEmpty()) { return VillagerTreeBasePolicy.Protection.UNKNOWN; }
            for (var cell : candidate.topology().logs()) {
                if (this.rules.spared(village, new VillagerTree(world, cell.x(), cell.y(), cell.z(),
                    kind.orElseThrow(), 1, cell.x(), cell.z()))) { return VillagerTreeBasePolicy.Protection.PLANNED; }
            }
        }
        return VillagerTreeBasePolicy.Protection.FREE;
    }

    public Set<ActorId> activeActorIds() { return Set.copyOf(this.active); }
    public Set<ActorId> interruptibleActorIds() { return activeActorIds(); }
    public Set<ActorId> carriedActorIds() { return Set.of(); }

    public boolean preempt(ActorId actor, long tick) {
        if (phases != null) phases.preempt(actor);
        boolean driving = false;
        this.allowed.remove(actor);
        for (var task : this.tasks.all()) {
            if (!task.intent().actor().equals(actor)) { continue; }
            this.clearCuts.remove(task.intent().task());
            if (!this.releasedCuts.contains(task.intent().task())) {
                driving |= this.felling.poll(task.intent().task(), true).driving();
            }
            driving |= this.goods.stop(task.intent().task(), tick);
            driving |= this.seeds.poll(task.intent().task(), tick, false);
            driving |= this.replantStand.poll(task.intent(), tick, false);
            driving |= this.planting.stop(task.intent().task()).driving();
        }
        driving |= this.approach.poll(actor, null, false, tick).state() == VillagerTreeApproach.State.WALKING;
        this.bushes.cancel(actor);
        if (driving) { this.active.add(actor); } else { this.active.remove(actor); }
        return !driving;
    }

    public void stop() {
        suspendSurveys();
        this.allowed.clear();
        for (var task : this.tasks.all()) {
            if (!this.releasedCuts.contains(task.intent().task())) { this.felling.poll(task.intent().task(), true); }
            this.goods.stop(task.intent().task(), Long.MAX_VALUE);
            this.seeds.poll(task.intent().task(), Long.MAX_VALUE, false);
            this.replantStand.poll(task.intent(), Long.MAX_VALUE, false);
            this.planting.stop(task.intent().task());
        }
        for (var actor : this.approach.actors()) { this.approach.poll(actor, null, false, Long.MAX_VALUE); }
        this.bushes.stop();
        this.survey.stop();
        this.plantReads.stop();
        this.evidence.clear();
        this.deferrals.clear();
    }

    /**
     * Whether a resident fells trees for its village in a forester's place: no forester lives there and it needs logs.
     * A guard does so off duty (in the question dialog: "Both": in a village with no forester any free
     * resident fells a tree when a need or a repair waits on logs; live on the test server Wallbrook's guard Yara held its open
     * house's door order, waiting on oak logs the village had none of).
     */
    public static boolean needsLogsWithoutForester(VillagerResidentView view, VillagerResidentCapture capture,
                                                  List<VillagerWish> wishes) {
        return !(VillagerRolePolicyCatalog.isGuardRole(view.professionId()) && view.onDuty())
            && capture.residents().stream().noneMatch(v -> v.villageKey().equals(view.villageKey())
                && VillagerRolePolicyCatalog.isForesterRole(v.professionId()))
            && wishes.stream().anyMatch(w -> w.kind() == VillagerWishKind.NEED
                && w.accepted().stream().anyMatch(item -> VillagerTreeBaseSurvey.log(item.value())));
    }

    /**
     * The log needs of a resident's village while it has no forester, which the resident buys from a player at the need
     * factor (in the question dialog: the log trade of "Both" with "Villages and players", at "Existing
     * goods pricing"); its merchant buys the same needs from other villages through {@link VillagerTraderRule#wanted}.
     *
     * @param view the resident a player trades with
     * @param capture the residents now
     * @param wishesOf each resident's current wishes
     * @return every resident's need of its village that logs answer, or none while a forester lives there
     */
    public static List<VillagerWish> villageLogNeeds(VillagerResidentView view, VillagerResidentCapture capture,
                                                     java.util.function.Function<ActorId, List<VillagerWish>> wishesOf) {
        final List<VillagerResidentView> village = capture.residents().stream()
            .filter(v -> v.villageKey().equals(view.villageKey())).toList();
        if (village.stream().anyMatch(v -> VillagerRolePolicyCatalog.isForesterRole(v.professionId()))) {
            return List.of();
        }
        return village.stream().flatMap(v -> wishesOf.apply(v.actorId()).stream())
            .filter(w -> w.kind() == VillagerWishKind.NEED && w.accepted().stream().anyMatch(item -> VillagerTreeBaseSurvey.log(item.value())))
            .toList();
    }

    public record ForestSummary(int activeSessions, int started, int completed) {
        public boolean changed() { return started > 0 || completed > 0; }
    }
}
