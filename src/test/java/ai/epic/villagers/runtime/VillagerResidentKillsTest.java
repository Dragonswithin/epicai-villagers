package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerKill;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerResidentDirectory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerResidentKills}: a resident's kill of a hostile mob, from Core's {@code actor_killed}, is told to
 * its village; a passive animal, an unknown killer and any other event are not.
 */
final class VillagerResidentKillsTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView guard = VillagerResidentViews.view(this.world, 10, "guard", VillagerScheduleKind.DAY_GUARD,
        VillagerDailyPhase.ACTIVE, true);
    private final List<String> told = new ArrayList<>();
    private final List<String> said = new ArrayList<>();
    private final VillagerResidentKills kills = new VillagerResidentKills(() -> VillagerResidentViews.capture(1L, this.guard),
        new VillagerResidentDirectory(), this.listening());

    /** A logger that keeps what it is told, for the kill's line. */
    private java.util.logging.Logger listening() {
        final java.util.logging.Logger logger = java.util.logging.Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                VillagerResidentKillsTest.this.said.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return logger;
    }

    @Test
    void aResidentsKillOfAHostileMobIsToldToItsVillage() {
        final List<VillagerKill> seen = new ArrayList<>();
        this.kills.onKills((village, kill) -> {
            this.told.add(village);
            seen.add(kill);
        });
        this.kills.onEvent(this.event("minecraft:zombie", Optional.of(this.guard.actorId()), VillagerResidentKills.CODE));
        this.kills.onEvent(this.event("minecraft:cow", Optional.of(this.guard.actorId()), VillagerResidentKills.CODE));
        this.kills.onEvent(this.event("minecraft:zombie", Optional.of(ai.epic.core.api.actor.ActorId.random()), VillagerResidentKills.CODE));
        this.kills.onEvent(this.event("minecraft:zombie", Optional.of(this.guard.actorId()), "bed_entered"));

        assertEquals(List.of("village-a"), this.told);
        assertEquals(this.guard.resident().identityId(), seen.getFirst().identityId());
        assertEquals("minecraft:zombie", seen.getFirst().entityTypeKey());
        assertEquals(12.5D, seen.getFirst().x(), 1.0E-9D);
        assertTrue(VillagerResidentKills.HOSTILE.contains("minecraft:skeleton"));
        // Minds, as director, 2026-11-15: each kill is said in the ordinary log, so a guard's spider can be seen.
        assertEquals(List.of(this.guard.resident().identityName() + " of village village-a killed a zombie at 12,64,0."), this.said);
    }

    private CoreEvent event(final String type, final Optional<ai.epic.core.api.actor.ActorId> killer, final String code) {
        return new CoreEvent(1L, CoreEventKind.CONTROL, killer, Optional.of(UUID.randomUUID().toString()), code, 1L, Instant.EPOCH,
            Optional.of(new CoreEventDetail.ActorKill(type, UUID.randomUUID(), this.world.worldId(), 12.5D, 64.0D, 0.5D, "minecraft:mob_attack")),
            UUID.randomUUID());
    }
}
