package ai.epic.villagers.population;

import ai.epic.core.api.actor.ActorId;

/**
 * The outcome of one {@link VillagerReplacementCoordinator} pass, which the runtime host logs and the
 * operator command reports: how many debts remain, whether a provisioning step ran, a body became
 * live or a debt was cleared because its actor was live again, and a stable code.
 *
 * @param pending unresolved debts after the pass
 * @param attempted whether a provisioning step ran
 * @param spawned whether a replacement became live
 * @param externallyResolved whether a debt was cleared because the actor was already live
 * @param code stable summary code
 * @param message readable detail
 * @param actorId live actor when spawned or resolved, otherwise null
 * @param replacementName name of the character this pass worked on, otherwise blank
 */
public record VillagerReplacementSummary(
    int pending,
    int attempted,
    int spawned,
    int externallyResolved,
    String code,
    String message,
    ActorId actorId,
    String replacementName
) {
    static VillagerReplacementSummary idle(final int pending) {
        return new VillagerReplacementSummary(pending, 0, 0, 0, "idle", "idle", null, "");
    }

    static VillagerReplacementSummary submitted(final int pending, final String name) {
        return new VillagerReplacementSummary(
            pending, 1, 0, 0, "replacement_provision_pending", "queued in Core", null, name
        );
    }

    static VillagerReplacementSummary spawned(
        final int pending,
        final ActorId actorId,
        final String name
    ) {
        return new VillagerReplacementSummary(
            pending, 1, 1, 0, "replacement_ready", "ready", actorId, name
        );
    }

    static VillagerReplacementSummary retired(final int pending) {
        return new VillagerReplacementSummary(pending, 0, 0, 0, "replacement_bed_retired", "retired", null, "");
    }

    static VillagerReplacementSummary resolved(final int pending, final ActorId actorId) {
        return new VillagerReplacementSummary(
            pending, 0, 0, 1, "replacement_already_restored", "resolved", actorId, ""
        );
    }

    static VillagerReplacementSummary failure(
        final int pending,
        final String code,
        final String message
    ) {
        return new VillagerReplacementSummary(pending, 1, 0, 0, code, message, null, "");
    }
}
