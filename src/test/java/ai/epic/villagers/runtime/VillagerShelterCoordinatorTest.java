package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.perception.WorldWeather;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.Optional;
import java.util.Set;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Unit tests for {@link VillagerShelterCoordinator}: in a thunderstorm a resident is taken over, working or not, and
 * walks home, stays until the storm passes, guards keep patrolling, ordinary rain sends nobody home, and worlds with
 * no thunderstorm are not read again within the weather memory. Exercise a changing alarm during the same storm shelter
 * against the recorded Core navigation submissions and cancellations.
 */
final class VillagerShelterCoordinatorTest {
    @Test
    void sendsAResidentHomeFromAThunderstormWorkingOrNotAndReleasesItWhenTheStormPasses() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerShelterCoordinator coordinator = shelter(core);
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 8, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.perception.weather(baker.actorId(), WorldWeather.THUNDER, true);
        core.perception.weather(guard.actorId(), WorldWeather.THUNDER, true);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, guard);

        // A thunderstorm stops work: the baker is taken though a work session drives it.
        final VillagerShelterCoordinator.ShelterSummary wet = coordinator.tick(1L, capture, Set.of(), Set.of(baker.actorId()), Set.of());
        assertEquals(Set.of(baker.actorId()), wet.takeovers());
        assertTrue(core.navigation.submissions.isEmpty());

        coordinator.tick(2L, capture, Set.of(), Set.of(), Set.of());
        assertEquals(1, core.navigation.submissions.size());
        assertEquals(5.5D, core.navigation.submissions.getFirst().target().x());
        core.navigation.arrive(core.navigation.requestsFor(baker.actorId()).getFirst());
        coordinator.tick(3L, capture, Set.of(), Set.of(), Set.of());
        assertEquals(Set.of(baker.actorId()), coordinator.activeActorIds());

        core.perception.weather(baker.actorId(), WorldWeather.CLEAR, false);
        coordinator.tick(100L, capture, Set.of(), Set.of(), Set.of());
        assertEquals(Set.of(baker.actorId()), coordinator.activeActorIds());
        assertEquals(1, coordinator.tick(1L + VillagerShelterCoordinator.WEATHER_MEMORY_TICKS, capture, Set.of(), Set.of(), Set.of()).released());
        assertTrue(coordinator.activeActorIds().isEmpty());
        assertEquals(1, core.navigation.submissions.size());
    }

    @Test
    void aResidentCutOffFromShelterIsAskedWithWaterThenDiggingAllowed() {
        // Minds, as director, 2026-11-15: a body across water from home can only fail a dry walk; it may swim.
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerShelterCoordinator coordinator = shelter(core);
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        coordinator.digOut(new VillagerDigOutGoal(new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World w, final int x, final int z) {
                return java.util.Optional.of(65);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World w, final int x, final int y, final int z) {
                return java.util.Optional.of(y <= 65 ? "minecraft:dirt" : "minecraft:air");
            }
        }));
        final Set<String> alarmed = Set.of(baker.villageKey());
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker);
        coordinator.tick(1L, capture, Set.of(), Set.of(), alarmed);
        coordinator.tick(2L, capture, Set.of(), Set.of(), alarmed);
        assertEquals(1, core.navigation.submissions.size());
        assertTrue(!core.navigation.submissions.getLast().constraints().allowWater());
        final ai.epic.core.api.navigation.NavigationRequestId dry = core.navigation.requestsFor(baker.actorId()).getLast();
        core.navigation.failures.put(dry, ai.epic.core.api.navigation.NavigationFailureReason.NO_ROUTE);
        core.navigation.positions.put(dry, VillagerCoreApiFixture.position(baker.position().getX() - 3.0D, 64.0D, 0.5D));
        core.navigation.fail(dry);
        coordinator.tick(3L, capture, Set.of(), Set.of(), alarmed);
        coordinator.tick(4L, capture, Set.of(), Set.of(), alarmed);
        assertEquals(2, core.navigation.submissions.size(), "asked once more");
        assertTrue(core.navigation.submissions.getLast().constraints().allowWater(), "with water allowed");
        final ai.epic.core.api.navigation.NavigationRequestId wet = core.navigation.requestsFor(baker.actorId()).getLast();
        core.navigation.failures.put(wet, ai.epic.core.api.navigation.NavigationFailureReason.NO_ROUTE);
        core.navigation.fail(wet);
        coordinator.tick(5L, capture, Set.of(), Set.of(), alarmed);
        coordinator.tick(6L, capture, Set.of(), Set.of(), alarmed);
        assertEquals(3, core.navigation.submissions.size(), "then with digging allowed");
        assertTrue(core.navigation.submissions.getLast().constraints().allowBlockBreaking());
        final ai.epic.core.api.navigation.NavigationRequestId dug = core.navigation.requestsFor(baker.actorId()).getLast();
        core.navigation.failures.put(dug, ai.epic.core.api.navigation.NavigationFailureReason.NO_ROUTE);
        core.navigation.fail(dug);
        coordinator.tick(7L, capture, Set.of(), Set.of(), alarmed);
        coordinator.tick(8L, capture, Set.of(), Set.of(), alarmed);
        assertEquals(3, core.navigation.submissions.size(), "then it shelters where it stands");
        assertEquals(Set.of(baker.actorId()), coordinator.activeActorIds());
    }

    @Test
    void ordinaryRainSendsNobodyHome() {
        // "normal rain should not stop any work". Live that day on the test server, rain cost the miner two days of six.
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerShelterCoordinator coordinator = shelter(core);
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        core.perception.weather(baker.actorId(), WorldWeather.PRECIPITATION, true);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker);

        assertTrue(coordinator.tick(1L, capture, Set.of(), Set.of(), Set.of()).takeovers().isEmpty());
        coordinator.tick(1L + VillagerShelterCoordinator.WEATHER_MEMORY_TICKS, capture, Set.of(), Set.of(), Set.of());
        assertTrue(coordinator.activeActorIds().isEmpty(), "rain falls on the baker and it keeps to its day");
        assertTrue(core.navigation.submissions.isEmpty());
    }

    @Test
    void endsTheShelterForTheEveningAndSkipsClearWorlds() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerShelterCoordinator coordinator = shelter(core);
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView potter = VillagerResidentViews.view(
            world, 6, "potter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        core.perception.weather(baker.actorId(), WorldWeather.CLEAR, false);
        core.perception.weather(potter.actorId(), WorldWeather.CLEAR, false);

        coordinator.tick(1L, VillagerResidentViews.capture(1L, baker, potter), Set.of(), Set.of(), Set.of());
        assertEquals(1, core.perception.environmentReads.size());
        coordinator.tick(2L, VillagerResidentViews.capture(2L, baker, potter), Set.of(), Set.of(), Set.of());
        assertEquals(1, core.perception.environmentReads.size());

        core.perception.weather(baker.actorId(), WorldWeather.THUNDER, true);
        // A thunderstorm takes a resident under cover too: the mobs it brings out are the danger, not the rain.
        core.perception.weather(potter.actorId(), WorldWeather.THUNDER, false);
        final long later = 1L + VillagerShelterCoordinator.WEATHER_MEMORY_TICKS;
        coordinator.tick(later, VillagerResidentViews.capture(later, baker, potter), Set.of(), Set.of(), Set.of());
        assertEquals(Set.of(baker.actorId(), potter.actorId()), coordinator.activeActorIds());
        coordinator.tick(later + 1L, VillagerResidentViews.capture(later + 1L, baker, potter), Set.of(), Set.of(), Set.of());
        assertEquals(2, core.navigation.submissions.size(), "both walk home");

        final VillagerResidentCapture evening = VillagerResidentViews.capture(
            later + 2L, VillagerResidentViews.withPhase(baker, VillagerDailyPhase.RETURNING_HOME, false), potter
        );
        assertEquals(1, coordinator.tick(later + 2L, evening, Set.of(), Set.of(), Set.of()).released());
        assertEquals(1, core.navigation.cancelled.size());
    }

    @Test
    void anAlarmSendsEveryOffDutyResidentHomeUntilItIsDown() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerShelterCoordinator coordinator = shelter(core);
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView farmer = VillagerResidentViews.view(
            world, 6, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 8, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.perception.weather(baker.actorId(), WorldWeather.CLEAR, false);
        core.perception.weather(farmer.actorId(), WorldWeather.CLEAR, false);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, farmer, guard);
        final Set<ActorId> working = Set.of(farmer.actorId());
        final Set<String> alarmed = Set.of("village-a");

        final VillagerShelterCoordinator.ShelterSummary attacked =
            coordinator.tick(1L, capture, Set.of(), working, alarmed);
        assertEquals(Set.of(baker.actorId(), farmer.actorId()), attacked.takeovers());
        assertEquals(2, attacked.fromAttack());
        assertEquals(0, attacked.fromRain());
        coordinator.tick(2L, capture, Set.of(), Set.of(), alarmed);
        assertEquals(2, core.navigation.submissions.size());

        final long later = 2L + VillagerShelterCoordinator.WEATHER_MEMORY_TICKS;
        assertEquals(0, coordinator.tick(later, capture, Set.of(), Set.of(), alarmed).released());
        assertEquals(Set.of(baker.actorId(), farmer.actorId()), coordinator.activeActorIds());
        assertEquals(2, coordinator.tick(later + 1L, capture, Set.of(), Set.of(), Set.of()).released());
        assertTrue(coordinator.activeActorIds().isEmpty());
    }

    @Test
    void anAlarmWalksAResidentToItsGatherStanceAndTheRainStillSendsItHome() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView farmer = VillagerResidentViews.view(
            world, 6, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        core.perception.weather(baker.actorId(), WorldWeather.CLEAR, false);
        core.perception.weather(farmer.actorId(), WorldWeather.THUNDER, true);
        final WorldPosition stance = VillagerCoreApiFixture.position(30.5D, 64.0D, 7.5D);
        final VillagerShelterCoordinator coordinator = new VillagerShelterCoordinator(
            core.perception, core.navigation, core.outcomes(),
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 1.5D, y, z + 0.5D),
            actorId -> actorId.equals(baker.actorId()) ? Optional.of(stance) : Optional.empty()
        );

        coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of(), Set.of("village-a"));
        coordinator.tick(2L, VillagerResidentViews.capture(2L, baker), Set.of(), Set.of(), Set.of("village-a"));
        assertEquals(30.5D, core.navigation.submissions.getLast().target().x());

        coordinator.tick(3L, VillagerResidentViews.capture(3L, farmer), Set.of(), Set.of(), Set.of());
        coordinator.tick(4L, VillagerResidentViews.capture(4L, farmer), Set.of(), Set.of(), Set.of());
        assertEquals(7.5D, core.navigation.submissions.getLast().target().x());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAlarmRedirectsAnExistingWetResidentAndStandDownReturnsItHome(final boolean arrivedHome) {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker);
        final WorldPosition hall = VillagerCoreApiFixture.position(30.5D, 64.0D, 7.5D);
        final VillagerShelterCoordinator coordinator = new VillagerShelterCoordinator(
            core.perception, core.navigation, core.outcomes(),
            (kind, at, x, y, z) -> new Location(at, x + 1.5D, y, z + 0.5D),
            actor -> Optional.of(hall)
        );
        core.perception.weather(baker.actorId(), WorldWeather.THUNDER, true);
        coordinator.tick(1L, capture, Set.of(), Set.of(), Set.of());
        coordinator.tick(2L, capture, Set.of(), Set.of(), Set.of());
        final WorldPosition home = core.navigation.submissions.getFirst().target();
        assertEquals(5.5D, home.x());
        final NavigationRequestId first = core.navigation.requestsFor(baker.actorId()).getFirst();
        if (arrivedHome) {
            core.navigation.arrive(first);
        }
        coordinator.tick(3L, capture, Set.of(), Set.of(), Set.of());

        final Set<String> alarm = Set.of(baker.villageKey());
        assertTrue(coordinator.tick(4L, capture, Set.of(), Set.of(), alarm).takeovers().isEmpty());
        coordinator.tick(5L, capture, Set.of(), Set.of(), alarm);
        assertEquals(2, core.navigation.submissions.size());
        assertEquals(hall, core.navigation.submissions.getLast().target());
        assertEquals(arrivedHome ? 0 : 1, core.navigation.cancelled.size());
        if (!arrivedHome) {
            assertTrue(core.navigation.cancelled.contains(first));
        }

        coordinator.tick(6L, capture, Set.of(), Set.of(), Set.of());
        coordinator.tick(7L, capture, Set.of(), Set.of(), Set.of());
        assertEquals(3, core.navigation.submissions.size());
        assertEquals(home, core.navigation.submissions.getLast().target());
        assertEquals(Set.of(baker.actorId()), coordinator.activeActorIds());
    }

    @Test
    void anAlarmThatLeavesTheResidentAtHomeKeepsItsExistingWalk() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerShelterCoordinator coordinator = shelter(core);
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker);
        core.perception.weather(baker.actorId(), WorldWeather.THUNDER, true);
        coordinator.tick(1L, capture, Set.of(), Set.of(), Set.of());
        coordinator.tick(2L, capture, Set.of(), Set.of(), Set.of());
        coordinator.tick(3L, capture, Set.of(), Set.of(), Set.of(baker.villageKey()));
        coordinator.tick(4L, capture, Set.of(), Set.of(), Set.of());
        assertEquals(1, core.navigation.submissions.size());
        assertTrue(core.navigation.cancelled.isEmpty());
    }

    private static VillagerShelterCoordinator shelter(final VillagerCoreApiFixture core) {
        return new VillagerShelterCoordinator(
            core.perception, core.navigation, core.outcomes(),
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 1.5D, y, z + 0.5D),
            actorId -> Optional.empty()
        );
    }
}
