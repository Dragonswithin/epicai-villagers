package ai.epic.villagers.command;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerWishLines}: the exact lines of {@code /epicaivillagers wishes}, with what fills each wish
 * named by its kind, and a resident whose wishlist or body cannot be read said to be so.
 */
final class VillagerWishLinesTest {
    private static final VillagerResident TAM = new VillagerResident(
        new VillageBedOwnerKey(VillagerCoreApiFixture.WORLD_ID, 4, 64, 0, "farmer", "male"), UUID.randomUUID(), "Tam",
        VillagerScheduleKind.STANDARD, 0L);

    @Test
    void namesWhatItCarriesAndWhatFillsEachWish() {
        final List<VillagerWish> wishes = List.of(
            new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.FOOD, List.of(new ItemKey("minecraft:bread")), 4, 1, "a farmer needs food"),
            new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL,
                List.of(new ItemKey("minecraft:stone_hoe"), new ItemKey("minecraft:wooden_hoe")), 1, 0, "a farmer needs a hoe"),
            new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.TOOL, List.of(new ItemKey("minecraft:shears")), 1, 0, "it shears"));

        assertEquals(List.of(
            "Tam (farmer): 3 wishes",
            "- carries: {minecraft:bread=1, minecraft:dirt=7}",
            "- need food any food 1/4: a farmer needs food",
            "- need tool any hoe 0/1: a farmer needs a hoe",
            "- want tool minecraft:shears 0/1: it shears"
        ), VillagerWishLines.of(TAM, ApiResult.success(wishes),
            Optional.of(Map.of(new ItemKey("minecraft:dirt"), 7, new ItemKey("minecraft:bread"), 1))));
    }

    @Test
    void saysWhatCannotBeRead() {
        assertEquals(List.of("Tam (farmer): 0 wishes", "- carries: not known (no body to read)"),
            VillagerWishLines.of(TAM, ApiResult.success(List.of()), Optional.empty()));
        assertEquals(List.of("Tam: wishlist unavailable (villagers_runtime_not_started)."), VillagerWishLines.of(TAM,
            ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started", "The runtime has not started."), Optional.empty()));
    }
}
