package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Splits one village's threats among its guards.
 *
 * <p>Threats arrive most urgent first. A guard already fighting a threat counts toward that
 * threat's cover and is never moved. Free guards are then handed out in two rounds: first the
 * most courageous eligible free guard to every threat that has none (nearest at equal courage), so as many threats as possible are met, then
 * more guards to threats that need several ({@code VillagerThreatPolicy.guardsNeeded}), again
 * courage then nearest first. A guard farther than the response radius from a threat is not sent at it. What
 * stays uncovered is reported so the caller can call more guards. Pure: positions are block
 * coordinates in one world, and nothing is submitted here.</p>
 */
final class VillagerDefenceAllocator {
    private VillagerDefenceAllocator() {
    }

    /**
     * Allocates free guards to threats.
     *
     * @param threats the village's threats, most urgent first
     * @param guards the village's on-duty guards
     * @param responseRadius the farthest a guard is sent, in blocks
     * @return the new dispatches and the guard places still uncovered
     */
    static Allocation allocate(final List<Threat> threats, final List<Guard> guards, final double responseRadius) {
        final Map<UUID, Integer> cover = new HashMap<>();
        for (Guard guard : guards) {
            guard.fighting().ifPresent(target -> cover.merge(target, 1, Integer::sum));
        }
        final List<Guard> free = new ArrayList<>(guards.stream()
            .filter(guard -> guard.free() && guard.fighting().isEmpty())
            .toList());
        final Map<ActorId, UUID> dispatch = new LinkedHashMap<>();
        for (int round = 0; round < 2; round++) {
            for (Threat threat : threats) {
                final int wanted = round == 0 ? 1 : threat.guardsNeeded();
                while (cover.getOrDefault(threat.entityId(), 0) < wanted) {
                    final Optional<Guard> nearest = free.stream()
                        .filter(guard -> distanceSquared(guard, threat) <= responseRadius * responseRadius)
                        .min(Comparator.comparingDouble((Guard guard) -> -guard.courage())
                            .thenComparingDouble(guard -> distanceSquared(guard, threat)));
                    if (nearest.isEmpty()) {
                        break;
                    }
                    free.remove(nearest.orElseThrow());
                    dispatch.put(nearest.orElseThrow().actorId(), threat.entityId());
                    cover.merge(threat.entityId(), 1, Integer::sum);
                }
            }
        }
        int uncovered = 0;
        for (Threat threat : threats) {
            uncovered += Math.max(0, threat.guardsNeeded() - cover.getOrDefault(threat.entityId(), 0));
        }
        return new Allocation(Map.copyOf(dispatch), uncovered);
    }

    private static double distanceSquared(final Guard guard, final Threat threat) {
        final double dx = guard.x() - threat.x();
        final double dy = guard.y() - threat.y();
        final double dz = guard.z() - threat.z();
        return dx * dx + dy * dy + dz * dz;
    }

    /**
     * One threat.
     *
     * @param entityId the threatening entity
     * @param x block x
     * @param y block y
     * @param z block z
     * @param guardsNeeded how many guards it takes, at least 1
     */
    record Threat(UUID entityId, double x, double y, double z, int guardsNeeded) {
        /** Validates the cover. */
        Threat {
            java.util.Objects.requireNonNull(entityId, "entityId");
            if (guardsNeeded < 1) {
                throw new IllegalArgumentException("guardsNeeded must be at least 1");
            }
        }
    }

    /**
     * One on-duty guard.
     *
     * @param actorId the guard
     * @param x block x
     * @param y block y
     * @param z block z
     * @param fighting the entity its open fight is against, if any
     * @param free whether it may be sent: no other reflex episode and no conversation hold
     * @param courage willingness to join defence, neutral preserves nearest-first selection
     */
    record Guard(ActorId actorId, double x, double y, double z, Optional<UUID> fighting, boolean free, double courage) {
        /** Validates the identity. */
        Guard {
            java.util.Objects.requireNonNull(actorId, "actorId");
            java.util.Objects.requireNonNull(fighting, "fighting");
            courage=Double.isFinite(courage) ? Math.max(0,Math.min(1,courage)) : ai.epic.villagers.api.VillagerDisposition.NEUTRAL;
        }
    }

    /**
     * The allocator's answer.
     *
     * @param dispatch new dispatches, guard to threat entity
     * @param uncovered guard places the threats still need after the dispatches
     */
    record Allocation(Map<ActorId, UUID> dispatch, int uncovered) {
    }
}
