package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGuardGear}: an awake guard on duty at night takes a carried torch
 * into its off hand in place of a shield, and takes the shield back up at dawn; a guard without a
 * light, a civilian, a guard off duty, a guard fighting, and a guard with another off-hand item are
 * left alone; checks run only every {@link VillagerGuardGear#CHECK_PERIOD_TICKS}; and a guard puts
 * on the best armour it carries in each slot, replacing a worse piece.
 */
final class VillagerGuardGearTest {
    private static final ItemKey TORCH = new ItemKey("minecraft:torch");

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final AtomicBoolean night = new AtomicBoolean(true);
    private final VillagerGuardGear gear = new VillagerGuardGear(
        this.core.inventory, ignored -> this.night.get(), Logger.getAnonymousLogger()
    );

    @Test
    void takesTheTorchAtNightInPlaceOfTheShieldAndPutsItAwayAtDawn() {
        final VillagerResidentView guard = this.guard(10, true);
        this.core.inventory.carry(guard.actorId(), "minecraft:torch", 2);
        this.core.inventory.carry(guard.actorId(), "minecraft:shield", 1);
        this.core.inventory.offHand.put(guard.actorId(), new ItemKey("minecraft:shield"));

        this.gear.tick(1L, VillagerResidentViews.capture(1L, guard), Set.of());
        assertEquals(TORCH, this.core.inventory.offHand.get(guard.actorId()));

        this.gear.tick(2L, VillagerResidentViews.capture(2L, guard), Set.of());
        assertEquals(1, this.core.inventory.equips.size(), "checks wait for the period");

        this.night.set(false);
        this.gear.tick(1L + VillagerGuardGear.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(3L, guard), Set.of());
        assertEquals(new ItemKey("minecraft:shield"), this.core.inventory.offHand.get(guard.actorId()), "the shield back up by day");
    }

    @Test
    void putsTheLightAwayAtDawnWithNoShieldToTakeUp() {
        final VillagerResidentView guard = this.guard(10, true);
        this.core.inventory.carry(guard.actorId(), "minecraft:torch", 2);
        this.gear.tick(1L, VillagerResidentViews.capture(1L, guard), Set.of());
        this.night.set(false);
        this.gear.tick(1L + VillagerGuardGear.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(2L, guard), Set.of());
        assertFalse(this.core.inventory.offHand.containsKey(guard.actorId()));
        assertEquals(Optional.empty(), this.core.inventory.equips.getLast());
    }

    @Test
    void wearsTheBestArmourItCarries() {
        final VillagerResidentView guard = this.guard(10, true);
        this.core.inventory.carry(guard.actorId(), "minecraft:leather_helmet", 1);
        this.core.inventory.carry(guard.actorId(), "minecraft:leather_boots", 1);
        this.gear.tick(1L, VillagerResidentViews.capture(1L, guard), Set.of());
        assertEquals(Map.of(EquipmentSlot.HEAD, new ItemKey("minecraft:leather_helmet"),
            EquipmentSlot.FEET, new ItemKey("minecraft:leather_boots")), this.core.inventory.worn.get(guard.actorId()));

        this.core.inventory.carry(guard.actorId(), "minecraft:copper_helmet", 1);
        this.gear.tick(1L + VillagerGuardGear.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(2L, guard), Set.of());
        assertEquals(new ItemKey("minecraft:copper_helmet"), this.core.inventory.worn.get(guard.actorId()).get(EquipmentSlot.HEAD));

        this.core.inventory.carry(guard.actorId(), "minecraft:iron_helmet", 1);
        this.gear.tick(1L + 2L * VillagerGuardGear.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(3L, guard), Set.of());
        assertEquals(new ItemKey("minecraft:iron_helmet"), this.core.inventory.worn.get(guard.actorId()).get(EquipmentSlot.HEAD));
        this.gear.tick(1L + 3L * VillagerGuardGear.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(4L, guard), Set.of());
        assertEquals(new ItemKey("minecraft:iron_helmet"), this.core.inventory.worn.get(guard.actorId()).get(EquipmentSlot.HEAD),
            "earlier armour remains in storage");
    }

    @Test
    void leavesGuardsWithoutALightOffDutyFightingOrHoldingSomethingElseAlone() {
        final VillagerResidentView empty = this.guard(10, true);
        final VillagerResidentView offDuty = this.guard(12, false);
        this.core.inventory.carry(offDuty.actorId(), "minecraft:torch", 1);
        final VillagerResidentView fighting = this.guard(14, true);
        this.core.inventory.carry(fighting.actorId(), "minecraft:torch", 1);
        final VillagerResidentView totem = this.guard(16, true);
        this.core.inventory.carry(totem.actorId(), "minecraft:torch", 1);
        this.core.inventory.carry(totem.actorId(), "minecraft:totem_of_undying", 1);
        this.core.inventory.offHand.put(totem.actorId(), new ItemKey("minecraft:totem_of_undying"));
        final VillagerResidentView farmer = VillagerResidentViews.view(
            this.world, 18, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.inventory.carry(farmer.actorId(), "minecraft:torch", 1);

        this.gear.tick(1L, VillagerResidentViews.capture(1L, empty, offDuty, fighting, totem, farmer), Set.of(fighting.actorId()));

        assertTrue(this.core.inventory.equips.isEmpty());
    }

    private VillagerResidentView guard(final int bedX, final boolean onDuty) {
        return VillagerResidentViews.view(
            this.world, bedX, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, onDuty
        );
    }
}
