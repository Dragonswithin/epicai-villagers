package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerHireTerms;
import ai.epic.villagers.api.VillagerHireWork;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.economy.VillagerTradeValues;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.role.VillagerGuardKit;
import ai.epic.villagers.schedule.VillagerDailyWindow;
import ai.epic.villagers.schedule.VillagerScheduleCatalog;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import org.bukkit.Location;

/**
 * The rules of a player's hire of a resident (Villagers API 3.6, {@code HIRE}; Minds as director, 2026-11-15): who may
 * be hired for what, its wage, how long it may last, where it must stay, and what of the pay goes back when it ends
 * early. Pure functions; {@link VillagerResidentRequests} and {@link VillagerRequestRunner} apply them.
 *
 * <p>Who: anyone off its watch as a porter (a guard on its watch is {@code on_duty}); as a guard, a guard by role, on its
 * watch or not, unless it is its village's last guard on watch that no player has hired ({@link #LAST_GUARD_ON_WATCH},
 * {@link #lastOnWatch}), or a resident carrying a weapon ({@link VillagerGuardKit#armed}, {@link #NOT_ARMED} otherwise). How long: whole minutes, at most
 * {@link VillagerRequestService#MAX_HIRE_TICKS}, and for a resident that is not a guard by role no further than its day's
 * end ({@link #longest}). The wage: a minute's keep, Core's value of a loaf times the Core factor {@link #LOAVES_KEY},
 * times {@link #GUARD_KEY} to guard ("Everything in Core": every factor that scales a price is Core's),
 * asked at the resident's shrewdness; with either factor missing no hire is priced ({@link #HIRE_UNPRICED}). Where: within
 * twelve blocks of its village's height ({@link VillagerFarmSites#MAX_CLIMB}) and {@link #HOME_RANGE_BLOCKS} of its
 * village's centre ({@link #outOfBounds}). What goes back when it ends: what a porter carries, always; and the unserved
 * share of the pay, in whole items rounded down, only when its village ended it ({@link #refundsPay}; Minds, the same
 * day: none if the player left).</p>
 */
final class VillagerHireRule {
    /** Refusal code of a guard's hire for a resident that is no guard and carries no weapon. */
    static final String NOT_ARMED = "not_armed";
    /** Refusal code while Core's economy lacks a hire factor. */
    static final String HIRE_UNPRICED = "hire_unpriced";
    /** Refusal code of a hire longer than the resident serves now. */
    static final String HIRE_TOO_LONG = "hire_too_long";
    /**
     * Refusal code of a guard's hire that would leave its village with no unhired guard on watch (Minds, as director,
     * 2026-11-15: a player must not hire a village's whole patrol away).
     */
    static final String LAST_GUARD_ON_WATCH = "last_guard_on_watch";

    /**
     * Whether hiring this guard by role would leave its village with no guard on watch that no player has hired.
     *
     * @param view the guard
     * @param capture the residents now
     * @param hired whether a resident is under a player's hire now
     * @return whether it is the last unhired guard of its village on watch
     */
    static boolean lastOnWatch(final VillagerResidentView view, final VillagerResidentCapture capture,
        final java.util.function.Predicate<ai.epic.core.api.actor.ActorId> hired) {
        return guardByRole(view) && view.onDuty() && capture.residents().stream()
            .noneMatch(other -> !other.actorId().equals(view.actorId()) && other.villageKey().equals(view.villageKey())
                && guardByRole(other) && other.onDuty() && !hired.test(other.actorId()));
    }
    /** End code of a hire that took the resident out of its bounds. */
    static final String OUT_OF_BOUNDS = "out_of_bounds";
    /** End code of a hire whose resident reached the hunger edge. */
    static final String HUNGRY = "hungry";
    /** End code of a hire served to its time. */
    static final String HIRE_SERVED = "hire_served";
    /** Core factor: the loaves a minute of a resident's work is worth. */
    static final String LOAVES_KEY = "villagers.hire-loaves-per-minute";
    /** Core factor: how many times a porter's wage a guard asks. */
    static final String GUARD_KEY = "villagers.hire-guard-factor";
    /** How far from its village's centre a hired resident may go, across, in blocks. */
    static final double HOME_RANGE_BLOCKS = 96.0D;
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    /** Ends that are the player's doing, or a hire served: no pay goes back. */
    private static final Set<String> PLAYER_ENDS = Set.of("player_lost", "cancelled", "superseded", OUT_OF_BOUNDS, HIRE_SERVED, "expired",
        "consent_expired");

    private VillagerHireRule() {
    }

    /**
     * @param work the work
     * @param view the resident
     * @param carried what it carries
     * @return why it would not take this work now, or empty
     */
    static Optional<String> unavailable(final VillagerHireWork work, final VillagerResidentView view, final Map<ItemKey, Integer> carried) {
        if (work == VillagerHireWork.GUARD && !guardByRole(view) && !VillagerGuardKit.armed(carried)) {
            return Optional.of(NOT_ARMED);
        }
        // A guard on its watch may be hired to guard, which is its work, but not to carry.
        return work == VillagerHireWork.PORTER && view.onDuty() ? Optional.of(VillagerHoldPreemption.ON_DUTY) : Optional.empty();
    }

    /** @return whether the resident is a guard by role, who serves past its day's end */
    static boolean guardByRole(final VillagerResidentView view) {
        return VillagerRolePolicyCatalog.isGuardRole(view.professionId());
    }

