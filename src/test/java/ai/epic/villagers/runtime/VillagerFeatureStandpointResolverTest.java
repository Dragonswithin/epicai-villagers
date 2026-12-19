package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import org.bukkit.Location;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerFeatureStandpointResolver} against an in-memory block world. */
final class VillagerFeatureStandpointResolverTest {
    @Test
    void aStandPointOnABottomSlabIsWhereTheFeetRestHalfABlockDown() {
        // Live 2026-12-03 on the test server: stroll stops over slabs lay above any stance, out of the arrival's 0.45 blocks.
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.floor(62);
        for (int x = -3; x <= 3; x++) {
            for (int z = -3; z <= 3; z++) {
                world.set(x, 63, z, Material.STONE_SLAB);
            }
        }
        world.set(0, 64, 0, Material.BELL);
        final Location bell = new VillagerFeatureStandpointResolver()
            .resolve(VillagerVillageFeatureKind.MEETING_WELL, world.world(), 0, 64, 0);
        assertNotNull(bell);
        assertEquals(63.5D, bell.getY(), 1e-9);
    }

    @Test
    void resolvesADryStandPointBesideAValidFeatureBlock() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.floor(63);
        world.set(0, 64, 0, Material.BELL);
        world.set(5, 64, 5, Material.RED_BED);
        final VillagerFeatureStandpointResolver resolver = new VillagerFeatureStandpointResolver();

        final Location bell = resolver.resolve(VillagerVillageFeatureKind.MEETING_WELL, world.world(), 0, 64, 0);
        final Location home = resolver.resolve(VillagerVillageFeatureKind.HOMESTEAD, world.world(), 5, 64, 5);

        assertNotNull(bell);
        assertEquals(64.0D, bell.getY());
        assertEquals(1.0D, Math.max(Math.abs(bell.getX() - 0.5D), Math.abs(bell.getZ() - 0.5D)));
        assertNotNull(home);
        assertNull(resolver.resolve(VillagerVillageFeatureKind.STORAGE, world.world(), 0, 64, 0));
        assertNull(resolver.resolve(VillagerVillageFeatureKind.MEETING_WELL, world.world(), 3, 64, 3));
    }

    @Test
    void refusesFeaturesSurroundedByWaterOrAir() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.set(0, 64, 0, Material.CHEST);
        final VillagerFeatureStandpointResolver resolver = new VillagerFeatureStandpointResolver();

        assertNull(resolver.resolve(VillagerVillageFeatureKind.STORAGE, world.world(), 0, 64, 0));
    }

    @Test
    void noFeatureDestinationStandsOnAPotOrHollowFixtureAboveGround() {
        for (Material fixture : new Material[]{Material.FLOWER_POT, Material.POTTED_DEAD_BUSH,
            Material.DECORATED_POT, Material.CAULDRON, Material.WATER_CAULDRON, Material.BREWING_STAND,
            Material.LANTERN, Material.SOUL_LANTERN, Material.CANDLE, Material.RED_CANDLE}) {
            final VillagerWorldFixture world = new VillagerWorldFixture();
            world.set(0, 64, 0, Material.CHEST);
            world.set(-1, 63, -1, fixture);
            world.set(-1, 62, -1, Material.STONE);
            assertNull(new VillagerFeatureStandpointResolver().resolve(VillagerVillageFeatureKind.STORAGE,
                world.world(), 0, 64, 0), fixture + " is a fixture, not a destination floor");
        }
    }

    @Test
    void standsOnNoFenceTopNoFloatingLogAndNoRoofOverTheFeature() {
        // core-opus, 2026-11-15: roams sent to a fence column's top, a stall's roof and floating logs stalled.
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.set(0, 64, 0, Material.BELL);
        // The bell hangs beside a fence column; the only other cell with support is a floating log over water.
        world.set(1, 63, 0, Material.OAK_FENCE);
        world.set(-1, 63, 0, Material.OAK_LOG);
        world.set(-1, 61, 0, Material.WATER);
        final VillagerFeatureStandpointResolver resolver = new VillagerFeatureStandpointResolver();
        assertNull(resolver.resolve(VillagerVillageFeatureKind.MEETING_WELL, world.world(), 0, 64, 0));

        // A roof beam two above it over open air is no stand point either; ground three out is.
        world.set(0, 65, 1, Material.SPRUCE_PLANKS);
        assertNull(resolver.resolve(VillagerVillageFeatureKind.MEETING_WELL, world.world(), 0, 64, 0));
        world.floor(62);
        world.floor(63);
        world.set(1, 63, 0, Material.OAK_FENCE);
        final Location stand = resolver.resolve(VillagerVillageFeatureKind.MEETING_WELL, world.world(), 0, 64, 0);
        assertNotNull(stand);
        assertEquals(64.0D, stand.getY(), "on the ground at the bell's own height, not on the roof");
        assertTrue(stand.getBlockX() != 1 || stand.getBlockZ() != 0, "not on the fence");
    }

    @Test
    void standsOnNoStallRoofHeldByFencesAndNoBeamLaidAcrossFences() {
        // core-opus, 04:57 watch: seven walks to the snow on a market stall's roof (grass, three spruce fences, stripped
        // spruce wood, snow) and four to a spruce log laid on two fences on cobblestone; nobody can stand on either.
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.floor(63);
        world.set(0, 64, 0, Material.CRAFTING_TABLE);
        // Every cell around the table at its level is walled off, so only the stall roof and the beam remain.
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                if (dx != 0 || dz != 0) {
                    world.set(dx, 64, dz, Material.COBBLESTONE);
                    world.set(dx, 65, dz, Material.COBBLESTONE);
                }
            }
        }
        // The stall: a fence under a roof block, snow on it a step above the table.
        world.set(1, 62, 0, Material.GRASS_BLOCK);
        world.set(1, 63, 0, Material.SPRUCE_FENCE);
        world.set(1, 64, 0, Material.STRIPPED_SPRUCE_WOOD);
        world.set(1, 65, 0, Material.SNOW);
        // The beam: a log on a fence on cobblestone, its top a step above the table.
        world.set(-1, 62, 0, Material.COBBLESTONE);
        world.set(-1, 63, 0, Material.SPRUCE_FENCE);
        world.set(-1, 64, 0, Material.SPRUCE_LOG);
        world.set(-1, 65, 0, Material.AIR);
        final VillagerFeatureStandpointResolver resolver = new VillagerFeatureStandpointResolver();
        assertNull(resolver.resolve(VillagerVillageFeatureKind.WORKSTATION, world.world(), 0, 64, 0),
            "no cell a body reaches on foot: the table has no stand point and is not roamed to");

        // Snow on the ground beside it is a stand point; snow on the roof still is not.
        world.set(0, 64, 2, Material.SNOW);
        world.set(0, 65, 2, Material.AIR);
        world.set(0, 63, 2, Material.GRASS_BLOCK);
        final Location stand = resolver.resolve(VillagerVillageFeatureKind.WORKSTATION, world.world(), 0, 64, 0);
        assertNotNull(stand);
        assertEquals(0, stand.getBlockX());
        assertEquals(2, stand.getBlockZ());
    }
}
