package ai.epic.villagers.population;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.state.ActorVitalsSnapshot;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.core.api.actor.ActorSummary;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.inventory.CarriedInventory;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.mannequin.MannequinService;
import ai.epic.core.api.mannequin.MannequinSpawnPlacement;
import ai.epic.villagers.core.VillagerActorListing;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.World;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Takes every Villagers resident's body out of Core and later puts the same characters back,
 * so a Core measurement that needs an empty actor registry can run while Villagers stays
 * installed (`/epicaivillagers park` and `unpark`).
 *
 * <p>The state, {@link State#ACTIVE}, {@link State#PARKED}, or {@link State#RESTORING}, is kept
 * in {@value #FILE_NAME}, written atomically before anything changes in Core, so a restart
 * resumes where it was. {@link #park} records {@code PARKED}, has the caller stop every
 * behavior and hand over the provisions still queued in Core, cancels those and any restore still
 * queued, and removes every Villagers-owned actor with {@code actors().remove}, which also removes
 * its body (or, for a body in an unloaded chunk, when that chunk next loads) and releases its
 * chunk tickets. The roster, bed claims, and identities stay. While parked, {@link #tick} removes
 * any Villagers actor that still appears, such as one whose spawn completed after the park.
 * {@link #unpark} records {@code RESTORING} and re-ensures each roster resident through
 * {@link VillagerResidentProvisioner} under its own bed-slot owner key, name, and identity, so the
 * same character with the same skin returns. It returns where it stood when parked
 * ({@link VillagerParkedBodies}; a trader or relocating resident at Core's retained road position,
 * {@link #bodilessPlaces}): on that very spot ({@code EXACT_STANCE}), or where Core finds no stance
 * there at Core's nearest safe stance near it, and at its bed only when no place was kept (Minds,
 * 2026-11-13: a park moves nobody). Its health, absorption, food, saturation and exhaustion, the fire it
 * burns with, its air and its status effects are read and kept with the place and given to the body Core
 * makes at the unpark (Core API 2.119's body state), brought within what Core accepts
 * ({@link VillagerParkedBodies.Vitals#bodyState}): a park heals, feeds, puts out and cures nobody. Once every
 * resident is bound again or its ensure failed, the state returns to {@code ACTIVE}. What each
 * resident carried is kept across the park ({@link VillagerParkedInventories}): {@link #park} reads
 * Core's committed body or capsule inventory. A simulated actor or an unbound relocating resident needs its
 * stored vitals, inventory and position before the park removes anyone. Those facts are written before removal, and each
 * resident gets its own back ({@code mannequins().ensureLoadout}, exact equipment and topped-up
 * supplies) as soon as its body is bound again, or on a later pass when its ensure failed and the
 * body appears after all. A simulated resident must have a current capsule inventory. The original
 * saved inventory is retained for reconciliation after two restore refusals. An ordinary entry
 * whose character left the roster can be dropped with a warning. Population
 * fill, death replacement, and every runtime behavior run only while {@link #active}, so no bed
 * receives a new character while its resident is away. Server-thread only.</p>
 */
public final class VillagerResidentParking {
    /** File name inside the plugin data folder. */
    public static final String FILE_NAME = "parking.yml";
    static final int SCHEMA_VERSION = 1;

    /** Whether residents are in Core. */
    public enum State {
        /** Residents live in Core and every behavior runs. */
        ACTIVE,
        /** Residents are removed from Core; nothing is provisioned or driven. */
        PARKED,
        /** Residents are being ensured again. */
        RESTORING
    }

    private final Path path;
    private final ActorService actors;
    private final MannequinService mannequins;
    private final ai.epic.core.api.inventory.InventoryService inventory;
    private final ai.epic.core.api.state.StateService state;
    private final VillagerParkedInventories kept;
    private final VillagerParkedBodies bodies;
    private Function<ActorId, Optional<VillagerParkedInventories.Entry>> bodiless = actorId -> Optional.empty();
    private Predicate<UUID> relocating = identity -> false;
    private BiFunction<UUID, ActorId, Optional<WorldPosition>> bodilessPlaces = (identity, actor) -> Optional.empty();
    private final VillagerResidentRoster roster;
    private final VillagerResidentProvisioner provisioner;
    private final Function<UUID, World> worlds;
    private final Logger logger;
    private final Map<VillageBedOwnerKey, Attempt> restoring = new LinkedHashMap<>();
    private State parkState;
    private boolean restoreSubmitted;

    private VillagerResidentParking(
        final Path path,
        final State parkState,
        final ActorService actors,
        final MannequinService mannequins,
        final ai.epic.core.api.inventory.InventoryService inventory,
        final ai.epic.core.api.state.StateService state,
        final VillagerParkedInventories kept,
        final VillagerParkedBodies bodies,
        final VillagerResidentRoster roster,
        final VillagerResidentProvisioner provisioner,
        final Function<UUID, World> worlds,
        final Logger logger
    ) {
        this.path = path;
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.state = Objects.requireNonNull(state, "state");
        this.kept = Objects.requireNonNull(kept, "kept");
        this.bodies = Objects.requireNonNull(bodies, "bodies");
        this.parkState = parkState;
        this.actors = Objects.requireNonNull(actors, "actors");
        this.mannequins = Objects.requireNonNull(mannequins, "mannequins");
        this.roster = Objects.requireNonNull(roster, "roster");
        this.provisioner = Objects.requireNonNull(provisioner, "provisioner");
        this.worlds = Objects.requireNonNull(worlds, "worlds");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Loads the parking state, {@code ACTIVE} when the file does not exist yet.
     *
     * @param path state file
     * @param actors Core actor service
     * @param mannequins Core mannequin service, to cancel queued restores and give inventories back
     * @param inventory Core inventory, read before a park removes the actors
     * @param stateService Core's body state, whose health, hunger, fire, air and effects are read before a park removes the actors
     * @param roster durable resident roster
     * @param provisioner resident provisioning transaction
     * @param worlds resolves a bed's world, or null when it is not loaded
     * @param logger plugin logger
     * @return the parking owner
     * @throws IOException when the file cannot be read or names an unknown state or schema
     */
    public static VillagerResidentParking load(
        final Path path,
        final ActorService actors,
        final MannequinService mannequins,
        final ai.epic.core.api.inventory.InventoryService inventory,
        final ai.epic.core.api.state.StateService stateService,
        final VillagerResidentRoster roster,
        final VillagerResidentProvisioner provisioner,
        final Function<UUID, World> worlds,
        final Logger logger
    ) throws IOException {
        State state = State.ACTIVE;
        if (Files.exists(path)) {
            final YamlConfiguration yaml = new YamlConfiguration();
            try {
                yaml.load(path.toFile());
            } catch (InvalidConfigurationException malformed) {
                throw new IOException("Unreadable parking state " + path + ": " + malformed.getMessage(), malformed);
            }
            if (yaml.getInt("schema-version", SCHEMA_VERSION) != SCHEMA_VERSION) {
                throw new IOException("Parking state " + path + " uses an unknown schema-version.");
            }
            try {
                state = State.valueOf(yaml.getString("state", "active").toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException unknown) {
                throw new IOException("Parking state " + path + " names an unknown state.", unknown);
            }
        }
        return new VillagerResidentParking(path, state, actors, mannequins, inventory, stateService,
            VillagerParkedInventories.load(path.resolveSibling(VillagerParkedInventories.FILE_NAME)),
            VillagerParkedBodies.load(path.resolveSibling(VillagerParkedBodies.FILE_NAME)), roster, provisioner, worlds, logger);
    }

    /**
     * Supplies a legacy unbound trader's departure inventory when Core has no current reading.
     * Simulated actors require their current Core capsule.
     *
     * @param bodiless an actor's last known inventory, empty when none is known
     */
    public void bodilessInventories(final Function<ActorId, Optional<VillagerParkedInventories.Entry>> bodiless) {
        this.bodiless = Objects.requireNonNull(bodiless, "bodiless");
    }

    /**
     * Identifies residents on stored relocation journeys. A registered traveller without a live binding
     * needs a trustworthy inventory and place even while Core cannot classify it as simulated.
     *
     * @param relocating whether the character owns a relocation journey
     */
    public void relocating(final Predicate<UUID> relocating) {
        this.relocating = Objects.requireNonNull(relocating, "relocating");
    }

    /**
     * Supplies the latest road position reported by Core for a character without a physical binding.
     *
     * @param places looks up the character's persisted trip and the actor currently owned by its slot
     */
    public void bodilessPlaces(final BiFunction<UUID, ActorId, Optional<WorldPosition>> places) {
        this.bodilessPlaces = Objects.requireNonNull(places, "places");
    }

    /** @return the current state */
    public State state() {
        return this.parkState;
    }

    /** @return whether residents live in Core and every behavior may run */
    public boolean active() {
        return this.parkState == State.ACTIVE;
    }

    /**
     * Removes every Villagers resident from Core.
     *
     * @param stopEverything stops every behavior and returns the provisions population fill and
     *     death replacement still had queued in Core, which are cancelled
     * @return what was removed
     * @throws IOException when the state or the residents' inventories cannot be recorded; nothing
     *     is removed then
     */
    public ParkResult park(final Supplier<List<ActorSpawnRequestId>> stopEverything) throws IOException {
        this.keepInventories();
        this.save(State.PARKED);
        for (ActorSpawnRequestId requestId : stopEverything.get()) {
            this.mannequins.cancelSpawn(VillagerOwnership.PLUGIN_KEY, requestId);
        }
        this.cancelRestores();
        return this.removeAll();
    }

    /**
     * Starts putting every roster resident back into Core.
     *
     * @return whether a restore started; false when residents are not parked
     * @throws IOException when the state cannot be recorded
     */
    public boolean unpark() throws IOException {
        if (this.parkState != State.PARKED) {
            return false;
        }
        this.save(State.RESTORING);
        this.restoreSubmitted = false;
        return true;
    }

    /**
     * Runs one pass: while parked, removes any Villagers actor that appeared; while restoring,
     * submits the ensures once and then follows them until every resident is back.
     *
     * @return Core calls made this pass
     */
    public int tick() {
        return switch (this.parkState) {
            case ACTIVE -> this.kept.identities().isEmpty() ? 0 : this.giveBackLeftovers();
            case PARKED -> {
                final ParkResult swept = this.removeAll();
                if (swept.removed() > 0) {
                    this.logger.info("EpicAI Villagers removed " + swept.removed() + " resident(s) that appeared while parked.");
                }
                yield swept.removed() + swept.failed();
            }
            case RESTORING -> this.restore();
        };
    }

    /** Forgets queued restores; the durable state stays for the next start. */
    public void stop() {
        this.restoring.clear();
        this.restoreSubmitted = false;
    }

    private int restore() {
        int calls = 0;
        if (!this.restoreSubmitted) {
            this.restoreSubmitted = true;
            for (VillagerResident resident : this.roster.all()) {
                final ApiResult<ai.epic.core.api.actor.ActorSnapshot> present = this.actors.byOwnerKey(resident.owner().ownerKey());
                if (present.succeeded()) {
                    this.giveBack(resident, present.value().orElseThrow().actorId());
                    this.forgetBody(resident.identityId());
                    continue;
                }
                final Optional<WorldPosition> stood = this.bodies.entry(resident.identityId()).map(VillagerParkedBodies.Body::place);
                final World world = this.worlds.apply(stood.map(WorldPosition::worldId).orElse(resident.owner().worldUuid()));
                if (world == null) {
                    this.logger.warning("EpicAI Villagers cannot restore " + resident.identityName()
                        + ": its world is not loaded.");
                    continue;
                }
                calls++;
                this.submit(resident, world, stood, true);
            }
        }
        for (Map.Entry<VillageBedOwnerKey, Attempt> entry : Map.copyOf(this.restoring).entrySet()) {
            calls++;
            final Optional<VillagerResident> resident = this.roster.all().stream()
                .filter(candidate -> candidate.owner().equals(entry.getKey())).findFirst();
            switch (this.provisioner.poll(entry.getValue().requestId(), entry.getKey())) {
                case VillagerResidentProvisioner.Pending ignored -> {
                }
                case VillagerResidentProvisioner.Ready ready -> {
                    this.restoring.remove(entry.getKey());
                    resident.ifPresent(back -> {
                        this.giveBack(back, ready.actorId());
                        this.bodyBack(back);
                    });
                }
                case VillagerResidentProvisioner.Failure failure -> {
                    this.restoring.remove(entry.getKey());
                    if (resident.isPresent() && entry.getValue().exact()
                        && VillagerResidentProvisioner.EXACT_STANCE_UNSAFE.equals(failure.code())) {
                        calls++;
                        this.submit(resident.orElseThrow(), null, entry.getValue().place(), false);
                    } else {
                        this.logger.warning("EpicAI Villagers could not restore the resident of bed "
                            + entry.getKey().bedSlotKey() + ": " + failure.code());
                        resident.ifPresent(lost -> this.forgetBody(lost.identityId()));
                    }
                }
            }
        }
        if (this.restoring.isEmpty()) {
            try {
                this.save(State.ACTIVE);
                this.logger.info("EpicAI Villagers residents are back in Core.");
            } catch (IOException failure) {
                this.logger.severe("EpicAI Villagers could not record the end of a restore: " + failure.getMessage());
            }
        }
        return calls;
    }

    /**
     * Submits one resident's ensure: at the place it stood, on that very spot first ({@code exact}) and, where
     * Core finds no stance there, at Core's nearest safe stance near it; at its bed only when no place is kept.
     */
    private void submit(final VillagerResident resident, final World bedWorld, final Optional<WorldPosition> stood, final boolean exact) {
        final VillagerResidentProvisioner.Outcome outcome = stood.isPresent()
            ? this.provisioner.beginAt(resident.owner(), resident.identityName(), resident.identityId(), stood.orElseThrow(),
                exact ? MannequinSpawnPlacement.EXACT_STANCE : MannequinSpawnPlacement.SAFE_NEAR_ANCHOR,
                this.bodies.entry(resident.identityId()).flatMap(VillagerParkedBodies.Body::vitals).map(VillagerParkedBodies.Vitals::bodyState))
            : this.provisioner.begin(resident.owner(), resident.identityName(), resident.identityId(), bedWorld);
        switch (outcome) {
            case VillagerResidentProvisioner.Pending pending ->
                this.restoring.put(resident.owner(), new Attempt(pending.requestId(), stood, exact && stood.isPresent()));
            case VillagerResidentProvisioner.Failure failure -> {
                if (exact && stood.isPresent() && VillagerResidentProvisioner.EXACT_STANCE_UNSAFE.equals(failure.code())) {
                    this.submit(resident, bedWorld, stood, false);
                } else {
                    this.logger.warning("EpicAI Villagers could not restore " + resident.identityName() + ": " + failure.code());
                    this.forgetBody(resident.identityId());
                }
            }
            case VillagerResidentProvisioner.Ready ignored -> {
            }
        }
    }

    /** Says where a resident came back and how its body was parked, and forgets the kept body. */
    private void bodyBack(final VillagerResident resident) {
        this.bodies.forget(resident.identityId()).ifPresent(body -> this.logger.info("EpicAI Villagers put " + resident.identityName()
            + " back where it stood, " + (int) Math.floor(body.place().x()) + "," + (int) Math.floor(body.place().y()) + ","
            + (int) Math.floor(body.place().z()) + body.vitals().map(vitals -> ", with " + vitals.shown()
                + (vitals.adjusted().isEmpty() ? "" : " (brought within what Core accepts: " + String.join(", ", vitals.adjusted()) + ")"))
                .orElse(", with what Core gives a new body: Core read no health or hunger at the park") + "."));
        this.saveBodies();
    }

    private void forgetBody(final UUID identityId) {
        if (this.bodies.forget(identityId).isPresent()) {
            this.saveBodies();
        }
    }

    private void saveBodies() {
        try {
            this.bodies.save();
        } catch (IOException failure) {
            this.logger.severe("EpicAI Villagers could not record the parked bodies: " + failure.getMessage());
        }
    }

    /**
     * Reads every roster resident's Core inventory, place and vitals and writes both files, before anything is
     * removed. An unreadable resident inventory rejects the entire preflight.
     */
    private void keepInventories() throws IOException {
        final List<ParkCapture> captures = new ArrayList<>();
        for (VillagerResident resident : this.roster.all()) {
            final var body = this.actors.byOwnerKey(resident.owner().ownerKey());
            if (body.outcome() == ApiOutcome.NOT_FOUND) {
                // The actor was already removed. Any unreturned inventory or place stays kept.
                continue;
            }
            if (body.value().isEmpty()) {
                throw new IOException("Core could not identify the actor of " + resident.identityName() + " (" + body.code() + ").");
            }
            final ActorSnapshot actor = body.value().orElseThrow();
            final ApiResult<CarriedInventory> carried = this.inventory.carried(actor.actorId());
            final boolean simulated = actor.lifecycleState() == ActorLifecycleState.SIMULATED;
            final Optional<InventorySnapshot> inventory = carried.value()
                .filter(observed -> observed.inventory().actorId().equals(actor.actorId())
                    && (!simulated || observed.bodiless()))
                .map(CarriedInventory::inventory);
            // A simulated resident can have used goods since departure. Only Core's current
            // capsule can establish its custody; departure readings serve older unbound records.
            final Optional<VillagerParkedInventories.Entry> departure =
                actor.lifecycleState() == ActorLifecycleState.UNBOUND && inventory.isEmpty()
                    ? this.bodiless.apply(actor.actorId()) : Optional.empty();
            final Optional<WorldPosition> place = actor.bindingAvailable() ? actor.position()
                : this.bodilessPlaces.apply(resident.identityId(), actor.actorId()).or(actor::position);
            final boolean needsRoadCapture = (!actor.bindingAvailable() && this.relocating.test(resident.identityId()))
                || simulated
                || carried.value().map(CarriedInventory::bodiless).orElse(false);
            final ApiResult<ActorVitalsSnapshot> read = this.state.vitals(actor.actorId());
            final Optional<VillagerParkedBodies.Vitals> vitals = read.value()
                .filter(snapshot -> actor.actorId().equals(snapshot.actorId()) && (!needsRoadCapture || snapshot.bodiless()))
                .map(VillagerParkedBodies.Vitals::of);
            if (needsRoadCapture && (place.isEmpty() || (inventory.isEmpty() && departure.isEmpty()) || vitals.isEmpty())) {
                throw new IOException("Core could not supply all stored road facts for " + resident.identityName()
                    + " (position=" + place.isPresent() + ", inventory=" + carried.code() + ", vitals=" + read.code() + ").");
            }
            if (inventory.isEmpty() && departure.isEmpty()) {
                throw new IOException("Core could not read what " + resident.identityName()
                    + " carries before the park (" + carried.code() + ").");
            }
            if (this.parkState != State.PARKED && this.kept.entry(resident.identityId()).isPresent()
                    && inventory.map(snapshot -> !snapshot.aggregateCounts().isEmpty() || !snapshot.equipment().isEmpty())
                        .orElseGet(() -> departure.filter(entry -> !entry.carried().isEmpty() || !entry.equipment().isEmpty()).isPresent())) {
                throw new IOException("Cannot park " + resident.identityName()
                    + " with current gear and an unresolved saved inventory.");
            }
            final var parkedBody = place.map(at -> new VillagerParkedBodies.Body(resident.identityName(), at, vitals));
            captures.add(new ParkCapture(resident, parkedBody, inventory, departure));
        }
        // A refused capture must leave every resident in Core and the active restore queue untouched.
        for (ParkCapture capture : captures) {
            final VillagerResident resident = capture.resident();
            capture.body().ifPresent(body -> this.bodies.keep(resident.identityId(), body));
            if (this.kept.entry(resident.identityId()).isPresent()) {
                // A preceding unpark still owes this character its loadout.
                continue;
            }
            if (capture.inventory().isPresent()) {
                this.kept.keep(resident.identityId(), resident.identityName(), capture.inventory().orElseThrow());
                this.kept.entry(resident.identityId()).filter(VillagerParkedInventories.Entry::detailLost).ifPresent(entry ->
                    this.logger.warning("EpicAI Villagers kept " + resident.identityName() + "'s items without their detail"
                        + " (Core had no complete view of them): damage and enchantments are lost."));
            } else {
                capture.departure().ifPresent(entry -> this.kept.keep(resident.identityId(), resident.identityName(), entry));
            }
        }
        this.kept.save();
        this.bodies.save();
        this.logger.info("EpicAI Villagers kept the inventories of " + this.kept.identities().size() + " resident(s) and the places of "
            + this.bodies.identities().size() + " for the unpark.");
    }

    /** One resident's authoritative reads before the park can change any pending restore. */
    private record ParkCapture(VillagerResident resident, Optional<VillagerParkedBodies.Body> body,
        Optional<InventorySnapshot> inventory, Optional<VillagerParkedInventories.Entry> departure) { }

    /** Reports parked inventory custody by character identity without reading or changing a live actor. */
    public List<String> inventoryStatus() {
        var lines = new ArrayList<String>();
        lines.add("Villagers parked inventories: state=" + this.parkState.name().toLowerCase(Locale.ROOT)
            + " saved=" + this.kept.identities().size());
        for (UUID identity : this.kept.identities().stream().sorted().toList()) {
            var entry = this.kept.entry(identity).orElseThrow();
            lines.add(identity + " " + entry.name() + " attempts=" + entry.attempts()
                + " status=" + (entry.applying() ? "review"
                    : entry.attempts() >= VillagerParkedInventories.MAX_ATTEMPTS ? "held" : "pending")
                + " details=" + (entry.detailLost() ? "partial" : "exact") + " " + entry.summary());
        }
        return List.copyOf(lines);
    }

    /** Offers the saved kit only when Core confirms it would preserve the resident's current equipment. */
    private void giveBack(final VillagerResident resident, final ActorId actorId) {
        final VillagerParkedInventories.Entry entry = this.kept.entry(resident.identityId()).orElse(null);
        if (entry == null || entry.applying() || entry.attempts() >= VillagerParkedInventories.MAX_ATTEMPTS) {
            return;
        }
        ApiResult<ActorId> given;
        try {
            final var current = this.inventory.carried(actorId);
            if (current.value().filter(capture -> !capture.bodiless()
                    && capture.inventory().actorId().equals(actorId)).isEmpty()) {
                given = ApiResult.failure(ApiOutcome.UNAVAILABLE, "current_inventory_unreadable",
                    "Core could not confirm the bound resident inventory");
            } else if (current.value().orElseThrow().inventory().equipment().entrySet().stream()
                    .anyMatch(slot -> !slot.getValue().equals(entry.equipment().get(slot.getKey())))) {
                given = ApiResult.failure(ApiOutcome.CONFLICT, "current_equipment_differs",
                    "Saved inventory would overwrite equipment the resident is wearing or holding");
            } else {
                this.kept.beginApply(resident.identityId());
                given = this.mannequins.ensureLoadout(VillagerOwnership.PLUGIN_KEY, actorId, entry.loadout());
                if ("loadout_update_failed".equals(given.code())) {
                    this.logger.warning("EpicAI Villagers could not confirm the saved gear update for "
                        + resident.identityName() + "; original capsule held for review.");
                    return;
                }
            }
        } catch (IOException | RuntimeException failure) {
            this.logger.warning("EpicAI Villagers stopped applying saved gear for " + resident.identityName()
                + ": " + failure.getMessage());
            return;
        }
        if (given.succeeded()) {
            this.kept.forget(resident.identityId());
            this.logger.info("EpicAI Villagers gave " + resident.identityName() + " back what it carried: " + entry.summary() + ".");
        } else if (this.kept.refused(resident.identityId())) {
            this.logger.warning("EpicAI Villagers could not give " + resident.identityName() + " back what it carried ("
                + given.code() + "); kept for reconciliation: " + entry.summary() + ".");
        } else {
            this.logger.warning("EpicAI Villagers could not give " + resident.identityName() + " back what it carried yet ("
                + given.code() + "); it is tried once more.");
        }
        this.saveKept();
    }

    /**
     * While active, gives back inventories still kept: to a resident whose body has appeared after
     * its ensure failed or Core refused once, and retires ordinary entries whose character left
     * the roster. Exhausted entries stay durable for reconciliation.
     */
    private int giveBackLeftovers() {
        int calls = 0;
        for (UUID identityId : this.kept.identities()) {
            final var saved = this.kept.entry(identityId).orElseThrow();
            if (saved.applying() || saved.attempts() >= VillagerParkedInventories.MAX_ATTEMPTS) continue;
            final Optional<VillagerResident> resident = this.roster.all().stream()
                .filter(candidate -> candidate.identityId().equals(identityId)).findFirst();
            if (resident.isEmpty()) {
                this.kept.forget(identityId).ifPresent(entry -> this.logger.warning("EpicAI Villagers dropped the kept inventory of "
                    + entry.name() + ", who is no longer a resident; lost: " + entry.summary() + "."));
                this.saveKept();
                continue;
            }
            calls++;
            final ApiResult<ai.epic.core.api.actor.ActorSnapshot> body = this.actors.byOwnerKey(resident.orElseThrow().owner().ownerKey());
            if (body.succeeded()) {
                this.giveBack(resident.orElseThrow(), body.value().orElseThrow().actorId());
            }
        }
        return calls;
    }

    private void saveKept() {
        try {
            this.kept.save();
        } catch (IOException failure) {
            this.logger.severe("EpicAI Villagers could not record the kept inventories: " + failure.getMessage());
        }
    }

    private void cancelRestores() {
        for (Attempt attempt : this.restoring.values()) {
            this.mannequins.cancelSpawn(VillagerOwnership.PLUGIN_KEY, attempt.requestId());
        }
        this.restoring.clear();
        this.restoreSubmitted = false;
    }

    private ParkResult removeAll() {
        final VillagerActorListing listing = VillagerActorListing.read(this.actors);
        int removed = 0;
        int failed = 0;
        for (ActorSummary actor : listing.actors()) {
            final ApiResult<ActorId> result = this.actors.remove(VillagerOwnership.PLUGIN_KEY, actor.actorId());
            if (result.succeeded()) {
                removed++;
            } else if (result.outcome() != ApiOutcome.NOT_FOUND) {
                failed++;
                this.logger.warning("EpicAI Villagers could not remove actor " + actor.actorId() + ": " + result.code());
            }
        }
        return new ParkResult(removed, failed, listing.complete());
    }

    private void save(final State next) throws IOException {
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("schema-version", SCHEMA_VERSION);
        yaml.set("state", next.name().toLowerCase(Locale.ROOT));
        final Path parent = this.path.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        final Path temporary = Files.createTempFile(parent, ".parking.", ".tmp");
        try {
            Files.writeString(temporary, yaml.saveToString(), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, this.path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, this.path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        this.parkState = next;
    }

    /**
     * One restore Core is running.
     *
     * @param requestId Core's spawn request
     * @param place where the body is made, empty for its bed
     * @param exact whether it asked for that very spot, so a refusal there is asked again near it
     */
    private record Attempt(ActorSpawnRequestId requestId, Optional<WorldPosition> place, boolean exact) {
    }

    /**
     * What one removal pass did.
     *
     * @param removed actors Core removed
     * @param failed actors Core refused to remove
     * @param listingComplete whether Core's whole registry was read, so nothing was missed
     */
    public record ParkResult(int removed, int failed, boolean listingComplete) {
    }

    /** @return residents whose restore Core is still running */
    public int restoringCount() {
        return this.restoring.size();
    }
}
