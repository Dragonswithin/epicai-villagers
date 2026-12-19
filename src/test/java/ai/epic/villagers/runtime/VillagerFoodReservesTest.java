package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.runtime.VillagerObligationStore.Purpose;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerFoodReserves}: a resident's food reserve set in Core when the ledger's food owed to a player
 * changes, food still coming in among it; nothing sent while Core's stored reserve is already right; a stored reserve no
 * row backs, kept by Core across a restart, cleared at the first resync; a new body a park gives set at the next check;
 * a refused send tried again; and at the hunger edge the reserve dropped, with one line naming the player's goods, and
 * set again above it.
 */
final class VillagerFoodReservesTest {
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private final UUID resident = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private ActorId body = ActorId.random();
    private boolean taken = true;
    private boolean edge;
    private final Map<ActorId, Map<ItemKey, Integer>> core = new HashMap<>();
    private final List<Map.Entry<ActorId, Map<ItemKey, Integer>>> sends = new ArrayList<>();
    private final List<String> said = new ArrayList<>();

    private VillagerFoodReserves reserves(final VillagerObligations ledger) {
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(final LogRecord entry) {
                VillagerFoodReservesTest.this.said.add(entry.getMessage());
            }

            @Override public void flush() {
            }

            @Override public void close() {
            }
        });
        return new VillagerFoodReserves(ledger, Set.of(BREAD), () -> Map.of(this.resident, this.body),
            actor -> this.core.getOrDefault(actor, Map.of()),
            (actor, reserve) -> {
                this.sends.add(Map.entry(actor, reserve));
                if (this.taken) {
                    this.core.put(actor, reserve);
                }
                return this.taken;
            }, actor -> this.edge, logger);
    }

    @Test
    void theReserveFollowsTheFoodOwedAndCoresStoredReserve() throws Exception {
        final VillagerObligations ledger = new VillagerObligations(new VillagerObligationStore(null), () -> 0L, Logger.getLogger("test"));
        // A reserve Core kept across a restart that no row backs any more (villagers-review on bede5a2, 2).
        this.core.put(this.body, Map.of(BREAD, 9));
        final VillagerFoodReserves reserves = this.reserves(ledger);
        reserves.tick(0L);
        assertEquals(Map.of(), this.core.get(this.body), "the first resync clears a stored reserve the ledger does not back");

        final ExchangeRequestId in = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(in, VillagerRequestId.random(), this.resident, this.player, List.of(new VillagerObligations.Line(BREAD, 3, Purpose.LOAD)));
        assertEquals(Map.of(BREAD, 3), this.core.get(this.body), "bread still coming in is reserved already (villagers-review, 3)");
        ledger.settled(in, VillagerObligations.Settled.MOVED, identity -> Optional.of(Map.of()));
        final int sent = this.sends.size();
        reserves.tick(VillagerFoodReserves.RESYNC_TICKS);
        assertEquals(sent, this.sends.size(), "nothing is sent while Core's stored reserve is right");

        this.body = ActorId.random();
        reserves.tick(2 * VillagerFoodReserves.RESYNC_TICKS);
        assertEquals(Map.of(BREAD, 3), this.core.get(this.body), "set on the body a park gave");

        this.edge = true;
        reserves.tick(3 * VillagerFoodReserves.RESYNC_TICKS);
        assertEquals(Map.of(), this.core.get(this.body), "dropped at the hunger edge, so the body may eat");
        reserves.tick(4 * VillagerFoodReserves.RESYNC_TICKS);
        assertEquals(1, this.said.stream().filter(line -> line.contains("is at the hunger edge") && line.contains(this.player.toString())
            && line.contains("minecraft:bread")).count(), "one line naming the player's goods: " + this.said);
        assertEquals(Map.of(BREAD, 3), ledger.owedTo(this.resident, Optional.of(this.player)), "the debt stays owed");
        this.edge = false;
        reserves.tick(5 * VillagerFoodReserves.RESYNC_TICKS);
        assertEquals(Map.of(BREAD, 3), this.core.get(this.body), "set again above the edge");

        this.taken = false;
        ledger.forget(this.resident);
        assertEquals(Map.of(BREAD, 3), this.core.get(this.body), "a refused clear leaves Core's reserve as it was");
        this.taken = true;
        reserves.tick(6 * VillagerFoodReserves.RESYNC_TICKS);
        assertEquals(Map.of(), this.core.get(this.body), "and the next check clears it");
        assertTrue(this.said.stream().anyMatch(line -> line.startsWith("Core did not take the food reserve")));
    }
}
