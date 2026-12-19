package ai.epic.villagers.command;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.mannequin.MannequinService;
import ai.epic.core.api.mannequin.OverheadLabel;
import ai.epic.villagers.population.VillagerResident;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Formats the lines {@code /epicaivillagers residents} prints: each resident's durable roster row
 * joined with its village ({@code village=<key>}, then {@code (<name>)} once a consumer named it, so
 * a scripted player can tell which village a resident lives in and what it is called) and with what
 * Core reports about its body now.
 *
 * <p>The body part reads Core's actor snapshot: the mannequin's entity UUID (the value of its
 * {@value #MANNEQUIN_PROVIDER} provider key, the id a player-side tool targets), its lifecycle
 * state, and its last recorded position; and Core's overhead label for the actor (API 2.56,
 * {@code mannequins().label(ActorId)}) with the number of players it is hidden from. A read Core
 * refuses prints its code in place of the value, so an unbound or unknown actor still gets a
 * line. Read-only; server-thread only, as the command is.</p>
 */
final class VillagerResidentLines {
    /** Core's provider-key namespace for a Paper mannequin body. */
    static final String MANNEQUIN_PROVIDER = "paper-mannequin";

    private final ActorService actors;
    private final MannequinService mannequins;
    private java.util.function.Function<VillagerResident, String> village = resident -> "unknown";

    VillagerResidentLines(final ActorService actors, final MannequinService mannequins) {
        this.actors = Objects.requireNonNull(actors, "actors");
        this.mannequins = Objects.requireNonNull(mannequins, "mannequins");
    }

    /**
     * Tells the lines each resident's village.
     *
     * @param village a resident's village key, followed by {@code " (<name>)"} once the village has
     *     a name, as the operator's other lists print it
     */
    void villages(final java.util.function.Function<VillagerResident, String> village) {
        this.village = Objects.requireNonNull(village, "village");
    }

    /**
     * Formats one resident.
     *
     * @param resident roster row
     * @return the line, starting with {@code - }
     */
    String line(final VillagerResident resident) {
        return "- " + resident.identityName()
            + " role=" + resident.owner().professionId()
            + " gender=" + resident.owner().genderId()
            + " schedule=" + resident.scheduleKind().name().toLowerCase(Locale.ROOT)
            + " bed=" + resident.bedSlotKey()
            + " village=" + this.village.apply(resident)
            + " actor=" + resident.actorId()
            + this.body(resident);
    }

    private String body(final VillagerResident resident) {
        final ApiResult<ActorSnapshot> read = this.actors.snapshot(resident.actorId());
        if (!read.succeeded()) {
            return " body=" + read.code();
        }
        final ActorSnapshot snapshot = read.value().orElseThrow();
        final String entity = MANNEQUIN_PROVIDER.equals(snapshot.providerKey().namespace())
            ? snapshot.providerKey().value() : "none";
        final String position = snapshot.position()
            .map(at -> String.format(Locale.ROOT, "%s %.1f %.1f %.1f", at.worldKey(), at.x(), at.y(), at.z()))
            .orElse("unknown");
        return " entity=" + entity
            + " state=" + snapshot.lifecycleState().name().toLowerCase(Locale.ROOT)
            + " at=" + position
            + this.label(resident);
    }

    private String label(final VillagerResident resident) {
        final ApiResult<ai.epic.core.api.mannequin.LabelPublicationSnapshot> read = this.mannequins.label(resident.actorId());
        if (!read.succeeded()) {
            return " label=" + read.code();
        }
        return read.value().flatMap(ai.epic.core.api.mannequin.LabelPublicationSnapshot::label)
            .map(current -> " label=\"" + current.text().replace('\n', '/') + "\" visibility=" + current.visibility() + " viewers=" + current.viewers().size())
            .orElse(" label=none");
    }
}
