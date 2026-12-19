package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.PlayerMerchantWindow;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises original store-chest attribution, variant selection and the exact settled price independently of its excess. */
final class VillagerStoreSaleCargoTest {
    private static final String PLAIN = "1".repeat(64);
    private static final String STYLED = "2".repeat(64);
    private static final String PAYMENT = "3".repeat(64);
    private final UUID world = UUID.randomUUID();
    private final ItemKey item = new ItemKey("minecraft:spruce_log");
    private final ItemKey currency = new ItemKey("minecraft:emerald");
    private final WorldPosition chestA = new WorldPosition(world,"minecraft:overworld",1.5,65.5,1.5,0,0);
    private final WorldPosition chestB = new WorldPosition(world,"minecraft:overworld",3.5,65.5,1.5,0,0);
    private final PlayerMerchantWindow.Offer offer = new PlayerMerchantWindow.Offer(VillagerOwnership.PLUGIN_KEY,
        UUID.randomUUID(),ActorId.random(),UUID.randomUUID(),UUID.randomUUID(),world,"minecraft:overworld",UUID.randomUUID(),
        Instant.now().plusSeconds(60),"Trade with resident",List.of(new ExchangeLine(currency,1)),new ExchangeLine(item,39));
    private final VillagerStoreSaleCargo cargo = new VillagerStoreSaleCargo(offer,List.of(
        new VillagerStoreStock.Fetch(chestA,item,20),new VillagerStoreStock.Fetch(chestB,item,19)));

    @Test
    void onlyCompleteOriginalsWithOneActualComponentCanSupplyTheResult() {
        var first = withdrawal(0,offer.body(),part(3,PLAIN,20));
        var second = withdrawal(1,offer.body(),part(9,PLAIN,19));
        assertEquals(Optional.of(PLAIN),cargo.resultComponent(List.of(first,second)));
        assertTrue(cargo.resultComponent(List.of(first)).isEmpty());
        assertTrue(cargo.resultComponent(List.of(first,first)).isEmpty());
        assertTrue(cargo.resultComponent(List.of(first,withdrawal(1,UUID.randomUUID(),part(9,PLAIN,19)))).isEmpty());
        assertTrue(cargo.resultComponent(List.of(first,withdrawal(1,offer.body(),part(9,PLAIN,18)))).isEmpty());
        assertTrue(cargo.resultComponent(List.of(first,withdrawal(1,offer.body(),part(9,STYLED,19)))).isEmpty());
    }

    @Test
    void partialMixedUnsoldGoodsReturnOnlyToTheirOriginalChestInTheirOriginalComponents() {
        var actual = withdrawal(0,offer.body(),part(3,PLAIN,8),part(4,STYLED,2),part(7,PLAIN,3));
        var refunds = cargo.unsold(0,actual);
        assertEquals(2,refunds.size());
        assertEquals(List.of(11,2),refunds.stream().map(ExactContainerTransfer.Request::amount).toList());
        assertEquals(List.of(Optional.of(PLAIN),Optional.of(STYLED)),refunds.stream()
            .map(ExactContainerTransfer.Request::componentSha256).toList());
        assertTrue(refunds.stream().allMatch(r -> r.container().equals(chestA) && r.direction() == ContainerTransferDirection.DEPOSIT));
        assertNotEquals(refunds.getFirst().key(),refunds.getLast().key());
        assertEquals(refunds,cargo.unsold(0,actual));
        assertThrows(IllegalArgumentException.class,() -> cargo.unsold(1,actual));
    }

    @Test
    void marketProceedsContainOnlyTheSettledNativeCostAndExplicitlyExcludeThePlayersExcess() {
        var withdrawals = List.of(withdrawal(0,offer.body(),part(3,PLAIN,20)),withdrawal(1,offer.body(),part(9,PLAIN,19)));
        UUID take = UUID.randomUUID();
        var sale = new PlayerMerchantWindow.Receipt(offer,PlayerMerchantWindow.State.SETTLED,Optional.of(take),Optional.of(Instant.now()),
            List.of(new PlayerMerchantWindow.Input(0,currency,PAYMENT,8,1,3,4)),Optional.of(PLAIN),Optional.of(UUID.randomUUID()),
            PlayerMerchantWindow.ReturnState.UNCONFIRMED);
        var proceeds = cargo.proceeds(take,withdrawals,sale);
        assertEquals(1,proceeds.size());
        var payment = proceeds.getFirst();
        assertEquals(currency,payment.item());
        assertEquals(1,payment.amount());
        assertEquals(Optional.of(PAYMENT),payment.componentSha256());
        assertEquals(chestA,payment.container());
        assertNotEquals(cargo.withdraw(0).key(),payment.key());
        assertThrows(IllegalArgumentException.class,() -> cargo.proceeds(UUID.randomUUID(),withdrawals,sale));
    }

    private ExactContainerTransfer.Source part(int slot,String component,int amount) {
        return new ExactContainerTransfer.Source(ExactContainerTransfer.Area.CONTAINER,slot,component,amount);
    }

    private ExactContainerTransfer.Receipt withdrawal(int ordinal,UUID body,ExactContainerTransfer.Source... parts) {
        return new ExactContainerTransfer.Receipt(cargo.withdraw(ordinal),new ContainerTransferRequestId(UUID.randomUUID()),body,
            ExactContainerTransfer.State.COMPLETED,List.of(parts),OptionalLong.of(7L),Optional.of(Instant.now()),"complete");
    }
}
