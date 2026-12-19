package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Says in the activity log why a forester that owes saplings at felled trees does not plant them: one
 * line for each forester, once per change of its reasons, never every pass.
 *
 * <p>Live 2026-11-29 on the test server: twelve trees were cut in two hours, no sapling was planted, and no
 * line said why. {@link VillagerTreeReplanting} already names the reason in each pass's result
 * code; this owner only turns those codes into words. It decides nothing about planting.</p>
 *
 * <p>{@link VillagerForestWorkCoordinator} calls {@link #note} with each completed felling's
 * planting result and {@link #say} once at the end of its pass. A felled tree counts while its
 * original forester is present, its bill names a sapling and not every sapling is planted. Each such
 * tree keeps the last standing reason it gave: results that only say the forester is busy, off
 * duty, stepping off the stump or planting change nothing, so a forester's line does not flip with
 * its day. A reason stands once the tree has given it on {@link #SETTLED_PASSES} noted passes in a
 * row, since one pass's "not known" is often only a growth read Core has not finished yet.
 * A bill forbidden before this start is owed no longer and is not said again; one
 * forbidden on this start is said (the maintainer's rule: no tree is replanted inside the village walls or
 * where its growth would block doors, paths, plots or pens). The line lists each reason with the
 * number of felled trees it holds, and is written again only when the set of reasons changes, so a
 * start writes a forester's reasons and not a line for each saved felling.</p>
 *
 * <p>Server thread only. State is in memory, so every forester's reasons are said once more after a
 * restart.</p>
 */
final class VillagerTreeReplantReasons {
    /** How many noted passes in a row a felled tree must give a reason before it stands. */
    static final int SETTLED_PASSES = 3;

    /** One felled tree's owing forester, its standing reason (null until one stands), and the run of its latest reason. */
    private record Owed(ActorId actor, String name, String reason, String latest, int repeats) {}

    private final Logger logger;
    private final Map<UUID, Owed> owed = new LinkedHashMap<>();
    private final Map<ActorId, String> said = new HashMap<>();

    VillagerTreeReplantReasons(final Logger logger) {
        this.logger = logger;
    }

    /**
     * Notes one completed felling's planting result on this pass.
     *
     * @param intent the felling and its replanting bill
     * @param forester the original forester's current view, or null when it is absent or replaced
     * @param result what the planting owner did for it on this pass
     * @param forbiddenBefore whether the bill was already forbidden before this pass
     */
    void note(final VillagerTreeFellingIntent intent, final VillagerResidentView forester,
              final VillagerTreeReplanting.Progress result, final boolean forbiddenBefore) {
        final UUID task = intent.task();
        if (forester == null || intent.replant().item().isEmpty()
            || result.confirmedPlantReceipts() >= intent.replant().positions().size()) {
            this.owed.remove(task);
            return;
        }
        if (forbiddenBefore && !this.owed.containsKey(task)
            && (result.code().equals("replant_bill_durably_forbidden") || result.code().equals("replant_bill_forbidden_pending_save"))) {
            return;
        }
        final Optional<String> given = reason(result.code());
        if (given.isEmpty()) {
            return;
        }
        final Owed before = this.owed.get(task);
        final String latest = given.orElseThrow();
        final int repeats = before != null && latest.equals(before.latest()) ? Math.min(before.repeats() + 1, SETTLED_PASSES) : 1;
        this.owed.put(task, new Owed(forester.actorId(), forester.resident().identityName(),
            repeats >= SETTLED_PASSES ? latest : before == null ? null : before.reason(), latest, repeats));
    }

    /** Writes one line for each forester whose reasons differ from the ones it last said. */
    void say() {
        final Map<ActorId, Map<String, Integer>> reasons = new LinkedHashMap<>();
        final Map<ActorId, String> names = new HashMap<>();
        for (Owed tree : this.owed.values()) {
            if (tree.reason() == null) {
                continue;
            }
            reasons.computeIfAbsent(tree.actor(), ignored -> new TreeMap<>()).merge(tree.reason(), 1, Integer::sum);
            names.put(tree.actor(), tree.name());
        }
        // A forester that owes nothing forgets its line, so it speaks again when it next owes a sapling.
        this.said.keySet().retainAll(reasons.keySet());
        reasons.forEach((actor, counts) -> {
            final String set = String.join("; ", counts.keySet());
            if (set.equals(this.said.put(actor, set))) {
                return;
            }
            final StringBuilder line = new StringBuilder("Forester " + names.get(actor) + " does not replant: ");
            String separator = "";
            for (var count : counts.entrySet()) {
                line.append(separator).append(count.getKey()).append(" (").append(count.getValue())
                    .append(count.getValue() == 1 ? " felled tree)" : " felled trees)");
                separator = "; ";
            }
            this.logger.info(line.append('.').toString());
        });
    }

    /** The words for a planting result that keeps a sapling out of the ground, or empty for one that says nothing lasting. */
    private static Optional<String> reason(final String code) {
        return switch (code) {
            case "waiting_for_all_real_usable_seeds" -> Optional.of("it carries too few saplings");
            case "waiting_for_known_area_and_grown_clearance" ->
                Optional.of("the village's built area or the room the grown tree needs is not known");
            case "replant_bill_durably_forbidden", "replant_bill_forbidden_pending_save" ->
                Optional.of("the tree stood inside the village or would block a door, path, plot or pen when grown, so it is never replanted");
            case "waiting_for_typed_felling_confirmation" -> Optional.of("the felling's receipt is not confirmed");
            case "waiting_for_actual_empty_targets_and_soil" ->
                Optional.of("the stump's place is not read as empty ground over soil");
            case "replant_step_review_or_failed" -> Optional.of("an earlier planting there failed or awaits review");
            case "replant_journal_unavailable" -> Optional.of("the replanting records cannot be read");
            // The forester is busy, off duty or stepping off the stump, or the sapling is on its way into the ground.
            case "waiting_for_current_owner_policy", "waiting_for_actor_off_all_root_cells", "native_plant_pending",
                "native_plant_submitted", "all_plant_receipts_committed", "no_authorized_replant_bill", "replant_stopping" ->
                Optional.empty();
            default -> Optional.of("its planting stopped (" + code + ")");
        };
    }
}
