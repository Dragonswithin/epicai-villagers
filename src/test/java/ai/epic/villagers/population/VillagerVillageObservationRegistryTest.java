package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.villagers.VillagerWorldFixture;
import java.lang.reflect.Proxy;
import java.util.List;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.generator.structure.GeneratedStructure;
import org.bukkit.util.BoundingBox;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerVillageObservationRegistry} structure centers. */
final class VillagerVillageObservationRegistryTest {
    @Test
    void derivesOneStableCenterFromDuplicateGeneratedStructureEvidence() {
        final World world = new VillagerWorldFixture().world();
        final Chunk chunk = chunk(world);
        final GeneratedStructure structure = structure(new BoundingBox(90, 60, 90, 110, 80, 110));

        final List<Location> centers = VillagerVillageObservationRegistry.centersIn(
            chunk, ignored -> List.of(structure, structure)
        );

        assertEquals(1, centers.size());
        assertEquals(100, centers.getFirst().getBlockX());
        assertEquals(70, centers.getFirst().getBlockY());
        assertEquals(100, centers.getFirst().getBlockZ());
    }

    private static GeneratedStructure structure(final BoundingBox bounds) {
        return (GeneratedStructure) Proxy.newProxyInstance(
            GeneratedStructure.class.getClassLoader(),
            new Class<?>[]{GeneratedStructure.class},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "getBoundingBox" -> bounds;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == arguments[0];
                case "toString" -> "village";
                default -> null;
            }
        );
    }

    private static Chunk chunk(final World world) {
        return (Chunk) Proxy.newProxyInstance(
            Chunk.class.getClassLoader(),
            new Class<?>[]{Chunk.class},
            (proxy, method, arguments) -> switch (method.getName()) {
                case "isLoaded" -> true;
                case "getWorld" -> world;
                case "getX", "getZ" -> 6;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == arguments[0];
                case "toString" -> "chunk";
                default -> null;
            }
        );
    }
}
