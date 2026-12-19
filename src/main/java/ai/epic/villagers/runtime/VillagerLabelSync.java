package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.mannequin.MannequinService;
import ai.epic.core.api.mannequin.LabelUpdate;
import ai.epic.villagers.population.VillagerResidentDirectory;
import java.util.UUID;
import ai.epic.core.api.mannequin.OverheadLabel;
import ai.epic.villagers.population.VillagerLabelPreferences;
import ai.epic.villagers.population.VillagerResidentPresentation;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Keeps each live resident's Core overhead label in step with the operator's label mode and
 * the players who hid the labels.
 *
 * <p>With per-player labels on ({@link VillagerResidentPresentation#perPlayerLabels}), every
 * resident carries one label (API 2.29, {@code mannequins().setLabel}) with its name above its
 * profession, hidden from the players in {@link VillagerLabelPreferences}; Core keeps the label
 * with the body and hides it per player, including players who join later. With them off, a
 * label an earlier run left on a body is cleared once, after one {@code label} read. The last
 * label applied to each actor is remembered so an unchanged one is not sent again;
 * {@link #refresh} forgets that after a player changes their preference so every label is
 * rewritten, at most {@link #MAX_UPDATES_PER_PASS} Core calls a pass. A resident saying a line
 * ({@link VillagerSpeech}) keeps that line until it ends; {@link #forget} then has its usual
 * label rewritten. Server-thread only.</p>
 */
public final class VillagerLabelSync {
    static final int MAX_UPDATES_PER_PASS = 32;

    private final MannequinService mannequins;
    private final VillagerResidentPresentation presentation;
    private final VillagerLabelPreferences preferences;
    private final Map<ActorId, Applied> applied = new HashMap<>();

    /**
     * Creates the sync.
     *
     * @param mannequins Core mannequin service
     * @param presentation label mode and label text
     * @param preferences players who hid the labels
     */
    public VillagerLabelSync(
        final MannequinService mannequins,
        final VillagerResidentPresentation presentation,
        final VillagerLabelPreferences preferences
    ) {
        this.mannequins = java.util.Objects.requireNonNull(mannequins, "mannequins");
        this.presentation = java.util.Objects.requireNonNull(presentation, "presentation");
        this.preferences = java.util.Objects.requireNonNull(preferences, "preferences");
    }

    /**
     * Brings labels in step for the residents of one capture.
     *
     * @param capture latest resident capture
     * @param speaking residents whose overhead label carries a line they are saying
     * @return Core calls made this pass
     */
    public int tick(final VillagerResidentCapture capture, final Set<ActorId> speaking) {
        if (!capture.complete()) {
            return 0;
        }
        int calls = 0;
        final Set<ActorId> seen = new HashSet<>();
        for (VillagerResidentView view : capture.residents()) {
            final ActorId actorId = view.actorId();
            seen.add(actorId);
            if (!view.snapshot().bindingAvailable() || calls >= MAX_UPDATES_PER_PASS || speaking.contains(actorId)) {
                continue;
            }
            final var body = VillagerResidentDirectory.providerEntityId(view.snapshot());
            final var position = view.snapshot().position();
            if (body.isEmpty() || position.isEmpty()) { continue; }
            final Binding binding = new Binding(view.resident().identityId(), body.orElseThrow(), position.orElseThrow().worldId());
            final Optional<OverheadLabel> wanted = this.presentation.perPlayerLabels()
                ? Optional.of(new OverheadLabel(this.presentation.labelText(view.resident()),
                    OverheadLabel.Visibility.PUBLIC_EXCEPT, this.preferences.hidden(), Optional.empty()))
                : Optional.empty();
            final Applied remembered = this.applied.get(actorId);
            if (new Applied(binding, wanted).equals(remembered)) { continue; }
            calls++;
            final var read = this.mannequins.label(actorId);
            if (!read.succeeded() || read.value().isEmpty()) { continue; }
            final var current = read.value().orElseThrow();
            if (!current.actorId().equals(actorId) || !current.bodyId().equals(binding.body())
                || !current.worldId().equals(binding.world())) { continue; }
            // A restored live private line or foreign publication is not a stale public name.
            if (current.label().isPresent() && (current.label().orElseThrow().visibility() == OverheadLabel.Visibility.CAPTURED_ONLY
                || !current.writer().equals(Optional.of(VillagerOwnership.PLUGIN_KEY)))) { continue; }
            if (wanted.equals(current.label())) {
                this.applied.put(actorId, new Applied(binding, wanted));
                continue;
            }
            if (calls >= MAX_UPDATES_PER_PASS) { continue; }
            calls++;
            final var written = this.mannequins.setLabel(VillagerOwnership.PLUGIN_KEY,
                new LabelUpdate(actorId, binding.body(), binding.world(),
                    current.label().isPresent() ? Optional.of(current.revision()) : Optional.empty(), wanted));
            if (written.succeeded() && written.value().filter(value -> value.actorId().equals(actorId)
                && value.bodyId().equals(binding.body()) && value.worldId().equals(binding.world())
                && value.label().equals(wanted)).isPresent()) {
                this.applied.put(actorId, new Applied(binding, wanted));
            }
        }
        this.applied.keySet().retainAll(seen);
        return calls;
    }

    private record Binding(UUID identity, UUID body, UUID world) { }
    private record Applied(Binding binding, Optional<OverheadLabel> label) { }

    /** Forgets what was applied, so the next passes rewrite every label. */
    public void refresh() {
        this.applied.clear();
    }

    /**
     * Forgets what was applied to some residents, whose label something else changed.
     *
     * @param actorIds the residents
     */
    public void forget(final Set<ActorId> actorIds) {
        this.applied.keySet().removeAll(actorIds);
    }
}
