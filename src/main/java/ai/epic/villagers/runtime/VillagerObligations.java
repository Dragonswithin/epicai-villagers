package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerRequestKind;
import ai.epic.villagers.runtime.VillagerObligationStore.Purpose;
import ai.epic.villagers.runtime.VillagerObligationStore.Row;
import ai.epic.villagers.runtime.VillagerObligationStore.State;
import ai.epic.villagers.runtime.VillagerObligationStore.Step;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * One persisted ledger of what each character owes a player, or its village's store (Minds, as director, 2026-11-15,
 * after five reviews found a resident's debts living in a running request's memory, keyed to an actor a park replaces).
 * Rows ({@link VillagerObligationStore.Row}) are keyed by character identity, never by actor, so a park's new body, a
 * restart or a stop changes nothing; they are written in the same step as the event, never derived later:
 *
 * <ul>
 * <li>before an exchange in which the player hands goods over ({@link #receiving}): {@link State#PENDING_IN}, tied to
 * Core's exchange id; owed once they moved;</li>
 * <li>when a request takes the store's goods from a chest ({@link #storeMoved}): owed to the village;</li>
 * <li>before an exchange that sends goods owed out, a sale, a delivery or a hand-back ({@link #sending},
 * {@link #givingOut}): {@link State#PENDING_OUT}; closed once they moved;</li>
 * <li>a use Core reported discharges what it used: a craft the materials it took, leaving the player's floor share of
 * what it made on the way owed ({@link #crafted}); a planting its seed and a placing each block ({@link #usedOne});</li>
 * <li>a request's end closes what the player forfeits by that end and nothing else ({@link #ended}): a hire's served
 * pay, a planting's price after the player ended it; the rest stays owed.</li>
 * </ul>
 *
 * <p>{@link #settle} runs every pass and at enable, judging each pending row only by Core's answer for its exchange
 * ({@link Settled}, Core API 3.7): moved, not moved, or for review, where a row coming in is owed as far as the resident
 * carries it, never beyond what that player handed over in that exchange (Minds, as director, 2026-11-15, and the maintainer's own
 * the same day: "Lean to the player, capped"), with a warning an operator can act on, and a row
 * going out is closed only where the goods are gone from the pockets; a row Core still works on, or whose pockets cannot be
 * read when they decide it, waits. An operator clears Core's review file for an exchange only after this has logged its
 * warning for that exchange ("Core cannot say whether exchange ... moved"): cleared before, the waiting row reads not found
 * and settles as not moved (villagers-review on Core's answers). A hire whose pay is earning with no live request after a
 * restart is ended as the village's end, the downtime unserved ({@link #settle}; Minds, as director, the same night). Every change is computed,
 * written in one transaction, and only then applied to memory, so a failed commit leaves memory unchanged and a row is
 * settled exactly once.</p>
 *
 * <p>Every Villagers read of a character's pockets leaves out what it owes ({@link #hidden}): rows pending either way, and
 * rows owed whose request is no longer live (a live request's own owner still reads its materials). A request never waits
 * on any of this: it ends on its own clock. What is owed goes back by {@link #due} (a player near, the resident free and
 * not at the edge: at most what it carries beyond its other debts, once a player's approach or every
 * {@link #OFFER_AGAIN_MILLIS} while the player stays) or, to the village, by {@link #deposits}. When the resident carries too
 * little for both, a player's debt is served before its store's: the store's goods are put back only from what it carries
 * beyond what it owes players, and the store's row is closed when nothing is left beyond that ({@link #deposits}). A debt
 * in a food the body no longer carries, eaten by Core's reflex, stays owed a game day and is paid from the same food when
 * the resident next holds its own, then lapses with a warning ({@link #lapseEaten}).
 * A character that dies or is replaced has its rows deleted ({@link #forget}): its body drops what it carried.
 * Server-thread only.</p>
 */
final class VillagerObligations {
    /** What Core says of an exchange, or that it cannot be decided yet. */
    enum Settled {
        /** Core's status or ledger has it completed. */
        MOVED,
        /** Core rejected it, or neither its status nor its ledger knows it: nothing moved. */
        NOT_MOVED,
        /** Core cannot say whether its items moved. */
        REVIEW,
        /** Core still works on it. */
        UNKNOWN
    }

    /** A line of goods with what they are. */
    record Line(ItemKey item, int amount, Purpose purpose) {
    }

    /**
     * What goes back to a player now.
     *
     * @param identityId the character owing it
     * @param playerId the player
     * @param goods at most what the character carries of it
     */
    record Due(UUID identityId, UUID playerId, List<ExchangeLine> goods) {
    }

    /**
     * Store goods to put back in a chest.
     *
     * @param identityId the character carrying them
     * @param chest the chest they came from
     * @param item the item
     * @param amount at most what it carries of them
     */
    record Deposit(UUID identityId, WorldPosition chest, ItemKey item, int amount) {
    }

    /** How many lines a hand-back gives at most: Core's exchange line limit. */
    static final int MAX_LINES = VillagerRequestAction.MAX_LINES;
    /**
     * How long after a hand-back was offered a player who stayed near is offered it again, in milliseconds: a failed hand-back
     * (the player's inventory full) waits for the player to leave reach and come back, or this long.
     */
    static final long OFFER_AGAIN_MILLIS = 600_000L;
    /**
     * How long a debt in a food the resident no longer carries stays owed before it lapses, in milliseconds: one game day
     * (24,000 ticks at 20 a second). Core's eating reflex is what takes owed food from a body (Minds, as director,
     * 2026-11-15).
     */
    static final long EATEN_LAPSE_MILLIS = 1_200_000L;
    /** The most foods Core's food reserve takes for one actor (Core API 3.8). */
    static final int RESERVE_KEYS = 16;
    /** The most of one food Core's food reserve takes (Core API 3.8: 36 stacks of 64). */
    static final int RESERVE_MAX = 2_304;
    /** How often a running hire's served time is written, in milliseconds. */
    static final long SERVED_WRITE_MILLIS = 60_000L;

    private final VillagerObligationStore store;
    private final LongSupplier clock;
    private final Logger logger;
    private final Map<UUID, Row> rows = new LinkedHashMap<>();
    /** Hand-back requests under way: which character and player, and the lines they give. */
    private final Map<VillagerRequestId, Due> handing = new HashMap<>();
    /** The pairs offered a hand-back during the player's present approach, with when (wall clock). */
    private final Map<String, Long> offered = new HashMap<>();
    /** Told which characters a committed change touched; nobody until {@link #changes}. */
    private java.util.function.Consumer<Set<UUID>> changed = identities -> { };
    /** Since when (wall clock) a character has carried less of a food it owes players than it owes, by "identity|item". */
    private final Map<String, Long> eatenSince = new HashMap<>();
    private Predicate<VillagerRequestId> live = request -> false;
    private final VillagerReturnCredits returns = new VillagerReturnCredits();
    private final Map<UUID,VillagerObligationStore.CraftUse> craftUses=new HashMap<>();
    private boolean craftsReadable;
    private Predicate<VillagerRequestId> unresolvedCraft=request->false;
    private java.util.function.BooleanSupplier craftTasksReadable=()->true;
    private VillagerPlayerHandoverCaps uiRecovery;
    private final Set<ExchangeRequestId> uiReviewWarnings=new java.util.HashSet<>();
    private final Set<ExchangeRequestId> unreadableReturnWarnings = new java.util.HashSet<>();

    /**
     * Creates the ledger and reads what is kept, taking up the tables it replaced.
     *
     * @param store the table
     * @param clock wall clock in milliseconds, for a hire's time
     * @param logger where every change of a player's goods is said
     */
    VillagerObligations(final VillagerObligationStore store, final LongSupplier clock, final Logger logger) {
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
        try {
            store.load().forEach(row -> this.rows.put(row.id(), row));
        } catch (IOException failure) {
            logger.warning("The debt ledger could not be read (" + failure.getMessage()
                + "); return accounting is unavailable, GIVE (including gifts) is refused, and no return journal adoption is allowed this run.");
            return;
        }
        try {
            store.loadCraftUses().forEach(use->this.craftUses.put(use.craft(),use));this.craftsReadable=true;
        } catch(IOException|RuntimeException failure) {
            logger.warning("Craft usage journal unreadable; "+this.rows.size()+" known debt rows retained. Craft accounting and GIVE remain refused: "+failure.getMessage());
        }
        try {
            this.returns.loaded(store.loadReturns(), List.copyOf(this.rows.values()));
        } catch (IOException failure) {
            logger.warning("The return journal could not be read (" + failure.getMessage() + "); " + this.rows.size()
                + " known debt row(s) retained. GIVE (including gifts) and outgoing settlement are refused; no return adoption is allowed this run.");
        }
    }

    /** @param live whether a request is still live, so its own owner reads what it took and nothing is due of it */
    void live(final Predicate<VillagerRequestId> live) {
        this.live = Objects.requireNonNull(live, "live");
    }

    void uiRecovery(VillagerPlayerHandoverCaps recovery){this.uiRecovery=Objects.requireNonNull(recovery);}

    /** World identity attached to durable return evidence; production resolves the current character's home world. */
    void returnWorlds(final Function<UUID, Optional<UUID>> worlds) { this.returns.worlds(worlds); }
    VillagerReturnCredits returns() { return this.returns; }
    void craftPending(final Predicate<VillagerRequestId> pending,final java.util.function.BooleanSupplier readable) {
        this.unresolvedCraft=Objects.requireNonNull(pending);this.craftTasksReadable=Objects.requireNonNull(readable);
    }
    boolean requestLive(final VillagerRequestId request) { return this.live.test(request) || this.unresolvedCraft.test(request); }

    /** Applies only a fully validated, reviewed historical receipt tuple, without moving any goods. */
    void reconcileReturn(final Row expected, final VillagerReturnCredits.Credit credit) throws IOException {
        if (!expected.equals(this.rows.get(expected.id())) || expected.state() != State.OWED || expected.purpose() != Purpose.LOAD
            || !credit.sourceRow().equals(expected.id()) || !credit.identityId().equals(expected.identityId())
            || !Optional.of(credit.playerId()).equals(expected.playerId()) || !credit.item().equals(expected.item())
            || credit.amount() != expected.amount() || !credit.sourceRequest().equals(expected.request())
            || credit.incoming().isEmpty() || credit.worldId().isEmpty() || credit.state() != VillagerReturnCredits.State.MOVED
            || this.rows.values().stream().anyMatch(other -> !other.id().equals(expected.id())
                && other.identityId().equals(expected.identityId()) && other.playerId().equals(expected.playerId())
                && other.item().equals(expected.item()) && other.purpose() == Purpose.LOAD)
            || expected.request().map(this::requestLive).orElse(false) || (!this.returns.readable() || !this.craftsReadable || !this.craftTasksReadable.getAsBoolean())
            || this.returns.known(credit.outgoing()) || this.returns.values().stream().anyMatch(used ->
                used.incoming().isPresent() && used.incoming().equals(credit.incoming()) && used.item().equals(credit.item()))) {
            throw new IOException("return evidence or debt changed; validate again");
        }
        this.apply(List.of(new Step(expected, true)),
            List.of(new VillagerReturnCredits.Change(credit.id(), Optional.of(credit))));
    }

    // --- writes in the step of the event -------------------------------------------------------------------------------

    /**
     * Writes what a player is about to hand a resident in an exchange: owed once Core says it moved.
     *
     * @param exchange Core's exchange, not yet submitted
     * @param requestId the request
     * @param identityId the resident's character
     * @param playerId the player
     * @param lines what the player gives, with what each is
     */
    void receiving(final ExchangeRequestId exchange, final VillagerRequestId requestId, final UUID identityId, final UUID playerId,
        final List<Line> lines) throws IOException {
        final List<Row> added = new ArrayList<>();
        for (Line line : lines) {
            if (line.amount() > 0) {
                added.add(new Row(UUID.randomUUID(), identityId, Optional.of(playerId), line.item(), line.amount(), State.PENDING_IN,
                    Optional.of(exchange), Optional.of(requestId), line.purpose(), "", 0L, 0L, 0L, false));
            }
        }
        this.apply(added.stream().map(row -> new Step(row, false)).toList());
    }

    /**
     * Writes store goods a request took from a chest: owed to the village until used, sold or put back.
     *
     * @param requestId the request
     * @param identityId the resident's character
     * @param chest the chest
     * @param item the item
     * @param amount how many moved
     */
    void fetched(final VillagerRequestId requestId, final UUID identityId, final WorldPosition chest, final ItemKey item, final int amount)
        throws IOException {
        if (amount > 0) {
            this.apply(List.of(new Step(new Row(UUID.randomUUID(), identityId, Optional.empty(), item, amount, State.OWED, Optional.empty(),
                Optional.of(requestId), Purpose.STORE, chestKey(chest), 0L, 0L, 0L, false), false)));
        }
    }

    /**
     * Accounts only the quantity confirmed by the original Core transfer. A deposit discharges
     * rows owed to its actual destination chest. An already committed operation can refresh the
     * character’s accounting after a lost reply without issuing another physical movement.
     */
    void storeMoved(UUID transfer, ActorId actor, UUID identity, Optional<VillagerRequestId> request,
                    WorldPosition chest, ItemKey item, ContainerTransferDirection direction, int moved)
            throws IOException {
        var place = chestKey(chest);
        var fact = new VillagerObligationStore.StoreMove(transfer, chest.worldId(), identity, actor.value(), place, item,
            direction, moved, request);
        List<Step> steps;
        if (direction == ContainerTransferDirection.WITHDRAW) {
            if (request.isEmpty()) { throw new IOException("A store withdrawal requires its original request."); }
            steps = List.of(new Step(new Row(transfer, identity, Optional.empty(), item, moved, State.OWED, Optional.empty(),
                request, Purpose.STORE, place, 0L, 0L, 0L, false), false));
        } else {
            steps = depositSteps(identity, item, moved, Optional.of(place));
        }
        if (store.changeTransfer(fact, steps)) { remember(steps); }
        else {
            var committed = store.committedRows(identity);
            if (committed.isPresent()) {
                this.rows.values().removeIf(row -> row.identityId().equals(identity));
                committed.get().forEach(row -> this.rows.put(row.id(), row));
                this.changed.accept(Set.of(identity));
            }
        }
    }

    /**
     * Marks what a request owes as going out in an exchange that settles the deal: a sale's store goods, or every row of a
     * craft order at its delivery. Closed if it moved, owed again if not.
     *
     * @param exchange Core's exchange, not yet submitted
     * @param requestId the request
     * @param purposes which rows go out with it
     */
    void sending(final ExchangeRequestId exchange, final VillagerRequestId requestId, final Set<Purpose> purposes) throws IOException {
        this.apply(this.rows.values().stream()
            .filter(row -> row.state() == State.OWED && row.request().equals(Optional.of(requestId)) && purposes.contains(row.purpose()))
            .map(row -> new Step(row.withState(State.PENDING_OUT, Optional.of(exchange)), false)).toList());
    }

    /**
     * Discharges what a completed craft of a craft order took, from the player's rows first and then the store's, and
     * leaves the player's floor share of each actual output owed. The ordered item is never owed.
     * Consumption and all output credits commit together; rounding happens after each item's stacks are aggregated.
     *
     * @param requestId the order
     * @param identityId the crafter's character
     * @param consumed what the craft took, aggregated by item
     * @param made every actual output aggregated by item (the primary plus native remainders when a receipt is present)
     * @param ordered the item ordered
     */
    void crafted(final VillagerRequestId requestId, final UUID identityId, final UUID craftId,final UUID worldId,
        final Map<ItemKey, Integer> consumed, final Map<ItemKey, Integer> made,final ItemKey ordered,final String evidence) throws IOException {
        if(!this.craftsReadable || !this.craftTasksReadable.getAsBoolean()) { throw new IOException("Craft receipt usage journal is unavailable."); }
        final var used=this.craftUses.get(craftId);
        if(used!=null) {
            if(!used.world().equals(worldId) || !used.identity().equals(identityId) || !used.request().equals(requestId)) {
                throw new IOException("Craft receipt already used by another task/character/world.");
            }
            return;
        }
        final Optional<UUID> playerId = this.requestRows(requestId).stream().flatMap(row -> row.playerId().stream()).findFirst();
        final List<Step> steps = new ArrayList<>();
        int fromPlayer = 0;
        int total = 0;
        for (Map.Entry<ItemKey, Integer> use : consumed.entrySet()) {
            int left = use.getValue();
            total += left;
            for (boolean player : List.of(true, false)) {
                for (Row row : this.requestRows(requestId)) {
                    if (left <= 0 || row.state() != State.OWED || !row.item().equals(use.getKey()) || row.playerId().isPresent() != player
                        || !Set.of(Purpose.MATERIAL, Purpose.INTERMEDIATE, Purpose.STORE).contains(row.purpose())) {
                        continue;
                    }
                    final int taken = Math.min(left, row.amount());
                    left -= taken;
                    if (player) {
                        fromPlayer += taken;
                    }
                    steps.add(taken == row.amount() ? new Step(row, true) : new Step(row.withAmount(row.amount() - taken), false));
                }
            }
        }
        if (total > 0 && playerId.isPresent()) {
            for (Map.Entry<ItemKey, Integer> output : made.entrySet()) {
                if (output.getKey().equals(ordered)) {
                    continue;
                }
                final int share = (int) Math.floor(output.getValue() * (double) fromPlayer / total);
                if (share > 0) {
                    steps.add(new Step(new Row(UUID.randomUUID(), identityId, playerId, output.getKey(), share, State.OWED, Optional.empty(),
                        Optional.of(requestId), Purpose.INTERMEDIATE, "", 0L, 0L, 0L, false), false));
                }
            }
        }
        final var use=new VillagerObligationStore.CraftUse(craftId,worldId,identityId,requestId,evidence);
        if(this.store.changeCraft(steps,use)) { this.remember(steps); }
        this.craftUses.put(craftId,use);
    }

    /**
     * Discharges one of an item a request used (a sapling planted, a block placed): the player's row first, then the store's.
     *
     * @param requestId the request
     * @param item the item used
     */
    void usedOne(final VillagerRequestId requestId, final ItemKey item) throws IOException {
        for (boolean player : List.of(true, false)) {
            for (Row row : this.requestRows(requestId)) {
                if (row.state() == State.OWED && row.item().equals(item) && row.playerId().isPresent() == player
                    && row.purpose() != Purpose.PRICE && row.purpose() != Purpose.PAY) {
                    this.apply(List.of(row.amount() == 1 ? new Step(row, true) : new Step(row.withAmount(row.amount() - 1), false)));
                    return;
                }
            }
        }
    }

    /**
     * Starts a hire's time on its pay rows, now that the pay moved.
     *
     * @param requestId the hire
     * @param lengthMillis how long its time runs from now (wall clock)
     */
    void hireStarted(final VillagerRequestId requestId, final long lengthMillis) throws IOException {
        final long now = this.clock.getAsLong();
        this.apply(this.requestRows(requestId).stream().filter(row -> row.purpose() == Purpose.PAY && row.state() == State.OWED)
            .map(row -> new Step(row.withHire(now, now + Math.max(1L, lengthMillis), now, false), false)).toList());
    }

    /** Writes, about once a minute, that a hire still runs, so a crash counts only the downtime as unserved. */
    void hireSeen(final VillagerRequestId requestId) throws IOException {
        final long now = this.clock.getAsLong();
        this.apply(this.requestRows(requestId).stream()
            .filter(row -> row.purpose() == Purpose.PAY && row.hireFromMillis() > 0L && now - row.servedUntilMillis() >= SERVED_WRITE_MILLIS)
            .map(row -> new Step(row.withHire(row.hireFromMillis(), row.hireToMillis(), now, false), false)).toList());
    }

    /**
     * Closes what a request's end forfeits, in one transaction, and leaves the rest owed.
     *
     * @param requestId the request
     * @param kind its kind
     * @param completed whether it completed
     * @param playerEnded whether the player ended it, which forfeits a hire's unserved pay and a planting's price
     */
    void ended(final VillagerRequestId requestId, final VillagerRequestKind kind, final boolean completed, final boolean playerEnded)
        throws IOException {
        final long now = this.clock.getAsLong();
        final List<Step> steps = new ArrayList<>();
        for (Row row : this.requestRows(requestId)) {
            if (row.purpose() == Purpose.PAY) {
                if (row.state() == State.PENDING_IN) {
                    // Its pay moves only now, if at all: no time was served, and all of it is owed back whoever ended it.
                    steps.add(new Step(row.withHire(0L, 0L, 0L, true), false));
                } else if (row.hireFromMillis() > 0L) {
                    final int owed = completed || playerEnded ? 0 : unserved(row, now);
                    steps.add(owed > 0 ? new Step(row.withAmount(owed).withHire(0L, 0L, 0L, false), false) : new Step(row, true));
                }
            } else if (row.purpose() == Purpose.PRICE && (completed || playerEnded) && row.state() == State.OWED) {
                steps.add(new Step(row, true));
            } else if (completed && row.state() == State.OWED && kind != VillagerRequestKind.HIRE) {
                // A request that completed owes nothing more of what came with it: delivered, sold, planted or placed.
                steps.add(new Step(row, true));
            }
        }
        this.apply(steps);
    }

    // --- hand-backs and deposits -------------------------------------------------------------------------------------

    /**
     * Says what may go back to a player now: owed rows of no live request, at most what the character carries beyond its
     * other debts, once a player's approach or again after {@link #OFFER_AGAIN_MILLIS} while the player stays.
     *
     * @param identities the characters free and not at the hunger edge now, by identity, with what their bodies carry
     * @param near whether a player is near a character now, whatever the character is doing: a player who left lets the next
     *     approach be offered again
     * @return what to hand back, at most one hand-back a character
     */
    List<Due> due(final Map<UUID, Map<ItemKey, Integer>> identities, final java.util.function.BiPredicate<UUID, UUID> near) {
        final List<Due> due = new ArrayList<>();
        final Map<String, Map<ItemKey, Integer>> owed = new LinkedHashMap<>();
        for (Row row : this.rows.values()) {
            if (row.state() == State.OWED && row.playerId().isPresent() && row.request().map(this::requestLive).orElse(false) == false) {
                owed.computeIfAbsent(row.identityId() + "|" + row.playerId().orElseThrow(), ignored -> new LinkedHashMap<>())
                    .merge(row.item(), row.amount(), Integer::sum);
            }
        }
        final long now = this.clock.getAsLong();
        this.offered.entrySet().removeIf(pair -> {
            final String[] parts = pair.getKey().split("\\|");
            return !near.test(UUID.fromString(parts[0]), UUID.fromString(parts[1])) || now - pair.getValue() >= OFFER_AGAIN_MILLIS;
        });
        final Set<UUID> handingNow = new java.util.HashSet<>();
        this.handing.values().forEach(handing -> handingNow.add(handing.identityId()));
        for (Map.Entry<String, Map<ItemKey, Integer>> entry : owed.entrySet()) {
            final String[] parts = entry.getKey().split("\\|");
            final UUID identity = UUID.fromString(parts[0]);
            final UUID player = UUID.fromString(parts[1]);
            final Map<ItemKey, Integer> body = identities.get(identity);
            if (body == null || handingNow.contains(identity) || this.offered.containsKey(entry.getKey()) || !near.test(identity, player)
                || due.stream().anyMatch(already -> already.identityId().equals(identity))) {
                continue;
            }
            final List<ExchangeLine> goods = new ArrayList<>();
            final List<String> short_ = new ArrayList<>();
            for (Map.Entry<ItemKey, Integer> line : entry.getValue().entrySet()) {
                final int others = this.rows.values().stream().filter(row -> row.identityId().equals(identity) && row.item().equals(line.getKey())
                    && !(row.state() == State.OWED && row.playerId().equals(Optional.of(player))
                        && !row.request().map(this::requestLive).orElse(false))).mapToInt(Row::amount).sum();
                final int carried = Math.max(0, body.getOrDefault(line.getKey(), 0) - others);
                final int give = Math.min(line.getValue(), carried);
                if (give > 0 && goods.size() < MAX_LINES) {
                    goods.add(new ExchangeLine(line.getKey(), give));
                }
                if (give < line.getValue()) {
                    short_.add((line.getValue() - give) + " " + line.getKey().value());
                }
            }
            this.offered.put(entry.getKey(), now);
            if (!short_.isEmpty()) {
                this.logger.warning("Character " + identity + " owes player " + player + " " + short_ + " more than it carries: still owed,"
                    + " from what it comes by later (a food for a game day).");
            }
            if (!goods.isEmpty()) {
                due.add(new Due(identity, player, List.copyOf(goods)));
            }
        }
        return due;
    }

    /**
     * Lapses what a character owes players in a food it has not carried for {@link #EATEN_LAPSE_MILLIS}: Core's eating reflex
     * ate it, most likely, since it eats during requests too (core-opus, 2026-11-15), though a debt short for any other reason
     * lapses the same way (Minds, as director, 2026-11-15). Until then the debt stays owed and is paid from the same food when the
     * character next holds its own, since reads leave the owed amount out of what it may eat; it is never closed as "carries
     * none" at once. What lapses is said in a warning. The clock starts when a short is first seen and stops when the
     * character carries all it owes again; it is not kept across a restart, which only gives the debt longer.
     *
     * @param identities the characters read now, with what their bodies carry
     * @param foods the items that are food
     */
    void lapseEaten(final Map<UUID, Map<ItemKey, Integer>> identities, final Set<ItemKey> foods) {
        final long now = this.clock.getAsLong();
        final List<Step> steps = new ArrayList<>();
        final List<String> said = new ArrayList<>();
        final Set<String> lapsedKeys = new java.util.HashSet<>();
        final Set<String> seen = new java.util.HashSet<>();
        for (Map.Entry<UUID, Map<ItemKey, Integer>> body : identities.entrySet()) {
            final UUID identity = body.getKey();
            for (ItemKey food : foods) {
                final List<Row> owedRows = this.rows.values().stream().filter(row -> row.identityId().equals(identity) && row.item().equals(food)
                    && row.state() == State.OWED && row.playerId().isPresent() && !row.request().map(this::requestLive).orElse(false)).toList();
                if (owedRows.isEmpty()) {
                    continue;
                }
                final int owed = owedRows.stream().mapToInt(Row::amount).sum();
                // Only rows whose goods are in the pockets stand against them: a row still coming in is not there yet
                // (villagers-review on 512f48d, 1).
                final int others = this.rows.values().stream().filter(row -> row.identityId().equals(identity) && row.item().equals(food)
                    && row.state() != State.PENDING_IN && !owedRows.contains(row)).mapToInt(Row::amount).sum();
                final int short_ = owed - Math.max(0, body.getValue().getOrDefault(food, 0) - others);
                final String key = identity + "|" + food.value();
                seen.add(key);
                if (short_ <= 0) {
                    this.eatenSince.remove(key);
                    continue;
                }
                final long since = this.eatenSince.computeIfAbsent(key, ignored -> now);
                if (now - since < EATEN_LAPSE_MILLIS) {
                    continue;
                }
                int left = short_;
                for (Row row : owedRows) {
                    if (left <= 0) {
                        break;
                    }
                    final int lapsed = Math.min(left, row.amount());
                    left -= lapsed;
                    steps.add(lapsed == row.amount() ? new Step(row, true) : new Step(row.withAmount(row.amount() - lapsed), false));
                    said.add("Character " + identity + " has not carried " + lapsed + " " + food.value() + " it owed player "
                        + row.playerId().orElseThrow() + " for a game day (eaten, most likely): the debt lapses.");
                }
                lapsedKeys.add(key);
            }
        }
        this.eatenSince.keySet().removeIf(key -> identities.containsKey(UUID.fromString(key.substring(0, key.indexOf('|')))) && !seen.contains(key));
        try {
            this.apply(steps);
            said.forEach(this.logger::warning);
            lapsedKeys.forEach(this.eatenSince::remove);
        } catch (IOException failure) {
            this.logger.warning("An eaten debt was not lapsed (" + failure.getMessage() + "); it is tried again.");
        }
    }

    /** Notes a hand-back request started for what {@link #due} said. */
    void handing(final VillagerRequestId handBack, final Due due) {
        this.handing.put(handBack, due);
    }

    /** @return whether a request is a hand-back of owed goods */
    boolean handBack(final VillagerRequestId requestId) {
        return this.handing.containsKey(requestId);
    }

    /**
     * Marks a real GIVE's matching debts as going out, whether the give is an internal hand-back or a consumer's
     * ordinary request. Only this character's ended debts to this player are discharged, up to the actual give.
     * A rejected exchange restores them; a completed exchange closes them. Repeating the preparation of an already
     * pending exchange must not reserve another row.
     *
     * @param identityId character giving the goods
     * @param playerId player receiving them
     * @param goods the actual give's lines
     * @param exchange Core's exchange, not yet submitted
     */
    void givingOut(final UUID identityId, final UUID playerId, final List<ExchangeLine> goods,
        final ExchangeRequestId exchange) throws IOException {
        if ((!this.returns.readable() || !this.craftsReadable || !this.craftTasksReadable.getAsBoolean())) {
            throw new IOException("return receipt journal is unavailable");
        }
        if (this.returns.known(exchange) || this.rows.values().stream().anyMatch(row -> row.exchange().equals(Optional.of(exchange)))) {
            return;
        }
        final List<Step> steps = new ArrayList<>();
        for (ExchangeLine line : goods) {
            int left = line.amount();
            for (Row row : List.copyOf(this.rows.values())) {
                if (left <= 0 || row.state() != State.OWED || !row.identityId().equals(identityId)
                    || !row.playerId().equals(Optional.of(playerId)) || !row.item().equals(line.item())
                    || row.request().map(this::requestLive).orElse(false)) {
                    continue;
                }
                final int out = Math.min(left, row.amount());
                left -= out;
                if (out == row.amount()) {
                    steps.add(new Step(row.withState(State.PENDING_OUT, Optional.of(exchange)), false));
                } else {
                    steps.add(new Step(row.withAmount(row.amount() - out), false));
                    steps.add(new Step(new Row(UUID.randomUUID(), row.identityId(), row.playerId(), row.item(), out, State.PENDING_OUT,
                        Optional.of(exchange), row.request(), row.purpose(), row.chest(), 0L, 0L, 0L, false), false));
                }
            }
        }
        this.apply(steps, this.returns.preparing(steps, exchange, this.clock.getAsLong(), "ordinary_give"));
    }

    /** Forgets a hand-back request that ended; its rows are settled by its exchange, or were never sent. */
    void handBackEnded(final VillagerRequestId handBack) {
        this.handing.remove(handBack);
    }

    /**
     * @param identities the characters free and fed now, with what their bodies carry
     * @return store goods to put back, one line a character, at most what it carries beyond its debts to players
     */
    List<Deposit> deposits(final Map<UUID, Map<ItemKey, Integer>> identities) {
        final List<Deposit> deposits = new ArrayList<>();
        for (Row row : this.rows.values()) {
            final Map<ItemKey, Integer> body = identities.get(row.identityId());
            if (body == null || row.state() != State.OWED || row.playerId().isPresent() || row.request().map(this::requestLive).orElse(false)
                || deposits.stream().anyMatch(already -> already.identityId().equals(row.identityId()))) {
                continue;
            }
            final int toPlayers = this.rows.values().stream().filter(other -> other.identityId().equals(row.identityId())
                && other.item().equals(row.item()) && other.playerId().isPresent()).mapToInt(Row::amount).sum();
            final int amount = Math.min(row.amount(), Math.max(0, body.getOrDefault(row.item(), 0) - toPlayers));
            final Optional<WorldPosition> chest = chest(row.chest());
            if (amount > 0 && chest.isPresent()) {
                deposits.add(new Deposit(row.identityId(), chest.orElseThrow(), row.item(), amount));
            } else if (amount == 0) {
                // Nothing of it is carried beyond what the character owes players: a player's debt comes before its store's, so
                // what it carries of the item goes to the player and the store's row is closed.
                try {
                    this.apply(List.of(new Step(row, true)));
                    this.logger.info("Character " + row.identityId() + " carries none of the store's " + row.amount() + " " + row.item().value()
                        + " beyond " + toPlayers + " it owes players, who come first; nothing is put back.");
                } catch (IOException failure) {
                    this.logger.warning("A store debt was not closed (" + failure.getMessage() + ").");
                }
            }
        }
        return deposits;
    }

    /** Closes what a deposit put back in a chest. */
    void deposited(final UUID identityId, final ItemKey item, final int moved) throws IOException {
        this.apply(depositSteps(identityId, item, moved, Optional.empty()));
    }

    private List<Step> depositSteps(UUID identityId, ItemKey item, int moved, Optional<String> chest) {
        int left = moved;
        final List<Step> steps = new ArrayList<>();
        for (Row row : this.rows.values()) {
            if (left > 0 && row.identityId().equals(identityId) && row.playerId().isEmpty() && row.state() == State.OWED
                    && row.item().equals(item) && chest.map(row.chest()::equals).orElse(true)) {
                final int taken = Math.min(left, row.amount());
                left -= taken;
                steps.add(taken == row.amount() ? new Step(row, true) : new Step(row.withAmount(row.amount() - taken), false));
            }
        }
        return steps;
    }

    // --- settling ------------------------------------------------------------------------------------------------------

    /**
     * Settles every pending row Core and the pockets can decide now, and ends a hire left earning by a crash.
     *
     * @param core what Core says of an exchange
     * @param body what a character's body carries now, empty while it cannot be read
     */
    void settle(final Function<ExchangeRequestId, Settled> core, final Function<UUID, Optional<Map<ItemKey, Integer>>> body) {
        final Map<ExchangeRequestId, Settled> answers = new HashMap<>();
        for (Row row : List.copyOf(this.rows.values())) {
            if (row.exchange().isPresent() && row.state() != State.OWED && this.rows.containsKey(row.id())) {
                final Settled answer = answers.computeIfAbsent(row.exchange().orElseThrow(), core);
                this.settled(row.exchange().orElseThrow(), answer, body);
            }
        }
        // A character may have died and its debt rows gone while Core still settles the physical return.
        for (ExchangeRequestId exchange : this.returns.pendingExchanges()) {
            this.settled(exchange, answers.computeIfAbsent(exchange, core), body);
        }
        final long now = this.clock.getAsLong();
        for (Row row : List.copyOf(this.rows.values())) {
            if (row.purpose() == Purpose.PAY && row.state() == State.OWED && row.hireFromMillis() > 0L
                && !row.request().map(this::requestLive).orElse(false)) {
                // A hire earning with no live request: the server stopped or crashed mid-hire with no end written. It counts as
                // the village's end, the downtime unserved (Minds, as director, 2026-11-15).
                final int owed = unserved(row, row.servedUntilMillis());
                try {
                    this.apply(List.of(owed > 0 ? new Step(row.withAmount(owed).withHire(0L, 0L, 0L, false), false) : new Step(row, true)));
                    this.logger.info("A hire of player " + row.playerId().orElse(null) + " ended with no end written; " + owed + " of its "
                        + row.amount() + " " + row.item().value() + " pay is owed back for the time not served.");
                } catch (IOException failure) {
                    this.logger.warning("A hire left running was not ended (" + failure.getMessage() + ").");
                }
            }
        }
    }

    /**
     * Settles one exchange's pending rows by Core's answer.
     *
     * @param exchange Core's exchange
     * @param answer what Core says of it
     * @param body what a character's body carries now, empty while it cannot be read
     */
    void settled(final ExchangeRequestId exchange, final Settled answer, final Function<UUID, Optional<Map<ItemKey, Integer>>> body) {
        if (answer == Settled.UNKNOWN) {
            return;
        }
        final List<Row> pending = this.rows.values().stream().filter(row -> row.exchange().equals(Optional.of(exchange)) && row.state() != State.OWED)
            .toList();
        if(answer==Settled.REVIEW&&this.uiRecovery!=null&&pending.stream().anyMatch(row->row.playerId().isPresent()
            &&row.request().map(request->!this.uiRecovery.allowsLegacyReview(request)).orElse(true))) {
            if(this.uiReviewWarnings.add(exchange)) {this.logger.warning("Exchange "+exchange.value()+" review waits for original native UI input/return facts; actor stock cannot authorize a second player credit.");}
            return;
        }
        if ((!this.returns.readable() || !this.craftsReadable || !this.craftTasksReadable.getAsBoolean()) && pending.stream().anyMatch(row -> row.state() == State.PENDING_OUT)) {
            if (this.unreadableReturnWarnings.add(exchange)) {
                this.logger.warning("Exchange " + exchange.value() + " outgoing settlement waits: the return journal is unavailable; known debts remain reserved.");
            }
            return;
        }
        final List<Step> steps = new ArrayList<>();
        final Map<UUID, Map<ItemKey, Integer>> pockets = new HashMap<>();
        for (Row row : pending) {
            final boolean in = row.state() == State.PENDING_IN;
            if (answer == Settled.MOVED) {
                steps.add(in ? new Step(owedIn(row), false) : new Step(row, true));
            } else if (answer == Settled.NOT_MOVED) {
                steps.add(in ? new Step(row, true) : new Step(row.withState(State.OWED, Optional.empty()), false));
            } else {
                // For review: the pockets decide, never beyond the row, so no stock of the resident's or the village's own is
                // taken for the player's.
                final Optional<Map<ItemKey, Integer>> read = pockets.containsKey(row.identityId()) ? Optional.of(pockets.get(row.identityId()))
                    : body.apply(row.identityId());
                if (read.isEmpty()) {
                    return;
                }
                // Less what the character's other rows of the item stand for, so the same goods back no two debts (villagers-review
                // on fbe5197, 3).
                final Map<ItemKey, Integer> left = pockets.computeIfAbsent(row.identityId(), ignored -> {
                    final Map<ItemKey, Integer> free = new HashMap<>(read.orElseThrow());
                    this.rows.values().stream().filter(other -> other.identityId().equals(row.identityId())
                        && !other.exchange().equals(Optional.of(exchange)))
                        .forEach(other -> free.merge(other.item(), -other.amount(), Integer::sum));
                    return free;
                });
                final int carried = Math.min(row.amount(), left.getOrDefault(row.item(), 0));
                left.merge(row.item(), -carried, Integer::sum);
                if (carried == 0) {
                    steps.add(new Step(row, true));
                } else {
                    final Row kept = in ? owedIn(row) : row.withState(State.OWED, Optional.empty());
                    steps.add(new Step(carried == row.amount() ? kept : kept.withAmount(carried), false));
                }
                this.logger.warning("Core cannot say whether exchange " + exchange.value() + " moved " + row.amount() + " " + row.item().value()
                    + " of player " + row.playerId().orElse(null) + " (" + row.state() + "); the resident carries " + carried + " of them, now "
                    + (carried > 0 ? "owed to the player" : "closed") + ". An operator may want to check this.");
            }
        }
        try {
            this.apply(steps, this.returns.settling(exchange, answer, pending, this.clock.getAsLong()));
            this.returns.finished(exchange);
        } catch (IOException failure) {
            this.logger.warning("Exchange " + exchange.value() + " was not settled (" + failure.getMessage() + "); it is tried again.");
        }
    }

    /** A pending row coming in, now that it moved: owed; a hire's pay that moved after its hire ended owed whole. */
    private static Row owedIn(final Row row) {
        return row.withState(State.OWED, Optional.empty());
    }

    // --- reads ---------------------------------------------------------------------------------------------------------

    /**
     * @param identityId a character
     * @return what it owes, left out of every Villagers read of its pockets: rows pending either way, and owed rows of no live
     *     request
     */
    /** Material-spending permissions require the same complete accounting knowledge as outgoing goods. */
    boolean materialUseReadable() {return this.returns.readable()&&this.craftsReadable&&this.craftTasksReadable.getAsBoolean();}

    private java.util.function.Function<UUID, Map<ItemKey, Integer>> storeReserve = ignored -> Map.of();

    /** Includes native store cargo in ordinary spending and food rules until its original disposition is known. */
    void storeReserve(java.util.function.Function<UUID, Map<ItemKey, Integer>> amounts) {
        this.storeReserve = Objects.requireNonNull(amounts);
    }

    void storeReserveChanged(UUID identity) { changed.accept(Set.of(identity)); }

    Map<ItemKey, Integer> hidden(final UUID identityId) {
        final Map<ItemKey, Integer> hidden = new HashMap<>(storeReserve.apply(identityId));
        for (Row row : this.rows.values()) {
            if (row.identityId().equals(identityId)
                && (row.state() != State.OWED || !row.request().map(this.live::test).orElse(false)
                    || row.request().map(this.unresolvedCraft::test).orElse(false))) {
                hidden.merge(row.item(), row.amount(), Integer::sum);
            }
        }
        return hidden;
    }

    /** @return what a character owes a player now, owed rows only, for tests and the operator */
    Map<ItemKey, Integer> owedTo(final UUID identityId, final Optional<UUID> playerId) {
        final Map<ItemKey, Integer> owed = new LinkedHashMap<>();
        this.rows.values().stream().filter(row -> row.identityId().equals(identityId) && row.playerId().equals(playerId) && row.state() == State.OWED)
            .forEach(row -> owed.merge(row.item(), row.amount(), Integer::sum));
        return owed;
    }

    /** @return every row, for tests and the operator */
    List<Row> rows() {
        return List.copyOf(this.rows.values());
    }

    /**
     * Deletes a character's rows: it died or was replaced, and its body dropped what it carried.
     *
     * @param identityId the character
     */
    void forget(final UUID identityId) {
        final List<Step> steps = this.rows.values().stream().filter(row -> row.identityId().equals(identityId)).map(row -> new Step(row, true))
            .toList();
        if (steps.isEmpty()) {
            return;
        }
        try {
            this.apply(steps);
            this.logger.info("Character " + identityId + " is gone; " + steps.size() + " line(s) it owed are closed, its body having dropped"
                + " what it carried.");
        } catch (IOException failure) {
            this.logger.warning("What character " + identityId + " owed was not closed (" + failure.getMessage() + ").");
        }
    }

    /**
     * Says what food a character carries or is being handed that is a player's, for Core's food reserve: its player rows in
     * a food, coming in, owed or going out. A row coming in counts too, so food Core moved in before the pass that books it
     * is kept from the reflex as well (villagers-review on bede5a2, 3): a reserve is only a floor, and one above what the
     * body carries keeps back only that food. The store's goods are the village's and are never reserved. A live request's
     * own rows count too, though reads still show them to that request's owner ({@link #hidden}): the reflex is not its
     * owner. At most {@link #RESERVE_KEYS} foods, the largest debts first, each at most {@link #RESERVE_MAX}, as Core
     * takes it.
     *
     * @param identityId the character
     * @param foods the items that are food
     * @return the counts the eating reflex must leave, empty for none
     */
    Map<ItemKey, Integer> foodOwed(final UUID identityId, final Set<ItemKey> foods) {
        final Map<ItemKey, Integer> owed = new HashMap<>();
        for (Row row : this.rows.values()) {
            if (row.identityId().equals(identityId) && row.playerId().isPresent() && foods.contains(row.item())) {
                owed.merge(row.item(), row.amount(), Integer::sum);
            }
        }
        storeReserve.apply(identityId).forEach((item, amount) -> {
            if (foods.contains(item)) { owed.merge(item, amount, Math::addExact); }
        });
        final Map<ItemKey, Integer> reserve = new LinkedHashMap<>();
        owed.entrySet().stream().sorted(Map.Entry.<ItemKey, Integer>comparingByValue().reversed()).limit(RESERVE_KEYS)
            .forEach(entry -> reserve.put(entry.getKey(), Math.min(RESERVE_MAX, entry.getValue())));
        return reserve;
    }

    /**
     * @param identityId the character
     * @param foods the items that are food
     * @return the food it owes each player, as {@link #foodOwed} counts it, for the line said when a reserve is dropped
     */
    Map<UUID, Map<ItemKey, Integer>> foodOwedByPlayer(final UUID identityId, final Set<ItemKey> foods) {
        final Map<UUID, Map<ItemKey, Integer>> owed = new LinkedHashMap<>();
        for (Row row : this.rows.values()) {
            if (row.identityId().equals(identityId) && row.playerId().isPresent() && foods.contains(row.item())) {
                owed.computeIfAbsent(row.playerId().orElseThrow(), ignored -> new LinkedHashMap<>()).merge(row.item(), row.amount(), Integer::sum);
            }
        }
        return owed;
    }

    /** @return every character that has a row now */
    Set<UUID> identities() {
        final Set<UUID> identities = new java.util.HashSet<>();
        this.rows.values().forEach(row -> identities.add(row.identityId()));
        return identities;
    }

    /** @param changed told, after each committed change, which characters' rows it touched */
    void changes(final java.util.function.Consumer<Set<UUID>> changed) {
        this.changed = Objects.requireNonNull(changed, "changed");
    }

    /** Writes a change in one transaction, then applies it to memory: a failed write changes nothing. */
    private void apply(final List<Step> steps) throws IOException {
        this.apply(steps, List.of());
    }

    private void apply(final List<Step> steps, final List<VillagerReturnCredits.Change> returns) throws IOException {
        if (steps.isEmpty() && returns.isEmpty()) {
            return;
        }
        if (returns.isEmpty()) {
            this.store.change(steps);
        } else {
            this.store.change(steps, returns);
        }
        this.returns.committed(returns);
        this.remember(steps);
    }

    private void remember(final List<Step> steps) {
        final Set<UUID> touched = new java.util.HashSet<>();
        for (Step step : steps) {
            touched.add(step.row().identityId());
            if (step.delete()) {
                this.rows.remove(step.row().id());
            } else {
                this.rows.put(step.row().id(), step.row());
            }
        }
        this.changed.accept(Set.copyOf(touched));
    }

    private List<Row> requestRows(final VillagerRequestId requestId) {
        return this.rows.values().stream().filter(row -> row.request().equals(Optional.of(requestId))).toList();
    }

    /** The share of a hire's pay not served by a time, rounded down. */
    private static int unserved(final Row row, final long at) {
        final long length = Math.max(1L, row.hireToMillis() - row.hireFromMillis());
        final double fraction = Math.max(0.0D, Math.min(1.0D, (double) (row.hireToMillis() - at) / length));
        return (int) Math.floor(row.amount() * fraction);
    }

    private static String chestKey(final WorldPosition chest) {
        return chest.worldId() + "|" + chest.worldKey() + "|" + chest.x() + "|" + chest.y() + "|" + chest.z();
    }

    private static Optional<WorldPosition> chest(final String key) {
        final String[] parts = key.split("\\|");
        if (parts.length != 5) {
            return Optional.empty();
        }
        try {
            return Optional.of(new WorldPosition(UUID.fromString(parts[0]), parts[1], Double.parseDouble(parts[2]), Double.parseDouble(parts[3]),
                Double.parseDouble(parts[4]), 0.0F, 0.0F));
        } catch (IllegalArgumentException failure) {
            return Optional.empty();
        }
    }
}
