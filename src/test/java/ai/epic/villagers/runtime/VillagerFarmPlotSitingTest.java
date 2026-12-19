package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerFarmPlotSiting} over the fixture's flat ground and controlled
 * world clock. The water test holds the survey incomplete while recreating the siting owner.
 * A farmer carrying seed of a crop its village does not grow gets a plot after the ring is read
 * through Core, one siting running at a time. A village with a farmer and no seed
 * has its ring read once to be known and nothing laid out, and is not read again; a village with nobody to farm is
 * put off without a read; {@link VillagerFarmPlotSiting#stop} makes every village due again; and
 * {@link VillagerFarmPlotSiting#far} counts a plot more than {@link VillagerFarmSites#MAX_CLIMB} from the village's
 * height.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerFarmPlotSitingTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 4, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final Map<String, List<VillagerFarmPlotStore.Plot>> laid = new HashMap<>();
    private final Map<ActorId, Map<ItemKey, Integer>> carried = new HashMap<>();

    @Test
    void aCarriedSeedOfACropNotGrownGetsAPlotFromAWholeRead(final VillagerDatabase database) {
        final VillagerFarmPlotSiting siting = this.siting(database);
        final VillagerResidentCapture.Village village = this.village();
        final String key = village.key();
        this.carried.put(this.farmer.actorId(), Map.of(VillagerCropKind.WHEAT.seed(), 3));

        assertTrue(siting.due(key, 0L));
        siting.siteNext(key, village, List.of(this.farmer), 1, 0L);
        assertEquals(1, this.core.survey.groundRequests.size());
        assertFalse(siting.due(key, 100_000L), "one siting at a time");
        assertTrue(siting.past(key, 100_000L));
        assertTrue(this.laid.isEmpty(), "nothing is laid out before the read is back");

        siting.advance(40L);
        assertEquals(1, this.laid.get(key).size());
        final VillagerFarmPlotStore.Plot plot = this.laid.get(key).getFirst();
        assertEquals(VillagerCropKind.WHEAT.blockKey(), plot.crop());
        assertFalse(plot.built());
        assertEquals(VillagerFarmLayout.size(0), plot.site().size());
        assertEquals(64, plot.site().level());
        siting.advance(80L);
        assertEquals(1, this.laid.get(key).size(), "a read ended is not ended twice");
    }

    @Test
    void incompleteWaterSurveyFallsBackOnlyAfterOneWorldDay(final VillagerDatabase database) throws Exception {
        final var village = this.village();
        final String key = village.key();
        final long morning = 12_000L;
        final long day = 24_000L;
        this.carried.put(this.farmer.actorId(), Map.of(VillagerCropKind.WHEAT.seed(), 3));
        this.world.time(morning);
        this.siting(database, true).siteNext(key, village, List.of(this.farmer), 1, 0L);
        final var store = new VillagerFarmPlotStore(database);
        assertEquals(VillagerFarmPlotStore.WaterNote.waiting(morning), store.loadWaterNotes().get(key));
        assertTrue(this.core.survey.groundRequests.isEmpty());

        final var reopened = this.siting(database, true);
        this.world.time(morning + day - 1);
        reopened.siteNext(key, village, List.of(this.farmer), 1, day - 1);
        assertTrue(this.core.survey.groundRequests.isEmpty());
        assertTrue(this.laid.isEmpty());
        assertEquals(VillagerFarmPlotStore.WaterNote.waiting(morning), store.loadWaterNotes().get(key));

        this.world.time(morning + day);
        reopened.siteNext(key, village, List.of(this.farmer), 1, day);
        assertEquals(1, this.core.survey.groundRequests.size());
        assertTrue(store.loadWaterNotes().isEmpty());
        reopened.advance(day + 40);
        final var plot = this.laid.get(key).getFirst();
        assertEquals(VillagerFarmLayout.Size.SMALL, plot.site().size());
        assertEquals(VillagerCropKind.WHEAT.blockKey(), plot.crop());
    }

    @Test
    void aVillageWithNoSeedHasItsRingReadOnceAndNothingLaidOut(final VillagerDatabase database) {
        final VillagerFarmPlotSiting siting = this.siting(database);
        final VillagerResidentCapture.Village village = this.village();
        final String key = village.key();

        siting.siteNext(key, village, List.of(), 1, 0L);
        assertTrue(this.core.survey.groundRequests.isEmpty(), "nobody to farm, nothing read");
        assertFalse(siting.due(key, 1L));
        siting.stop();
        assertTrue(siting.due(key, 1L));

        siting.siteNext(key, village, List.of(this.farmer), 1, 1L);
        assertEquals(1, this.core.survey.groundRequests.size(), "the ring is read to be known");
        siting.advance(41L);
        assertTrue(this.laid.isEmpty());
        siting.putOff(key, 0L);
        siting.siteNext(key, village, List.of(this.farmer), 1, 50_000L);
        assertEquals(1, this.core.survey.groundRequests.size(), "a ring known is not read again without seed");
        assertFalse(siting.due(key, 50_001L));
    }

    @Test
    void aPlotIsFarBeyondTheClimb() {
        final VillagerResidentCapture.Village village = this.village();
        final int y = village.center().getBlockY();
        assertFalse(VillagerFarmPlotSiting.far(village, this.plot(y - VillagerFarmSites.MAX_CLIMB)));
        assertTrue(VillagerFarmPlotSiting.far(village, this.plot(y + VillagerFarmSites.MAX_CLIMB + 1)));
    }

    @Test
    void newPlotCannotBeLaidOnReservedAnimalPenLand(final VillagerDatabase database) {
        final var siting=this.siting(database);
        siting.reservedByPens(key->(x,z)->true);
        final var village=this.village();
        this.carried.put(this.farmer.actorId(),Map.of(VillagerCropKind.WHEAT.seed(),3));
        siting.siteNext(village.key(),village,List.of(this.farmer),1,0);
        siting.advance(40);
        assertTrue(this.laid.isEmpty(),"a fully read ring is not permission to overwrite a pen reservation");
    }

    private VillagerFarmPlotStore.Plot plot(final int level) {
        return new VillagerFarmPlotStore.Plot(new VillagerFarmSites.Site(40, 0, level, VillagerFarmLayout.Size.SMALL), "minecraft:wheat", false);
    }

    private VillagerResidentCapture.Village village() {
        return VillagerResidentViews.capture(0L, this.farmer).villages().values().iterator().next();
    }

    private VillagerFarmPlotSiting siting(final VillagerDatabase database) {
        return this.siting(database, false);
    }

    private VillagerFarmPlotSiting siting(final VillagerDatabase database, final boolean incompleteWaterRead) {
        final VillagerFarmPlotSteps.Cells cells = new VillagerFarmPlotSteps.Cells() {
            @Override
            public Optional<String> blockData(final World cellWorld, final int x, final int y, final int z) {
                return Optional.of("minecraft:air");
            }

            @Override
            public Optional<Integer> topY(final World cellWorld, final int x, final int z) {
                return Optional.of(64);
            }
        };
        final VillagerFarmWorkCoordinator farms = new VillagerFarmWorkCoordinator(
            this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            new VillagerFarmPlotSurvey((w, center, radius) -> List.of(),
                (w, cell) -> new VillagerFarmPlotSurvey.FieldState(false, false, Optional.empty(), false, false)),
            new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null), Instant::now,
            resident -> false, resident -> { }, Logger.getLogger("test")
        );
        final VillagerFarmWaterPlaces water = new VillagerFarmWaterPlaces(
            cells, key -> Optional.empty(), new VillagerFarmPlotStore(database), key -> this.laid.getOrDefault(key, List.of()),
            Logger.getLogger("test"));
        if (incompleteWaterRead) water.readGround((world, x, z) -> Optional.empty());
        return new VillagerFarmPlotSiting(this.core.survey, farms, water, new VillagerFarmPlotSiting.Plots() {
            @Override
            public List<VillagerFarmPlotStore.Plot> of(final String key) {
                return VillagerFarmPlotSitingTest.this.laid.getOrDefault(key, List.of());
            }

            @Override
            public void lay(final String key, final VillagerFarmPlotStore.Plot plot) {
                VillagerFarmPlotSitingTest.this.laid.computeIfAbsent(key, ignored -> new ArrayList<>()).add(plot);
            }
        }, actorId -> this.carried.getOrDefault(actorId, Map.of()), Logger.getLogger("test"));
    }
}
