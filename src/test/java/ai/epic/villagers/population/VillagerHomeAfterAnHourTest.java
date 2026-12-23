package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.mannequin.EnsureMannequinRequest;
import ai.epic.core.api.mannequin.MannequinSpawnPlacement;
import ai.epic.villagers.VillagerCoreApiFixture;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

/**
 * Tests how {@link VillagerParkedReturns} brings a resident home whose place takes nobody ("After about an hour of failed
 * tries, it comes back at its own bed, with its health and goods. Until then it is tried where it stood."), within the
 * village of {@link VillagerParkedReturnsFixture}.
 *
 * <p>Only tries that happened bring it nearer: one whose world is not loaded counts, time without a player and a Core that
 * cannot answer do not. From the tenth on a try asks at both places, the old one first, so neither a blocked place nor a bed
 * that takes nobody strands it. Another park keeps the place and the count, a return in between ends both.</p>
 */
final class VillagerHomeAfterAnHourTest extends VillagerParkedReturnsFixture {
    /** Over the head of Ada's bed, where {@link VillagerResidentProvisioner#begin} anchors a body as well. */
    private static final WorldPosition HER_BED = VillagerCoreApiFixture.position(4.5D, 65.0D, 0.5D);
    private static final int BEFORE_HER_BED = VillagerParkedReturns.BED_FROM_TRY - 1;
    private static final long LONGEST_PAUSE = VillagerParkingStore.LONGEST_PAUSE_MILLIS;

    @Test
    void theTenthTryBringsHerHomeWithHerHealthAndGoods() throws IOException {
        this.parkWithoutAda();
        final long parked = this.now;
        this.fail(BEFORE_HER_BED);
        assertEquals(3_330_000L, this.now - parked, "about an hour with a player online");
        assertEquals(List.of(CAVE), this.askedAt(), "until then only where she stood");
        final VillagerMissingResident missing = this.missing();
        assertEquals(BEFORE_HER_BED, missing.failures());
        assertTrue(missing.trying());
        assertTrue(missing.atItsBed(), "the try under way asks at her bed as well");

        this.asks(CAVE, MannequinSpawnPlacement.EXACT_STANCE);
        this.refused(VillagerResidentProvisioner.EXACT_STANCE_UNSAFE);
        this.asks(CAVE, MannequinSpawnPlacement.SAFE_NEAR_ANCHOR);
        this.refused(NO_ROOM);
        final EnsureMannequinRequest home = this.asks(HER_BED, MannequinSpawnPlacement.SAFE_NEAR_ANCHOR);
        assertEquals(this.ada.owner().ownerKey(), home.ownerKey());
        assertEquals("Ada", home.presentation().displayName());
        assertEquals(13.0D, home.bodyState().orElseThrow().health(), "as hurt and hungry as she was");
        assertEquals(5, home.bodyState().orElseThrow().foodLevel());
        assertEquals(BEFORE_HER_BED, this.missing().failures(), "a try is over when no place is left");

        this.comesBack();
        assertEquals(List.of("minecraft:bread x12"), this.given(this.ada));
        assertTrue(this.said("put Ada back at its bed " + this.ada.bedSlotKey() + ", with ", "after 9 failed tries where it stood, 40,31,-13."));
    }

    @Test
    void theTenthTryStillPrefersWhereSheStood() throws IOException {
        this.parkWithoutAda();
        this.fail(BEFORE_HER_BED);
        this.refused(VillagerResidentProvisioner.EXACT_STANCE_UNSAFE);
        this.comesBack();
        assertEquals(List.of(CAVE), this.askedAt());
        assertTrue(this.said("put Ada back where it stood, 40,31,-13", "after 9 failed tries."));
    }

