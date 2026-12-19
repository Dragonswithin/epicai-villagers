package ai.epic.villagers.subject;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.OwnerKey;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillageBedOwnerKey}: Core key shape, derived actor id, parsing, validation. */
final class VillageBedOwnerKeyTest {
    private static final UUID WORLD_ID = UUID.fromString(
        "0e4ff701-773a-4173-b058-27450b470b60"
    );

    @Test
    void ownerKeyUsesVillagersNamespaceSlashSeparatorsAndRoundTrips() {
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            WORLD_ID, 9, 70, -14, "Farmer", "FEMALE"
        );

        final OwnerKey key = owner.ownerKey();
        assertEquals("epicai-villagers", key.namespace());
        assertEquals("village-bed/" + WORLD_ID + "/9/70/-14/farmer/female", key.value());
        assertEquals(owner, VillageBedOwnerKey.parse(key).orElseThrow());
        assertEquals(WORLD_ID + ":9:70:-14", owner.bedSlotKey());
    }

    @Test
    void actorIdIsDerivedFromThePluginKeyAndOwnerKey() {
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            WORLD_ID, 9, 70, -14, "farmer", "female"
        );

        assertEquals(
            ActorId.derived(VillagerOwnership.PLUGIN_KEY, owner.ownerKey()),
            owner.actorId()
        );
        assertEquals(owner.actorId(), VillageBedOwnerKey.parse(owner.ownerKey())
            .orElseThrow().actorId());
    }

    @Test
    void unrelatedNamespacesAndShapesAreNotClaimed() {
        assertTrue(VillageBedOwnerKey.parse(
            new OwnerKey("other-plugin", "village-bed/" + WORLD_ID + "/9/70/-14/farmer/male")
        ).isEmpty());
        assertTrue(VillageBedOwnerKey.parse(
            new OwnerKey("epicai-villagers", "shop/" + WORLD_ID)
        ).isEmpty());
        assertTrue(VillageBedOwnerKey.parse(
            new OwnerKey("epicai-villagers", "village-bed/not-a-uuid/9/70/-14/farmer/male")
        ).isEmpty());
    }

    @Test
    void rejectsProfessionsTheOwnerKeyCannotCarry() {
        assertThrows(IllegalArgumentException.class, () -> new VillageBedOwnerKey(
            WORLD_ID, 0, 64, 0, "a-profession-with-dashes", "male"
        ));
        assertThrows(IllegalArgumentException.class, () -> new VillageBedOwnerKey(
            WORLD_ID, 0, 64, 0, "", "male"
        ));
    }
}
