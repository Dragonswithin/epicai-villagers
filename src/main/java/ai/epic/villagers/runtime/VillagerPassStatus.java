package ai.epic.villagers.runtime;

import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Whether the behaviour passes run and who has the residents, as {@link VillagerPlanReport#passes} read it: the values
 * behind the two {@code runtime:} lines of {@code /epicaivillagers plan} and the {@code runtime} part of the AI tools'
 * {@code status} operation. Ages are in server ticks, empty for a pass that never happened. {@link #driven} is what each
 * owner held at the last full pass, so it is old while the villages rest or are parked. Immutable.
 *
 * @param beganTicksAgo when a pass last began
 * @param completedTicksAgo when a pass last ran through
 * @param idleTicksAgo when a pass last rested or was parked
 * @param failed passes that failed since the start
 * @param activityLog whether residents' activity lines go to the server log
 * @param activityTally the activity log's own count of its lines, for the operator
 * @param residents residents in the latest capture
 * @param complete whether that capture read Core's whole registry
 * @param phases residents by daily phase, in lower case
 * @param sleepers sleeping residents by role and schedule
 * @param onDuty residents on duty
 * @param driven residents each owner drove at the last full pass, those with any
 * @param working residents a farm, forest, herd or quarry session drives now
 * @param patrolling guards on a patrol now
 * @param strolling residents on a stroll or visit now
 * @param goingHome residents walking home or to bed now
 */
public record VillagerPassStatus(
    OptionalLong beganTicksAgo,
    OptionalLong completedTicksAgo,
    OptionalLong idleTicksAgo,
    long failed,
    boolean activityLog,
    String activityTally,
    int residents,
    boolean complete,
    SortedMap<String, Integer> phases,
    SortedMap<String, Integer> sleepers,
    int onDuty,
    Map<String, Integer> driven,
    int working,
    int patrolling,
    int strolling,
    int goingHome
) {
    /** Copies the counts, keeping the owners in the order of the pass. */
    public VillagerPassStatus {
        Objects.requireNonNull(beganTicksAgo, "beganTicksAgo");
        Objects.requireNonNull(completedTicksAgo, "completedTicksAgo");
        Objects.requireNonNull(idleTicksAgo, "idleTicksAgo");
        Objects.requireNonNull(activityTally, "activityTally");
        phases = java.util.Collections.unmodifiableSortedMap(new TreeMap<>(phases));
        sleepers = java.util.Collections.unmodifiableSortedMap(new TreeMap<>(sleepers));
        driven = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(driven));
    }

    /** @return whether the last pass that began also ran through, rested or was parked; false for one that failed and before the first */
    public boolean lastPassEndedWell() {
        return this.beganTicksAgo.isPresent()
            && (this.beganTicksAgo.equals(this.completedTicksAgo) || this.beganTicksAgo.equals(this.idleTicksAgo));
    }
}
