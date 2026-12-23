package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.bukkit.Location;

/**
 * Raises a village's alarm, and calls up its off-duty guards when the guards on duty are not
 * enough.
 *
 * <p>Each pass {@link #update} reads, per village, how many threats the guard response found and
 * how many guard places they still lack ({@link VillagerGuardResponseCoordinator.Cover}): only
 * threats a guard or a villager saw, since guards act on nothing else. A village is alarmed while
 * at least {@link #ALARM_THREATS} threats are inside it, as in a siege, or while a vanilla raid is
 * under way in it ({@link VillagerRaidWatch}: the village stays in hiding until the raid ends, the maintainer
 * 2026-10-21; between waves too, so residents do not go back to bed and walk out into the next
 * wave), and for {@link #ALARM_HOLD_TICKS} after, long enough for guards called up from bed to reach their posts
 * at the gather building and residents to walk in (live 2026-10-21: with 600 ticks a quickly
 * beaten horde ended the alarm while the roof archers were still on their way); meanwhile
 * {@link VillagerShelterCoordinator} keeps its other residents sheltered. Off-duty guards are called
 * up: every one in an alarmed village, otherwise one for each guard place still lacking, less
 * those called in the last {@link #ARRIVAL_TICKS} that may still be getting out of bed. The
 * guards nearest the village center are called first, at most {@link #MAX_CALL_UPS_PER_PASS} a pass,
 * and only a guard fit to fight ({@link #callUpOnly}, a sword and armour): an unarmed one stays in
 * its barricaded home (villagers without proper gear stay inside at night).</p>
 *
 * <p>A village alarmed at the stop starts alarmed ({@link #carryOver}) and stays so while any threat is seen, until a
 * pass has looked it over for {@link #RESTART_LOOK_TICKS} and seen none; then its alarm falls as any does.</p>
 *
 * <p>Replacement admission reads the original alarm deadline even when no normal alert pass runs.
 * A restart's carried warning has its own bounded look period. The replacement owner separately
 * checks the current raid and bedside threats before asking for a body.</p>
 *
 * <p>{@link #overlay} shows every coordinator a called-up guard as active and on duty, so the
 * daily rhythm stands it up, it patrols and looks out with the guards on duty, and the guard
 * response may send it. It also shows a sleeping resident of an alarmed village that has a gather
 * building as active while a vanilla raid is under way in it, so the rhythm wakes it and
 * {@link VillagerShelterCoordinator} walks it into the building (in a raid every
 * resident wakes and gathers); any other alarm, such as a night's zombies, leaves it in its bed
 * behind its home's barricade (the maintainer, 2026-10-28; live, the night's alarm walked the residents out of
 * their homes through the zombies to the gather building); once the alarm is
 * down its real phase shows again and the rhythm takes it back to bed. A called-up guard stands down once its village has had neither a threat
 * nor an alarm for {@link #STAND_DOWN_TICKS} and it is not fighting, or once its own shift puts
 * it on duty. A guard missing from one capture (its body briefly unreadable) keeps its call-up.
 * Its real phase then shows again, and the rhythm walks it home or back to bed. Call-ups live only in memory: a restart or a
 * park stands every guard down. Each alarm that rises or ends, including those a stop lowers, is
 * told to the {@link #onAlarmChange} listener (the public village events). Server-thread only.</p>
 */
public final class VillagerVillageAlert {
    static final int ALARM_THREATS = 3;
    static final long ALARM_HOLD_TICKS = 1_800L;
    static final long STAND_DOWN_TICKS = 600L;
    static final long ARRIVAL_TICKS = 100L;
    static final int MAX_CALL_UPS_PER_PASS = 4;

