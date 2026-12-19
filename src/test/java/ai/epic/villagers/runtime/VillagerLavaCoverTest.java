package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Exercises {@link VillagerLavaCover} ("Cover village lava", "Also can clean up player placed lava"):
 * open lava inside the village is covered by a free resident with a block it carries, nearest the centre first; lava
 * outside the village or far below it is left, a resident with no block covers nothing, and a guard on duty is never
 * taken. Core is {@link VillagerCoreApiFixture}; the column tops are a fake with lava beside the village's centre.
 */
final class VillagerLavaCoverTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView mason = VillagerResidentViews.view(this.world, 10, "stone_mason", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);

    private VillagerLavaCover cover(final int lavaX, final int lavaY) {
        final VillagerLavaCover cover = new VillagerLavaCover(this.core.worldActions, this.core.inventory, () -> Instant.EPOCH,
            Logger.getLogger("test"));
        cover.columns((w, x, z) -> Optional.of(x == lavaX && z == 0 ? new VillagerLavaCover.Top(lavaY, "minecraft:lava")
            : new VillagerLavaCover.Top(64, "minecraft:grass_block")));
        return cover;
    }

    @Test
    void openLavaInsideTheVillageIsCoveredWithABlockAResidentCarries() {
        // Live 2026-12-01 on the test server: a lava pool by Wallbrook's meeting well killed seven residents.
        this.core.inventory.carry(this.mason.actorId(), "minecraft:cobblestone", 4);
        final VillagerLavaCover cover = this.cover(12, 63);
        cover.tick(1L, VillagerResidentViews.capture(1L, this.mason), Set.of());
        final var place = this.core.worldActions.last();
        assertEquals(WorldActionKind.PLACE_BLOCK, place.kind());
        assertEquals("minecraft:lava", place.expectedBlockKey());
        assertEquals(Optional.of(new ItemKey("minecraft:cobblestone")), place.carriedItem());
        assertEquals(12, (int) Math.floor(place.target().x()));
        assertEquals(63, (int) Math.floor(place.target().y()));
        assertTrue(place.approach());
        assertTrue(cover.activeActorIds().contains(this.mason.actorId()));
        cover.tick(2L, VillagerResidentViews.capture(2L, this.mason), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "one cell at a time per village");
        this.core.worldActions.fail("protected");
        cover.tick(3L, VillagerResidentViews.capture(3L, this.mason), Set.of());
        assertTrue(cover.activeActorIds().isEmpty(), "a placement Core ends frees its resident");
        // Live 2026-12-01 on the test server: Yara's placements were refused five ticks running.
        cover.tick(4L, VillagerResidentViews.capture(4L, this.mason), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "the village waits after a failure");
    }

    @Test
    void aResidentCoreRefusesAsSuspendedIsPassedOverForAnother() {
        // Live 2026-12-01 on the test server: Owen was refused actor_body_processing_suspended every ten seconds.
        final VillagerResidentView other = VillagerResidentViews.view(this.world, 12, "farmer", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(this.mason.actorId(), "minecraft:cobblestone", 4);
        this.core.inventory.carry(other.actorId(), "minecraft:dirt", 4);
        this.core.worldActions.decide = request -> request.actorId().equals(this.mason.actorId())
            ? ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.UNAVAILABLE, "actor_body_processing_suspended", "test") : null;
        final VillagerLavaCover cover = this.cover(12, 63);
        cover.tick(1L, VillagerResidentViews.capture(1L, this.mason, other), Set.of());
        final long next = 1L + VillagerLavaCover.REFUSED_WAIT_TICKS;
        cover.tick(next, VillagerResidentViews.capture(next, this.mason, other), Set.of());
        assertEquals(other.actorId(), this.core.worldActions.last().actorId(), "the next resident covers instead");

        final VillagerLavaCover told = this.cover(12, 63);
        told.suspended(actorId -> actorId.equals(this.mason.actorId()));
        this.core.worldActions.submissions.clear();
        told.tick(1L, VillagerResidentViews.capture(1L, this.mason, other), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(other.actorId(), this.core.worldActions.last().actorId(), "one Core reports shed is not sent");
    }

    @Test
    void lavaFarBelowTheVillageAndAResidentWithNoBlockOrOnDutyCoverNothing() {
        this.cover(12, 30).tick(1L, VillagerResidentViews.capture(1L, this.mason), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "lava deep below the homes is not the village's");

        final VillagerLavaCover empty = this.cover(12, 63);
        empty.tick(1L, VillagerResidentViews.capture(1L, this.mason), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "no block carried, nothing to cover with");
        // Live 2026-12-01 on the test server: three villages found their lava, and no resident carried a block.
        final var wish = empty.wishes(this.mason.actorId());
        assertEquals(1, wish.size(), "it fetches blocks from the chests instead");
        assertEquals(ai.epic.villagers.api.VillagerWishPurpose.BUILDING, wish.getFirst().purpose());
        assertEquals(new ItemKey("minecraft:cobblestone"), wish.getFirst().preferred());
        assertEquals(1, wish.getFirst().wanted(), "one lava cell, one block");
        empty.tick(2L, VillagerResidentViews.capture(2L, this.mason), Set.of(this.mason.actorId()));
        assertEquals(1, empty.wishes(this.mason.actorId()).size(), "on its way to the chest it keeps the wish");

        final VillagerResidentView guard = VillagerResidentViews.view(this.world, 11, "guard", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, true);
        this.core.inventory.carry(guard.actorId(), "minecraft:cobblestone", 4);
        this.cover(12, 63).tick(1L, VillagerResidentViews.capture(1L, guard), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "a guard on duty keeps guarding");
    }
}
