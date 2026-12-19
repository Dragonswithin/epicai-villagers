package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerTraderTripStore;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for relief by trader in {@link VillagerTravellingTraders} against Core fakes: a village with no first
 * step, 3,000 blocks from the only other village, is sent that village's merchant at dawn with seed and bread from
 * its chests, by one simulated road asked though the day could not hold it; on arrival the load goes into the
 * needy village's chest, the trader stays, takes the road home at the hour that brings it home by day and ends
 * its trip with nothing to unload; no second trip starts while one is on its way; and while the other village may
 * give nothing, nobody goes and one line a day says which village was asked and why; and a trader on the road whom
 * Core knows no more, neither actor nor road, is lost only after ten minutes of awake time without a break; and of
 * two villages in need the one no relief has set out for is served before one served earlier, whatever their keys,
 * and when its relief set out is kept in the trip store; and a supplier that waits for the hour to serve the village
 * first in that order is not taken, in the same look, by a later one; and a supplier sends one relief trip a day of
 * game time, whoever would go, kept in the trip store; and of a village not read yet nothing is said, and once it is
 * read the line names only what a load for it could hold.
 */
final class VillagerTraderReliefTest {
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey SEEDS = new ItemKey("minecraft:wheat_seeds");

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
    );
    private final Map<String, Map<ItemKey, Integer>> chests = new HashMap<>();
    private final Map<ActorId, UUID> identities = new HashMap<>();
    private final Map<String, VillagerReliefRule.Village> facts = new HashMap<>();
    private final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();
    private final VillagerResidentView merchant = this.resident(4, "merchant", "village-a", 8.0D);
    private final VillagerResidentView hungry = this.resident(3_000, "shepherd", "village-b", 3_000.0D);
    private final VillagerTraderTripStore store = VillagerTraderTripStore.none();
    private final VillagerTravellingTraders traders = new VillagerTravellingTraders(
        this.core.navigation, this.core.inventory, this.core.workOutcomes(), this.catalog,
        (chestWorld, x, y, z) -> this.chests.getOrDefault(x + "," + y + "," + z, Map.of()),
        item -> 32, item -> 1.0D, (held, item) -> 0, actorId -> ApiResult.success(List.of()), this.engagements,
        actorId -> Optional.ofNullable(this.identities.get(actorId)), this.store, village -> village,
        Logger.getLogger("test")
    );

    VillagerTraderReliefTest() {
        this.world.time(0L);
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
        this.catalog.observe("village-b", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 3_004, 64, 0)), 0L);
        this.chests.put("12,64,0", Map.of(BREAD, 200, SEEDS, 100));
        this.facts.put("village-a", new VillagerReliefRule.Village(1, 0, true, Map.of(BREAD, 200, SEEDS, 100), 0, 0, 40, false));
        this.facts.put("village-b", new VillagerReliefRule.Village(1, 1, true, Map.of(), 0, 0, 0, true));
        this.traders.relief(new VillagerTravellingTraders.Relief() {
            @Override
            public VillagerReliefRule.Village village(final String key, final VillagerResidentCapture capture) {
                return VillagerTraderReliefTest.this.facts.get(key);
            }

            @Override
            public double generosity(final UUID identityId) {
                return 1.0D;
            }
        });
    }

    @Test
    void theNearestVillageThatMayGiveSendsAFirstStepAndComesHome() {
        final List<String> logged = this.logging(() -> {
            this.pass(1L, this.merchant, this.hungry);
            assertEquals(Set.of(this.merchant.actorId()), this.traders.activeActorIds());
            // Seed first, then bread: one chest trip each.
            this.pass(11L, this.merchant, this.hungry);
            final ContainerTransferRequest seed = this.core.inventory.transfers.getLast();
            assertEquals(ContainerTransferDirection.WITHDRAW, seed.direction());
            assertEquals(SEEDS, seed.item());
            assertEquals(64, seed.amount(), "100 less the 32 kept, a stack at most");
            this.core.inventory.completeTransfer();
            // The finished withdrawal is adopted, and the next waits a settle before it begins.
            this.pass(11L + VillagerTravellingTraders.SETTLE_TICKS, this.merchant, this.hungry);
            this.pass(11L + 2 * VillagerTravellingTraders.SETTLE_TICKS, this.merchant, this.hungry);
            assertEquals(BREAD, this.core.inventory.transfers.getLast().item());
            assertEquals(64, this.core.inventory.transfers.getLast().amount(), "184 above the 16 it keeps, a stack at most");
            this.core.inventory.completeTransfer();
            this.pass(200L, this.merchant, this.hungry);
            this.pass(200L + VillagerTravellingTraders.SETTLE_TICKS, this.merchant, this.hungry);
            assertEquals(NavigationMode.SIMULATED_TRANSIT, this.core.navigation.submissions.getLast().mode());
            assertEquals(3_004.5D, this.core.navigation.submissions.getLast().target().x(), "the needy village's chest, a place to stand");

            // No second trip while this one is on its way.
            this.pass(400L, this.hungry);
            assertEquals(1, this.core.navigation.submissions.size());

            // It arrives the next morning and puts everything into the chest there.
            this.world.time(30_000L);
            this.core.navigation.arrive(this.core.navigation.requestsFor(this.merchant.actorId()).getLast());
            final VillagerResidentView there = this.at(this.merchant, 3_004.5D);
            this.pass(30_000L, there, this.hungry);
            assertEquals(Map.of(this.merchant.actorId(), "village-b"), this.traders.visitors());
            final List<ContainerTransferRequest> given = new ArrayList<>();
            for (long tick = 30_100L; tick < 30_600L && given.size() < 2; tick += VillagerTravellingTraders.SETTLE_TICKS) {
                final int before = this.core.inventory.transfers.size();
                this.pass(tick, there, this.hungry);
                if (this.core.inventory.transfers.size() > before) {
                    given.add(this.core.inventory.transfers.getLast());
                    this.core.inventory.completeTransfer();
                }
            }
            assertEquals(2, given.size());
            assertTrue(given.stream().allMatch(transfer -> transfer.direction() == ContainerTransferDirection.DEPOSIT
                && transfer.container().x() == 3_004.5D));
            assertEquals(0, this.core.inventory.count(this.merchant.actorId(), "minecraft:bread"));
            this.pass(30_700L, there, this.hungry);

            // It stays, and leaves only at an hour that brings it home by day: 29,960 ticks of road.
            this.world.time(36_100L);
            this.pass(36_100L, there, this.hungry);
            assertEquals(1, this.core.navigation.submissions.size(), "from 12,100 it would be home at night");
            this.world.time(48_000L);
            this.pass(48_000L, there, this.hungry);
            assertEquals(2, this.core.navigation.submissions.size());
            assertEquals(12.5D, this.core.navigation.submissions.getLast().target().x(), "home");
            this.world.time(78_000L);
            this.core.navigation.arrive(this.core.navigation.requestsFor(this.merchant.actorId()).getLast());
            this.pass(78_000L, this.merchant, this.hungry);
            this.pass(78_100L, this.merchant, this.hungry);
            assertTrue(this.traders.activeActorIds().isEmpty(), "nothing to unload: the trip is over");
        });
        assertTrue(logged.stream().anyMatch(line -> line.startsWith("Trader Resident4 of village-a sets out for village-b (2992 blocks")
            && line.contains("with relief: takes {minecraft:bread=64, minecraft:wheat_seeds=64} as a gift")), logged.toString());
        assertTrue(logged.contains("Trader Resident4 has put its relief into village-b's chest."), logged.toString());
        assertTrue(logged.contains("Trader Resident4's trip to village-b ended: returned."), logged.toString());
        assertTrue(logged.contains("Trader Resident4 leaves village-b for home, its relief delivered."), logged.toString());
    }

    @Test
    void aTraderCoreKnowsNoMoreForTenAwakeMinutesIsLostAndNotOneCoreIsStillRestoring() {
        final boolean[] known = {true};
        final List<ActorId> lost = new ArrayList<>();
        this.traders.lostTraders(actorId -> known[0], lost::add);
        this.pass(1L, this.merchant, this.hungry);
        this.pass(11L, this.merchant, this.hungry);
        this.core.inventory.completeTransfer();
        this.pass(11L + VillagerTravellingTraders.SETTLE_TICKS, this.merchant, this.hungry);
        this.pass(11L + 2 * VillagerTravellingTraders.SETTLE_TICKS, this.merchant, this.hungry);
        this.core.inventory.completeTransfer();
        this.pass(200L, this.merchant, this.hungry);
        this.pass(200L + VillagerTravellingTraders.SETTLE_TICKS, this.merchant, this.hungry);
        assertEquals(1, this.core.navigation.submissions.size(), "on the road");

        // Core knows neither the actor nor the road. Half the time passes, then Core knows him again: the count starts over.
        known[0] = false;
        this.core.navigation.requests.clear();
        long tick = 240L;
        for (; tick < 240L + VillagerTravellingTraders.LOST_AFTER_AWAKE_TICKS / 2; tick += 40L) {
            this.pass(tick, this.hungry);
        }
        known[0] = true;
        this.pass(tick, this.hungry);
        known[0] = false;
        // A rest of an hour between two passes is no awake time.
        tick += 72_000L;
        final long from = tick;
        for (; tick < from + VillagerTravellingTraders.LOST_AFTER_AWAKE_TICKS - 80L; tick += 40L) {
            this.pass(tick, this.hungry);
        }
        assertTrue(lost.isEmpty(), "not yet ten awake minutes without a break");
        assertEquals(Set.of(this.merchant.actorId()), this.traders.activeActorIds());

        for (int more = 0; more < 4; more++, tick += 40L) {
            this.pass(tick, this.hungry);
        }
        assertEquals(List.of(this.merchant.actorId()), lost, "handed over to be put back at its bed");
        assertTrue(this.traders.activeActorIds().isEmpty(), "its village may send a trader again");
        assertEquals(Optional.of("lost_on_the_road"), this.traders.visit(this.merchant.resident().identityId()).orElseThrow().outcome());
    }

    @Test
    void whenNoVillageMayGiveNobodyGoesAndOneLineADaySaysWhy() {
        this.facts.put("village-a", new VillagerReliefRule.Village(1, 1, true, Map.of(BREAD, 200, SEEDS, 100), 0, 0, 40, false));
        final List<String> logged = this.logging(() -> {
            this.pass(1L, this.merchant, this.hungry);
            this.pass(1L + VillagerTravellingTraders.START_PERIOD_TICKS, this.merchant, this.hungry);
            this.world.time(24_000L);
            this.pass(24_001L, this.merchant, this.hungry);
        });
        assertTrue(this.traders.activeActorIds().isEmpty());
        assertEquals(2L, logged.stream().filter(line -> line.equals(
            "No village can supply village-b now (in need; holds none of it; lacks seed, wood, a hoe, saplings, food), asked nearest first: "
            + "village-a (2992 blocks): keeps what it has, "
                + "1 of its own starve or are at the edge.")).count(), "once each day: " + logged);
    }

    @Test
    void nothingIsSaidOfAVillageNotReadYetAndTheLineNamesOnlyWhatApplies() {
        // Live 2026-11-29 on the test server, at every start, for both villages: "No village can supply Firholt (...) now (no wood and
        // no hoe; holds seed, wood, a hoe; lacks saplings), asked nearest first: Stonefield (...) (1636 blocks): keeps what it
        // has, 0 food above the 16 a resident it keeps." while Firholt held about 250 logs and Stonefield 300 food.
        this.facts.put("village-a", new VillagerReliefRule.Village(1, 0, true, Map.of(BREAD, 300), 0, 0, 40, false));
        // Nobody of it is hungry; before its first chest read and tree page it shows no wood, no hoe and no tree.
        this.facts.put("village-b", new VillagerReliefRule.Village(1, 0, false, Map.of(), 0, 5, 0, false, 0, 0, 0, false));
        final List<String> atWake = this.logging(() -> this.pass(1L, this.merchant, this.hungry));
        assertTrue(atWake.stream().noneMatch(line -> line.startsWith("No village can supply")), atWake.toString());
        assertTrue(this.traders.activeActorIds().isEmpty());

        // Read, and truly without wood: it is served, and the supplier is asked about logs and a hoe, not about food.
        this.facts.put("village-b", new VillagerReliefRule.Village(1, 0, true, Map.of(), 0, 5, 0, false, 0, 0, 0, true));
        final List<String> read = this.logging(() -> this.pass(1L + VillagerTravellingTraders.START_PERIOD_TICKS, this.merchant, this.hungry));
        assertTrue(read.contains("No village can supply village-b now (no wood and no hoe; holds seed; lacks wood, a hoe, saplings), "
            + "asked nearest first: village-a (2992 blocks): keeps what it has, no log to spare, no hoe to spare."), read.toString());
    }

    @Test
    void theLineNamesEveryVillageAskedAndTellsNothingToGiveFromATraderAway() {
        // A third village, nearer the needy one, has nothing above what it keeps; the farther one could give, but it is night
        // there by the road's length, so its trader waits for its hour.
        final VillagerResidentView near = this.resident(2_000, "shepherd", "village-c", 2_000.0D);
        this.facts.put("village-c", new VillagerReliefRule.Village(1, 0, true, Map.of(BREAD, 10), 0, 0, 40, false));
        this.world.time(7_000L);
        final List<String> logged = this.logging(() -> this.pass(1L, this.merchant, this.hungry, near));
        assertTrue(this.traders.activeActorIds().isEmpty());
        assertTrue(logged.stream().anyMatch(line -> line.startsWith("No village can supply village-b now (in need; holds none of it; lacks seed, wood, a hoe, saplings, food), asked nearest first: "
            + "village-c (1000 blocks): keeps what it has, 2 food above the 8 a resident it keeps, no seed to spare")
            && line.contains("; village-a (2992 blocks): has {minecraft:bread=64, minecraft:wheat_seeds=64} to give, but it waits for the hour "
                + "that brings it there by day.")), logged.toString());
    }

    @Test
    void aVillageNeverServedComesBeforeOneServedBeforeWhateverItsKey() throws IOException {
        // village-b had relief a day ago; village-c, whose key sorts after it, never had any: the one merchant goes to village-c.
        final VillagerResidentView other = this.resident(-3_000, "shepherd", "village-c", -3_000.0D);
        this.facts.put("village-c", new VillagerReliefRule.Village(1, 1, true, Map.of(), 0, 0, 0, true));
        this.store.reliefSetOut("village-b", 0L);
        this.world.time(24_000L);
        final List<String> logged = this.logging(() -> this.pass(24_001L, this.merchant, this.hungry, other));
        assertTrue(logged.stream().anyMatch(line -> line.startsWith("Trader Resident4 of village-a sets out for village-c (3008 blocks")),
            logged.toString());
        assertTrue(logged.stream().anyMatch(line -> line.startsWith("No village can supply village-b now (in need;")
            && line.endsWith("but its trader is away.")), logged.toString());
        assertEquals(OptionalLong.of(24_000L), this.store.reliefSetOut("village-c"), "kept for the next look and a restart");
        assertEquals(OptionalLong.of(0L), this.store.reliefSetOut("village-b"));
    }

    @Test
    void aSupplierSendsOneReliefADayOfGameTimeWhoeverWouldGo() throws IOException {
        // Hollowmead's case: its trader is home again the same evening, and it sent relief 100 ticks of game time ago.
        this.store.reliefSentFrom("village-a", 23_900L);
        this.world.time(24_000L);
        final List<String> logged = this.logging(() -> this.pass(24_001L, this.merchant, this.hungry));
        assertTrue(this.traders.activeActorIds().isEmpty(), logged.toString());
        assertTrue(logged.stream().anyMatch(line -> line.startsWith("No village can supply village-b now")
            && line.endsWith("but it sent relief within the day.")), logged.toString());

        // A day of game time later it may send again.
        this.world.time(23_900L + VillagerTraderRelief.RELIEF_GAP_TICKS);
        this.pass(48_001L, this.merchant, this.hungry);
        assertEquals(Set.of(this.merchant.actorId()), this.traders.activeActorIds());
        assertEquals(java.util.OptionalLong.of(23_900L + VillagerTraderRelief.RELIEF_GAP_TICKS), this.store.reliefSentFrom("village-a"));
    }

    @Test
    void aSupplierWaitingForTheHourToServeOneVillageIsNotTakenByALaterOne() throws IOException {
        // village-c, never served, is 1,000 blocks off: at dawn the road would not bring it there by 9,000, so the merchant
        // waits for its hour. village-b, served before, could be reached by day, but the merchant is kept for village-c.
        final VillagerResidentView other = this.resident(-1_000, "shepherd", "village-c", -992.0D);
        this.facts.put("village-c", new VillagerReliefRule.Village(1, 1, true, Map.of(), 0, 0, 0, true));
        this.store.reliefSetOut("village-b", 0L);
        this.world.time(24_000L);
        final List<String> logged = this.logging(() -> this.pass(24_001L, this.merchant, this.hungry, other));
        assertTrue(this.traders.activeActorIds().isEmpty(), logged.toString());
        assertTrue(logged.stream().anyMatch(line -> line.startsWith("No village can supply village-c now (in need; holds none of it; lacks seed, wood, a hoe, saplings, food), asked nearest first: "
            + "village-a (1000 blocks): has ") && line.endsWith("but it waits for the hour that brings it there by day.")), logged.toString());
        assertTrue(logged.stream().anyMatch(line -> line.startsWith("No village can supply village-b now (in need; holds none of it; lacks seed, wood, a hoe, saplings, food), asked nearest first: "
            + "village-a (2992 blocks): waits to serve village-c first; village-c (3992 blocks): keeps what it has")), logged.toString());
    }

    private List<String> logging(final Runnable work) {
        final List<String> logged = new ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                logged.add(record.getMessage());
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
            work.run();
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
        return logged;
    }

    private void pass(final long tick, final VillagerResidentView... views) {
        this.engagements.expire(tick);
        this.traders.tick(tick, VillagerResidentViews.capture(tick, views), Set.of(), Set.of(), Set.of(), Set.of());
    }

    private VillagerResidentView at(final VillagerResidentView view, final double x) {
        return new VillagerResidentView(view.resident(), view.snapshot(), view.world(), this.world.location(x, 64.0D, 0.5D),
            view.phase(), view.onDuty(), view.villageKey(), view.villageCenter());
    }

    private VillagerResidentView resident(final int bedX, final String profession, final String village, final double centerX) {
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(this.world.worldId(), bedX, 64, 0, profession, "male");
        final VillagerResident resident = new VillagerResident(owner, UUID.randomUUID(), "Resident" + bedX, VillagerScheduleKind.STANDARD, 0L);
        this.identities.put(owner.actorId(), resident.identityId());
        this.core.inventory.carry(owner.actorId(), "minecraft:bread", 0);
        return new VillagerResidentView(
            resident, VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(),
                VillagerCoreApiFixture.position(bedX + 0.5D, 64.0D, 0.5D), true, UUID.randomUUID()),
            this.world.world(), this.world.location(bedX + 0.5D, 64.0D, 0.5D), VillagerDailyPhase.ACTIVE, false, village,
            this.world.location(centerX, 64.0D, 0.0D)
        );
    }
}
