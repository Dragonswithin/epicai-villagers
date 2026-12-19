package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.World;
import org.bukkit.entity.Item;

/**
 * What a harvest's pickups learn that outlasts one collection, for {@link VillagerFarmSessionRunner}: the dry banks
 * beside a field that Core's protected approach found no way to today, and the original drops a farmer could not take
 * now, kept for that farmer's next pass.
 *
 * <p>Live 2026-11-29 on the test server, Firholt lost 6 of 33 wheat and 8 of 98 seeds: a grounded drop out of the farmer's sight
 * was given up at once, a drop whose approach failed got one other bank and was then given up, and the bank at
 * 590.5,62.0,-1075.5 was chosen and failed on three days ({@link VillagerFieldPickup} ranks banks by straight distance,
 * while Core's protected walk may neither jump nor cross farmland). A tracked break's drop is the breaking farmer's
 * alone to take (Core refuses anyone else {@code break_origin_changed}), so a drop given up was lost.</p>
 *
 * <p>{@link #bankFailed} remembers a bank for the day of its world it failed on, and {@link #failedBanks} lists that
 * day's, which the runner leaves out when it chooses a bank. {@link #setAside} keeps an original the farmer could not
 * take while its item lives inside {@link #DROP_WINDOW_TICKS} of its own age, unless Core says its origin changed;
 * {@link #reoffer} hands back the ones set aside on an earlier tick whose window is still open, so each is tried again
 * once a harvest and from wherever the farmer then stands, in this session or its next. {@link #held} names such
 * drops, which stay reserved from gleaners meanwhile. Memory only: a restart forgets all of it, as it revokes Core's pickup
 * authority. Reads the loaded item's age on the server thread and changes nothing in the world.</p>
 */
final class VillagerFarmDropMemory {
    /**
     * How long, in ticks of the item's own life, Core keeps a tracked break's original apart from other loot; after it
     * a merge revokes the farmer's authority to take it, so a drop is not kept beyond it.
     */
    static final long DROP_WINDOW_TICKS = 400L;
    private static final long DAY_TICKS = 24_000L;
    private static final int SAID_KEPT = 256;

    /** The world day each bank's protected approach last failed on. */
    private final Map<WorldPosition, Long> failedBankDay = new HashMap<>();
    private final Map<ActorId, List<Kept>> kept = new HashMap<>();
    /** The refusal last said for an original, the latest {@link #SAID_KEPT}, so the same one is not said at every pass. */
    private final Map<UUID, String> said = new java.util.LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<UUID, String> eldest) {
            return this.size() > SAID_KEPT;
        }
    };

    /** One original set aside: when, and until which server tick Core's window for it stays open. */
    private record Kept(VillagerFarmSession.Drop drop, long sinceTick, long untilTick) {
    }

    /**
     * Remembers a bank Core's protected approach found no way to, for the rest of its world's day.
     *
     * @param world the bank's world
     * @param bank the feet position that was offered
     */
    void bankFailed(final World world, final WorldPosition bank) {
        this.failedBankDay.put(bank, world.getFullTime() / DAY_TICKS);
    }

    /**
     * @param world a world
     * @return the banks in it whose approach failed on its present day; earlier days' are forgotten
     */
    Set<WorldPosition> failedBanks(final World world) {
        final long day = world.getFullTime() / DAY_TICKS;
        this.failedBankDay.entrySet().removeIf(entry -> entry.getKey().worldId().equals(world.getUID()) && entry.getValue() != day);
        final Set<WorldPosition> banks = new HashSet<>();
        this.failedBankDay.keySet().stream().filter(bank -> bank.worldId().equals(world.getUID())).forEach(banks::add);
        return banks;
    }

    /**
     * Keeps an original its farmer could not take now for the farmer's next pass, while its item is loaded, valid and
     * younger than {@link #DROP_WINDOW_TICKS}; one whose origin Core says changed is not kept.
     *
     * @param world the drop's world
     * @param farmer the farmer that broke the crop
     * @param drop the original
     * @param code why it was not taken
     * @param currentTick server tick
     * @return whether this reason is new for the drop, so that it is said once
     */
    boolean setAside(
        final World world, final ActorId farmer, final VillagerFarmSession.Drop drop, final String code, final long currentTick
    ) {
        final UUID id = drop.stack().entityId();
        final String why = String.valueOf(code);
        final boolean news = !why.equals(this.said.put(id, why));
        if (!why.contains("break_origin_changed") && world.getEntity(id) instanceof Item item && item.isValid()
            && item.getTicksLived() < DROP_WINDOW_TICKS) {
            this.kept.computeIfAbsent(farmer, ignored -> new ArrayList<>()).add(new Kept(
                new VillagerFarmSession.Drop(drop.harvest(), drop.stack()), currentTick,
                currentTick + DROP_WINDOW_TICKS - item.getTicksLived()));
        } else {
            this.said.remove(id);
        }
        return news;
    }

    /**
     * Hands back a farmer's originals set aside on an earlier tick whose window is still open, each as a fresh attempt,
     * and forgets those whose window closed.
     *
     * @param farmer the farmer
     * @param currentTick server tick
     * @return the originals to try again now
     */
    List<VillagerFarmSession.Drop> reoffer(final ActorId farmer, final long currentTick) {
        final List<Kept> waiting = this.kept.get(farmer);
        if (waiting == null) {
            return List.of();
        }
        final List<VillagerFarmSession.Drop> again = new ArrayList<>();
        waiting.removeIf(entry -> {
            if (currentTick >= entry.untilTick()) {
                this.said.remove(entry.drop().stack().entityId());
                return true;
            }
            if (entry.sinceTick() < currentTick) {
                again.add(entry.drop());
                return true;
            }
            return false;
        });
        if (waiting.isEmpty()) {
            this.kept.remove(farmer);
        }
        return again;
    }

    /**
     * @param currentTick server tick
     * @return the item entities of the originals kept for their farmers, their windows still open
     */
    Set<UUID> held(final long currentTick) {
        final Set<UUID> held = new HashSet<>();
        this.kept.values().stream().flatMap(List::stream).filter(entry -> currentTick < entry.untilTick())
            .forEach(entry -> held.add(entry.drop().stack().entityId()));
        return held;
    }

    /** Forgets every bank and every kept original. */
    void stop() {
        this.failedBankDay.clear();
        this.kept.clear();
        this.said.clear();
    }
}
