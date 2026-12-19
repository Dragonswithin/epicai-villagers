package ai.epic.villagers.runtime;

import ai.epic.villagers.*;
import ai.epic.villagers.api.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class VillagerCarriedBoatMaterialsTest {
    final VillagerCoreApiFixture raw=new VillagerCoreApiFixture(),usable=new VillagerCoreApiFixture();
    final VillagerResidentView view=VillagerResidentViews.view(new VillagerWorldFixture(),10,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final boolean[] ledger={true};
    final VillagerCarriedBoatMaterials materials=new VillagerCarriedBoatMaterials(raw.inventory,usable.inventory,v->ledger[0]);
    @Test void realMatchingInventoryCanAuthorizeButDoesNotSupplyABoat(){
        assertTrue(materials.allowed(view));assertTrue(raw.inventory.counts.isEmpty());
        raw.inventory.carry(view.actorId(),"minecraft:oak_boat",1);usable.inventory.carry(view.actorId(),"minecraft:oak_boat",1);assertTrue(materials.allowed(view));
        assertTrue(raw.inventory.crafts.isEmpty());assertTrue(raw.inventory.transfers.isEmpty());
    }
    @Test void anyHeldGoodsDifferenceDisablesTheNativeAnyBoatItemSelector(){
        raw.inventory.carry(view.actorId(),"minecraft:oak_boat",1);assertFalse(materials.allowed(view));
        usable.inventory.carry(view.actorId(),"minecraft:oak_boat",1);assertTrue(materials.allowed(view));
        raw.inventory.carry(view.actorId(),"minecraft:birch_chest_boat",1);assertFalse(materials.allowed(view));
    }
    @Test void unreadableLedgerOrInventoryNeverMeansNoReservations(){
        ledger[0]=false;assertFalse(materials.allowed(view));ledger[0]=true;
        raw.inventory.unreadable.add(view.actorId());assertFalse(materials.allowed(view));raw.inventory.unreadable.clear();
        usable.inventory.unreadable.add(view.actorId());assertFalse(materials.allowed(view));
    }
    @Test void checkpointOrDetailUncertaintyCannotCertifyWholeUsableInventory(){
        usable.inventory.checkpointSequence(2);assertFalse(materials.allowed(view));usable.inventory.checkpointSequence(1);
        raw.inventory.detailsComplete=false;assertFalse(materials.allowed(view));raw.inventory.detailsComplete=true;
        assertTrue(materials.allowed(view));
    }
}
