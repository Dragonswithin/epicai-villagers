package ai.epic.villagers.runtime;

import ai.epic.villagers.mining.VillagerDirtPitLayout;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.bukkit.World;

/**
 * Prepares the surface classifications of previously considered dirt-pit squares between ordinary
 * village passes. Only complete saved columns already held by {@link VillagerSavedGround} qualify.
 * {@link VillagerDirtPitSites} still ranks the current corners and examines native surroundings on
 * the due tick. Changed, loaded, expired and unprepared squares follow the ordinary live reader.
 * All access is on the server thread. Suspend cancels scheduled pages and discards their evidence.
 */
final class VillagerPitSurfaceSurveys {
    /** At most 200 saved column facts in a callback across all villages. */
    static final int SQUARES_PER_PAGE = 8;
    private static final int MAX_CORNERS_PER_VILLAGE = 48;
    private static final int PREPARE_TICKS = 100;

    private record Corner(int x, int z) { }
    private record Prepared(VillagerDirtPitSites.Level level, BooleanSupplier current) { }
    private record Round(World world, long due, ArrayDeque<Corner> waiting, Map<Corner, Prepared> ready) { }

    private final VillagerSavedGround ground;
    private final VillagerSurveySchedule.Later later;
    private final LongSupplier clock;
    private final Predicate<World> allowed;
    private final Map<String, Round> rounds = new LinkedHashMap<>();
    private final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
    private long generation;
    private Round lastServed;

    VillagerPitSurfaceSurveys(VillagerSavedGround ground, VillagerSurveySchedule.Later later,
                              LongSupplier clock, Predicate<World> allowed) {
        this.ground = ground;
        this.later = later;
        this.clock = clock;
        this.allowed = allowed;
    }

    /** Remembers only corners reached by an actual decision. No read or request runs here. */
    void remember(String village, World world, List<int[]> corners, long due) {
        final var waiting = new ArrayDeque<Corner>();
        corners.stream().limit(MAX_CORNERS_PER_VILLAGE).forEach(at -> waiting.addLast(new Corner(at[0], at[1])));
        final Round previous = rounds.put(village, new Round(world, due, waiting, new HashMap<>()));
        if (previous == lastServed) lastServed = null;
    }

    VillagerDirtPitSites.Level current(String village, World world, int x, int z, long tick) {
        final Round round = rounds.get(village);
        if (round == null || round.world() != world || round.due() != tick) return null;
        final Prepared saved = round.ready().get(new Corner(x, z));
        return saved != null && saved.current().getAsBoolean() ? saved.level() : null;
    }

    /** Prunes disappearing villages and schedules two bounded pages only when there is work before a deadline. */
    void admit(long tick, Map<String, VillagerResidentCapture.Village> villages) {
        cancelCallbacks();
        rounds.entrySet().removeIf(entry -> {
            final var village = villages.get(entry.getKey());
            final boolean expired = village == null || village.world() != entry.getValue().world()
                || entry.getValue().due() < tick;
            if (expired && lastServed == entry.getValue()) lastServed = null;
            return expired;
        });
        final var eligible = new ArrayDeque<Round>();
        for (Round round : rounds.values()) {
            if (!round.waiting().isEmpty() && tick < round.due() && tick >= round.due() - PREPARE_TICKS) eligible.add(round);
        }
        if (eligible.isEmpty()) return;
        if (lastServed != null && eligible.stream().anyMatch(round -> round == lastServed)) {
            while (eligible.getLast() != lastServed) eligible.addLast(eligible.removeFirst());
        }
        final long scheduled = generation;
        for (int delay : new int[] {2, 7}) {
            final long expected = tick + delay;
            callbacks.add(later.schedule(delay, () -> {
                if (generation == scheduled && clock.getAsLong() == expected) page(eligible, expected);
            }));
        }
    }

    private void page(ArrayDeque<Round> eligible, long now) {
        for (int i = 0; i < SQUARES_PER_PAGE && !eligible.isEmpty(); i++) {
            final Round round = eligible.removeFirst();
            if (now >= round.due() || !allowed.test(round.world())) continue;
            lastServed = round;
            final Corner corner = round.waiting().removeFirst();
            ground.savedSquare(round.world(), corner.x(), corner.z(), VillagerDirtPitLayout.SIDE).ifPresent(square ->
                round.ready().put(corner, new Prepared(VillagerDirtPitSites.level(square.columns()::get), square.current())));
            if (!round.waiting().isEmpty()) eligible.addLast(round);
        }
    }

    private void cancelCallbacks() {
        generation++;
        callbacks.forEach(Runnable::run);
        callbacks.clear();
    }

    void suspend() {
        cancelCallbacks();
        rounds.clear();
        lastServed = null;
    }
}
