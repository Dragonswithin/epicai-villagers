package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.plan.VillagerPlanDamageStore;
import ai.epic.villagers.plan.VillagerVillagePlan;
import ai.epic.villagers.plan.VillagerVillagePlanStore;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerVillagePlans}: a village's pieces are recorded once their chunks are
 * loaded, a few each pass, and kept on disk; a broken block counts as missing; a house stops being
 * tracked when its bed is replaced or a player sleeps in it, but not when its bed is only broken; and
 * a piece whose every block is gone stops being tracked as removed; an occupied bed is the same bed,
 * and a house untracked for a replaced bed is tracked again once its own bed stands; and a cell two pieces share is
 * missing once. With the damage store installed, a witnessed claim is offered again after a restart or a stop once a
 * fresh inspection finds it, and a mended, edited or refilled one is gone for good; a recorded door a zombie broke is
 * claimed as both halves in the plan's own state, and no other door is.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerVillagePlansTest {
    private static final String PLANKS = "minecraft:oak_planks";
    private static final String BED = "minecraft:red_bed[facing=north,occupied=false,part=head]";

    private VillagerDatabase database;

    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView resident = VillagerResidentViews.view(
        this.world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final Map<String, String> blocks = new HashMap<>();
    private final Set<String> claimed = new HashSet<>();
    private final List<Integer> reads = new ArrayList<>();
    private boolean loaded = true;
    private long tick = 1L;

    @BeforeEach
    void useTheDatabase(final VillagerDatabase testDatabase) {
        this.database = testDatabase;
    }

    @Test
    void recordsPiecesAndUntracksByPolicy() {
        // A house 3x1x1 with a bed in its middle, a well of one block, a post of one block.
        this.blocks.put("0,64,0", PLANKS);
        this.blocks.put("1,64,0", BED);
        this.blocks.put("2,64,0", PLANKS);
        this.blocks.put("5,64,0", "minecraft:cobblestone");
        this.blocks.put("8,64,0", "minecraft:oak_fence[east=false,north=false,south=false,waterlogged=false,west=false]");
        final List<int[]> boxes = List.of(new int[] {0, 64, 0, 2, 64, 0}, new int[] {5, 64, 0, 5, 64, 0}, new int[] {8, 64, 0, 8, 64, 0});
        this.loaded = false;
        final VillagerVillagePlans plans = this.plans(boxes);

        this.step(plans);
        assertTrue(plans.plan("village-a").isEmpty(), "chunks not loaded");
        this.loaded = true;
        this.step(plans);
        assertTrue(plans.plan("village-a").isEmpty(), "two pieces a pass");
        this.step(plans);
        final VillagerVillagePlan plan = plans.plan("village-a").orElseThrow();
        assertEquals(3, plan.pieces().size());
        assertTrue(plan.pieces().getFirst().house());
        assertTrue(this.plans(boxes).plan("village-a").isPresent(), "kept on disk");

        this.blocks.put("0,64,0", "minecraft:air");
        this.blocks.put("1,64,0", "minecraft:air");
        this.blocks.remove("5,64,0");
        this.check(plans);
        assertTrue(plans.plan("village-a").orElseThrow().pieces().getFirst().tracked(), "a broken bed keeps the house");
        assertFalse(plans.plan("village-a").orElseThrow().pieces().get(1).tracked(), "the well is removed");
        assertEquals(2, plans.missing("village-a").size());

        this.blocks.put("1,64,0", "minecraft:blue_bed[facing=north,occupied=false,part=head]");
        this.check(plans);
        assertEquals("its bed was replaced", plans.plan("village-a").orElseThrow().pieces().getFirst().reason());
    }

    @Test
    void aPlayerSleepingInTheBedEndsTracking() {
        this.blocks.put("0,64,0", PLANKS);
        this.blocks.put("1,64,0", BED);
        final VillagerVillagePlans plans = this.plans(List.<int[]>of(new int[] {0, 64, 0, 1, 64, 0}));
        this.step(plans);
        this.claimed.add("1,64,0");
        this.check(plans);
        assertEquals("a player sleeps in its bed", plans.plan("village-a").orElseThrow().pieces().getFirst().reason());
    }

    @Test
    void anOccupiedBedIsTheSameBedAndAHouseUntrackedForItIsTrackedAgain() {
        this.blocks.put("0,64,0", PLANKS);
        this.blocks.put("1,64,0", BED);
        final VillagerVillagePlans plans = this.plans(List.<int[]>of(new int[] {0, 64, 0, 1, 64, 0}));
        this.step(plans);
        this.blocks.put("1,64,0", BED.replace("occupied=false", "occupied=true"));
        this.check(plans);
        assertTrue(plans.plan("village-a").orElseThrow().pieces().getFirst().tracked(), "a sleeper's bed is the same bed");

        this.blocks.put("1,64,0", "minecraft:blue_bed[facing=north,occupied=false,part=head]");
        this.check(plans);
        assertFalse(plans.plan("village-a").orElseThrow().pieces().getFirst().tracked());
        this.blocks.put("1,64,0", BED.replace("occupied=false", "occupied=true"));
        this.check(plans);
        assertTrue(plans.plan("village-a").orElseThrow().pieces().getFirst().tracked(), "its own bed stands again");
    }

    @Test
    void aTrackedHouseListsItsGoneUnclaimedBlocksAndItsBedAPieceWithoutABedNone() {
        // walls a player or a creeper took from a house are put back; the house is listed for that.
        this.blocks.put("0,64,0", PLANKS);
        this.blocks.put("1,64,0", BED);
        this.blocks.put("5,64,0", PLANKS);
        final VillagerVillagePlans plans = this.plans(List.of(new int[] {0, 64, 0, 1, 64, 0}, new int[] {5, 64, 0, 5, 64, 0}));
        this.step(plans);
        this.blocks.put("0,64,0", "minecraft:air");
        this.blocks.put("5,64,0", "minecraft:air");
        final var village = VillagerResidentViews.capture(this.tick, this.resident).villages().get("village-a");
        final List<VillagerVillagePlans.HouseGaps> houses = plans.houseGaps(village, 64);
        assertEquals(1, houses.size(), "the post has no bed: no house");
        assertEquals(List.of(new VillagerVillagePlans.Missing(0, 64, 0, PLANKS)), houses.getFirst().gaps());
        assertEquals(new VillagerVillagePlans.Missing(1, 64, 0, BED), houses.getFirst().bed());
        plans.damage("village-a", houses.getFirst().gaps());
        assertTrue(plans.houseGaps(village, 64).isEmpty(), "a claimed block is not listed again");
        assertTrue(plans.houseMisses(village, 1, 64, 0), "claimed, the house still misses its block: its bed waits");
        this.blocks.put("0,64,0", PLANKS);
        assertFalse(plans.houseMisses(village, 1, 64, 0), "mended, the bed takes its replacement");
        assertFalse(plans.houseMisses(village, 5, 64, 0), "no bed there");
        assertTrue(VillagerVillagePlans.container("minecraft:chest[facing=north,type=single,waterlogged=false]"));
        assertTrue(VillagerVillagePlans.container("minecraft:barrel[facing=up,open=false]"));
        assertFalse(VillagerVillagePlans.container(BED), "a bed is put back; a chest is not");
    }

    @Test
    void aCellTwoPiecesShareIsMissingOnce() {
        this.blocks.put("0,64,0", PLANKS);
        this.blocks.put("1,64,0", PLANKS);
        this.blocks.put("2,64,0", PLANKS);
        final VillagerVillagePlans plans = this.plans(List.of(new int[] {0, 64, 0, 1, 64, 0}, new int[] {1, 64, 0, 2, 64, 0}));
        this.step(plans);
        this.blocks.put("1,64,0", "minecraft:air");
        this.check(plans);
        assertEquals(1, plans.missing("village-a").size());
    }

    @Test
    void aCellABarricadeOnRecordStandsInIsLeftOutOfThePlanAndNotPutBack() {
        // villagers-review on aea99a9b: a house's plan captured while its door was barricaded holds the barricade as wall.
        this.blocks.put("0,64,0", PLANKS);
        this.blocks.put("1,64,0", BED);
        this.blocks.put("2,64,0", PLANKS);
        final VillagerVillagePlans plans = this.plans(List.<int[]>of(new int[] {0, 64, 0, 2, 64, 0}));
        this.step(plans);
        this.step(plans);
        assertTrue(plans.recordsAnywhere(this.world.worldId(), 2, 64, 0), "the barricade's planks were captured as the house's");
        plans.unrecord(this.world.worldId(), 2, 64, 0);
        assertFalse(plans.recordsAnywhere(this.world.worldId(), 2, 64, 0));
        // Opened in the morning: no builder puts it back.
        this.blocks.put("2,64,0", "minecraft:air");
        this.check(plans);
        assertTrue(plans.missing("village-a").isEmpty(), "not missing, so not repaired");
        assertFalse(this.plans(List.<int[]>of(new int[] {0, 64, 0, 2, 64, 0})).recordsAnywhere(this.world.worldId(), 2, 64, 0), "kept on disk");
    }

    @Test
    void aPlanCapturedAtNightLeavesOutTheBarricadesBeforeAndBehindItsDoorsAndARecordedOne() {
        // Minds, as director, 2026-11-15: villages 3 to 6 were captured at night, their barricades standing, before the
        // barricade record existed. A door facing east at 1,64,0 with planks barricading both sides of it.
        this.blocks.put("0,64,0", PLANKS);
        this.blocks.put("0,65,0", PLANKS);
        this.blocks.put("1,64,0", "minecraft:oak_door[facing=east,half=lower,hinge=left,open=false,powered=false]");
        this.blocks.put("1,65,0", "minecraft:oak_door[facing=east,half=upper,hinge=left,open=false,powered=false]");
        this.blocks.put("2,64,0", PLANKS);
        this.blocks.put("2,65,0", PLANKS);
        this.blocks.put("3,64,0", BED);
        this.blocks.put("1,64,1", PLANKS);
        final VillagerVillagePlans plans = this.plans(List.<int[]>of(new int[] {0, 64, 0, 3, 65, 1}));
        plans.barricades((id, x, y, z) -> x == 3 && y == 65 && z == 0);
        this.blocks.put("3,65,0", PLANKS);
        this.step(plans);
        this.step(plans);
        for (int x : new int[] {0, 2}) {
            for (int y : new int[] {64, 65}) {
                assertFalse(plans.recordsAnywhere(this.world.worldId(), x, y, 0), "the barricade's cell " + x + "," + y + " is no wall");
            }
        }
        assertTrue(plans.recordsAnywhere(this.world.worldId(), 1, 64, 0), "the door itself is kept up");
        assertTrue(plans.recordsAnywhere(this.world.worldId(), 1, 64, 1), "the wall beside the door is kept up");
        assertFalse(plans.recordsAnywhere(this.world.worldId(), 3, 65, 0), "a barricade on record is left out");
    }

    @Test
    void aBarricadePlacedThenCapturedThenOpenedInTheMorningIsNotRepaired() {
        // villagers-review on a7f59277, the real order: placed (recorded), the plan captured with it standing, broken in
        // the morning, and then no builder puts it back as wall.
        this.blocks.put("0,64,0", PLANKS);
        this.blocks.put("1,64,0", BED);
        final VillagerVillagePlans plans = this.plans(List.<int[]>of(new int[] {0, 64, 0, 2, 64, 0}));
        final VillagerBarricadeLedger ledger = new VillagerBarricadeLedger();
        ledger.structure(new VillagerBarricadeLedger.Structure() {
            @Override
            public boolean records(final java.util.UUID id, final int x, final int y, final int z) {
                return plans.recordsAnywhere(id, x, y, z);
            }

            @Override
            public void unrecord(final java.util.UUID id, final int x, final int y, final int z) {
                plans.unrecord(id, x, y, z);
            }
        });
        plans.barricades(ledger::recorded);
        final int[] cell = {2, 64, 0};
        this.blocks.put("2,64,0", PLANKS);
        ledger.placed(this.world.worldId(), cell, PLANKS);
        this.step(plans);
        this.step(plans);
        assertTrue(plans.recordsAnywhere(this.world.worldId(), 0, 64, 0), "the house is captured");
        assertFalse(plans.recordsAnywhere(this.world.worldId(), 2, 64, 0), "but not the barricade standing in it");
        ledger.removed(this.world.worldId(), cell);
        this.blocks.put("2,64,0", "minecraft:air");
        this.check(plans);
        assertTrue(plans.missing("village-a").isEmpty(), "opened in the morning, it is not repaired");
    }

    @Test
    void aBarricadeCapturedBeforeItWasRecordedIsLeftOutOnceItIsOpened() {
        // The other order: the plan captured the planks first (before the record existed), then a resident broke them.
        this.blocks.put("0,64,0", PLANKS);
        this.blocks.put("1,64,0", BED);
        this.blocks.put("2,64,0", PLANKS);
        final VillagerVillagePlans plans = this.plans(List.<int[]>of(new int[] {0, 64, 0, 2, 64, 0}));
        this.step(plans);
        this.step(plans);
        assertTrue(plans.recordsAnywhere(this.world.worldId(), 2, 64, 0));
        final VillagerBarricadeLedger ledger = new VillagerBarricadeLedger();
        ledger.structure(new VillagerBarricadeLedger.Structure() {
            @Override
            public boolean records(final java.util.UUID id, final int x, final int y, final int z) {
                return plans.recordsAnywhere(id, x, y, z);
            }

            @Override
            public void unrecord(final java.util.UUID id, final int x, final int y, final int z) {
                plans.unrecord(id, x, y, z);
            }
        });
        ledger.removed(this.world.worldId(), new int[] {2, 64, 0});
        this.blocks.put("2,64,0", "minecraft:air");
        this.check(plans);
        assertTrue(plans.missing("village-a").isEmpty(), "a resident's break leaves it out of the plan");
    }

    @Test
    void aPlanAlreadyHoldingADoorwaysBlockDropsItAtEnable() throws Exception {
        final VillagerVillagePlan.Piece piece = new VillagerVillagePlan.Piece(0, 64, 0, 2, 64, 0,
            List.of(PLANKS, "minecraft:oak_door[facing=east,half=lower,hinge=left,open=false,powered=false]", BED),
            new int[] {0, 1, 2}, true, "");
        new ai.epic.villagers.plan.VillagerVillagePlanStore(this.database).save(new VillagerVillagePlan("village-a", this.world.worldId(),
            List.of(piece)));
        final VillagerVillagePlans plans = this.plans(List.<int[]>of(new int[] {0, 64, 0, 2, 64, 0}));
        assertFalse(plans.recordsAnywhere(this.world.worldId(), 0, 64, 0), "dropped at enable");
        assertTrue(plans.recordsAnywhere(this.world.worldId(), 1, 64, 0));
        assertFalse(this.plans(List.<int[]>of(new int[] {0, 64, 0, 2, 64, 0})).recordsAnywhere(this.world.worldId(), 0, 64, 0), "and kept so");
    }

    @Test
    void onlyWitnessedMobCellsInTheirOriginalPieceCanBecomeRepairWork() {
        final String village = this.resident.villageKey();
        final String path = "minecraft:dirt_path";
        for (int x : List.of(0, 1, 2, 3, 50)) this.blocks.put(x + ",64,0", PLANKS);
        this.blocks.put("4,64,0", path);
        final List<int[]> boxes = List.of(new int[]{0,64,0,4,64,0}, new int[]{50,64,0,50,64,0});
        final VillagerVillagePlans plans = this.plans(boxes);
        final List<String> wakes = new ArrayList<>();
        plans.onNewMissing(wakes::add);
        this.step(plans);
        this.reads.clear();
        this.blocks.remove("0,64,0"); // A player's mine; the plan alone cannot authorize replacing it.
        this.blocks.put("4,64,0", "minecraft:cobblestone"); // Improved road, different pre-event state.
        for (long now : List.of(601L, 24_001L, 72_001L)) {
            plans.tick(now, VillagerResidentViews.capture(now, this.resident));
        }
        assertTrue(this.reads.isEmpty(), "no routine or missed-day discovery scans");
        assertTrue(plans.repairableMissing(village).isEmpty());
        final var first = new VillagerVillagePlans.Missing(1,64,0,PLANKS);
        final var second = new VillagerVillagePlans.Missing(2,64,0,PLANKS);
        final var newRoad = new VillagerVillagePlans.Missing(4,64,0,"minecraft:cobblestone");
        plans.damage(village, List.of(first, second, newRoad));
        plans.damage(village, List.of(first));
        this.blocks.remove("1,64,0");
        this.blocks.remove("2,64,0");
        this.blocks.remove("4,64,0");
        this.loaded = false;
        plans.tick(72_011, VillagerResidentCapture.incomplete(72_011));
        plans.tick(72_021, VillagerResidentViews.capture(72_021, this.resident));
        assertTrue(wakes.isEmpty());
        this.loaded = true;
        plans.tick(72_071, VillagerResidentViews.capture(72_071, this.resident));
        assertEquals(List.of(first, second), plans.repairableMissing(village));
        assertEquals(List.of(village), wakes);
        assertFalse(this.reads.contains(50), "the unaffected piece was never opened");
        assertFalse(plans.authorized(village,0,64,0,PLANKS));
        assertFalse(plans.authorized(village,4,64,0,path));
        plans.damage(village, List.of(second, first));
        plans.tick(72_081, VillagerResidentViews.capture(72_081, this.resident));
        assertEquals(List.of(village), wakes, "repeat observations do not publish new work");
        plans.playerEdited(java.util.UUID.randomUUID(),1,64,0);
        assertTrue(plans.authorized(village,1,64,0,PLANKS));
        plans.playerEdited(this.world.worldId(),1,64,0);
        assertFalse(plans.authorized(village,1,64,0,PLANKS));
        assertEquals(List.of(second), plans.repairableMissing(village));
        plans.stop();
        assertTrue(plans.repairableMissing(village).isEmpty());
        assertFalse(this.plans(boxes).authorized(village,2,64,0,PLANKS), "persisted plan is not a repair receipt");
    }

    @Test
    void aClaimMadeBeforeARestartIsOfferedForRepairAfterItAndAMendedOneIsGone() throws Exception {
        final String village = this.resident.villageKey();
        for (int x : List.of(0, 1, 2, 3)) this.blocks.put(x + ",64,0", PLANKS);
        final List<int[]> boxes = List.<int[]>of(new int[] {0, 64, 0, 3, 64, 0});
        final VillagerVillagePlans before = this.journaled(boxes);
        this.step(before);
        final var mended = new VillagerVillagePlans.Missing(0, 64, 0, PLANKS);
        final var open = new VillagerVillagePlans.Missing(1, 64, 0, PLANKS);
        final var refilled = new VillagerVillagePlans.Missing(2, 64, 0, PLANKS);
        before.damage(village, List.of(mended, open, refilled));
        for (int x : List.of(0, 1, 2)) this.blocks.remove(x + ",64,0");
        this.step(before);
        assertEquals(List.of(mended, open, refilled), before.repairableMissing(village));
        // VillagerRepairs ends a confirmed placement this way; something else filled the third cell unseen.
        before.playerEdited(this.world.worldId(), 0, 64, 0);
        this.blocks.put("0,64,0", PLANKS);
        this.blocks.put("2,64,0", "minecraft:cobblestone");
        before.stop();

        final VillagerVillagePlans after = this.journaled(boxes);
        final List<String> wakes = new ArrayList<>();
        after.onNewMissing(wakes::add);
        assertTrue(after.hasDamage(village), "the kept claims wake the village's repairs");
        assertTrue(after.repairableMissing(village).isEmpty(), "but nothing is offered before a fresh inspection");
        assertFalse(after.authorized(village, 1, 64, 0, PLANKS));
        this.step(after);
        assertEquals(List.of(open), after.repairableMissing(village), "the mended and the refilled cell are not offered");
        assertTrue(after.authorized(village, 1, 64, 0, PLANKS));
        assertEquals(List.of(village), wakes);
        assertEquals(List.of(new VillagerPlanDamageStore.Cell(this.world.worldId(), 1, 64, 0, PLANKS)),
            new VillagerPlanDamageStore(this.database).load().get(village), "only the open claim is still kept");

        after.playerEdited(this.world.worldId(), 1, 64, 0);
        final VillagerVillagePlans last = this.journaled(boxes);
        assertFalse(last.hasDamage(village), "a mended claim is gone after a restart");
        this.step(last);
        assertTrue(last.repairableMissing(village).isEmpty());
        assertTrue(new VillagerPlanDamageStore(this.database).load().isEmpty());
    }

    @Test
    void aStopKeepsAClaimButOffersItAgainOnlyAfterAFreshInspection() {
        // A park stops every owner and starts it again in the same process (VillagerRuntimeHost#suspendBehaviors).
        final String village = this.resident.villageKey();
        this.blocks.put("0,64,0", PLANKS);
        this.blocks.put("1,64,0", PLANKS);
        final VillagerVillagePlans plans = this.journaled(List.<int[]>of(new int[] {0, 64, 0, 1, 64, 0}));
        this.step(plans);
        final var cell = new VillagerVillagePlans.Missing(1, 64, 0, PLANKS);
        plans.damage(village, List.of(cell));
        this.blocks.remove("1,64,0");
        this.step(plans);
        assertEquals(List.of(cell), plans.repairableMissing(village));
        plans.stop();
        assertTrue(plans.hasDamage(village));
        assertTrue(plans.repairableMissing(village).isEmpty());
        this.step(plans);
        assertEquals(List.of(cell), plans.repairableMissing(village));
    }

    @Test
    void aRecordedDoorAZombieBrokeIsClaimedAsBothHalvesInThePlansOwnStateAndNoOtherDoorIs() {
        final String village = this.resident.villageKey();
        // Recorded while it stood open, as a resident walking through leaves it for a moment; a zombie breaks it shut.
        final String lower = "minecraft:oak_door[facing=east,half=lower,hinge=left,open=true,powered=false]";
        final String upper = "minecraft:oak_door[facing=east,half=upper,hinge=left,open=true,powered=false]";
        this.blocks.put("1,64,0", lower);
        this.blocks.put("1,65,0", upper);
        this.blocks.put("1,64,1", PLANKS);
        final List<int[]> boxes = List.<int[]>of(new int[] {1, 64, 0, 1, 65, 1});
        final VillagerVillagePlans plans = this.journaled(boxes);
        this.step(plans);
        final String shutUpper = "minecraft:oak_door[facing=east,half=upper,hinge=left,open=false,powered=false]";

        plans.doorBroken(village, new VillagerVillagePlans.Missing(1, 65, 0, shutUpper.replace("oak_door", "spruce_door")));
        plans.doorBroken(village, new VillagerVillagePlans.Missing(1, 65, 0, shutUpper.replace("hinge=left", "hinge=right")));
        plans.doorBroken(village, new VillagerVillagePlans.Missing(1, 65, 1, shutUpper));
        plans.doorBroken(village, new VillagerVillagePlans.Missing(1, 64, 1, PLANKS));
        plans.doorBroken("no-such-village", new VillagerVillagePlans.Missing(1, 65, 0, shutUpper));
        assertFalse(plans.hasDamage(village), "another door, a door elsewhere and a block that is no door are not the plan's door");

        plans.doorBroken(village, new VillagerVillagePlans.Missing(1, 65, 0, shutUpper));
        assertTrue(plans.hasDamage(village));
        this.blocks.remove("1,64,0");
        this.blocks.remove("1,65,0");
        this.step(plans);
        assertEquals(List.of(new VillagerVillagePlans.Missing(1, 64, 0, lower), new VillagerVillagePlans.Missing(1, 65, 0, upper)),
            plans.repairableMissing(village), "both halves, as the plan records them");
        assertTrue(plans.authorized(village, 1, 64, 0, lower));
        assertTrue(plans.authorized(village, 1, 65, 0, upper));

        final VillagerVillagePlans restarted = this.journaled(boxes);
        this.step(restarted);
        assertEquals(2, restarted.repairableMissing(village).size(), "a broken door is kept across a restart");

        // The lower half named by the event gives the same door.
        final VillagerVillagePlans fromLower = this.plans(boxes);
        fromLower.doorBroken(village, new VillagerVillagePlans.Missing(1, 64, 0, shutUpper.replace("half=upper", "half=lower")));
        this.step(fromLower);
        assertEquals(2, fromLower.repairableMissing(village).size());
    }

    private VillagerVillagePlans journaled(final List<int[]> boxes) {
        return this.plans(boxes, new VillagerPlanDamageStore(this.database));
    }

    private VillagerVillagePlans plans(final List<int[]> boxes) {
        return this.plans(boxes, null);
    }

    private VillagerVillagePlans plans(final List<int[]> boxes, final VillagerPlanDamageStore damageStore) {
        return new VillagerVillagePlans(
            new VillagerVillagePlanStore(this.database),
            damageStore,
            (structureWorld, x, z) -> boxes,
            new VillagerVillagePlans.Cells() {
                @Override
                public Optional<String> blockData(final World cellWorld, final int x, final int y, final int z) {
                    VillagerVillagePlansTest.this.reads.add(x);
                    if (!VillagerVillagePlansTest.this.loaded) return Optional.empty();
                    return Optional.of(VillagerVillagePlansTest.this.blocks.getOrDefault(x + "," + y + "," + z, "minecraft:air"));
                }

                @Override
                public boolean loaded(final World cellWorld, final int minX, final int minZ, final int maxX, final int maxZ) {
                    return VillagerVillagePlansTest.this.loaded;
                }
            },
            (bedWorld, x, y, z) -> this.claimed.contains(x + "," + y + "," + z),
            Logger.getLogger("test")
        );
    }

    private void step(final VillagerVillagePlans plans) {
        plans.tick(this.tick, VillagerResidentViews.capture(this.tick, this.resident));
        this.tick += VillagerVillagePlans.RECORD_PERIOD_TICKS;
    }

    private void check(final VillagerVillagePlans plans) {
        // Exercise the piece-tracking policy on the explicitly selected pieces. Only the normal
        // tick/event test below can establish that a submitted repair has a valid cause.
        final Set<VillagerVillagePlans.Missing> selected = new HashSet<>();
        for (var piece : plans.plan("village-a").orElseThrow().pieces()) {
            selected.add(new VillagerVillagePlans.Missing(piece.minX(), piece.minY(), piece.minZ(), PLANKS));
        }
        plans.check(VillagerResidentViews.capture(this.tick, this.resident).villages().get("village-a"), selected);
    }
    @Test
    void oldPlanDropsSingleUseStrawBeddingButRetainsPermanentHomeBed() {
        final var piece=new ai.epic.villagers.plan.VillagerVillagePlan.Piece(0,64,0,1,64,0,
            List.of("minecraft:straw_bed[facing=east,part=foot,occupied=false]",BED),new int[] {0,1},true,"");
        final int[] dropped={0};
        final var clear=VillagerVillagePlans.withoutTemporaryBlocks(piece,dropped);
        assertEquals(1,dropped[0]);
        assertNull(clear.blockAt(0));
        assertEquals(BED,clear.blockAt(1));
        assertEquals(1,clear.recordedBlocks());
    }

}
