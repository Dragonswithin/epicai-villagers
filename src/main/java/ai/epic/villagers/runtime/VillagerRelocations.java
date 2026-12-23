package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.population.VillagerForgetOutcome;
import ai.epic.villagers.population.VillagerForgottenVillages;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Sends the residents of a forgotten village to another village instead of removing them ("they
 * could just be walked to other nearby villages when there town is disabled"; in the question dialog "Walk them
 * over", by "Trader road", and "Go as bedless guests").
 *
 * <p>{@link #depart} is called by {@link VillagerForgottenVillages} for each resident as its village is forgotten.
 * {@link #fate} names the nearest village of the last capture that is not forgotten, or says why a resident cannot be sent:
 * a trader's trip, no actor in Core to send, or no such village. {@link #depart} goes by it, gives the resident a guest slot there,
 * a place at that village's middle that stands for the bed it does not have ({@code guest_slots}), has Core
 * {@code ActorService.rekey} its actor to that slot's owner key and moves its roster row
 * ({@link VillagerResidentRoster#move}). From that moment it is a member of the new village and of no forgotten
 * bed: the same character, body and goods, with what it owes players unchanged, and no removal is published. The
 * journey is kept in {@code relocations} before Core is asked anything.</p>
 *
 * <p>{@link #tick} then walks each traveller there on the travelling traders' road: one Core navigation request in
 * {@code SIMULATED_TRANSIT} to the place {@link VillagerTraderRoad#target} names, under a hold Villagers keeps
 * (reason {@link #REASON}) while a road is under way, so no other behavior drives it; between tries it is free, so
 * that the owners which bring a body down from leaves, a perch or a pit can reach it. A traveller that stands within {@link #ARRIVED_BLOCKS}
 * of its slot in the new village has arrived, and its row is dropped. A road Core refuses, fails or loses, a body
 * shut in, a restart and a park all leave the row as it is; the road is asked again no sooner than
 * {@link #RETRY_TICKS} after the last asking, from wherever the body stands. A traveller without a body waits for
 * Core, which resumes its own roads; one Core has no actor for at all for {@link #LOST_TICKS}, as after an unpark
 * that could not set it down on the road, is handed to {@link #onLost} to be put back at its place in the new village
 * as itself, where it then counts as arrived. One whose character has left the roster, as by a death on the road, is dropped
 * and said. At a park, {@link #onTheRoadAt} reads the active request for this character and actor before Core removes it.</p>
 *
 * <p>As a guest it sleeps by the route {@code VillagerDailyRhythmCoordinator} gives a missing bed and takes a free
 * bed through {@code VillagerLostBeds}, which ends its guest slot ({@link #left}). A guest slot is no bed:
 * {@code VillagerReplacementCoordinator} retires the debt of a guest that died ({@link #guestSlot}), and no bed scan
 * finds it. Server-thread only.</p>
 */
public final class VillagerRelocations implements VillagerForgottenVillages.Relocator {
    /** The reason code of the hold a traveller is under. */
    public static final String REASON = "relocating";
    static final double ARRIVED_BLOCKS = 64.0D;
    static final long RETRY_TICKS = 1200L;
    /** How long Core may have no actor for a traveller before it is put back at its place in the new village. */
    static final long LOST_TICKS = 600L;
    private static final int HOLD_TICKS = 200;

    /** Where the traders' road sets a body down in a village ({@link VillagerTraderRoad#target}). */
    @FunctionalInterface
    public interface RoadTargets {
        /**
         * Resolves the destination for a journey on the server thread.
         * @param villageKey selected receiving village
         * @param worldId world shared by the traveller and the destination
         * @param capture current resident and village observations
         * @return a known arrival position, or empty when none is available
         */
        Optional<WorldPosition> target(String villageKey, UUID worldId, VillagerResidentCapture capture);
    }

    private record Journey(UUID identity, UUID world, String village, String from, Optional<NavigationRequestId> request) { }

    private final VillagerDatabase database;
    private final ActorService actors;
    private final NavigationService navigation;
    private final VillagerEngagementRegistry engagements;
    private final VillagerResidentRoster roster;
    private final java.util.function.Supplier<Set<ActorId>> onTrips;
    private final RoadTargets targets;
    private Predicate<VillageBedOwnerKey> forgotten = owner -> false;
    private final Logger logger;
    private final Map<UUID, Journey> journeys = new HashMap<>();
    private final Map<UUID, Long> asked = new HashMap<>();
    private final Map<UUID, Long> gone = new HashMap<>();
    private java.util.function.Consumer<VillagerResident> lost = resident -> { };
    private final Set<String> guestSlots = new HashSet<>();
    private VillagerResidentCapture capture = VillagerResidentCapture.incomplete(0L);

    /**
     * Loads the journeys under way and the guest slots.
     *
     * @param database the committed state owner
     * @param actors Core's actor service
     * @param navigation Core's navigation service
     * @param engagements Villagers' holds
     * @param roster the resident roster
     * @param onTrips the traders on a trip now, who are not sent
     * @param targets where the traders' road ends in a village
     * @param logger the plugin's logger
     * @throws IOException when the rows cannot be read
     */
    public VillagerRelocations(final VillagerDatabase database, final ActorService actors, final NavigationService navigation,
        final VillagerEngagementRegistry engagements, final VillagerResidentRoster roster,
        final java.util.function.Supplier<Set<ActorId>> onTrips, final RoadTargets targets, final Logger logger) throws IOException {
        this.database = database;
        this.actors = actors;
        this.navigation = navigation;
        this.engagements = engagements;
        this.roster = roster;
        this.onTrips = onTrips;
        this.targets = targets;
        this.logger = logger;
        database.read(connection -> {
            try (var query = connection.prepareStatement("SELECT identity_id, world_id, village_key, from_village, request_id FROM relocations");
                var rows = query.executeQuery()) {
                while (rows.next()) {
                    final String request = rows.getString(5);
                    final Journey journey = new Journey(UUID.fromString(rows.getString(1)), UUID.fromString(rows.getString(2)), rows.getString(3),
                        rows.getString(4), request.isEmpty() ? Optional.empty() : Optional.of(new NavigationRequestId(UUID.fromString(request))));
                    this.journeys.put(journey.identity(), journey);
                }
            }
            try (var query = connection.prepareStatement("SELECT bed_slot_key FROM guest_slots"); var rows = query.executeQuery()) {
                while (rows.next()) {
                    this.guestSlots.add(rows.getString(1));
                }
            }
            return null;
        });
    }

    /** Sets which beds belong to forgotten villages, which nobody is sent to. */
    public void forgotten(final Predicate<VillageBedOwnerKey> forgotten) {
        this.forgotten = java.util.Objects.requireNonNull(forgotten, "forgotten");
    }

    /** Sets who puts back a traveller Core has no actor for any more ({@code VillagerReplacementCoordinator#putBack}). */
    public void onLost(final java.util.function.Consumer<VillagerResident> lost) {
        this.lost = java.util.Objects.requireNonNull(lost, "lost");
    }

    /** @param actorId an actor @return whether it is a traveller Core still has an actor for, bodiless on purpose */
    public boolean onTheRoad(final ActorId actorId) {
        return this.travelling(actorId) && this.actors.snapshot(actorId).value().isPresent();
    }

    /** @param identityId the persistent character identity @return whether its relocation is still underway */
    public boolean relocating(final UUID identityId) {
        return this.journeys.containsKey(identityId);
    }

    /**
     * Reads the current physical or simulated position on a character's saved relocation request.
     * A finished road or a request for a previous body cannot locate its current actor.
     *
     * @param identityId the character that owns the journey
     * @param actorId the actor Core currently lists under its owner key
     * @return the retained position on the active road, when Core has one
     */
    public Optional<WorldPosition> onTheRoadAt(final UUID identityId, final ActorId actorId) {
        return Optional.ofNullable(this.journeys.get(identityId)).flatMap(Journey::request)
            .flatMap(request -> this.navigation.status(request).value())
            .filter(status -> status.actorId().equals(actorId) && !VillagerTraderRoad.ended(status.state()))
            .flatMap(ai.epic.core.api.navigation.NavigationStatus::currentPosition);
    }

    /** @param bedSlotKey a bed slot @return whether it is a guest's place and no bed */
    public boolean guestSlot(final String bedSlotKey) {
        return this.guestSlots.contains(bedSlotKey);
    }

    /** @return the actors still on their way to a new village */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new HashSet<>();
        for (VillagerResident resident : this.roster.all()) {
            if (this.journeys.containsKey(resident.identityId())) {
                active.add(resident.actorId());
            }
        }
        return Set.copyOf(active);
    }

    /** @param actorId an actor @return whether it is a traveller, which may have no body on purpose */
    public boolean travelling(final ActorId actorId) {
        return this.activeActorIds().contains(actorId);
    }

    /** @return one line per traveller, for the operator */
    public List<String> lines() {
        return this.journeys.values().stream().map(journey -> "Relocating character " + journey.identity() + " from " + journey.from()
            + " to " + journey.village() + " road=" + journey.request().map(id -> id.value().toString()).orElse("not asked")).sorted().toList();
    }

    /** The slot a resident left for a real bed is no guest slot any more. */
    public void left(final String bedSlotKey) {
        if (this.guestSlots.remove(bedSlotKey)) {
            try {
                this.database.write(connection -> {
                    try (var delete = connection.prepareStatement("DELETE FROM guest_slots WHERE bed_slot_key = ?")) {
                        delete.setString(1, bedSlotKey);
                        delete.executeUpdate();
                    }
                });
            } catch (IOException failure) {
                this.logger.warning("Could not clear guest slot " + bedSlotKey + ": " + failure.getMessage());
            }
        }
    }

    @Override
    public VillagerForgetOutcome.Fate fate(final VillagerResident resident, final String fromVillage) {
        if (this.onTrips.get().contains(resident.actorId())) {
            return VillagerForgetOutcome.Fate.removed(resident, "away on a trader's trip");
        }
        if (!this.actors.byOwnerKey(resident.owner().ownerKey()).succeeded()) {
            return VillagerForgetOutcome.Fate.removed(resident, "EpicAI-Core has no actor for it: parked, or its body is lost");
        }
        return this.nearest(resident, fromVillage).map(village -> VillagerForgetOutcome.Fate.goes(resident, village.key()))
            .orElseGet(() -> VillagerForgetOutcome.Fate.removed(resident, this.capture.complete()
                ? "no other village of that world has a resident with a living body now"
                : "the villages have not been read yet since the server started"));
    }

    @Override
    public boolean depart(final VillagerResident resident, final String fromVillage) {
        final VillagerResidentCapture.Village village = this.fate(resident, fromVillage).goesTo()
            .map(this.capture.villages()::get).orElse(null);
        if (village == null) {
            return false;
        }
        final VillageBedOwnerKey old = resident.owner();
        VillageBedOwnerKey slot = null;
        for (int offset = 0; offset < 256 && slot == null; offset++) {
            final VillageBedOwnerKey candidate = new VillageBedOwnerKey(old.worldUuid(), village.center().getBlockX() + offset,
                village.center().getBlockY(), village.center().getBlockZ(), old.professionId(), old.genderId());
            if (this.roster.byBedSlot(candidate.bedSlotKey()).isEmpty() && !this.guestSlots.contains(candidate.bedSlotKey())) {
                slot = candidate;
            }
        }
        if (slot == null) {
            return false;
        }
        final VillageBedOwnerKey guest = slot;
        final Journey journey = new Journey(resident.identityId(), old.worldUuid(), village.key(), fromVillage, Optional.empty());
        try {
            // The journey and its guest slot are kept before Core is asked anything.
            this.database.writeDurable(connection -> {
                try (var insert = connection.prepareStatement("INSERT OR REPLACE INTO guest_slots VALUES (?, ?, ?)")) {
                    insert.setString(1, guest.bedSlotKey());
                    insert.setString(2, village.key());
                    insert.setString(3, old.worldUuid().toString());
                    insert.executeUpdate();
                }
                write(connection, journey);
            });
        } catch (IOException failure) {
            this.logger.log(Level.SEVERE, "Could not keep " + resident.identityName() + "'s journey; it is not sent.", failure);
            return false;
        }
        this.guestSlots.add(guest.bedSlotKey());
        final ApiResult<ActorId> rekeyed = this.actors.rekey(VillagerOwnership.PLUGIN_KEY, old.ownerKey(), guest.ownerKey());
        boolean moved = false;
        if (rekeyed.succeeded()) {
            try {
                moved = this.roster.move(resident.bedSlotKey(), guest).isPresent();
            } catch (IOException failure) {
                this.logger.log(Level.SEVERE, "Could not record " + resident.identityName() + "'s place in " + village.key() + ".", failure);
            }
            if (!moved) {
                this.actors.rekey(VillagerOwnership.PLUGIN_KEY, guest.ownerKey(), old.ownerKey());
            }
        }
        if (!moved) {
            this.left(guest.bedSlotKey());
            this.forget(journey.identity());
            this.logger.warning(resident.identityName() + " could not be sent to " + village.key() + " (" + rekeyed.code() + ").");
            return false;
        }
        this.journeys.put(journey.identity(), journey);
        this.logger.info(resident.identityName() + " of forgotten village " + fromVillage + " sets out for " + village.key()
            + " as its guest, the same character.");
        return true;
    }

    /** Keeps the newest complete capture, read at rest too, so a destination is known whenever a village is forgotten. */
    public void seen(final VillagerResidentCapture capture) {
        if (capture.complete()) {
            this.capture = capture;
        }
    }

    /**
     * Advances every journey.
     *
     * @param currentTick the server tick
     * @param capture this pass's residents
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture) {
        if (capture.complete()) {
            this.capture = capture;
        }
        if (this.journeys.isEmpty()) {
            return;
        }
        final Map<UUID, VillagerResident> residents = new HashMap<>();
        this.roster.all().forEach(resident -> residents.put(resident.identityId(), resident));
        for (Journey journey : List.copyOf(this.journeys.values())) {
            final VillagerResident resident = residents.get(journey.identity());
            if (resident == null) {
                this.forget(journey.identity());
                this.logger.info("Character " + journey.identity() + ", on its way from " + journey.from() + " to " + journey.village()
                    + ", is no longer on the roster; its journey ends.");
                continue;
            }
            final VillagerResidentView view = capture.byActor(resident.actorId()).orElse(null);
            if (view == null || view.position() == null) {
                // No body: on the simulated road, unloaded or parked. Core resumes its own roads. But an actor Core no
                // longer has at all, as after an unpark that could not set it down, is put back at its new place.
                if (this.actors.byOwnerKey(resident.owner().ownerKey()).outcome() == ai.epic.core.api.ApiOutcome.NOT_FOUND) {
                    final long since = this.gone.computeIfAbsent(journey.identity(), ignored -> currentTick);
                    if (since != Long.MAX_VALUE && currentTick - since >= LOST_TICKS) {
                        this.gone.put(journey.identity(), Long.MAX_VALUE);
                        this.lost.accept(resident);
                    }
                } else {
                    this.gone.remove(journey.identity());
                }
                continue;
            }
            this.gone.remove(journey.identity());
            // Its slot is the new village's middle, or a bed there it has already been given.
            final VillageBedOwnerKey place = resident.owner();
            final Location at = view.position();
            if (at.getWorld().getUID().equals(place.worldUuid())
                && Math.hypot(place.bedX() + 0.5D - at.getX(), place.bedZ() + 0.5D - at.getZ()) <= ARRIVED_BLOCKS) {
                this.forget(journey.identity());
                this.release(resident.actorId());
                this.logger.info(resident.identityName() + " has arrived in " + journey.village() + " from forgotten village "
                    + journey.from() + " and lives there as a guest until it has a bed.");
                continue;
            }
            if (journey.request().isPresent()) {
                final var status = this.navigation.status(journey.request().orElseThrow()).value();
                if (status.isPresent() && !VillagerTraderRoad.ended(status.orElseThrow().state())) {
                    this.hold(resident.actorId(), currentTick);
                    continue;
                }
            }
            if (currentTick < this.asked.getOrDefault(journey.identity(), Long.MIN_VALUE) + RETRY_TICKS) {
                // Between tries it is not held, so the owners that bring a body down from leaves, a perch or a pit may act
                // (live 2026-11-22 on the test server: Victor's road failed every minute from a tree top while the hold kept them off).
                this.release(resident.actorId());
                continue;
            }
            this.asked.put(journey.identity(), currentTick);
            final Optional<WorldPosition> target = this.targets.target(journey.village(), journey.world(), capture);
            if (target.isEmpty()) {
                continue;
            }
            final ApiResult<NavigationRequestId> submitted = this.navigation.submit(new NavigationRequest(
                VillagerOwnership.PLUGIN_KEY, resident.actorId(), target.orElseThrow(), NavigationPriority.ROUTINE,
                NavigationMode.SIMULATED_TRANSIT, VillagerNavigationRequests.DRY_VILLAGE_ROUTE, VillagerTraderRoad.ARRIVAL, GroundGait.WALK));
            if (submitted.value().isEmpty()) {
                this.logger.info(resident.identityName() + "'s road to " + journey.village() + " was refused: " + submitted.code()
                    + "; asked again later.");
                continue;
            }
            this.hold(resident.actorId(), currentTick);
            final Journey taken = new Journey(journey.identity(), journey.world(), journey.village(), journey.from(), submitted.value());
            try {
                this.database.write(connection -> write(connection, taken));
                this.journeys.put(taken.identity(), taken);
            } catch (IOException failure) {
                this.logger.warning("Could not keep " + resident.identityName() + "'s road: " + failure.getMessage());
            }
            this.logger.info(resident.identityName() + " takes the road to " + journey.village() + ".");
        }
    }

    private Optional<VillagerResidentCapture.Village> nearest(final VillagerResident resident, final String fromVillage) {
        final VillageBedOwnerKey bed = resident.owner();
        return this.capture.villages().values().stream()
            .filter(village -> village.world().getUID().equals(bed.worldUuid()))
            // By key: a capture lists only the homes of residents with a body, so a bodiless resident's own bed is not in it.
            .filter(village -> !village.key().equals(fromVillage))
            .filter(village -> village.homesteads().stream().noneMatch(home -> home.bedSlotKey().equals(bed.bedSlotKey())))
            .filter(village -> village.homesteads().stream().noneMatch(this.forgotten))
            .min(Comparator.comparingDouble(village -> Math.hypot(village.center().getX() - bed.bedX(), village.center().getZ() - bed.bedZ())));
    }

    private void hold(final ActorId actor, final long currentTick) {
        final var held = this.engagements.activeFor(actor);
        if (held.isEmpty() || held.orElseThrow().holder().equals(VillagerOwnership.PLUGIN_KEY) && held.orElseThrow().reasonCode().equals(REASON)) {
            this.engagements.engage(new VillagerEngagementRequest(VillagerOwnership.PLUGIN_KEY, actor, REASON, HOLD_TICKS, Optional.empty()), currentTick);
        }
    }

    private void release(final ActorId actor) {
        this.engagements.activeFor(actor)
            .filter(held -> held.holder().equals(VillagerOwnership.PLUGIN_KEY) && held.reasonCode().equals(REASON))
            .ifPresent(held -> this.engagements.end(held.engagementId(), VillagerEngagementState.RELEASED));
    }

    private void forget(final UUID identity) {
        this.journeys.remove(identity);
        this.asked.remove(identity);
        this.gone.remove(identity);
        try {
            this.database.write(connection -> {
                try (var delete = connection.prepareStatement("DELETE FROM relocations WHERE identity_id = ?")) {
                    delete.setString(1, identity.toString());
                    delete.executeUpdate();
                }
            });
        } catch (IOException failure) {
            this.logger.warning("Could not end the journey of character " + identity + ": " + failure.getMessage());
        }
    }

    private static void write(final java.sql.Connection connection, final Journey journey) throws java.sql.SQLException {
        try (var insert = connection.prepareStatement("INSERT OR REPLACE INTO relocations VALUES (?, ?, ?, ?, ?)")) {
            insert.setString(1, journey.identity().toString());
            insert.setString(2, journey.world().toString());
            insert.setString(3, journey.village());
            insert.setString(4, journey.from());
            insert.setString(5, journey.request().map(id -> id.value().toString()).orElse(""));
            insert.executeUpdate();
        }
    }
}
