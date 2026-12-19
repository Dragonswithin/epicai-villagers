package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.BiPredicate;

/**
 * When a crafter puts into a chest what it carries for nobody, for {@link VillagerCrafting}, which walks it there as a
 * storing order: a tool, weapon or light it made and could hand to nobody within {@link #HAND_OVER_WAIT_TICKS} ({@link
 * #madeDue}; live 2026-11-13: Hollowmead's farmer worked a field a hundred blocks off without a hoe all day), and one in
 * its pockets it neither made just now nor has a use for ({@link VillagerCraftingRules#idleGear}), after the same wait
 * from when it was first seen there, and once: handed back to it by the storehouse, it is left with it ({@link #idleDue}).
 * An actual idle item asks whether the current order allows storage before starting its wait or claiming it.
 * What the crafter holds for work of its own under way ({@link #kept}: a wall builder's torches) is not idle.
 * {@link #madeReceiver} names whom a carried workpiece was made for, so a hand-over gives a guard's gear to that guard
 * and a chest keeps it for it ({@link VillagerMadeGearShelf}).
 * Memory only. Server-thread only.
 */
final class VillagerIdleGoodsStoring {
    /** How long a crafter carries a made tool, weapon or light for a hand-over before it puts it into a chest. */
    static final long HAND_OVER_WAIT_TICKS = 2_400L;

    /** A carried workpiece, its intended recipient and whether storage has been offered. */
    private record Made(ItemKey item, long tick, ActorId receiver, String village, boolean storageOffered) {
    }

    private final Map<ActorId, List<Made>> made = new HashMap<>();
    /** Each crafter and idle item once sent to a chest, so none is carried there twice. */
    private final Set<String> idleStored = new HashSet<>();
    /** When each crafter's idle item was first seen in its pockets. */
    private final Map<String, Long> idleSince = new HashMap<>();
    private java.util.function.Function<ActorId, Set<ItemKey>> kept = crafter -> Set.of();

    /**
     * @param kept the items a resident holds for its own work under way, never idle: a wall builder's lights (live
     *     2026-11-30 on the test server: four builders handed torches for the wall carried them to a chest as ones they "carry
     *     and have no use for", Bella two minutes after she was given 32, and Faye fetched one back for the wall 100
     *     seconds after storing hers). Nothing by default.
     */
    void kept(final java.util.function.Function<ActorId, Set<ItemKey>> kept) {
        this.kept = java.util.Objects.requireNonNull(kept, "kept");
    }

    /** Notes what a crafter just made to be handed over. */
    void made(final ActorId crafter, final ItemKey item, final long currentTick,
              final ActorId receiver, final String village) {
        final List<Made> goods = this.made.computeIfAbsent(crafter, ignored -> new ArrayList<>());
        goods.removeIf(work -> work.item().equals(item));
        goods.add(new Made(item, currentTick, receiver, village, false));
    }

    /** Matches a workpiece recorded for this maker and recipient while it awaits handover. */
    boolean madeFor(final ActorId maker, final ActorId receiver, final ItemKey item) {
        return this.made.getOrDefault(maker, List.of()).stream()
            .anyMatch(work -> work.receiver().equals(receiver) && work.item().equals(item));
    }

    /** @return the resident a maker made a workpiece for, while the maker's record of it stands; empty for anything else it carries */
    Optional<ActorId> madeReceiver(final ActorId maker, final ItemKey item) {
        return this.made.getOrDefault(maker, List.of()).stream().filter(work -> work.item().equals(item))
            .map(Made::receiver).findFirst();
    }

    /** @return the weapons and armour a maker's records say it made for a named resident, which are no goods of its own to sell */
    Set<ItemKey> madeGear(final ActorId maker) {
        return this.made.getOrDefault(maker, List.of()).stream().map(Made::item).filter(VillagerMadeGearShelf::gear)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** Whether the original receiver still has an accepted tool in a maker's handover window. */
    boolean pending(final String village, final ActorId receiver, final List<ItemKey> accepted,
                    final BiPredicate<ActorId, ItemKey> carries) {
        return this.made.entrySet().stream().anyMatch(entry -> entry.getValue().stream().anyMatch(work ->
            work.village().equals(village) && work.receiver().equals(receiver)
                && accepted.contains(work.item()) && carries.test(entry.getKey(), work.item())));
    }

    /**
     * @param crafter a crafter with no order
     * @param carried what it carries
     * @param currentTick server tick
     * @return what it made and has waited long enough to hand over, now to be stored; forgotten once it no longer
     *     carries it; an offered storage trip leaves the recipient associated until then
     */
    Optional<ItemKey> madeDue(final ActorId crafter, final Map<ItemKey, Integer> carried, final long currentTick) {
        final List<Made> goods = this.made.get(crafter);
        if (goods == null) {
            return Optional.empty();
        }
        goods.removeIf(work -> carried.getOrDefault(work.item(), 0) < 1);
        final var due = goods.stream().filter(work -> !work.storageOffered()
            && currentTick >= work.tick() + HAND_OVER_WAIT_TICKS).findFirst();
        due.ifPresent(work -> goods.set(goods.indexOf(work),
            new Made(work.item(), work.tick(), work.receiver(), work.village(), true)));
        if (goods.isEmpty()) {
            this.made.remove(crafter);
        }
        return due.map(Made::item);
    }

    /**
     * @param crafter the crafter
     * @param capture the resident capture
     * @param carried what it carries
     * @param currentTick server tick
     * @param mayStore whether the current order allows this item to begin or finish its wait
     * @return an idle item it has carried {@link #HAND_OVER_WAIT_TICKS} and never stored before, other than what it last
     *     made; marked stored
     */
    Optional<ItemKey> idleDue(
        final VillagerResidentView crafter, final VillagerResidentCapture capture, final Map<ItemKey, Integer> carried,
        final long currentTick, final BooleanSupplier mayStore
    ) {
        final List<Made> madeGoods = this.made.getOrDefault(crafter.actorId(), List.of());
        return VillagerCraftingRules.idleGear(crafter, capture, carried)
            .filter(item -> !this.kept.apply(crafter.actorId()).contains(item))
            .filter(item -> madeGoods.stream().noneMatch(work -> work.item().equals(item)))
            .filter(item -> mayStore.getAsBoolean())
            .filter(item -> currentTick >= this.idleSince.computeIfAbsent(crafter.actorId() + "|" + item.value(), key -> currentTick)
                + HAND_OVER_WAIT_TICKS)
            .filter(item -> this.idleStored.add(crafter.actorId() + "|" + item.value()));
    }

    /** Reopens the exact gear offer when Core refuses the original storage target before admission. */
    void retryStorage(final ActorId crafter, final ItemKey item) {
        this.idleStored.remove(crafter + "|" + item.value());
        final List<Made> goods = this.made.get(crafter);
        if (goods != null) {
            goods.replaceAll(work -> work.item().equals(item) && work.storageOffered()
                ? new Made(work.item(), work.tick(), work.receiver(), work.village(), false) : work);
        }
    }

    /** Forgets everything. */
    void clear() {
        this.made.clear();
        this.idleStored.clear();
        this.idleSince.clear();
    }
}
