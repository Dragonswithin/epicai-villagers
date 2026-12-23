package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerOccupation;
import ai.epic.villagers.api.VillagerPolicyReservation;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.economy.VillagerStorageCaps;
import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.mining.VillagerDirtPitLayout;
import ai.epic.villagers.mining.VillagerDirtPitStore;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.population.VillagerResidentParking;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerOwnerReads} over the plugin's real owners and a real database, as {@link VillagerRuntimeHost}
 * joins them: what it gives for the passes and a village is what {@link VillagerPlanReport#lines} prints for the operator;
 * a resident's activity, intentions, wishes, food and what it carries are its owners' answers; what it carries for a player
 * is named as set aside, since no need counts it; what lies in unloaded chunks or has no body is said not to be read; and all of it together asks Core for nothing, writes no row, forgets no chest and
 * reads no block of an unloaded chunk.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerOwnerReadsTest {
    private static final long NOW = 5_000L;
    private static final String VILLAGE = "village-a";
    private static final VillagerFarmSites.Site PLOT = new VillagerFarmSites.Site(40, 0, 64, VillagerFarmLayout.Size.SMALL);

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Logger logger = Logger.getLogger("test");
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 4, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentView guard = VillagerResidentViews.view(
        this.world, 6, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
    private final VillagerResidentView mason = VillagerResidentViews.view(
        this.world, 8, "mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false);
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog((kind, at, x, y, z) -> new Location(at, x, y, z));
    private final VillagerVillageAlert alert = new VillagerVillageAlert();
    private final VillagerEmptyServerRest rest = new VillagerEmptyServerRest(this.logger);
    private final Set<UUID> onTheRoad = new HashSet<>();
    private final Map<String, Set<ActorId>> driven = new HashMap<>();
    private VillagerResidentCapture capture = VillagerResidentViews.capture(NOW - 10L, this.farmer, this.guard, this.mason);
    private VillagerDatabase database;
    private VillagerChestReads chests;
    private VillagerPolicyActivities intentions;
    private VillagerPlanReport plan;
    private VillagerObligations ledger;
    private VillagerWishlists wishlists;
    private VillagerRuntimeReads reads;

    @BeforeEach
    void joinTheOwners(final VillagerDatabase testDatabase) throws IOException {
        this.database = testDatabase;
        new VillagerDirtPitStore(testDatabase).save(VILLAGE, new VillagerDirtPitStore.Pit(0, this.world.worldId(), 30, 30, 64, 5, 2, false,
            "minecraft:dirt"));
        new VillagerFarmPlotStore(testDatabase).save(VILLAGE, List.of(new VillagerFarmPlotStore.Plot(PLOT, "minecraft:wheat", false)));
        this.ledger = new VillagerObligations(new VillagerObligationStore(testDatabase), () -> NOW, this.logger);
        final VillagerObligationReads pockets = new VillagerObligationReads(this.ledger);
        // As the host does: every owner reads the pockets without what a resident owes.
        final InventoryService own = pockets.coreApi(this.core.api(),
            actorId -> this.capture.byActor(actorId).map(view -> view.resident().identityId())).inventory();
        final var walks = this.core.outcomes();
        final var works = this.core.workOutcomes();
        this.world.time(6_000L);
        for (int chest : List.of(10, 200)) {
            this.world.set(chest, 64, 3, Material.CHEST);
        }
        this.catalog.observe(VILLAGE, this.world.world(), List.of(10, 200).stream().map(x ->
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), x, 64, 3)).toList(), 0L);
        // Only the chunks around the village's centre are loaded: neither the second chest nor the ring its plots lie on.
        for (int x = -20; x <= 20; x++) {
            for (int z = -20; z <= 20; z++) {
                if (x < -1 || x > 1 || z < -1 || z > 1) {
                    this.world.unloadedChunks.add(x + "," + z);
                }
            }
        }
        final VillagerStorehouse.ContentsReader contents = new VillagerStorehouse.ContentsReader() {
            @Override
            public Map<ItemKey, Integer> contents(final World at, final int x, final int y, final int z) {
                assertTrue(this.loaded(at, x, y, z), "an unloaded chest must never be read");
                return Map.of(new ItemKey("minecraft:bread"), 7, new ItemKey("minecraft:wheat"), 12);
            }

            @Override
            public boolean loaded(final World at, final int x, final int y, final int z) {
                return at.isChunkLoaded(x >> 4, z >> 4);
            }
        };
        this.chests = new VillagerChestReads(this.catalog, contents, id -> this.world.world(), this.logger);
        final VillagerQuarrySites.Ground ground = new VillagerQuarrySites.Ground() {
            @Override
            public Optional<Integer> surface(final World at, final int x, final int z) {
                return Optional.empty();
            }

            @Override
            public Optional<String> key(final World at, final int x, final int y, final int z) {
                return Optional.empty();
            }
        };
        final VillagerFarmWorkCoordinator farms = new VillagerFarmWorkCoordinator(
            this.core.worldActions, this.core.inventory, this.core.capabilities, works,
            new VillagerFarmPlotSurvey((at, center, radius) -> List.of(),
                (at, cell) -> new VillagerFarmPlotSurvey.FieldState(false, false, Optional.empty(), false, false)),
            this.catalog, Instant::now, resident -> false, resident -> { }, this.logger);
        final VillagerFarmPlotSteps.Cells cells = new VillagerFarmPlotSteps.Cells() {
            @Override
            public Optional<String> blockData(final World at, final int x, final int y, final int z) {
                return x < 45 ? Optional.of("minecraft:air") : Optional.empty();
            }

            @Override
            public Optional<Integer> topY(final World at, final int x, final int z) {
                return Optional.of(64);
            }
        };
        final VillagerFarmBuilding farmBuilding = new VillagerFarmBuilding(
            this.core.survey, this.core.navigation, walks, this.core.worldActions, this.core.inventory, works, cells, key -> Optional.empty(),
            farms, new VillagerFarmPlotStore(testDatabase), village -> "minecraft:plains", resident -> { }, Instant::now, this.logger);
        final VillagerDirtPit dirtPit = new VillagerDirtPit(
            this.core.worldActions, this.core.inventory, this.core.capabilities, works, this.catalog,
            new VillagerStorehouseStock(this.catalog, contents, VillagerStorageCaps.DEFAULTS, this.logger), new VillagerDirtPitSites(ground),
            ground, new VillagerDirtPitStore(testDatabase), this.core.survey, village -> Optional.empty(), village -> List.of(),
            resident -> { }, Instant::now, this.logger);
        final VillagerForestWorkCoordinator forests = new VillagerForestWorkCoordinator(
            this.core.api(), testDatabase, this.catalog, village -> List.of(), village -> List.of(), view -> false, resident -> { }, this.logger,
            VillagerTreeRules.UNPROTECTED, (view, seen) -> false, felling -> VillagerTreeReplantPolicy.Decision.UNKNOWN, Instant::now);
        this.wishlists = new VillagerWishlists(own, resident -> this.capture.byActor(resident).isPresent());
        final VillagerGuardPatrolCoordinator guards = new VillagerGuardPatrolCoordinator(this.core.navigation, walks, this.catalog);
        final VillagerFeatureRoamCoordinator roam = new VillagerFeatureRoamCoordinator(this.core.navigation, walks, this.catalog);
        final VillagerDailyRhythmCoordinator rhythm = new VillagerDailyRhythmCoordinator(this.core.navigation, walks,
            new VillagerBedEntries(this.core.control, this.core.capabilities, this.core.state, this.logger), (kind, at, x, y, z) -> null);
        final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, own);
        final VillagerResidentDirectory directory = new VillagerResidentDirectory();
        directory.refresh(this.capture.residents().stream()
            .map(view -> new VillagerResidentDirectory.LiveResident(view.resident(), view.snapshot())).toList());
        this.capture.residents().forEach(view -> this.core.actors.register(view.snapshot()));

        this.driven.put("field work", Set.of(this.farmer.actorId()));
        this.driven.put("repairs", Set.of());
        final VillagerOperatorLevers.Host host = new VillagerOperatorLevers.Host() {
            @Override
            public VillagerResidentCapture capture() {
                return VillagerOwnerReadsTest.this.capture;
            }

            @Override
            public VillagerResidentCapture dutyCapture() {
                return VillagerOwnerReadsTest.this.capture;
            }

            @Override
            public Map<ActorId, String> busyForEncounters() {
                return Map.of(VillagerOwnerReadsTest.this.farmer.actorId(), "field work");
            }

            @Override
            public Set<ActorId> busyForTrades() {
                return Set.of();
            }

            @Override
            public Set<ActorId> working() {
                return Set.of(VillagerOwnerReadsTest.this.farmer.actorId());
            }

            @Override
            public Map<String, Set<ActorId>> lastHolders() {
                return VillagerOwnerReadsTest.this.driven;
            }

            @Override
            public long lastPassBegan() {
                return NOW - 3L;
            }

            @Override
            public long lastPassEnded() {
                return NOW - 3L;
            }

            @Override
            public long lastPassIdle() {
                return Long.MIN_VALUE;
            }

            @Override
            public long passesFailed() {
                return 2L;
            }
        };
        this.plan = new VillagerPlanReport(host, new VillagerConstruction(this.core.api(), walks, works, testDatabase, resident -> { }, this.logger),
            dirtPit, farmBuilding, forests, this.wishlists, new VillagerActivityLogger(this.logger, true), guards, roam, rhythm,
            new VillagerFoodReport(upkeep, farms, farmBuilding, this.chests::stock,
                resident -> own.snapshot(resident).value().map(InventorySnapshot::aggregateCounts)), () -> NOW);
        this.intentions = new VillagerPolicyActivities(directory::residentForActor, this.core.actors, slot -> false, () -> NOW);
        this.reads = new VillagerOwnerReads(host, this.plan, this.alert,
            new VillagerActivityReporter(() -> this.capture, directory, new VillagerEngagementRegistry(), guards, roam, rhythm,
                new VillagerReflexEpisodes(resident -> true),
                new VillagerShelterCoordinator(this.core.perception, this.core.navigation, walks, (kind, at, x, y, z) -> null, resident -> Optional.empty()),
                () -> Set.of(this.farmer.actorId()), slot -> false),
            this.intentions, this.wishlists, pockets, upkeep,
            new VillagerResidentWaits(new VillagerResidentWaits.Sources() {
                @Override
                public VillagerResidentParking.State parking() {
                    return VillagerResidentParking.State.ACTIVE;
                }

                @Override
                public boolean relocating(final UUID identityId) {
                    return VillagerOwnerReadsTest.this.onTheRoad.contains(identityId);
                }

                @Override
                public Optional<ai.epic.villagers.population.VillagerMissingResident> missing(final UUID identityId) {
                    return Optional.empty();
                }

                @Override
                public Set<ActorId> shelteringUnarmed() {
                    return Set.of();
                }

                @Override
                public int[] chests(final String villageKey) {
                    return VillagerOwnerReadsTest.this.chests.standing(villageKey);
                }
            }, this.rest, this.alert, new VillagerEngagementRegistry(), new VillagerTrappedBodies(resident -> Optional.empty(), this.logger), upkeep,
                new VillagerCutOff(this.logger), new VillagerWakeStagger(this.logger), () -> NOW),
            this.rest::resting, this.onTheRoad::contains, () -> NOW);

        this.rest.update(1L, 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:wheat_seeds", 5);
        this.core.inventory.carry(this.guard.actorId(), "minecraft:bread", 3);
        this.core.state.food.put(this.farmer.actorId(), 17);
        // The mason's body cannot be read when the wishlists are.
        this.core.inventory.unreadable.add(this.mason.actorId());
        this.wishlists.tick(NOW - 5L, this.capture);
        this.intentions.capture(NOW - 3L, this.capture, this.driven);
    }

    @Test
    void thePassesReadAsTheOperatorsRuntimeLinesSay() {
        final VillagerPassStatus passes = this.reads.passes();

        assertEquals(this.plan.lines().subList(0, 2), VillagerPlanReport.lines(passes));
        assertEquals(OptionalLong.of(3L), passes.beganTicksAgo());
        assertEquals(OptionalLong.empty(), passes.idleTicksAgo());
        assertEquals(2L, passes.failed());
        assertEquals(Map.of("active", 2, "sleeping", 1), passes.phases());
        assertEquals(Map.of("mason standard", 1), passes.sleepers());
        assertEquals(Map.of("field work", 1), passes.driven(), "an owner that drove nobody is not named");
        assertEquals(1, passes.onDuty());
        assertTrue(passes.lastPassEndedWell());
    }

    @Test
    void aVillagesWorkReadsAsTheOperatorsLinesSay() {
        final List<String> lines = this.plan.lines();
        final VillagerRuntimeReads.VillageWork work = this.reads.village(VILLAGE).orElseThrow();

        assertTrue(lines.contains(VillagerFoodReport.line(VILLAGE, work.food())), lines::toString);
        final VillagerRuntimeReads.Pit pit = work.pits().getFirst();
        assertEquals(new VillagerRuntimeReads.Pit(30, 64, 30, 5, VillagerDirtPitLayout.size(), false), pit);
        assertTrue(lines.contains(VILLAGE + ": dirt pit at 30,64,30, 5 of " + pit.cells() + " cells done (dug or passed over)"), lines::toString);
        final List<String> plots = work.plotsLack().orElseThrow();
        assertEquals(1, plots.size());
        assertTrue(plots.getFirst().contains("cells not loaded"), plots.getFirst());
        assertTrue(lines.containsAll(plots), lines::toString);
        assertTrue(lines.contains(VillagerPlanReport.line(
            new VillagerPlanReport.ToolsLacked(work.food().residents(), work.wishlistsUnread(), work.toolsLacked()))), lines::toString);
        assertEquals(Map.of("hoe", 1, "sword", 1), work.toolsLacked());
        assertEquals(1, work.wishlistsUnread(), "the mason's");
        assertEquals(Map.of("active", 2, "sleeping", 1), work.phases());
        assertEquals(1, work.onDuty());
    }

    @Test
    void whatWasNotReadIsSaidToBeSo() {
        final VillagerRuntimeReads.VillageWork work = this.reads.village(VILLAGE).orElseThrow();

        assertEquals(2, work.food().chests());
        assertEquals(1, work.food().chestsUnread(), "the far chest's chunk is not loaded");
        assertEquals(Map.of(new ItemKey("minecraft:bread"), 7, new ItemKey("minecraft:wheat"), 12), work.stored());
        assertEquals(7, work.food().chestFood());
        assertEquals(3, work.food().carriedFood());
        assertEquals(2, work.food().bodiesRead(), "the mason's body cannot be read");
        assertEquals(0, work.pieces(), "no plan is recorded");
        assertTrue(work.plan().isEmpty());
        assertTrue(work.wall().isEmpty());
        assertEquals(OptionalInt.empty(), work.trees(), "its woods were not read");
        assertTrue(this.reads.village("village-z").isEmpty(), "not observed");

        this.world.unloadedChunks.add("0,0");
        assertTrue(this.reads.village(VILLAGE).orElseThrow().plotsLack().isEmpty(), "its biome cannot be read without loading its centre");
    }

    @Test
    void theVillagesCountWhoIsUpAndTheirAlarm() {
        assertEquals(Map.of(VILLAGE, new VillagerRuntimeReads.Sight(3, 2, Optional.empty())), this.reads.villages());

        this.alert.update(NOW - 100L, this.capture, Map.of(), Map.of(), Set.of(VILLAGE));
        assertEquals(Optional.of(new VillagerVillageAlert.Alarm(true, VillagerVillageAlert.ALARM_HOLD_TICKS - 100L)),
            this.reads.villages().get(VILLAGE).alarm());

        this.capture = VillagerResidentCapture.incomplete(NOW);
        assertTrue(this.reads.villages().isEmpty(), "nobody was observed");
    }

    @Test
    void aResidentReadsAsItsOwnersAnswer() {
        final VillagerRuntimeReads.ResidentState state = this.reads.resident(this.farmer.resident());

        assertEquals(VillagerOccupation.WORKING, state.doing().activity().value().orElseThrow().occupation());
        assertEquals(Optional.of("field work"), state.doing().drivenBy());
        assertEquals(List.of("field work"), state.intentions().value().orElseThrow().reservations().stream()
            .map(VillagerPolicyReservation::reason).toList());
        assertEquals(Optional.of(Map.of(new ItemKey("minecraft:wheat_seeds"), 5)), state.carried());
        assertEquals(Map.of(), state.setAside());
        assertEquals(OptionalInt.of(17), state.food());
        final List<VillagerWish> wishes = state.wishes().value().orElseThrow();
        assertTrue(wishes.stream().anyMatch(wish -> "a farmer needs a hoe".equals(wish.reason())), wishes::toString);
        assertTrue(state.waits().stream().anyMatch(wait -> wait.rule().equals("By its role a farmer needs a hoe.")), state.waits()::toString);
        assertTrue(state.waits().getLast().saw().startsWith("1 of 2 chests"), "the same chests as the village's");
    }

    @Test
    void whatItCarriesForAPlayerIsNamedAndMeetsNoNeed() throws IOException {
        final ItemKey hoe = new ItemKey("minecraft:stone_hoe");
        this.core.inventory.carry(this.farmer.actorId(), hoe.value(), 1);
        this.wishlists.tick(NOW * 2L, this.capture);
        assertTrue(this.reads.resident(this.farmer.resident()).waits().stream().noneMatch(wait -> wait.rule().contains("needs a hoe")),
            "a hoe of its own meets the need");

        this.ledger.receiving(new ExchangeRequestId(UUID.randomUUID()), VillagerRequestId.random(), this.farmer.resident().identityId(),
            UUID.randomUUID(), List.of(new VillagerObligations.Line(hoe, 1, VillagerObligationStore.Purpose.MATERIAL),
                new VillagerObligations.Line(new ItemKey("minecraft:oak_log"), 4, VillagerObligationStore.Purpose.MATERIAL)));
        this.wishlists.tick(NOW * 4L, this.capture);
        final VillagerRuntimeReads.ResidentState state = this.reads.resident(this.farmer.resident());

        assertEquals(this.core.inventory.snapshot(this.farmer.actorId()).value().map(InventorySnapshot::aggregateCounts), state.carried(),
            "Core's own count, which the wishes command prints");
        assertEquals(1, state.carried().orElseThrow().get(hoe));
        assertEquals(Map.of(hoe, 1), state.setAside(), "the logs are not in its pockets yet");
        assertTrue(state.waits().stream().anyMatch(wait -> wait.rule().equals("By its role a farmer needs a hoe.")), state.waits()::toString);
    }

    @Test
    void aResidentNobodyCanReadHasReasonsInsteadOfValues() {
        this.core.state.hungerUnreadable.add(this.mason.actorId());
        this.capture = VillagerResidentViews.capture(NOW, this.farmer, this.guard);

        final VillagerRuntimeReads.ResidentState state = this.reads.resident(this.mason.resident());

        assertEquals("resident_not_observed", state.doing().activity().code());
        assertEquals(Optional.empty(), state.doing().drivenBy());
        assertEquals(Optional.empty(), state.carried());
        assertEquals(Map.of(), state.setAside());
        assertEquals(OptionalInt.empty(), state.food());
        assertTrue(state.wishes().value().isEmpty());
        assertEquals(1, state.waits().size());

        final ActorId stranger = ActorId.random();
        assertEquals("resident_not_found", this.reads.doing(List.of(stranger)).get(stranger).activity().code());
    }

    @Test
    void restingAndTheRoadAreTheirOwnersAnswers() {
        assertFalse(this.reads.resting());
        this.rest.update(2L, 0);
        this.rest.update(2L + VillagerEmptyServerRest.REST_AFTER_TICKS, 0);
        assertTrue(this.reads.resting());

        assertFalse(this.reads.relocating(this.farmer.resident().identityId()));
        this.onTheRoad.add(this.farmer.resident().identityId());
        assertTrue(this.reads.relocating(this.farmer.resident().identityId()));
    }

    @Test
    void lookingLeavesNoTrace() throws IOException {
        this.world.set(10, 64, 3, Material.STONE);
        final long rows = this.rowsWritten();
        for (int look = 0; look < 2; look++) {
            this.reads.passes();
            this.reads.villages();
            this.reads.village(VILLAGE);
            this.reads.doing(this.capture.residents().stream().map(VillagerResidentView::actorId).toList());
            this.capture.residents().forEach(view -> this.reads.resident(view.resident()));
        }

        assertEquals(rows, this.rowsWritten());
        assertTrue(this.core.navigation.submissions.isEmpty());
        assertTrue(this.core.inventory.transfers.isEmpty());
        assertTrue(this.core.inventory.crafts.isEmpty());
        assertTrue(this.core.inventory.pickups.isEmpty());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        this.world.set(10, 64, 3, Material.CHEST);
        assertEquals(2, this.reads.village(VILLAGE).orElseThrow().food().chests(), "the chest that was gone for a moment is still catalogued");
    }

    private long rowsWritten() throws IOException {
        return this.database.read(connection -> {
            try (var statement = connection.createStatement(); var row = statement.executeQuery("SELECT total_changes()")) {
                return row.next() ? row.getLong(1) : -1L;
            }
        });
    }
}
