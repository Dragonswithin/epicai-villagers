package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.villagers.VillagerWorldFixture;
import io.papermc.paper.entity.poi.PoiSearchResult;
import io.papermc.paper.entity.poi.PoiType;
import java.util.List;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerPhysicalBedScanner} bed-head deduplication and range: a POI beyond
 * the search radius, or one buried more than {@link VillagerPhysicalBedScanner#MAXIMUM_DEPTH_BLOCKS}
 * under the top block of its column (the fixture's surface is y=64), is not a village bed.
 */
final class VillagerPhysicalBedScannerTest {
    @Test
    void deduplicatesCanonicalLoadedBedHeadsAndRejectsDistantAndBuriedPois() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final Location first = world.location(4, 64, 0);
        final Location duplicateFoot = world.location(5, 64, 0);
        final Location second = world.location(12, 64, 0);
        final Location distant = world.location(120, 64, 0);
        final Location cellar = world.location(8, 64 - VillagerPhysicalBedScanner.MAXIMUM_DEPTH_BLOCKS, 0);
        final Location buried = world.location(6, -20, 0);
        final VillagerPhysicalBedScanner scanner = new VillagerPhysicalBedScanner(
            (ignoredWorld, ignoredOrigin, ignoredRadius) -> List.of(
                point(second), point(duplicateFoot), point(first), point(distant), point(buried), point(cellar)
            ),
            location -> location == duplicateFoot ? first : location
        );

        final List<Location> beds = scanner.findBedHeads(world.world(), world.location(0, 64, 0));

        assertEquals(List.of(first, cellar, second), beds);
    }

    @Test
    void aBedWithNoRoomOverItIsNoHome() {
        // Live 2026-11-15: the taiga village's Wesley was given a bed in a lower room worldgen had filled with dirt.
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final Location open = world.location(4, 64, 0);
        final Location buried = world.location(8, 64, 0);
        world.set(8, 65, 0, org.bukkit.Material.DIRT);
        final VillagerPhysicalBedScanner scanner = new VillagerPhysicalBedScanner(
            (ignoredWorld, ignoredOrigin, ignoredRadius) -> List.of(point(open), point(buried)), location -> location);
        assertEquals(List.of(open), scanner.findBedHeads(world.world(), world.location(0, 64, 0)));
    }

    private static PoiSearchResult point(final Location location) {
        return new PoiSearchResult() {
            @Override
            public PoiType poiType() {
                return null;
            }

            @Override
            public Location location() {
                return location;
            }
        };
    }
}
