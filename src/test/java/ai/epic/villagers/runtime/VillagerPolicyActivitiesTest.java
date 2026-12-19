package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerResident;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Identity, freshness and policy/native separation at the actual owner projection boundary. */
final class VillagerPolicyActivitiesTest {
    @Test
    void recordsActualLabelsWithoutInventingTargetsOrPhysicalMeaning() {
        final Fixture f = new Fixture();
        final Set<ActorId> held = new HashSet<>(Set.of(f.view.actorId()));
        final Map<String, Set<ActorId>> owners = new HashMap<>();
        owners.put("field work", held);
        owners.put("engaged", held);
        f.policy.capture(100L, f.capture(), owners);
        held.clear();
        owners.clear();
        final var result = f.policy.read(f.view.actorId()).value().orElseThrow();
        assertEquals(f.resident.identityId(), result.identityId());
        assertEquals(f.view.actorId(), result.actorId());
        assertEquals(UUID.fromString(f.view.snapshot().providerKey().value()), result.bodyId());
        assertEquals(100L, result.capturedTick());
        assertEquals(Set.of("field work", "engaged"), result.reservations().stream()
            .map(reservation -> reservation.reason()).collect(java.util.stream.Collectors.toSet()));
        assertTrue(result.reservations().stream().allMatch(reservation -> reservation.intendedTarget().isEmpty()));
        assertThrows(UnsupportedOperationException.class, () -> result.reservations().clear());
        // A changed current location is not a changed policy target or evidence of dry terrain.
        f.body(f.view.snapshot().ownerKey(), new WorldPosition(f.position().worldId(), f.position().worldKey(),
            90, 63, 90, 0, 0), result.bodyId(), true);
        assertEquals(result, f.policy.read(f.view.actorId()).value().orElseThrow());
    }

    @Test
    void emptyReservationsAreOnlySuccessfulAfterACompleteObservedPass() {
        final Fixture f = new Fixture();
        assertEquals("resident_policy_unavailable", f.policy.read(f.view.actorId()).code());
        f.policy.capture(100L, f.capture(), Map.of());
        assertTrue(f.policy.read(f.view.actorId()).value().orElseThrow().reservations().isEmpty());
        f.policy.capture(101L, VillagerResidentCapture.incomplete(101L), Map.of());
        assertEquals("resident_policy_unavailable", f.policy.read(f.view.actorId()).code());
    }

    @Test
    void failedRestingAndStoppedPassesInvalidateRatherThanRenewOldReasons() {
        final Fixture f = new Fixture();
        f.publish();
        f.policy.invalidate();
        assertEquals(ApiOutcome.UNAVAILABLE, f.policy.read(f.view.actorId()).outcome());
        f.publish();
        assertTrue(f.policy.read(f.view.actorId()).value().isPresent());
    }

    @Test
    void staleAndFuturePolicyTicksAreUnavailable() {
        final Fixture f = new Fixture();
        f.publish();
        f.now = 140L;
        assertTrue(f.policy.read(f.view.actorId()).value().isPresent());
        f.now = 141L;
        assertEquals("resident_policy_stale", f.policy.read(f.view.actorId()).code());
        f.now = 99L;
        assertEquals("resident_policy_stale", f.policy.read(f.view.actorId()).code());
    }

    @Test
    void tooOldOrFutureReconciliationCannotCertifyANewPolicyPass() {
        final Fixture f = new Fixture();
        f.policy.capture(141L, f.capture(), Map.of());
        assertTrue(f.policy.read(f.view.actorId()).value().isEmpty());
        f.policy.capture(99L, f.capture(), Map.of());
        assertTrue(f.policy.read(f.view.actorId()).value().isEmpty());
    }

    @Test
    void reusedActorSlotDoesNotInheritTheDeadCharactersIntent() {
        final Fixture f = new Fixture();
        f.publish();
        f.resident = new VillagerResident(f.resident.owner(), UUID.randomUUID(), "New resident",
            f.resident.scheduleKind(), 100L);
        assertEquals("resident_policy_identity_changed", f.policy.read(f.view.actorId()).code());
    }

    @Test
    void replacementInProgressIsUnknownEvenBeforeRosterIdentityChanges() {
        final Fixture f = new Fixture();
        f.publish();
        f.replacing = true;
        assertEquals("resident_policy_identity_changed", f.policy.read(f.view.actorId()).code());
    }

    @Test
    void changedBodyForeignOwnerMissingPositionAndUnboundBodyAreUnknown() {
        final Fixture f = new Fixture();
        f.publish();
        final UUID body = UUID.fromString(f.view.snapshot().providerKey().value());
        f.body(f.view.snapshot().ownerKey(), f.position(), UUID.randomUUID(), true);
        assertEquals("resident_policy_body_unconfirmed", f.policy.read(f.view.actorId()).code());
        f.body(new OwnerKey("another-plugin", "body"), f.position(), body, true);
        assertTrue(f.policy.read(f.view.actorId()).value().isEmpty());
        f.body(f.view.snapshot().ownerKey(), null, body, true);
        assertTrue(f.policy.read(f.view.actorId()).value().isEmpty());
        f.body(f.view.snapshot().ownerKey(), f.position(), body, false);
        assertTrue(f.policy.read(f.view.actorId()).value().isEmpty());
    }

    @Test
    void worldUuidAndWorldKeyMustBothMatchOriginalObservation() {
        final Fixture f = new Fixture();
        f.publish();
        final UUID body = UUID.fromString(f.view.snapshot().providerKey().value());
        f.body(f.view.snapshot().ownerKey(), new WorldPosition(UUID.randomUUID(), f.position().worldKey(),
            4, 64, 0, 0, 0), body, true);
        assertTrue(f.policy.read(f.view.actorId()).value().isEmpty());
        f.body(f.view.snapshot().ownerKey(), new WorldPosition(f.position().worldId(), "other:world",
            4, 64, 0, 0, 0), body, true);
        assertTrue(f.policy.read(f.view.actorId()).value().isEmpty());
    }

    @Test
    void absentResidentAndAbsentObservationRemainDistinct() {
        final Fixture f = new Fixture();
        assertEquals(ApiOutcome.NOT_FOUND, f.policy.read(ActorId.random()).outcome());
        f.policy.capture(100L, new VillagerResidentCapture(List.of(), true, 100L), Map.of());
        assertEquals("resident_not_observed", f.policy.read(f.view.actorId()).code());
    }

    private static final class Fixture {
        private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        private final VillagerResidentView view = VillagerResidentViews.view(new VillagerWorldFixture(),
            4, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        private VillagerResident resident = view.resident();
        private long now = 100L;
        private boolean replacing;
        private final VillagerPolicyActivities policy = new VillagerPolicyActivities(
            actor -> actor.equals(view.actorId()) ? Optional.of(resident) : Optional.empty(), core.actors,
            slot -> replacing, () -> now);

        private Fixture() { core.actors.register(view.snapshot()); }
        private VillagerResidentCapture capture() { return VillagerResidentViews.capture(100L, view); }
        private WorldPosition position() { return view.snapshot().position().orElseThrow(); }
        private void publish() { policy.capture(100L, capture(), Map.of("field work", Set.of(view.actorId()))); }
        private void body(final OwnerKey owner, final WorldPosition position, final UUID body, final boolean bound) {
            final ActorSnapshot snapshot = VillagerCoreApiFixture.snapshot(view.actorId(), owner, position, bound, body);
            core.actors.register(snapshot);
        }
    }
}
