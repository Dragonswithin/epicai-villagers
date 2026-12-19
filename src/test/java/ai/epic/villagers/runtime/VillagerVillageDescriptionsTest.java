package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageDescription;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.population.VillagerVillageNameStore;
import ai.epic.villagers.service.DefaultVillagerVillageService;
import ai.epic.villagers.service.VillagerResidentProfiles;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerVillageDescriptions}: a description gathers a village's place,
 * size, people, features, makes and lacks, nearest neighbour and oldest record from its sources;
 * professions are counted; a village with a crafting role lacks nothing and one without lacks what a
 * stand-in does not make; the village type follows the biome; directions are the eight compass
 * points with north toward negative Z; and an unknown village or an incomplete capture is refused.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerVillageDescriptionsTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 12, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observed, x, y, z) -> new Location(observed, x, y, z)
    );
    private VillagerResidentCapture capture;
    private final VillagerVillageDescriptions descriptions = new VillagerVillageDescriptions(
        () -> this.capture, this.catalog, new VillagerVillageDescriptions.Sources(
            village -> "minecraft:old_growth_spruce_taiga", observed -> 62,
            (observed, x, y, z) -> x == 14 ? Optional.empty() : Optional.of(x == 9 ? "minecraft:smithing_table" : "minecraft:composter"),
            village -> Optional.of(3), village -> Optional.of(17), village -> true, village -> 40, village -> false,
            village -> Optional.empty(), village -> "village-b".equals(village) ? Optional.of("Farholt") : Optional.empty()
        )
    );

    VillagerVillageDescriptionsTest() {
        final VillagerResidentView away = VillagerResidentViews.view(
            this.world, 300, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView neighbour = new VillagerResidentView(
            away.resident(), away.snapshot(), away.world(), away.position(), away.phase(), away.onDuty(),
            "village-b", this.world.location(308.0D, 64.0D, -300.0D)
        );
        this.capture = VillagerResidentViews.capture(40L, this.baker, this.farmer, neighbour);
    }

    @Test
    void aDescriptionGathersWhatVillagersHolds() {
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 8, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 3),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 13, 64, 3),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 9, 64, 4),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 11, 64, 4),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, this.world.worldId(), 14, 64, 4)
        ), 0L);

        final VillagerVillageDescription village = this.descriptions.describe("village-a",
            List.of(this.profile(this.baker, "baker", 5_000L), this.profile(this.farmer, "farmer", 2_000L))).value().orElseThrow();

        assertEquals("village-a", village.villageKey());
        assertEquals(Optional.empty(), village.name());
        assertEquals("minecraft:old_growth_spruce_taiga", village.biomeKey());
        assertEquals("taiga", village.villageType());
        assertEquals(2, village.heightAboveSeaLevel());
        assertEquals(48.0D, village.radiusBlocks());
        assertEquals(2, village.residents());
        assertEquals(Map.of("baker", 1, "farmer", 1), village.professions());
        assertEquals(Optional.of(3), village.houses());
        assertEquals(Optional.of(17), village.buildings());
        assertEquals(1, village.bells());
        assertTrue(village.gatherBuilding());
        assertEquals(2, village.storageChests());
        assertEquals(Map.of("minecraft:smithing_table", 1, "minecraft:composter", 1), village.workstations(),
            "a workstation in an unloaded chunk is left out");
        assertEquals(40, village.farmlandCells());
        assertEquals(Optional.empty(), village.wallColumns());
        assertEquals(List.of("baker"), village.crafterRoles());
        assertTrue(village.cannotMake().contains("minecraft:iron_pickaxe"), "a baker makes only bread");
        assertFalse(village.cannotMake().contains("minecraft:bucket"), "a stand-in makes the bucket");
        final VillagerVillageDescription.Neighbour nearest = village.nearest().orElseThrow();
        assertEquals("village-b", nearest.villageKey());
        assertEquals(Optional.of("Farholt"), nearest.name());
        assertEquals(Math.sqrt(300.0D * 300.0D * 2.0D), nearest.distanceBlocks(), 1.0E-6D);
        assertEquals("north-east", nearest.direction());
        assertEquals(Optional.of(Instant.ofEpochMilli(2_000L)), village.oldestResidentRecordedAt());
    }

    @Test
    void theNearestVillageIsFoundAmongEveryRecordedOneLoadedOrNot() {
        final List<VillagerResidentProfile> own = List.of(this.profile(this.baker, "baker", 5_000L));
        final List<VillagerResidentProfile> everyone = List.of(
            own.getFirst(),
            this.recorded("village-c", this.world.worldId() + ":100:64:0"),
            this.recorded("village-c", this.world.worldId() + ":102:64:0"),
            this.recorded("village-d", java.util.UUID.randomUUID() + ":10:64:0")
        );
        final VillagerVillageDescription.Neighbour nearest =
            this.descriptions.describe("village-a", own, everyone).value().orElseThrow().nearest().orElseThrow();
        assertEquals("village-c", nearest.villageKey(), "not in the capture, placed by its recorded beds; another world's is not");
        assertEquals("east", nearest.direction());
        assertTrue(nearest.distanceBlocks() > 60.0D && nearest.distanceBlocks() < 110.0D, "from the middle of its two beds: " + nearest.distanceBlocks());
        assertEquals(Map.of("village-c", 1), Map.of(nearest.villageKey(), 1));
        assertEquals(101.5D, VillagerVillageDescriptions.recordedCentres(everyone, this.world.worldId().toString()).get("village-c")[0]);
    }

    private VillagerResidentProfile recorded(final String villageKey, final String bedSlotKey) {
        final VillagerResidentProfile base = this.profile(this.baker, "farmer", 1L);
        return new VillagerResidentProfile(
            java.util.UUID.randomUUID(), "Other", base.actorId(), base.ownerKey(), bedSlotKey, "farmer", "farmer", "male",
            VillagerScheduleKind.STANDARD, villageKey, 1L
        );
    }

    @Test
    void anUnknownVillageIsNotFoundAndNothingIsReadBeforeACompleteCapture() {
        assertEquals("village_not_found", this.descriptions.describe("village-z", List.of()).code());
        this.capture = VillagerResidentCapture.incomplete(1L);
        assertEquals("resident_capture_incomplete", this.descriptions.describe("village-a", List.of()).code());
    }

    @Test
    void publicDescriptionUsesTheCapturedVillageAndItsRecordedProfessions(final VillagerDatabase database) throws Exception {
        final var roster = VillagerResidentRoster.load(database);
        roster.put(this.farmer.resident());
        final var profiles = new VillagerResidentProfiles(roster);
        final String key = profiles.all().getFirst().villageKey();
        final var observed = new VillagerResidentView(
            this.farmer.resident(), this.farmer.snapshot(), this.farmer.world(), this.farmer.position(),
            this.farmer.phase(), this.farmer.onDuty(), key, this.farmer.position());
        this.capture = VillagerResidentViews.capture(40L, observed);
        final var service = new DefaultVillagerVillageService(
            VillagerVillageNameStore.none(), profiles, () -> Optional.of(this.descriptions),
            (village, name) -> { }, Optional::empty, () -> true, Logger.getLogger("test"));

        final var description = service.description(key).value().orElseThrow();
        assertEquals(List.of(), description.crafterRoles());
        assertTrue(description.cannotMake().containsAll(List.of(
            "minecraft:copper_helmet", "minecraft:copper_chestplate", "minecraft:copper_leggings",
            "minecraft:copper_boots", "minecraft:saddle")));
    }

    @Test
    void professionsAreCountedAndCraftersDecideWhatAVillageLacks() {
        assertEquals(Map.of("farmer", 2, "guard", 1), VillagerVillageDescriptions.professionCounts(List.of("farmer", "guard", "farmer")));
        assertEquals(List.of("baker", "carpenter"), VillagerVillageDescriptions.crafterRoles(List.of("carpenter", "farmer", "baker")));
        assertEquals(List.of(), VillagerVillageDescriptions.cannotMake(List.of("farmer", "stone_mason")));
        final List<String> lacking = VillagerVillageDescriptions.cannotMake(List.of("farmer", "miner", "baker"));
        assertTrue(lacking.containsAll(List.of("minecraft:iron_pickaxe", "minecraft:shield", "minecraft:crossbow")));
        assertTrue(lacking.containsAll(List.of("minecraft:copper_helmet", "minecraft:copper_chestplate",
            "minecraft:copper_leggings", "minecraft:copper_boots", "minecraft:saddle")));
        assertFalse(lacking.contains("minecraft:copper_pickaxe"));
        assertTrue(lacking.stream().noneMatch(item -> VillagerCraftingRules.basic(new ai.epic.core.api.inventory.ItemKey(item))));
    }

    @Test
    void theVillageTypeFollowsTheBiomeAndDirectionsAreCompassPoints() {
        assertEquals("snowy", VillagerVillageDescriptions.villageType("minecraft:snowy_plains"));
        assertEquals("desert", VillagerVillageDescriptions.villageType("minecraft:desert"));
        assertEquals("savanna", VillagerVillageDescriptions.villageType("minecraft:savanna_plateau"));
        assertEquals("plains", VillagerVillageDescriptions.villageType("minecraft:meadow"));
        assertEquals("north", VillagerVillageDescriptions.direction(0.0D, -10.0D));
        assertEquals("east", VillagerVillageDescriptions.direction(10.0D, 1.0D));
        assertEquals("south-west", VillagerVillageDescriptions.direction(-10.0D, 10.0D));
        assertEquals("north-west", VillagerVillageDescriptions.direction(-10.0D, -9.0D));
    }

    private VillagerResidentProfile profile(final VillagerResidentView view, final String profession, final long createdAtMillis) {
        return new VillagerResidentProfile(
            view.resident().identityId(), view.resident().identityName(), view.actorId(), view.resident().owner().ownerKey(),
            view.resident().bedSlotKey(), profession, profession, "male", VillagerScheduleKind.STANDARD, "village-a", createdAtMillis
        );
    }
}
