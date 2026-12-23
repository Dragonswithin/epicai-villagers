package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.api.VillagerOccupation;
import ai.epic.villagers.api.VillagerResidentActivity;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.population.VillagerMissingResident;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentParking;
import ai.epic.villagers.population.VillagerWait;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.schedule.VillagerDailyWindow;
import ai.epic.villagers.schedule.VillagerScheduleCatalog;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Says why a resident waits: each rule of the runtime's owners that keeps it from work or from going where it would now,
 * with the value it was read at and what would satisfy it, for the {@code resident} operation of the AI tools.
 *
 * <p>A rule that stops everything is said alone, since the others are not kept up while it holds: residents are parked,
 * the villages rest with no player online, the resident is on the road to another village, an unpark could not bring it back
 * yet, or it has no body Villagers can read. Otherwise the rules follow in this order: its guard has no weapon, its day is over, its village's alarm or a
 * thunderstorm, a hold such as a talk, a body trapped where it stands, hunger, a place its walks cannot reach, its turn
 * after the villages woke, what it needs and lacks, and village chests not read.</p>
 *
 * <p>Each is read from the owner that applies it, with that owner's own limits. The rules a single job has within itself,
 * such as a builder's wait for one block, are not read here; the village's open work names those it can. Nothing is
 * decided, kept or changed. Server-thread only.</p>
 */
final class VillagerResidentWaits {
    /** What the waits are read from besides the owners given to the constructor. */
    interface Sources {
        /** @return whether residents live in Core */
        VillagerResidentParking.State parking();

        /** @return whether a character is on the road to another village */
        boolean relocating(UUID identityId);

        /** @return a character an unpark could not bring back yet, with its tries; empty for any other */
        Optional<VillagerMissingResident> missing(UUID identityId);

        /** @return guards kept at home without a weapon */
        Set<ActorId> shelteringUnarmed();

        /** @return how many of a village's storage chests are not loaded, and how many it has, read without a trace */
        int[] chests(String villageKey);
    }

    private static final int TICKS_PER_DAY = VillagerDailyWindow.TICKS_PER_DAY;

    private final Sources sources;
    private final VillagerEmptyServerRest rest;
    private final VillagerVillageAlert alert;
    private final VillagerEngagementRegistry engagements;
    private final VillagerTrappedBodies trapped;
    private final VillagerMealBreaks upkeep;
    private final VillagerCutOff cutOff;
    private final VillagerWakeStagger wake;
    private final LongSupplier tick;

    /**
     * @param sources parking, relocations, residents missing since an unpark, unarmed guards and chests
     * @param rest whether the villages rest because no player is online
     * @param alert the villages' alarms
     * @param engagements the holds on residents
     * @param trapped the bodies trapped where they stand
     * @param upkeep the meal breaks and the starving
     * @param cutOff where residents' walks came no nearer
     * @param wake the turns after the villages woke
     * @param tick the server tick now
     */
    VillagerResidentWaits(
        final Sources sources,
        final VillagerEmptyServerRest rest,
        final VillagerVillageAlert alert,
        final VillagerEngagementRegistry engagements,
        final VillagerTrappedBodies trapped,
        final VillagerMealBreaks upkeep,
        final VillagerCutOff cutOff,
        final VillagerWakeStagger wake,
        final LongSupplier tick
    ) {
        this.sources = Objects.requireNonNull(sources, "sources");
        this.rest = Objects.requireNonNull(rest, "rest");
        this.alert = Objects.requireNonNull(alert, "alert");
        this.engagements = Objects.requireNonNull(engagements, "engagements");
        this.trapped = Objects.requireNonNull(trapped, "trapped");
        this.upkeep = Objects.requireNonNull(upkeep, "upkeep");
        this.cutOff = Objects.requireNonNull(cutOff, "cutOff");
        this.wake = Objects.requireNonNull(wake, "wake");
        this.tick = Objects.requireNonNull(tick, "tick");
    }

