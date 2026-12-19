package ai.epic.villagers;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.ActorCapabilitySet;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import java.time.Instant;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Capability double with a configurable platform and available set, part of
 * {@link VillagerCoreApiFixture}.
 *
 * <p>Availability is {@code available} for a capability in both sets; a supported but
 * unavailable capability reports the code a test put in {@link #unavailableCodes} (as Core
 * reports a world-action gate's code) or {@code unavailable}; an unsupported one reports
 * {@code unsupported}.</p>
 */
public final class FakeCapabilities implements CapabilityService {
    public final Set<ActorCapability> platform = EnumSet.of(
        ActorCapability.LOCAL_NAVIGATION,
        ActorCapability.PHYSICAL_STATE,
        ActorCapability.INVENTORY,
        ActorCapability.HUNGER
    );
    public final Set<ActorCapability> available = EnumSet.copyOf(this.platform);
    public final Map<ActorCapability, String> unavailableCodes = new HashMap<>();

    /** Makes a capability supported and available. */
    public void enable(final ActorCapability capability) {
        this.platform.add(capability);
        this.available.add(capability);
    }

    @Override
    public Set<ActorCapability> platformCapabilities() {
        return Set.copyOf(this.platform);
    }

    @Override
    public ApiResult<ActorCapabilitySet> actorCapabilities(final ActorId actorId) {
        return ApiResult.success(new ActorCapabilitySet(this.platform));
    }

    @Override
    public ApiResult<CapabilityAvailability> availability(final ActorId actorId, final ActorCapability capability) {
        final boolean supported = this.platform.contains(capability);
        final boolean available = supported && this.available.contains(capability);
        final String code = available ? "available"
            : supported ? this.unavailableCodes.getOrDefault(capability, "unavailable")
            : "unsupported";
        return ApiResult.success(new CapabilityAvailability(
            capability, supported, available, code, Instant.now()
        ));
    }
}