    private final Map<String, Long> alarmUntil = new HashMap<>();
    /**
     * Villages alarmed at the last stop, which start alarmed and stay so while any threat is seen, until a pass has
     * looked {@link #RESTART_LOOK_TICKS} and seen none (Minds, as director, 2026-11-15: Stonefield was alarmed at the
     * 21:47:40 stop with a zombie at Lina's shelter, came back unalarmed, and she died eight seconds after the start).
     */
    private final Set<String> carried = new HashSet<>();
    private long carriedFrom = Long.MIN_VALUE;
    private long replacementCarryFrom = Long.MIN_VALUE;
    /** How long after the first pass a village alarmed at the stop is looked over before a clear look lowers it. */
    static final long RESTART_LOOK_TICKS = 200L;
    private final Map<String, Long> lastThreatTick = new HashMap<>();
    private final Map<ActorId, CallUp> callUps = new HashMap<>();
    private Set<String> alarmed = Set.of();
    private Set<String> raided = Set.of();
    private Predicate<ActorId> fit = actorId -> true;
    private AlarmListener alarms = (villageKey, raised, raid) -> { };

    /**
     * Calls up only guards fit to fight.
     *
     * @param fit whether a guard carries what a fight takes
     */
    public void callUpOnly(final Predicate<ActorId> fit) {
        this.fit = java.util.Objects.requireNonNull(fit, "fit");
    }


    /**
     * Tells a listener each time a village's alarm rises or ends (the public village events).
     *
     * @param listener called on the server thread from {@link #update} and {@link #stop}
     */
    public void onAlarmChange(final AlarmListener listener) {
        this.alarms = java.util.Objects.requireNonNull(listener, "listener");
    }

    /**
     * Raises and lowers alarms, calls guards up and stands them down.
     *
     * @param currentTick server tick
     * @param capture the reconciled capture, without the call-up overlay
     * @param cover this pass's threats and missing guard places by village
     * @param episodes open reflex episodes by resident
     * @param raided villages a vanilla raid is under way in
     * @return the pass summary
     */
    public AlertSummary update(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Map<String, VillagerGuardResponseCoordinator.Cover> cover,
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> episodes,
        final Set<String> raided
    ) {
        if (!capture.complete()) {
            return new AlertSummary(0, 0, this.alarmed.size());
        }
        final Map<String, VillagerResidentCapture.Village> villages = capture.villages();
        if (!this.carried.isEmpty() && this.carriedFrom == Long.MIN_VALUE) {
            this.carriedFrom = currentTick;
            if (this.replacementCarryFrom == Long.MIN_VALUE) {
                this.replacementCarryFrom = currentTick;
            }
        }
        // The last resident can die before its alarm's original safety interval expires.
        this.alarmUntil.entrySet().removeIf(entry -> !villages.containsKey(entry.getKey()) && currentTick >= entry.getValue());
        this.lastThreatTick.keySet().retainAll(villages.keySet());
        this.callUps.keySet().removeIf(actorId -> capture.byActor(actorId).map(VillagerResidentView::onDuty).orElse(false));
        final Set<String> alarmed = new HashSet<>();
        int called = 0;
        for (VillagerResidentCapture.Village village : villages.values()) {
            final String key = village.key();
            final VillagerGuardResponseCoordinator.Cover seen =
                cover.getOrDefault(key, VillagerGuardResponseCoordinator.Cover.NONE);
            if (seen.threats() > 0 || raided.contains(key)) {
                this.lastThreatTick.put(key, currentTick);
            }
            if (seen.threats() >= ALARM_THREATS || raided.contains(key)) {
                this.alarmUntil.put(key, currentTick + ALARM_HOLD_TICKS);
            }
            if (this.carried.contains(key)) {
                if (seen.threats() > 0 || currentTick < this.carriedFrom + RESTART_LOOK_TICKS) {
                    // Alarmed at the stop: alarmed still, while it is being looked over or anything threatens it.
                    this.alarmUntil.merge(key, currentTick + ALARM_HOLD_TICKS, Math::max);
                } else {
                    this.carried.remove(key);
                }
            }
            final boolean alarm = currentTick < this.alarmUntil.getOrDefault(key, Long.MIN_VALUE);
            if (alarm) {
                alarmed.add(key);
            }
            int wanted = alarm ? Integer.MAX_VALUE : seen.uncovered() - this.arriving(key, currentTick);
            for (VillagerResidentView guard : this.offDutyGuards(capture, key, village.center())) {
                if (wanted <= 0 || called >= MAX_CALL_UPS_PER_PASS) {
                    break;
                }
                if (this.keptHome.get().contains(guard.actorId())) {
                    // Unarmed, it shelters at home in bed until its village makes it a weapon; an alarm does not call it
                    // out (live 2026-11-13: such a guard was walked from its bed thirty times in four minutes).
                    continue;
                }
                this.callUps.put(guard.actorId(), new CallUp(key, currentTick));
                called++;
                wanted--;
            }
        }
        final Set<String> before = this.alarmed;
        this.alarmed = Set.copyOf(alarmed);
        this.raided = Set.copyOf(raided);
        this.alarmed.stream().filter(key -> !before.contains(key)).forEach(key -> this.alarms.changed(key, true, raided.contains(key)));
        before.stream().filter(key -> !this.alarmed.contains(key)).forEach(key -> this.alarms.changed(key, false, false));
        int stoodDown = 0;
        for (Map.Entry<ActorId, CallUp> entry : Map.copyOf(this.callUps).entrySet()) {
            final CallUp callUp = entry.getValue();
            final long quietSince = Math.max(callUp.tick(), this.lastThreatTick.getOrDefault(callUp.villageKey(), Long.MIN_VALUE));
            if (!alarmed.contains(callUp.villageKey()) && currentTick - quietSince >= STAND_DOWN_TICKS
                && !fights(episodes.get(entry.getKey()))) {
                this.callUps.remove(entry.getKey());
                stoodDown++;
            }
        }
        return new AlertSummary(called, stoodDown, alarmed.size());
    }

