package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.villagers.api.VillagerKill;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentDirectory;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Tells a village when one of its residents killed a hostile mob (Villagers API 3.10; Minds as director, 2026-11-15: a
 * guard's kill as a village event), from Core's {@code actor_killed} event (Core API 3.6, {@link CoreEventDetail.ActorKill}),
 * which names the actor whose blow or arrow killed a creature. A kill counts when the killer is a resident the latest
 * capture places in a village (else the directory's binding, with its village from the capture) and the creature is a
 * hostile mob by its type ({@link #HOSTILE}); anything else Core reports, a cow or a sheep, is not told. Registered by the
 * runtime host on the Core event router; it hands each kill to the village event sink, and says it in the plugin's
 * ordinary log (kind, place, village; Minds, as director, 2026-11-15: so a guard's spider and its string can be seen).
 * Keeps no state. Server-thread only.
 */
final class VillagerResidentKills {
    /** Core's event code for a creature an actor killed. */
    static final String CODE = "actor_killed";
    /** The mobs a kill of which is told: Minecraft's hostile mobs. */
    static final Set<String> HOSTILE = Set.of(
        "minecraft:zombie", "minecraft:husk", "minecraft:drowned", "minecraft:zombie_villager", "minecraft:skeleton", "minecraft:stray",
        "minecraft:bogged", "minecraft:wither_skeleton", "minecraft:spider", "minecraft:cave_spider", "minecraft:creeper",
        "minecraft:witch", "minecraft:pillager", "minecraft:vindicator", "minecraft:evoker", "minecraft:illusioner", "minecraft:ravager",
        "minecraft:vex", "minecraft:phantom", "minecraft:slime", "minecraft:magma_cube", "minecraft:silverfish", "minecraft:endermite",
        "minecraft:blaze", "minecraft:ghast", "minecraft:hoglin", "minecraft:zoglin", "minecraft:piglin_brute", "minecraft:guardian",
        "minecraft:elder_guardian", "minecraft:shulker", "minecraft:breeze", "minecraft:warden"
    );

    private final Supplier<VillagerResidentCapture> capture;
    private final VillagerResidentDirectory directory;
    private BiConsumer<String, VillagerKill> sink = (village, kill) -> { };

    /**
     * @param capture the latest resident capture
     * @param directory the live binding index, for a resident the capture has lost
     * @param logger where each kill is said, whether or not activity lines are on (Minds, as director, 2026-11-15)
     */
    VillagerResidentKills(final Supplier<VillagerResidentCapture> capture, final VillagerResidentDirectory directory,
        final java.util.logging.Logger logger) {
        this.capture = Objects.requireNonNull(capture, "capture");
        this.directory = Objects.requireNonNull(directory, "directory");
        this.logger = VillagerActivityLogger.plain(Objects.requireNonNull(logger, "logger"));
    }

    private final java.util.logging.Logger logger;

    /** @param sink where each kill goes, by village */
    void onKills(final BiConsumer<String, VillagerKill> sink) {
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Tells a resident's kill of a hostile mob to its village.
     *
     * @param event a Core {@code CONTROL} event
     */
    void onEvent(final CoreEvent event) {
        if (!CODE.equals(event.code()) || event.actorId().isEmpty()
            || !(event.detail().orElse(null) instanceof CoreEventDetail.ActorKill kill) || !HOSTILE.contains(kill.entityTypeKey())) {
            return;
        }
        final ActorId killer = event.actorId().orElseThrow();
        final VillagerResidentCapture now = this.capture.get();
        final Optional<VillagerResidentView> view = now.byActor(killer);
        final Optional<VillagerResident> resident = view.map(VillagerResidentView::resident).or(() -> this.directory.residentForActor(killer));
        final Optional<String> village = view.map(VillagerResidentView::villageKey)
            .or(() -> resident.flatMap(found -> now.residents().stream()
                .filter(other -> other.resident().identityId().equals(found.identityId())).findFirst().map(VillagerResidentView::villageKey)));
        if (resident.isEmpty() || village.isEmpty()) {
            return;
        }
        this.logger.info(resident.orElseThrow().identityName() + " of village " + village.orElseThrow() + " killed a "
            + kill.entityTypeKey().replace("minecraft:", "") + " at " + (int) Math.floor(kill.x()) + "," + (int) Math.floor(kill.y()) + ","
            + (int) Math.floor(kill.z()) + ".");
        this.sink.accept(village.orElseThrow(), new VillagerKill(resident.orElseThrow().identityId(), kill.entityTypeKey(), kill.worldId(),
            kill.x(), kill.y(), kill.z()));
    }
}
