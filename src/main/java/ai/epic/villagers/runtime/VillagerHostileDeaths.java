package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.villagers.population.VillagerResidentDirectory;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Remembers where a mob or a player killed a resident, from Core's {@code ACTOR_LIFECYCLE} deaths: the place joins
 * {@link VillagerDeathPlaces}, which keeps replacements away from beds near it, and the errand the resident was on holds
 * for its village ({@link VillagerErrandHolds#died}). A death counts when Core's damage type names a mob, or is one
 * {@link VillagerErrandHolds#hostile} lists (a skeleton's arrow and a creeper's blast carry no "mob", live 2026-11-13).
 * The place is where the last capture saw the resident; one the capture has lost is placed at its bed, and holds no
 * errand. For guards only a bound, recently observed resident position is reported to
 * {@link VillagerGuardPatrolCoordinator}; the death event itself has no position. Its bed
 * fallback never dispatches a guard. Registered by the runtime host on the Core event router.
 * Server-thread only.
 */
final class VillagerHostileDeaths {
    private final Supplier<VillagerResidentCapture> capture;
    private final VillagerResidentDirectory directory;
    private final VillagerErrandHolds errands;
    private final VillagerDeathPlaces places;
    private final Function<UUID, World> worlds;
    private final LongSupplier tick;
    private final java.util.function.ObjLongConsumer<VillagerResidentView> visit;

    /**
     * @param capture the latest resident capture
     * @param directory the live binding index, for a resident the capture has lost
     * @param errands the errands held after a death
     * @param places the places replacements wait away from
     * @param worlds a world by id, null when it is not loaded
     * @param tick the server tick
     * @param visit receives a recently observed victim and the server tick for its guard's visit
     */
    VillagerHostileDeaths(
        final Supplier<VillagerResidentCapture> capture, final VillagerResidentDirectory directory, final VillagerErrandHolds errands,
        final VillagerDeathPlaces places, final Function<UUID, World> worlds, final LongSupplier tick,
        final java.util.function.ObjLongConsumer<VillagerResidentView> visit
    ) {
        this.capture = Objects.requireNonNull(capture, "capture");
        this.directory = Objects.requireNonNull(directory, "directory");
        this.errands = Objects.requireNonNull(errands, "errands");
        this.places = Objects.requireNonNull(places, "places");
        this.worlds = Objects.requireNonNull(worlds, "worlds");
        this.tick = Objects.requireNonNull(tick, "tick");
        this.visit = Objects.requireNonNull(visit, "visit");
    }

    /** @param event a Core lifecycle event; anything but a hostile death is ignored */
    void onDeath(final CoreEvent event) {
        if (event.actorId().isEmpty() || !(event.detail().orElse(null) instanceof CoreEventDetail.ActorLifecycle lifecycle)
            || lifecycle.transition() != CoreEventDetail.ActorTransition.DIED
            || !lifecycle.damageTypeKey().orElse("").contains("mob") && !VillagerErrandHolds.hostile(lifecycle.damageTypeKey().orElse(""))) {
            return;
        }
        final ActorId actorId = event.actorId().orElseThrow();
        final VillagerResidentCapture observed = this.capture.get();
        final Optional<VillagerResidentView> seen = observed.byActor(actorId).filter(view -> view.position() != null);
        if (seen.isPresent()) {
            final VillagerResidentView view = seen.orElseThrow();
            final Location at = view.position();
            final long now = this.tick.getAsLong();
            if (view.snapshot().bindingAvailable() && now >= observed.capturedTick()
                && now - observed.capturedTick() <= VillagerRuntimeHost.RECONCILIATION_PERIOD_TICKS) {
                this.visit.accept(view, now);
            }
            // The errand it was on is held for its village, so the next in line is not sent straight after it.
            this.errands.lastErrand(actorId, this.tick.getAsLong()).ifPresent(errand -> this.errands.died(view.villageKey(), errand,
                view.world().getUID(), at.getX(), at.getY(), at.getZ(), view.resident().identityName(), view.world().getFullTime()));
            this.places.died(view.world().getUID(), at.getX(), at.getY(), at.getZ(), view.world().getFullTime());
            return;
        }
        this.directory.residentForActor(actorId).ifPresent(resident -> Optional.ofNullable(this.worlds.apply(resident.owner().worldUuid()))
            .ifPresent(world -> this.places.died(world.getUID(), resident.owner().bedX() + 0.5D, resident.owner().bedY(),
                resident.owner().bedZ() + 0.5D, world.getFullTime())));
    }
}