    /** @param keptHome the guards kept at home unarmed, whom no alarm calls up */
    public void keptHome(final java.util.function.Supplier<Set<ActorId>> keptHome) {
        this.keptHome = java.util.Objects.requireNonNull(keptHome, "keptHome");
    }

    private java.util.function.Supplier<Set<ActorId>> keptHome = Set::of;

    /**
     * Shows called-up guards as active and on duty, and wakes raided villages that can gather.
     *
     * @param capture the reconciled capture
     * @param gathers whether a village (key) has a gather building
     * @return the capture every coordinator reads
     */
    public VillagerResidentCapture overlay(final VillagerResidentCapture capture, final Predicate<String> gathers) {
        if (this.callUps.isEmpty() && this.raided.isEmpty() || !capture.complete()) {
            return capture;
        }
        return new VillagerResidentCapture(
            capture.residents().stream()
                .map(view -> {
                    if (this.callUps.containsKey(view.actorId()) && !view.onDuty() && !this.keptHome.get().contains(view.actorId())) {
                        return withPhase(view, true);
                    }
                    if (view.phase() == VillagerDailyPhase.SLEEPING && !view.onDuty()
                        && this.raided.contains(view.villageKey()) && gathers.test(view.villageKey())) {
                        return withPhase(view, false);
                    }
                    return view;
                })
                .toList(),
            true,
            capture.capturedTick()
        );
    }

    private static VillagerResidentView withPhase(final VillagerResidentView view, final boolean onDuty) {
        return new VillagerResidentView(
            view.resident(), view.snapshot(), view.world(), view.position(),
            VillagerDailyPhase.ACTIVE, onDuty, view.villageKey(), view.villageCenter()
        );
    }

    /** @return villages whose alarm is up after the last update */
    public Set<String> alarmedVillages() {
        return this.alarmed;
    }

    /**
     * One village's raised alarm.
     *
     * @param raid whether a vanilla raid was under way in it at the last update
     * @param holdsForTicks how many ticks longer it stands if nothing more is seen, 0 when only an update has yet to lower it
     */
    public record Alarm(boolean raid, long holdsForTicks) {
    }

    /**
     * @param villageKey village cluster key
     * @param currentTick server tick
     * @return its alarm as the last update left it, empty while none is up
     */
    Optional<Alarm> alarm(final String villageKey, final long currentTick) {
        return this.alarmed.contains(villageKey)
            ? Optional.of(new Alarm(this.raided.contains(villageKey), Math.max(0L, this.alarmUntil.getOrDefault(villageKey, currentTick) - currentTick)))
            : Optional.empty();
    }