    /**
     * Reads why one resident waits.
     *
     * @param resident the resident
     * @param view it as the last reconciliation saw it, empty when it did not
     * @param activity its activity, or why there is none
     * @param wishes what it wants and needs, empty when that is not known
     * @return the rules that hold it, empty when none of those read here does
     */
    List<VillagerWait> of(
        final VillagerResident resident,
        final Optional<VillagerResidentView> view,
        final ApiResult<VillagerResidentActivity> activity,
        final List<VillagerWish> wishes
    ) {
        final Optional<VillagerWait> stopped = this.stopped(resident, view, activity);
        if (stopped.isPresent()) {
            return List.of(stopped.orElseThrow());
        }
        final VillagerResidentView seen = view.orElseThrow();
        final List<VillagerWait> waits = new ArrayList<>();
        this.day(seen, activity.value().orElseThrow()).ifPresent(waits::add);
        this.held(seen.actorId()).ifPresent(waits::add);
        this.trapped(seen.actorId()).ifPresent(waits::add);
        this.hunger(seen.actorId()).ifPresent(waits::add);
        this.unreachable(seen.actorId(), waits);
        this.wake.turnIn(seen.actorId(), this.tick.getAsLong()).ifPresent(left -> waits.add(new VillagerWait(
            "After the villages wake, residents take their first turns " + VillagerWakeStagger.GAP_TICKS + " ticks apart.",
            "its turn has not come", "its turn, in " + left + " ticks")));
        wishes.stream().filter(wish -> wish.kind() == VillagerWishKind.NEED).forEach(wish -> waits.add(new VillagerWait(
            "By its role " + wish.reason() + ".",
            "it carries " + wish.held() + " of " + wish.wanted() + " (" + VillagerNeedsPolicy.filledBy(wish) + ")",
            "it gets " + wish.missing() + " more: " + VillagerNeedsPolicy.filledBy(wish))));
        final int[] chests = this.sources.chests(seen.villageKey());
        if (chests[0] > 0) {
            waits.add(new VillagerWait("Work that goes by what the village's chests hold waits until all of them can be read.",
                chests[0] + " of " + chests[1] + " chests lie in chunks that are not loaded", "somebody stands near those chests"));
        }
        return List.copyOf(waits);
    }

    /** The one rule that stops everything for the resident, if any does. */
    private Optional<VillagerWait> stopped(
        final VillagerResident resident, final Optional<VillagerResidentView> view, final ApiResult<VillagerResidentActivity> activity
    ) {
        final VillagerResidentParking.State parking = this.sources.parking();
        if (parking != VillagerResidentParking.State.ACTIVE) {
            return Optional.of(new VillagerWait("No resident lives in Core and nothing is done while residents are parked.",
                "parking is " + parking.name().toLowerCase(Locale.ROOT),
                parking == VillagerResidentParking.State.PARKED ? "an operator runs /epicaivillagers unpark" : "the restore ends"));
        }
        if (this.rest.resting()) {
            return Optional.of(new VillagerWait("The villages rest while no player is online: no work, walk or visit begins.",
                "the villages rest", "a player joins the server"));
        }
        if (this.sources.relocating(resident.identityId())) {
            return Optional.of(new VillagerWait("A resident on the road to another village does nothing else.",
                "it is on its way to its place in its new village",
                "it comes within " + (int) VillagerRelocations.ARRIVED_BLOCKS + " blocks of that place"));
        }
        final Optional<VillagerMissingResident> missing = this.sources.missing(resident.identityId());
        if (missing.isPresent()) {
            return missing.map(VillagerResidentWaits::missing);
        }
        if (activity.value().isEmpty()) {
            return Optional.of(unread(activity));
        }
        // A travelling trader has an activity and no body, so no view of the last reconciliation either.
        return view.isPresent() ? Optional.empty() : Optional.of(new VillagerWait(
            "A trader on the road between villages does nothing else.",
            "it is " + activity.value().orElseThrow().occupation().name().toLowerCase(Locale.ROOT), "it is back in its village"));
    }