    /**
     * The longest hire a resident takes now, in whole minutes of ticks.
     *
     * @param view the resident
     * @param dayTime the world's time of day
     * @return {@link VillagerRequestService#MAX_HIRE_TICKS} for a guard; otherwise the whole minutes left before its night,
     *     at most that: awake, its walk home included, it may be hired; in its night none, guests included
     */
    static int longest(final VillagerResidentView view, final long dayTime) {
        if (guardByRole(view)) {
            return VillagerRequestService.MAX_HIRE_TICKS;
        }
        final VillagerDailyWindow window = VillagerScheduleCatalog.window(view.resident().scheduleKind());
        final boolean night = window.phase(dayTime) == ai.epic.villagers.api.VillagerDailyPhase.SLEEPING;
        if (night) {
            return 0;
        }
        final long left = Math.floorMod(window.sleepTick() - dayTime, (long) VillagerDailyWindow.TICKS_PER_DAY);
        final long minutes = left / VillagerRequestService.HIRE_MINUTE_TICKS;
        return (int) Math.min(VillagerRequestService.MAX_HIRE_TICKS, minutes * VillagerRequestService.HIRE_MINUTE_TICKS);
    }

    /**
     * A minute's wage before the ask, in Core's unit.
     *
     * @param v this decision's valuation
     * @param work the work
     * @return the wage, empty while Core prices no loaf or lacks a hire factor
     */
    static OptionalDouble minuteWorth(final VillagerTradeValues.Valuation v, final VillagerHireWork work) {
        final OptionalDouble loaf = v.perItem(BREAD);
        final OptionalDouble loaves = v.snapshot().factor(LOAVES_KEY);
        final OptionalDouble guard = v.snapshot().factor(GUARD_KEY);
        if (loaf.isEmpty() || loaves.isEmpty() || guard.isEmpty() || !(loaves.getAsDouble() > 0.0D) || !(guard.getAsDouble() >= 1.0D)) {
            return OptionalDouble.empty();
        }
        return OptionalDouble.of(loaf.getAsDouble() * loaves.getAsDouble() * (work == VillagerHireWork.GUARD ? guard.getAsDouble() : 1.0D));
    }

    /**
     * The smallest whole pair of minutes and currency that meets an asked wage, rounded in the resident's favour.
     *
     * @param work the work
     * @param askPerMinute the asked wage of a minute
     * @param currencyWorth the worth of one of the currency
     * @param longestMinutes the most minutes it serves now
     * @return the terms
     */
    static VillagerHireTerms terms(final VillagerHireWork work, final double askPerMinute, final double currencyWorth, final int longestMinutes) {
        if (askPerMinute <= currencyWorth) {
            final int minutes = Math.max(1, Math.min(longestMinutes, (int) Math.floor(currencyWorth / askPerMinute + 1.0E-9D)));
            return new VillagerHireTerms(work, minutes, 1);
        }
        return new VillagerHireTerms(work, 1, (int) Math.ceil(askPerMinute / currencyWorth - 1.0E-9D));
    }

    /**
     * @param view the resident
     * @return {@link #OUT_OF_BOUNDS} when it stands beyond its village's height band or range, else empty
     */
    static Optional<String> outOfBounds(final VillagerResidentView view) {
        final Location at = view.position();
        final Location home = view.villageCenter();
        if (at == null || !at.getWorld().equals(home.getWorld())) {
            return Optional.of(OUT_OF_BOUNDS);
        }
        return Math.abs(at.getY() - home.getY()) > VillagerFarmSites.MAX_CLIMB
            || Math.hypot(at.getX() - home.getX(), at.getZ() - home.getZ()) > HOME_RANGE_BLOCKS
            ? Optional.of(OUT_OF_BOUNDS) : Optional.empty();
    }

    /**
     * @param code how a paid hire ended
     * @return whether its village ended it, so that the unserved share of the pay goes back
     */
    static boolean refundsPay(final String code) {
        return !PLAYER_ENDS.contains(code);
    }

    /**
     * The unserved share of the pay, each line rounded down to whole items.
     *
     * @param pay what the player paid
     * @param unserved the share of the hire not served, 0 to 1
     * @return the lines to hand back, none of them empty
     */
    static List<ExchangeLine> unserved(final List<ExchangeLine> pay, final double unserved) {
        final double share = Math.max(0.0D, Math.min(1.0D, unserved));
        final List<ExchangeLine> back = new ArrayList<>();
        for (ExchangeLine line : pay) {
            final int amount = (int) Math.floor(line.amount() * share + 1.0E-9D);
            if (amount > 0) {
                back.add(new ExchangeLine(line.item(), amount));
            }
        }
        return List.copyOf(back);
    }

    /**
     * Merges lists into one line per item, for one side of an exchange.
     *
     * @param lists the lines
     * @return one line per item, in first-named order
     */
    @SafeVarargs
    static List<ExchangeLine> merged(final List<ExchangeLine>... lists) {
        final Map<ItemKey, Integer> totals = new LinkedHashMap<>();
        for (List<ExchangeLine> lines : lists) {
            lines.forEach(line -> totals.merge(line.item(), line.amount(), Integer::sum));
        }
        return totals.entrySet().stream().map(entry -> new ExchangeLine(entry.getKey(), entry.getValue())).toList();
    }
}
