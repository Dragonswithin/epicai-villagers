package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.mining.VillagerMineBlocks;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Says which resident of a village goes on its mountain iron trip ({@link VillagerMountainIron};
 * "Mountain first, y16 fallback") and reads what a miner carries for the trip: its pickaxe, and what it mined.
 *
 * <p>The miner is the quarry's: a resident by role {@code miner}, or the quarry's stand-in where the village has none
 * ({@link VillagerQuarry#standInMiner}); of several, the one with the smallest actor id, as at the quarry. It goes only
 * awake, off duty, seen, free of every other owner, not about to eat, and with Core's block breaking and item pickup on
 * ({@link #free}). It digs iron ore only with a pickaxe of stone or better ({@link VillagerIronBranch#IRON_TIER}): one
 * without is held back with a need for one ({@link #equipped}, {@link #wishes}), as the y 16 branch asks it
 * ({@link VillagerIronBranch#PICKAXE_WAIT}), until its village wants iron no more. Reads Core's inventory and capability
 * services only; the need is memory only. Server-thread only.</p>
 */
final class VillagerMountainMiners {
    private final InventoryService inventory;
    private final CapabilityService capabilities;
    /** Miners held back from a trip for want of a pickaxe of stone or better. */
    private final Set<ActorId> belowTier = new HashSet<>();

    VillagerMountainMiners(final InventoryService inventory, final CapabilityService capabilities) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
    }

    /**
     * The village's miner, if it is free to set out now.
     *
     * @param villageKey the village
     * @param capture the pass's capture
     * @param busy residents another owner drives
     * @param mustEat whether a resident starves or is at the hunger edge
     * @return the miner, or empty
     */
    Optional<VillagerResidentView> free(final String villageKey, final VillagerResidentCapture capture, final Set<ActorId> busy,
        final Predicate<ActorId> mustEat) {
        return capture.residents().stream()
            .filter(view -> villageKey.equals(view.villageKey())
                && ("miner".equals(view.professionId()) || VillagerQuarry.standInMiner(view, capture)))
            .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null)
            .filter(view -> !busy.contains(view.actorId()) && !mustEat.test(view.actorId()) && this.available(view.actorId()))
            .min(Comparator.comparing(view -> view.actorId().toString()));
    }

    /**
     * Whether a miner carries a pickaxe of stone or better; one that does not needs one from now on.
     *
     * @param miner the miner
     * @return true when it may set out
     */
    boolean equipped(final ActorId miner) {
        if (VillagerMineBlocks.pickaxeTier(this.carried(miner)) < VillagerIronBranch.IRON_TIER) {
            this.belowTier.add(miner);
            return false;
        }
        this.belowTier.remove(miner);
        return true;
    }

    /**
     * Drops the pickaxe needs of a village's residents, once it wants iron no more.
     *
     * @param villageKey the village
     * @param capture the pass's capture
     */
    void notWanted(final String villageKey, final VillagerResidentCapture capture) {
        capture.residents().stream().filter(view -> villageKey.equals(view.villageKey())).forEach(view -> this.belowTier.remove(view.actorId()));
    }

    /**
     * Reports a miner's need for a pickaxe of stone or better while a trip waits on one.
     *
     * @param actorId a resident
     * @return the need, else empty
     */
    List<VillagerWish> wishes(final ActorId actorId) {
        return !this.belowTier.contains(actorId) ? List.of() : List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL,
            ai.epic.villagers.role.VillagerWorkTool.PICKAXE.family().stream()
                .filter(item -> VillagerMineBlocks.pickaxeTier(Map.of(item, 1)) >= VillagerIronBranch.IRON_TIER).toList(),
            1, 0, "a miner needs a pickaxe of stone or better to dig for iron"));
    }

    /** @return how many items a miner carries of what mining yields ({@link VillagerMineBlocks#drops}) */
    int mined(final ActorId actorId) {
        return this.carried(actorId).entrySet().stream().filter(entry -> VillagerMineBlocks.drops().contains(entry.getKey()))
            .mapToInt(Map.Entry::getValue).sum();
    }

    /** @return what a miner carries of what mining yields, for a log line */
    String summary(final ActorId actorId) {
        final String mined = this.carried(actorId).entrySet().stream()
            .filter(entry -> VillagerMineBlocks.drops().contains(entry.getKey()) && entry.getValue() > 0)
            .sorted(Map.Entry.comparingByKey(Comparator.comparing(ItemKey::value)))
            .map(entry -> entry.getKey().value() + " x" + entry.getValue()).reduce((first, second) -> first + ", " + second).orElse("");
        return mined.isEmpty() ? "nothing it mined" : mined;
    }

    /** Forgets every need. */
    void clear() {
        this.belowTier.clear();
    }

    private boolean available(final ActorId actorId) {
        return List.of(ActorCapability.BLOCK_BREAKING, ActorCapability.ITEM_PICKUP).stream()
            .allMatch(capability -> this.capabilities.availability(actorId, capability).value()
                .map(CapabilityAvailability::available).orElse(false));
    }

    private Map<ItemKey, Integer> carried(final ActorId actorId) {
        return this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of());
    }
}