    private static VillagerWait missing(final VillagerMissingResident missing) {
        final String next = missing.trying() ? "a try is under way" : missing.secondsToNextTry() == 0L ? "the next one is due"
            : "the next one comes in " + missing.secondsToNextTry() + " seconds";
        return new VillagerWait("A resident that an unpark could not bring back keeps its bed, and Core is asked for it again after a growing "
            + "pause, at most " + VillagerMissingResident.LONGEST_PAUSE_MINUTES + " minutes: where it stood, and from try "
            + VillagerMissingResident.BED_FROM_TRY + " on at its bed as well.",
            missing.failures() == 0 ? "it has no body, and no try is on record (" + missing.refusal() + ")"
                : missing.failures() + (missing.failures() == 1 ? " try" : " tries") + " failed, the last with " + missing.refusal(),
            "a try succeeds, " + next);
    }

    private static VillagerWait unread(final ApiResult<VillagerResidentActivity> activity) {
        final String saw = activity.code() + ": " + activity.message();
        final String body = "A resident needs a living body in a loaded world.";
        return switch (activity.code()) {
            case "resident_capture_incomplete" -> new VillagerWait("Villagers directs nobody before it has read all of Core's residents once.",
                saw, "the next complete reading, tried every " + VillagerRuntimeHost.RECONCILIATION_PERIOD_TICKS + " ticks");
            case "resident_not_observed" -> new VillagerWait(body, saw, "Core reports its body again, or its replacement comes");
            // The reporter knows only actors Core listed; this one is recorded, so it is Core that has none for it.
            case "resident_not_found" -> new VillagerWait(body, "resident_not_found: Core listed no actor for it at the last reading",
                "Core has an actor for it again: it is put back as itself at a dawn, or its replacement comes if it died");
            case "resident_replacing" -> new VillagerWait("Nobody directs a bed's old resident while a new one is taking its place.",
                saw, "the new resident is recorded");
            default -> new VillagerWait("Villagers must be able to read a resident to direct it.", saw, "that reading succeeds");
        };
    }

    /** Why it is at home or in shelter: no weapon for its guard duty, its day being over, an alarm or a thunderstorm. */
    private Optional<VillagerWait> day(final VillagerResidentView view, final VillagerResidentActivity activity) {
        if (this.sources.shelteringUnarmed().contains(view.actorId())) {
            return Optional.of(new VillagerWait("A guard without a weapon stays at home in bed.",
                "it carries no weapon and nobody in its village carries one for it", "its village makes or gets a weapon"));
        }
        if (view.onDuty()) {
            return Optional.empty();
        }
        if (view.phase() != VillagerDailyPhase.ACTIVE) {
            return Optional.of(schedule(view));
        }
        final Optional<VillagerVillageAlert.Alarm> alarm = this.alert.alarm(view.villageKey(), this.tick.getAsLong());
        if (alarm.isPresent()) {
            return Optional.of(new VillagerWait("Residents off duty shelter while their village's alarm is up.",
                (alarm.orElseThrow().raid() ? "a raid is under way in its village" : "its village's guards saw "
                    + VillagerVillageAlert.ALARM_THREATS + " threats or more") + ", and the alarm stands "
                    + alarm.orElseThrow().holdsForTicks() + " ticks longer if nothing more is seen",
                VillagerVillageAlert.ALARM_HOLD_TICKS + " ticks pass without a raid or that many threats"));
        }
        return activity.occupation() == VillagerOccupation.SHELTERING
            ? Optional.of(new VillagerWait("Residents off duty shelter from a thunderstorm.", "it shelters and no alarm is up",
                "Core reports no thunderstorm in its world"))
            : Optional.empty();
    }

