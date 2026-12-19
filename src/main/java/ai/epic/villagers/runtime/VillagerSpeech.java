package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.control.LookRequest;
import ai.epic.core.api.mannequin.LabelPublicationSnapshot;
import ai.epic.core.api.mannequin.LabelUpdate;
import ai.epic.core.api.mannequin.MannequinService;
import ai.epic.core.api.mannequin.OverheadLabel;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.population.VillagerResidentDirectory;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Owns ephemeral warning/consumer publications, not native delivery. Consumer speech preserves
 * its original UUID allowlist; Core owns default-hidden tracking, persisted UTC expiry and restore.
 * Ordinary warnings remain explicitly public for100ticks. Every line retains original character,
 * body/world and Core publication revision, so expiry/stop cannot clear a newer or foreign label.
 * Unknown writes/cleanup retain uncertainty; there is no public visibility fallback. Server-thread only.
 */
public final class VillagerSpeech {
    static final long SPEECH_TICKS = 100L;
    private final MannequinService mannequins;
    private final ControlService control;
    private final ActorService actors;
    private final Function<ActorId, Optional<UUID>> identities;
    private final Supplier<Instant> clock;
    private final Map<ActorId, Line> lines = new HashMap<>();

    /**
     * @param mannequins Core label publication owner
     * @param control Core look owner
     * @param actors current Core binding evidence
     * @param identities current Villagers character identity
     * @param clock host UTC clock, never a server-tick epoch
     */
    public VillagerSpeech(final MannequinService mannequins, final ControlService control,
        final ActorService actors, final Function<ActorId, Optional<UUID>> identities,
        final Supplier<Instant> clock) {
        this.mannequins = java.util.Objects.requireNonNull(mannequins, "mannequins");
        this.control = java.util.Objects.requireNonNull(control, "control");
        this.actors = java.util.Objects.requireNonNull(actors, "actors");
        this.identities = java.util.Objects.requireNonNull(identities, "identities");
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
    }

    /**
     * Shows an ordinary public warning and asks Core to face its listener, without widening any
     * captured consumer line. Publication is not evidence that a player received/rendered it.
     * @param speaker resident
     * @param text literal warning
     * @param listener player addressed by the warning
     * @param currentTick policy tick
     * @return whether the exact publication was accepted
     */
    public boolean say(final ActorId speaker, final String text, final UUID listener, final long currentTick) {
        final Instant deadline = this.clock.get().plusMillis(SPEECH_TICKS * 50L);
        final OverheadLabel label = new OverheadLabel(text, OverheadLabel.Visibility.PUBLIC_EXCEPT,
            Set.of(), Optional.of(deadline));
        final Line published = this.publish(speaker, label, currentTick + SPEECH_TICKS, false);
        if (published == null) { return false; }
        final boolean accepted = this.control.look(LookRequest.atEntity(VillagerOwnership.PLUGIN_KEY, speaker, listener)).succeeded();
        if (this.lines.get(speaker) == published) { published.looking |= accepted; }
        return this.lines.get(speaker) == published;
    }

    /**
     * Publishes only to the original captured UUIDs with a deadline computed once from host UTC.
     * @param speaker resident
     * @param text literal consumer line
     * @param audience original captured viewers, never recomputed from online players
     * @param ticks caller duration
     * @param currentTick policy tick
     * @return whether the exact publication was accepted
     */
    public boolean relay(final ActorId speaker, final String text, final Set<UUID> audience,
                         final int ticks, final long currentTick) {
        final OverheadLabel label = OverheadLabel.captured(text, Set.copyOf(audience),
            this.clock.get().plusMillis(Math.multiplyExact((long) ticks, 50L)));
        return this.publish(speaker, label, Math.addExact(currentTick, ticks), true) != null;
    }

    private Line publish(final ActorId actor, final OverheadLabel label, final long untilTick, final boolean relayed) {
        final Speaker source = this.speaker(actor).orElse(null);
        if (source == null) { return null; }
        final Line previous = this.lines.get(actor);
        final Line pending = new Line(untilTick, previous != null && previous.looking, relayed, label, source);
        // This exact object is the local publication token; callbacks may supersede it but never be overwritten by its reply.
        this.lines.put(actor, pending);
        try {
            final var written = this.mannequins.setLabel(VillagerOwnership.PLUGIN_KEY,
                new LabelUpdate(actor, source.body(), source.world(), Optional.empty(), Optional.of(label)));
            if (this.lines.get(actor) != pending) { return null; }
            final var receipt = written.value().filter(value -> written.succeeded() && bound(value, actor, source)
                && value.writer().equals(Optional.of(VillagerOwnership.PLUGIN_KEY))
                && value.label().equals(Optional.of(label))).orElse(null);
            if (receipt == null) { return null; } // retain unknown publication identity; no value-equality cleanup
            pending.revision = Optional.of(receipt.revision());
            if (!this.speaker(actor).equals(Optional.of(source))) { return null; }
            return this.lines.get(actor) == pending ? pending : null;
        } catch (RuntimeException unavailable) {
            return null; // a lost reply never authorizes guessed cleanup or a public fallback
        }
    }

    /** @param actor resident @return whether an owned warning currently reserves its label */
    public boolean warning(final ActorId actor) {
        final Line line = this.lines.get(actor);
        return line != null && !line.relayed;
    }

