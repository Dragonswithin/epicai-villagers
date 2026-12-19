package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.villagers.VillagerWorldFixture;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

final class VillagerPersonalStorageSitesTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Map<VillagerPersonalStorageSites.Cell, String> blocks = new HashMap<>();
    private boolean roof = true;
    private boolean known = true;
    private VillagerPersonalStorageSites.Cell cell(int x, int z) { return new VillagerPersonalStorageSites.Cell(x, 64, z); }
    private final VillagerPersonalStorageSites sites = new VillagerPersonalStorageSites(new VillagerPersonalStorageSites.Cells() {
        public Optional<String> key(World world, VillagerPersonalStorageSites.Cell cell) { return known ? Optional.of(blocks.getOrDefault(cell, "minecraft:air")) : Optional.empty(); }
        public boolean support(World world, VillagerPersonalStorageSites.Cell cell) { return true; }
        public boolean roof(World world, VillagerPersonalStorageSites.Cell cell) { return roof; }
    });

    @Test void anExistingChestIsNeitherAppropriatedNorJoined() {
        blocks.put(cell(1, 0), "minecraft:red_bed"); blocks.put(cell(2, 0), "minecraft:red_bed");
        blocks.put(cell(0, 0), "minecraft:chest");
        var chosen = sites.choose(world.world(), VillagerGatherBuildingsTest.building(0, 1, 20, 0, true, true), cell(1, 0), Set.of(), Set.of(cell(1, 0))).orElseThrow();
        assertNotEquals(cell(0, 0), chosen); assertFalse(chosen.neighbours().contains(cell(0, 0)));
        assertNotEquals(cell(0, 1), chosen, "the doorway approach stays clear");
    }

    @Test void unknownFloorOrNoRoofNeverCertifiesAHomeSite() {
        var house = VillagerGatherBuildingsTest.building(0, 1, 20, 0, true, true);
        known = false;
        assertTrue(sites.choose(world.world(), house, cell(1, 0), Set.of(), Set.of(cell(1, 0))).isEmpty());
        known = true; roof = false;
        assertTrue(sites.choose(world.world(), house, cell(1, 0), Set.of(), Set.of(cell(1, 0))).isEmpty());
    }

    @Test void storageCannotSealTheOnlyDoorToBedPassage() {
        for (int x = 0; x <= 5; x++) for (int z = 0; z <= 5; z++) blocks.put(cell(x, z), "minecraft:stone");
        blocks.put(cell(0, 1), "minecraft:air"); blocks.put(cell(1, 1), "minecraft:air"); blocks.put(cell(2, 1), "minecraft:red_bed");
        assertTrue(sites.choose(world.world(), VillagerGatherBuildingsTest.building(0, 1, 2, 0, true, true), cell(2, 1), Set.of(), Set.of(cell(2, 1))).isEmpty());
    }
}
