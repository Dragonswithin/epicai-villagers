package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * Which crafting orders are food work and which are a village's first needs, for {@link VillagerCrafting}, whose
 * {@code foodWorkMaterial} and {@code firstNeedMaterial} the storehouse and the hand-overs read for an order's materials.
 *
 * <p>Food work (Minds, 2026-11-13, under the maintainer's hunger rule: one that starves short of the edge may still do it) is an
 * order for a hoe, bread or a fishing rod, and, in a village whose plots wait on dirt and hold none ({@link #waitsOnDirt};
 * Minds, as director, 2026-11-14), a pickaxe for its miner; the first time that wider rule lets a crafter's order
 * through it says so once ({@link #forget} clears it when the order ends). A first need (Minds, 2026-11-14, the
 * barricade-stock rule) is an order for a hoe, a pickaxe or a {@link VillagerCrafting#FURNACE}, for which a neighbour may
 * give from its barricade stock. Memory only for the once-said lines. Server-thread only.</p>
 */
final class VillagerCrafterNeeds {
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey FISHING_ROD = new ItemKey("minecraft:fishing_rod");

    private final Logger logger;
    private Predicate<String> waitsOnDirt = villageKey -> false;
    private final Set<ActorId> dirtWorkSaid = new HashSet<>();

    /** @param logger where the wider rule letting an order through is said */
    VillagerCrafterNeeds(final Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @param waitsOnDirt whether a village, by key, waits on dirt for its plots and holds none */
    void waitsOnDirt(final Predicate<String> waitsOnDirt) {
        this.waitsOnDirt = Objects.requireNonNull(waitsOnDirt, "waitsOnDirt");
    }

    /**
     * @param crafter the crafter whose order it is
     * @param villageKey its village
     * @param target what its order makes
     * @return whether that order is food work
     */
    boolean foodWork(final ActorId crafter, final String villageKey, final ItemKey target) {
        if (target.value().endsWith("_hoe") || BREAD.equals(target) || FISHING_ROD.equals(target)) {
            return true;
        }
        if (target.value().endsWith("_pickaxe") && this.waitsOnDirt.test(villageKey)) {
            if (this.dirtWorkSaid.add(crafter)) {
                this.logger.info("Crafter " + crafter + "'s " + target.value() + " order counts as food work: village "
                    + villageKey + " waits on dirt for its plots and holds none, and its miner digs for it.");
            }
            return true;
        }
        return false;
    }

    /**
     * @param target what an order makes
     * @return whether it is a first need: a hoe, a pickaxe or a furnace
     */
    static boolean firstNeed(final ItemKey target) {
        return target.value().endsWith("_hoe") || target.value().endsWith("_pickaxe") || VillagerCrafting.FURNACE.equals(target);
    }

    /** @param holding the crafters that hold an order now; the once-said line of any other is forgotten */
    void forget(final Set<ActorId> holding) {
        this.dirtWorkSaid.retainAll(holding);
    }

    /** Forgets every once-said line. */
    void clear() {
        this.dirtWorkSaid.clear();
    }
}
