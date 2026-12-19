package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.PerceptionSnapshot;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerThreatPolicy;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.defence.VillagerResidentLookout;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.bukkit.Location;

/**
 * Answers village defence's questions about residents from the runtime's latest capture and
 * Core's perception.
 *
 * <p>A resident's home is the space within {@link #HOME_RADIUS_BLOCKS} horizontally and
 * {@link #HOME_HEIGHT_BLOCKS} vertically of its bed; where homes overlap, the nearest bed owns
 * the block. A witness is an awake resident (any phase but {@code SLEEPING}) whose body stands
 * within {@link #WITNESS_RADIUS_BLOCKS} of the place and whose {@code perception().scene} (what
 * its eyes could see by turning) holds the player; at most {@link #MAX_WITNESS_READS} residents,
 * nearest first, are asked. A line is said through {@link VillagerSpeech} above the speaker's
 * head and is also sent to the listener's chat as {@code <Name> line} through {@link PlayerChat}
 * (the overhead line alone went unseen), whether or not Core put the label up,
 * because the offence is on record either way; a speaker missing from the capture is named
 * {@value #UNNAMED_SPEAKER}. A reported hostile player becomes a threat in
 * {@link VillagerThreatWatch} for its memory span. Each question is answered on the event's server
 * tick; nothing is remembered between them. Server-thread only.</p>
 */
public final class VillagerCaptureLookout implements VillagerResidentLookout {
    static final double HOME_RADIUS_BLOCKS = 8.0D;
    static final double HOME_HEIGHT_BLOCKS = 4.0D;
    static final double WITNESS_RADIUS_BLOCKS = 16.0D;
    static final int MAX_WITNESS_READS = 4;
    /** The chat name of a speaker the latest capture does not hold. */
    static final String UNNAMED_SPEAKER = "Villager";

    private final Supplier<VillagerResidentCapture> capture;
    private final PerceptionService perception;
    private final VillagerSpeech speech;
    private final VillagerThreatWatch watch;
    private final LongSupplier currentTick;
    private final PlayerChat chat;
    private final VillagerWarningPresentations warnings;

    /**
     * Creates the lookout.
     *
     * @param capture the latest capture, with called-up guards on duty
     * @param perception Core perception service for witnesses' scenes
     * @param speech the residents' lines
     * @param watch the village threats guards answer
     * @param currentTick the server tick
     * @param warnings optional literal warning presentation
     * @param chat where a line reaches its listener's chat window
     */
    public VillagerCaptureLookout(
        final Supplier<VillagerResidentCapture> capture,
        final PerceptionService perception,
        final VillagerSpeech speech,
        final VillagerThreatWatch watch,
        final LongSupplier currentTick,
        final PlayerChat chat,
        final VillagerWarningPresentations warnings
    ) {
        this.capture = java.util.Objects.requireNonNull(capture, "capture");
        this.perception = java.util.Objects.requireNonNull(perception, "perception");
        this.speech = java.util.Objects.requireNonNull(speech, "speech");
        this.watch = java.util.Objects.requireNonNull(watch, "watch");
        this.currentTick = java.util.Objects.requireNonNull(currentTick, "currentTick");
        this.chat = java.util.Objects.requireNonNull(chat, "chat");
        this.warnings = java.util.Objects.requireNonNull(warnings, "warnings");
    }

    @Override
    public Optional<Resident> byEntity(final UUID entityId) {
        return this.capture.get().residents().stream()
            .filter(view -> VillagerResidentDirectory.providerEntityId(view.snapshot()).filter(entityId::equals).isPresent())
            .findFirst()
            .map(VillagerCaptureLookout::resident);
    }

