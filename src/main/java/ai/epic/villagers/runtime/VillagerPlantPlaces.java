package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerRequestService;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Function;
import org.bukkit.World;

/**
 * Where a resident plants for a player (Villagers API 3.7): the block the player looks at when a planting is quoted,
 * remembered for that player and resident for {@link VillagerRequestService#MAX_REMEMBERED_TARGET_TICKS} (minds-opus, 2026-11-15:
 * by the time the player right-clicks the resident to agree, and at submit, it looks at the resident, not the soil).
 *
 * <p>{@link #quoted} reads the player's look through Paper ({@link #pointed}), judges it by {@link VillagerPlantRule} and
 * remembers a suitable place; {@link #remembered} gives a submission that place while it is fresh, read again where it
 * stands ({@link BlockAt}) so a block changed since is judged as it is now, and nothing once it is stale
 * ({@code no_place}). The columns the village keeps clear are {@link VillagerKeepClear#ofGardens}'. Memory only.
 * Server-thread only.</p>
 */
final class VillagerPlantPlaces {
    /** Reads a block and the one above it where its chunk is loaded. */
    @FunctionalInterface
    interface BlockAt {
        Optional<VillagerPlantRule.Pointed> at(World world, int x, int y, int z);
    }

    private record Remembered(VillagerPlantRule.Pointed place, long tick) {
    }

    private Function<UUID, Optional<VillagerPlantRule.Pointed>> pointed = id -> Optional.empty();
    private BlockAt blockAt = (world, x, y, z) -> Optional.empty();
    private Function<String, BiPredicate<Integer, Integer>> keptClear = village -> (x, z) -> false;
    private final Map<String, Remembered> remembered = new HashMap<>();

    /**
     * @param pointed the block an online player looks at within {@link VillagerPlantRule#POINT_REACH_BLOCKS}
     * @param blockAt a block and the one above it where its chunk is loaded
     */
    void reads(final Function<UUID, Optional<VillagerPlantRule.Pointed>> pointed, final BlockAt blockAt) {
        this.pointed = Objects.requireNonNull(pointed, "pointed");
        this.blockAt = Objects.requireNonNull(blockAt, "blockAt");
    }

    /** @param keptClear the columns a village keeps clear of gardens */
    void keptClear(final Function<String, BiPredicate<Integer, Integer>> keptClear) {
        this.keptClear = Objects.requireNonNull(keptClear, "keptClear");
    }

    /**
     * Judges the block the player looks at now for a planting, and remembers it when it is suitable.
     *
     * @param view the resident
     * @param playerId the player
     * @param item the sapling or seed
     * @param currentTick server tick
     * @return the refusal, or empty when it may be planted there
     */
    Optional<VillagerRequestPolicy.Refusal> quoted(final VillagerResidentView view, final UUID playerId, final ItemKey item, final long currentTick) {
        final Optional<VillagerPlantRule.Pointed> looked = this.pointed.apply(playerId);
        final Optional<VillagerRequestPolicy.Refusal> refusal = this.judge(view, item, looked);
        if (refusal.isEmpty()) {
            this.remembered.put(key(view.actorId(), playerId), new Remembered(looked.orElseThrow(), currentTick));
        }
        return refusal;
    }

    /**
     * The place a submission plants at: the one remembered at its quote while fresh, judged again as it stands now.
     *
     * @param view the resident
     * @param playerId the player
     * @param item the sapling or seed
     * @param currentTick server tick
     * @return the place, or the refusal ({@code no_place} with none fresh)
     */
    Place remembered(final VillagerResidentView view, final UUID playerId, final ItemKey item, final long currentTick) {
        final Remembered kept = this.remembered.get(key(view.actorId(), playerId));
        if (kept == null || currentTick - kept.tick() > VillagerRequestService.MAX_REMEMBERED_TARGET_TICKS) {
            return new Place(Optional.empty(), Optional.of(new VillagerRequestPolicy.Refusal(ApiOutcome.NOT_FOUND, VillagerPlantRule.NO_PLACE,
                "No place was shown for this planting in the last minute: ask for a quote while the player looks at the soil.")));
        }
        final Optional<VillagerPlantRule.Pointed> now = this.blockAt.at(view.world(), kept.place().x(), kept.place().y(), kept.place().z());
        final Optional<VillagerRequestPolicy.Refusal> refusal = this.judge(view, item, now);
        return new Place(refusal.isEmpty() ? now : Optional.empty(), refusal);
    }

    /** Forgets the remembered place of a planting submitted. */
    void used(final ActorId actorId, final UUID playerId) {
        this.remembered.remove(key(actorId, playerId));
    }

    private Optional<VillagerRequestPolicy.Refusal> judge(final VillagerResidentView view, final ItemKey item, final Optional<VillagerPlantRule.Pointed> at) {
        return VillagerPlantRule.place(item, at, view.villageCenter().getX(), view.villageCenter().getY(), view.villageCenter().getZ(),
            this.keptClear.apply(view.villageKey()));
    }

    private static String key(final ActorId actorId, final UUID playerId) {
        return actorId + "/" + playerId;
    }

    /**
     * A submission's place.
     *
     * @param place the soil, when it may be planted
     * @param refusal why not, otherwise
     */
    record Place(Optional<VillagerPlantRule.Pointed> place, Optional<VillagerRequestPolicy.Refusal> refusal) {
    }
}
