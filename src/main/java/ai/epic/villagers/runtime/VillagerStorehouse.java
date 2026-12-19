package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.role.VillagerGuardKit;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.inventory.ItemStack;

/**
 * Lets residents take what they need from their village's chests (residents get
 * what they lack from a village storehouse that producers fill, and from each other).
 *
 * <p>A village's storehouse is every chest or barrel Villagers' feature survey catalogued as its
 * storage ({@link VillagerVillageFeatureCatalog#features}, {@code STORAGE}); farmers, foresters and
 * keepers already put their surplus there. Every {@link #CHECK_PERIOD_TICKS} at most one resident
 * starts a withdrawal: residents are taken in turn, each awake, standing in a world, driven by no
 * other owner, and of a village that is not alarmed. For its wishes, needs before wants, the
 * nearest of its village's chests whose contents ({@link ContentsReader}, read through Paper in
 * loaded chunks only) hold an item the wish accepts, preferred first, is chosen; a want takes only what
 * the village's chests hold above what its neighbours' open needs still lack ({@link #aboveNeeds}; Minds,
 * 2026-11-13), and says once what need it waits behind; and no want is served before the crafters' orders are taken
 * ({@link #wantsAfter}). One at the edge of starving fetches food only; one on a break for hunger short of it, food
 * first and then its own food work ({@link #foodWorkFor}). The resident
 * may also carry one stocked sword for a guard the reconciler still shelters unarmed. Its own
 * urgent food takes priority. The claimed sword counts toward the named guard's need until the
 * transfer ends; only the real carried item can wake the guard for the ordinary neighbour handover.
 * The resident takes as many as the wish still misses, at most what the chest holds less what residents already
 * on their way have claimed from it (live 2026-10-23: six residents went for one chest's 12 loaves), through Core
 * ({@code inventory().submitContainerTransfer}, {@code WITHDRAW}; Core walks it to the chest). Its
 * patrol or feature visit is ended first ({@code release}), since Core takes one route per actor.
 * The transfer's end comes from {@link VillagerWorkOutcomes}; the resident is driven until then or
 * {@link #TRANSFER_TIMEOUT_TICKS}, and then waits {@link #AFTER_WITHDRAWAL_TICKS} so its wishlist
 * shows what it took before it takes more; one Core refused waits {@link #AFTER_REFUSAL_TICKS}. Each
 * withdrawal's start, a refusal and an end without the item are logged. An immediate missing-standpoint refusal
 * shares the feature cooldown with a chest Core could not
 * walk to, or whose transfer Core had not ended by the timeout, is passed over a while
 * ({@link VillagerVillageFeatureCatalog#unreachable}) and named in a warning, unless the resident is
 * no longer observed (it died or was replaced on its way, which says nothing about the chest). When another owner, such as a conversation
 * hold, takes a resident on its way, {@link #preempt} cancels the transfer in Core (API 2.104) and
 * frees the resident at once, the chest not passed over; a transfer Core is already committing
 * finishes as usual. A cooking order can give up its own pending ingredient withdrawal when
 * a resident needs the raw food, using the original trip recorded at admission. A weapon or piece of armour a crafter
 * made for one resident and put into a chest is served to that resident alone while it wishes for it
 * ({@link #madeGear}, {@link VillagerMadeGearShelf}; "Night guards first"); another resident whose
 * wish it would fill says once that it waits. A building need (the wall, a repair, a crafter's materials for anything
 * but a stone pickaxe) leaves in the chests the stone for each miner's open need for a pickaxe of stone or better
 * ({@link #keptForPickaxes}), so the crafter's stone pickaxe order, which a miner's trip for iron waits on, finds it. Server-thread only.</p>
 */
public final class VillagerStorehouse {
    static final long CHECK_PERIOD_TICKS = VillagerWorkRounds.PERIOD_TICKS;
    /** The stones a stone pickaxe is made of, any one of which fills its recipe. */
    static final Set<ItemKey> PICKAXE_STONE = Set.of(new ItemKey("minecraft:cobblestone"), new ItemKey("minecraft:cobbled_deepslate"),
        new ItemKey("minecraft:blackstone"));
    private static final ItemKey STONE_PICKAXE = new ItemKey("minecraft:stone_pickaxe");
    /** How many stones one stone pickaxe takes. */
    static final int STONE_PER_PICKAXE = 3;
    /** Items one withdrawal asks for at most: a stack. */
    static final int MAX_ITEMS_PER_TRIP = 64;
    /**
     * How long a withdrawal is followed: Core walks the resident to the chest, which can take up to
     * its three-minute approach (live 2026-10-28: at 600 ticks withdrawals across villages ended
     * timed_out mid-walk, the walk went on holding the resident, and the next was refused).
     */
    static final long TRANSFER_TIMEOUT_TICKS = 3_600L;
    /** How long a resident waits after a withdrawal, so its wishlist catches up before the next. */
    static final long AFTER_WITHDRAWAL_TICKS = VillagerWishlists.REFRESH_TICKS;
    /** Ticks a resident whose withdrawal Core refused waits before it is asked again. */
    static final long AFTER_REFUSAL_TICKS = 400L;

