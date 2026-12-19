package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Perch readings survive a restart: {@link VillagerPerchedStore} keeps them and {@link VillagerPerchExit#remember}
 * keeps the original character out of work across an absent body. Actor-only legacy rows must earn a
 * new hold from current terrain; replacement on the same bed cannot inherit a saved or running route.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerPerchedStoreTest {
    private final Logger logger = Logger.getLogger("test");

    @Test
    void aPerchReadingIsKeptUntilItIsForgotten(final VillagerDatabase database) {
        final VillagerPerchedStore store = new VillagerPerchedStore(database, this.logger);
        final ActorId pearl = new ActorId(UUID.randomUUID());
        final ActorId william = new ActorId(UUID.randomUUID());
        final UUID world = UUID.randomUUID(), character = UUID.randomUUID();
        store.put(pearl, world, character);
        store.put(william, world, UUID.randomUUID());
        store.remove(william);
        assertEquals(Map.of(pearl, new VillagerPerchedStore.Reading(world, Optional.of(character))),
            new VillagerPerchedStore(database, this.logger).load());
    }

    @Test
    void aRestartedPerchExitHoldsEveryRememberedResidentBeforeAnyRead(final VillagerDatabase database) throws IOException {
        // Pearl, still in the ravine, was given a far dirt-pit order after a restart on the test server.
        final var world = new VillagerWorldFixture();
        final var pearl = VillagerResidentViews.view(world, 8, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var roster = VillagerResidentRoster.load(database);
        roster.put(pearl.resident());
        final var store = new VillagerPerchedStore(database, this.logger);
        store.put(pearl.actorId(), world.worldId(), pearl.resident().identityId());
        final var removed = ActorId.random();
        store.put(removed, world.worldId(), UUID.randomUUID());
        final var core = new VillagerCoreApiFixture();
        final var exit = new VillagerPerchExit(core.navigation, core.outcomes(),
            (ignored, x, y, z) -> Optional.of(y < 64 ? "minecraft:stone" : "minecraft:air"), actorId -> OptionalDouble.of(20.0D),
            actorId -> Optional.of(ai.epic.core.api.state.ActorPose.STANDING), view -> 6.0D, actorId -> Map.of(), Instant::now, this.logger);
        exit.remember(new VillagerPerchedStore(database, this.logger), VillagerResidentRoster.load(database));
        final var noBoundBodies = VillagerResidentViews.capture(1L);
        exit.tick(1L, noBoundBodies, Set.of());
        assertEquals(Set.of(pearl.actorId()), exit.perchedActorIds(), "only the missing original resident still has a roster row");

        final var returned = VillagerResidentViews.capture(101L, pearl);
        final var excludedFromWork = new HashSet<ActorId>();
        exit.withholdFromWork(excludedFromWork, returned);
        assertEquals(Set.of(pearl.actorId()), excludedFromWork, "ordinary work must not win the race with the first read");
        assertEquals(Set.of(pearl.actorId()), store.load().keySet(), "a confirmed departure is cleared from disk as well");
        exit.tick(101L, returned, Set.of());
        assertTrue(exit.perchedActorIds().isEmpty(), "the actual open ground clears the hold");
        assertTrue(store.load().isEmpty());
        assertTrue(core.navigation.submissions.isEmpty());
    }
    @Test
    void anUnstampedBedActorRequiresCurrentTerrainBeforeItsFirstWorkExclusion(final VillagerDatabase database) throws IOException {
        final var world = new VillagerWorldFixture();
        final var person = VillagerResidentViews.view(world, 8, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var roster = VillagerResidentRoster.load(database);
        roster.put(person.resident());
        final var store = new VillagerPerchedStore(database, this.logger);
        final var core = new VillagerCoreApiFixture();
        for (boolean onLedge : java.util.List.of(false, true)) {
            // The old live writer used positional REPLACE, even when rolling back over a newer reading.
            store.put(person.actorId(), world.worldId(), UUID.randomUUID());
            database.write(connection -> {
                try (var row = connection.prepareStatement("INSERT OR REPLACE INTO perched_residents VALUES (?,?)")) {
                    row.setString(1, person.actorId().value().toString());
                    row.setString(2, world.worldId().toString());
                    row.executeUpdate();
                }
            });
            assertTrue(store.load().get(person.actorId()).character().isEmpty());
            final var exit = this.exit(core, onLedge);
            exit.remember(store, roster);
            exit.beforeWork(VillagerResidentViews.capture(1));
            assertTrue(exit.perchedActorIds().isEmpty(), "an unknown character cannot reserve the old bed actor");
            final var bound = VillagerResidentViews.capture(2, person);
            exit.beforeWork(bound);
            final var held = new HashSet<ActorId>();
            exit.withholdFromWork(held, bound);
            assertEquals(onLedge ? Set.of(person.actorId()) : Set.of(), held);
            assertEquals(held, exit.perchedActorIds(), "actual work holders and the report must agree");
            if (onLedge) {
                assertEquals(Optional.of(person.resident().identityId()), store.load().get(person.actorId()).character());
            } else {
                assertTrue(store.load().isEmpty(), "Sadie on ordinary ground clears the unowned legacy row");
            }
            assertTrue(core.navigation.submissions.isEmpty(), "the migration only reads the current body and terrain");
            exit.stop();
        }
    }

    @Test
    void aReplacementAtTheSameBedDoesNotAdoptTheDeadCharactersRouteOrCooldown(final VillagerDatabase database) throws IOException {
        final var world = new VillagerWorldFixture();
        final var imogen = VillagerResidentViews.view(world, 8, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var sadie = VillagerResidentViews.view(world, 8, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        assertEquals(imogen.actorId(), sadie.actorId());
        final var roster = VillagerResidentRoster.load(database);
        roster.put(imogen.resident());
        final var store = new VillagerPerchedStore(database, this.logger);
        store.put(imogen.actorId(), world.worldId(), imogen.resident().identityId());
        final var core = new VillagerCoreApiFixture();
        final var exit = this.exit(core, true);
        exit.remember(store, roster);
        final var oldCapture = VillagerResidentViews.capture(1, imogen);
        exit.beforeWork(oldCapture);
        exit.tick(1, oldCapture, Set.of());
        final var original = core.navigation.requests.keySet().iterator().next();
        exit.departed(imogen.actorId(), imogen.resident().identityId(), imogen.resident().bedSlotKey()); // DIED
        assertEquals(java.util.List.of(original), core.navigation.cancelled);
        assertTrue(exit.activeActorIds().isEmpty());
        assertTrue(store.load().isEmpty());

        exit.unreachable(imogen.actorId()); // a late old notice while the dead character remains on the roster
        exit.tick(101, oldCapture, Set.of());
        roster.put(sadie.resident());
        exit.departed(imogen.actorId(), imogen.resident().identityId(), imogen.resident().bedSlotKey()); // REPLACED
        final var replacement = VillagerResidentViews.capture(201, sadie);
        exit.beforeWork(replacement);
        final var held = new HashSet<ActorId>();
        exit.withholdFromWork(held, replacement);
        exit.tick(201, replacement, Set.of());
        assertTrue(held.isEmpty());
        assertTrue(exit.perchedActorIds().isEmpty());
        assertEquals(1, core.navigation.submissions.size());

        exit.unreachable(sadie.actorId());
        exit.tick(301, replacement, Set.of());
        assertTrue(exit.perchedActorIds().isEmpty(), "one failure of the replacement still falls below the ordinary threshold");
        exit.unreachable(sadie.actorId());
        exit.tick(401, replacement, Set.of());
        assertEquals(Set.of(sadie.actorId()), exit.perchedActorIds(), "a real new peril still admits the new occupant");
        assertEquals(Optional.of(sadie.resident().identityId()), store.load().get(sadie.actorId()).character());
        assertEquals(2, core.navigation.submissions.size());
        exit.departed(imogen.actorId(), imogen.resident().identityId(), imogen.resident().bedSlotKey());
        assertFalse(exit.activeActorIds().isEmpty(), "a duplicate old departure cannot cancel the new route");
    }

    @Test
    void aSavedOriginalCharacterIsRejectedWhenTheRosterAlreadyHasItsReplacement(final VillagerDatabase database) throws IOException {
        final var world = new VillagerWorldFixture();
        final var sadie = VillagerResidentViews.view(world, 8, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var roster = VillagerResidentRoster.load(database);
        roster.put(sadie.resident());
        final var store = new VillagerPerchedStore(database, this.logger);
        store.put(sadie.actorId(), world.worldId(), UUID.randomUUID());
        final var exit = this.exit(new VillagerCoreApiFixture(), true);
        exit.remember(store, roster);
        assertTrue(exit.perchedActorIds().isEmpty());
        assertTrue(store.load().isEmpty());
    }

    private VillagerPerchExit exit(final VillagerCoreApiFixture core, final boolean ledge) {
        return new VillagerPerchExit(core.navigation, core.outcomes(), (w, x, y, z) -> Optional.of(y < 60
            || y < 64 && (!ledge || Math.abs(x - 8) <= 1 && Math.abs(z) <= 1) ? "minecraft:stone" : "minecraft:air"),
            actor -> OptionalDouble.of(20), actor -> Optional.of(ai.epic.core.api.state.ActorPose.STANDING),
            view -> 6, actor -> Map.of(), Instant::now, this.logger);
    }

}
