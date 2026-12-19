package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.economy.VillagerTradeValuesFixture;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises the real swap event, player-selected exact quantities and the resident's conditional stock disclosure. */
final class VillagerTradeSelectionTest {
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey RABBIT = new ItemKey("minecraft:rabbit");
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");

    @Test void exactTwoLineBillKeepsBothCountsAndRejectsOverlappingGoods() {
        var selection = new VillagerTradeSelection();
        assertTrue(selection.trade().isEmpty());
        assertTrue(selection.select(VillagerTradeSelection.Part.FIRST_PAYMENT, BREAD, 64));
        selection.adjust(7);
        assertTrue(selection.select(VillagerTradeSelection.Part.SECOND_PAYMENT, EMERALD, 64));
        selection.adjust(1);
        assertFalse(selection.select(VillagerTradeSelection.Part.OUTPUT, EMERALD, 1));
        assertTrue(selection.select(VillagerTradeSelection.Part.OUTPUT, RABBIT, 3));
        selection.adjust(Integer.MAX_VALUE);
        var trade = selection.trade().orElseThrow();
        assertEquals(List.of(new ExchangeLine(BREAD, 8), new ExchangeLine(EMERALD, 2)), trade.playerGives());
        assertEquals(List.of(new ExchangeLine(RABBIT, 3)), trade.residentGives());
        selection.edit(VillagerTradeSelection.Part.SECOND_PAYMENT);
        selection.clear();
        assertEquals(List.of(new ExchangeLine(BREAD, 8)), selection.trade().orElseThrow().playerGives());
        selection.edit(VillagerTradeSelection.Part.OUTPUT);
        selection.adjust(Integer.MIN_VALUE);
        assertEquals(List.of(new ExchangeLine(RABBIT, 1)), selection.trade().orElseThrow().residentGives());
    }

    @Test void hungryResidentOffersSpareRabbitForSelectedBreadAndKeepsItsFoodFloor() {
        var valuation = VillagerTradeValuesFixture.valuation(Map.of(RABBIT, 32.0D, BREAD, 32.0D, EMERALD, 64.0D), Map.of());
        var appraiser = new VillagerTradeAppraiser(() -> Optional.of(valuation));
        var actor = ActorId.random();
        var character = UUID.randomUUID();
        var hungry = new VillagerTradeAppraiser.Trader("miner", Map.of(RABBIT, 3), 2, 0.5)
            .hungry(VillagerTradeAppraiser.Hunger.PAYS_FOR_FOOD);
        var prices = appraiser.prices(actor, character, EMERALD, hungry).orElseThrow();
        assertTrue(prices.sells().isEmpty());
        assertTrue(VillagerTradeSelection.stock(hungry, prices, List.of(), appraiser).isEmpty());
        assertTrue(VillagerTradeSelection.stock(hungry, prices, List.of(new ExchangeLine(EMERALD, 1)), appraiser).isEmpty());
        var bread = List.of(new ExchangeLine(BREAD, 1));
        assertEquals(List.of(new VillagerTradeSelection.Stock(RABBIT, 1, Optional.empty())),
            VillagerTradeSelection.stock(hungry, prices, bread, appraiser));
        var depleted = new VillagerTradeAppraiser.Trader("miner", Map.of(RABBIT, 2), 2, 0.5)
            .hungry(VillagerTradeAppraiser.Hunger.PAYS_FOR_FOOD);
        assertTrue(VillagerTradeSelection.stock(depleted, appraiser.prices(actor, character, EMERALD, depleted).orElseThrow(),
            bread, appraiser).isEmpty());
    }

    @Test void swapEventOpensOnlyForTheVisibleOriginalResidentWithoutMinds() {
        var world = new VillagerWorldFixture();
        var body = UUID.randomUUID();
        var resident = new VillagerResidentProfile(UUID.randomUUID(), "Zoe", ActorId.random(),
            new OwnerKey("epicai-villagers", "fixture"), "world:1:64:1", "miner", "Miner", "female",
            VillagerScheduleKind.STANDARD, "village", 0L);
        var aimed = new AtomicReference<Entity>();
        var visible = new java.util.concurrent.atomic.AtomicBoolean(true);
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getTargetEntity" -> { assertEquals(5, args[0]); assertEquals(false, args[1]); yield aimed.get(); }
                case "canSee" -> visible.get();
                case "getLocation" -> world.location(0, 64, 0);
                default -> throw new AssertionError(method.getName());
            });
        Function<UUID, Optional<VillagerResidentProfile>> directory = id -> Optional.of(resident).filter(row -> id.equals(body));
        var opens = new AtomicInteger();
        VillagerTradeGesture.Picker picker = (who, id, row) -> {
            assertSame(player, who);
            assertEquals(body, id);
            assertSame(resident, row);
            opens.incrementAndGet();
        };
        var event = new PlayerSwapHandItemsEvent(player, null, null);
        VillagerTradeGesture.route(event, directory, picker);
        assertFalse(event.isCancelled());
        aimed.set(target(world, UUID.randomUUID(), 2));
        VillagerTradeGesture.route(event, directory, picker);
        assertFalse(event.isCancelled());
        aimed.set(target(world, body, 5));
        VillagerTradeGesture.route(event, directory, picker);
        assertFalse(event.isCancelled());
        aimed.set(target(world, body, 2));
        visible.set(false);
        VillagerTradeGesture.route(event, directory, picker);
        assertFalse(event.isCancelled());
        assertEquals(0, opens.get());
        visible.set(true);
        VillagerTradeGesture.route(event, directory, picker);
        assertTrue(event.isCancelled());
        assertEquals(1, opens.get());
        VillagerTradeGesture.route(event, directory, picker);
        assertEquals(1, opens.get());
    }

    private static Entity target(VillagerWorldFixture world, UUID body, int distance) {
        return (Entity) Proxy.newProxyInstance(Entity.class.getClassLoader(), new Class<?>[]{Entity.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getUniqueId" -> body;
                case "isValid" -> true;
                case "getLocation" -> world.location(distance, 64, 0);
                default -> throw new AssertionError(method.getName());
            });
    }
}
