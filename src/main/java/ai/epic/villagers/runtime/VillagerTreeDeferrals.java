package ai.epic.villagers.runtime;

import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.TreeFellingReceipt;
import ai.epic.core.api.world.TreeFellingState;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Remembers the felling bases Core refused before any cut, and how long each waits before
 * {@link VillagerForestWorkCoordinator} may choose a tree through it again.
 *
 * <p>The coordinator reports a refusal with {@link #refuse}: a verified zero-cell standpoint or
 * retained-root failure, a closed unloaded-root submission, or a walk to the root that failed
 * ({@link VillagerTreeApproach}). The first refusal of a base waits {@link #FIRST_TICKS}; the
 * second waits a game day, and each later one twice as long, up to {@link #LONGEST_TICKS}. The
 * count outlives the wait, so the next refusal after a wait has run out is still the next one.
 * Live 2026-11-29 on the test server: with a flat 2,400-tick wait kept only as an expiry, four bushes whose
 * single log is wrapped in leaves formed a closed loop for one forester (99, 89, 59 and 48
 * admissions in a day, each ended {@code no_interaction_standpoint}), while its village had no wood
 * for 94 minutes of a two-hour window.</p>
 *
 * <p>A wait covers only the shapes the base was refused in: the connected log cells of the tree as
 * its felling intent captured them. {@link #waiting} lets a tree through whose capture holds a
 * waiting base in a shape not yet refused, so a tree that grew or lost logs is asked once more; the
 * count carries over, so a capture that flips between two readings cannot reopen the loop. Leaves
 * are no part of the shape: a bush whose leaves decayed is asked again when its wait ends.</p>
 *
 * <p>{@link #restore} reads the saved fellings that failed with no mutation, so a restart keeps the
 * counts; {@link #begin} turns them into waits on the first pass, since server ticks start again
 * with the server. A saved refusal's remaining wait is counted from its receipt's read time at
 * twenty ticks a second, and is never less than {@link #FIRST_TICKS} from the start, so the other
 * roots are tried first. A saved row cannot say why Core failed it: every zero-cell failure counts,
 * a cancellation never does. A completed felling at the same base forgets the refusals before it.</p>
 *
 * <p>Server thread only; Bukkit-free. State is in memory and rebuilt from the journal at start.</p>
 */
final class VillagerTreeDeferrals {
    /** The wait after a base's first refusal. */
    static final long FIRST_TICKS = 2_400L;
    /** The wait after its second refusal: one game day. */
    static final long GAME_DAY_TICKS = 24_000L;
    /** The longest wait, eight game days: reached at the fifth refusal. */
    static final long LONGEST_TICKS = 8L * GAME_DAY_TICKS;
    private static final int REMEMBERED_SHAPES = 4;
    private static final long TICKS_PER_SECOND = 20L;

    private record Base(UUID world, BlockCoordinate cell) {}
    /** One base's refusals: when its wait ends, how many there were, and the shapes it was refused in. */
    private record Wait(long until, int refusals, List<Set<BlockCoordinate>> shapes) {}
    /** A base's saved refusals before the first pass gives them a tick. */
    private record Saved(int refusals, List<Set<BlockCoordinate>> shapes, Instant last) {}
    /** One saved refusal: when Core's receipt was read and the tree's shape in its intent. */
    private record Refusal(Instant at, Set<BlockCoordinate> logs) {}

    private final Map<Base, Wait> waits = new HashMap<>();
    private final Map<Base, Saved> saved = new LinkedHashMap<>();

    /** How long the base waits after its {@code refusals}-th refusal. */
    static long ticks(final int refusals) {
        if (refusals <= 1) {
            return FIRST_TICKS;
        }
        return Math.min(LONGEST_TICKS, GAME_DAY_TICKS << Math.min(refusals - 2, 3));
    }

    /**
     * Collects the saved refusals. The order of the entries does not matter: each receipt carries its read time.
     *
     * @param entries every saved felling
     * @param receipts the verified terminal receipt of a felling, when it has one
     */
    void restore(final Collection<VillagerTreeFellingTasks.Entry> entries,
                 final Function<UUID, Optional<TreeFellingReceipt>> receipts) {
        final Map<Base, List<Refusal>> refused = new LinkedHashMap<>();
        for (var entry : entries) {
            if (entry.state() != VillagerTreeFellingTasks.State.NO_MUTATION) {
                continue;
            }
            final var intent = entry.intent();
            receipts.apply(intent.task()).filter(receipt -> receipt.state() == TreeFellingState.FAILED
                    && receipt.mutationEvidenceComplete() && receipt.cells().isEmpty())
                .ifPresent(receipt -> refused.computeIfAbsent(new Base(intent.topology().world(), intent.base()),
                    ignored -> new ArrayList<>()).add(new Refusal(receipt.observedAt(), intent.topology().logs())));
        }
        for (var entry : entries) {
            final var felled = refused.get(new Base(entry.intent().topology().world(), entry.intent().base()));
            if (felled != null && entry.state() == VillagerTreeFellingTasks.State.COMPLETED) {
                receipts.apply(entry.intent().task()).ifPresent(receipt -> felled.removeIf(refusal -> !refusal.at().isAfter(receipt.observedAt())));
            }
        }
        refused.forEach((base, refusals) -> {
            refusals.sort(Comparator.comparing(Refusal::at));
            List<Set<BlockCoordinate>> shapes = List.of();
            for (Refusal refusal : refusals) {
                shapes = with(shapes, refusal.logs());
            }
            if (!refusals.isEmpty()) {
                this.saved.put(base, new Saved(refusals.size(), shapes, refusals.getLast().at()));
            }
        });
    }

    /**
     * Gives the restored refusals their waits; later calls do nothing.
     *
     * @param tick the current server tick
     * @param now the current time
     */
    void begin(final long tick, final Instant now) {
        if (this.saved.isEmpty()) {
            return;
        }
        this.saved.forEach((base, record) -> {
            final long passed = Math.max(0L, Duration.between(record.last(), now).getSeconds()) * TICKS_PER_SECOND;
            this.waits.putIfAbsent(base, new Wait(tick + Math.max(FIRST_TICKS, ticks(record.refusals()) - passed),
                record.refusals(), record.shapes()));
        });
        this.saved.clear();
    }

    /**
     * Counts one more refusal of a base and starts its wait.
     *
     * @param world the tree's world
     * @param base the base Core was asked to fell
     * @param logs the tree's connected log cells as the refused intent captured them
     * @param tick the current server tick
     */
    void refuse(final UUID world, final BlockCoordinate base, final Set<BlockCoordinate> logs, final long tick) {
        final Base key = new Base(world, base);
        final Wait before = this.waits.get(key);
        final int refusals = before == null ? 1 : before.refusals() + 1;
        this.waits.put(key, new Wait(tick + ticks(refusals), refusals, with(before == null ? List.of() : before.shapes(), logs)));
    }

    /** @return whether a base among the candidate's logs still waits in the candidate's shape */
    boolean waiting(final VillagerTreeBasePolicy.Candidate candidate, final long tick) {
        final Set<BlockCoordinate> logs = candidate.topology().logs();
        for (var cell : logs) {
            final Wait wait = this.waits.get(new Base(candidate.topology().world(), cell));
            if (wait != null && tick < wait.until() && wait.shapes().contains(logs)) {
                return true;
            }
        }
        return false;
    }

    /** Forgets a base whose tree was felled: what grows there next is another tree. */
    void forget(final UUID world, final BlockCoordinate base) {
        this.waits.remove(new Base(world, base));
    }

    /** Forgets every wait, at shutdown. */
    void clear() {
        this.waits.clear();
        this.saved.clear();
    }

    private static List<Set<BlockCoordinate>> with(final List<Set<BlockCoordinate>> shapes, final Set<BlockCoordinate> logs) {
        final List<Set<BlockCoordinate>> next = new ArrayList<>(shapes);
        next.remove(logs);
        next.add(Set.copyOf(logs));
        while (next.size() > REMEMBERED_SHAPES) {
            next.removeFirst();
        }
        return List.copyOf(next);
    }
}
