package ai.epic.villagers.economy;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.economy.EconomySnapshot;
import ai.epic.core.api.economy.ValueKey;
import ai.epic.core.api.inventory.ItemKey;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * What things are worth to Villagers, read from Core's economy service (Core API 2.120, {@code EpicAiCoreApi.economy()};
 * "Core owns what things are worth, how that moves with the economy, and every setting that scales a
 * price. Consumers still decide every trade, offer and gift"). It replaces the trade catalog Villagers carried and the
 * read of Guilds' prices: every value and every factor now comes from one Core snapshot, and Villagers applies them
 * itself, rounding as before.
 *
 * <p>{@link #now} gives one {@link Valuation} a server tick: the snapshot read at the first call of a tick is used by
 * every call in it, so one decision (a quote, an appraisal, a neighbour's bargain, a trader's load) never mixes two of
 * Core's generations. A valuation is a value per item ({@link Valuation#perItem}, in Core's abstract unit, one diamond at
 * base), the roles that make each item ({@link VillagerItemMakers}) and the nine {@link VillagerTradeTerms}.</p>
 *
 * <p>It fails closed (Core's {@code economy-service.md}, section 10): when the snapshot is refused or any of the nine
 * factors is missing, {@link #now} is empty, and its callers make no price list, refuse a quote or a {@code TRADE}
 * ({@code economy_unavailable}), strike no neighbour deal and plan no trader's buying; gifts, relief and all work go on.
 * That is said once, and once again when the economy is back. An item without a row in Core's catalog is unpriced, as
 * before. Nothing is reported to Core: residents' trades with players settle through Core's exchange, which Core counts
 * itself. Server-thread use; the cache is not shared across threads.</p>
 */
public final class VillagerTradeValues {
    /** The refusal code a priced request gets while the economy cannot be read. */
    public static final String UNAVAILABLE = "economy_unavailable";

    private final Supplier<ApiResult<EconomySnapshot>> snapshots;
    private final LongSupplier tick;
    private final VillagerItemMakers makers;
    private final Logger logger;
    private long readTick = Long.MIN_VALUE;
    private Optional<Valuation> read = Optional.empty();
    /** Whether the economy was last found unavailable, so each change is said once. */
    private boolean unavailableSaid;

    /**
     * @param snapshots Core's {@code economy().snapshot()}
     * @param tick the server tick, for one read a tick
     * @param makers which roles make which item
     * @param logger where the economy's loss and return are said
     */
    public VillagerTradeValues(
        final Supplier<ApiResult<EconomySnapshot>> snapshots,
        final LongSupplier tick,
        final VillagerItemMakers makers,
        final Logger logger
    ) {
        this.snapshots = Objects.requireNonNull(snapshots, "snapshots");
        this.tick = Objects.requireNonNull(tick, "tick");
        this.makers = Objects.requireNonNull(makers, "makers");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @return this tick's valuation, empty while Core's economy or a factor of Villagers' cannot be read */
    public Optional<Valuation> now() {
        final long current = this.tick.getAsLong();
        if (current == this.readTick) {
            return this.read;
        }
        this.readTick = current;
        final ApiResult<EconomySnapshot> result = this.snapshots.get();
        final Optional<EconomySnapshot> snapshot = result.succeeded() ? result.value() : Optional.empty();
        final Optional<VillagerTradeTerms> terms = snapshot.flatMap(VillagerTradeTerms::read);
        this.read = terms.map(found -> new Valuation(snapshot.orElseThrow(), found, this.makers));
        if (this.read.isEmpty() && !this.unavailableSaid) {
            this.unavailableSaid = true;
            this.logger.warning("Core's economy cannot be read (" + (snapshot.isEmpty() ? result.code() : "a villagers.* factor is missing")
                + "): residents make no priced trade, with players or each other, until it can; gifts, relief and work go on.");
        } else if (this.read.isPresent() && this.unavailableSaid) {
            this.unavailableSaid = false;
            this.logger.info("Core's economy can be read again: residents price their trades.");
        }
        return this.read;
    }

    /**
     * One decision's reading of what things are worth.
     *
     * @param snapshot Core's economy at that moment
     * @param terms Villagers' nine factors from it
     * @param makers which roles make which item
     */
    public record Valuation(EconomySnapshot snapshot, VillagerTradeTerms terms, VillagerItemMakers makers) {
        /** Requires every part. */
        public Valuation {
            Objects.requireNonNull(snapshot, "snapshot");
            Objects.requireNonNull(terms, "terms");
            Objects.requireNonNull(makers, "makers");
        }

        /**
         * @param item an item
         * @return its current value per one in Core's unit, empty when Core's catalog does not price it
         */
        public OptionalDouble perItem(final ItemKey item) {
            return this.snapshot.value(ValueKey.of(item));
        }

        /**
         * @param item an item
         * @return whether Core's catalog prices it
         */
        public boolean priced(final ItemKey item) {
            return this.perItem(item).isPresent();
        }

        /**
         * @param item an item
         * @return the roles that make it
         */
        public Set<String> makers(final ItemKey item) {
            return this.makers.of(item);
        }
    }
}
