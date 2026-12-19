package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Which villages wait on dirt for their plots, so that getting dirt counts as food work there (Minds, as director,
 * 2026-11-14: Sandwall, in desert, held no dirt for its plots' soil while all of it starved, and a starving miner may
 * not dig nor a starving crafter make the miner's pickaxe; the maintainer named its own miners' dirt as how such a village gets
 * some).
 *
 * <p>A village waits on dirt while it has a plot with soil to till laid out and not built ({@code plotToTill}) and
 * every chest of it was read and holds none ({@link VillagerStorehouseStock}). There the crafter making a pickaxe
 * ({@code VillagerCrafting#foodWorkMaterial}) and a miner at its quarry ({@link #minersBarredFromDigging}) do food
 * work, as a hoe and bread are: one that starves short of the edge may still do it. So does digging the village's
 * open pit ({@link #pitDiggersBarred}) when what the pit yields is what an unbuilt plot waits on: dirt for its soil
 * while the village waits on dirt, or a plain block for its frame while the plot waits on a frame block (Minds, as
 * director, the same day). Nothing else changes: at the
 * edge nobody works, a miner digs sixty blocks a day and takes only ore and dirt it uncovers, and the height band
 * stands. Each resident the wider rule lets through is said once while it does. Memory only. Server-thread only.</p>
 */
final class VillagerDirtFoodWork {
    private static final ItemKey DIRT = new ItemKey("minecraft:dirt");

    private final Predicate<String> plotToTill;
    private final VillagerStorehouseStock stock;
    private final Supplier<VillagerResidentCapture> capture;
    private final LongSupplier tick;
    private final Logger logger;
    private final Set<ActorId> minersSaid = new HashSet<>();
    private final Set<ActorId> diggersSaid = new HashSet<>();

    /**
     * @param plotToTill whether a village, by key, has a plot with soil to till laid out and not built
     * @param stock what a village's chests hold
     * @param capture the latest resident capture, for a village's world
     * @param tick the server tick
     * @param logger where a resident let through is said
     */
    VillagerDirtFoodWork(
        final Predicate<String> plotToTill, final VillagerStorehouseStock stock, final Supplier<VillagerResidentCapture> capture,
        final LongSupplier tick, final Logger logger
    ) {
        this.plotToTill = Objects.requireNonNull(plotToTill, "plotToTill");
        this.stock = Objects.requireNonNull(stock, "stock");
        this.capture = Objects.requireNonNull(capture, "capture");
        this.tick = Objects.requireNonNull(tick, "tick");
        this.logger = VillagerActivityLogger.plain(Objects.requireNonNull(logger, "logger"));
    }

    /**
     * @param villageKey village cluster key
     * @return whether its plots wait on dirt and its chests, all read, hold none
     */
    boolean waitsOnDirt(final String villageKey) {
        final VillagerResidentCapture.Village village = this.capture.get().villages().get(villageKey);
        if (village == null || !this.plotToTill.test(villageKey)) {
            return false;
        }
        final long now = this.tick.getAsLong();
        return this.stock.whole(villageKey, village.world(), now) && this.stock.held(villageKey, village.world(), DIRT, now) == 0;
    }

    /**
     * The starving residents the quarry keeps to stair repair: all of them, less the miners of a village waiting on dirt,
     * whose digging is food work there. Those at the edge are not among the starving the host passes for this, being
     * busy for every owner.
     *
     * @param starving residents that starve with nothing to eat
     * @param capture the resident capture
     * @return those the quarry gives repair only
     */
    Set<ActorId> minersBarredFromDigging(final Set<ActorId> starving, final VillagerResidentCapture capture) {
        final Set<ActorId> barred = new HashSet<>(starving);
        final Set<ActorId> letDig = new HashSet<>();
        for (VillagerResidentView view : capture.residents()) {
            if (starving.contains(view.actorId()) && "miner".equals(view.professionId()) && this.waitsOnDirt(view.villageKey())) {
                barred.remove(view.actorId());
                letDig.add(view.actorId());
                if (this.minersSaid.add(view.actorId())) {
                    this.logger.info(view.resident().identityName() + " starves but digs: village " + view.villageKey()
                        + " waits on dirt for its plots and holds none, so a miner's digging is food work there.");
                }
            }
        }
        this.minersSaid.retainAll(letDig);
        return barred;
    }

    /**
     * The starving residents the dirt pit leaves alone: all of them, less those of a village whose open pit yields what
     * an unbuilt plot waits on, for whom digging it is food work. Those at the edge are kept busy by the host anyway.
     *
     * @param starving residents that starve with nothing to eat
     * @param capture the resident capture
     * @param pits every village's pits by key, in the order sited
     * @param frameWaiting whether a village's plot waits on a frame block it holds nowhere
     * @return those the pit leaves alone
     */
    Set<ActorId> pitDiggersBarred(
        final Set<ActorId> starving, final VillagerResidentCapture capture,
        final java.util.Map<String, java.util.List<ai.epic.villagers.mining.VillagerDirtPitStore.Pit>> pits,
        final Predicate<String> frameWaiting
    ) {
        final Set<ActorId> barred = new HashSet<>(starving);
        final Set<ActorId> letDig = new HashSet<>();
        for (VillagerResidentView view : capture.residents()) {
            if (!starving.contains(view.actorId())) {
                continue;
            }
            final String drop = pits.getOrDefault(view.villageKey(), java.util.List.of()).stream().filter(pit -> !pit.spent())
                .reduce((first, second) -> second).map(pit -> ai.epic.villagers.mining.VillagerDirtPitLayout.drop(pit.top())).orElse(null);
            if (drop == null) {
                continue;
            }
            final boolean wanted = ai.epic.villagers.mining.VillagerDirtPitLayout.DROP.equals(drop) && this.waitsOnDirt(view.villageKey())
                || frameWaiting.test(view.villageKey()) && ai.epic.villagers.farm.VillagerFarmLayout.FALLBACK_FRAMES.contains(drop);
            if (!wanted) {
                continue;
            }
            barred.remove(view.actorId());
            letDig.add(view.actorId());
            if (this.diggersSaid.add(view.actorId())) {
                this.logger.info(view.resident().identityName() + " starves but may dig its village's pit: village " + view.villageKey()
                    + " has a plot waiting on the " + drop + " it yields, so digging it is food work there.");
            }
        }
        this.diggersSaid.retainAll(letDig);
        return barred;
    }
}
