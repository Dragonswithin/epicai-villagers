package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemStackSnapshot;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.role.VillagerGuardKit;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Has guards wear the armour and hold the shield and light they carry: a torch in the off hand on
 * duty at night ("guards on duty at night could also have a torch in hand and we
 * can have a light source follow them around when that torch is equiped"), a shield there
 * otherwise, and the best carried piece in each armour slot (guards arm
 * themselves from what their village makes; a crafted bow, shield or armour reaches a guard through
 * {@code VillagerGifts}, so a guard puts it on as a player would).
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS} each captured guard is looked at through Core's inventory.
 * An awake guard on duty (the alert's overlay, so a called-up guard counts) in a world that is
 * {@link #dark dark} and that carries one of {@link VillagerGuardKit#LIGHTS} takes the first it
 * carries into its off hand ({@code inventory().equip}, {@code OFF_HAND}); a shield there goes to
 * storage, and any other off-hand item is left alone. Off duty or by day, a guard holding a light
 * there puts it away, or takes its carried shield up in its place, awake or asleep; a guard with an
 * empty off hand takes up a shield it carries. Each armour slot ({@link #ARMOUR_SLOTS}) takes the
 * best piece the guard carries in storage ({@link #ARMOUR_MATERIALS}, best first) when it wears
 * none there or a worse one. A guard in a reflex episode is skipped: Core raises the shield in a
 * fight by itself and puts the torch back after (API 2.96).
 * Core keeps a light block at a body holding a light item behind its own
 * {@code world-actions.carried-light-enabled} gate; Villagers only chooses what the guard holds and
 * wears, and a guard without a light wishes for one ({@code VillagerNeedsPolicy}). Each change is
 * logged, and a refusal once until that guard's next change succeeds. Server-thread only; equipping
 * moves no body, so the guard stays with whichever owner drives it.</p>
 */
public final class VillagerGuardGear {
    static final long CHECK_PERIOD_TICKS = 40L;
    /** Time of day the light fails, and mobs start to spawn in the open, in ticks of the day. */
    static final long DUSK_TICK = 12_500L;
    /** Time of day the sun is up again, in ticks of the day. */
    static final long DAWN_TICK = 23_500L;
    private static final ItemKey SHIELD = new ItemKey("minecraft:shield");
    /** Armour slots and the item-name suffix worn in each. */
    static final Map<EquipmentSlot, String> ARMOUR_SLOTS = Map.of(
        EquipmentSlot.HEAD, "_helmet", EquipmentSlot.CHEST, "_chestplate",
        EquipmentSlot.LEGS, "_leggings", EquipmentSlot.FEET, "_boots"
    );
    /** Armour materials, best first. */
    static final List<String> ARMOUR_MATERIALS = List.of("netherite", "diamond", "iron", "chainmail", "golden", "copper", "leather");

    private final InventoryService inventory;
    private final Predicate<World> dark;
    private final Logger logger;
    private final Set<ActorId> refused = new java.util.HashSet<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner.
     *
     * @param inventory Core inventory, to read and change a guard's off hand
     * @param dark whether it is night in a world; production passes {@link #dark}
     * @param logger plugin logger
     */
    public VillagerGuardGear(final InventoryService inventory, final Predicate<World> dark, final Logger logger) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.dark = Objects.requireNonNull(dark, "dark");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Reports whether a world is between {@link #DUSK_TICK} and {@link #DAWN_TICK}.
     *
     * @param world a loaded world
     * @return true at night
     */
    public static boolean dark(final World world) {
        final long time = Math.floorMod(world.getTime(), 24_000L);
        return time >= DUSK_TICK && time < DAWN_TICK;
    }

    /**
     * Takes up or puts away guards' lights and shields, and puts their armour on, once a check is due.
     *
     * @param currentTick server tick
     * @param capture the alert's overlay of the capture
     * @param reflexing residents in a reflex episode, whose off hand Core manages
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> reflexing) {
        if (!capture.complete() || currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        for (VillagerResidentView view : capture.residents()) {
            if (!VillagerRolePolicyCatalog.isGuardRole(view.professionId()) || reflexing.contains(view.actorId())) {
                continue;
            }
            final Optional<InventorySnapshot> snapshot = this.inventory.snapshot(view.actorId()).value();
            if (snapshot.isEmpty()) {
                continue;
            }
            final Optional<ItemKey> offHand = Optional.ofNullable(snapshot.orElseThrow().equipment().get(EquipmentSlot.OFF_HAND))
                .map(ItemStackSnapshot::key);
            final Map<ItemKey, Integer> carried = snapshot.orElseThrow().aggregateCounts();
            this.dress(view, snapshot.orElseThrow(), carried);
            final boolean holdsLight = offHand.filter(VillagerGuardKit.LIGHTS::contains).isPresent();
            final Optional<ItemKey> shield = carried.getOrDefault(SHIELD, 0) > 0 ? Optional.of(SHIELD) : Optional.empty();
            final boolean night = view.phase() == VillagerDailyPhase.ACTIVE && view.onDuty() && this.dark.test(view.world());
            if (night && !holdsLight && offHand.filter(item -> !item.equals(SHIELD)).isEmpty()) {
                VillagerGuardKit.LIGHTS.stream()
                    .filter(light -> snapshot.orElseThrow().aggregateCounts().getOrDefault(light, 0) > 0)
                    .findFirst()
                    .ifPresent(light -> this.equip(
                        view, EquipmentSlot.OFF_HAND, Optional.of(light), "takes " + light.value() + " in hand"));
            } else if (!night && holdsLight) {
                this.equip(view, EquipmentSlot.OFF_HAND, shield,
                    shield.isPresent() ? "puts its light away for its shield" : "puts its light away");
            } else if (!night && offHand.isEmpty() && shield.isPresent()) {
                this.equip(view, EquipmentSlot.OFF_HAND, shield, "takes its shield up");
            }
        }
    }

    /** Forgets the check schedule; what guards hold stays. */
    public void stop() {
        this.refused.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /** Puts on, in each armour slot, the best piece carried in storage that beats what is worn there. */
    private void dress(final VillagerResidentView view, final InventorySnapshot snapshot, final Map<ItemKey, Integer> carried) {
        for (Map.Entry<EquipmentSlot, String> slot : ARMOUR_SLOTS.entrySet()) {
            final Optional<ItemKey> worn = Optional.ofNullable(snapshot.equipment().get(slot.getKey())).map(ItemStackSnapshot::key);
            final int wornRank = worn.map(item -> rank(item, slot.getValue())).orElse(ARMOUR_MATERIALS.size());
            for (int index = 0; index < wornRank; index++) {
                final ItemKey piece = new ItemKey("minecraft:" + ARMOUR_MATERIALS.get(index) + slot.getValue());
                if (carried.getOrDefault(piece, 0) - (worn.filter(piece::equals).isPresent() ? 1 : 0) > 0) {
                    this.equip(view, slot.getKey(), Optional.of(piece), "puts on " + piece.value());
                    break;
                }
            }
        }
    }

    /** @return a worn piece's place in {@link #ARMOUR_MATERIALS}, or just before the end for anything else worn there */
    private static int rank(final ItemKey item, final String suffix) {
        for (int index = 0; index < ARMOUR_MATERIALS.size(); index++) {
            if (item.value().equals("minecraft:" + ARMOUR_MATERIALS.get(index) + suffix)) {
                return index;
            }
        }
        // A carved pumpkin or a head: any real armour beats it.
        return ARMOUR_MATERIALS.size();
    }

    private void equip(final VillagerResidentView view, final EquipmentSlot slot, final Optional<ItemKey> item, final String what) {
        final ApiResult<InventorySnapshot> result = this.inventory.equip(
            VillagerOwnership.PLUGIN_KEY, view.actorId(), slot, item
        );
        final String who = "Guard " + view.resident().identityName() + " " + what;
        if (result.value().isPresent()) {
            this.refused.remove(view.actorId());
            this.logger.info(who + ".");
        } else if (this.refused.add(view.actorId())) {
            this.logger.info(who + " refused: " + result.code() + ".");
        }
    }
}
