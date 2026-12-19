package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerHoeWishes}: in a village with no crop farmer and a plot laid out and not built,
 * the stand-in farmer and nobody else needs a hoe, with no job on the plot; it stops wishing once it carries one;
 * a crop farmer gets no second wish from this owner; and a village whose only plot is built, or a berry row, with
 * no bare field cell, asks for none.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerHoeWishesTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();

    @Test
    void theStandInFarmerNeedsAHoeForAPlotNotBuilt(final VillagerDatabase database) throws Exception {
        final VillagerHoeWishes wishes = this.wishes(database, new VillagerFarmPlotStore.Plot(
            new VillagerFarmSites.Site(40, 0, 64, VillagerFarmLayout.Size.SMALL), "minecraft:wheat", false));
        final List<VillagerResidentView> shepherds = new ArrayList<>();
        for (int bed = 8; bed <= 14; bed += 2) {
            shepherds.add(VillagerResidentViews.view(this.world, bed, "shepherd", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false));
        }
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, shepherds.toArray(VillagerResidentView[]::new));
        final VillagerResidentView standIn = shepherds.stream().filter(view -> VillagerFarmWorkCoordinator.farms(view, capture))
            .findFirst().orElseThrow();
        wishes.tick(1L, capture);
        final List<VillagerWish> wished = wishes.wishes(standIn.actorId());
        assertEquals(1, wished.size());
        assertEquals(VillagerWishKind.NEED, wished.getFirst().kind());
        assertEquals(VillagerWishPurpose.TOOL, wished.getFirst().purpose());
        assertEquals(VillagerFarmBuilding.HOES, wished.getFirst().accepted());
        assertTrue(shepherds.stream().filter(view -> view != standIn).allMatch(view -> wishes.wishes(view.actorId()).isEmpty()));

        this.core.inventory.carry(standIn.actorId(), "minecraft:wooden_hoe", 1);
        wishes.tick(1L + VillagerHoeWishes.CHECK_PERIOD_TICKS - 1L, capture);
        assertEquals(1, wishes.wishes(standIn.actorId()).size(), "looked at again only when a check is due");
        wishes.tick(1L + VillagerHoeWishes.CHECK_PERIOD_TICKS, capture);
        assertTrue(wishes.wishes(standIn.actorId()).isEmpty(), "it carries one");
    }

    @Test
    void aCropFarmerGetsNoSecondWishAndABuiltPlotOrARowAsksForNone(final VillagerDatabase database) throws Exception {
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 4, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView shepherd = VillagerResidentViews.view(
            this.world, 8, "shepherd", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerHoeWishes unbuilt = this.wishes(database, new VillagerFarmPlotStore.Plot(
            new VillagerFarmSites.Site(40, 0, 64, VillagerFarmLayout.Size.SMALL), "minecraft:wheat", false));
        unbuilt.tick(1L, VillagerResidentViews.capture(1L, farmer, shepherd));
        assertTrue(unbuilt.wishes(farmer.actorId()).isEmpty(), "its role already needs a hoe");
        assertTrue(unbuilt.wishes(shepherd.actorId()).isEmpty(), "no stand-in where a farmer lives");

        final VillagerHoeWishes none = this.wishes(database,
            new VillagerFarmPlotStore.Plot(new VillagerFarmSites.Site(40, 0, 64, VillagerFarmLayout.Size.SMALL), "minecraft:wheat", true),
            new VillagerFarmPlotStore.Plot(new VillagerFarmSites.Site(60, 0, 64, VillagerFarmLayout.Size.ROW), "minecraft:sweet_berry_bush", false));
        final VillagerResidentCapture alone = VillagerResidentViews.capture(1L, shepherd);
        none.tick(1L, alone);
        assertTrue(none.wishes(shepherd.actorId()).isEmpty(), "nothing waits for a hoe");
    }

    private VillagerHoeWishes wishes(final VillagerDatabase database, final VillagerFarmPlotStore.Plot... plots) throws Exception {
        final VillagerFarmPlotStore store = new VillagerFarmPlotStore(database);
        store.save("village-a", List.of(plots));
        final VillagerFarmWorkCoordinator farms = new VillagerFarmWorkCoordinator(
            this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            new VillagerFarmPlotSurvey((w, center, radius) -> List.of(),
                (w, cell) -> new VillagerFarmPlotSurvey.FieldState(false, false, Optional.empty(), false, false)),
            new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null), Instant::now,
            resident -> false, resident -> { }, Logger.getLogger("test")
        );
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
        final VillagerFarmBuilding building = new VillagerFarmBuilding(
            this.core.survey, this.core.navigation, this.core.outcomes(), this.core.worldActions, this.core.inventory,
            this.core.workOutcomes(), cells, key -> Optional.empty(), farms, store, village -> "minecraft:plains",
            resident -> { }, Instant::now, Logger.getLogger("test")
        );
        return new VillagerHoeWishes(farms, building, actorId -> this.core.inventory.snapshot(actorId).value()
            .map(ai.epic.core.api.inventory.InventorySnapshot::aggregateCounts).orElse(Map.of()));
    }
}
