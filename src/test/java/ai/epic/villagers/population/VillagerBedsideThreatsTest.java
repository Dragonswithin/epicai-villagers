package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.perception.HostileSighting;
import ai.epic.core.api.perception.HostilesNearby;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerBedsideThreats}: which hostiles near a replacement bed hold its dawn
 * replacement. The positions reproduce the two Stonefield beds on the test server held on 2026-11-28 by mobs
 * sealed in caves beneath them.
 */
final class VillagerBedsideThreatsTest {
    private static final UUID WORLD = UUID.randomUUID();
    private static final WorldPosition BED = position(746.5, 73.0, 558.5);

    @Test
    void readsFromTheEyeOfABodyStandingAtTheBed() {
        final WorldPosition center = VillagerBedsideThreats.readCenter(BED);
        assertEquals(BED.x(), center.x());
        assertEquals(73.0 + VillagerBedsideThreats.EYE_HEIGHT_BLOCKS, center.y());
        assertEquals(BED.z(), center.z());
    }

    @Test
    void aCaveMobBelowThatCannotSeeTheBedDoesNotHoldIt() {
        final HostileSighting creeper = sighting("minecraft:creeper", 750.57, 61.0, 556.8, false);
        final HostileSighting skeleton = sighting("minecraft:skeleton", 790.5, 56.0, 544.5, false);
        assertTrue(VillagerBedsideThreats.holding(BED, nearby(creeper, skeleton)).isEmpty());
    }

    @Test
    void aMobThatSeesTheBedHoldsItFromAnyHeight() {
        final HostileSighting skeleton = sighting("minecraft:skeleton", 752.5, 61.0, 556.5, true);
        assertEquals(skeleton, VillagerBedsideThreats.holding(BED, nearby(skeleton)).orElseThrow());
    }

    @Test
    void anUnseeingMobOnTheBedsLevelHoldsItButNotBeyondWalkingReach() {
        final HostileSighting behindDoor = sighting("minecraft:zombie", 752.5, 73.0, 558.5, false);
        assertEquals(behindDoor, VillagerBedsideThreats.holding(BED, nearby(behindDoor)).orElseThrow());
        final HostileSighting farOnLevel = sighting("minecraft:zombie", 758.5, 73.0, 558.5, false);
        assertTrue(VillagerBedsideThreats.holding(BED, nearby(farOnLevel)).isEmpty());
        final HostileSighting justBelowBand = sighting("minecraft:zombie", 747.5, 69.5, 558.5, false);
        assertTrue(VillagerBedsideThreats.holding(BED, nearby(justBelowBand)).isEmpty());
    }

    @Test
    void theFirstHoldingMobIsNamedPastOnesThatDoNot() {
        final HostileSighting sealed = sighting("minecraft:creeper", 750.57, 61.0, 556.8, false);
        final HostileSighting watching = sighting("minecraft:spider", 740.5, 74.0, 560.5, true);
        assertEquals(watching, VillagerBedsideThreats.holding(BED, nearby(sealed, watching)).orElseThrow());
    }

    @Test
    void aSightingWithoutASightReadIsTakenAsSeeing() {
        final HostileSighting unread = new HostileSighting(UUID.randomUUID(), "minecraft:zombie", position(760.5, 60.0, 558.5));
        assertEquals(unread, VillagerBedsideThreats.holding(BED, nearby(unread)).orElseThrow());
    }

    private static HostilesNearby nearby(final HostileSighting... sightings) {
        return new HostilesNearby(List.of(sightings), true, false);
    }

    private static HostileSighting sighting(final String type, final double x, final double y, final double z, final boolean sees) {
        return new HostileSighting(UUID.randomUUID(), type, position(x, y, z), sees);
    }

    private static WorldPosition position(final double x, final double y, final double z) {
        return new WorldPosition(WORLD, "minecraft:overworld", x, y, z, 0.0F, 0.0F);
    }
}
