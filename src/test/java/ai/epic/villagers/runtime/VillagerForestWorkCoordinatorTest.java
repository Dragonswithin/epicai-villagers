package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.*;
import ai.epic.core.api.world.*;
import ai.epic.villagers.*;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.*;
import java.time.Instant;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises autonomous cuts through Core's test services and the real durable task store.
 * In-flight protection uses the current plan and player-planting ledger on the same original.
 * Restart cases distinguish an absent original from unresolved evidence and preserve its tree.
 * A felling's collection is closed durably and neither collected for nor announced at a later start.
 * {@link VillagerTreeDeferralsTest}, {@link VillagerTreeApproachTest} and {@link VillagerTreeReplantReasonsTest}
 * use this class as their fixture. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerForestWorkCoordinatorTest {
    final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    final VillagerWorldFixture world = new VillagerWorldFixture();
    final VillagerResidentView forester = VillagerResidentViews.view(world, 4, "forester",
        VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    Instant now = Instant.ofEpochSecond(1000);
    final Map<BlockCoordinate, String> blocks = new HashMap<>();
    final List<ActorId> claims = new ArrayList<>();
    final List<VillagerTree> hints = new ArrayList<>();
    VillagerForestWorkCoordinator forests;
    boolean full;
    int scopeReads;
    VillagerTreeRules rules = VillagerTreeRules.UNPROTECTED;
    VillagerTreeReplantPolicy.Decision scope = VillagerTreeReplantPolicy.Decision.UNKNOWN;

    void setup(VillagerDatabase db) {
        core.actors.register(forester.snapshot());
        for (int y = 64; y <= 84; y++) {
            blocks.put(new BlockCoordinate(20, y, 0), "minecraft:acacia_log");
        }
        blocks.put(new BlockCoordinate(20, 63, 0), "minecraft:dirt");
        blocks.put(new BlockCoordinate(21, 80, 0), "minecraft:acacia_log");
        core.survey.blockKeys = c -> new BlockKeyFact(c, GroundReadSource.LIVE,
            Optional.of(blocks.getOrDefault(c, "minecraft:air")));
        hints.clear();
        hints.add(new VillagerTree(world.worldId(), 20, 64, 0, VillagerTreeKind.ACACIA, 21, 20, 0));
        forests = new VillagerForestWorkCoordinator(core.api(), db, new VillagerVillageFeatureCatalog((k,w,x,y,z) -> null),
            v -> List.copyOf(hints),
            v -> List.of(), v -> full, claims::add, Logger.getLogger("forest-test"), rules,
            (v, c) -> VillagerForestWorkCoordinator.needsLogsWithoutForester(v, c, List.of()), i -> { scopeReads++; return scope; }, () -> now);
        forests.logOrders((v, t) -> Optional.of("actual test log order"));
        forests.observe("village-a", world.world(), forester.villageCenter(), 0);
        core.worldActions.trees.admission = request -> {
            assertDoesNotThrow(() -> db.read(c -> {
                try (var statement = c.createStatement(); var rows = statement.executeQuery("SELECT core_id FROM tree_felling_tasks")) {
                    assertTrue(rows.next());
                    assertEquals(request.requestId().value().toString(), rows.getString(1));
                }
                return null;
            }));
            status(request, TreeFellingState.PREPARING);
            return ApiResult.accepted(request.requestId());
        };
    }

    VillagerForestWorkCoordinator.ForestSummary tick(long tick, Set<ActorId> busy, Set<String> alarms, Set<ActorId> edge) {
        return forests.tick(tick, VillagerResidentViews.capture(tick, forester), busy, Set.of(), true, alarms, edge);
    }

    void surveyThenRun() {
        for (long tick = 0; tick < 100; tick++) {
            tick(tick, Set.of(forester.actorId()), Set.of(), Set.of());
        }
        tick(100, Set.of(), Set.of(), Set.of());
    }

    void status(TreeFellingRequest request, TreeFellingState state) {
        core.worldActions.trees.statuses.put(request.requestId(), new TreeFellingStatus(request.requestId(),
            forester.actorId(), state, 0, OptionalInt.empty(), 100, state.name(), now));
    }

    @Test
    void anOffDutyGuardOfAVillageWithNoForesterFellsForTheLogsItNeeds() {
        // "Both": any free resident fells a tree in a village with no forester; live Wallbrook's guard.
        final var world = new ai.epic.villagers.VillagerWorldFixture();
        final var guard = VillagerResidentViews.view(world, 40, "guard", ai.epic.villagers.api.VillagerScheduleKind.STANDARD,
            ai.epic.villagers.api.VillagerDailyPhase.ACTIVE, false);
        final var onDuty = VillagerResidentViews.view(world, 41, "guard", ai.epic.villagers.api.VillagerScheduleKind.STANDARD,
            ai.epic.villagers.api.VillagerDailyPhase.ACTIVE, true);
        final var forester = VillagerResidentViews.view(world, 42, "forester", ai.epic.villagers.api.VillagerScheduleKind.STANDARD,
            ai.epic.villagers.api.VillagerDailyPhase.ACTIVE, false);
        final var logs = List.of(new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
            ai.epic.villagers.api.VillagerWishPurpose.BUILDING, List.of(new ai.epic.core.api.inventory.ItemKey("minecraft:oak_log")),
            2, 0, "a crafter needs oak logs to make minecraft:oak_door"));
        assertTrue(VillagerForestWorkCoordinator.needsLogsWithoutForester(guard, VillagerResidentViews.capture(1L, guard), logs));
        assertFalse(VillagerForestWorkCoordinator.needsLogsWithoutForester(onDuty, VillagerResidentViews.capture(1L, onDuty), logs),
            "a guard on duty keeps guarding");
        assertFalse(VillagerForestWorkCoordinator.needsLogsWithoutForester(guard, VillagerResidentViews.capture(1L, guard, forester), logs),
            "a village with a forester has it fell");

        // the log trade with "Villages and players": a player trading with any resident sells to those needs.
        final var crafter = VillagerResidentViews.view(world, 43, "carpenter", ai.epic.villagers.api.VillagerScheduleKind.STANDARD,
            ai.epic.villagers.api.VillagerDailyPhase.ACTIVE, false);
        final java.util.function.Function<ActorId, List<ai.epic.villagers.api.VillagerWish>> wishes =
            actorId -> actorId.equals(crafter.actorId()) ? logs : List.of();
        assertEquals(logs, VillagerForestWorkCoordinator.villageLogNeeds(guard, VillagerResidentViews.capture(1L, guard, crafter), wishes),
            "the guard buys for the crafter's need");
        assertTrue(VillagerForestWorkCoordinator.villageLogNeeds(guard, VillagerResidentViews.capture(1L, guard, crafter, forester), wishes)
            .isEmpty(), "a village with a forester buys none");
    }

    @Test void aDifferentRootSharingReservedLogsCannotMaskADisjointTree(VillagerDatabase db) {
        setup(db);
        surveyThenRun();
        var original = new VillagerTreeFellingTasks(db).all().getFirst();
        var overlap = new BlockCoordinate(30, 64, 0);
        var disjoint = new BlockCoordinate(5, 64, 0);
        var candidates = List.of(
            surveyedCandidate(overlap, Set.of(overlap, original.intent().base())),
            surveyedCandidate(disjoint, Set.of(disjoint)));
        var reserved = VillagerForestWorkCoordinator.reservedCandidates(candidates, List.of(original));
        assertTrue(reserved.contains(candidates.getFirst().key()));
        assertFalse(reserved.contains(candidates.getLast().key()));
        var selection = VillagerTreeBasePolicy.choose(world.worldId(), world.world().getKey().toString(), candidates,
            (w, k, cell) -> VillagerTreeBasePolicy.Protection.FREE, reserved, 0, 64, 0, 0, 0, false,
            Optional.of(new VillagerLogWaits.Demand("minecraft:oak_fence", List.of())));
        assertEquals(disjoint, selection.chosen().orElseThrow().root().first());
    }

    private VillagerTreeBasePolicy.Candidate surveyedCandidate(BlockCoordinate base, Set<BlockCoordinate> logs) {
        var root = new VillagerTreeBaseSurvey.Root("minecraft:acacia_log", Set.of(base), VillagerTreeBaseSurvey.Shape.SINGLE);
        return new VillagerTreeBasePolicy.Candidate(new VillagerTreeBaseSurvey.Topology(world.worldId(),
            world.world().getKey().toString(), logs, List.of(root), Set.of(), Set.of(), Set.of(), true), root);
    }

    @Test void aClosedTurnKeepsAnEligibleForesterFreeForItsNextMatureDemand(VillagerDatabase db) {
        setup(db);
        for (long tick = 0; tick < 100; tick++) tick(tick, Set.of(forester.actorId()), Set.of(), Set.of());
        var capture = VillagerResidentViews.capture(100, forester);
        forests.tick(100, capture, Set.of(), Set.of(), false, Set.of(), Set.of());
        assertEquals(Set.of(forester.actorId()), forests.deferredDirtPitWorkers(100, capture));
        assertTrue(core.worldActions.trees.submissions.isEmpty());

        tick(101, Set.of(), Set.of(), Set.of());
        assertEquals(1, core.worldActions.trees.submissions.size());
        assertTrue(forests.deferredDirtPitWorkers(101, capture).isEmpty());
    }

    @Test void zeroCellStandpointFailureDefersThatRootAndAdmitsTheAlternate(VillagerDatabase db) {
        assertAlternateAfterPhysicalRefusal(db, "no_interaction_standpoint");
    }

    @Test void zeroCellRetainedRootFailureDefersThatComponentAndAdmitsTheAlternate(VillagerDatabase db) {
        assertAlternateAfterPhysicalRefusal(db, "tree_component_contains_retained_root");
    }

    @Test void unloadedRootWithConfirmedAbsenceDefersThatRootAndAdmitsTheAlternate(VillagerDatabase db) {
        setup(db);
        var trees = core.worldActions.trees;
        var alternate = new BlockCoordinate(12, 64, 0);
        trees.admission = request -> {
            if (!request.base().equals(alternate)) {
                return ApiResult.failure(ApiOutcome.UNAVAILABLE, "target_not_loaded", "base is unloaded");
            }
            status(request, TreeFellingState.PREPARING);
            return ApiResult.accepted(request.requestId());
        };
        trees.statusRead = request -> trees.statuses.containsKey(request)
            ? ApiResult.success(trees.statuses.get(request))
            : ApiResult.failure(ApiOutcome.NOT_FOUND, "tree_felling_not_found", "exact original absent");
        surveyThenRun();
        assertEquals(1, trees.submissions.size());
        assertNotEquals(alternate, trees.submissions.getFirst().base());

        blocks.put(alternate, "minecraft:oak_log");
        blocks.put(new BlockCoordinate(12, 63, 0), "minecraft:dirt");
        hints.add(new VillagerTree(world.worldId(), 12, 64, 0, VillagerTreeKind.OAK, 1, 12, 0));
        forests.observe("village-a", world.world(), forester.villageCenter(), 101);
        for (long tick = 101; tick <= 700; tick++) tick(tick, Set.of(), Set.of(), Set.of());

        assertEquals(2, trees.submissions.size());
        assertEquals(alternate, trees.submissions.getLast().base());
    }

    @Test void aTreeWhoseBaseChunkIsLoadedButANeighbourIsNotIsWalkedToFirst(VillagerDatabase db) {
        // The tree at 20,64,0 stands in chunk 1,0; its stand points six blocks north reach into chunk 1,-1.
        world.unloadedChunks.add("1,-1");
        setup(db);
        surveyThenRun();
        assertTrue(core.worldActions.trees.submissions.isEmpty());
        assertEquals(1, core.navigation.submissions.size());
        assertEquals(20.5, core.navigation.submissions.getFirst().target().x());
    }

    @Test void groundIsLoadedOnlyWhenEveryChunkWithinTheStandMarginIs() {
        var base = new BlockCoordinate(20, 64, 0);
        assertTrue(VillagerForestWorkCoordinator.groundLoaded(world.world(), base));
        world.unloadedChunks.add("0,0");
        assertFalse(VillagerForestWorkCoordinator.groundLoaded(world.world(), base));
        world.unloadedChunks.clear();
        world.unloadedChunks.add("2,0");
        assertTrue(VillagerForestWorkCoordinator.groundLoaded(world.world(), base));
    }

    private void assertAlternateAfterPhysicalRefusal(VillagerDatabase db, String detail) {
        setup(db);
        surveyThenRun();
        var trees = core.worldActions.trees;
        var first = trees.submissions.getFirst();
        trees.statuses.put(first.requestId(), new TreeFellingStatus(first.requestId(), first.actorId(),
            TreeFellingState.FAILED, 0, OptionalInt.empty(), 0, detail, now));
        trees.receipts.put(first.requestId(), new TreeFellingReceipt(first, first.requestId(),
            forester.snapshot().providerKey(), "a".repeat(64), "", TreeFellingState.FAILED,
            OptionalInt.empty(), List.of(), true, now));
        var alternate = new BlockCoordinate(12, 64, 0);
        blocks.put(alternate, "minecraft:oak_log");
        blocks.put(new BlockCoordinate(12, 63, 0), "minecraft:dirt");
        hints.add(new VillagerTree(world.worldId(), 12, 64, 0, VillagerTreeKind.OAK, 1, 12, 0));
        forests.observe("village-a", world.world(), forester.villageCenter(), 101);
        trees.admission = request -> {
            status(request, TreeFellingState.PREPARING);
            return ApiResult.accepted(request.requestId());
        };
        for (long tick = 101; tick <= 700; tick++) tick(tick, Set.of(), Set.of(), Set.of());

        assertEquals(2, trees.submissions.size());
        assertEquals(alternate, trees.submissions.getLast().base());
    }

    @Test void tallBranchedTreePersistsFullIntentThenLetsCoreApproachAndFell(VillagerDatabase db) {
        setup(db);
        surveyThenRun();
        assertEquals(1, core.worldActions.trees.submissions.size());
        var request = core.worldActions.trees.submissions.getFirst();
        assertEquals(new BlockCoordinate(20, 64, 0), request.base());
        assertEquals(Set.of(request.base()), request.rootAliases());
        assertEquals("minecraft:acacia_log", request.expectedBlockKey());
        assertTrue(forests.activeActorIds().contains(forester.actorId()));
        assertEquals(List.of(forester.actorId()), claims);
        assertTrue(core.navigation.submissions.isEmpty(), "Core owns base approach and dig progress");
        assertTrue(core.worldActions.submissions.isEmpty(), "no top-down legacy break loop");
        tick(101, Set.of(), Set.of(), Set.of());
        assertEquals(1, core.worldActions.trees.submissions.size());
    }

    @Test void treesCountAsSurveyedOnlyOnceTheWoodsAreReadAndATreeReadingIsPublished(VillagerDatabase db) {
        // Live 2026-11-29 on the test server: relief by trader took a village's zero trees before its first tree page for "no tree".
        setup(db);
        assertEquals(0, forests.rootCandidates("village-a"));
        forests.woodsRead(village -> true);
        assertFalse(forests.treesSurveyed("village-a"), "its hinted tree waits to be read");
        for (long tick = 0; tick < 100; tick++) {
            tick(tick, Set.of(forester.actorId()), Set.of(), Set.of());
        }
        assertEquals(1, forests.rootCandidates("village-a"));
        assertTrue(forests.treesSurveyed("village-a"));
        forests.woodsRead(village -> false);
        assertFalse(forests.treesSurveyed("village-a"), "a village whose woods are not read has no count either");
    }

    @Test void onlyConfirmedAbsentOriginalReleasesForesterForADisjointTreeAfterRestart(VillagerDatabase db) throws Exception {
        setup(db);
        surveyThenRun();
        var trees = core.worldActions.trees;
        var original = trees.submissions.getFirst();
        forests.stop();

        now = now.plusSeconds(301);
        setup(db);
        var other = new BlockCoordinate(12, 64, 0);
        blocks.put(other, "minecraft:oak_log");
        blocks.put(new BlockCoordinate(12, 63, 0), "minecraft:dirt");
        hints.add(new VillagerTree(world.worldId(), 12, 64, 0, VillagerTreeKind.OAK, 1, 12, 0));
        forests.observe("village-a", world.world(), forester.villageCenter(), 0);
        trees.admission = request -> {
            status(request, TreeFellingState.PREPARING);
            return ApiResult.accepted(request.requestId());
        };
        // Expired authority stops only the original request. A pending read or draining root still owns the actor.
        trees.cancellation = id -> ApiResult.failure(ApiOutcome.UNAVAILABLE, "tree_evidence_pending", "exact read pending");
        surveyThenRun();
        assertEquals(2, forests.rootCandidates("village-a"));
        assertEquals(List.of(original), trees.submissions);
        trees.cancellation = null;
        status(original, TreeFellingState.STOPPING);
        tick(101, Set.of(), Set.of(), Set.of());
        assertEquals(List.of(original), trees.submissions);

        trees.statuses.remove(original.requestId());
        var result = tick(102, Set.of(), Set.of(), Set.of());
        assertEquals(1, result.started());
        assertEquals(0, result.completed());
        assertEquals(2, trees.submissions.size());
        var next = trees.submissions.getLast();
        assertEquals(forester.actorId(), next.actorId());
        assertEquals(other, next.base());
        assertNotEquals(original.requestId(), next.requestId());
        assertTrue(core.inventory.pickups.isEmpty());
        assertTrue(core.worldActions.submissions.isEmpty());
        db.read(connection -> {
            try (var select = connection.prepareStatement("SELECT state, (SELECT COUNT(*) FROM tree_felling_evidence e"
                + " WHERE e.task_id=t.task_id) FROM tree_felling_tasks t WHERE core_id=?")) {
                select.setString(1, original.requestId().value().toString());
                try (var row = select.executeQuery()) {
                    assertTrue(row.next());
                    assertEquals("REVIEW_REQUIRED", row.getString(1));
                    assertEquals(0, row.getInt(2));
                    assertFalse(row.next());
                }
            }
            return null;
        });
    }

    @Test void intermediateTopologyPagesPublishOnTheSameDutyAndOnlyTheForesterCanStartTheCut(VillagerDatabase db) {
        setup(db);
        var oldSurvey = new FakeSurvey();
        oldSurvey.blockKeys = core.survey.blockKeys;
        var original = new VillagerTreeSurvey(oldSurvey);
        original.observe("village-a", world.worldId(), world.world().getKey().toString(), List.of(), hints, 0);
        long[] nowTick = {0};
        var callbacks = new TreeMap<Long,Runnable>();
        forests.phaseSurveys((delay, task) -> {
            long at = nowTick[0] + delay;
            assertNull(callbacks.put(at, task));
            return () -> callbacks.remove(at, task);
        }, () -> nowTick[0], w -> w == world.world());
        int shifted = 0;
        int onDuty = 0;
        long host = 0;
        for (; host < 1000; host += 10) {
            nowTick[0] = host;
            original.tick(host);
            int before = core.survey.blockRequests.size();
            tick(host, Set.of(forester.actorId()), Set.of(), Set.of());
            onDuty += core.survey.blockRequests.size() - before;
            int visible = forests.rootCandidates("village-a");
            assertEquals(original.candidates("village-a").size(), visible);
            if (visible > 0) break;
            nowTick[0] = host + 5;
            var prepare = callbacks.remove(nowTick[0]);
            assertNotNull(prepare);
            before = core.survey.blockRequests.size();
            prepare.run();
            shifted += core.survey.blockRequests.size() - before;
            assertEquals(visible, forests.rootCandidates("village-a"), "completed pages stay private until the due duty");
            assertTrue(claims.isEmpty());
        }
        assertTrue(host < 1000);
        assertEquals(oldSurvey.blockRequests.stream().map(BlockKeyReadRequest::cells).toList(),
            core.survey.blockRequests.stream().map(BlockKeyReadRequest::cells).toList());
        assertEquals(1, onDuty, "only the unprepared startup page");
        assertTrue(shifted > 1);
        nowTick[0] = host + 10;
        tick(nowTick[0], Set.of(), Set.of(), Set.of());
        assertEquals(List.of(forester.actorId()), claims);
        var cut = core.worldActions.trees.submissions.getFirst();
        assertEquals(forester.actorId(), cut.actorId());
        assertEquals(original.candidates("village-a").getFirst().root().first(), cut.base());
        assertEquals(1, core.worldActions.trees.submissions.size());
        System.out.printf("Topology native pages on original due ticks %d; changed due %d, intermediate %d%n",
            oldSurvey.blockRequests.size(), onDuty, shifted);
    }

    @Test void idleBillsRotateAcrossFourBoundedSurveysAndMissedOrCancelledSlotsRetainNormalAdmission() {
        long[] tick = {0};
        var calls = new TreeMap<Long,List<UUID>>();
        var callbacks = new TreeMap<Long,Runnable>();
        var measuredSoil = new ArrayList<UUID>();
        boolean[] current = {true};
        var phases = new VillagerForestSurveySchedule((delay, run) -> {
            long at = tick[0] + delay;
            assertNull(callbacks.put(at, run));
            return () -> callbacks.remove(at, run);
        }, () -> tick[0], w -> current[0] && w == world.world(), new VillagerTreeSurvey(core.survey), intent -> {
            calls.computeIfAbsent(tick[0], unused -> new ArrayList<>()).add(intent.task());
            return VillagerTreeReplantPolicy.Decision.ALLOW;
        }, (intent, due) -> {
            assertEquals(0, due % 10);
            measuredSoil.add(intent.task());
        });
        var intents = new ArrayList<VillagerTreeFellingIntent>();
        for (int x = 20; x < 40; x++) {
            var cell = new BlockCoordinate(x, 64, 0);
            var root = new VillagerTreeBaseSurvey.Root("minecraft:oak_log", Set.of(cell), VillagerTreeBaseSurvey.Shape.SINGLE);
            var tree = new VillagerTreeBaseSurvey.Topology(world.worldId(), world.world().getKey().toString(), Set.of(cell),
                List.of(root), Set.of(), Set.of(), Set.of(), true);
            var candidate = new VillagerTreeBasePolicy.Candidate(tree, root);
            var choice = new VillagerTreeBasePolicy.Choice(Optional.of(candidate), Set.of(), Set.of(), "original root", true);
            intents.add(VillagerTreeFellingIntent.plan(UUID.randomUUID(), forester, choice, cell,
                VillagerTreeBasePolicy.replant(candidate.key(), pos -> true),
                new WorldActionAuthorization(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY,
                    forester.snapshot().ownerKey(), Set.of(WorldActionKind.BREAK_BLOCK), "forester", now.plusSeconds(60))));
        }
        var capture = VillagerResidentViews.capture(0, forester);
        var served = new HashSet<UUID>();
        phases.begin(0, capture);
        for (long host : List.of(0L,10L)) {
            intents.forEach(intent -> phases.request(intent, true));
            phases.schedule(host, capture);
            for (int offset : List.of(2,4,6,8)) {
                tick[0] = host + offset;
                callbacks.remove(tick[0]).run();
                assertEquals(4, calls.get(tick[0]).size());
            }
            tick[0] = host + 10;
            phases.begin(tick[0], capture);
            int hostFallbacks = 0;
            for (var intent : intents) {
                if (phases.take(tick[0], intent) == null) hostFallbacks++;
                else served.add(intent.task());
                assertNull(phases.take(tick[0], intent));
            }
            assertEquals(4, hostFallbacks, "every remaining original still takes the ordinary synchronous read");
        }
        assertEquals(20, served.size());
        assertEquals(32, measuredSoil.size());
        intents.forEach(intent -> phases.request(intent, true));
        phases.schedule(20, capture);
        phases.preempt(forester.actorId());
        tick[0] = 22;
        callbacks.remove(22L).run();
        assertEquals(32, measuredSoil.size());
        var stale = callbacks.get(24L);
        phases.suspend();
        tick[0] = 24;
        stale.run();
        assertTrue(callbacks.isEmpty());
        assertEquals(32, measuredSoil.size());
        tick[0] = 30;
        phases.begin(30, capture);
        phases.request(intents.getFirst(), true);
        phases.schedule(30, capture);
        current[0] = false;
        tick[0] = 32;
        callbacks.remove(32L).run();
        current[0] = true;
        tick[0] = 40;
        phases.begin(40, capture);
        assertNull(phases.take(40, intents.getFirst()), "world no longer current at its scheduled read");
    }

    @Test void currentBusyAlarmEdgeAndLogCapVetoNativeAdmission(VillagerDatabase db) {
        setup(db);
        for (int tick = 0; tick < 100; tick++) {
            tick(tick, Set.of(forester.actorId()), Set.of(), Set.of());
        }
        tick(100, Set.of(), Set.of("village-a"), Set.of());
        tick(101, Set.of(), Set.of(), Set.of(forester.actorId()));
        full = true;
        tick(102, Set.of(), Set.of(), Set.of());
        assertTrue(core.worldActions.trees.submissions.isEmpty());
        full = false;
        tick(702, Set.of(), Set.of(), Set.of());
        assertEquals(1, core.worldActions.trees.submissions.size());
    }

    @Test void plannedBranchProtectsTheWholeCandidateNotJustTheBase(VillagerDatabase db) {
        rules = new VillagerTreeRules((v, t) -> t.x() == 21 && t.baseY() == 80);
        setup(db);
        surveyThenRun();
        assertTrue(core.worldActions.trees.submissions.isEmpty());
    }

    @Test void edgePreemptionCancelsOnlyOriginalRootAndWaitsForStopping(VillagerDatabase db) {
        setup(db);
        surveyThenRun();
        var request = core.worldActions.trees.submissions.getFirst();
        status(request, TreeFellingState.STOPPING);
        tick(101, Set.of(), Set.of(), Set.of(forester.actorId()));
        assertEquals(List.of(request.requestId()), core.worldActions.trees.cancellations);
        assertTrue(forests.activeActorIds().contains(forester.actorId()));
        assertFalse(forests.preempt(forester.actorId(), 102));
        assertEquals(1, core.worldActions.trees.submissions.size());
    }

    void completeOriginalCut() {
        completeOriginalCut(List.of());
    }

    private void completeOriginalCut(List<TreeFellingCellReceipt.Drop> drops) {
        completeCut(core.worldActions.trees.submissions.getFirst(), drops);
    }

    /** Ends a felling of the acacia as Core does, every cell committed, each with the given native drops. */
    void completeCut(TreeFellingRequest request, List<TreeFellingCellReceipt.Drop> drops) {
        var tool = new TreeFellingCellReceipt.Tool("actual-empty-hand", 2, Optional.empty());
        var outcome = new TreeFellingCellReceipt.Outcome(TreeFellingCellReceipt.State.COMMITTED,
            Optional.of("minecraft:air"), tool, Optional.of(tool),
            Optional.of(new TreeFellingCellReceipt.NativeBreak(true, Optional.of(true), drops, true, "native")),
            true, true, "committed");
        var cells = blocks.entrySet().stream().filter(e -> e.getValue().equals("minecraft:acacia_log"))
            .map(Map.Entry::getKey).sorted(VillagerTreeBaseSurvey.ORDER).toList();
        var receipts = new ArrayList<TreeFellingCellReceipt>();
        for (int i = 0; i < cells.size(); i++) {
            receipts.add(new TreeFellingCellReceipt(i, cells.get(i), "minecraft:acacia_log[axis=y]", Optional.of(outcome)));
        }
        core.worldActions.trees.receipts.put(request.requestId(), new TreeFellingReceipt(request, request.requestId(),
            ActorProviderKey.paperMannequin(ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(forester.snapshot()).orElseThrow()),
            "a".repeat(64), "b".repeat(64), TreeFellingState.COMPLETED,
            OptionalInt.of(receipts.size()), receipts, true, now));
        status(request, TreeFellingState.COMPLETED);
    }

    /** Runs free passes at the host's ten-tick period. */
    void run(long from, long to) {
        for (long tick = from; tick <= to; tick += 10) tick(tick, Set.of(), Set.of(), Set.of());
    }

    /** Collects what the coordinator logs from here on; the test that asks removes the handler. */
    java.util.logging.Handler said(List<String> lines) {
        var handler = new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord record) { lines.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        };
        Logger.getLogger("forest-test").addHandler(handler);
        return handler;
    }

    private ai.epic.core.api.inventory.ItemStackSnapshot acaciaLog() {
        return new ai.epic.core.api.inventory.ItemStackSnapshot(new ai.epic.core.api.inventory.ItemKey("minecraft:acacia_log"), 1, 64,
            OptionalInt.empty(), OptionalInt.empty(), false, Map.of(), true, Optional.empty(), Optional.empty(), Map.of());
    }

    private int closedCollections(VillagerDatabase db) {
        return assertDoesNotThrow(() -> db.read(c -> {
            try (var statement = c.createStatement();
                var rows = statement.executeQuery("SELECT COUNT(*) FROM tree_felling_tasks WHERE collection_closed=1")) {
                rows.next();
                return rows.getInt(1);
            }
        }));
    }

    @Test void aSecondStartAsksAndSaysNothingForARecordWhoseCollectionIsClosed(VillagerDatabase db) {
        var lines = new ArrayList<String>();
        var handler = said(lines);
        try {
            setup(db);
            surveyThenRun();
            // The drop is gone from the ground, as every drop of an earlier day is: Core answers item_not_found.
            completeOriginalCut(List.of(new TreeFellingCellReceipt.Drop(UUID.randomUUID(), TreeFellingCellReceipt.Added.ADDED, Optional.of(acaciaLog()))));
            assertEquals(1, tick(101, Set.of(), Set.of(), Set.of()).completed());
            int asked = core.inventory.pickupsAsked;
            assertTrue(asked > 0, "the felling's own start asks for its drops");
            assertEquals(1, lines.stream().filter(line -> line.contains(" ended COMPLETED")).count());
            assertEquals(1, closedCollections(db), "the ended collection is closed on the record, which stays");
            forests.stop();

            // Live 2026-11-29 on the test server: 485 refused pickups and about 180 "ended" lines in the first seconds after every start.
            setup(db);
            int completedAgain = 0;
            for (long tick = 0; tick <= 300; tick += 10) {
                completedAgain += forests.tick(tick, VillagerResidentViews.capture(tick, forester), Set.of(), Set.of(), false, Set.of(), Set.of()).completed();
            }
            assertEquals(asked, core.inventory.pickupsAsked, "no drop of a closed record is asked for again");
            assertEquals(1, lines.stream().filter(line -> line.contains(" ended COMPLETED")).count(), "nor is its end announced again");
            assertEquals(0, completedAgain);
            assertEquals(List.of(VillagerTreeFellingTasks.State.COMPLETED),
                new VillagerTreeFellingTasks(db).all().stream().map(VillagerTreeFellingTasks.Entry::state).toList());
        } finally {
            Logger.getLogger("forest-test").removeHandler(handler);
        }
    }

    @Test void aStartClosesUnsaidARecordWhoseReceiptIsOlderThanTheDropWindow(VillagerDatabase db) {
        var lines = new ArrayList<String>();
        var handler = said(lines);
        try {
            setup(db);
            surveyThenRun();
            completeOriginalCut(List.of(new TreeFellingCellReceipt.Drop(UUID.randomUUID(), TreeFellingCellReceipt.Added.ADDED, Optional.of(acaciaLog()))));
            // Another owner has the forester when the felling ends, and the server stops before its drop window is over.
            tick(101, Set.of(forester.actorId()), Set.of(), Set.of());
            assertEquals(1, lines.stream().filter(line -> line.contains(" ended COMPLETED") && line.contains("collection=worker_unavailable")).count());
            assertEquals(0, closedCollections(db));
            forests.stop();

            now = now.plusSeconds(VillagerForestGoods.DROP_WINDOW_TICKS / 20 + 1);
            setup(db);
            for (long tick = 0; tick <= 300; tick += 10) pollCut(tick);
            assertEquals(0, core.inventory.pickupsAsked);
            assertEquals(1, lines.stream().filter(line -> line.contains(" ended COMPLETED")).count());
            assertEquals(1, closedCollections(db), "closed now, so the next start does not even read its receipt's age");
        } finally {
            Logger.getLogger("forest-test").removeHandler(handler);
        }
    }

    @Test void exactCompleteReceiptDoesNotGrantUnknownGrowthOrInventInventory(VillagerDatabase db) {
        setup(db);
        surveyThenRun();
        completeOriginalCut();
        final int previousReads = scopeReads;
        assertEquals(1, tick(101, Set.of(), Set.of(), Set.of()).completed());
        assertEquals(previousReads + 1, scopeReads, "one initial policy read for the original");
        tick(102, Set.of(), Set.of(), Set.of());
        assertEquals(previousReads + 2, scopeReads, "the next tick must still read current policy");
        assertTrue(core.worldActions.submissions.isEmpty(), "UNKNOWN grown clearance never plants");
        assertTrue(core.inventory.pickups.isEmpty(), "receipt drops are not inventory credit");
        assertTrue(forests.activeActorIds().isEmpty());
        assertEquals(1, core.worldActions.trees.submissions.size());
    }

    @Test void retainedCutWithoutSeedsMovesItsRealAreaAndSoilSurveyThenRechecksNewlyReadyBill(VillagerDatabase db) {
        setup(db);
        surveyThenRun();
        completeOriginalCut();
        var callbacks = new TreeMap<Long,Runnable>();
        long[] clock = {101};
        forests.phaseSurveys((delay, run) -> {
            long at = clock[0] + delay;
            assertNull(callbacks.put(at, run));
            return () -> callbacks.remove(at, run);
        }, () -> clock[0], w -> w == world.world());
        scope = VillagerTreeReplantPolicy.Decision.ALLOW;
        assertEquals(1, tick(101, Set.of(), Set.of(), Set.of()).completed());
        int initialScopes = scopeReads;
        int initialPages = core.survey.blockRequests.size();
        clock[0] = 103;
        callbacks.remove(103L).run();
        assertEquals(initialScopes + 1, scopeReads);
        assertEquals(initialPages + 1, core.survey.blockRequests.size());
        clock[0] = 111;
        tick(111, Set.of(), Set.of(), Set.of());
        assertEquals(initialScopes + 1, scopeReads, "the idle due pass consumed its real prior survey");
        assertEquals(initialPages + 1, core.survey.blockRequests.size());
        clock[0] = 113;
        callbacks.remove(113L).run();
        assertEquals(initialScopes + 2, scopeReads);
        core.inventory.carry(forester.actorId(), "minecraft:acacia_sapling", 1);
        scope = VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE;
        clock[0] = 121;
        tick(121, Set.of(), Set.of(), Set.of());
        assertEquals(initialScopes + 3, scopeReads, "a newly available seed requires current permission at the real duty");
        assertTrue(core.worldActions.submissions.isEmpty());
        assertEquals(1, core.inventory.count(forester.actorId(), "minecraft:acacia_sapling"));
        assertEquals(1, core.worldActions.trees.submissions.size());
    }

    @Test void changedBodyCancelsOriginalRootRatherThanReissuingForReplacement(VillagerDatabase db) {
        setup(db);
        surveyThenRun();
        var request = core.worldActions.trees.submissions.getFirst();
        core.actors.register(VillagerCoreApiFixture.snapshot(forester.actorId(), forester.snapshot().ownerKey(),
            forester.snapshot().position().orElseThrow(), true, UUID.randomUUID()));
        tick(101, Set.of(), Set.of(), Set.of());
        assertEquals(List.of(request.requestId()), core.worldActions.trees.cancellations);
        assertEquals(1, core.worldActions.trees.submissions.size());
    }
    @Test void unreadProtectionStoreNeverTurnsIntoPermission(VillagerDatabase db) {
        rules = new VillagerTreeRules((v, t) -> false, () -> false);
        setup(db);
        surveyThenRun();
        assertTrue(core.worldActions.trees.submissions.isEmpty());
    }

    @Test void persistedActiveRootReloadOnlyReadsAndCancelsOriginalId(VillagerDatabase db) {
        setup(db);
        surveyThenRun();
        var original = core.worldActions.trees.submissions.getFirst();
        setup(db);
        for (long tick = 200; tick < 230; tick++) {
            tick(tick, Set.of(), Set.of(), Set.of());
        }
        assertEquals(1, core.worldActions.trees.submissions.size());
        assertTrue(forests.activeActorIds().contains(forester.actorId()));
        assertFalse(forests.preempt(forester.actorId(), 231));
        assertEquals(List.of(original.requestId()), core.worldActions.trees.cancellations);
    }

    private void pollCut(long tick) {
        forests.tick(tick, VillagerResidentViews.capture(tick, forester), Set.of(), Set.of(), false, Set.of(), Set.of());
    }

    private VillagerPlayerSaplings useVillageProtection(VillagerDatabase db) {
        var logger = Logger.getLogger("forest-protection");
        var planted = new VillagerPlayerSaplings(db, logger);
        var plans = new VillagerVillagePlans(new ai.epic.villagers.plan.VillagerVillagePlanStore(db),
            (w, x, z) -> List.of(), VillagerVillagePlans.paperCells(), (w, x, y, z) -> false, logger);
        rules = VillagerTreeRules.forPlans(plans, planted);
        return planted;
    }

    @Test void unchangedActiveCutAcrossEightCapturesCancelsOnlyWhenItsBranchBecomesPlayerPlanted(VillagerDatabase db) {
        var planted = useVillageProtection(db);
        setup(db);
        surveyThenRun();
        var original = core.worldActions.trees.submissions.getFirst();
        for (long tick = 101; tick <= 108; tick++) {
            pollCut(tick);
            assertTrue(forests.activeActorIds().contains(forester.actorId()));
        }
        assertTrue(core.worldActions.trees.cancellations.isEmpty());
        planted.record(world.worldId(), 22, 80, 0); // Only the branch at x=21 is within reach.
        pollCut(109);
        assertEquals(List.of(original.requestId()), core.worldActions.trees.cancellations);
        assertEquals(List.of(original), core.worldActions.trees.submissions);
        System.out.println("unchanged active duties=8 later planted branch cancellations=1 original cuts=1");
    }

    @Test void aNewlyRecordedBuildingInvalidatesTheClearOriginal(VillagerDatabase db) {
        var logger = Logger.getLogger("forest-protection");
        var plans = new VillagerVillagePlans(new ai.epic.villagers.plan.VillagerVillagePlanStore(db),
            (w, x, z) -> List.of(new int[] {21, 80, 0, 21, 80, 0}), new VillagerVillagePlans.Cells() {
                public Optional<String> blockData(org.bukkit.World w, int x, int y, int z) { return Optional.of("minecraft:oak_planks"); }
                public boolean loaded(org.bukkit.World w, int x, int z, int maxX, int maxZ) { return true; }
            }, (w, x, y, z) -> false, logger);
        rules = VillagerTreeRules.forPlans(plans, new VillagerPlayerSaplings(db, logger));
        setup(db);
        surveyThenRun();
        var original = core.worldActions.trees.submissions.getFirst();
        pollCut(101);
        assertTrue(core.worldActions.trees.cancellations.isEmpty());
        plans.tick(102, VillagerResidentViews.capture(102, forester));
        assertTrue(plans.records(forester.villageKey(), 21, 80, 0));
        pollCut(102);
        assertEquals(List.of(original.requestId()), core.worldActions.trees.cancellations);
    }

    @Test void unreadablePlantingLedgerCannotContinueAPreviouslyClearCut(VillagerDatabase db) throws Exception {
        var planted = useVillageProtection(db);
        setup(db);
        surveyThenRun();
        var original = core.worldActions.trees.submissions.getFirst();
        pollCut(101);
        db.write(c -> {
            try (var s = c.createStatement()) {
                s.execute("CREATE TRIGGER refuse_planting BEFORE INSERT ON player_saplings "
                    + "BEGIN SELECT RAISE(FAIL,'unavailable'); END");
            }
        });
        planted.record(world.worldId(), -100, 64, -100);
        assertFalse(planted.readable());
        pollCut(102);
        assertEquals(List.of(original.requestId()), core.worldActions.trees.cancellations);
    }

    @Test void liveCustomPolicyIsReadAgainButExpiredAndRetainedOriginalsSkipTopology(VillagerDatabase db) {
        int[] reads = {0};
        rules = new VillagerTreeRules((v, t) -> { reads[0]++; return false; });
        setup(db);
        surveyThenRun();
        var original = core.worldActions.trees.submissions.getFirst();
        reads[0] = 0;
        pollCut(101);
        int first = reads[0];
        assertTrue(first > 1);
        pollCut(102);
        assertEquals(2 * first, reads[0]);
        var live = now;
        now = original.authorization().expiresAt();
        pollCut(103);
        assertEquals(List.of(original.requestId()), core.worldActions.trees.cancellations);
        assertEquals(2 * first, reads[0], "an expired authorization already requires cancellation");
        completeOriginalCut();
        pollCut(104);
        now = live;
        setup(db); // The retained terminal on a cold coordinator precedes any topology test.
        reads[0] = 0;
        pollCut(105);
        assertEquals(0, reads[0]);
        assertEquals(List.of(original), core.worldActions.trees.submissions);
    }

    @Test void newPlayerPlantingOrBuildingReservationCancelsExistingRoot(VillagerDatabase db) {
        var blocked = new java.util.concurrent.atomic.AtomicBoolean();
        rules = new VillagerTreeRules((v,t) -> blocked.get());
        setup(db);
        surveyThenRun();
        var original = core.worldActions.trees.submissions.getFirst();
        blocked.set(true);
        tick(101, Set.of(), Set.of(), Set.of());
        assertEquals(List.of(original.requestId()), core.worldActions.trees.cancellations);
        assertEquals(1, core.worldActions.trees.submissions.size());
    }

    @Test void availableCarriedAxeIsSelectedWithoutSupplyingAnything(VillagerDatabase db) {
        setup(db);
        core.inventory.carry(forester.actorId(), "minecraft:stone_axe", 1);
        surveyThenRun();
        assertEquals(new ai.epic.core.api.inventory.ItemKey("minecraft:stone_axe"), core.inventory.held.get(forester.actorId()));
        assertEquals(1, core.inventory.count(forester.actorId(), "minecraft:stone_axe"));
    }

    @Test void replacementNeverInheritsOldCharactersUncertainFellingTask(VillagerDatabase db) {
        setup(db);
        surveyThenRun();
        var original = core.worldActions.trees.submissions.getFirst();
        var replacement = VillagerResidentViews.view(world,4,"forester",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        assertEquals(forester.actorId(), replacement.actorId());
        assertNotEquals(forester.resident().identityId(), replacement.resident().identityId());
        core.actors.register(replacement.snapshot());
        core.worldActions.trees.statuses.clear(); // Old authoritative history is unavailable, not completed.
        core.worldActions.trees.admission = request -> {
            status(request,TreeFellingState.PREPARING);
            return ApiResult.accepted(request.requestId());
        };
        hints.add(new VillagerTree(world.worldId(),40,64,0,VillagerTreeKind.BIRCH,2,40,0));
        blocks.put(new BlockCoordinate(40,63,0),"minecraft:dirt");
        blocks.put(new BlockCoordinate(40,64,0),"minecraft:birch_log");
        blocks.put(new BlockCoordinate(40,65,0),"minecraft:birch_log");
        forests.observe("village-a",world.world(),replacement.villageCenter(),2000);
        for(long tick=2000;tick<2100;tick++) {
            forests.tick(tick,VillagerResidentViews.capture(tick,replacement),Set.of(replacement.actorId()),Set.of(),false,Set.of(),Set.of());
        }
        forests.tick(2100,VillagerResidentViews.capture(2100,replacement),Set.of(),Set.of(),true,Set.of(),Set.of());
        assertEquals(2,core.worldActions.trees.submissions.size());
        assertEquals(new BlockCoordinate(40,64,0),core.worldActions.trees.submissions.getLast().base());
        assertNotEquals(original.key(),core.worldActions.trees.submissions.getLast().key());
        assertEquals(1,core.worldActions.trees.submissions.stream().filter(r->r.requestId().equals(original.requestId())).count());
    }

}