    @Test
    void timeWithoutAPlayerBringsNobodyHome() throws IOException {
        this.parkWithoutAda();
        this.refuse(this.ada, NO_ROOM);
        // Nobody plays for three days, so the host does not run the owners. Then Core cannot say for a while who is there.
        this.now += 3L * 86_400_000L;
        this.core.actors.registryLoading = true;
        for (int pass = 0; pass < 20; pass++) {
            this.villages.pass();
        }
        this.core.actors.registryLoading = false;
        this.villages.pass();
        assertFalse(this.missing().atItsBed());
        this.refuse(this.ada, NO_ROOM);
        assertEquals(2, this.missing().failures(), "one try has happened since, and that counts");
        assertEquals(List.of(CAVE), this.askedAt());
    }

    @Test
    void aWorldThatIsNotLoadedCountsAsAFailedTry() throws IOException {
        final WorldPosition elsewhere = new WorldPosition(UUID.randomUUID(), "minecraft:the_nether", 8.5D, 40.0D, 8.5D, 0.0F, 0.0F);
        this.stands(this.ada, elsewhere);
        this.parkWithoutAda();
        for (int failure = 1; failure <= BEFORE_HER_BED; failure++) {
            final VillagerMissingResident missing = this.missing();
            assertEquals(failure, missing.failures());
            assertEquals("world_unavailable", missing.refusal());
            assertTrue(this.askedAt().isEmpty(), "Core is not asked for a world that is not there");
            this.now += missing.secondsToNextTry() * 1_000L;
            this.villages.pass();
        }
        assertEquals(List.of(HER_BED), this.askedAt(), "the world of her bed is loaded");
        this.comesBack();
        assertEquals(List.of("minecraft:bread x12"), this.given(this.ada));
    }

    @Test
    void whileNeitherWorldIsLoadedATryCountsOnce() throws IOException {
        this.worldLoaded = false;
        this.villages.parking.park(List::of);
        assertTrue(this.villages.parking.unpark());
        this.villages.pass();
        for (int failure = 1; failure <= VillagerParkedReturns.BED_FROM_TRY; failure++) {
            assertEquals(failure, this.missing().failures());
            this.now += this.missing().secondsToNextTry() * 1_000L;
            this.villages.pass();
        }
        assertTrue(this.core.mannequins.submissions.isEmpty());
        this.worldLoaded = true;
        this.now += LONGEST_PAUSE;
        this.villages.pass();
        this.asks(CAVE, MannequinSpawnPlacement.EXACT_STANCE);
    }

    @Test
    void whenHerBedTakesNobodyEitherBothPlacesAreTriedOn() throws IOException {
        this.parkWithoutAda();
        this.fail(BEFORE_HER_BED);
        this.refuse(this.ada, NO_ROOM);
        this.refused(NO_ROOM);
        final VillagerMissingResident missing = this.missing();
        assertEquals(VillagerParkedReturns.BED_FROM_TRY, missing.failures(), "one try, whatever it asked for");
        assertEquals(NO_ROOM, missing.refusal());
        assertEquals(LONGEST_PAUSE / 1_000L, missing.secondsToNextTry());
        assertTrue(missing.goodsKept());
        assertEquals(this.ada, this.villages.roster.byOwner(this.ada.owner()).orElseThrow(), "her bed stays hers");
        assertEquals(List.of(this.ada.identityId()), this.kept().identities());
        assertEquals(List.of(this.ada.identityId()), this.bodies().identities());
        assertEquals(1, this.logged.stream().filter(line -> line.contains("could not restore Ada at 40,31,-13 or at its bed " + this.ada.bedSlotKey()
            + ": " + NO_ROOM + " (try 10). Its bed and goods are kept")).count(), this.logged::toString);

        this.now += LONGEST_PAUSE;
        this.villages.pass();
        this.refuse(this.ada, NO_ROOM);
        this.asks(HER_BED, MannequinSpawnPlacement.SAFE_NEAR_ANCHOR);
        this.refused(NO_ROOM);
        assertEquals(2, this.logged.stream().filter(line -> line.contains("could not restore Ada")).count(), "not said again at each try");

        this.now += LONGEST_PAUSE;
        this.villages.pass();
        this.asks(CAVE, MannequinSpawnPlacement.EXACT_STANCE);
        this.comesBack();
        assertTrue(this.said("put Ada back where it stood, 40,31,-13", "after 11 failed tries."));
    }

