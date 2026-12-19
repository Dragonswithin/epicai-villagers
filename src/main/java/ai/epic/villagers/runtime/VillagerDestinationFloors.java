package ai.epic.villagers.runtime;

import java.util.Set;

/** Owner destination policy: narrow/hollow fixtures are not errand floors.
 * This does not certify a stance, collision, path or physical way off an existing fixture.
 * Ordinary ground, slabs and stairs keep their existing admissions; Core owns execution. */
final class VillagerDestinationFloors {
    private static final Set<String> FIXTURES=Set.of("minecraft:flower_pot","minecraft:decorated_pot",
        "minecraft:cauldron","minecraft:water_cauldron","minecraft:lava_cauldron","minecraft:powder_snow_cauldron",
        "minecraft:brewing_stand","minecraft:lantern","minecraft:soul_lantern","minecraft:candle");

    private VillagerDestinationFloors(){ }

    static boolean forbidden(String key) {
        return FIXTURES.contains(key)||key.startsWith("minecraft:potted_")
            ||key.startsWith("minecraft:")&&(key.endsWith("_fence")||key.endsWith("_wall")
                ||key.endsWith("_fence_gate")||key.endsWith("_candle"));
    }
}
