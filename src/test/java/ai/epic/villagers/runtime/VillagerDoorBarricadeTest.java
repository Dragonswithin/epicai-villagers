package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Difficulty;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDoorBarricade}: on Hard, once the alarm has held a while, a resident
 * inside the building carrying a block fills the two cells just inside its door one by one (one
 * outside never does), and once
 * the alarm has been down a while the blocks are broken again; on Hard a resident barricades its
 * home door at night and opens it in the morning, and a housemate awake for night duty leaves it
 * shut while another sleeps there; a home is not shut while a housemate is still out; a home
 * barricade a restart forgot is opened in the morning, and so, once no one sleeping by it is still in
 * its night, is one by a bed no survey places in a house; a barricade left in a door nobody would
 * open is found from the world and opened from outside, the opener picking both drops up itself;
 * a home whose resident carries one block is shut with one and says so once; on Normal nothing is
 * placed.
 * A regular, between-duty observation records a newly placed block, and the next exact host pass opens it.
 * A resident carrying wood and dirt shuts the door with the wood.
 * A resident standing in the home doorway it is to barricade first walks to a surveyed standing cell further inside;
 * another resident standing there is waited for, said once; and a placement Core refuses again and again waits twice as
 * long each time and says its reason once.
 */
final class VillagerDoorBarricadeTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker);
    private final java.util.Map<ai.epic.core.api.actor.ActorId, ai.epic.core.api.WorldPosition> stances = new java.util.HashMap<>();
    /** Door lower halves by cell, with their facing. */
    private final java.util.Map<String, BlockFace> doors = new java.util.HashMap<>();
    /** The village's chests, near which a barricaded door is looked for. */
    private final List<int[]> places = new java.util.ArrayList<>();

    /** @return a resident's gather stance, as {@code VillagerRallyPoints#stance} reports it */
    private java.util.Optional<ai.epic.core.api.WorldPosition> stance(final ai.epic.core.api.actor.ActorId actorId) {
        return java.util.Optional.ofNullable(this.stances.get(actorId));
    }

    @Test
    void onHardTheDoorIsBarricadedWithTwoBlocksAndOpenedAfterTheAlarm() {
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final VillagerDoorBarricade barricade = this.barricade();
        final Set<String> alarmed = Set.of(this.baker.villageKey());

        barricade.tick(1L, this.capture, alarmed, Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "residents gather first");
        final long placing = 1L + VillagerDoorBarricade.DELAY_TICKS;
        barricade.tick(placing, this.capture, alarmed, Set.of());
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals(64.0D, this.core.worldActions.last().target().y());
        assertEquals(Set.of(this.baker.actorId()), barricade.activeActorIds());
        assertEquals("minecraft:dirt", this.core.inventory.held.get(this.baker.actorId()).value(),
            "the block is taken in hand first, as Core places only a held item");
        this.core.worldActions.complete();
        this.set(0, 64, 1, Material.DIRT);

        barricade.tick(placing + 1L, this.capture, alarmed, Set.of());
        assertEquals(65.0D, this.core.worldActions.last().target().y(), "the cell above next");
        this.core.worldActions.complete();
        this.set(0, 65, 1, Material.DIRT);
        barricade.tick(placing + 2L, this.capture, alarmed, Set.of());
        assertEquals(2, this.core.worldActions.submissions.size());

        barricade.tick(placing + 3L, this.capture, Set.of(), Set.of());
        barricade.tick(placing + 3L + VillagerDoorBarricade.DELAY_TICKS, this.capture, Set.of(), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:dirt", this.core.worldActions.last().expectedBlockKey());
    }

    @Test
    void aResidentCarryingWoodAndDirtShutsTheDoorWithWoodAndKeepsItsDirt() {
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:spruce_planks", 2);
        final VillagerDoorBarricade barricade = this.barricade();
        final Set<String> alarmed = Set.of(this.baker.villageKey());
        barricade.tick(1L, this.capture, alarmed, Set.of());
        barricade.tick(1L + VillagerDoorBarricade.DELAY_TICKS, this.capture, alarmed, Set.of());
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:spruce_planks", this.core.inventory.held.get(this.baker.actorId()).value());
    }

    @Test
    void aResidentOutsideTheBuildingDoesNotShutItselfOut() {
        this.world.difficulty = Difficulty.HARD;
        final VillagerResidentView outside = VillagerResidentViews.view(
            this.world, 12, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(outside.actorId(), "minecraft:dirt", 4);
        final VillagerResidentCapture both = VillagerResidentViews.capture(1L, this.baker, outside);
        final VillagerDoorBarricade barricade = this.barricade();
        final Set<String> alarmed = Set.of(this.baker.villageKey());
        barricade.tick(1L, both, alarmed, Set.of());
        barricade.tick(1L + VillagerDoorBarricade.DELAY_TICKS, both, alarmed, Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "only the one outside carries a block");
    }

    @Test
    void theDoorWaitsForResidentsStillOnTheirWayIn() {
        this.world.difficulty = Difficulty.HARD;
        final VillagerResidentView late = VillagerResidentViews.view(
            this.world, 12, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.stances.put(late.actorId(), ai.epic.villagers.VillagerCoreApiFixture.position(1.5D, 64, 2.5D));
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final VillagerResidentCapture both = VillagerResidentViews.capture(1L, this.baker, late);
        final VillagerDoorBarricade barricade = this.barricade();
        final Set<String> alarmed = Set.of(this.baker.villageKey());
        barricade.tick(1L, both, alarmed, Set.of());
        barricade.tick(1L + VillagerDoorBarricade.DELAY_TICKS, both, alarmed, Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "a resident bound for the building is still outside");
    }

    @Test
    void onHardAResidentBarricadesItsHomeAtNightAndOpensItInTheMorning() {
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final VillagerDoorBarricade barricade = this.barricade();
        final VillagerResidentCapture evening = VillagerResidentViews.capture(1L,
            VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.RETURNING_HOME, false));

        barricade.tick(1L, evening, Set.of(), Set.of());
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind(), "no alarm needed at night on Hard");
        this.core.worldActions.complete();
        this.set(0, 64, 1, Material.DIRT);
        barricade.tick(2L, evening, Set.of(), Set.of());
        this.core.worldActions.complete();
        this.set(0, 65, 1, Material.DIRT);
        barricade.tick(3L, evening, Set.of(), Set.of());
        assertEquals(2, this.core.worldActions.submissions.size());

        barricade.tick(4L, this.capture, Set.of(), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind(), "opened in the morning");
    }

    @Test
    void aHomeWhoseResidentCarriesOneBlockIsShutWithOneAndSaysSoOnce() {
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 1);
        final List<String> said = new java.util.ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                said.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger.getLogger("test").addHandler(handler);
        try {
            final VillagerDoorBarricade barricade = this.barricade();
            final VillagerResidentCapture evening = VillagerResidentViews.capture(1L,
                VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.RETURNING_HOME, false));
            barricade.tick(1L, evening, Set.of(), Set.of());
            this.core.worldActions.complete();
            this.set(0, 64, 1, Material.DIRT);
            this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 0);
            barricade.tick(2L, evening, Set.of(), Set.of());
            barricade.tick(3L, evening, Set.of(), Set.of());
            assertEquals(1, this.core.worldActions.submissions.size(), "no second block to place");
            assertEquals(1L, said.stream().filter(line -> line.contains("is shut with one block, not two")).count(), String.valueOf(said));
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void anAwakeHousemateLeavesTheBarricadeWhileAnotherSleeps() {
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final VillagerResidentView guard = VillagerResidentViews.view(
            this.world, 6, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerDoorBarricade barricade = this.barricade();
        final VillagerResidentCapture night = VillagerResidentViews.capture(1L,
            VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.RETURNING_HOME, false), guard);
        barricade.tick(1L, night, Set.of(), Set.of());
        this.core.worldActions.complete();
        this.set(0, 64, 1, Material.DIRT);
        barricade.tick(2L, night, Set.of(), Set.of());
        assertEquals(2, this.core.worldActions.submissions.size());
        assertTrue(this.core.worldActions.submissions.stream().allMatch(request -> request.kind() == WorldActionKind.PLACE_BLOCK),
            "the night guard does not open it while the baker sleeps");
    }

    @Test
    void aHomeIsNotShutWhileAHousemateIsStillOut() {
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final VillagerResidentView housemate = VillagerResidentViews.view(
            this.world, 3, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.RETURNING_HOME, false
        );
        final VillagerResidentView out = new VillagerResidentView(housemate.resident(), housemate.snapshot(), housemate.world(),
            this.world.location(20.5D, 64.0D, 9.5D), VillagerDailyPhase.RETURNING_HOME, false,
            housemate.villageKey(), housemate.villageCenter());
        final VillagerDoorBarricade barricade = this.barricade();
        final VillagerResidentView evening = VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.RETURNING_HOME, false);
        barricade.tick(1L, VillagerResidentViews.capture(1L, evening, out), Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "the farmer is still out");
        barricade.tick(2L, VillagerResidentViews.capture(2L, evening, housemate), Set.of(), Set.of());
        assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind(), "everyone is home");
    }

    @Test
    void aHomeBarricadeARestartForgotIsOpenedInTheMorning() {
        this.world.difficulty = Difficulty.HARD;
        this.set(0, 64, 1, Material.SPRUCE_LOG);
        this.set(0, 65, 1, Material.DIRT);
        final VillagerDoorBarricade barricade = this.barricade();
        barricade.tick(1L, this.capture, Set.of(), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:spruce_log", this.core.worldActions.last().expectedBlockKey());
    }

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path folder;

    @Test
    void aBarricadeStandingFromBeforeTheLedgerIsAdoptedAndOpenedInTheMorning() throws java.io.IOException {
        // Minds, as director, 2026-11-15: a restart at night must not leave residents walled into their houses.
        this.world.difficulty = Difficulty.HARD;
        this.world.set(0, 64, 1, Material.OAK_PLANKS);
        this.world.set(0, 65, 1, Material.DIRT);
        final VillagerDoorBarricade barricade = this.barricade();
        try (ai.epic.villagers.storage.VillagerDatabase database = ai.epic.villagers.storage.VillagerDatabase.open(
            this.folder.resolve(ai.epic.villagers.storage.VillagerDatabase.FILE_NAME))) {
            barricade.keepBarricadesIn(database);
            barricade.tick(1L, this.capture, Set.of(), Set.of());
            assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
            assertEquals("minecraft:oak_planks", this.core.worldActions.last().expectedBlockKey(), "planks in a doorway are a barricade's");
            assertTrue(this.core.worldActions.last().constraints().naturalBlocksOnly(), "an adopted block may be a player's");
            assertTrue(barricade.ledger().holds(this.world.worldId(), new int[] {0, 65, 1}, "minecraft:dirt"),
                "dirt with no earth round the door is adopted too");
        }
    }

    @Test
    void theHousesOwnPlanksBesideADoorAreNoBarricadeEvenWhileBarricadesAreAdopted() throws java.io.IOException {
        // Live 2026-11-15, village 4: planks in the cells beside the door at 26,68,-1330, which the house's plan records and
        // its builders put back, were broken as a barricade five times in an hour.
        this.world.set(0, 64, 1, Material.OAK_PLANKS);
        this.world.set(0, 65, 1, Material.OAK_PLANKS);
        final VillagerDoorBarricade barricade = this.barricade();
        barricade.buildingsKeptUp((id, x, y, z) -> x == 0 && z == 1 && (y == 64 || y == 65));
        final VillagerResidentView passer = VillagerResidentViews.view(
            this.world, 20, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture outside = VillagerResidentViews.capture(1L, passer);
        try (ai.epic.villagers.storage.VillagerDatabase database = ai.epic.villagers.storage.VillagerDatabase.open(
            this.folder.resolve(ai.epic.villagers.storage.VillagerDatabase.FILE_NAME))) {
            barricade.keepBarricadesIn(database);
            barricade.tick(2L, outside, Set.of(), Set.of());
            barricade.tick(3L, outside, Set.of(), Set.of());
            barricade.tick(3L + VillagerDoorBarricade.LEFTOVER_CHECK_TICKS, outside, Set.of(), Set.of());
            assertTrue(this.core.worldActions.submissions.isEmpty(), "the house's wall: left as it is");
        }
    }

    @Test
    void earthAtABuriedDoorIsLeftWhileBarricadesAreAdopted() throws java.io.IOException {
        this.world.set(0, 64, 1, Material.DIRT);
        this.world.set(0, 65, 1, Material.DIRT);
        this.world.set(0, 64, 2, Material.DIRT);
        this.world.set(0, 65, 2, Material.GRASS_BLOCK);
        final VillagerDoorBarricade barricade = this.barricade();
        final VillagerResidentView passer = VillagerResidentViews.view(
            this.world, 20, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture outside = VillagerResidentViews.capture(1L, passer);
        try (ai.epic.villagers.storage.VillagerDatabase database = ai.epic.villagers.storage.VillagerDatabase.open(
            this.folder.resolve(ai.epic.villagers.storage.VillagerDatabase.FILE_NAME))) {
            barricade.keepBarricadesIn(database);
            barricade.tick(2L, outside, Set.of(), Set.of());
            barricade.tick(3L, outside, Set.of(), Set.of());
            barricade.tick(3L + VillagerDoorBarricade.LEFTOVER_CHECK_TICKS, outside, Set.of(), Set.of());
            assertTrue(this.core.worldActions.submissions.isEmpty(), "earth with earth round it is the ground, left");
        }
    }

    @Test
    void earthAtABuriedDoorNoResidentPlacedIsNoBarricade() {
        // Live 2026-11-15 on the new world: the taiga village read the earth at a door worldgen half buried as a barricade,
        // and its miner broke four blocks of natural dirt.
        this.world.set(0, 64, 1, Material.DIRT);
        this.world.set(0, 65, 1, Material.DIRT);
        final VillagerDoorBarricade barricade = this.barricade();
        final VillagerResidentView passer = VillagerResidentViews.view(
            this.world, 20, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture outside = VillagerResidentViews.capture(1L, passer);
        barricade.tick(2L, outside, Set.of(), Set.of());
        barricade.tick(3L, outside, Set.of(), Set.of());
        barricade.tick(3L + VillagerDoorBarricade.LEFTOVER_CHECK_TICKS, outside, Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "on no record of a resident's placing: ground, left as it is");
    }

    @Test
    void aBarricadeLeftInADoorNobodyWouldOpenIsFoundAndOpenedFromOutside() {
        // The hall's door cells hold dirt, nobody is inside, and no record of a raid or a night names them.
        this.set(0, 64, 1, Material.DIRT);
        this.set(0, 65, 1, Material.DIRT);
        final VillagerDoorBarricade barricade = this.barricade();
        final VillagerResidentView passer = VillagerResidentViews.view(
            this.world, 20, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture outside = VillagerResidentViews.capture(1L, passer);

        barricade.tick(1L, outside, Set.of(passer.villageKey()), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "not during an alarm");
        barricade.tick(2L, outside, Set.of(), Set.of());
        barricade.tick(3L, outside, Set.of(), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(passer.actorId(), this.core.worldActions.last().actorId());
        assertEquals(64.0D, this.core.worldActions.last().target().y());
        final var first = this.originalDirt();
        this.set(0, 64, 1, Material.AIR);
        barricade.tick(4L, outside, Set.of(), Set.of());
        assertEquals(65.0D, this.core.worldActions.last().target().y(), "block after block");
        final var second = this.originalDirt();
        this.set(0, 65, 1, Material.AIR);
        this.core.inventory.droppedItems.add(new ai.epic.core.api.inventory.ItemKey("minecraft:dirt"));
        barricade.tick(5L, outside, Set.of(), Set.of());
        barricade.tick(5L + VillagerDoorBarricade.LEFTOVER_CHECK_TICKS, outside, Set.of(), Set.of());
        assertEquals(2, this.core.worldActions.submissions.size(), "an open door is left alone");
        // The opener picks both drops up itself, as its next step, and is no other owner's until it has.
        assertTrue(barricade.activeActorIds().contains(passer.actorId()));
        barricade.tick(5L + VillagerDoorBarricade.LEFTOVER_CHECK_TICKS + 1L, outside, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.pickups.size());
        assertEquals(passer.actorId(), this.core.inventory.pickups.getLast().actorId());
        assertEquals("minecraft:dirt", this.core.inventory.pickups.getLast().preferredItem().orElseThrow().value());
        assertEquals(1, this.core.inventory.pickups.getLast().maximumAmount());
        assertEquals(first.stack().entityId(), this.core.inventory.pickups.getFirst().exactItemEntity().orElseThrow());
        assertEquals(first.origin(), this.core.inventory.pickups.getFirst().breakOrigin().orElseThrow());
        this.core.inventory.completePickup(1);
        barricade.tick(5L + VillagerDoorBarricade.LEFTOVER_CHECK_TICKS + 2L, outside, Set.of(), Set.of());
        assertEquals(second.stack().entityId(), this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());
        assertEquals(second.origin(), this.core.inventory.pickups.getLast().breakOrigin().orElseThrow());
        this.core.inventory.completePickup(1);
        barricade.tick(5L + VillagerDoorBarricade.LEFTOVER_CHECK_TICKS + 3L, outside, Set.of(), Set.of());
        assertTrue(barricade.activeActorIds().isEmpty(), "picked up, so free again");
        assertEquals(Set.of(passer.actorId()), barricade.pickingUp(6L), "the opener is left to pick its drops up");
        assertTrue(barricade.pickingUp(5L + VillagerDoorBarricade.PICK_UP_TICKS).isEmpty());
    }

    @Test
    void aSealedHouseTheSurveyDoesNotSeeIsFoundByItsChestAndItsBreakLeavesAPlayersBlockAlone() {
        // A door at 30,64,5 facing east with dirt just inside, beside a chest at 33,64,5: no surveyed building.
        this.doors.put("30,64,5", BlockFace.EAST);
        this.set(31, 64, 5, Material.DIRT);
        this.places.add(new int[] {33, 64, 5});
        final VillagerDoorBarricade barricade = this.barricade();
        final VillagerResidentView passer = VillagerResidentViews.view(
            this.world, 20, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture outside = VillagerResidentViews.capture(1L, passer);
        barricade.tick(2L, outside, Set.of(), Set.of());
        barricade.tick(3L, outside, Set.of(), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(31.5D, this.core.worldActions.last().target().x());
        // Live 2026-11-15, village 4: Graham's own logs just inside his east-facing door, on the record, could not be opened
        // after a restart while they were broken as blocks of unknown placement.
        assertFalse(this.core.worldActions.last().constraints().naturalBlocksOnly(), "its own barricade, on record, is broken as the village's");
    }

    @Test
    void aNightGuardRestingByDayKeepsNoDoorShut() {
        // Dirt in the hall's door; the baker, whose bed is in the hall, rests there in broad daylight.
        this.set(0, 64, 1, Material.DIRT);
        this.set(0, 65, 1, Material.DIRT);
        final VillagerDoorBarricade barricade = this.barricade();
        final VillagerResidentView resting = VillagerResidentViews.view(
            this.world, 4, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.RETURNING_HOME, false);
        final VillagerResidentView passer = VillagerResidentViews.view(
            this.world, 20, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture both = VillagerResidentViews.capture(1L, resting, passer);

        this.world.time(18_000L);
        barricade.tick(2L, both, Set.of(), Set.of());
        barricade.tick(3L, both, Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "at night a sleeper's door stays shut");

        this.world.time(6_000L);
        barricade.tick(3L + VillagerDoorBarricade.LEFTOVER_CHECK_TICKS, both, Set.of(), Set.of());
        barricade.tick(4L + VillagerDoorBarricade.LEFTOVER_CHECK_TICKS, both, Set.of(), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(passer.actorId(), this.core.worldActions.last().actorId(), "by day the nearest awake resident opens it");
    }

    @Test
    void aLeftoverCoreWillNotLetAResidentBreakIsGivenUp() {
        this.set(0, 64, 1, Material.DIRT);
        final VillagerDoorBarricade barricade = this.barricade();
        final VillagerResidentView passer = VillagerResidentViews.view(
            this.world, 20, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture outside = VillagerResidentViews.capture(1L, passer);
        long tick = 2L;
        for (int attempt = 0; attempt < VillagerDoorBarricade.LEFTOVER_ATTEMPTS; attempt++) {
            barricade.tick(tick, outside, Set.of(), Set.of());
            barricade.tick(tick + 1L, outside, Set.of(), Set.of());
            this.core.worldActions.fail("approach_failed");
            tick += VillagerDoorBarricade.RETRY_TICKS + 2L;
        }
        final int tried = this.core.worldActions.submissions.size();
        for (int pass = 0; pass < 4; pass++) {
            tick += VillagerDoorBarricade.LEFTOVER_CHECK_TICKS;
            barricade.tick(tick, outside, Set.of(), Set.of());
        }
        assertEquals(tried, this.core.worldActions.submissions.size(), "left alone after " + tried + " tries");
        assertTrue(tried >= 1 && tried <= VillagerDoorBarricade.LEFTOVER_ATTEMPTS, "tried " + tried);
    }

    @Test
    void aBarricadeByABedNoSurveyPlacesInAHouseIsOpenedOnceItsSleepersAreUp() {
        this.doors.put("40,64,2", BlockFace.SOUTH);
        this.world.set(40, 64, 2, Material.OAK_DOOR);
        this.set(40, 64, 1, Material.OAK_PLANKS);
        this.set(40, 65, 1, Material.OAK_PLANKS);
        final VillagerResidentView sealed = VillagerResidentViews.view(
            this.world, 40, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView sleeper = VillagerResidentViews.withPhase(VillagerResidentViews.view(
            this.world, 42, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        ), VillagerDailyPhase.SLEEPING, false);
        final VillagerDoorBarricade barricade = this.barricade();
        barricade.tick(1L, VillagerResidentViews.capture(1L, sealed, sleeper), Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "a housemate still sleeps by that door");

        barricade.tick(2L, VillagerResidentViews.capture(2L, sealed), Set.of(), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(), "it looks again only after a while");
        barricade.tick(1L + VillagerDoorBarricade.SHUT_CHECK_TICKS, VillagerResidentViews.capture(3L, sealed), Set.of(), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind(), "on any difficulty");
        assertEquals(List.of(40.5D, 64.0D, 1.5D), List.of(this.core.worldActions.last().target().x(),
            this.core.worldActions.last().target().y(), this.core.worldActions.last().target().z()));
        assertEquals("minecraft:oak_planks", this.core.worldActions.last().expectedBlockKey());

        this.core.worldActions.complete();
        this.set(40, 64, 1, Material.AIR);
        barricade.tick(2L + VillagerDoorBarricade.SHUT_CHECK_TICKS, VillagerResidentViews.capture(4L, sealed), Set.of(), Set.of());
        barricade.tick(3L + VillagerDoorBarricade.SHUT_CHECK_TICKS, VillagerResidentViews.capture(5L, sealed), Set.of(), Set.of());
        assertEquals(65.0D, this.core.worldActions.last().target().y(), "the block above at once, without waiting for the next look");
    }

    @Test
    void anUnbarricadeHeldUpByARunningWalkEndsThatWalkAndComesFirst() {
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final VillagerDoorBarricade barricade = this.barricade();
        final List<ai.epic.core.api.actor.ActorId> released = new java.util.ArrayList<>();
        barricade.releaseBeforeOpening(released::add);
        final VillagerResidentCapture evening = VillagerResidentViews.capture(1L,
            VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.RETURNING_HOME, false));
        barricade.tick(1L, evening, Set.of(), Set.of());
        this.core.worldActions.complete();
        this.set(0, 64, 1, Material.DIRT);
        barricade.tick(2L, evening, Set.of(), Set.of());
        this.core.worldActions.complete();
        this.set(0, 65, 1, Material.DIRT);
        barricade.tick(3L, evening, Set.of(), Set.of());

        // Live 2026-11-13: six refusals in a minute while other walks were asked of the one opening the door.
        this.core.worldActions.decide = request -> ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, VillagerDoorBarricade.NAVIGATION_ACTIVE, "fixture");
        barricade.tick(10L, this.capture, Set.of(), Set.of());
        assertEquals(List.of(this.baker.actorId()), released, "its other work is ended");
        assertTrue(barricade.activeActorIds().contains(this.baker.actorId()), "and no owner asks another walk of it");

        this.core.worldActions.decide = null;
        final int before = this.core.worldActions.submissions.size();
        barricade.tick(10L + VillagerDoorBarricade.DOOR_FIRST_RETRY_TICKS, this.capture, Set.of(), Set.of());
        assertEquals(before + 1, this.core.worldActions.submissions.size(), "asked again a second later, not after the usual wait");
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
    }

    @Test
    void whoeverStandsBehindItsOwnShutDoorIsGivenNoErrandUntilItIsOpen() {
        // Live 2026-11-13: Alina, inside beside her blocked door, was sent to the storehouse chest three times and every walk failed.
        this.world.difficulty = Difficulty.HARD;
        this.set(0, 64, 1, Material.DIRT);
        this.set(0, 65, 1, Material.DIRT);
        final VillagerResidentView housemate = VillagerResidentViews.view(
            this.world, 2, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture morning = VillagerResidentViews.capture(1L, this.baker, housemate);
        final VillagerDoorBarricade barricade = this.barricade();

        barricade.tick(1L, morning, Set.of(), Set.of());
        assertEquals(this.baker.actorId(), this.core.worldActions.last().actorId());
        assertEquals(Set.of(this.baker.actorId(), housemate.actorId()), barricade.shutIn(), "both stand behind the shut door");
        assertTrue(barricade.activeActorIds().contains(housemate.actorId()), "no owner sends the one not opening it anywhere");

        this.core.worldActions.complete();
        this.set(0, 64, 1, Material.AIR);
        barricade.tick(2L, morning, Set.of(), Set.of());
        assertTrue(barricade.shutIn().contains(housemate.actorId()), "one block still stops a walker");
        this.core.worldActions.complete();
        this.set(0, 65, 1, Material.AIR);
        barricade.tick(3L, morning, Set.of(), Set.of());
        assertTrue(barricade.shutIn().isEmpty(), "free once the door is open");
    }

    @Test
    void aDoorThatStaysShutFreesThoseBehindItAfterTheHold() {
        this.world.difficulty = Difficulty.HARD;
        this.set(0, 64, 1, Material.DIRT);
        this.set(0, 65, 1, Material.DIRT);
        final VillagerResidentView housemate = VillagerResidentViews.view(
            this.world, 2, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture morning = VillagerResidentViews.capture(1L, this.baker, housemate);
        this.core.worldActions.decide = request -> ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, "fixture_refused", "fixture");
        final VillagerDoorBarricade barricade = this.barricade();

        barricade.tick(1L, morning, Set.of(), Set.of());
        assertTrue(barricade.shutIn().contains(housemate.actorId()));
        barricade.tick(1L + VillagerShutInHold.HOLD_TICKS, morning, Set.of(), Set.of());
        assertTrue(barricade.shutIn().isEmpty(), "the hold must not become a cage of its own");
        assertTrue(!barricade.activeActorIds().contains(housemate.actorId()));
    }

    @Test
    void aBreakerPicksItsDropsUpOnceTheDoorItOpensIsOpen() {
        this.world.difficulty = Difficulty.HARD;
        this.set(0, 64, 1, Material.DIRT);
        this.set(0, 65, 1, Material.DIRT);
        final VillagerDoorBarricade barricade = this.barricade();
        barricade.tick(1L, this.capture, Set.of(), Set.of());
        final var first = this.originalDirt();
        this.set(0, 64, 1, Material.AIR);
        this.core.inventory.droppedItems.add(new ai.epic.core.api.inventory.ItemKey("minecraft:dirt"));
        this.core.worldActions.decide = request -> ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, "fixture_refused", "fixture");
        barricade.tick(2L, this.capture, Set.of(), Set.of());
        barricade.tick(2L + 5L * VillagerBarricadeDrops.SETTLE_TICKS, this.capture, Set.of(), Set.of());
        assertTrue(this.core.inventory.pickups.isEmpty(), "the upper block first: a walk to the drop would leave the door half shut");

        this.core.worldActions.decide = null;
        barricade.tick(2L + VillagerDoorBarricade.RETRY_TICKS, this.capture, Set.of(), Set.of());
        assertEquals(65.0D, this.core.worldActions.last().target().y());
        final var second = this.originalDirt();
        this.set(0, 65, 1, Material.AIR);
        barricade.tick(3L + VillagerDoorBarricade.RETRY_TICKS, this.capture, Set.of(), Set.of());
        barricade.tick(3L + VillagerDoorBarricade.RETRY_TICKS + VillagerBarricadeDrops.SETTLE_TICKS, this.capture, Set.of(), Set.of());
        assertEquals(1, this.core.inventory.pickups.size());
        assertEquals(1, this.core.inventory.pickups.getLast().maximumAmount());
        assertEquals(first.stack().entityId(), this.core.inventory.pickups.getFirst().exactItemEntity().orElseThrow());
        assertEquals(first.origin(), this.core.inventory.pickups.getFirst().breakOrigin().orElseThrow());
        this.core.inventory.completePickup(1);
        barricade.tick(4L + VillagerDoorBarricade.RETRY_TICKS + VillagerBarricadeDrops.SETTLE_TICKS, this.capture, Set.of(), Set.of());
        assertEquals(second.stack().entityId(), this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());
        assertEquals(second.origin(), this.core.inventory.pickups.getLast().breakOrigin().orElseThrow());
    }

    @Test
    void theNearestOfThoseSleepingByAnUnsurveyedShutDoorOpensIt() {
        // Live 2026-11-13: Raymond, twelve blocks off on another house's ladder, was given his door while Alina stood beside it.
        this.doors.put("40,64,2", BlockFace.SOUTH);
        this.world.set(40, 64, 2, Material.OAK_DOOR);
        this.set(40, 64, 1, Material.OAK_PLANKS);
        this.set(40, 65, 1, Material.OAK_PLANKS);
        final VillagerResidentView far = VillagerResidentViews.view(
            this.world, 50, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView beside = VillagerResidentViews.view(
            this.world, 40, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerDoorBarricade barricade = this.barricade();

        barricade.tick(1L, VillagerResidentViews.capture(1L, far, beside), Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(beside.actorId(), this.core.worldActions.last().actorId());
        assertTrue(barricade.shutIn().containsAll(Set.of(far.actorId(), beside.actorId())), "both sleep by the shut door");
    }

    @Test
    void oneStandingFarFromItsShutDoorIsNeitherHeldBehindItNorSentToOpenIt() {
        // Live 2026-11-15, village 4, after the 21:26 restart: Graham, 70 blocks off, was given his own door to open and
        // Kate, 50 blocks east, was held as behind it; Villagers' break walked Graham across the village and timed out.
        this.doors.put("40,64,2", BlockFace.SOUTH);
        this.world.set(40, 64, 2, Material.OAK_DOOR);
        this.set(40, 64, 1, Material.OAK_PLANKS);
        this.set(40, 65, 1, Material.OAK_PLANKS);
        final VillagerResidentView graham = VillagerResidentViews.view(
            this.world, 40, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final org.bukkit.Location away = graham.position().clone();
        away.setZ(70.5D);
        final VillagerResidentView farAway = new VillagerResidentView(graham.resident(), graham.snapshot(), graham.world(), away,
            VillagerDailyPhase.ACTIVE, false, graham.villageKey(), graham.villageCenter());
        final VillagerDoorBarricade barricade = this.barricade();
        barricade.tick(1L, VillagerResidentViews.capture(1L, farAway), Set.of(), Set.of());
        assertFalse(barricade.shutIn().contains(graham.actorId()), "70 blocks off, it is not held as behind it");
        final org.bukkit.Location outside = graham.position().clone();
        outside.setZ(4.5D);
        final VillagerResidentView atTheDoor = new VillagerResidentView(graham.resident(), graham.snapshot(), graham.world(), outside,
            VillagerDailyPhase.ACTIVE, false, graham.villageKey(), graham.villageCenter());
        barricade.tick(1L + VillagerDoorBarricade.SHUT_CHECK_TICKS, VillagerResidentViews.capture(2L, atTheDoor), Set.of(), Set.of());
        assertFalse(barricade.shutIn().contains(graham.actorId()), "standing outside, beside the door, it is not behind it");
    }

    @Test
    void aBarricadeStepPastItsTimeIsCancelledInCoreBeforeItIsAskedAgain() {
        // Live 2026-11-15, 21:26 to 21:27: Graham's break was given up at 60 s while Core still walked him to it, and the
        // retry was refused navigation_active by that very walk.
        this.world.difficulty = Difficulty.HARD;
        this.set(0, 64, 1, Material.SPRUCE_LOG);
        final VillagerDoorBarricade barricade = this.barricade();
        barricade.tick(1L, this.capture, Set.of(), Set.of());
        final ai.epic.core.api.world.WorldActionRequestId first = this.core.worldActions.last().requestId();
        barricade.tick(2L + VillagerDoorBarricade.STEP_TIMEOUT_TICKS, this.capture, Set.of(), Set.of());
        assertTrue(this.core.worldActions.cancelled.contains(first), "ended in Core, not only forgotten");
    }

    @Test
    void aDirtBarricadeGrownOverWithGrassIsStillBrokenInTheMorning() {
        // Minds' scout, 2026-11-14: a dirt block in Annette's doorway turned to grass and was taken as gone, never broken.
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final VillagerDoorBarricade barricade = this.barricade();
        final VillagerResidentCapture evening = VillagerResidentViews.capture(1L,
            VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.RETURNING_HOME, false));
        barricade.tick(1L, evening, Set.of(), Set.of());
        this.core.worldActions.complete();
        this.set(0, 64, 1, Material.DIRT);
        barricade.tick(2L, evening, Set.of(), Set.of());
        this.core.worldActions.complete();
        this.set(0, 65, 1, Material.DIRT);
        barricade.tick(3L, evening, Set.of(), Set.of());

        this.set(0, 64, 1, Material.GRASS_BLOCK);
        barricade.tick(4L, this.capture, Set.of(), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(64.0D, this.core.worldActions.last().target().y(), "the grown-over block is broken, not passed over");
        assertEquals("minecraft:grass_block", this.core.worldActions.last().expectedBlockKey());
    }

    @Test
    void aGrownOverBarricadeLeftFromBeforeARestartIsFoundToo() {
        this.world.difficulty = Difficulty.HARD;
        this.set(0, 64, 1, Material.GRASS_BLOCK);
        this.set(0, 65, 1, Material.DIRT);
        final VillagerDoorBarricade barricade = this.barricade();
        barricade.tick(1L, this.capture, Set.of(), Set.of());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals("minecraft:grass_block", this.core.worldActions.last().expectedBlockKey());
    }

    @Test
    void aRefusedPlacementWaitsBeforeItIsTriedAgain() {
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final VillagerDoorBarricade barricade = this.barricade();
        final VillagerResidentCapture evening = VillagerResidentViews.capture(1L,
            VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.RETURNING_HOME, false));
        this.core.worldActions.decide = request -> ai.epic.core.api.ApiResult.failure(
            ai.epic.core.api.ApiOutcome.CONFLICT, "carried_item_not_held", "fixture");
        barricade.tick(1L, evening, Set.of(), Set.of());
        barricade.tick(2L, evening, Set.of(), Set.of());
        assertEquals(1, this.core.worldActions.submissions.size(), "no retry on the next pass");
        barricade.tick(1L + VillagerDoorBarricade.RETRY_TICKS, evening, Set.of(), Set.of());
        assertEquals(2, this.core.worldActions.submissions.size());
    }

    @Test
    void aRefusedPlacementBacksOffTwiceAsLongEachTimeAndSaysItsReasonOnce() {
        // Live 2026-11-29 on the test server: "Faye barricades the door at 794,68,560 refused: target_obstructed" 66 times, every
        // ten seconds, 9 to 14 a night, on all six nights.
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final List<String> said = new java.util.ArrayList<>();
        final java.util.logging.Handler handler = this.listen(said);
        try {
            final VillagerDoorBarricade barricade = this.barricade();
            final VillagerResidentCapture evening = VillagerResidentViews.capture(1L,
                VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.RETURNING_HOME, false));
            this.core.worldActions.decide = request -> ai.epic.core.api.ApiResult.failure(
                ai.epic.core.api.ApiOutcome.CONFLICT, "target_obstructed", "fixture");
            final long wait = VillagerDoorBarricade.RETRY_TICKS;
            barricade.tick(1L, evening, Set.of(), Set.of());
            barricade.tick(1L + wait, evening, Set.of(), Set.of());
            assertEquals(2, this.core.worldActions.submissions.size(), "the second try after the first wait");
            barricade.tick(1L + 2L * wait, evening, Set.of(), Set.of());
            assertEquals(2, this.core.worldActions.submissions.size(), "the third not after the same wait again");
            barricade.tick(1L + 3L * wait, evening, Set.of(), Set.of());
            assertEquals(3, this.core.worldActions.submissions.size(), "but after twice the wait");
            for (long tick = 1L + 3L * wait; tick < 1L + 7L * wait; tick += 10L) {
                barricade.tick(tick, evening, Set.of(), Set.of());
            }
            assertEquals(3, this.core.worldActions.submissions.size(), "and the fourth after four times the wait");
            barricade.tick(1L + 7L * wait, evening, Set.of(), Set.of());
            assertEquals(4, this.core.worldActions.submissions.size());
            assertEquals(1L, said.stream().filter(line -> line.contains("barricades the door at 0,64,1 refused: target_obstructed")).count(),
                "the same refusal is said once: " + said);
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void aResidentStandingInItsDoorwayStepsFurtherInsideBeforeItBarricades() {
        // Live 2026-11-29 on the test server: Faye's stand by her bed was the cell just inside her door, 794.5,68,560.5; Core places
        // no block into a cell a body stands in, no placement ever succeeded, and her door stood open every night.
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final List<String> said = new java.util.ArrayList<>();
        final java.util.logging.Handler handler = this.listen(said);
        try {
            final VillagerDoorBarricade barricade = this.barricade();
            final VillagerResidentView inDoorway = this.at(this.baker, 0.5D, 1.5D, VillagerDailyPhase.RETURNING_HOME);
            barricade.tick(1L, VillagerResidentViews.capture(1L, inDoorway), Set.of(), Set.of());
            assertTrue(this.core.worldActions.submissions.isEmpty(), "no block is asked into the cell its own body stands in");
            assertEquals(1, this.core.navigation.submissions.size(), "one walk further inside");
            final ai.epic.core.api.navigation.NavigationRequest step = this.core.navigation.submissions.getFirst();
            assertEquals(1.5D, step.target().x(), 0.01D, "to the surveyed standing cell nearest the doorway, never the doorway's own");
            assertEquals(2.5D, step.target().z(), 0.01D);
            assertTrue(barricade.activeActorIds().contains(this.baker.actorId()), "the barricade drives it meanwhile");
            barricade.tick(2L, VillagerResidentViews.capture(2L, inDoorway), Set.of(), Set.of());
            assertEquals(1, this.core.navigation.submissions.size(), "while it walks nothing more is asked");
            assertTrue(this.core.worldActions.submissions.isEmpty());

            this.core.navigation.arrive(this.core.navigation.requestsFor(this.baker.actorId()).getFirst());
            final VillagerResidentView inside = this.at(this.baker, 1.5D, 2.5D, VillagerDailyPhase.RETURNING_HOME);
            barricade.tick(3L, VillagerResidentViews.capture(3L, inside), Set.of(), Set.of());
            assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind(), "then it places");
            assertEquals(64.0D, this.core.worldActions.last().target().y());
            assertEquals(1L, said.stream().filter(line -> line.contains("stands in the doorway it is to barricade at 0,64,1: it first steps inside to 1,64,2")).count(),
                String.valueOf(said));
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void aStepInsideThatFailsOrLeavesItInTheDoorwayIsHeldBackAndSaidOnce() {
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final List<String> said = new java.util.ArrayList<>();
        final java.util.logging.Handler handler = this.listen(said);
        try {
            final VillagerDoorBarricade barricade = this.barricade();
            final VillagerResidentView inDoorway = this.at(this.baker, 0.5D, 1.5D, VillagerDailyPhase.RETURNING_HOME);
            final long wait = VillagerDoorBarricade.RETRY_TICKS;
            barricade.tick(1L, VillagerResidentViews.capture(1L, inDoorway), Set.of(), Set.of());
            this.core.navigation.fail(this.core.navigation.requestsFor(this.baker.actorId()).getFirst());
            barricade.tick(2L, VillagerResidentViews.capture(2L, inDoorway), Set.of(), Set.of());
            barricade.tick(3L, VillagerResidentViews.capture(3L, inDoorway), Set.of(), Set.of());
            assertEquals(1, this.core.navigation.submissions.size(), "a failed step is not asked again at once");
            assertTrue(this.core.worldActions.submissions.isEmpty());
            assertFalse(barricade.activeActorIds().contains(this.baker.actorId()));
            barricade.tick(2L + wait, VillagerResidentViews.capture(2L + wait, inDoorway), Set.of(), Set.of());
            assertEquals(2, this.core.navigation.submissions.size(), "but after the wait");
            // Arrived by Core's word, yet its body is still in the cells: held back twice as long, not walked round and round.
            this.core.navigation.arrive(this.core.navigation.requestsFor(this.baker.actorId()).getLast());
            for (long tick = 3L + wait; tick < 3L + 3L * wait; tick += 10L) {
                barricade.tick(tick, VillagerResidentViews.capture(tick, inDoorway), Set.of(), Set.of());
            }
            assertEquals(2, this.core.navigation.submissions.size());
            assertTrue(this.core.worldActions.submissions.isEmpty());
            barricade.tick(3L + 3L * wait, VillagerResidentViews.capture(3L + 3L * wait, inDoorway), Set.of(), Set.of());
            assertEquals(3, this.core.navigation.submissions.size());
            assertEquals(1L, said.stream().filter(line -> line.contains("waits to barricade the door at 0,64,1: its step inside from the doorway ended")).count(),
                String.valueOf(said));
            assertEquals(1L, said.stream().filter(line -> line.contains("it still stands in the doorway itself after its step inside")).count(),
                String.valueOf(said));
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void anotherResidentStandingInTheDoorwayIsWaitedForAndSaidOnce() {
        this.world.difficulty = Difficulty.HARD;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 2, "farmer", VillagerScheduleKind.NIGHT_OWL, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView home = VillagerResidentViews.withPhase(this.baker, VillagerDailyPhase.RETURNING_HOME, false);
        final List<String> said = new java.util.ArrayList<>();
        final java.util.logging.Handler handler = this.listen(said);
        try {
            final VillagerDoorBarricade barricade = this.barricade();
            final VillagerResidentView inDoorway = this.at(farmer, 0.5D, 1.5D, VillagerDailyPhase.ACTIVE);
            final long wait = VillagerDoorBarricade.RETRY_TICKS;
            barricade.tick(1L, VillagerResidentViews.capture(1L, home, inDoorway), Set.of(), Set.of());
            barricade.tick(1L + wait, VillagerResidentViews.capture(1L + wait, home, inDoorway), Set.of(), Set.of());
            assertTrue(this.core.worldActions.submissions.isEmpty(), "no block is asked into a cell another resident stands in");
            assertTrue(this.core.navigation.submissions.isEmpty(), "and nobody is walked: it waits");
            assertEquals(1L, said.stream().filter(line -> line.contains("Resident4 waits to barricade the door at 0,64,1: Resident2 stands in the doorway.")).count(),
                String.valueOf(said));
            final long clear = 1L + 3L * wait;
            barricade.tick(clear, VillagerResidentViews.capture(clear, home, this.at(farmer, 2.5D, 3.5D, VillagerDailyPhase.ACTIVE)), Set.of(), Set.of());
            assertEquals(WorldActionKind.PLACE_BLOCK, this.core.worldActions.last().kind(), "the doorway clear, it places");
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    /** @return a resident's view standing at a place on the hall's floor in a phase */
    private VillagerResidentView at(final VillagerResidentView view, final double x, final double z, final VillagerDailyPhase phase) {
        return new VillagerResidentView(view.resident(), view.snapshot(), view.world(), this.world.location(x, 64.0D, z), phase, false,
            view.villageKey(), view.villageCenter());
    }

    /** Keeps what the barricades say to the test logger; the caller removes the handler it is given. */
    private java.util.logging.Handler listen(final List<String> said) {
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                said.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger.getLogger("test").addHandler(handler);
        return handler;
    }

    @Test
    void onNormalNothingIsPlaced() {
        this.core.inventory.carry(this.baker.actorId(), "minecraft:dirt", 4);
        final VillagerDoorBarricade barricade = this.barricade();
        final Set<String> alarmed = Set.of(this.baker.villageKey());
        barricade.tick(1L, this.capture, alarmed, Set.of());
        barricade.tick(1L + VillagerDoorBarricade.DELAY_TICKS, this.capture, alarmed, Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty());
    }

    private VillagerBreakYield originalDirt() {
        final var action = this.core.worldActions.last();
        assertTrue(action.trackBreakDrops());
        final var drop = new ai.epic.core.api.world.WorldActionDrop(java.util.UUID.randomUUID(), java.util.UUID.randomUUID(),
            this.world.worldId(), new ai.epic.core.api.inventory.ItemKey("minecraft:dirt"), 1);
        this.core.worldActions.completeBreak(List.of(drop));
        return new VillagerBreakYield(action.requestId(), drop);
    }

    @Test
    void openingALegacyDoorWithNoObservedLootLeavesPlayerItemsInPlace() {
        this.world.difficulty = Difficulty.HARD;
        this.set(0, 64, 1, Material.DIRT);
        final var door = this.barricade();
        door.tick(1L, this.capture, Set.of(), Set.of());
        this.core.worldActions.complete();
        this.set(0, 64, 1, Material.AIR);
        this.core.inventory.droppedItems.add(new ai.epic.core.api.inventory.ItemKey("minecraft:dirt"));
        door.tick(2L, this.capture, Set.of(), Set.of());
        door.tick(100L, this.capture, Set.of(), Set.of());
        assertEquals(0, this.core.inventory.pickupsAsked);
    }

    @Test
    void routineDoorDiscoveryAndPlanningRunOnDifferentTicksBeforeTheSameFirstOpening() {
        final long[] now = {1L};
        final java.util.Map<Long,Runnable> callbacks = new java.util.HashMap<>();
        final var scans = new java.util.ArrayList<Long>();
        final var plans = new java.util.ArrayList<Long>();
        final var door = barricade(key -> { scans.add(now[0]); return this.places; });
        final var outside = VillagerResidentViews.capture(1L,VillagerResidentViews.view(
            world,20,"miner",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false));
        final var phases = new VillagerDutyMaintenance((delay, action) -> {
            final long when = now[0] + delay;
            assertTrue(callbacks.putIfAbsent(when,action) == null);
            return () -> callbacks.remove(when,action);
        }, () -> now[0], original -> original == outside);
        door.phaseMaintenance(phases, key -> true);
        for (now[0] = 1; now[0] <= 211; now[0]++) {
            final long t = now[0];
            if (t % 10 == 1) {
                phases.begin(t,outside);
                phases.plan(t,plans::add);
                door.tick(t,outside,Set.of(),Set.of());
            }
            if (t == 203) set(0,64,1,Material.DIRT);
            final Runnable callback = callbacks.remove(t);
            if (callback != null) callback.run();
            if (t < 211) assertTrue(core.worldActions.submissions.isEmpty(), "discovery cannot submit a break");
        }
        assertEquals(List.of(1L,205L),scans);
        assertEquals(1L,plans.getFirst().longValue());
        assertTrue(plans.subList(1,plans.size()).stream().allMatch(t -> t % 10 == 3));
        assertEquals(1,core.worldActions.submissions.size());
        assertEquals(WorldActionKind.BREAK_BLOCK,core.worldActions.last().kind());
        assertEquals(outside.residents().getFirst().actorId(),core.worldActions.last().actorId());
        assertEquals(64.0D,core.worldActions.last().target().y());
    }

    @Test
    void sixNewVillagesLookImmediatelyThenRepeatOnDistinctOrdinaryPasses() {
        verifyFollowups(6, 1);
    }

    @Test
    void twelveEligibleVillagesShareTheSixFollowupSlotsWithoutMissingADeadline() {
        verifyFollowups(12, 2);
    }

    private void verifyFollowups(final int villages, final int maximumPerPass) {
        final var scans = new java.util.ArrayList<String>();
        final var door = barricade(key -> { scans.add(key); return List.of(); });
        final var residents = new java.util.ArrayList<VillagerResidentView>();
        for (int i = 0; i < villages; i++) {
            final var view = VillagerResidentViews.view(world, i * 100, "miner",
                VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
            residents.add(new VillagerResidentView(view.resident(), view.snapshot(), view.world(), view.position(),
                view.phase(), view.onDuty(), "village-" + i, view.villageCenter()));
        }
        final var capture = new VillagerResidentCapture(residents, true, 10L);
        door.tick(10L, capture, Set.of(), Set.of());
        assertEquals(capture.villages().keySet(), Set.copyOf(scans));
        assertEquals(villages, scans.size(), "no first discovery is deferred");

        final var firstRepeat = new java.util.HashMap<String, Long>();
        final var secondRepeat = new java.util.HashMap<String, Long>();
        for (long tick = 20; tick <= 410; tick += VillagerRuntimeHost.PERIOD_TICKS) {
            scans.clear();
            door.tick(tick, capture, Set.of(), Set.of());
            assertTrue(scans.size() <= maximumPerPass, "routine scans should not bunch on tick " + tick);
            if (scans.isEmpty()) continue;
            for (String key : scans) {
                if (firstRepeat.putIfAbsent(key, tick) != null) secondRepeat.put(key, tick);
            }
        }
        assertEquals(capture.villages().keySet(), firstRepeat.keySet());
        assertEquals(capture.villages().keySet(), secondRepeat.keySet());
        firstRepeat.forEach((key, first) -> {
            assertTrue(first >= 160 && first <= 210);
            assertEquals(VillagerDoorBarricade.LEFTOVER_CHECK_TICKS, secondRepeat.get(key) - first);
        });

        scans.clear();
        door.tick(860, capture, capture.villages().keySet(), Set.of());
        assertTrue(scans.isEmpty(), "an overdue alarm remains in charge");
        door.tick(870, capture, Set.of(), Set.of());
        assertEquals(capture.villages().keySet(), Set.copyOf(scans), "every overdue village looks on its first quiet pass");
        assertEquals(villages, scans.size());
        door.stop();
        scans.clear();
        door.tick(880, capture, Set.of(), Set.of());
        assertEquals(villages, scans.size(), "stopped schedules cannot postpone the next start");
    }

    /** Cells set to a block in a door, as a resident's placing would record them; air breaks the record. */
    private final java.util.Map<String, Object[]> recorded = new java.util.LinkedHashMap<>();
    private VillagerDoorBarricade current;

    /** Sets a block as a resident's placing or breaking would leave it, and keeps the ledger to it. */
    private void set(final int x, final int y, final int z, final Material material) {
        this.world.set(x, y, z, material);
        final int[] cell = {x, y, z};
        if (material == Material.AIR) {
            this.recorded.remove(x + "," + y + "," + z);
            if (this.current != null) {
                this.current.ledger().removed(this.world.worldId(), cell);
            }
        } else {
            this.recorded.put(x + "," + y + "," + z, new Object[] {cell, material.getKey().toString()});
            if (this.current != null) {
                this.current.ledger().placed(this.world.worldId(), cell, material.getKey().toString());
            }
        }
    }

    private VillagerDoorBarricade barricade() {
        return barricade(key -> this.places);
    }

    private VillagerDoorBarricade barricade(final java.util.function.Function<String, List<int[]>> places) {
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(this.core.survey, Logger.getLogger("test"));
        final SurveyedBuilding hall = VillagerGatherBuildingsTest.building(0, 1, 12, 2.0D, true, true);
        buildings.tick(1L, this.capture);
        this.core.survey.complete(this.core.survey.last(), List.of(hall), 0);
        buildings.tick(2L, this.capture);
        final VillagerDoorBarricade made = new VillagerDoorBarricade(this.core.worldActions, this.core.inventory, this.core.workOutcomes(), buildings,
            Instant::now, Logger.getLogger("test"), this::stance, null, new VillagerShutDoors.Cells() {
                @Override
                public java.util.Optional<BlockFace> doorFacing(final World cellWorld, final int x, final int y, final int z) {
                    return java.util.Optional.ofNullable(VillagerDoorBarricadeTest.this.doors.get(x + "," + y + "," + z));
                }

                @Override
                public String key(final World cellWorld, final int x, final int y, final int z) {
                    return cellWorld.getBlockAt(x, y, z).getType().getKey().toString();
                }
            }, places);
        this.recorded.values().forEach(entry -> made.ledger().placed(this.world.worldId(), (int[]) entry[0], (String) entry[1]));
        // As the host binds it: a placer standing in its own doorway is walked further inside.
        made.walks(this.core.navigation, this.core.outcomes());
        this.current = made;
        return made;
    }
}