    @Test
    void aBedThatIsAPlayersRespawnPointIsNotTaken() throws IOException {
        this.respawnPoints.add(this.world.location(4, 65, 1));
        this.parkWithoutAda();
        this.fail(BEFORE_HER_BED);
        this.refuse(this.ada, NO_ROOM);
        assertEquals(List.of(CAVE), this.askedAt());
        assertEquals(VillagerParkedReturns.BED_FROM_TRY, this.missing().failures());
        assertEquals(VillagerParkedReturns.BED_CLAIMED, this.missing().refusal());
        assertTrue(this.missing().goodsKept());

        this.respawnPoints.clear();
        this.now += LONGEST_PAUSE;
        this.villages.pass();
        this.refuse(this.ada, NO_ROOM);
        this.asks(HER_BED, MannequinSpawnPlacement.SAFE_NEAR_ANCHOR);
        this.comesBack();
    }

    @Test
    void norIsItWhenNoPlaceWasKept() throws IOException {
        this.respawnPoints.add(this.world.location(4, 65, 1));
        this.villages.parking.park(List::of);
        Files.delete(this.villages.directory.resolve(VillagerParkedBodies.FILE_NAME));
        this.restart();
        assertTrue(this.villages.parking.unpark());
        this.villages.pass();
        this.core.mannequins.complete(this.asked(this.rhys).orElseThrow());
        this.villages.pass();
        assertTrue(this.askedAt().isEmpty());
        assertEquals(VillagerParkedReturns.BED_CLAIMED, this.missing().refusal());
        assertTrue(this.missing().place().isEmpty());
        assertTrue(this.missing().atItsBed(), "from the first try on, as her place is not known");

        this.respawnPoints.clear();
        this.now += LONGEST_PAUSE;
        this.villages.pass();
        this.asks(HER_BED, MannequinSpawnPlacement.SAFE_NEAR_ANCHOR);
        this.comesBack();
        assertTrue(this.said("put Ada back at its bed " + this.ada.bedSlotKey() + ", after 1 failed try."));
    }

    @Test
    void aBedThatIsGoneHoldsNobodyBack() throws IOException {
        this.parkWithoutAda();
        this.world.set(4, 64, 0, Material.AIR);
        this.beds.removeFirst();
        this.fail(BEFORE_HER_BED);
        this.refuse(this.ada, NO_ROOM);
        this.asks(HER_BED, MannequinSpawnPlacement.SAFE_NEAR_ANCHOR);
        this.comesBack();
    }

    @Test
    void anotherParkKeepsWhereSheStoodAndHerFailedTries() throws IOException {
        this.parkWithoutAda();
        this.fail(BEFORE_HER_BED - 1);
        this.refuse(this.ada, NO_ROOM);
        assertEquals(BEFORE_HER_BED, this.missing().failures());
        final long since = this.missing().since().toEpochMilli();

        this.villages.parking.park(List::of);
        assertTrue(this.villages.parking.missing().isEmpty(), "all are away now");
        this.restart();
        assertTrue(this.villages.parking.missing().isEmpty());
        assertTrue(this.villages.parking.unpark());
        this.villages.pass();
        this.core.mannequins.complete(this.asked(this.rhys).orElseThrow());
        assertEquals(BEFORE_HER_BED, this.missing().failures());
        assertEquals(since, this.missing().since().toEpochMilli());
        this.asks(CAVE, MannequinSpawnPlacement.EXACT_STANCE);
        this.refuse(this.ada, NO_ROOM);
        this.asks(HER_BED, MannequinSpawnPlacement.SAFE_NEAR_ANCHOR);
        this.comesBack();
        assertEquals(List.of("minecraft:bread x12"), this.given(this.ada));
        assertTrue(this.villages.parking.active());
    }

