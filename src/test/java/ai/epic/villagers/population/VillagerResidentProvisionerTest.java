package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorChunkResidencyPolicy;
import ai.epic.core.api.actor.ActorIdPolicy;
import ai.epic.core.api.capability.ThreatReaction;
import ai.epic.core.api.mannequin.EnsureMannequinRequest;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerResidentProvisioner}: ensure request shape with an empty loadout, conduct and skin and no
 * body state (a new character starts as a new body does), polling.
 */
final class VillagerResidentProvisionerTest {
    @Test
    void submitsAnchoredDerivedEnsureWithTheCharactersSkin() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerSkinCatalog skins = VillagerSkinFixtures.catalog("guard:male:guard-male-01");
        final VillagerResidentProvisioner provisioner =
            new VillagerResidentProvisioner(core.mannequins, core.actors, new VillagerResidentPresentation(skins));
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            world.worldId(), 4, 64, 0, "guard", "male"
        );

        final VillagerResidentProvisioner.Outcome first = provisioner.begin(owner, "Rhys", UUID.randomUUID(), world.world());

        assertInstanceOf(VillagerResidentProvisioner.Pending.class, first);
        assertEquals(1, core.mannequins.submissions.size());
        final EnsureMannequinRequest request = core.mannequins.submissions.getLast();
        assertEquals(VillagerOwnership.PLUGIN_KEY, request.submitter());
        assertEquals(owner.ownerKey(), request.ownerKey());
        assertEquals(4.5D, request.anchoredSpawn().x());
        assertEquals(65.0D, request.anchoredSpawn().y());
        assertEquals("Rhys", request.presentation().displayName());
        assertEquals("Guard", request.presentation().secondaryText().orElseThrow());
        assertTrue(request.presentation().skinKey().isEmpty());
        assertEquals(skins.pool("guard", "male").getFirst().skin(), request.presentation().skin().orElseThrow());
        assertEquals(ActorChunkResidencyPolicy.CORE_TICKETS, request.chunkResidencyPolicy());
        assertEquals(ActorIdPolicy.DERIVED_FROM_OWNER_KEY, request.idPolicy());
        assertFalse(request.holdOnEnsure());
        assertTrue(request.loadout().equipment().isEmpty() && request.loadout().minimumInventory().isEmpty());
        assertTrue(request.bodyState().isEmpty(), "a new character starts as a new body does");
        assertEquals(ThreatReaction.GUARD, request.conduct().threatResponse().reaction());

        provisioner.begin(
            new VillageBedOwnerKey(world.worldId(), 6, 64, 0, "guard", "female"), "Wren", UUID.randomUUID(), world.world()
        );
        assertTrue(core.mannequins.submissions.getLast().presentation().skin().isEmpty());
    }

    @Test
    void pollsThroughQueuedToReadyAndVerifiesTheDerivedActor() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentProvisioner provisioner =
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins());
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            world.worldId(), 4, 64, 0, "baker", "female"
        );
        final VillagerResidentProvisioner.Pending pending = assertInstanceOf(
            VillagerResidentProvisioner.Pending.class,
            provisioner.begin(owner, "Mabel", UUID.randomUUID(), world.world())
        );

        assertInstanceOf(
            VillagerResidentProvisioner.Pending.class,
            provisioner.poll(pending.requestId(), owner)
        );
        core.mannequins.complete(pending.requestId());
        final VillagerResidentProvisioner.Ready ready = assertInstanceOf(
            VillagerResidentProvisioner.Ready.class,
            provisioner.poll(pending.requestId(), owner)
        );
        assertEquals(owner.actorId(), ready.actorId());
        assertTrue(request(core).loadout().equipment().isEmpty());
        assertEquals(ThreatReaction.FLEE, request(core).conduct().threatResponse().reaction());
    }

    @Test
    void reportsCoreFailuresAndExpiredStatusWithoutAnActor() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentProvisioner provisioner =
            new VillagerResidentProvisioner(core.mannequins, core.actors, VillagerResidentPresentation.withoutSkins());
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            world.worldId(), 4, 64, 0, "baker", "female"
        );
        final VillagerResidentProvisioner.Pending pending = assertInstanceOf(
            VillagerResidentProvisioner.Pending.class,
            provisioner.begin(owner, "Mabel", UUID.randomUUID(), world.world())
        );

        core.mannequins.fail(pending.requestId(), "safe_spawn_unavailable");
        final VillagerResidentProvisioner.Failure failure = assertInstanceOf(
            VillagerResidentProvisioner.Failure.class,
            provisioner.poll(pending.requestId(), owner)
        );
        assertEquals("safe_spawn_unavailable", failure.code());

        core.mannequins.statuses.clear();
        final VillagerResidentProvisioner.Failure expired = assertInstanceOf(
            VillagerResidentProvisioner.Failure.class,
            provisioner.poll(pending.requestId(), owner)
        );
        assertEquals("spawn_status_expired", expired.code());
    }

    private static EnsureMannequinRequest request(final VillagerCoreApiFixture core) {
        return core.mannequins.submissions.getLast();
    }
}
