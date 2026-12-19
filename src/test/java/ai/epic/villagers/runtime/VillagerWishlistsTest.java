package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerWishlists}: before the first refresh a resident's list is
 * unavailable and a stranger's not found; a refresh reads each captured resident's inventory and
 * works out its wishes, refreshing again only after {@link VillagerWishlists#REFRESH_TICKS}; and a
 * resident no longer captured reads as not observed. Optional food-priority checks use the same
 * refreshed personal needs while a full wishlist still reflects current work materials.
 */
final class VillagerWishlistsTest {
    @Test
    void surplusBreadAndGuestBedFoodChecksUseTheCurrentMealNeedWithoutReadingWorkMaterials() {
        final var core = new VillagerCoreApiFixture();
        final var world = new VillagerWorldFixture();
        final var baker = VillagerResidentViews.view(world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var builder = VillagerResidentViews.view(world, 12, "mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var village = VillagerResidentViews.capture(1, baker, builder);
        final int[] workReads = {0};
        final var work = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(VillagerSurplusBread.WHEAT), 3, 0, "wheat for a work order");
        final var lists = new VillagerWishlists(core.inventory, actor -> true, actor -> {
            workReads[0]++;
            return List.of(work);
        });
        final Predicate<ActorId> needsFood = lists::needsFood;
        final var surplus = new VillagerSurplusBread();
        surplus.supplies((view, item) -> 64, view -> true, needsFood);
        assertEquals(false, needsFood.test(builder.actorId()), "no observation at startup");
        core.inventory.carry(baker.actorId(), "minecraft:bread", VillagerNeedsPolicy.FOOD_NEEDED);
        core.inventory.carry(builder.actorId(), "minecraft:bread", VillagerNeedsPolicy.FOOD_NEEDED);
        lists.tick(1, village);
        assertTrue(village.residents().stream().noneMatch(view -> needsFood.test(view.actorId())), "a FOOD want permits optional work");
        assertEquals(VillagerSurplusBread.BATCH, surplus.bake(baker, village, Map.of()).orElseThrow());
        core.inventory.carry(builder.actorId(), "minecraft:bread", 0);
        assertEquals(false, needsFood.test(builder.actorId()), "personal wishes change on the ordinary refresh");
        lists.tick(1 + VillagerWishlists.REFRESH_TICKS, village);
        assertTrue(needsFood.test(builder.actorId()));
        assertTrue(surplus.bake(baker, village, Map.of()).isEmpty(), "a true food need still stops the baker");
        assertEquals(0, workReads[0], "neither optional decision needs a job supplier");
        assertTrue(lists.wishes(builder.actorId()).value().orElseThrow().contains(work));
        assertEquals(1, workReads[0], "the full current work wish is still public");
        lists.tick(1 + 2 * VillagerWishlists.REFRESH_TICKS, VillagerResidentViews.capture(2, baker));
        assertEquals(false, needsFood.test(builder.actorId()), "the prior resident has left the capture");
    }

    @Test
    void groundDoorDemandUsesTheSameCurrentRoleWantsWithoutProjectingAnyJobMaterials() {
        final var core = new VillagerCoreApiFixture();
        final var world = new VillagerWorldFixture();
        final var farmer = VillagerResidentViews.view(world,10,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        final var forester = VillagerResidentViews.view(world,12,"forester",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        final var guard = VillagerResidentViews.view(world,18,"guard",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        final int[] extraReads = {0};
        final var lists = new VillagerWishlists(core.inventory, actor -> true, actor -> {
            extraReads[0]++;
            return java.util.List.of(new ai.epic.villagers.api.VillagerWish(ai.epic.villagers.api.VillagerWishKind.NEED,
                VillagerWishPurpose.BUILDING,ai.epic.villagers.role.VillagerNeedsPolicy.BARRICADE_BLOCKS,5,0,"for a repair"));
        });
        final var capture = VillagerResidentViews.capture(1,farmer,forester,guard);
        assertEquals(0,lists.missingDoorBlocks("village-a",capture));
        core.inventory.carry(forester.actorId(),"minecraft:dirt",1);
        lists.tick(1,capture);
        int publicTotal = capture.residents().stream().flatMap(view -> lists.wishes(view.actorId()).value().orElseThrow().stream())
            .filter(ai.epic.villagers.role.VillagerNeedsPolicy::doorBlocks).mapToInt(ai.epic.villagers.api.VillagerWish::missing).sum();
        assertEquals(3,publicTotal);
        assertEquals(3,extraReads[0]);
        assertEquals(publicTotal,lists.missingDoorBlocks("village-a",capture));
        assertEquals(0,lists.missingDoorBlocks("another-village",capture));
        assertEquals(2,lists.missingDoorBlocks("village-a",VillagerResidentViews.capture(2,farmer)));
        core.inventory.carry(farmer.actorId(),"minecraft:oak_planks",2);
        assertEquals(publicTotal,lists.missingDoorBlocks("village-a",capture));
        lists.tick(1+VillagerWishlists.REFRESH_TICKS,capture);
        assertEquals(1,lists.missingDoorBlocks("village-a",capture));
        lists.stop();
        assertEquals(0,lists.missingDoorBlocks("village-a",capture));
        assertEquals(3,extraReads[0],"Only the three explicit public reads should ask dynamic job owners");
    }

    @Test
    void refreshesFromWhatEachResidentCarries() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView farmer = VillagerResidentViews.view(
            world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerWishlists lists = new VillagerWishlists(core.inventory, Set.of(farmer.actorId())::contains);

        assertEquals("resident_capture_incomplete", lists.wishes(farmer.actorId()).code());
        assertEquals(ApiOutcome.NOT_FOUND, lists.wishes(ActorId.random()).outcome());

        lists.tick(1L, VillagerResidentViews.capture(1L, farmer));
        assertTrue(lists.wishes(farmer.actorId()).value().orElseThrow().stream()
            .anyMatch(wish -> wish.purpose() == VillagerWishPurpose.TOOL));

        core.inventory.carry(farmer.actorId(), "minecraft:stone_hoe", 1);
        lists.tick(2L, VillagerResidentViews.capture(2L, farmer));
        assertTrue(lists.wishes(farmer.actorId()).value().orElseThrow().stream()
            .anyMatch(wish -> wish.purpose() == VillagerWishPurpose.TOOL));
        lists.tick(1L + VillagerWishlists.REFRESH_TICKS, VillagerResidentViews.capture(3L, farmer));
        assertTrue(lists.wishes(farmer.actorId()).value().orElseThrow().stream()
            .noneMatch(wish -> wish.purpose() == VillagerWishPurpose.TOOL));

        core.inventory.carry(farmer.actorId(), "minecraft:stone_hoe", 0);
        core.inventory.unreadable.add(farmer.actorId());
        lists.tick(1L + 2L * VillagerWishlists.REFRESH_TICKS, VillagerResidentViews.capture(4L, farmer));
        assertTrue(lists.wishes(farmer.actorId()).value().orElseThrow().stream()
            .noneMatch(wish -> wish.purpose() == VillagerWishPurpose.TOOL), "an unreadable body keeps its last wishes");
        core.inventory.unreadable.clear();
        lists.tick(1L + 3L * VillagerWishlists.REFRESH_TICKS, VillagerResidentViews.capture(5L, farmer));
        assertTrue(lists.wishes(farmer.actorId()).value().orElseThrow().stream()
            .anyMatch(wish -> wish.purpose() == VillagerWishPurpose.TOOL));
        lists.tick(1L + 4L * VillagerWishlists.REFRESH_TICKS, VillagerResidentViews.capture(6L));
        assertEquals("resident_not_observed", lists.wishes(farmer.actorId()).code());
        assertTrue(core.inventory.snapshotReads.isEmpty(), "role needs only require available material quantities");
        assertEquals(Map.of(farmer.actorId(), 4), core.inventory.aggregateReads);
    }
}
