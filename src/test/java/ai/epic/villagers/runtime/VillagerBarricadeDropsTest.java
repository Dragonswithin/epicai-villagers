package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionDrop;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Tests the exact item reservation and pickup lifecycle of {@link VillagerBarricadeDrops}
 * against the Core doubles of {@link VillagerCoreApiFixture}:
 * the original entity and break behind each pickup, bounded interruptions, and that a pickup Core ends for its server-pressure
 * pause is asked again without spending one of them.
 */
final class VillagerBarricadeDropsTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final List<LogRecord> logged = new ArrayList<>();
    private final ActorId amy = new ActorId(UUID.randomUUID());

    private VillagerBarricadeDrops drops() {
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(final LogRecord record) { VillagerBarricadeDropsTest.this.logged.add(record); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        this.core.inventory.droppedItems.add(new ItemKey("minecraft:dirt"));
        return new VillagerBarricadeDrops(this.core.inventory, this.core.workOutcomes(), logger);
    }

    private VillagerBreakYield broke(final VillagerBarricadeDrops drops) {
        final var original = new VillagerBreakYield(new WorldActionRequestId(UUID.randomUUID()),
            new WorldActionDrop(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), new ItemKey("minecraft:dirt"), 1));
        drops.broke(this.amy, "Amy", original, "1,64,1", 0L);
        return original;
    }

    private long warnings() {
        return this.logged.stream().filter(record -> record.getLevel() == Level.WARNING).count();
    }

    private static void tickDrops(final VillagerBarricadeDrops drops, final long tick,
                                  final Set<ActorId> breaking, final Set<ActorId> unavailable) {
        drops.tick(tick, breaking, unavailable, VillagerResidentCapture.incomplete(tick));
    }

    @Test
    void aFailedPickupIsTriedThreeTimesAndThenGivenUp() {
        final VillagerBarricadeDrops drops = this.drops();
        this.broke(drops);
        long tick = VillagerBarricadeDrops.SETTLE_TICKS;
        for (int attempt = 0; attempt < VillagerBarricadeDrops.ATTEMPTS; attempt++) {
            tickDrops(drops, tick, Set.of(), Set.of());
            this.core.inventory.failPickup("approach_timed_out");
            tick++;
        }
        tickDrops(drops, tick, Set.of(), Set.of());

        assertEquals(VillagerBarricadeDrops.ATTEMPTS, this.core.inventory.pickups.size());
        assertEquals(1L, this.warnings());
        assertTrue(drops.activeActorIds().isEmpty());
    }

    @Test
    void twoBlocksOfOneKindLyingAsTwoItemsAreBothPickedUp() {
        // Live 2026-11-15, the 22:06 dawn: ten breakers of a same-kind pair gained one block; the pickup took one item.
        final VillagerBarricadeDrops drops = this.drops();
        final var first = this.broke(drops);
        final var second = this.broke(drops);
        assertEquals(Set.of(first.stack().entityId(), second.stack().entityId()), drops.reservedItems());
        tickDrops(drops, VillagerBarricadeDrops.SETTLE_TICKS, Set.of(), Set.of());
        assertEquals(first.origin(), this.core.inventory.pickups.getLast().breakOrigin().orElseThrow());
        assertEquals(first.stack().entityId(), this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());
        assertEquals(1, this.core.inventory.pickups.getLast().maximumAmount());
        this.core.inventory.completePickup(1);
        tickDrops(drops, VillagerBarricadeDrops.SETTLE_TICKS + 1L, Set.of(), Set.of());
        assertEquals(Set.of(second.stack().entityId()), drops.reservedItems());
        assertEquals(2, this.core.inventory.pickups.size());
        assertEquals(second.origin(), this.core.inventory.pickups.getLast().breakOrigin().orElseThrow());
        assertEquals(second.stack().entityId(), this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());
        assertEquals(1, this.core.inventory.pickups.getLast().maximumAmount());
        this.core.inventory.completePickup(1);
        tickDrops(drops, VillagerBarricadeDrops.SETTLE_TICKS + 2L, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.count(this.amy, "minecraft:dirt"));
        assertTrue(drops.activeActorIds().isEmpty());
        assertTrue(drops.reservedItems().isEmpty());
        assertEquals(0L, this.warnings());
    }

    @Test
    void aCompletedPickupThatTookNothingRetiresItsOriginalAndIsNotAskedAgain() {
        // A full bag: Core completes the pickup with nothing taken, and the original stays on the ground.
        final VillagerBarricadeDrops drops = this.drops();
        final var first = this.broke(drops);
        final var second = this.broke(drops);
        tickDrops(drops, VillagerBarricadeDrops.SETTLE_TICKS, Set.of(), Set.of());
        assertEquals(first.stack().entityId(), this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());
        this.core.inventory.completePickup(0);
        tickDrops(drops, VillagerBarricadeDrops.SETTLE_TICKS + 1L, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.pickups.size());
        assertEquals(second.stack().entityId(), this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());
        this.core.inventory.completePickup(1);
        tickDrops(drops, VillagerBarricadeDrops.SETTLE_TICKS + 2L, Set.of(), Set.of());
        assertEquals(2, this.core.inventory.pickups.size(), "the first original is never asked for a second time");
        assertEquals(1, this.core.inventory.count(this.amy, "minecraft:dirt"));
        assertTrue(drops.activeActorIds().isEmpty());
    }

    @Test
    void aPickupCorePausedForServerPressureWaitsAndSpendsNoTry() {
        final VillagerBarricadeDrops drops = this.drops();
        this.broke(drops);
        long tick = VillagerBarricadeDrops.SETTLE_TICKS;
        for (int paused = 0; paused < 5; paused++) {
            tickDrops(drops, tick, Set.of(), Set.of());
            assertEquals(paused + 1, this.core.inventory.pickups.size());
            this.core.inventory.failPickup("planning_paused_for_server_pressure");
            tickDrops(drops, tick + 1L, Set.of(), Set.of());
            tickDrops(drops, tick + VillagerBarricadeDrops.PAUSED_RETRY_TICKS, Set.of(), Set.of());
            assertEquals(paused + 1, this.core.inventory.pickups.size(), "it waits before it asks again");
            tick += VillagerBarricadeDrops.PAUSED_RETRY_TICKS + 1L;
        }
        tickDrops(drops, tick, Set.of(), Set.of());
        this.core.inventory.completePickup(1);
        tickDrops(drops, tick + 1L, Set.of(), Set.of());

        assertEquals(0L, this.warnings());
        assertEquals(1, this.core.inventory.count(this.amy, "minecraft:dirt"));
        assertTrue(drops.activeActorIds().isEmpty());
    }

    @Test
    void aPickupRefusedWhileAnotherRequestHasTheBreakerSpendsNoTry() {
        // Live 2026-11-15 on the new world: Kara, Neil and Wesley each lost their door's blocks after three refusals,
        // actor_navigation_active.
        final VillagerBarricadeDrops drops = this.drops();
        this.broke(drops);
        this.core.inventory.pickupRefusal = "actor_navigation_active";
        long tick = VillagerBarricadeDrops.SETTLE_TICKS;
        for (int refused = 0; refused < 5; refused++) {
            tickDrops(drops, tick, Set.of(), Set.of());
            tick += VillagerBarricadeDrops.PAUSED_RETRY_TICKS + 1L;
        }
        assertEquals(0L, this.warnings(), "five refusals while busy are no tries");
        this.core.inventory.pickupRefusal = null;
        tickDrops(drops, tick, Set.of(), Set.of());
        this.core.inventory.completePickup(1);
        tickDrops(drops, tick + 1L, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.count(this.amy, "minecraft:dirt"));
        assertTrue(drops.activeActorIds().isEmpty());
    }

    @Test
    void aLostOriginalAndAPreemptedSecondApproachNeverCollectLooseDirt() {
        final var drops = this.drops();
        final var first = this.broke(drops);
        final var second = this.broke(drops);
        tickDrops(drops, 20L, Set.of(), Set.of());
        assertEquals(first.stack().entityId(), this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());
        this.core.inventory.failPickup("item_gone");
        tickDrops(drops, 21L, Set.of(), Set.of());
        assertEquals(second.stack().entityId(), this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());
        tickDrops(drops, 22L, Set.of(), Set.of(this.amy));
        assertEquals(List.of(this.core.inventory.lastPickupId()), this.core.inventory.cancelled);
        tickDrops(drops, 250L, Set.of(), Set.of());
        assertTrue(drops.activeActorIds().isEmpty());
        assertEquals(2, this.core.inventory.pickupsAsked);
        assertEquals(0, this.core.inventory.count(this.amy, "minecraft:dirt"));
    }

    @Test
    void aPauseThatOutlastsTheDropIsGivenUp() {
        final VillagerBarricadeDrops drops = this.drops();
        this.broke(drops);
        long tick = VillagerBarricadeDrops.PAUSED_GIVE_UP_TICKS;
        for (int attempt = 0; attempt < VillagerBarricadeDrops.ATTEMPTS; attempt++) {
            tickDrops(drops, tick, Set.of(), Set.of());
            this.core.inventory.failPickup("planning_paused_for_server_pressure");
            tick++;
        }
        tickDrops(drops, tick, Set.of(), Set.of());

        assertEquals(1L, this.warnings());
        assertTrue(drops.activeActorIds().isEmpty());
    }
}
