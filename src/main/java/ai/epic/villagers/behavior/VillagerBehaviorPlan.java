package ai.epic.villagers.behavior;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.role.VillagerRoleKey;
import ai.epic.villagers.schedule.VillagerDailyWindow;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable village-domain policy for one role and rhythm, expressed in Core capability terms.
 *
 * <p>Core carries no profession, schedule, or work loop, so the plan names what Villagers
 * itself will do with the actor: its day window, whether it patrols, and the Core capabilities
 * the role's work needs. {@code requiredCapabilities} must be present for the resident to exist
 * and move; {@code workCapabilities} gate the role's physical work loop and may be absent on the
 * current Core generation, in which case the resident falls back to ordinary village visits.</p>
 *
 * @param role village role
 * @param scheduleKind named rhythm
 * @param dailyWindow the rhythm's day window
 * @param villagePathPatrol whether on-duty shifts patrol the village
 * @param requiredCapabilities platform capabilities the resident cannot exist without
 * @param workCapabilities capabilities the role's work loop needs when Core advertises them
 */
public record VillagerBehaviorPlan(
    VillagerRoleKey role,
    VillagerScheduleKind scheduleKind,
    VillagerDailyWindow dailyWindow,
    boolean villagePathPatrol,
    Set<ActorCapability> requiredCapabilities,
    Set<ActorCapability> workCapabilities
) {
    /** Validates and defensively copies the plan. */
    public VillagerBehaviorPlan {
        role = Objects.requireNonNull(role, "role");
        scheduleKind = Objects.requireNonNull(scheduleKind, "scheduleKind");
        dailyWindow = Objects.requireNonNull(dailyWindow, "dailyWindow");
        requiredCapabilities = Set.copyOf(
            Objects.requireNonNull(requiredCapabilities, "requiredCapabilities")
        );
        workCapabilities = Set.copyOf(Objects.requireNonNull(workCapabilities, "workCapabilities"));
    }
}