    /** Reads a container block's contents, replaceable in tests. */
    @FunctionalInterface
    public interface ContentsReader {
        /** @return item counts in the container, empty when it is not loaded or not a container; ask {@link #loaded} to tell the two */
        Map<ItemKey, Integer> contents(World world, int x, int y, int z);

        /**
         * @return whether the container's chunk is loaded, so that {@link #contents} is a reading and not merely empty;
         *     a reader over a fixed set of contents, as in tests, is always loaded
         */
        default boolean loaded(final World world, final int x, final int y, final int z) {
            return true;
        }
    }

    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final ContentsReader contents;
    private final Function<ActorId, ApiResult<List<VillagerWish>>> wishes;
    /** Supplies the wish owner with a way to cancel only its original, still pending withdrawal. */
    @FunctionalInterface
    interface WithdrawalStarted {
        void accept(ActorId actor, VillagerWish wish, java.util.function.LongConsumer cancelOriginal);
    }

    private WithdrawalStarted withdrawalStarted = (actor, wish, cancel) -> { };

    void onWithdrawalStarted(final WithdrawalStarted listener) {
        this.withdrawalStarted = Objects.requireNonNull(listener);
    }

    private Supplier<Set<ActorId>> shelteredGuards = Set::of;

    /** Supplies the original guard identities the reconciler currently keeps in unarmed shelter. */
    void supplyShelteredGuards(final Supplier<Set<ActorId>> sheltered) {
        this.shelteredGuards = Objects.requireNonNull(sheltered);
    }

    /** The made gear a chest keeps for the resident it was made for; none until the host connects the crafters'. */
    private VillagerMadeGearShelf madeGear = new VillagerMadeGearShelf();
    /** Each resident's wish said to wait for a piece kept for another, so the line is said once while the piece is kept. */
    private final Set<KeptWait> keptSaid = new HashSet<>();

    /** A resident whose wish a chest's piece would fill, were it not kept for the resident it was made for. */
    private record KeptWait(ActorId taker, String chest, ItemKey item, ActorId madeFor) {
    }

    /**
     * Connects the crafters' record of the weapons and armour they made for a named resident and stored: such a piece
     * is served to that resident alone ("Night guards first": "Gear made for a guard is handed to
     * that guard"). Live 2026-11-29 on the test server: boots and a helmet made for a night guard were taken from the chest by
     * the first day guard to reach it.
     */
    void madeGear(final VillagerMadeGearShelf shelf) {
        this.madeGear = Objects.requireNonNull(shelf, "shelf");
    }

    private final Consumer<ActorId> release;
    private final Logger logger;
    private final Map<ActorId, Withdrawal> withdrawals = new HashMap<>();
    /** When each resident's turn last found nothing in the chests for its wishes. */
    private final Map<ActorId, Long> unservedAt = new HashMap<>();
    /** Whether a resident is on a break for hunger, eating, starving or at the edge. */
    private java.util.function.Predicate<ActorId> onAHungerBreak = actorId -> false;
    /** Whether a resident is at the edge of starving, which fetches food and nothing else. */
    private java.util.function.Predicate<ActorId> atTheEdge = actorId -> false;
    /** Whether a wish of a resident is for its own food work: a farmer's hoe, or the materials of a hoe or bread it makes. */
    private java.util.function.BiPredicate<ActorId, VillagerWish> foodWork = (actorId, wish) -> false;
    /** Whether the crafters' orders have been taken since their state was last cleared; until then no want is served. */
    private java.util.function.Predicate<VillagerResidentView> buildingOnSite = resident -> false;
    private java.util.function.BooleanSupplier ordersTaken = () -> true;
    private final Map<ActorId, Long> restUntil = new HashMap<>();
    /** The want and the need it waits behind last said for each resident, so the line is said once. */
    private final Map<ActorId, String> waitSaid = new HashMap<>();
    final VillagerWorkRounds workRound = new VillagerWorkRounds(VillagerWorkRounds.Duty.STOREHOUSE);
    private int cursor;

    /**
     * Creates the owner.
     *
     * @param inventory Core inventory, for the transfer
     * @param outcomes transfer ends learned from Core events
     * @param catalog the villages' features, their storage among them
     * @param contents reads a chest's contents
     * @param wishes each resident's wishlist
     * @param release ends a resident's patrol or feature visit before its walk to a chest
     * @param logger plugin logger
     */
    public VillagerStorehouse(
        final InventoryService inventory,
        final VillagerWorkOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog,
        final ContentsReader contents,
        final Function<ActorId, ApiResult<List<VillagerWish>>> wishes,
        final Consumer<ActorId> release,
        final Logger logger
    ) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.contents = Objects.requireNonNull(contents, "contents");
        this.wishes = Objects.requireNonNull(wishes, "wishes");
        this.release = Objects.requireNonNull(release, "release");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @return the production reader over Paper containers in loaded chunks */
    public static ContentsReader paper() {
        return new ContentsReader() {
            @Override
            public Map<ItemKey, Integer> contents(final World world, final int x, final int y, final int z) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                    return Map.of();
                }
                final BlockState state = world.getBlockAt(x, y, z).getState(false);
                if (!(state instanceof Container container)) {
                    return Map.of();
                }
                final Map<ItemKey, Integer> counts = new HashMap<>();
                for (ItemStack stack : container.getInventory().getContents()) {
                    if (stack != null && !stack.isEmpty()) {
                        counts.merge(new ItemKey(stack.getType().getKey().toString()), stack.getAmount(), Integer::sum);
                    }
                }
                return Map.copyOf(counts);
            }