    @Test
    void oneThatWasBackBeforeAnotherParkStartsAfresh() throws IOException {
        this.parkWithoutAda();
        this.fail(BEFORE_HER_BED);
        // Core has her again, and everyone is parked before a pass saw it.
        this.core.mannequins.complete(this.asked(this.ada).orElseThrow());
        this.core.inventory.carry(this.ada.actorId(), "minecraft:bread", 0);
        this.parkWithoutAda();
        this.refuse(this.ada, NO_ROOM);
        assertEquals(1, this.missing().failures());
        assertFalse(this.missing().atItsBed());
        assertEquals(List.of(CAVE), this.askedAt());
    }

    @Test
    void whoIsOwedAPutBackAtHerBedIsNotAskedForThereTwice() throws IOException {
        this.parkWithoutAda();
        this.fail(BEFORE_HER_BED);
        assertTrue(this.villages.replacements.putBack(this.ada, "the road").orElseThrow().accepted());
        this.refuse(this.ada, NO_ROOM);
        assertEquals(List.of(CAVE), this.askedAt());
        assertTrue(this.villages.parking.missing().isEmpty(), "never two owners for one resident");
        assertTrue(this.said("could not restore Ada: " + NO_ROOM, "What is owed at its bed brings it back."));
    }

    /** Parks everyone and unparks them again. Core brings back Rhys; what becomes of Ada is the test's. */
    private void parkWithoutAda() throws IOException {
        this.parkAndUnpark();
        this.core.mannequins.complete(this.asked(this.rhys).orElseThrow());
        this.villages.pass();
    }

    /** Has as many tries fail where Ada stood, with a player online, until the next one is under way. */
    private void fail(final int tries) {
        for (int failure = 1; failure <= tries; failure++) {
            this.refuse(this.ada, NO_ROOM);
            assertEquals(failure, this.missing().failures());
            assertEquals(failure == BEFORE_HER_BED, this.missing().atItsBed());
            this.now += this.missing().secondsToNextTry() * 1_000L;
            this.villages.pass();
        }
    }

    /** @return what Core is asked for now, at that place */
    private EnsureMannequinRequest asks(final WorldPosition place, final MannequinSpawnPlacement placement) {
        final EnsureMannequinRequest request = this.core.mannequins.requests.get(this.asked(this.ada).orElseThrow());
        assertEquals(place, request.anchoredSpawn());
        assertEquals(placement, request.spawnPlacement());
        return request;
    }

    private void refused(final String code) {
        this.core.mannequins.fail(this.asked(this.ada).orElseThrow(), code);
        this.villages.pass();
    }

    /** Core makes Ada's body where it was asked last: the same two characters live here, and nothing is kept or owed any more. */
    private void comesBack() throws IOException {
        this.core.mannequins.complete(this.asked(this.ada).orElseThrow());
        this.villages.pass();
        assertTrue(this.villages.parking.missing().isEmpty());
        assertEquals(List.of(this.ada, this.rhys), this.villages.roster.all());
        assertTrue(this.kept().identities().isEmpty());
        assertTrue(this.bodies().identities().isEmpty());
        assertEquals(0, this.villages.population.pendingCount(), "nobody new came for her bed");
        assertEquals(0, this.villages.replacements.pendingCount());
    }

    /** @return the places Core was ever asked to make Ada's body at, each once */
    private List<WorldPosition> askedAt() {
        return this.core.mannequins.submissions.stream().filter(request -> request.ownerKey().equals(this.ada.owner().ownerKey()))
            .map(EnsureMannequinRequest::anchoredSpawn).distinct().toList();
    }

    private VillagerMissingResident missing() {
        return this.villages.parking.missing().stream().filter(missing -> missing.resident().equals(this.ada)).findFirst().orElseThrow();
    }

    private boolean said(final String... parts) {
        return this.logged.stream().anyMatch(line -> List.of(parts).stream().allMatch(line::contains));
    }
}