    /** A witnessed native raid starts the same safety interval even while guards are at rest. */
    void observedReplacementRaid(final String village, final long currentTick) {
        this.alarmUntil.merge(village, currentTick + ALARM_HOLD_TICKS, Math::max);
    }

    /** The last positive alarm's remaining game ticks, independent of a paused duty or an empty roster. */
    boolean holdsReplacement(final String village, final long tick) {
        if (tick < this.alarmUntil.getOrDefault(village, Long.MIN_VALUE)) {
            return true;
        }
        return this.carried.contains(village) && this.replacementCarryFrom != Long.MIN_VALUE
            && tick - this.replacementCarryFrom < RESTART_LOOK_TICKS + ALARM_HOLD_TICKS;
    }

    /** @return off-duty guards called up */
    public Set<ActorId> calledUp() {
        return Set.copyOf(this.callUps.keySet());
    }

    /**
     * Has the villages alarmed at the last stop start alarmed.
     *
     * @param villages their keys
     */
    public void carryOver(final Set<String> villages) {
        this.carried.addAll(villages);
        this.carriedFrom = Long.MIN_VALUE;
        this.replacementCarryFrom = Long.MIN_VALUE;
    }

    /** Starts the replacement warning clock even if this boot will receive no ordinary observation pass. */
    void carryOver(final Set<String> villages, final long tick) {
        this.carryOver(villages);
        this.replacementCarryFrom = tick;
    }

    /** Lowers every alarm, telling the alarm listener of each, and stands every guard down. */
    public void stop() {
        this.carried.clear();
        this.alarmed.forEach(key -> this.alarms.changed(key, false, false));
        this.alarmUntil.clear();
        this.lastThreatTick.clear();
        this.callUps.clear();
        this.alarmed = Set.of();
        this.raided = Set.of();
    }

    private int arriving(final String villageKey, final long currentTick) {
        return (int) this.callUps.values().stream()
            .filter(callUp -> callUp.villageKey().equals(villageKey) && currentTick - callUp.tick() < ARRIVAL_TICKS)
            .count();
    }

    private List<VillagerResidentView> offDutyGuards(
        final VillagerResidentCapture capture,
        final String villageKey,
        final Location center
    ) {
        return capture.residents().stream()
            .filter(view -> view.villageKey().equals(villageKey) && !view.onDuty())
            .filter(view -> VillagerRolePolicyCatalog.isGuardRole(view.professionId()))
            .filter(view -> !this.callUps.containsKey(view.actorId()) && this.fit.test(view.actorId()))
            .sorted(Comparator.comparingDouble(view -> view.position() == null
                ? Double.MAX_VALUE
                : view.position().distanceSquared(center)))
            .toList();
    }

    private static boolean fights(final List<VillagerReflexEpisodes.Episode> open) {
        return open != null && open.stream()
            .anyMatch(episode -> episode.kind() == ReflexEpisodeKind.GUARD_ENGAGEMENT);
    }

    private record CallUp(String villageKey, long tick) {
    }

    /** Hears a village's alarm rise or end. */
    @FunctionalInterface
    public interface AlarmListener {
        /**
         * One change.
         *
         * @param villageKey the village
         * @param raised true when the alarm rose, false when it ended
         * @param raid whether a vanilla raid raised it; false for an end
         */
        void changed(String villageKey, boolean raised, boolean raid);
    }

    /**
     * One pass's outcome.
     *
     * @param calledUp off-duty guards called up this pass
     * @param stoodDown called-up guards stood down this pass
     * @param alarmedVillages villages whose alarm is up after the pass
     */
    public record AlertSummary(int calledUp, int stoodDown, int alarmedVillages) {
        /** @return whether anything changed this pass */
        public boolean changed() {
            return this.calledUp > 0 || this.stoodDown > 0;
        }
    }
}
