package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerRequestService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Function;
import org.bukkit.World;

/**
 * Where a resident places blocks for a player (Villagers API 3.9): the block the player looked at and the way it faced
 * when a placing was quoted, remembered for that player and resident for {@link VillagerRequestService#MAX_REMEMBERED_TARGET_TICKS},
 * as a planting's place is ({@link VillagerPlantPlaces}): at the consent's right-click the player looks at the resident.
 * {@link #quoted} reads the player's look through Paper and judges it by {@link VillagerPlaceRule}; {@link #remembered}
 * gives a submission the cells while the place is fresh, judged again as the blocks stand now. Memory only.
 * Server-thread only.
 */
final class VillagerPlacePlaces {
    /** Reads a block's key in a world where its chunk is loaded. */
    @FunctionalInterface
    interface WorldKeys {
        Optional<String> at(World world, int x, int y, int z);
    }

    private record Remembered(VillagerPlaceRule.Looked looked, long tick) {
    }

    private Function<UUID, Optional<VillagerPlaceRule.Looked>> looking = id -> Optional.empty();
    private WorldKeys keys = (world, x, y, z) -> Optional.empty();
    private Function<String, BiPredicate<Integer, Integer>> keptClear = village -> (x, z) -> false;
    private final Map<String, Remembered> remembered = new HashMap<>();

    /**
     * @param looking the block an online player looks at within reach, and the way it faces
     * @param keys a block's key where its chunk is loaded
     */
    void reads(final Function<UUID, Optional<VillagerPlaceRule.Looked>> looking, final WorldKeys keys) {
        this.looking = Objects.requireNonNull(looking, "looking");
        this.keys = Objects.requireNonNull(keys, "keys");
    }

    /** @param keptClear the columns a village keeps clear of gardens */
    void keptClear(final Function<String, BiPredicate<Integer, Integer>> keptClear) {
        this.keptClear = Objects.requireNonNull(keptClear, "keptClear");
    }

    /**
     * Judges the block the player looks at now for a placing, and remembers it when the placing may go there.
     *
     * @return the refusal, or empty
     */
    Optional<VillagerRequestPolicy.Refusal> quoted(
        final VillagerResidentView view, final UUID playerId, final ItemKey item, final int count, final long currentTick
    ) {
        final Optional<VillagerPlaceRule.Looked> looked = this.looking.apply(playerId);
        final Optional<VillagerRequestPolicy.Refusal> refusal = this.judge(view, item, count, looked);
        if (refusal.isEmpty()) {
            this.remembered.put(key(view.actorId(), playerId), new Remembered(looked.orElseThrow(), currentTick));
        }
        return refusal;
    }

    /**
     * The cells a submission places in: those of the place remembered at its quote while fresh, judged again now.
     *
     * @return the cells, or the refusal ({@code no_place} with none fresh)
     */
    Cells remembered(final VillagerResidentView view, final UUID playerId, final ItemKey item, final int count, final long currentTick) {
        final Remembered kept = this.remembered.get(key(view.actorId(), playerId));
        final Optional<VillagerPlaceRule.Looked> looked = kept == null || currentTick - kept.tick() > VillagerRequestService.MAX_REMEMBERED_TARGET_TICKS
            ? Optional.empty() : Optional.of(kept.looked());
        final Optional<VillagerRequestPolicy.Refusal> refusal = this.judge(view, item, count, looked);
        return new Cells(refusal.isEmpty() ? VillagerPlaceRule.cells(looked.orElseThrow(), count) : List.of(), refusal);
    }

    /** Forgets the remembered place of a placing submitted. */
    void used(final ActorId actorId, final UUID playerId) {
        this.remembered.remove(key(actorId, playerId));
    }

    private Optional<VillagerRequestPolicy.Refusal> judge(
        final VillagerResidentView view, final ItemKey item, final int count, final Optional<VillagerPlaceRule.Looked> looked
    ) {
        return VillagerPlaceRule.judge(item, count, looked, (x, y, z) -> this.keys.at(view.world(), x, y, z), view.villageCenter().getX(),
            view.villageCenter().getY(), view.villageCenter().getZ(), this.keptClear.apply(view.villageKey()));
    }

    private static String key(final ActorId actorId, final UUID playerId) {
        return actorId + "/" + playerId;
    }

    /**
     * A submission's cells.
     *
     * @param cells where the blocks go, in order; none with a refusal
     * @param refusal why not, otherwise
     */
    record Cells(List<int[]> cells, Optional<VillagerRequestPolicy.Refusal> refusal) {
    }
}