            @Override
            public boolean loaded(final World world, final int x, final int y, final int z) {
                return world.isChunkLoaded(x >> 4, z >> 4);
            }
        };
    }

    /** Checks current, unreserved stock in any usable loaded chest without starting a withdrawal. */
    boolean hasAvailable(final VillagerResidentView resident, final List<ItemKey> accepted) {
        for (final var chest : this.catalog.features(resident.villageKey(), VillagerVillageFeatureKind.STORAGE)) {
            if (!chest.worldId().equals(resident.world().getUID()) || this.catalog.passedOver(chest)
                || !this.contents.loaded(resident.world(), chest.x(), chest.y(), chest.z())) {
                continue;
            }
            final var counts = this.contents.contents(resident.world(), chest.x(), chest.y(), chest.z());
            final String at = chest.x() + "," + chest.y() + "," + chest.z();
            if (accepted.stream().anyMatch(item -> counts.getOrDefault(item, 0) > this.reserved(at, item))) {
                return true;
            }
        }
        return false;
    }

    /** Runs a storehouse pass while both parties of existing exchanges remain reserved. */
    void tickWithExchangeHolds(final long tick, final VillagerResidentCapture capture, final Set<String> alarmed,
                               final Set<ActorId> busy, final Set<ActorId> gifts, final Set<ActorId> trades) {
        final var held = new java.util.HashSet<>(busy);
        held.addAll(gifts);
        held.addAll(trades);
        this.tick(tick, capture, alarmed, held);
    }

    /**
     * Ends finished withdrawals and, once a check is due, starts at most one.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives now
     */
    public void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> busy
    ) {
        if (!capture.complete()) {
            return;
        }
        final Set<ActorId> sheltered = this.shelteredGuards.get();
        for (Map.Entry<ActorId, Withdrawal> entry : Map.copyOf(this.withdrawals).entrySet()) {
            final Withdrawal withdrawal = entry.getValue();
            final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(withdrawal.request());
            if (outcome.isEmpty() && !withdrawal.beneficiary().equals(entry.getKey())
                && (!sheltered.contains(withdrawal.beneficiary()) || this.onAHungerBreak.test(entry.getKey()) || this.atTheEdge.test(entry.getKey())
                    || this.atTheEdge.test(withdrawal.beneficiary())
                    || capture.byActor(entry.getKey()).filter(view -> view.phase() == VillagerDailyPhase.ACTIVE
                        && !alarmed.contains(view.villageKey())).isEmpty())
                && this.cancel(entry.getKey(), withdrawal, currentTick, "the sheltered guard's supply trip ended")) {
                continue;
            }
            if (outcome.isPresent() || currentTick >= withdrawal.startedTick() + TRANSFER_TIMEOUT_TICKS) {
                if (!outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
                    // Withdrawals that end without the item repeat unseen otherwise (live 2026-10-28), and a chest
                    // Core could not walk to is passed over a while (live: a chest in an unloaded chunk was tried
                    // every five seconds).
                    // A transfer still unended after its timeout means Core could not get the resident there either
                    // (live 2026-11-11: a miner was kept on chest trips for minutes after the villages were unparked).
                    // Core's own approach limit ends as approach_timed_out, not approach_failed (live 2026-11-11: four
                    // residents each spent Core's 180 seconds on one chest and none passed it over).
                    // A walker that died or was replaced on its way says nothing about the chest (live 2026-11-11: a
                    // resident burned mid-trip, Core ended its transfer approach_lost, and the chest was passed over).
                    final boolean unreachable = capture.byActor(entry.getKey()).isPresent()
                        && (outcome.isEmpty() || approachEnded(outcome.orElseThrow().code()));
                    if (unreachable) {
                        this.catalog.unreachable(withdrawal.feature());
                    }
                    // A chest nobody can walk to is a defect in the survey or in Core's routing, so it is a warning,
                    // which the activity log's switch does not hide.
                    this.logger.log(unreachable ? java.util.logging.Level.WARNING : java.util.logging.Level.INFO,
                        "Storehouse withdrawal of " + withdrawal.item().value() + " from " + withdrawal.chest()
                        + " ended without it: " + outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out") + ".");
                }
                this.outcomes.forget(withdrawal.request());
                this.withdrawals.remove(entry.getKey());
                this.restUntil.put(entry.getKey(), currentTick + AFTER_WITHDRAWAL_TICKS);
            }
        }
        this.restUntil.values().removeIf(until -> until <= currentTick);
        if (!this.workRound.due(currentTick)) {
            return;
        }
        final List<VillagerResidentView> candidates = capture.residents().stream()
            .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && view.position() != null)
            .filter(view -> !alarmed.contains(view.villageKey()))
            .filter(view -> !busy.contains(view.actorId()) && !this.withdrawals.containsKey(view.actorId()))
            .filter(view -> !this.restUntil.containsKey(view.actorId()))
            .sorted(Comparator.comparing(view -> view.actorId().toString()))
            .toList();
        for (int tried = 0; tried < candidates.size(); tried++) {
            final VillagerResidentView view = candidates.get(Math.floorMod(this.cursor++, candidates.size()));
            if (this.start(view, capture, currentTick, sheltered)) {
                return;
            }
            // "Nothing there for it" is only said of chests that were all read: an unloaded chest is not an empty one.
            if (this.catalog.storageSites(view.villageKey()).stream()
                .allMatch(chest -> chest.walkable() && chest.worldId().equals(view.world().getUID())
                    && this.contents.loaded(view.world(), chest.x(), chest.y(), chest.z()))) {
                this.unservedAt.put(view.actorId(), currentTick);
            }
        }
        this.unservedAt.keySet().removeIf(actorId -> capture.byActor(actorId).isEmpty());
    }

    /**
     * Tells the storehouse who is on a break for hunger. The host lets such a resident through to the storehouse
     * though it is on a break, so that it can fetch food; it is served its food wishes and no other.
     *
     * @param onAHungerBreak whether a resident is eating, starving with nothing to eat, or at the edge of starving
     */
    public void foodOnlyFor(final java.util.function.Predicate<ActorId> onAHungerBreak) {
        this.onAHungerBreak = java.util.Objects.requireNonNull(onAHungerBreak, "onAHungerBreak");
    }

    /**
     * Lets one on a break for hunger who is not at the edge fetch the materials of its own food work after food (Minds,
     * 2026-11-13, as director, under the maintainer's rule that the edge stops all work and food work only short of it: Sandwall's
     * starving crafter could fetch no log for the hoe its farmer needed, with 24 wood in its chests). One at the edge
     * still fetches food and nothing else.
     *
     * @param atTheEdge whether a resident is at the edge of starving
     * @param foodWork whether a wish is for its own food work
     */
    public void foodWorkFor(
        final java.util.function.Predicate<ActorId> atTheEdge, final java.util.function.BiPredicate<ActorId, VillagerWish> foodWork
    ) {
        this.atTheEdge = java.util.Objects.requireNonNull(atTheEdge, "atTheEdge");
        this.foodWork = java.util.Objects.requireNonNull(foodWork, "foodWork");
    }

    /**
     * Serves no want until the crafters' orders have been taken (Minds, 2026-11-13: at the first pass after a start a want
     * took two of Sandwall's logs before its crafter took the hoe order whose need would have held them back).
     *
     * @param taken whether the crafters' orders have been taken since their state was last cleared
     */
    public void wantsAfter(final java.util.function.BooleanSupplier taken) {
        this.ordersTaken = java.util.Objects.requireNonNull(taken, "taken");
    }

    /**
     * @param actorId a resident
     * @return the tick at which its turn last found nothing in the chests for its wishes, {@code Long.MIN_VALUE} if never
     */
    public long unservedAt(final ActorId actorId) {
        return this.unservedAt.getOrDefault(actorId, Long.MIN_VALUE);
    }

    /**
     * @param actorId a resident
     * @return the item its withdrawal under way takes, empty when it fetches nothing now
     */
    public Optional<ItemKey> fetching(final ActorId actorId) {
        return Optional.ofNullable(this.withdrawals.get(actorId)).map(Withdrawal::item);
    }

    /** Returns the identity of the original in-flight withdrawal for a resident on the server thread. */
    Optional<UUID> transferRequest(final ActorId actorId) {
        return Optional.ofNullable(this.withdrawals.get(actorId)).map(Withdrawal::request);
    }

    /** @return residents walking to a chest to take something */
    public Set<ActorId> activeActorIds() {
        return Set.copyOf(this.withdrawals.keySet());
    }

    /**
     * Ends a resident's withdrawal because another owner, such as a conversation hold, now has it:
     * the transfer is cancelled in Core and the resident is free at once, waiting
     * {@link #AFTER_WITHDRAWAL_TICKS} before another, with the chest not passed over. A transfer
     * Core is already committing, or already ended, is left to end as usual on a later pass.
     *
     * @param actorId the resident
     * @param currentTick server tick
     * @return true when a withdrawal was ended
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        return this.cancel(actorId, this.withdrawals.get(actorId), currentTick, "another owner has the resident");
    }

    private boolean cancel(final ActorId actorId, final Withdrawal withdrawal, final long currentTick, final String reason) {
        if (withdrawal == null || this.withdrawals.get(actorId) != withdrawal || this.outcomes.outcome(withdrawal.request()).isPresent()
            || !VillagerCoreCancels.transfer(this.inventory, withdrawal.request())) {
            return false;
        }
        this.outcomes.forget(withdrawal.request());
        this.withdrawals.remove(actorId);
        this.restUntil.put(actorId, currentTick + AFTER_WITHDRAWAL_TICKS);
        this.logger.info("Storehouse withdrawal of " + withdrawal.item().value() + " from " + withdrawal.chest()
            + " cut short: " + reason + ".");
        return true;
    }

    /** Forgets every withdrawal; one already submitted finishes in Core (a park removes the bodies). */
    public void stop() {
        this.withdrawals.values().forEach(withdrawal -> this.outcomes.forget(withdrawal.request()));
        this.withdrawals.clear();
        this.restUntil.clear();
        this.waitSaid.clear();
        this.keptSaid.clear();
        this.workRound.reset();
    }

    /** Supplies the runtime's current, server-thread plot ownership check for new reserve-food trips. */
    void buildingOnSite(final java.util.function.Predicate<VillagerResidentView> check) {
        this.buildingOnSite = java.util.Objects.requireNonNull(check, "check");
    }

    private boolean start(final VillagerResidentView view, final VillagerResidentCapture capture, final long currentTick,
                          final Set<ActorId> sheltered) {
        // One at the edge walks to a chest for food and for nothing else (live 2026-11-13: Reed, at the edge with food 2, was
        // sent 53 blocks for two logs to shut his door with); one on a break for hunger short of the edge for food first and
        // then for its own food work, a farmer's hoe or what a hoe or bread it makes needs, and nothing else.
        final boolean hungry = this.onAHungerBreak.test(view.actorId());
        final boolean wantsServed = this.ordersTaken.getAsBoolean();
        final boolean deferFoodReserve = !hungry && !this.atTheEdge.test(view.actorId()) && this.buildingOnSite.test(view);
        final List<VillagerWish> wished = this.wishes.apply(view.actorId()).value().orElse(List.of()).stream()
            .filter(wish -> this.servable(view.actorId(), wish))
            .filter(wish -> wantsServed || wish.kind() == VillagerWishKind.NEED)
            .filter(wish -> !deferFoodReserve || wish.kind() != VillagerWishKind.WANT || wish.purpose() != VillagerWishPurpose.FOOD)
            .sorted(Comparator.comparing((VillagerWish wish) -> hungry && wish.purpose() == ai.epic.villagers.api.VillagerWishPurpose.FOOD ? 0 : 1)
                .thenComparing(wish -> wish.kind() == VillagerWishKind.NEED ? 0 : 1))
            .toList();
        final Optional<GuardSupply> supply = this.guardSupply(view, capture, sheltered);
        List<VillagerWish> ordered = wished;
        if (supply.isPresent()) {
            var sword = supply.orElseThrow().wish();
            ordered = new ArrayList<>(wished);
            ordered.add(sword);
            // The stable sort preserves the existing order within the resident's own wishes.
            ordered.sort(Comparator.comparingInt(wish -> {
                if (wish.kind() == VillagerWishKind.NEED && wish.purpose() == VillagerWishPurpose.FOOD) return 0;
                return wish == sword ? 1 : 2;
            }));
        }
        if (ordered.isEmpty()) {
            return false;
        }
        final List<VillagerVillageFeatureCatalog.Feature> chests = this.catalog
            .features(view.villageKey(), VillagerVillageFeatureKind.STORAGE).stream()
            .filter(chest -> chest.worldId().equals(view.world().getUID()) && !this.catalog.passedOver(chest))
            .sorted(Comparator.comparingDouble(chest -> chest.target().distanceSquared(view.position())))
            .toList();
        // Read only when a want would take something: what the village's chests hold above its neighbours' open needs.
        Map<ItemKey, Integer> forWants = null;
        Map<ItemKey, String> heldFor = null;
        for (VillagerWish wish : ordered) {
            final boolean forGuard = supply.isPresent() && wish == supply.get().wish();
            for (VillagerVillageFeatureCatalog.Feature chest : chests) {
                final Map<ItemKey, Integer> held = this.contents.contents(view.world(), chest.x(), chest.y(), chest.z());
                final String at = chest.x() + "," + chest.y() + "," + chest.z();
                // What the chest keeps for the resident a crafter made it for is not this one's to take.
                final ActorId taker = forGuard ? supply.orElseThrow().guard().actorId() : view.actorId();
                final Optional<ItemKey> item = wish.accepted().stream()
                    .filter(key -> held.getOrDefault(key, 0) - this.reserved(at, key) - this.madeGear.keptForOthers(taker, at, key) > 0)
                    .findFirst();
                if (item.isEmpty()) {
                    this.waitsForKept(view, capture, taker, wish, held, at);
                    continue;
                }
                // At most one stack a trip: Core commits a transfer within one stack's limit (live 2026-11-13: a withdrawal
                // of dirt ended in Core's "item amount must be within the observed stack limit").
                int amount = Math.min(forGuard ? 1 : MAX_ITEMS_PER_TRIP,
                    Math.min(wish.missing(), held.get(item.orElseThrow()) - this.reserved(at, item.orElseThrow())
                        - this.madeGear.keptForOthers(taker, at, item.orElseThrow())));
                if (amount < 1) {
                    // Others on their way have claimed all of it.
                    continue;
                }
                if (wish.kind() == VillagerWishKind.NEED && wish.purpose() == VillagerWishPurpose.BUILDING && !forStonePickaxe(wish)) {
                    final int keep = this.keptForPickaxes(view, capture, item.orElseThrow());
                    if (keep > 0) {
                        final int spare = this.villageStock(view, item.orElseThrow()) - keep;
                        if (spare < 1) {
                            this.waitsBehind(view, item.orElseThrow(), "a miner's stone pickaxe to dig for iron (" + keep + " kept)");
                            continue;
                        }
                        amount = Math.min(amount, spare);
                    }
                }
                if (wish.kind() != VillagerWishKind.NEED) {
                    // A want takes only what lies above what the village's open needs still lack (Minds, 2026-11-13: twelve
                    // logs reached Sandwall and went to barricade blocks while its crafter's hoe waited on two).
                    if (forWants == null) {
                        heldFor = new HashMap<>();
                        forWants = this.aboveNeeds(view, capture, heldFor, false, Map.of());
                    }
                    final int free = forWants.getOrDefault(item.orElseThrow(), 0);
                    if (free < 1) {
                        this.waitsBehind(view, item.orElseThrow(), heldFor.get(item.orElseThrow()));
                        continue;
                    }
                    amount = Math.min(amount, free);
                }
                if (forGuard && !this.stillNeedsCarrier(supply.orElseThrow().guard(), capture)) {
                    break;
                }
                this.release.accept(view.actorId());
                final ApiResult<ContainerTransferRequestId> submitted = this.inventory.submitContainerTransfer(
                    new ContainerTransferRequest(
                        VillagerOwnership.PLUGIN_KEY, view.actorId(),
                        VillagerWorldPositions.blockCenter(view.world(), chest.x(), chest.y(), chest.z()),
                        ContainerTransferDirection.WITHDRAW, item.orElseThrow(), amount,
                        java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty()
                    )
                );
                final String what = view.resident().identityName() + " " + item.orElseThrow().value() + " x" + amount
                    + " from " + at + (forGuard ? " for sheltered guard " + supply.get().guard().resident().identityName() : "");
                if (submitted.value().isEmpty()) {
                    if ("no_interaction_standpoint".equals(submitted.code())) {
                        this.catalog.unreachable(chest);
                    }
                    // Keep the actor's existing delay before retrying, including transient pressure refusals.
                    this.restUntil.put(view.actorId(), currentTick + AFTER_REFUSAL_TICKS);
                    this.logger.info("Storehouse withdrawal refused for " + what + ": " + submitted.code() + ".");
                    return false;
                }
                // Where it sets out from, so a trip that never arrives can be read (live 2026-11-13: one dirt from a village's
                // own chest ended approach_timed_out after three minutes and no line said where the resident stood).
                this.logger.info("Storehouse withdrawal started for " + what + " (" + wish.reason() + "), setting out from "
                    + view.position().getBlockX() + "," + view.position().getBlockY() + "," + view.position().getBlockZ() + ", "
                    + (int) Math.sqrt(chest.target().distanceSquared(view.position())) + " blocks off.");
                this.waitSaid.remove(view.actorId());
                final UUID request = submitted.value().orElseThrow().value();
                this.outcomes.watch(request);
                final var withdrawal = new Withdrawal(request, currentTick, at, chest, item.orElseThrow(), amount,
                    forGuard ? supply.get().guard().actorId() : view.actorId());
                final ActorId actor = view.actorId();
                this.withdrawals.put(actor, withdrawal);
                if (!forGuard) {
                    this.withdrawalStarted.accept(actor, wish,
                        tick -> this.cancel(actor, withdrawal, tick, "the original cooking ingredient is needed as food"));
                }
                return true;
            }
        }
        return false;
    }

    /** The reconciler alone decides shelter. Only a current first-sword need can be served by a civilian. */
    private Optional<GuardSupply> guardSupply(VillagerResidentView carrier, VillagerResidentCapture capture, Set<ActorId> sheltered) {
        if (sheltered.isEmpty() || VillagerRolePolicyCatalog.isGuardRole(carrier.professionId())
                || this.onAHungerBreak.test(carrier.actorId()) || this.atTheEdge.test(carrier.actorId())) {
            return Optional.empty();
        }
        for (ActorId actor : sheltered.stream().sorted(Comparator.comparing(ActorId::toString)).toList()) {
            var found = capture.byActor(actor);
            if (found.isEmpty()) continue;
            var guard = found.get();
            if (!carrier.villageKey().equals(guard.villageKey()) || !carrier.world().equals(guard.world())
                    || guard.phase() != VillagerDailyPhase.SLEEPING || !VillagerRolePolicyCatalog.isGuardRole(guard.professionId())
                    || this.atTheEdge.test(actor) || this.withdrawals.values().stream().anyMatch(trip -> trip.beneficiary().equals(actor))) {
                continue;
            }
            for (VillagerWish wish : this.wishes.apply(actor).value().orElse(List.of())) {
                if (wish.kind() == VillagerWishKind.NEED && wish.purpose() == VillagerWishPurpose.WEAPON
                        && wish.held() == 0 && VillagerGuardKit.SWORDS.containsAll(wish.accepted())) {
                    return Optional.of(new GuardSupply(guard, wish));
                }
            }
        }
        return Optional.empty();
    }

    /** A completed chest withdrawal or another civilian's new weapon can precede the next shelter capture. */
    private boolean stillNeedsCarrier(VillagerResidentView guard, VillagerResidentCapture capture) {
        for (VillagerResidentView neighbour : capture.residents()) {
            if (guard.villageKey().equals(neighbour.villageKey()) && guard.world().equals(neighbour.world())
                    && (guard.actorId().equals(neighbour.actorId()) || !VillagerRolePolicyCatalog.isGuardRole(neighbour.professionId()))
                    && this.inventory.snapshot(neighbour.actorId()).value()
                        .map(snapshot -> VillagerGuardKit.armed(snapshot.aggregateCounts())).orElse(true)) {
                return false;
            }
        }
        return true;
    }

    /** Real outstanding need of a sheltered guard that cannot walk to a chest itself. */
    private record GuardSupply(VillagerResidentView guard, VillagerWish wish) {}

    /**
     * What of each item a resident's wants may take from its village's chests: what the chests hold, less what residents
     * on their way have claimed, less what the open needs of its neighbours still lack. A need is open while it stands on a
     * resident's wishlist, which lists it only while its owner holds it (a crafter's materials while its order stands), only
     * for a resident the capture still has, and only while the hunger rules would serve it to that resident ({@link #servable}); it counts what it still lacks, less what its resident is already fetching,
     * and is met from the items it accepts in their order, so two logs for a hoe hold back two logs and no more.
     *
     * @param taker the resident whose want would take something
     * @param capture the residents now
     * @param heldFor filled with, for each item held back, the first need it is held for, for the line
     * @param heldStoreGoods original unsold cargo actually held for the store, empty on ordinary chest reads
     * @param takerToo whether the taker's own open needs are held back as well
     * @return item to how many a want may take, village-wide
     */
    /**
     * How many of a pickaxe's stone a builder leaves in the village's chests: {@link #STONE_PER_PICKAXE} for each resident
     * whose miner's need for a pickaxe of stone or better is open. Live 2026-12-01 on the test server: Stonefield's quarry stored
     * cobblestone and a builder took 15 for the wall and a crafter 2 for a sword at once, while Faye's stone pickaxe
     * order for its miner waited on 3; Greywell's order for its miner was dropped as "not in the village" each time, so
     * neither village's miner could set out for iron.
     */
    private int keptForPickaxes(final VillagerResidentView taker, final VillagerResidentCapture capture, final ItemKey item) {
        if (!PICKAXE_STONE.contains(item)) {
            return 0;
        }
        int miners = 0;
        for (VillagerResidentView neighbour : capture.residents()) {
            if (neighbour.villageKey().equals(taker.villageKey()) && this.wishes.apply(neighbour.actorId()).value().orElse(List.of())
                .stream().anyMatch(wish -> wish.kind() == VillagerWishKind.NEED && wish.purpose() == VillagerWishPurpose.TOOL
                    && wish.missing() > 0 && wish.accepted().contains(STONE_PICKAXE))) {
                miners++;
            }
        }
        return miners * STONE_PER_PICKAXE;
    }

    /**
     * Whether a need is a crafter's for the stone of a stone pickaxe ({@link VillagerCrafting#materialWishes} names the
     * goods it makes in its reason), the one need the kept stone is for.
     */
    static boolean forStonePickaxe(final VillagerWish wish) {
        return wish.reason().endsWith(" to make " + STONE_PICKAXE.value());
    }

    /** What the village's chests hold of an item, less what residents on their way have claimed from them. */
    private int villageStock(final VillagerResidentView taker, final ItemKey item) {
        int held = 0;
        for (VillagerVillageFeatureCatalog.Feature chest : this.catalog.features(taker.villageKey(), VillagerVillageFeatureKind.STORAGE)) {
            if (chest.worldId().equals(taker.world().getUID())) {
                final String at = chest.x() + "," + chest.y() + "," + chest.z();
                held += this.contents.contents(taker.world(), chest.x(), chest.y(), chest.z()).getOrDefault(item, 0) - this.reserved(at, item);
            }
        }
        return held;
    }

    private Map<ItemKey, Integer> aboveNeeds(
        final VillagerResidentView taker, final VillagerResidentCapture capture, final Map<ItemKey, String> heldFor,
        final boolean takerToo, final Map<ItemKey,Integer> heldStoreGoods
    ) {
        final Map<ItemKey, Integer> free = new HashMap<>(heldStoreGoods);
        final Set<String> villageChests = new java.util.HashSet<>();
        for (VillagerVillageFeatureCatalog.Feature chest : this.catalog.features(taker.villageKey(), VillagerVillageFeatureKind.STORAGE)) {
            if (!chest.worldId().equals(taker.world().getUID())) {
                continue;
            }
            villageChests.add(chest.x() + "," + chest.y() + "," + chest.z());
            this.contents.contents(taker.world(), chest.x(), chest.y(), chest.z()).forEach((item, count) -> free.merge(item, count, Integer::sum));
        }
        if (!this.madeGear.empty()) {
            // Nor is a piece kept for the resident it was made for anyone else's want or the store's to sell.
            free.replaceAll((item, count) -> count - this.madeGear.keptForOthers(taker.villageKey(), takerToo ? null : taker.actorId(), item));
        }
        Map<ActorId, Withdrawal> fetchingFor = new HashMap<>();
        for (Withdrawal withdrawal : this.withdrawals.values()) {
            if (villageChests.contains(withdrawal.chest())) {
                free.merge(withdrawal.item(), -withdrawal.amount(), Integer::sum);
            }
            fetchingFor.put(withdrawal.beneficiary(), withdrawal);
        }
        for (VillagerResidentView neighbour : capture.residents()) {
            if (!takerToo && neighbour.actorId().equals(taker.actorId()) || !neighbour.villageKey().equals(taker.villageKey())) {
                continue;
            }
            final Withdrawal fetching = fetchingFor.get(neighbour.actorId());
            for (VillagerWish need : this.wishes.apply(neighbour.actorId()).value().orElse(List.of())) {
                // Only a need its resident could be served now holds anything back (Minds, 2026-11-13: a starving smelter's
                // fuel need held logs from a neighbour's barricade though the smelter could fetch none of them).
                if (need.kind() != VillagerWishKind.NEED || !this.servable(neighbour.actorId(), need)) {
                    continue;
                }
                int lacks = need.missing() - (fetching != null && need.accepted().contains(fetching.item()) ? fetching.amount() : 0);
                for (ItemKey item : need.accepted()) {
                    final int taken = Math.min(lacks, Math.max(0, free.getOrDefault(item, 0)));
                    if (taken > 0) {
                        free.merge(item, -taken, Integer::sum);
                        heldFor.putIfAbsent(item, neighbour.resident().identityName() + "'s need (" + need.reason() + ")");
                        lacks -= taken;
                    }
                }
            }
        }
        return free;
    }

    /**
     * What a village's chests may sell a player (Villagers API 3.4, {@link VillagerStoreStock}): what they hold, less what
     * residents on their way have claimed, less what every resident's open need still lacks, the seller's own included.
     *
     * @param seller the resident who would sell
     * @param capture the residents now
     * @return item to how many lie above claims and needs, village-wide
     */
    Map<ItemKey, Integer> forSale(final VillagerResidentView seller, final VillagerResidentCapture capture) {
        return this.aboveNeeds(seller, capture, new HashMap<>(), true, Map.of());
    }

    /** Checks claims and all open needs again with only the original merchant cargo included in raw supply. */
    Map<ItemKey,Integer> forSaleWithCargo(VillagerResidentView seller, VillagerResidentCapture capture,
                                          ai.epic.core.api.trade.ExchangeLine held) {
        return this.aboveNeeds(seller, capture, new HashMap<>(), true, Map.of(held.item(),held.amount()));
    }

    /**
     * Whether the storehouse would serve a wish to its resident now by the hunger rules: food always; at the edge nothing
     * else; on a break for hunger short of the edge its own food work too; fed, anything. Whether it is busy this second
     * does not count.
     */
    private boolean servable(final ActorId actorId, final VillagerWish wish) {
        return wish.purpose() == ai.epic.villagers.api.VillagerWishPurpose.FOOD
            || !this.atTheEdge.test(actorId) && (!this.onAHungerBreak.test(actorId) || this.foodWork.test(actorId, wish));
    }

    /**
     * Says once, while the piece is kept, that a resident's wish waits though a chest holds what would fill it: the piece
     * was made for another resident, who alone takes it while it wishes for it.
     */
    private void waitsForKept(final VillagerResidentView view, final VillagerResidentCapture capture, final ActorId taker,
                              final VillagerWish wish, final Map<ItemKey, Integer> held, final String chest) {
        if (this.madeGear.empty()) {
            this.keptSaid.clear();
            return;
        }
        this.keptSaid.removeIf(said -> !said.madeFor().equals(this.madeGear.keptFor(said.taker(), said.chest(), said.item())));
        for (ItemKey key : wish.accepted()) {
            final ActorId madeFor = held.getOrDefault(key, 0) > 0 ? this.madeGear.keptFor(taker, chest, key) : null;
            if (madeFor != null && this.keptSaid.add(new KeptWait(taker, chest, key, madeFor))) {
                this.logger.info("Storehouse: " + view.resident().identityName() + " leaves the " + key.value() + " in the chest at "
                    + chest + ": it was made for " + capture.byActor(madeFor).map(named -> named.resident().identityName()).orElse("another resident")
                    + ", who alone takes it while it wishes for it (" + wish.reason() + ").");
            }
        }
    }

    /** Says once, not every pass, that a resident's want for an item waits behind a neighbour's need for it. */
    private void waitsBehind(final VillagerResidentView view, final ItemKey item, final String need) {
        if (need == null) {
            return;
        }
        final String said = item.value() + " " + need;
        if (!said.equals(this.waitSaid.put(view.actorId(), said))) {
            this.logger.info("Storehouse: " + view.resident().identityName() + "'s want for " + item.value() + " waits behind " + need
                + ", which the village's chests hold too little for both.");
        }
    }

    /** How many of an item residents already on their way have claimed from a chest. */
    private int reserved(final String chest, final ItemKey item) {
        return this.withdrawals.values().stream()
            .filter(withdrawal -> withdrawal.chest().equals(chest) && withdrawal.item().equals(item))
            .mapToInt(Withdrawal::amount)
            .sum();
    }

    /** One resident's withdrawal in Core: its request, when it began, and what it claimed from which chest, and the resident it serves. */
    private record Withdrawal(
        UUID request, long startedTick, String chest, VillagerVillageFeatureCatalog.Feature feature, ItemKey item, int amount, ActorId beneficiary
    ) {
    }

    /**
     * Whether a failed transfer's code says Core could not bring the resident to the chest
     * ({@code approach_failed_*}, {@code approach_timed_out}, {@code approach_lost_*},
     * {@code approach_refused_*}); a transfer its owner cancelled is not one, and neither is an approach
     * Core refused only for its server-pressure pause ({@code VillagerMutations.paused}), which says nothing
     * about the chest.
     */
    static boolean approachEnded(final String code) {
        return code.contains("approach_") && !code.contains("cancelled") && !VillagerMutations.paused(code);
    }
}
