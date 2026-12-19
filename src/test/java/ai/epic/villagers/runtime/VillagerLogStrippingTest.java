package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Exercises {@link VillagerLogStripping} (in the question dialog: stripped logs "Vanilla way", "logs are
 * stripped with an axe"): while a repair waits on a stripped log, a free resident with an axe and the log sets it down
 * beside it, strips it and takes it up again, each a Core step after the last one's receipt; without the log it fetches
 * some, and with no repair waiting nothing is done. Core is {@link VillagerCoreApiFixture}; the ground beside the
 * resident is open with stone under it.
 */
final class VillagerLogStrippingTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView mason = VillagerResidentViews.view(this.world, 10, "stone_mason", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);
    private final Set<ItemKey> waiting = new HashSet<>();

    private VillagerLogStripping stripping() {
        final VillagerLogStripping stripping = new VillagerLogStripping(this.core.worldActions, this.core.inventory,
            village -> Set.copyOf(this.waiting), () -> Instant.EPOCH, Logger.getLogger("test"));
        final int feet = this.mason.position().getBlockY();
        stripping.blocks((w, x, y, z) -> Optional.of(y >= feet ? "minecraft:air" : "minecraft:stone"));
        return stripping;
    }

    private void done() {
        final var request = this.core.worldActions.last();
        this.core.worldActions.receipts.put(request.requestId(), new WorldActionReceipt(request.requestId(), request.actorId(),
            request.kind(), request.target(), request.expectedBlockKey(), "minecraft:air", Map.of(), "world-fixture", Instant.EPOCH));
    }

    @Test
    void aStrippedLogARepairWaitsOnIsSetDownStrippedAndTakenUpWithAnAxe() {
        this.waiting.add(new ItemKey("minecraft:stripped_oak_log"));
        this.core.inventory.carry(this.mason.actorId(), "minecraft:iron_axe", 1);
        this.core.inventory.carry(this.mason.actorId(), "minecraft:oak_log", 2);
        final VillagerLogStripping stripping = this.stripping();
        stripping.tick(1L, VillagerResidentViews.capture(1L, this.mason), Set.of());
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:air", this.core.worldActions.last().expectedBlockKey());
        assertEquals(Optional.of(new ItemKey("minecraft:oak_log")), this.core.worldActions.last().carriedItem());
        assertTrue(stripping.activeActorIds().contains(this.mason.actorId()));
        this.done();
        stripping.tick(2L, VillagerResidentViews.capture(2L, this.mason), Set.of());
        assertEquals(WorldActionKind.USE_ITEM_ON_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:oak_log", this.core.worldActions.last().expectedBlockKey());
        assertEquals(Optional.of(new ItemKey("minecraft:iron_axe")), this.core.worldActions.last().carriedItem());
        this.done();
        stripping.tick(3L, VillagerResidentViews.capture(3L, this.mason), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:stripped_oak_log", this.core.worldActions.last().expectedBlockKey());
        this.core.worldActions.complete();
        stripping.tick(4L, VillagerResidentViews.capture(4L, this.mason), Set.of());
        assertEquals(3, this.core.worldActions.submissions.size(), "three steps, then done");
        assertTrue(stripping.activeActorIds().isEmpty());
    }

    @Test
    void withNoLogItFetchesSomeAndWithNoRepairWaitingOrFailedItWaits() {
        this.core.inventory.carry(this.mason.actorId(), "minecraft:stone_axe", 1);
        final VillagerLogStripping stripping = this.stripping();
        stripping.tick(1L, VillagerResidentViews.capture(1L, this.mason), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "no repair waits on a stripped log");
        assertTrue(stripping.wishes(this.mason.actorId()).isEmpty());

        this.waiting.add(new ItemKey("minecraft:stripped_spruce_log"));
        stripping.tick(2L, VillagerResidentViews.capture(2L, this.mason), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(new ItemKey("minecraft:spruce_log"), stripping.wishes(this.mason.actorId()).getFirst().preferred());

        this.core.inventory.carry(this.mason.actorId(), "minecraft:spruce_log", 1);
        stripping.tick(3L, VillagerResidentViews.capture(3L, this.mason), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        this.core.worldActions.fail("protected");
        stripping.tick(4L, VillagerResidentViews.capture(4L, this.mason), Set.of());
        stripping.tick(5L, VillagerResidentViews.capture(5L, this.mason), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "a failed step makes the village wait");
    }
}
