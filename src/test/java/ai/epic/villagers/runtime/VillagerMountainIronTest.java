package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.SurfaceRoutePreference;
import ai.epic.core.api.world.BlockSide;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.economy.VillagerStorageCaps;
import ai.epic.villagers.mining.VillagerMountainTripStore;
import ai.epic.villagers.mining.VillagerMountainTripStore.Stage;
import ai.epic.villagers.mining.VillagerQuarryStore;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Checks a miner's trip to its village's mountain tunnel for iron ({@link VillagerMountainIron}; "Mountain
 * first, y16 fallback", "Tunnel into the side", "Mine underground safe over night and walk back home with what they got in
 * the morning") through the Core test doubles: by day it walks out to the saved site's stand and digs the tunnel's head
 * then feet cells into the slope; at dusk it walks inside and shuts the mouth with two carried blocks placed from inside,
 * keeps it shut and digs on through the night, and the trip, cursor and shut mouth survive a restart; after dawn it
 * breaks the mouth open, walks home and stores, through the quarry's own deposit and nothing else. A village whose look
 * finds no high ground keeps the quarry's y 16 branch, and looks again only the next day; a miner that must eat ends a
 * trip whose mouth is open. The ground is a cliff of stone rising at x 200 from ground at y 100 to y 125.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerMountainIronTest {
    private static final String VILLAGE = "village-a";
    /** Marks a cell whose chunk is not read yet: the ground answers nothing for it. */
    private static final String UNREAD = "unread";
    private static final VillagerMountainTripStore.Site SITE = new VillagerMountainTripStore.Site(199, 101, 0, 0);

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView home = VillagerResidentViews.view(this.world, 10, "miner", VillagerScheduleKind.STANDARD,
        VillagerDailyPhase.ACTIVE, false);
    private final Map<String, String> blocks = new HashMap<>();
    private final List<String> lines = new ArrayList<>();
    private final Logger logger = Logger.getAnonymousLogger();
    private final VillagerQuarrySites.Ground ground = new VillagerQuarrySites.Ground() {
        @Override
        public Optional<Integer> surface(final World w, final int x, final int z) {
            return Optional.of(x >= 200 ? 125 : 100);
        }

        @Override
        public Optional<String> key(final World w, final int x, final int y, final int z) {
            final String set = VillagerMountainIronTest.this.blocks.get(x + "," + y + "," + z);
            if (UNREAD.equals(set)) {
                return Optional.empty();
            }
            return Optional.of(set != null ? set : y <= (x >= 200 ? 125 : 100) ? "minecraft:stone" : "minecraft:air");
        }
    };
    private VillagerDatabase database;
    private long tick = 1L;

    {
        this.logger.setUseParentHandlers(false);
        this.logger.addHandler(new Handler() {
            @Override
            public void publish(final LogRecord record) {
                VillagerMountainIronTest.this.lines.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
    }

    @BeforeEach
    void useTheDatabase(final VillagerDatabase testDatabase) {
        this.database = testDatabase;
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        this.core.capabilities.enable(ActorCapability.ITEM_PICKUP);
        this.core.inventory.carry(this.home.actorId(), "minecraft:stone_pickaxe", 1);
        this.core.inventory.carry(this.home.actorId(), "minecraft:cobblestone", 4);
    }

    @Test
    void walksOutByDayShutsTheMouthAtDuskKeepsItShutOpensItAtDawnAndWalksHomeToStore() throws IOException {
        new VillagerMountainTripStore(this.database).save(VILLAGE, new VillagerMountainTripStore.Trip(this.world.worldId(),
            Optional.of(SITE), 0L, 0, false, Stage.IDLE, false, Optional.empty(), List.of()));
        VillagerMountainIron mountain = this.mountain();
        this.world.time(2_000L);

        this.step(mountain, this.home);
        final NavigationRequest out = this.core.navigation.submissions.getLast();
        assertEquals(199.5D, out.target().x(), 0.01D);
        assertEquals(101.0D, out.target().y(), 0.01D);
        assertEquals(ai.epic.core.api.navigation.NavigationMode.SIMULATED_TRANSIT, out.mode(), "the long walk goes as a trader's road");
        assertTrue(mountain.away(this.home.actorId()), "away from the daily rhythm from the moment it sets out");
        assertTrue(this.said("sets out for its mountain tunnel at 199,101,0"), this.lines.toString());

        this.core.navigation.arrive(this.lastWalk());
        final VillagerResidentView atStand = this.at(199.5D, 101.0D, 0.5D, VillagerDailyPhase.ACTIVE);
        this.step(mountain, atStand);
        assertEquals(Stage.MINING, this.trip().stage());
        assertTrue(this.core.worldActions.last().approach());
        this.cutLast(mountain, atStand, 200, 102, 0);
        this.cutLast(mountain, atStand, 200, 101, 0);
        this.cutLast(mountain, atStand, 201, 102, 0);
        this.cutLast(mountain, atStand, 201, 101, 0);

        // Dusk: the shelter is dug, so the miner walks inside and shuts the mouth behind it, feet then head, from inside.
        this.world.time(12_500L);
        this.cutLast(mountain, atStand, 202, 102, 0);
        assertEquals(Stage.NIGHT, this.trip().stage());
        final NavigationRequest in = this.core.navigation.submissions.getLast();
        assertEquals(201.5D, in.target().x(), 0.01D);
        assertEquals(SurfaceRoutePreference.DIRECT, in.constraints().surfaceRoutePreference());
        assertEquals(ai.epic.core.api.navigation.NavigationMode.PHYSICAL, in.mode(), "the short walk inside is on foot");
        this.core.navigation.arrive(this.lastWalk());
        final VillagerResidentView inside = this.at(201.5D, 101.0D, 0.5D, VillagerDailyPhase.SLEEPING);
        this.step(mountain, inside);
        this.assertSeal(200, 101, 0);
        this.placed(200, 101, 0);
        this.step(mountain, inside);
        this.assertSeal(200, 102, 0);
        this.placed(200, 102, 0);
        this.step(mountain, inside);
        assertTrue(this.trip().sealed());
        assertTrue(this.said("shuts the mouth of village village-a's mountain tunnel at 199,101,0 for the night"), this.lines.toString());

        // Through the night it stays shut, the miner digging on inside, away from the rhythm all night.
        this.world.time(18_000L);
        this.step(mountain, inside);
        final WorldActionRequest night = this.core.worldActions.last();
        assertEquals(WorldActionKind.BREAK_BLOCK, night.kind());
        assertTrue(Math.floor(night.target().x()) >= 202, "no dig at the mouth in the night: " + night.target());
        assertTrue(mountain.away(inside.actorId()));
        this.blocks.put((int) Math.floor(night.target().x()) + "," + (int) Math.floor(night.target().y()) + ",0", "minecraft:air");
        this.core.worldActions.completeBreak(List.of());
        this.step(mountain, inside);
        final int cursor = this.trip().next();

        // A restart keeps the site, the cursor, the stage and the shut mouth.
        mountain.stop();
        mountain = this.mountain();
        assertEquals(Stage.NIGHT, this.trip().stage());
        assertTrue(this.trip().sealed());
        assertEquals(cursor, this.trip().next());

        // After dawn the mouth is broken open, head first, the miner's own blocks, and it walks home.
        this.world.time(24_000L + 1_500L);
        // Live 2026-12-03 on the test server: an unread mouth cell went to Core with no expected block and failed the whole pass.
        final String head = this.blocks.put("200,102,0", UNREAD);
        final int asked = this.core.worldActions.submissions.size();
        this.step(mountain, inside);
        assertEquals(asked, this.core.worldActions.submissions.size(), "an unread cell waits; nothing goes to Core");
        this.blocks.put("200,102,0", head);
        this.step(mountain, inside);
        assertBreak(this.core.worldActions.last(), 200, 102, 0);
        assertFalse(this.core.worldActions.last().constraints().naturalBlocksOnly(), "its own blocks, on record");
        this.cutLast(mountain, inside, 200, 102, 0);
        assertBreak(this.core.worldActions.last(), 200, 101, 0);
        this.cutLast(mountain, inside, 200, 101, 0);
        assertFalse(this.trip().sealed());
        assertEquals(Stage.HOME, this.trip().stage());
        assertTrue(this.said("opens the mouth of village village-a's mountain tunnel in the morning and walks home"), this.lines.toString());
        final NavigationRequest back = this.core.navigation.submissions.getLast();
        assertEquals(8.0D, back.target().x(), 0.01D);

        this.core.navigation.arrive(this.lastWalk());
        this.step(mountain, this.home);
        assertEquals(Stage.STORING, this.trip().stage());
        assertTrue(mountain.storing(this.home.actorId()));
        assertFalse(mountain.away(this.home.actorId()), "home: the rhythm has it again");
        assertTrue(this.said("is home from village village-a's mountain tunnel with minecraft:cobblestone x4"), this.lines.toString());
        this.core.inventory.carry(this.home.actorId(), "minecraft:cobblestone", 0);
        this.step(mountain, this.home);
        assertEquals(Stage.IDLE, this.trip().stage());
    }

    @Test
    void aMinerDeepInItsShutTunnelAtNightDigsOnAndIsNotSentHome() throws IOException {
        // Live 2026-12-01 on the test server: Lila, 26 blocks in, was judged far from her tunnel the moment she shut it.
        new VillagerMountainTripStore(this.database).save(VILLAGE, new VillagerMountainTripStore.Trip(this.world.worldId(),
            Optional.of(SITE), 0L, 60, false, Stage.NIGHT, true, Optional.of(this.home.resident().identityId()), List.of()));
        final VillagerMountainIron mountain = this.mountain();
        this.world.time(18_000L);
        final VillagerResidentView deep = this.at(228.5D, 101.0D, 0.5D, VillagerDailyPhase.SLEEPING);

        this.step(mountain, deep);
        assertFalse(this.said("far from its tunnel"), this.lines.toString());
        assertEquals(Stage.NIGHT, this.trip().stage());
        assertTrue(this.trip().sealed());
        assertTrue(mountain.away(deep.actorId()), "kept from the bed walk all night");
        final WorldActionRequest dig = this.core.worldActions.last();
        assertEquals(WorldActionKind.BREAK_BLOCK, dig.kind(), this.lines.toString());
        assertTrue(Math.floor(dig.target().x()) >= 228, "it digs on at the face: " + dig.target());
    }

    @Test
    void aTunnelThatOpensIntoACaveDigsTheIronTheCaveShowsBeforeItEnds() throws IOException {
        // "Caves can be a very fast way to find the ore they need"; live Greywell's tunnels met caves.
        for (int x = 203; x <= 206; x++) {
            for (int y = 100; y <= 103; y++) {
                for (int z = -2; z <= 2; z++) {
                    this.blocks.put(x + "," + y + "," + z, "minecraft:air");
                }
            }
        }
        this.blocks.put("205,101,3", "minecraft:iron_ore");
        new VillagerMountainTripStore(this.database).save(VILLAGE, new VillagerMountainTripStore.Trip(this.world.worldId(),
            Optional.of(SITE), 0L, 6, false, Stage.MINING, false, Optional.of(this.home.resident().identityId()), List.of()));
        final VillagerMountainIron mountain = this.mountain();
        this.world.time(2_000L);
        final VillagerResidentView inside = this.at(202.5D, 101.0D, 0.5D, VillagerDailyPhase.ACTIVE);
        this.step(mountain, inside);
        assertTrue(this.said("finds a cave at 203,100,0 showing 1 ore it can dig, nearest at 205,101,3"), this.lines.toString());
        final WorldActionRequest dig = this.core.worldActions.last();
        assertBreak(dig, 205, 101, 3);
        assertTrue(dig.approach(), "Core walks the miner into the cave to it");
        assertFalse(this.trip().ended(), "the tunnel ends only once the cave's ore is dug");

        this.blocks.put("205,101,3", "minecraft:air");
        this.core.worldActions.completeBreak(List.of());
        this.step(mountain, inside);
        this.step(mountain, inside);
        assertTrue(this.trip().ended());
        assertTrue(this.said("mountain tunnel ends at cut 6: its floor at 203,100,0 is open"), this.lines.toString());
    }

    @Test
    void homeFromItsTunnelTheMinerOnlyStoresThroughTheQuarrysDeposit() throws IOException {
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D));
        catalog.observe(VILLAGE, this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
        final VillagerQuarrySites.Ground flat = new VillagerQuarrySites.Ground() {
            @Override
            public Optional<Integer> surface(final World w, final int x, final int z) {
                return Optional.of(64);
            }

            @Override
            public Optional<String> key(final World w, final int x, final int y, final int z) {
                return Optional.of(y > 64 ? "minecraft:air" : "minecraft:stone");
            }
        };
        final VillagerQuarry quarry = new VillagerQuarry(this.core.navigation, this.core.outcomes(), this.core.worldActions,
            this.core.inventory, this.core.capabilities, this.core.workOutcomes(), catalog,
            new VillagerStorehouseStock(catalog, (chestWorld, x, y, z) -> Map.of(), VillagerStorageCaps.DEFAULTS, Logger.getLogger("test")),
            new VillagerQuarrySites(flat), new VillagerQuarryStore(this.database), village -> Optional.empty(), actorId -> { }, 20,
            Instant::now, this.logger);
        quarry.storesOnly(actorId -> actorId.equals(this.home.actorId()));
        this.core.inventory.carry(this.home.actorId(), "minecraft:cobblestone", 0);
        this.core.inventory.carry(this.home.actorId(), "minecraft:raw_iron", 3);

        quarry.tick(this.tick, VillagerResidentViews.capture(this.tick, this.home), Set.of(), Set.of());

        assertTrue(this.core.worldActions.submissions.isEmpty(), "nothing is dug at the quarry meanwhile");
        assertEquals(ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
        assertEquals(new ItemKey("minecraft:raw_iron"), this.core.inventory.transfers.getLast().item());
        assertEquals(3, this.core.inventory.transfers.getLast().amount());
    }

    @Test
    void withNoHighGroundTheY16BranchDigsAndTheLookWaitsForTheNextDay() throws IOException {
        final VillagerMountainIron mountain = this.mountain();
        this.world.time(2_000L);
        for (int check = 0; check < 4; check++) {
            this.step(mountain, this.home);
        }
        assertTrue(this.said("finds no high ground for iron within 512 blocks: none of the 3209 columns read within 512 blocks rises"
            + " above y 110; its quarry's y 16 branch digs for iron instead."), this.lines.toString());
        assertTrue(this.trip().site().isEmpty());
        assertTrue(this.core.navigation.submissions.isEmpty(), "nobody walks out");
        assertEquals(1, this.core.survey.groundRequests.size());
        this.step(mountain, this.home);
        this.step(mountain, this.home);
        assertEquals(1, this.core.survey.groundRequests.size(), "one look a game day");
        this.world.time(24_000L + 2_000L);
        this.step(mountain, this.home);
        this.step(mountain, this.home);
        assertEquals(2, this.core.survey.groundRequests.size(), "the next day it looks again");
    }

    @Test
    void aMinerThatMustEatEndsATripWhoseMouthIsOpen() throws IOException {
        new VillagerMountainTripStore(this.database).save(VILLAGE, new VillagerMountainTripStore.Trip(this.world.worldId(),
            Optional.of(SITE), 0L, 0, false, Stage.MINING, false, Optional.of(this.home.resident().identityId()), List.of()));
        final VillagerMountainIron mountain = this.mountain();
        mountain.mustEat(actorId -> true);
        this.world.time(3_000L);
        this.step(mountain, this.at(199.5D, 101.0D, 0.5D, VillagerDailyPhase.ACTIVE));
        assertEquals(Stage.IDLE, this.trip().stage());
        assertTrue(this.said("mountain trip ends: its miner must eat"), this.lines.toString());
        assertTrue(this.core.worldActions.submissions.isEmpty());
    }

    private VillagerMountainIron mountain() {
        final VillagerMountainIron mountain = new VillagerMountainIron(
            new VillagerMountainWalks(this.core.navigation, this.core.outcomes(), actorId -> { }),
            new VillagerMountainMiners(this.core.inventory, this.core.capabilities), new VillagerMountainTunnel(this.core.worldActions, this.core.inventory, this.core.workOutcomes(),
                this.ground, 20, Instant::now, this.logger),
            new VillagerMountainSites(this.core.survey), new VillagerMountainTripStore(this.database), this.logger);
        mountain.wantsIron(village -> true);
        return mountain;
    }

    private void step(final VillagerMountainIron mountain, final VillagerResidentView view) {
        mountain.tick(this.tick, VillagerResidentViews.capture(this.tick, view), Set.of(), Set.of());
        this.tick += VillagerMountainIron.CHECK_PERIOD_TICKS;
    }

    /** Digs out the last asked cell, which is this one, and takes the next turn. */
    private void cutLast(final VillagerMountainIron mountain, final VillagerResidentView view, final int x, final int y, final int z) {
        assertBreak(this.core.worldActions.last(), x, y, z);
        this.blocks.put(x + "," + y + "," + z, "minecraft:air");
        this.core.worldActions.completeBreak(List.of());
        this.step(mountain, view);
    }

    private void assertSeal(final int x, final int y, final int z) {
        final WorldActionRequest place = this.core.worldActions.last();
        assertEquals(WorldActionKind.PLACE_BLOCK, place.kind(), cell(place) + " " + this.lines);
        assertEquals(x + "," + y + "," + z, cell(place));
        assertFalse(place.approach(), "placed from where it stands inside, never walked out to");
        assertEquals(Optional.of(BlockSide.DOWN), place.placedAgainst());
        assertEquals(Optional.of(new ItemKey("minecraft:cobblestone")), place.carriedItem());
    }

    private void placed(final int x, final int y, final int z) {
        this.blocks.put(x + "," + y + "," + z, "minecraft:cobblestone");
        this.core.worldActions.complete();
    }

    private static void assertBreak(final WorldActionRequest request, final int x, final int y, final int z) {
        assertEquals(WorldActionKind.BREAK_BLOCK, request.kind());
        assertEquals(x + "," + y + "," + z, cell(request));
    }

    private static String cell(final WorldActionRequest request) {
        return (int) Math.floor(request.target().x()) + "," + (int) Math.floor(request.target().y()) + ","
            + (int) Math.floor(request.target().z());
    }

    private NavigationRequestId lastWalk() {
        return this.core.navigation.requestsFor(this.home.actorId()).getLast();
    }

    private VillagerResidentView at(final double x, final double y, final double z, final VillagerDailyPhase phase) {
        return new VillagerResidentView(this.home.resident(), this.home.snapshot(), this.home.world(), this.world.location(x, y, z),
            phase, false, this.home.villageKey(), this.home.villageCenter());
    }

    private VillagerMountainTripStore.Trip trip() throws IOException {
        return new VillagerMountainTripStore(this.database).load().get(VILLAGE);
    }

    private boolean said(final String part) {
        return this.lines.stream().anyMatch(line -> line.contains(part));
    }
}
