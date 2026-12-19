package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.core.api.world.WorldActionStatus;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerPastime;
import ai.epic.villagers.api.VillagerRelations;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWishKind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Material;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerFishing} and {@link VillagerFishingWaters}: a fisherman with a rod casts at the nearest
 * water two deep and open round it, read from blocks, and a plot's single water cell is no fishing water; one with no
 * rod needs one and its village says so once; a village with no fisherman gives the work to one resident with no work of
 * its own, never a guard; nobody fishes at the edge of starving, in a thunderstorm or with no fishable water, which is
 * said once by village. A safety change ends only its original interruptible cast, a committing catch
 * settles normally, and a full catch stays with its fisher through danger until it can be stored.
 * A fisher carrying a catch waits out an alarm or thunderstorm before starting a chest trip. A bank is actual dry ground
 * accepted by ordinary leisure, separate from the water a cast targets. Fishing-water searches
 * preserve the ordered native column reads across the village's full defended radius. A rejected catch deposit
 * can use another village chest, retaining only the real remainder after partial transfers.
 */
final class VillagerFishingTest {
    @Test
    void aFullPondSearchKeepsTheOriginalColumnOrderAcrossTheDefendedRadius() {
        record Column(int x, int z) { }
        final int radius = 78;
        final int[] centerReads = {0, 0};
        final var center = new org.bukkit.Location(this.world.world(), -1503.056, -11.25, 209.833) {
            @Override public int getBlockX() { centerReads[0]++; return super.getBlockX(); }
            @Override public int getBlockZ() { centerReads[1]++; return super.getBlockZ(); }
        };
        final int originX = center.getBlockX();
        final int originZ = center.getBlockZ();
        final List<Column> expected = new ArrayList<>();
        int originalOffsetChecks = 0, perimeterOffsets = 0;
        for (int ring = 0; ring <= radius; ring++) {
            for (int dx = -ring; dx <= ring; dx++) {
                for (int dz = -ring; dz <= ring; dz++) {
                    originalOffsetChecks++;
                    if (Math.max(Math.abs(dx), Math.abs(dz)) == ring) {
                        perimeterOffsets++;
                        if (dx * dx + dz * dz <= radius * radius) {
                            expected.add(new Column(originX + dx, originZ + dz));
                        }
                    }
                }
            }
        }
        final List<Column> observed = new ArrayList<>();
        final List<Column> blocksRead = new ArrayList<>();
        final var ground = new VillagerQuarrySites.Ground() {
            @Override public Optional<Integer> surface(World world, int x, int z) {
                observed.add(new Column(x, z));
                return (x & 1) == 0 ? Optional.empty() : Optional.of(-13);
            }
            @Override public Optional<String> key(World world, int x, int y, int z) {
                assertEquals(-13, y);
                blocksRead.add(new Column(x, z));
                return Optional.of("minecraft:stone");
            }
        };
        java.util.Arrays.fill(centerReads, 0);
        assertTrue(new VillagerFishingWaters(ground).find(center, radius, null).isEmpty());
        assertEquals(657359, originalOffsetChecks);
        assertEquals(24649, perimeterOffsets);
        assertEquals(19109, expected.size());
        assertEquals(expected, observed);
        assertEquals(expected.stream().filter(c -> (c.x() & 1) != 0).toList(), blocksRead);
        this.pond(2, -8);
        final var first = new VillagerFishingWaters(this.ground).find(
            new org.bukkit.Location(this.world.world(), 0.5D, 64.0D, 0.5D), radius, null).orElseThrow();
        assertEquals(new Column(2, -4), new Column(first.x(), first.z()), "first fishable cell partway around ring four");
        assertEquals(List.of(1, 1), List.of(centerReads[0], centerReads[1]), "one origin for the complete outward search");
    }

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Map<String, String> blocks = new HashMap<>();
    private final Map<String, Integer> tops = new HashMap<>();
    private final List<String> said = new ArrayList<>();
    private boolean thunder;
    private int surfaceReads;
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new org.bukkit.Location(observedWorld, x + 0.5D, y, z + 0.5D));
    private final VillagerQuarrySites.Ground ground = new VillagerQuarrySites.Ground() {
        @Override
        public Optional<Integer> surface(final World groundWorld, final int x, final int z) {
            VillagerFishingTest.this.surfaceReads++;
            return Optional.of(VillagerFishingTest.this.tops.getOrDefault(x + "," + z, 63));
        }

        @Override
        public Optional<String> key(final World groundWorld, final int x, final int y, final int z) {
            return Optional.of(VillagerFishingTest.this.blocks.getOrDefault(x + "," + y + "," + z, y <= 63 ? "minecraft:grass_block" : "minecraft:air"));
        }
    };

    private VillagerFishing fishing() {
        final Logger logger = Logger.getLogger("fishing-test");
        logger.setUseParentHandlers(false);
        logger.addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                VillagerFishingTest.this.said.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        this.core.capabilities.enable(ActorCapability.FISHING);
        return new VillagerFishing(this.core.worldActions, this.core.inventory, this.core.capabilities, this.core.workOutcomes(),
            this.catalog, new VillagerFishingWaters(this.ground), view -> true, world -> this.thunder, actorId -> { }, Instant::now,
            logger, true);
    }

    /** A pond five by five, two deep, its top at y 63, its corner at x, z. */
    private void pond(final int x, final int z) {
        for (int sx = x - 3; sx <= x + 7; sx++) {
            for (int sz = z - 3; sz <= z + 7; sz++) {
                this.world.set(sx, 63, sz, Material.GRASS_BLOCK);
            }
        }
        for (int dx = 0; dx < 5; dx++) {
            for (int dz = 0; dz < 5; dz++) {
                this.blocks.put((x + dx) + ",63," + (z + dz), "minecraft:water");
                this.blocks.put((x + dx) + ",62," + (z + dz), "minecraft:water");
                this.world.set(x + dx, 63, z + dz, Material.WATER);
                this.world.set(x + dx, 62, z + dz, Material.WATER);
            }
        }
    }

    private VillagerResidentView resident(final int bedX, final String role) {
        return VillagerResidentViews.view(this.world, bedX, role, VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    }

    private void tick(final VillagerFishing fishing, final long tick, final Set<ai.epic.core.api.actor.ActorId> edge,
        final VillagerResidentView... views) {
        fishing.tick(tick, VillagerResidentViews.capture(tick, views), Set.of(), Set.of(), edge, key -> 32);
    }

    /** Models the server-thread duty and one-shot scheduler clocks independently. */
    private static final class Pages {
        long now;
        boolean allowed = true;
        final java.util.TreeMap<Long, Runnable> tasks = new java.util.TreeMap<>();

        Pages(VillagerFishing fishing) {
            fishing.phaseSurveys((delay, action) -> {
                long at = now + delay;
                assertTrue(tasks.putIfAbsent(at, action) == null, "only one page is due on this tick");
                return () -> tasks.remove(at, action);
            }, () -> now, view -> allowed);
        }

        void at(long tick) {
            now = tick;
            Runnable task = tasks.remove(now);
            if (task != null) task.run();
        }
    }

    @Test
    void emptySurveyPagesNeverSweepOnDutyAndOneExhaustionStartsTheRetry() {
        var fishing = fishing();
        var pages = new Pages(fishing);
        var fisher = resident(4, "fisherman");
        core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        int pagesWithReads = 0;
        for (int tick = 0; tick <= 160; tick++) {
            int before = surfaceReads;
            pages.at(tick);
            if (tick % 10 == 0) {
                tick(fishing, tick, Set.of(), fisher);
                if (tick == 0) assertEquals(Set.of(fisher.actorId()),fishing.deferredDirtPitWorkers());
                assertEquals(before, surfaceReads, "duty attempted a fresh terrain pass");
            } else {
                assertTrue(surfaceReads - before <= VillagerFishingSurveys.OFFSETS_PER_PAGE);
                if (surfaceReads > before) pagesWithReads++;
            }
        }
        assertEquals(3209, surfaceReads, "all original radius-32 columns are read just once");
        assertTrue(pagesWithReads > 1);
        assertEquals(1, said.stream().filter(line -> line.contains("no fishable water")).count());
        assertTrue(pages.tasks.isEmpty());
        assertTrue(fishing.deferredDirtPitWorkers().isEmpty());
        assertTrue(core.worldActions.submissions.isEmpty());
    }

    @Test
    void aPreparedBankCastsOnTheNextDutyOnlyWithCurrentWaterAndFisher() {
        var fisher = resident(4, "fisherman");
        for (String change : List.of("replacement", "alarm", "busy", "rod", "water", "world", "unchanged")) {
            var fishing = fishing();
            var pages = new Pages(fishing);
            pond(8, 0);
            core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
            tick(fishing, 0, Set.of(), fisher);
            pages.at(1);
            assertTrue(core.worldActions.submissions.isEmpty(), "the page cannot cast");
            assertTrue(pages.tasks.isEmpty(), "the original bank was found on the page");
            if (change.equals("water")) blocks.clear();
            if (change.equals("world")) pages.allowed = false;
            if (change.equals("rod")) core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 0);
            var current = change.equals("replacement") ? resident(4, "fisherman") : fisher;
            pages.at(10);
            fishing.tick(10, VillagerResidentViews.capture(10, current),
                change.equals("alarm") ? Set.of("village-a") : Set.of(),
                change.equals("busy") ? Set.of(fisher.actorId()) : Set.of(), Set.of(), key -> 32);
            assertEquals(change.equals("unchanged") ? 1 : 0, core.worldActions.submissions.size(), change);
            if (change.equals("unchanged")) {
                assertEquals(WorldActionKind.FISH, core.worldActions.last().kind());
                assertEquals(8, (int) Math.floor(core.worldActions.last().target().x()));
                assertEquals(0, (int) Math.floor(core.worldActions.last().target().z()));
            }
            fishing.stop();
        }
    }

    @Test
    void aSuspendedOrUnloadedWorldCannotRunAnOutstandingFishingPage() {
        var fisher = resident(4, "fisherman");
        core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        for (String change : List.of("suspend", "stop", "unload", "preempt")) {
            var fishing = fishing();
            var pages = new Pages(fishing);
            tick(fishing, 0, Set.of(), fisher);
            Runnable stale = pages.tasks.firstEntry().getValue();
            if (change.equals("suspend")) fishing.suspendSurveys();
            if (change.equals("stop")) fishing.stop();
            if (change.equals("unload")) pages.allowed = false;
            if (change.equals("preempt")) fishing.preempt(fisher.actorId(), 0);
            int before = surfaceReads;
            pages.at(1);
            stale.run();
            assertEquals(before, surfaceReads, change);
            assertTrue(pages.tasks.isEmpty());
            assertTrue(core.worldActions.submissions.isEmpty());
        }
    }

    @Test
    void aFishermanWithARodCastsAtOpenWaterAndAPlotsWaterCellIsNone() {
        this.blocks.put("9,63,1", "minecraft:water");
        this.blocks.put("9,62,1", "minecraft:water");
        this.pond(20, 0);
        final VillagerResidentView fisher = this.resident(4, "fisherman");
        this.core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        this.tick(this.fishing(), 1L, Set.of(), fisher);
        assertEquals(WorldActionKind.FISH, this.core.worldActions.last().kind());
        assertEquals("minecraft:water", this.core.worldActions.last().expectedBlockKey());
        assertTrue(this.core.worldActions.last().target().x() >= 20.0D, "the pond, not the lone water cell: "
            + this.core.worldActions.last().target());
        assertEquals(Optional.of(VillagerFishing.ROD), this.core.worldActions.last().carriedItem());
    }

    @Test
    void anEquippedFisherWaitsForTheExistingWorkHoldToClear() {
        this.pond(20, 0);
        final VillagerResidentView fisher = this.resident(4, "fisherman");
        this.core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        final VillagerFishing fishing = this.fishing();

        fishing.tick(1L, VillagerResidentViews.capture(1L, fisher), Set.of(),
            Set.of(fisher.actorId()), Set.of(), key -> 32);
        assertTrue(this.core.worldActions.submissions.isEmpty());

        this.tick(fishing, 1L + VillagerFishing.CHECK_PERIOD_TICKS, Set.of(), fisher);
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(fisher.actorId(), this.core.worldActions.last().actorId());
        assertEquals(WorldActionKind.FISH, this.core.worldActions.last().kind());
    }

    @Test
    void aSitByWaterUsesDryGroundWhileTheOriginalCastStillTargetsWater() {
        pond(13, 0);
        final var fisher = resident(4, "fisherman");
        final var visitor = resident(7, "mason");
        this.core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        final var fishing = fishing();
        tick(fishing, 1, Set.of(), fisher);
        final var cast = this.core.worldActions.last();
        assertEquals(WorldActionKind.FISH, cast.kind());
        assertEquals(Material.WATER, this.world.world().getBlockAt((int) Math.floor(cast.target().x()),
            (int) Math.floor(cast.target().y()), (int) Math.floor(cast.target().z())).getType());
        final var leisure = new VillagerLeisure(this.core.navigation, this.core.perception, this.core.outcomes(), this.catalog,
            key -> fishing.bank(key, this.world.world()), this.ground, () -> 0.0, Logger.getLogger("fishing-test"));
        leisure.relations(identity -> VillagerRelations.of(List.of(), List.of(VillagerPastime.SITTING_BY_WATER)));
        leisure.tick(2, VillagerResidentViews.capture(2, visitor), Set.of(), Set.of());
        assertEquals(1, this.core.navigation.requestsFor(visitor.actorId()).size());
        final var bank = fishing.bank("village-a", this.world.world()).orElseThrow();
        assertEquals(bank.getX(), this.core.navigation.submissions.getFirst().target().x());
        assertEquals(bank.getZ(), this.core.navigation.submissions.getFirst().target().z());
        assertEquals(Material.GRASS_BLOCK, this.world.world().getBlockAt(bank.getBlockX(), bank.getBlockY() - 1, bank.getBlockZ()).getType());
        this.world.set(bank.getBlockX(), bank.getBlockY() + 1, bank.getBlockZ(), Material.STONE);
        assertTrue(fishing.bank("village-a", this.world.world()).isEmpty(), "changed headroom must be read before offering the outing");
    }

    @Test
    void aLakeFillingTheVillageRadiusHasNoBankAndAnUnloadedOriginalCannotGuideAnOuting() {
        pond(6, -2);
        final var fisher = resident(4, "fisherman");
        this.core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        final var fishing = fishing();
        fishing.tick(1, VillagerResidentViews.capture(1, fisher), Set.of(), Set.of(), Set.of(), key -> 1);
        assertTrue(this.core.worldActions.submissions.isEmpty(), "an outside shore cannot supply this village's cast");
        final var wider = fishing();
        tick(wider, 2, Set.of(), fisher);
        final var bank = wider.bank("village-a", this.world.world()).orElseThrow();
        assertTrue(wider.bank("village-a", new VillagerWorldFixture(java.util.UUID.randomUUID()).world()).isEmpty());
        this.world.unloadedChunks.add((bank.getBlockX() >> 4) + "," + (bank.getBlockZ() >> 4));
        assertTrue(wider.bank("village-a", this.world.world()).isEmpty());
    }

    @Test
    void nobodyFishesFromABankBelowTheVillagesLevel() {
        // Minds, as director, 2026-11-15, after Georgia drowned in a lake twelve below Stonewatch: banks within four of
        // the village's height only, until Core's drowning escape is shown live.
        for (int dx = 0; dx < 5; dx++) {
            for (int dz = 0; dz < 5; dz++) {
                this.tops.put((10 + dx) + "," + dz, 58);
                this.blocks.put((10 + dx) + ",58," + dz, "minecraft:water");
                this.blocks.put((10 + dx) + ",57," + dz, "minecraft:water");
            }
        }
        this.pond(24, 0);
        final VillagerResidentView fisher = this.resident(4, "fisherman");
        this.core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        this.tick(this.fishing(), 1L, Set.of(), fisher);
        assertTrue(this.core.worldActions.last().target().x() >= 24.0D, "the pond at the village's level, not the nearer one "
            + "five below it: " + this.core.worldActions.last().target());
    }

    @Test
    void oneWithNoRodNeedsOneAndItsVillageSaysSoOnce() {
        this.pond(20, 0);
        final VillagerResidentView fisher = this.resident(4, "fisherman");
        final VillagerFishing fishing = this.fishing();
        this.tick(fishing, 1L, Set.of(), fisher);
        this.tick(fishing, 1L + VillagerFishing.CHECK_PERIOD_TICKS, Set.of(), fisher);
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(VillagerWishKind.NEED, fishing.wishes(fisher.actorId()).getFirst().kind());
        assertEquals(List.of(VillagerFishing.ROD), fishing.wishes(fisher.actorId()).getFirst().accepted());
        assertEquals(1, this.said.stream().filter(line -> line.startsWith("Village village-a fishes nothing:") && line.contains("no rod")).count(),
            this.said.toString());
    }

    @Test
    void aMissingRodStaysNeededThroughOtherWorkAndSleepUntilItIsReceived() {
        this.pond(20, 0);
        final VillagerResidentView fisher = this.resident(4, "fisherman");
        final VillagerFishing fishing = this.fishing();
        this.tick(fishing, 1L, Set.of(), fisher);

        fishing.tick(41L, VillagerResidentViews.capture(41L, fisher), Set.of(), Set.of(fisher.actorId()), Set.of(), key -> 32);
        assertEquals(1, fishing.wishes(fisher.actorId()).size(), "another errand must not cancel the rod's craft order");
        final VillagerResidentView asleep = VillagerResidentViews.withPhase(fisher, VillagerDailyPhase.SLEEPING, false);
        this.tick(fishing, 81L, Set.of(), asleep);
        assertEquals(1, fishing.wishes(fisher.actorId()).size(), "a night's rest does not supply a rod");
        assertTrue(this.core.worldActions.submissions.isEmpty());

        this.core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        this.tick(fishing, 121L, Set.of(), asleep);
        assertTrue(fishing.wishes(fisher.actorId()).isEmpty(), "the actual receipt of a rod ends the need, even asleep");
        this.tick(fishing, 161L, Set.of(), fisher);
        assertEquals(WorldActionKind.FISH, this.core.worldActions.last().kind());
    }

    @Test
    void aBusySelectedStandInKeepsItsRodOrderInsteadOfGivingItToAnother() {
        final VillagerResidentView first = this.resident(4, "weaver");
        final VillagerResidentView other = this.resident(6, "weaver");
        final VillagerFishing fishing = this.fishing();
        this.tick(fishing, 1L, Set.of(), first);

        fishing.tick(41L, VillagerResidentViews.capture(41L, first, other), Set.of(), Set.of(first.actorId()), Set.of(), key -> 32);
        assertEquals(1, fishing.wishes(first.actorId()).size());
        assertTrue(fishing.wishes(other.actorId()).isEmpty(), "one selected stand-in's rod is still being made");
    }


    @Test
    void retainedRodNeedDoesNotExcludeAnAvailablePastimeFisherWithItsOwnRod() {
        this.pond(20,0);
        final var waiting=this.resident(4,"weaver");
        final var pastime=this.resident(6,"forester");
        final var fishing=this.fishing();
        fishing.pastimeFishers(view -> view.actorId().equals(pastime.actorId()));
        this.tick(fishing,1,Set.of(),waiting);
        this.core.inventory.carry(pastime.actorId(),"minecraft:fishing_rod",1);
        fishing.tick(41,VillagerResidentViews.capture(41,waiting,pastime),Set.of(),Set.of(waiting.actorId()),Set.of(),key -> 32);
        assertEquals(pastime.actorId(),this.core.worldActions.last().actorId());
        assertEquals(WorldActionKind.FISH,this.core.worldActions.last().kind());
        assertEquals(1,fishing.wishes(waiting.actorId()).size(),"its outstanding actual rod need remains alive");
        assertTrue(fishing.wishes(pastime.actorId()).isEmpty(),"a pastime fisher asks for no rod");
    }

    @Test
    void retainedStandInRodNeedDoesNotOverrideANewRealFishermanWithItsOwnRod() {
        this.pond(20,0);
        final var waiting=this.resident(4,"weaver");
        final var professional=this.resident(6,"fisherman");
        final var fishing=this.fishing();
        this.tick(fishing,1,Set.of(),waiting);
        this.core.inventory.carry(professional.actorId(),"minecraft:fishing_rod",1);
        this.tick(fishing,41,Set.of(),waiting,professional);
        assertEquals(professional.actorId(),this.core.worldActions.last().actorId());
        assertEquals(1,fishing.wishes(waiting.actorId()).size(),"professional selection does not invent receipt of the outstanding rod");
    }

    @Test
    void anAvailableFisherWithARodTakesTheCastBeforeTheLowerOrderedFisher() {
        this.pond(20,0);
        final var group=java.util.stream.Stream.of(this.resident(4,"fisherman"),this.resident(6,"fisherman"))
            .sorted(java.util.Comparator.comparing(view -> view.actorId().toString())).toList();
        final var waiting=group.getFirst();
        final var equipped=group.getLast();
        this.core.inventory.carry(equipped.actorId(),"minecraft:fishing_rod",1);
        final var fishing=this.fishing();
        this.tick(fishing,1,Set.of(),waiting,equipped);
        assertEquals(1,this.core.worldActions.submissions.size(),"the equipped fisherman casts immediately");
        assertEquals(equipped.actorId(),this.core.worldActions.last().actorId());
        assertEquals(WorldActionKind.FISH,this.core.worldActions.last().kind());
        assertTrue(fishing.wishes(waiting.actorId()).isEmpty());
    }

    @Test
    void aMissingRodNeedEndsWhenItsCharacterLeavesOrIsReplaced() {
        final VillagerResidentView fisher = this.resident(4, "fisherman");
        final VillagerFishing fishing = this.fishing();
        this.tick(fishing, 1L, Set.of(), fisher);
        fishing.tick(41L, VillagerResidentViews.capture(41L), Set.of(), Set.of(), Set.of(), key -> 32);
        assertTrue(fishing.wishes(fisher.actorId()).isEmpty());

        this.tick(fishing, 81L, Set.of(), fisher);
        final VillagerResidentView replacement = VillagerResidentViews.withPhase(this.resident(4, "fisherman"),
            VillagerDailyPhase.SLEEPING, false);
        assertEquals(fisher.actorId(), replacement.actorId(), "a bed slot reuses its Core actor id");
        this.tick(fishing, 121L, Set.of(), replacement);
        assertTrue(fishing.wishes(replacement.actorId()).isEmpty(), "the new character inherits no rod order");
    }

    @Test
    void aStandInFishesWhereNoFishermanLivesButNeverAGuardAndNobodyAtTheEdge() {
        this.pond(20, 0);
        final VillagerResidentView guard = this.resident(2, "guard");
        final VillagerResidentView weaver = this.resident(6, "weaver");
        this.core.inventory.carry(guard.actorId(), "minecraft:fishing_rod", 1);
        this.core.inventory.carry(weaver.actorId(), "minecraft:fishing_rod", 1);
        final VillagerFishing fishing = this.fishing();
        this.tick(fishing, 1L, Set.of(weaver.actorId()), guard, weaver);
        assertTrue(this.core.worldActions.submissions.isEmpty(), "the stand-in is at the edge of starving, and a guard never stands in");
        this.tick(fishing, 1L + VillagerFishing.CHECK_PERIOD_TICKS, Set.of(), guard, weaver);
        assertEquals(weaver.actorId(), this.core.worldActions.last().actorId());
        assertTrue(VillagerFishing.standIn("weaver"));
        assertFalse(VillagerFishing.standIn("farmer"));
    }

    @Test
    void anActiveCastYieldsToThunderAlarmOrTheHungerEdgeBeforeTheNextCastCheck() {
        pond(20, 0);
        final var fisher = resident(4, "fisherman");
        core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        core.worldActions.cancelDecision = id -> ApiResult.success(new WorldActionStatus(id, fisher.actorId(),
            WorldActionState.FAILED, 0, "cancelled", Instant.EPOCH));
        for (String hazard : List.of("thunder", "alarm", "hunger")) {
            final var fishing = fishing();
            thunder = false;
            tick(fishing, 1, Set.of(), fisher);
            final var original = core.worldActions.last().requestId();
            int cancellations = core.worldActions.cancelled.size();
            thunder = hazard.equals("thunder");
            final Set<String> alarm = hazard.equals("alarm") ? Set.of("village-a") : Set.of();
            final var edge = hazard.equals("hunger") ? Set.of(fisher.actorId()) : Set.<ai.epic.core.api.actor.ActorId>of();
            fishing.tick(2, VillagerResidentViews.capture(2, fisher), alarm, Set.of(), edge, key -> 32);
            assertEquals(List.of(original), core.worldActions.cancelled.subList(cancellations, core.worldActions.cancelled.size()), hazard);
            assertTrue(fishing.activeActorIds().isEmpty(), hazard);
            final int submissions = core.worldActions.submissions.size();
            fishing.tick(42, VillagerResidentViews.capture(42, fisher), alarm, Set.of(), edge, key -> 32);
            assertEquals(submissions, core.worldActions.submissions.size(), hazard);
        }
    }

    @Test
    void anUnconfirmedOrCommittingCastKeepsItsOriginalUntilTheCatchActuallyEnds() {
        pond(20, 0);
        final var fisher = resident(4, "fisherman");
        core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        final var fishing = fishing();
        tick(fishing, 1, Set.of(), fisher);
        final var original = core.worldActions.last().requestId();
        core.worldActions.cancelDecision = id -> ApiResult.failure(ApiOutcome.UNAVAILABLE, "world_actions_unavailable", "offline");
        thunder = true;
        tick(fishing, 2, Set.of(), fisher);
        assertEquals(List.of(original), core.worldActions.cancelled);
        assertEquals(Set.of(fisher.actorId()), fishing.activeActorIds());

        thunder = false;
        core.worldActions.cancelDecision = id -> ApiResult.success(new WorldActionStatus(id, fisher.actorId(),
            WorldActionState.COMMITTING, 1, "reeling", Instant.EPOCH));
        fishing.preempt(fisher.actorId(), 3);
        tick(fishing, VillagerFishing.STEP_TIMEOUT_TICKS + 10, Set.of(), fisher);
        assertEquals(Set.of(fisher.actorId()), fishing.activeActorIds());
        assertTrue(core.worldActions.cancelled.stream().allMatch(original::equals));
        assertEquals(1, core.worldActions.submissions.size());
        core.inventory.carry(fisher.actorId(), "minecraft:cod", 1);
        core.worldActions.complete();
        tick(fishing, VillagerFishing.STEP_TIMEOUT_TICKS + 11, Set.of(), fisher);
        assertTrue(fishing.activeActorIds().isEmpty());
        assertTrue(core.inventory.transfers.isEmpty());
        assertEquals(1, core.worldActions.submissions.size());
    }

    @Test
    void aFisherKeepsItsCatchThroughAlarmAndThunderUntilItCanStoreSafely() {
        final var fisher = this.resident(4, "fisherman");
        this.core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        this.core.inventory.carry(fisher.actorId(), "minecraft:cod", VillagerFishing.DEPOSIT_AT);
        this.catalog.observe(fisher.villageKey(), this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
        final var fishing = this.fishing();
        final var alarm = Set.of(fisher.villageKey());
        fishing.tick(1L, VillagerResidentViews.capture(1L, fisher), alarm, Set.of(), Set.of(), key -> 32);
        assertEquals(0, this.core.inventory.transfers.size(), "an alarm must leave the fisher free for shelter");
        this.thunder = true;
        this.tick(fishing, 41L, Set.of(), fisher);
        assertEquals(0, this.core.inventory.transfers.size(), "a storm must not start a trip with the catch");
        assertTrue(fishing.activeActorIds().isEmpty());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(VillagerFishing.DEPOSIT_AT, this.core.inventory.count(fisher.actorId(), "minecraft:cod"));
        this.thunder = false;
        this.tick(fishing, 81L, Set.of(), fisher);
        assertEquals(1, this.core.inventory.transfers.size());
        final var original = this.core.inventory.transfers.getFirst();
        assertEquals(fisher.actorId(), original.actorId());
        assertEquals(new ItemKey("minecraft:cod"), original.item());
        assertEquals(VillagerFishing.DEPOSIT_AT, original.amount());
        this.tick(fishing, 121L, Set.of(), fisher);
        assertEquals(1, this.core.inventory.transfers.size(), "the same ongoing deposit keeps its original request");
    }

    private void catchChests(final VillagerResidentView fisher) {
        this.catalog.observe(fisher.villageKey(), this.world.world(), List.of(12, 20).stream()
            .map(x -> new VillagerFeatureSighting(ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE,
                this.world.worldId(), x, 64, 0)).toList(), 0L);
    }

    @Test
    void aFullChestLeavesTheCatchWithItsFisherUntilAnotherChestTakesTheActualRemainder() {
        final var fisher = this.resident(4, "fisherman");
        final var fishing = this.fishing();
        this.catchChests(fisher);
        this.core.inventory.carry(fisher.actorId(), "minecraft:cod", 16);
        this.tick(fishing, 1, Set.of(), fisher);
        assertEquals(12.5, this.core.inventory.transfers.getFirst().container().x());
        this.core.inventory.failTransfer("container_full");
        this.tick(fishing, 2, Set.of(), fisher);
        assertEquals(16, this.core.inventory.count(fisher.actorId(), "minecraft:cod"));
        this.tick(fishing, 41, Set.of(), fisher);
        assertEquals(2, this.core.inventory.transfers.size(), "next normal work pass tries another chest");
        final var other = this.core.inventory.transfers.getLast();
        assertEquals(20.5, other.container().x());
        assertEquals(fisher.actorId(), other.actorId());
        assertEquals(16, other.amount());
        this.tick(fishing, 81, Set.of(), fisher);
        assertEquals(2, this.core.inventory.transfers.size(), "one physical transfer in flight");
        this.core.inventory.completeTransfer(6);
        this.tick(fishing, 121, Set.of(), fisher);
        assertEquals(10, this.core.inventory.count(fisher.actorId(), "minecraft:cod"));
        final var remainder = this.core.inventory.transfers.getLast();
        assertEquals(20.5, remainder.container().x());
        assertEquals(10, remainder.amount());
        this.core.inventory.completeTransfer();
        this.tick(fishing, 161, Set.of(), fisher);
        assertEquals(0, this.core.inventory.count(fisher.actorId(), "minecraft:cod"));
        assertEquals(3, this.core.inventory.transfers.size());
    }

    @Test
    void aDepositStillCommittingAtItsDeadlineKeepsTheOriginalFisher() {
        final var fisher = this.resident(4, "fisherman");
        final var fishing = this.fishing();
        this.catchChests(fisher);
        this.core.inventory.carry(fisher.actorId(), "minecraft:cod", 16);
        this.tick(fishing, 1, Set.of(), fisher);
        this.core.inventory.committing = true;
        final long deadline = 1L + VillagerFishing.STEP_TIMEOUT_TICKS;
        this.tick(fishing, deadline, Set.of(), fisher);
        this.tick(fishing, deadline + VillagerFishing.AFTER_FAILURE_TICKS, Set.of(), fisher);
        assertEquals(Set.of(fisher.actorId()), fishing.activeActorIds());
        assertEquals(1, this.core.inventory.transfers.size());

        this.core.inventory.committing = false;
        this.core.inventory.completeTransfer(6);
        this.tick(fishing, deadline + VillagerFishing.AFTER_FAILURE_TICKS + VillagerFishing.CHECK_PERIOD_TICKS, Set.of(), fisher);
        assertEquals(10, this.core.inventory.count(fisher.actorId(), "minecraft:cod"));
        assertEquals(2, this.core.inventory.transfers.size());
        assertEquals(10, this.core.inventory.transfers.getLast().amount());
    }

    @Test
    void anUnfinishedAlternateDepositOwnsTheFisherAcrossTheOriginalFullChestRetryWindow() {
        final var fisher = this.resident(4, "fisherman");
        final var fishing = this.fishing();
        this.catchChests(fisher);
        this.core.inventory.carry(fisher.actorId(), "minecraft:salmon", 7);
        this.tick(fishing, 1, Set.of(), fisher);
        this.core.inventory.failTransfer("container_full");
        for (long tick = 2; tick < 700; tick += VillagerFishing.CHECK_PERIOD_TICKS) {
            this.tick(fishing, tick, Set.of(), fisher);
        }
        assertEquals(List.of(12.5, 20.5), this.core.inventory.transfers.stream()
            .map(request -> request.container().x()).toList());
        assertEquals(Set.of(fisher.actorId()), fishing.activeActorIds());
        assertEquals(7, this.core.inventory.count(fisher.actorId(), "minecraft:salmon"));
    }

    @Test
    void aFullCatchDestinationIsItemSpecificAndAWaitingChestBecomesEligibleAgain() {
        final var fisher = this.resident(4, "fisherman");
        final var fishing = this.fishing();
        this.catchChests(fisher);
        this.core.inventory.carry(fisher.actorId(), "minecraft:cod", 3);
        this.tick(fishing, 1, Set.of(), fisher);
        this.core.inventory.failTransfer("container_full");
        this.tick(fishing, 2, Set.of(), fisher);
        this.tick(fishing, 41, Set.of(), fisher);
        this.core.inventory.failTransfer("container_full");
        this.tick(fishing, 42, Set.of(), fisher);
        this.tick(fishing, 81, Set.of(), fisher);
        assertEquals(2, this.core.inventory.transfers.size());
        assertEquals(3, this.core.inventory.count(fisher.actorId(), "minecraft:cod"));
        this.core.inventory.carry(fisher.actorId(), "minecraft:salmon", 1);
        this.tick(fishing, 121, Set.of(), fisher);
        final var salmon = this.core.inventory.transfers.getLast();
        assertEquals(12.5, salmon.container().x());
        assertEquals(new ItemKey("minecraft:salmon"), salmon.item());
        this.core.inventory.completeTransfer();
        this.tick(fishing, 161, Set.of(), fisher);
        this.tick(fishing, 642, Set.of(), fisher);
        final var retry = this.core.inventory.transfers.getLast();
        assertEquals(12.5, retry.container().x());
        assertEquals(3, retry.amount());
        fishing.preempt(fisher.actorId(), 643);
        this.tick(fishing, 683, Set.of(), fisher);
        assertEquals(12.5, this.core.inventory.transfers.getLast().container().x(),
            "preemption provides no evidence that the chest is full");
        assertEquals(3, this.core.inventory.count(fisher.actorId(), "minecraft:cod"));
    }

    @Test
    void caughtRodsCanBeStoredWhileTheFisherKeepsOneWorkingRod() {
        final var fisher = this.resident(4, "fisherman");
        final var fishing = this.fishing();
        this.catchChests(fisher);
        this.core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        this.tick(fishing, 1, Set.of(), fisher);
        assertTrue(this.core.inventory.transfers.isEmpty(), "the working rod does not count as catch");
        this.core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 2);
        this.tick(fishing, 41, Set.of(), fisher);
        final var deposit = this.core.inventory.transfers.getLast();
        assertEquals(VillagerFishing.ROD, deposit.item());
        assertEquals(1, deposit.amount());
        this.core.inventory.completeTransfer();
        assertEquals(1, this.core.inventory.count(fisher.actorId(), "minecraft:fishing_rod"));
    }

    @Test
    void anOffhandRodDoesNotMakeTheOnlyUsableRodSpare() {
        final var fisher = this.resident(4, "fisherman");
        final var fishing = this.fishing();
        this.catchChests(fisher);
        this.core.inventory.offHand.put(fisher.actorId(), VillagerFishing.ROD);
        this.core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 2);
        this.tick(fishing, 1, Set.of(), fisher);
        assertTrue(this.core.inventory.transfers.isEmpty(), "the only transferable rod stays with the fisher");

        this.core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 3);
        this.tick(fishing, 41, Set.of(), fisher);
        assertEquals(VillagerFishing.ROD, this.core.inventory.transfers.getLast().item());
        assertEquals(1, this.core.inventory.transfers.getLast().amount());
        this.core.inventory.completeTransfer();
        assertEquals(2, this.core.inventory.count(fisher.actorId(), "minecraft:fishing_rod"));
    }

    @Test
    void noWaterOrAThunderstormStopsItAndAFullCatchIsStored() {
        final VillagerResidentView fisher = this.resident(4, "fisherman");
        this.core.inventory.carry(fisher.actorId(), "minecraft:fishing_rod", 1);
        final VillagerFishing fishing = this.fishing();
        this.tick(fishing, 1L, Set.of(), fisher);
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(this.said.stream().anyMatch(line -> line.contains("fishes nothing: no fishable water")), this.said.toString());

        this.pond(20, 0);
        final VillagerFishing again = this.fishing();
        this.thunder = true;
        this.tick(again, 1L, Set.of(), fisher);
        assertTrue(this.core.worldActions.submissions.isEmpty(), "never in a thunderstorm");
        this.thunder = false;

        this.catalog.observe("village-a", this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
        this.core.inventory.carry(fisher.actorId(), "minecraft:cod", VillagerFishing.DEPOSIT_AT);
        this.tick(again, 1L + VillagerFishing.CHECK_PERIOD_TICKS, Set.of(), fisher);
        assertEquals(new ItemKey("minecraft:cod"), this.core.inventory.transfers.getLast().item());
        assertEquals(VillagerFishing.DEPOSIT_AT, this.core.inventory.transfers.getLast().amount());
    }
}