    /** @param currentTick policy tick @return actors whose own exact line is confirmed ended */
    public Set<ActorId> tick(final long currentTick) {
        final Set<ActorId> ended = new HashSet<>();
        final Instant now = this.clock.get();
        for (var entry : Map.copyOf(this.lines).entrySet()) {
            final Line line = entry.getValue();
            if (currentTick >= line.untilTick || !now.isBefore(line.expected.expiresAt().orElseThrow())) {
                final Clear result = this.clear(entry.getKey(), line);
                if (result != Clear.UNKNOWN) { this.end(entry.getKey(), line, result == Clear.CLEARED); }
                if (result == Clear.CLEARED) { ended.add(entry.getKey()); }
            }
        }
        return Set.copyOf(ended);
    }

    /** @return residents with a retained live/uncertain publication */
    public Set<ActorId> speaking() { return Set.copyOf(this.lines.keySet()); }

    /** One bounded CAS cleanup attempt per line; uncertainty retains its original identity. */
    public Set<ActorId> stop() {
        final Set<ActorId> unresolved = new HashSet<>();
        Map.copyOf(this.lines).forEach((actor, line) -> {
            final Clear result = this.clear(actor, line);
            if (result == Clear.UNKNOWN) { unresolved.add(actor); }
            else { this.end(actor, line, result == Clear.CLEARED); }
        });
        return Set.copyOf(unresolved);
    }

    private void end(final ActorId actor, final Line line, final boolean releaseLook) {
        if (this.lines.get(actor) != line) { return; }
        this.lines.remove(actor);
        if (releaseLook && line.looking) { this.control.releaseLook(VillagerOwnership.PLUGIN_KEY, actor); }
    }

    private Optional<Speaker> speaker(final ActorId actor) {
        try {
            final var identity = this.identities.apply(actor);
            final var read = this.actors.snapshot(actor);
            if (identity.isEmpty() || !read.succeeded() || read.value().isEmpty()) { return Optional.empty(); }
            final var body = read.value().orElseThrow();
            if (!body.actorId().equals(actor) || !body.bindingAvailable() || body.position().isEmpty()
                || !body.ownerKey().namespace().equals(VillagerOwnership.PLUGIN_KEY.value())
                || !this.identities.apply(actor).equals(identity)) { return Optional.empty(); }
            return VillagerResidentDirectory.providerEntityId(body).map(id ->
                new Speaker(identity.orElseThrow(), id, body.position().orElseThrow().worldId(), body.ownerKey()));
        } catch (RuntimeException unavailable) { return Optional.empty(); }
    }

    private Clear clear(final ActorId actor, final Line line) {
        try {
            if (this.lines.get(actor) != line) { return Clear.SUPERSEDED; }
            final var source = this.speaker(actor);
            if (source.isEmpty()) { return Clear.UNKNOWN; }
            if (!source.equals(Optional.of(line.source))) { return Clear.SUPERSEDED; }
            final var read = this.mannequins.label(actor);
            if (!read.succeeded() || read.value().isEmpty()) { return Clear.UNKNOWN; }
            if (this.lines.get(actor) != line) { return Clear.SUPERSEDED; }
            final var fresh = this.speaker(actor);
            if (fresh.isEmpty()) { return Clear.UNKNOWN; }
            if (!fresh.equals(source)) { return Clear.SUPERSEDED; }
            final var current = read.value().orElseThrow();
            if (!bound(current, actor, line.source)) { return Clear.SUPERSEDED; }
            if (current.label().isEmpty()) { return Clear.CLEARED; } // Core already normalized expiry
            if (!current.writer().equals(Optional.of(VillagerOwnership.PLUGIN_KEY))
                || !current.label().equals(Optional.of(line.expected))) { return Clear.SUPERSEDED; }
            if (line.revision.isEmpty()) { return Clear.UNKNOWN; }
            if (!line.revision.equals(Optional.of(current.revision()))) { return Clear.SUPERSEDED; }
            final var cleared = this.mannequins.setLabel(VillagerOwnership.PLUGIN_KEY,
                new LabelUpdate(actor, line.source.body(), line.source.world(), line.revision, Optional.empty()));
            return cleared.succeeded() && cleared.value().filter(value -> bound(value, actor, line.source)
                && value.label().isEmpty()).isPresent() ? Clear.CLEARED : Clear.UNKNOWN;
        } catch (RuntimeException unavailable) { return Clear.UNKNOWN; }
    }

    private static boolean bound(final LabelPublicationSnapshot value, final ActorId actor, final Speaker source) {
        return value.actorId().equals(actor) && value.bodyId().equals(source.body()) && value.worldId().equals(source.world());
    }

    private enum Clear { CLEARED, SUPERSEDED, UNKNOWN }
    private record Speaker(UUID identity, UUID body, UUID world, OwnerKey owner) { }
    private static final class Line {
        private final long untilTick;
        private boolean looking;
        private final boolean relayed;
        private final OverheadLabel expected;
        private final Speaker source;
        private Optional<UUID> revision = Optional.empty();
        private Line(long untilTick, boolean looking, boolean relayed, OverheadLabel expected, Speaker source) {
            this.untilTick = untilTick; this.looking = looking; this.relayed = relayed;
            this.expected = expected; this.source = source;
        }
    }
}
