package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerVillagePlace;
import ai.epic.villagers.api.VillagerVillageSnapshot;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerVillageSnapshots}: a village's snapshot carries its defended area,
 * its surveyed features in kind order with their labels, a homestead for each recorded resident
 * naming its owner, its alarm, and the name a consumer stored for it; a village no observed resident lives in is not found, and
 * nothing is read before a complete capture.
 */
final class VillagerVillageSnapshotsTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observed, x, y, z) -> new Location(observed, x, y, z)
    );
    private VillagerResidentCapture capture = VillagerResidentViews.capture(40L, this.baker);
    private final java.util.Map<String, String> names = new java.util.HashMap<>();
    private final VillagerVillageSnapshots snapshots = new VillagerVillageSnapshots(
        () -> this.capture, this.catalog, villageKey -> Optional.empty(), () -> Set.of("village-a"),
        (kind, observed, x, y, z) -> kind == VillagerVillageFeatureKind.MEETING_WELL ? "the village bell" : "a chest",
        village -> Optional.ofNullable(this.names.get(village))
    );

    @Test
    void aSnapshotCarriesTheAreaFeaturesHomesteadsAndAlarm() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 3),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 8, 64, 0)
        ), 0L);

        final VillagerVillageSnapshot village = this.snapshots.snapshot("village-a", List.of(this.profile())).value().orElseThrow();

        assertEquals(8.0D, village.center().x());
        assertEquals(48.0D, village.radiusBlocks());
        assertTrue(village.alarmed());
        assertEquals(40L, village.capturedTick());
        assertEquals(List.of(VillagerVillageFeatureKind.MEETING_WELL, VillagerVillageFeatureKind.STORAGE,
            VillagerVillageFeatureKind.HOMESTEAD), village.places().stream().map(VillagerVillagePlace::kind).toList());
        assertEquals("the village bell", village.places().getFirst().label());
        final VillagerVillagePlace home = village.places().getLast();
        assertEquals("Resident10's home", home.label());
        assertEquals(Optional.of(this.baker.resident().identityId()), home.ownerIdentityId());
        assertEquals(10.5D, home.position().x());
        assertTrue(village.contains(home.position()));
        assertFalse(village.contains(new WorldPosition(this.world.worldId(), "minecraft:overworld", 200.0D, 64.0D, 0.0D, 0.0F, 0.0F)));
    }

    @Test
    void aSnapshotCarriesTheNameAConsumerStored() {
        assertEquals(Optional.empty(), this.snapshots.snapshot("village-a", List.of(this.profile())).value().orElseThrow().name());
        this.names.put("village-a", "Hollowmere");
        assertEquals(Optional.of("Hollowmere"),
            this.snapshots.snapshot("village-a", List.of(this.profile())).value().orElseThrow().name());
    }

    @Test
    void anUnknownVillageIsNotFoundAndNothingIsReadBeforeACompleteCapture() {
        assertEquals("village_not_found", this.snapshots.snapshot("village-z", List.of()).code());
        this.capture = VillagerResidentCapture.incomplete(1L);
        assertEquals("resident_capture_incomplete", this.snapshots.snapshot("village-a", List.of()).code());
    }

    @Test
    void blockNamesTakeTheirArticle() {
        assertEquals("a smithing table", VillagerVillageSnapshots.article("smithing table"));
        assertEquals("an anvil", VillagerVillageSnapshots.article("anvil"));
    }

    private VillagerResidentProfile profile() {
        return new VillagerResidentProfile(
            this.baker.resident().identityId(), this.baker.resident().identityName(), this.baker.actorId(),
            this.baker.resident().owner().ownerKey(), this.baker.resident().bedSlotKey(), "baker", "Baker", "male",
            VillagerScheduleKind.STANDARD, "village-a", 0L
        );
    }
}
