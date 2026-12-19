package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.mannequin.MannequinPresentation;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerResidentPresentation}: name tag, profession, skin, and label mode. */
final class VillagerResidentPresentationTest {
    private final VillagerResident miner = new VillagerResident(
        new VillageBedOwnerKey(VillagerCoreApiFixture.WORLD_ID, 1, 64, 1, "master_miner", "female"),
        UUID.randomUUID(), "Bryn", VillagerScheduleKind.STANDARD, 0L
    );

    @Test
    void showsTheNameAndProfessionOnTheNameTagWithTheFamilySkin() {
        final VillagerSkinCatalog skins = VillagerSkinFixtures.catalog("miner:female:miner-female-01");

        final MannequinPresentation presentation = new VillagerResidentPresentation(skins).of(this.miner);

        assertEquals("Bryn", presentation.displayName());
        assertEquals("Master Miner", presentation.secondaryText().orElseThrow());
        assertTrue(presentation.primaryVisible());
        assertEquals(skins.pool("miner", "female").getFirst().skin(), presentation.skin().orElseThrow());
    }

    @Test
    void movesTheNameIntoTheLabelWhenPerPlayerLabelsAreOn() {
        final VillagerResidentPresentation labels = new VillagerResidentPresentation(VillagerSkinCatalog.empty(), true);

        final MannequinPresentation presentation = labels.of(this.miner);

        assertFalse(presentation.primaryVisible());
        assertTrue(presentation.secondaryText().isEmpty());
        assertTrue(presentation.skin().isEmpty());
        assertEquals("Bryn\nMaster Miner", labels.labelText(this.miner));
    }
}