    @Override
    public Optional<Resident> homeOwner(final Location block) {
        if (block.getWorld() == null) {
            return Optional.empty();
        }
        return this.capture.get().residents().stream()
            .filter(view -> view.world().getUID().equals(block.getWorld().getUID()))
            .filter(view -> {
                final VillageBedOwnerKey bed = view.resident().owner();
                return horizontalSquared(bed.bedX() + 0.5D, bed.bedZ() + 0.5D, block) <= HOME_RADIUS_BLOCKS * HOME_RADIUS_BLOCKS
                    && Math.abs(bed.bedY() - block.getY()) <= HOME_HEIGHT_BLOCKS;
            })
            .min(Comparator.comparingDouble(view ->
                horizontalSquared(view.resident().owner().bedX() + 0.5D, view.resident().owner().bedZ() + 0.5D, block)))
            .map(VillagerCaptureLookout::resident);
    }

    @Override
    public Optional<Resident> witness(final UUID player, final Location at) {
        if (at.getWorld() == null) {
            return Optional.empty();
        }
        final List<VillagerResidentView> near = this.capture.get().residents().stream()
            .filter(view -> view.phase() != VillagerDailyPhase.SLEEPING && view.position() != null)
            .filter(view -> view.world().getUID().equals(at.getWorld().getUID()))
            .filter(view -> view.position().distanceSquared(at) <= WITNESS_RADIUS_BLOCKS * WITNESS_RADIUS_BLOCKS)
            .sorted(Comparator.comparingDouble(view -> view.position().distanceSquared(at)))
            .limit(MAX_WITNESS_READS)
            .toList();
        for (VillagerResidentView view : near) {
            final ApiResult<PerceptionSnapshot> scene = this.perception.scene(view.actorId());
            if (scene.succeeded() && scene.value()
                .map(snapshot -> snapshot.entities().stream().anyMatch(fact -> fact.entityId().equals(player)))
                .orElse(false)) {
                return Optional.of(resident(view));
            }
        }
        return Optional.empty();
    }

    @Override
    public void say(final ActorId speaker, final String line, final UUID listener) {
        this.speech.say(speaker, line, listener, this.currentTick.getAsLong());
        final var character=this.capture.get().byActor(speaker).map(view->view.resident().identityId());
        if (!this.warnings.present(speaker, character, listener, line)) {
            this.chat.tell(listener, chatLine(this.speakerName(speaker), line));
        }
    }

    /**
     * Formats a resident's line for chat, the way a player's chat line reads.
     *
     * @param speakerName the resident's name
     * @param line what it says
     * @return {@code <speakerName> line}
     */
    static String chatLine(final String speakerName, final String line) {
        return "<" + speakerName + "> " + line;
    }

    /**
     * The Paper delivery of {@link PlayerChat}: sends the message to the player when online.
     *
     * @param player the player's entity id
     * @param message plain text
     */
    public static void tellOnline(final UUID player, final String message) {
        final org.bukkit.entity.Player online = org.bukkit.Bukkit.getPlayer(player);
        if (online != null) {
            online.sendMessage(net.kyori.adventure.text.Component.text(message));
        }
    }

    @Override
    public void report(final UUID player, final String villageKey, final Location at) {
        if (at.getWorld() != null) {
            this.watch.report(
                villageKey, player, VillagerThreatPolicy.PLAYER_TYPE, VillagerWorldPositions.of(at),
                this.currentTick.getAsLong()
            );
        }
    }

    private String speakerName(final ActorId speaker) {
        return this.capture.get().residents().stream()
            .filter(view -> view.actorId().equals(speaker))
            .map(view -> view.resident().identityName())
            .filter(name -> !name.isBlank())
            .findFirst()
            .orElse(UNNAMED_SPEAKER);
    }

    private static Resident resident(final VillagerResidentView view) {
        return new Resident(view.actorId(), view.villageKey());
    }

    private static double horizontalSquared(final double x, final double z, final Location at) {
        final double dx = x - at.getX();
        final double dz = z - at.getZ();
        return dx * dx + dz * dz;
    }

    /** Delivers a resident's line to a player's chat window. */
    @FunctionalInterface
    public interface PlayerChat {
        /**
         * Sends one plain chat line to a player; a player who is not online gets nothing.
         *
         * @param player the player's entity id
         * @param message the formatted line
         */
        void tell(UUID player, String message);
    }
}
