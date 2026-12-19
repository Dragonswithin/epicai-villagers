package ai.epic.villagers.subject;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.OwnerKey;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerOwnership}: plugin key and owner namespace agreement. */
final class VillagerOwnershipTest {
    @Test
    void pluginKeyEqualsOwnerNamespaceSoCoreGrantsOwnership() {
        assertEquals(VillagerOwnership.OWNER_NAMESPACE, VillagerOwnership.PLUGIN_KEY.value());
        assertTrue(VillagerOwnership.owns(new OwnerKey("epicai-villagers", "anything")));
        assertFalse(VillagerOwnership.owns(new OwnerKey("epicai-minds", "anything")));
        assertFalse(VillagerOwnership.owns(null));
    }
}
