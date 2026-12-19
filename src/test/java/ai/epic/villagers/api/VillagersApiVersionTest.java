package ai.epic.villagers.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagersApiVersion} compatibility rules. */
final class VillagersApiVersionTest {
    @Test
    void supportsSameMajorWithEqualOrLowerRequiredMinor() {
        final VillagersApiVersion provider = new VillagersApiVersion(1, 2);

        assertTrue(provider.supports(new VillagersApiVersion(1, 0)));
        assertTrue(provider.supports(new VillagersApiVersion(1, 2)));
        assertFalse(provider.supports(new VillagersApiVersion(1, 3)));
        assertFalse(provider.supports(new VillagersApiVersion(2, 0)));
        assertFalse(provider.supports(null));
        assertEquals("1.2", provider.toString());
        assertTrue(VillagersApiVersion.CURRENT.supports(VillagersApiVersion.CURRENT));
        assertThrows(IllegalArgumentException.class, () -> new VillagersApiVersion(-1, 0));
    }
}