    private static VillagerWait schedule(final VillagerResidentView view) {
        final long time = Math.floorMod(view.world().getTime(), (long) TICKS_PER_DAY);
        final VillagerScheduleKind own = view.resident().scheduleKind();
        // A night guard without a sword and armour keeps a civilian's hours (VillagerResidentReconciler).
        final boolean civilianHours = own == VillagerScheduleKind.NIGHT_GUARD
            && VillagerScheduleCatalog.window(own).phase(time) != view.phase();
        final VillagerDailyWindow window = VillagerScheduleCatalog.window(civilianHours ? VillagerScheduleKind.STANDARD : own);
        return new VillagerWait(
            (civilianHours ? "A night guard without a sword and armour keeps a civilian's day" : "Its day is the "
                + own.name().toLowerCase(Locale.ROOT) + " schedule") + ": home from " + window.returnHomeTick() + ", asleep from "
                + window.sleepTick() + " and up again from " + window.wakeTick() + " ticks of the day.",
            "the time of day is " + time + " ticks and it is " + (view.phase() == VillagerDailyPhase.SLEEPING ? "asleep or in bed" : "going home"),
            "the time of day is " + window.wakeTick() + " ticks, in " + Math.floorMod(window.wakeTick() - time, (long) TICKS_PER_DAY) + " ticks");
    }

    private Optional<VillagerWait> held(final ActorId actorId) {
        final Optional<VillagerEngagementStatus> hold = this.engagements.activeFor(actorId);
        return hold.map(status -> new VillagerWait("While a talk, a trade or another hold has a resident, it is sent nowhere.",
            status.holder().value() + " holds it for " + status.reasonCode() + ", "
                + Math.max(0L, status.expiresTick() - this.tick.getAsLong()) + " ticks longer at most"
                + status.pendingCode().map(code -> ", and it still finishes: " + code).orElse(""),
            status.holder().value() + " lets it go, or the hold runs out"));
    }

    private Optional<VillagerWait> trapped(final ActorId actorId) {
        final OptionalLong left = this.trapped.heldFor(actorId, this.tick.getAsLong());
        return left.isEmpty() ? Optional.empty() : Optional.of(new VillagerWait(
            "A resident whose walks keep failing from one place, with no way off it, is asked for nothing for a while.",
            "it is trapped where it stands, for " + left.getAsLong() + " ticks more at most",
            "it moves half a block, a walk of it arrives, or that time passes; a player may free it"));
    }

    private Optional<VillagerWait> hunger(final ActorId actorId) {
        final OptionalInt level = this.upkeep.foodLevel(actorId);
        final String food = level.isPresent() ? "its food is " + level.getAsInt() + " of 20" : "its food cannot be read now";
        if (this.upkeep.atTheEdgeActorIds().contains(actorId)) {
            return Optional.of(new VillagerWait("A resident with nothing to eat whose food fell to " + VillagerMealBreaks.EDGE_FOOD_LEVEL
                + " stops all work until its food is above " + VillagerMealBreaks.STARVING_FOOD_LEVEL + ".", food,
                "it is brought food and eats: from a neighbour, a harvest, a trader or a player"));
        }
        if (this.upkeep.starvingActorIds().contains(actorId)) {
            return Optional.of(new VillagerWait("A resident at " + VillagerMealBreaks.STARVING_FOOD_LEVEL
                + " food or less that carries none does only work that gets food.", food + " and it carried no food",
                "it carries food, or its food is above " + VillagerMealBreaks.STARVING_FOOD_LEVEL));
        }
        return this.upkeep.eatingActorIds().contains(actorId)
            ? Optional.of(new VillagerWait("A resident below " + VillagerMealBreaks.MEAL_FOOD_LEVEL + " food stops for a meal, at most "
                + VillagerMealBreaks.MEAL_TIMEOUT_TICKS + " ticks.", food, "its food is back at " + VillagerMealBreaks.MEAL_FOOD_LEVEL
                + ", or that time passes"))
            : Optional.empty();
    }

    private void unreachable(final ActorId actorId, final List<VillagerWait> waits) {
        final long now = this.tick.getAsLong();
        for (VillagerCutOff.Purpose purpose : VillagerCutOff.Purpose.values()) {
            final long left = this.cutOff.askedAgainIn(actorId, purpose, now);
            if (left > 0L) {
                waits.add(new VillagerWait("A resident whose walks to one goal came no nearer is not sent there for a while.",
                    "it found no way to " + purpose.words() + " and is asked again in " + left + " ticks",
                    "that time passes, at most " + VillagerCutOff.MAX_WAIT_TICKS + " ticks, or a walk there arrives"));
            }
        }
    }
}
