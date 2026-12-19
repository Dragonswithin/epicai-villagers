package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerFeatureChanges}: a village's first pass is a baseline; later a new
 * feature is added with the label it had when first seen, a vanished one is lost only while its
 * chunk is loaded, and homestead sightings never count.
 */
final class VillagerFeatureChangesTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerFeatureChanges changes = new VillagerFeatureChanges((kind, observed, x, y, z) -> "a chest at " + x);

    @Test
    void theFirstPassIsABaselineAndLaterPassesReportWhatCameAndWent() {
        final VillagerFeatureSighting chest = this.sighting(VillagerVillageFeatureKind.STORAGE, 4);
        final VillagerFeatureSighting bed = this.sighting(VillagerVillageFeatureKind.HOMESTEAD, 6);
        assertTrue(this.changes.observe("village-a", this.world.world(), List.of(chest, bed)).isEmpty());

        final VillagerFeatureSighting barrel = this.sighting(VillagerVillageFeatureKind.STORAGE, 20);
        final List<VillagerFeatureChanges.Change> added = this.changes.observe("village-a", this.world.world(), List.of(chest, barrel));
        assertEquals(1, added.size());
        assertTrue(added.getFirst().added());
        assertEquals("a chest at 20", added.getFirst().place().label());
        assertEquals(20.5D, added.getFirst().place().position().x());

        final List<VillagerFeatureChanges.Change> lost = this.changes.observe("village-a", this.world.world(), List.of(barrel));
        assertEquals(1, lost.size());
        assertFalse(lost.getFirst().added());
        assertEquals("a chest at 4", lost.getFirst().place().label());
    }

    @Test
    void aFeatureInAnUnloadedChunkIsKeptNotLost() {
        final VillagerFeatureSighting far = this.sighting(VillagerVillageFeatureKind.WORKSTATION, 40);
        this.changes.observe("village-a", this.world.world(), List.of(far));
        this.world.unloadedChunks.add("2,0");

        assertTrue(this.changes.observe("village-a", this.world.world(), List.of()).isEmpty());
        this.world.unloadedChunks.clear();
        assertEquals(1, this.changes.observe("village-a", this.world.world(), List.of()).size());
    }

    private VillagerFeatureSighting sighting(final VillagerVillageFeatureKind kind, final int x) {
        return new VillagerFeatureSighting(kind, this.world.worldId(), x, 64, 0);
    }
}
