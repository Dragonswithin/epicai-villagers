package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerFarmWaterPlaces}: nothing is read before a ground reader is supplied; a ring with a
 * column unread gives no answer and is not read again within {@link VillagerFarmWaterPlaces#READ_TICKS}; a ring read
 * whole notes a place at a still source, which a new owner over the same database still knows and which
 * {@link VillagerFarmWaterPlaces#holds} confirms on the spot; a ring whose only water runs notes that there is no
 * place; and a note dropped is forgotten in the store. The ground is flat grass at 64 round a village at the
 * origin with no wall plan (ring from its defended radius of 48), one water column beyond the ring's inner edge.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerFarmWaterPlacesTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentCapture.Village village = new VillagerResidentCapture.Village(
        "village-a", this.world.world(), this.world.location(0, 64, 0), List.of());
    private boolean hole;

    @Test
    void aWholeReadNotesAPlaceAtStillWaterAndKeepsIt(final VillagerDatabase database) throws Exception {
        final VillagerFarmWaterPlaces places = this.places(database, "minecraft:water[level=0]");
        places.readOnWhenDue(this.village, 0L);
        assertFalse(places.reads());
        assertNull(places.note("village-a"), "no reader, nothing read");

        places.readGround(this::ground);
        this.hole = true;
        places.readOnWhenDue(this.village, 0L);
        assertNull(places.note("village-a"), "a ring with a column unread gives no answer");
        this.hole = false;
        places.readOnWhenDue(this.village, VillagerFarmWaterPlaces.READ_TICKS - 1L);
        assertNull(places.note("village-a"), "not read again before the next read is due");
        places.readOnWhenDue(this.village, VillagerFarmWaterPlaces.READ_TICKS);
        final VillagerFarmPlotStore.WaterNote note = places.note("village-a");
        assertEquals(VillagerFarmPlotStore.WaterState.PLACE, note.state());
        assertEquals(Optional.of(true), places.holds(this.village, note.site()));

        final VillagerFarmWaterPlaces again = this.places(database, "minecraft:water[level=0]");
        assertEquals(note, again.note("village-a"), "the note outlives the owner");
        again.drop("village-a");
        assertNull(again.note("village-a"));
        assertTrue(new VillagerFarmPlotStore(database).loadWaterNotes().isEmpty());
    }

    @Test
    void aRingWhoseOnlyWaterRunsHoldsNoPlace(final VillagerDatabase database) throws Exception {
        final VillagerFarmWaterPlaces places = this.places(database, "minecraft:water[level=3]");
        places.readGround(this::ground);
        places.readOnWhenDue(this.village, 0L);
        assertEquals(VillagerFarmPlotStore.WaterNote.none(), places.note("village-a"));
        assertFalse(places.places(this.village, this::ground).isEmpty());
    }

    @Test
    void waterPlotNoteDoesNotSelectReservedAnimalPenLand(final VillagerDatabase database) throws Exception {
        final var places=this.places(database,"minecraft:water[level=0]");
        places.reservedByPens(key->(x,z)->true);
        places.readGround(this::ground);
        places.readOnWhenDue(this.village,0);
        assertEquals(VillagerFarmPlotStore.WaterNote.none(),places.note("village-a"));
    }

    private Optional<VillagerFarmSites.Ground> ground(final World ignored, final int x, final int z) {
        if (this.hole && x == -60 && z == 0) {
            return Optional.empty();
        }
        return x == 62 && z == 0
            ? Optional.of(new VillagerFarmSites.Ground(64, "minecraft:water", false, false))
            : Optional.of(new VillagerFarmSites.Ground(64, "minecraft:grass_block", true, false));
    }

    private VillagerFarmWaterPlaces places(final VillagerDatabase database, final String water) {
        final VillagerFarmPlotSteps.Cells cells = new VillagerFarmPlotSteps.Cells() {
            @Override
            public Optional<String> blockData(final World cellWorld, final int x, final int y, final int z) {
                return Optional.of(water);
            }

            @Override
            public Optional<Integer> topY(final World cellWorld, final int x, final int z) {
                return Optional.of(64);
            }
        };
        return new VillagerFarmWaterPlaces(
            cells, key -> Optional.empty(), new VillagerFarmPlotStore(database), key -> List.of(), Logger.getLogger("test"));
    }
}
