package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/** The full offered job/cargo/price/target survives; goods/gifts gain no fake chat path. */
final class VillagerPlayerWorkTermsTest {
    private static final ExchangeLine PAY=new ExchangeLine(new ItemKey("minecraft:emerald"),2);
    private static final ExchangeLine CARGO=new ExchangeLine(new ItemKey("minecraft:cobblestone"),16);
    private final WorldPosition target=new WorldPosition(UUID.randomUUID(),"minecraft:overworld",10.5,64,5.5,0,0);
    private VillagerResidentRequest request(VillagerRequestAction action){return new VillagerResidentRequest(new PluginKey("epicai-minds"),
        ActorId.random(),UUID.randomUUID(),UUID.randomUUID(),action,action instanceof VillagerRequestAction.Hire?1200:400);}

    @Test void exactSupportedCommissionedJobsRoundTripTheirWholeTerms()throws Exception {
        final List<VillagerRequestAction> actions=List.of(new VillagerRequestAction.Take(List.of(PAY)),
            new VillagerRequestAction.Hire(VillagerHireWork.PORTER,List.of(CARGO),List.of(PAY)),
            new VillagerRequestAction.CraftToOrder(new ExchangeLine(new ItemKey("minecraft:bucket"),1),List.of(PAY)),
            new VillagerRequestAction.Plant(new ItemKey("minecraft:oak_sapling"),List.of(PAY)),
            new VillagerRequestAction.Place(new ExchangeLine(new ItemKey("minecraft:torch"),1)));
        for(var action:actions) {
            final var work=new VillagerPlayerWorkTerms.Work(request(action),action instanceof VillagerRequestAction.Plant
                ||action instanceof VillagerRequestAction.Place?List.of(target):List.of());
            assertEquals(work,VillagerPlayerWorkTerms.decode(VillagerPlayerWorkTerms.encode(work)));
        }
    }

    @Test void priceCargoAndTargetChangesChangeTheOriginalTerms()throws Exception {
        final var original=request(new VillagerRequestAction.Hire(VillagerHireWork.PORTER,List.of(CARGO),List.of(PAY)));
        final var changed=new VillagerResidentRequest(original.holder(),original.actorId(),original.identityId(),original.playerId(),
            new VillagerRequestAction.Hire(VillagerHireWork.PORTER,List.of(new ExchangeLine(CARGO.item(),15)),List.of(PAY)),1200);
        assertNotEquals(VillagerPlayerWorkTerms.encode(new VillagerPlayerWorkTerms.Work(original,List.of())),
            VillagerPlayerWorkTerms.encode(new VillagerPlayerWorkTerms.Work(changed,List.of())));
        final var planting=request(new VillagerRequestAction.Plant(new ItemKey("minecraft:oak_sapling"),List.of(PAY)));
        assertNotEquals(VillagerPlayerWorkTerms.encode(new VillagerPlayerWorkTerms.Work(planting,List.of(target))),
            VillagerPlayerWorkTerms.encode(new VillagerPlayerWorkTerms.Work(planting,List.of(new WorldPosition(target.worldId(),target.worldKey(),11.5,64,5.5,0,0)))));
    }

    @Test void missingTargetsAndMerchantTradesCannotBeSmuggledIntoChatApproval() {
        assertThrows(IllegalArgumentException.class,()->new VillagerPlayerWorkTerms.Work(request(new VillagerRequestAction.Plant(
            new ItemKey("minecraft:oak_sapling"),List.of(PAY))),List.of()));
        assertThrows(IllegalArgumentException.class,()->new VillagerPlayerWorkTerms.Work(request(new VillagerRequestAction.Trade(List.of(CARGO),List.of(PAY))),List.of()));
        assertThrows(IllegalArgumentException.class,()->new VillagerPlayerWorkTerms.Work(request(new VillagerRequestAction.SellFromStore(List.of(CARGO),List.of(PAY))),List.of()));
        assertThrows(java.io.IOException.class,()->VillagerPlayerWorkTerms.decode("not an owner payload"));
    }
    @Test void originalWorldAndFullRequestIdentityBindTheApprovalIntent()throws Exception {
        final var req=request(new VillagerRequestAction.Plant(new ItemKey("minecraft:oak_sapling"),List.of(PAY)));
        final var work=new VillagerPlayerWorkTerms.Work(req,List.of(target));final UUID body=UUID.randomUUID();
        final var offer=VillagerPlayerWorkTerms.bind(UUID.randomUUID(),work,body,target.worldId(),target.worldKey(),java.time.Instant.now());
        assertEquals(req.actorId(),offer.actor());assertEquals(req.identityId(),offer.character());assertEquals(req.playerId(),offer.player());
        assertEquals(body,offer.body());assertEquals(work,VillagerPlayerWorkTerms.decode(offer.exactTerms()));
        assertThrows(java.io.IOException.class,()->VillagerPlayerWorkTerms.bind(UUID.randomUUID(),work,body,UUID.randomUUID(),
            target.worldKey(),java.time.Instant.now()));
    }

}
