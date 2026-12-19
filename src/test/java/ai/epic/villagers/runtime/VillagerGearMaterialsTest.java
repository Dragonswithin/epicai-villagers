package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGearMaterials}: while a guard wants a bow and arrows, the village's
 * carpenter keeps standing needs for string, feathers and flint, less what it carries; a village
 * whose guards want neither, or that has no crafter of a crafting role, keeps none.
 */
final class VillagerGearMaterialsTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView carpenter = VillagerResidentViews.view(
        this.world, 10, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView guard = VillagerResidentViews.view(
        this.world, 12, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
    );

    @Test
    void aCarpenterKeepsWhatItsGuardsGearTakes() {
        final List<VillagerWish> wants = List.of(
            new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.WEAPON,
                List.of(new ItemKey("minecraft:bow"), new ItemKey("minecraft:crossbow")), 1, 0, "a guard wants a bow or crossbow"),
            new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.AMMUNITION,
                List.of(new ItemKey("minecraft:arrow")), 32, 0, "a guard wants arrows"));
        final VillagerGearMaterials gear = new VillagerGearMaterials();
        gear.update(VillagerResidentViews.capture(1L, this.carpenter, this.guard),
            actorId -> ApiResult.success(actorId.equals(this.guard.actorId()) ? wants : List.of()),
            actorId -> Map.of(new ItemKey("minecraft:string"), 1, new ItemKey("minecraft:flint"), 4));

        final List<VillagerWish> needs = gear.needs(this.carpenter.actorId());
        assertEquals(List.of("minecraft:string", "minecraft:feather"),
            needs.stream().map(wish -> wish.accepted().getFirst().value()).toList(), "flint is carried already");
        assertEquals(2, needs.getFirst().missing());
        assertTrue(needs.stream().allMatch(wish -> wish.kind() == VillagerWishKind.NEED));
        assertTrue(gear.needs(this.guard.actorId()).isEmpty());

        gear.update(VillagerResidentViews.capture(2L, this.carpenter, this.guard), actorId -> ApiResult.success(List.of()), actorId -> Map.of());
        assertTrue(gear.needs(this.carpenter.actorId()).isEmpty(), "no guard wants gear");

        final VillagerResidentView forester = VillagerResidentViews.view(
            this.world, 14, "forester", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        gear.update(VillagerResidentViews.capture(3L, forester, this.guard),
            actorId -> ApiResult.success(actorId.equals(this.guard.actorId()) ? wants : List.of()), actorId -> Map.of());
        assertTrue(gear.needs(forester.actorId()).isEmpty(), "a stand-in makes no gear");
    }
}
