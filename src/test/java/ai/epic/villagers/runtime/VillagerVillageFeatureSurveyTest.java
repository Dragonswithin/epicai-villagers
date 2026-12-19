package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import io.papermc.paper.entity.poi.PoiSearchResult;
import io.papermc.paper.entity.poi.PoiType;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerVillageFeatureSurvey} with faked POI and chest readers: features
 * within reach of the center count, while one too far across or too far below does not.
 */
final class VillagerVillageFeatureSurveyTest {
    @Test
    void mapsPoisChestsAndHomesteadsToSightingsWithinRange() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureSurvey survey = new VillagerVillageFeatureSurvey(
            (ignoredWorld, ignoredOrigin, ignoredRadius) -> List.of(
                point("meeting", world.location(0, 64, 0)),
                point("fisherman", world.location(4, 64, 0)),
                point("mason", world.location(8, 64, 0)),
                point("home", world.location(12, 64, 0)),
                point("meeting", world.location(500, 64, 0))
            ),
            (ignoredWorld, chunkX, chunkZ) -> chunkX == 0 && chunkZ == 0
                ? List.of(world.location(3, 65, 3), world.location(5, 64 - VillagerVillageFeatureSurvey.VERTICAL_BLOCKS - 1, 5))
                : List.of()
        );
        final VillageBedOwnerKey homestead = new VillageBedOwnerKey(world.worldId(), 6, 64, 6, "baker", "male");

        final List<VillagerFeatureSighting> sightings = survey.observe(
            world.world(), world.location(0, 64, 0), List.of(homestead)
        );

        final Map<VillagerVillageFeatureKind, Long> counts = sightings.stream()
            .collect(Collectors.groupingBy(VillagerFeatureSighting::kind, Collectors.counting()));
        assertEquals(1L, counts.get(VillagerVillageFeatureKind.MEETING_WELL));
        assertEquals(2L, counts.get(VillagerVillageFeatureKind.STORAGE));
        assertEquals(1L, counts.get(VillagerVillageFeatureKind.WORKSTATION));
        assertEquals(1L, counts.get(VillagerVillageFeatureKind.HOMESTEAD));
        assertTrue(sightings.stream().noneMatch(sighting -> sighting.x() == 500 || sighting.x() == 12),
            "too far across, or no feature");
        assertTrue(sightings.stream().noneMatch(sighting -> sighting.x() == 5), "a chest deep under the village is none of its");
        assertEquals(5, sightings.size());
    }

    private static PoiSearchResult point(final String key, final Location location) {
        final PoiType type = (PoiType) Proxy.newProxyInstance(
            PoiType.class.getClassLoader(),
            new Class<?>[]{PoiType.class},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "getKey" -> NamespacedKey.minecraft(key);
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == arguments[0];
                case "toString" -> key;
                default -> throw new AssertionError(method.getName());
            }
        );
        return new PoiSearchResult() {
            @Override
            public PoiType poiType() {
                return type;
            }

            @Override
            public Location location() {
                return location;
            }
        };
    }
}
