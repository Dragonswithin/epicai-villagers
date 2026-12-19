package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.FakePaper;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerResidentService;
import ai.epic.villagers.population.VillagerResidentDirectory;
import java.lang.reflect.Proxy;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Entity;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Drives {@link VillagerTradeGesture}'s picker and review screens through the {@link FakePaper}
 * server double, against the real request desk of {@link VillagerResidentRequestsTest}. Core's
 * native merchant is not imitated: the trade service is unsupported here, so these tests stop at
 * the hand-off and assert what the gesture does when the merchant cannot open.
 */
final class VillagerTradeGestureTest {
    private static final int REVIEW = 35;
    private static final int OWN_FIRST_SLOT = 36;
    private final VillagerResidentRequestsTest fixture;
    private final FakePaper paper = new FakePaper().install();
    private final FakePaper.Viewer viewer;
    private final UUID body;
    private final VillagerTradeGesture gesture;

    VillagerTradeGestureTest() throws Exception {
        this.fixture = new VillagerResidentRequestsTest();
        this.fixture.desk.installPlayerWindows(this.fixture.core.api(), () -> true, Optional.empty(), Optional.of(receipt -> { }));
        this.fixture.core.inventory.carry(this.fixture.baker.actorId(), "minecraft:bread", 44);
        this.body = VillagerResidentDirectory.providerEntityId(this.fixture.baker.snapshot()).orElseThrow();
        this.viewer = this.paper.join(this.fixture.player, this.fixture.online.get(this.fixture.player));
        final Location bodyAt = this.fixture.world.location(this.fixture.baker.position().x(),
            this.fixture.baker.position().y(), this.fixture.baker.position().z());
        this.viewer.aimed = (Entity) Proxy.newProxyInstance(Entity.class.getClassLoader(), new Class<?>[]{Entity.class},
            (self, method, arguments) -> switch (method.getName()) {
                case "getUniqueId" -> this.body;
                case "isValid" -> true;
                case "getLocation" -> bodyAt;
                default -> throw new UnsupportedOperationException(method.getName());
            });
        this.fixture.world.entities.put(this.body, this.viewer.aimed);
        final var baker = this.fixture.baker.resident();
        final VillagerResidentProfile profile = new VillagerResidentProfile(baker.identityId(), "Bea", baker.actorId(),
            this.fixture.baker.snapshot().ownerKey(), "bed", "baker", "Baker", "female", ai.epic.villagers.api.VillagerScheduleKind.STANDARD,
            this.fixture.baker.villageKey(), 0L);
        final VillagerResidentService residents = (VillagerResidentService) Proxy.newProxyInstance(
            VillagerResidentService.class.getClassLoader(), new Class<?>[]{VillagerResidentService.class},
            (self, method, arguments) -> {
                if (method.getName().equals("byEntity")) {
                    return this.body.equals(arguments[0]) ? Optional.of(profile) : Optional.empty();
                }
                throw new UnsupportedOperationException(method.getName());
            });
        this.gesture = new VillagerTradeGesture(null, residents, () -> this.fixture.desk);
        this.paper.onClose = this.gesture::closed;
    }

    @AfterEach
    void removeTheFakeServer() {
        this.paper.close();
    }

    private void swap() {
        this.gesture.swap(new PlayerSwapHandItemsEvent(this.viewer.player(), FakePaper.stack(Material.AIR), FakePaper.stack(Material.AIR)));
    }

    private void click(final int rawSlot) {
        this.gesture.click(new InventoryClickEvent(this.viewer.view(), InventoryType.SlotType.CONTAINER, rawSlot,
            ClickType.LEFT, InventoryAction.PICKUP_ALL));
    }

    private boolean residentIsFree() {
        final var other = this.fixture.desk.beginDirectTrade(this.fixture.baker.actorId(), UUID.randomUUID());
        other.ifPresent(this.fixture.desk::endDirectTrade);
        return other.isPresent();
    }

    @Test
    void swappingHandsAtAResidentOpensItsGoodsAndHoldsItForThisPlayer() {
        this.swap();
        assertNotNull(this.viewer.top().getHolder(false), "the picker is the open screen");
        assertEquals("Receive bread", FakePaper.name(this.viewer.top().getItem(0)));
        assertEquals("Review trade", FakePaper.name(this.viewer.top().getItem(REVIEW)));
        assertTrue(!this.residentIsFree(), "nobody else can take the resident during the selection");
        assertEquals(1, this.paper.liveTimers(), "one watch follows the open visits");
    }

    @Test
    void closingThePickerFreesTheResidentAndStopsTheWatch() {
        this.swap();
        this.viewer.closeInventory();
        assertNull(this.viewer.top().getHolder(false));
        assertTrue(this.residentIsFree());
        assertEquals(0, this.paper.liveTimers());
    }

    @Test
    void reviewWithoutASelectionOpensNothingAndKeepsThePicker() {
        this.swap();
        this.click(REVIEW);
        this.paper.runNextTick();
        assertTrue(this.viewer.messages.getLast().startsWith("Select your payment"), this.viewer.messages::toString);
        assertNotNull(this.viewer.top().getHolder(false));
        assertTrue(!this.residentIsFree());
    }

    @Test
    void aReviewedOfferThatCannotOpenANativeMerchantReleasesTheResident() {
        this.swap();
        this.click(0);
        this.viewer.ownItems.put(OWN_FIRST_SLOT, FakePaper.stack(Material.EMERALD));
        this.click(OWN_FIRST_SLOT);
        this.click(REVIEW);
        this.paper.runNextTick();
        assertTrue(this.fixture.core.inventory.transfers.isEmpty(), "selecting and reviewing move no item");
        assertEquals(java.util.List.of("The resident could not open this offer."), this.viewer.messages,
            "the resident accepted the terms and the hand-off to the native merchant failed");
        assertNull(this.viewer.top().getHolder(false), "the picker is gone: " + this.viewer.messages);
        assertTrue(this.residentIsFree(), "a sale that could not open leaves no hold: " + this.viewer.messages);
    }

    @Test
    void anOfferTheResidentDeclinesKeepsThePickerOpenAndTheResidentHeld() {
        this.swap();
        this.click(0);
        this.viewer.ownItems.put(OWN_FIRST_SLOT, FakePaper.stack(Material.DIRT));
        this.click(OWN_FIRST_SLOT);
        this.click(REVIEW);
        this.paper.runNextTick();
        assertTrue(this.viewer.messages.getLast().startsWith("The resident declines this offer."), this.viewer.messages::toString);
        assertNotNull(this.viewer.top().getHolder(false), "the player can change the offer");
        assertTrue(!this.residentIsFree());
        assertTrue(this.fixture.core.inventory.transfers.isEmpty());
    }

    @Test
    void walkingAwayClosesThePickerAndFreesTheResident() {
        this.swap();
        final Location far = this.fixture.world.location(200.0D, 64.0D, 0.5D);
        this.fixture.online.put(this.fixture.player, far);
        this.viewer.location = far;
        this.paper.runTimers();
        assertNull(this.viewer.top().getHolder(false));
        assertTrue(this.residentIsFree());
        assertEquals(java.util.List.of("You and the resident are too far apart to trade."), this.viewer.messages);
    }
}
