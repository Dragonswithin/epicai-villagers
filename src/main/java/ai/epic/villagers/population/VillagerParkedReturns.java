package ai.epic.villagers.population;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.core.api.mannequin.MannequinSpawnPlacement;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Brings parked residents back into Core, each as the same character, and keeps trying the ones Core refused.
 *
 * <p>{@link VillagerResidentParking} has it ask for everyone once at an unpark ({@link #begin}), follow Core's answers
 * ({@link #poll}) and, while residents live in Core, ask again for who is still missing ({@link #retry}). One try asks
 * {@link VillagerResidentProvisioner} for the body at one place after the other until Core makes it: on the very spot where the
 * resident stood when it was parked, then at Core's nearest safe stance near it, and from try {@link #BED_FROM_TRY} on at its
 * own bed as well. The old place stays the first choice of every try, so a resident
 * returns wherever there is room first. Without a kept place every try asks at the bed. The body has the health it was parked
 * with ({@link VillagerParkedBodies}) at either place. The goods are the parking owner's; it is told of each body that is back.</p>
 *
 * <p>No resident is made at a bed that is a player's respawn point ({@link #claimedBeds}). A bed that is gone holds nobody
 * back: the body is made where it stood, and {@link VillagerLostBeds}, which can serve only a resident Core has, finds it another.</p>
 *
 * <p>A try that no place took, also because a world is not loaded, is one failed return. {@link VillagerParkingStore} counts it
 * and sets a growing pause before the next. {@link #retry} runs only while the villages are awake, so time without a player
 * brings nobody home. Nothing is given up meanwhile: the place and health stay kept here, the goods with the parking owner, and
 * the bed by the roster row ({@link VillagerPopulationSurvey}). The tries end when</p>
 * <ul>
 * <li>the resident is in Core again, by this way or another;</li>
 * <li>it left the roster, as with a forgotten village or once a new character has its bed;</li>
 * <li>another owner answers for it: a {@link VillagerReplacementDebt} at its bed, by its death, an operator's
 * {@code recover} or a put-back of the same character, or its journey to another village
 * ({@code VillagerRelocations}, which has a traveller Core lost put back at its new place);</li>
 * <li>or everyone is parked again ({@link #cancel}). The places and the count stay for the next unpark, whose try is one more.</li>
 * </ul>
 * <p>A dead resident, whose row stands until its replacement lives, is never asked for. A request in flight is known in
 * memory only: after a restart the resident is either in Core or asked for again, and Core's ensure makes no second
 * body. Server-thread only.</p>
 */
final class VillagerParkedReturns {
    /**
     * The first try that asks for a resident at its bed as well when it cannot return where it stood. With a player online, the
     * pauses of {@link VillagerParkingStore} put the tenth try 55 and a half minutes after the first one failed.
     */
    static final int BED_FROM_TRY = 10;
    /** Shown for a resident of whom the park still keeps something though no failed return is on record. */
    static final String NOT_ON_RECORD = "return_not_on_record";
    /** Refuses a bed that is a player's respawn point. */
    static final String BED_CLAIMED = "bed_claimed_by_player";
    private static final String WORLD_UNAVAILABLE = "world_unavailable";

    /** Where a try asks for a resident, in the order it asks. */
    private enum Where {
        /** The very spot it stood on when it was parked. */
        SPOT,
        /** Core's nearest safe stance near that spot. */
        NEAR,
        /** Its own bed, or the place in its village that a guest has instead of one. */
        BED
    }

    private final ActorService actors;
    private final VillagerParkedBodies bodies;
    private final VillagerParkingStore store;
    private final VillagerResidentRoster roster;
    private final VillagerResidentProvisioner provisioner;
    private final Function<UUID, World> worlds;
    private final BiConsumer<VillagerResident, ActorId> back;
    private final Logger logger;
    private final Map<UUID, Attempt> attempts = new LinkedHashMap<>();
    private Predicate<UUID> relocating = identity -> false;
    private Function<String, Optional<VillagerReplacementDebt>> debts = bedSlot -> Optional.empty();
    private BiPredicate<World, VillageBedOwnerKey> claimed = (world, bed) -> false;
    private LongSupplier clock = System::currentTimeMillis;
    private boolean bodiesChanged;

    /**
     * @param actors Core's actor service
     * @param bodies where each resident stood and how its body was, shared with the park that fills it
     * @param store the residents still missing, shared with the parking state
     * @param roster the resident roster
     * @param provisioner resident provisioning transaction
     * @param worlds resolves a world by ID, null when it is not loaded
     * @param back told of a resident whose body is bound again, before its place is forgotten
     * @param logger plugin logger
     */
    VillagerParkedReturns(
        final ActorService actors,
        final VillagerParkedBodies bodies,
        final VillagerParkingStore store,
        final VillagerResidentRoster roster,
        final VillagerResidentProvisioner provisioner,
        final Function<UUID, World> worlds,
        final BiConsumer<VillagerResident, ActorId> back,
        final Logger logger
    ) {
        this.actors = Objects.requireNonNull(actors, "actors");
        this.bodies = Objects.requireNonNull(bodies, "bodies");
        this.store = Objects.requireNonNull(store, "store");
        this.roster = Objects.requireNonNull(roster, "roster");
        this.provisioner = Objects.requireNonNull(provisioner, "provisioner");
        this.worlds = Objects.requireNonNull(worlds, "worlds");
        this.back = Objects.requireNonNull(back, "back");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @param relocating whether a character is on a journey to another village, whose owner brings it there */
    void relocating(final Predicate<UUID> relocating) {
        this.relocating = Objects.requireNonNull(relocating, "relocating");
    }

    /** @param debts the replacement or put-back owed at a bed slot, empty when none is */
    void debts(final Function<String, Optional<VillagerReplacementDebt>> debts) {
        this.debts = Objects.requireNonNull(debts, "debts");
    }

    /** @param claimed whether a bed in a loaded world is a player's respawn point */
    void claimedBeds(final BiPredicate<World, VillageBedOwnerKey> claimed) {
        this.claimed = Objects.requireNonNull(claimed, "claimed");
    }

    /** @param clock the wall-clock time in milliseconds, which the pauses go by */
    void clock(final LongSupplier clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Asks Core once for every living resident it has no actor for.
     *
     * @return requests made
     */
    int begin() {
        int calls = 0;
        for (VillagerResident resident : this.roster.all()) {
            final Optional<ActorSnapshot> present = this.actors.byOwnerKey(resident.owner().ownerKey()).value();
            if (present.isPresent()) {
                if (present.orElseThrow().bindingAvailable()) {
                    this.back.accept(resident, present.orElseThrow().actorId());
                }
                this.forget(resident.identityId());
            } else if (this.died(resident)) {
                this.forget(resident.identityId());
            } else {
                calls += this.ask(resident);
            }
        }
        return calls;
    }

    /**
     * Follows the requests Core is running.
     *
     * @return requests looked at or made
     */
    int poll() {
        if (this.attempts.isEmpty()) {
            return 0;
        }
        int calls = 0;
        final Map<UUID, VillagerResident> residents = this.residents();
        for (Map.Entry<UUID, Attempt> entry : List.copyOf(this.attempts.entrySet())) {
            final Attempt attempt = entry.getValue();
            final VillagerResident resident = residents.get(entry.getKey());
            if (resident == null || this.died(resident)) {
                // One that died as soon as its body was back reads as a failed request, and is no failed return.
                this.forget(entry.getKey());
                continue;
            }
            calls++;
            switch (this.provisioner.poll(attempt.requestId(), resident.owner())) {
                case VillagerResidentProvisioner.Pending ignored -> {
                }
                case VillagerResidentProvisioner.Ready ready -> {
                    this.attempts.remove(entry.getKey());
                    this.returned(resident, ready.actorId(), attempt.where());
                }
                case VillagerResidentProvisioner.Failure failure -> {
                    this.attempts.remove(entry.getKey());
                    calls += this.refused(resident, attempt.where(), failure.code());
                }
            }
        }
        return calls;
    }

    /**
     * While residents live in Core, asks again for each one still missing whose pause is over, and stops waiting for one that
     * is back, that left the roster or that another owner answers for. One of whom the park still keeps a place or goods is
     * missing as well, also when no failed return is on record.
     *
     * @param kept the characters whose goods the park still keeps
     * @return requests made
     */
    int retry(final Collection<UUID> kept) {
        final Set<UUID> awaited = new LinkedHashSet<>(this.store.missing().keySet());
        awaited.addAll(this.bodies.identities());
        awaited.addAll(kept);
        awaited.removeAll(this.attempts.keySet());
        if (awaited.isEmpty()) {
            return 0;
        }
        int calls = 0;
        final long now = this.clock.getAsLong();
        final Map<UUID, VillagerResident> residents = this.residents();
        for (UUID identityId : awaited) {
            final VillagerResident resident = residents.get(identityId);
            if (resident == null || this.followedElsewhere(resident)) {
                this.forget(identityId);
                continue;
            }
            final ApiResult<ActorSnapshot> present = this.actors.byOwnerKey(resident.owner().ownerKey());
            if (present.succeeded()) {
                if (this.store.missing(identityId).isPresent()) {
                    this.logger.info("EpicAI Villagers no longer misses " + resident.identityName() + ": Core has it again.");
                }
                this.forget(identityId);
                continue;
            }
            if (present.outcome() != ApiOutcome.NOT_FOUND) {
                // Core cannot say now, as while its registry loads. That is no failed return.
                continue;
            }
            if (this.store.missing(identityId).orElseGet(() -> this.store.expect(identityId, resident.identityName(), NOT_ON_RECORD, now)).due(now)) {
                calls += this.ask(resident);
            }
        }
        return calls;
    }

    /** Takes back every request Core is still running, for a park. The kept places and the counts stay for the next unpark. */
    void cancel() {
        this.attempts.values().forEach(attempt -> this.provisioner.cancel(attempt.requestId()));
        this.attempts.clear();
    }

    /** Forgets the requests in flight at a stop; the missing residents stay on disk for the next start. */
    void stop() {
        this.attempts.clear();
    }

    /** Writes what changed in this pass: the kept places, then the missing residents. */
    void save() {
        if (this.bodiesChanged) {
            try {
                this.bodies.save();
                this.bodiesChanged = false;
            } catch (IOException failure) {
                this.logger.severe("EpicAI Villagers could not record the parked bodies: " + failure.getMessage());
            }
        }
        try {
            this.store.saveChanges();
        } catch (IOException failure) {
            this.logger.severe("EpicAI Villagers could not record the residents still missing: " + failure.getMessage());
        }
    }

    /** @return residents Core is making a body for now */
    int inFlight() {
        return this.attempts.size();
    }

    /** @param identityId a character @return whether it is missing since an unpark and brought back here */
    boolean awaits(final UUID identityId) {
        return this.attempts.containsKey(identityId) || this.store.missing(identityId).isPresent();
    }

    /** @param resident a resident @return whether it is dead and its bed waits for a new character */
    boolean died(final VillagerResident resident) {
        return this.debts.apply(resident.bedSlotKey()).filter(debt -> !debt.restore()).isPresent();
    }

    /**
     * Reads who is still missing. Changes nothing.
     *
     * @param goodsKept whether the park still keeps a character's goods
     * @return the residents on record as missing, in the order they were first missed
     */
    List<VillagerMissingResident> missing(final Predicate<UUID> goodsKept) {
        final Map<UUID, VillagerParkingStore.Missing> entries = this.store.missing();
        if (entries.isEmpty()) {
            return List.of();
        }
        final long now = this.clock.getAsLong();
        final Map<UUID, VillagerResident> residents = this.residents();
        final List<VillagerMissingResident> missing = new ArrayList<>();
        entries.forEach((identityId, entry) -> {
            final VillagerResident resident = residents.get(identityId);
            if (resident != null) {
                missing.add(new VillagerMissingResident(resident, entry.failures(), entry.refusal(), Instant.ofEpochMilli(entry.sinceMillis()),
                    Math.ceilDiv(entry.waitMillis(now), 1_000L), this.attempts.containsKey(identityId), this.place(resident),
                    this.asksAtItsBed(resident), goodsKept.test(identityId)));
            }
        });
        return List.copyOf(missing);
    }

    /** Begins one try for a resident, at the first place it is asked for. @return requests made */
    private int ask(final VillagerResident resident) {
        return this.submit(resident, this.place(resident).isPresent() ? Where.SPOT : Where.BED);
    }

    /** Submits one ensure with the health the body was parked with, or goes on from a place nobody can be made at. @return requests made */
    private int submit(final VillagerResident resident, final Where where) {
        final VillageBedOwnerKey bed = resident.owner();
        final Optional<WorldPosition> place = where == Where.BED ? Optional.empty() : this.place(resident);
        final World world = this.worlds.apply(place.map(WorldPosition::worldId).orElse(bed.worldUuid()));
        if (world == null) {
            return this.refused(resident, where, WORLD_UNAVAILABLE);
        }
        if (where == Where.BED && this.claimed.test(world, bed)) {
            return this.refused(resident, where, BED_CLAIMED);
        }
        final VillagerResidentProvisioner.Outcome outcome = this.provisioner.beginAt(bed, resident.identityName(), resident.identityId(),
            place.orElseGet(() -> VillagerResidentProvisioner.atBed(bed, world)),
            where == Where.SPOT ? MannequinSpawnPlacement.EXACT_STANCE : MannequinSpawnPlacement.SAFE_NEAR_ANCHOR,
            this.bodies.entry(resident.identityId()).flatMap(VillagerParkedBodies.Body::vitals).map(VillagerParkedBodies.Vitals::bodyState));
        return switch (outcome) {
            case VillagerResidentProvisioner.Pending pending -> {
                this.attempts.put(resident.identityId(), new Attempt(pending.requestId(), where));
                yield 1;
            }
            case VillagerResidentProvisioner.Ready ready -> {
                this.returned(resident, ready.actorId(), where);
                yield 1;
            }
            case VillagerResidentProvisioner.Failure failure -> 1 + this.refused(resident, where, failure.code());
        };
    }

    /**
     * Goes on with a try that one place refused: near the spot when Core finds no stance on it, then at the bed when this try asks
     * there and no other owner answers for who comes to it. With no place left the return has failed.
     *
     * @return requests made
     */
    private int refused(final VillagerResident resident, final Where where, final String code) {
        if (where == Where.SPOT && VillagerResidentProvisioner.EXACT_STANCE_UNSAFE.equals(code)) {
            return this.submit(resident, Where.NEAR);
        }
        if (where != Where.BED && this.asksAtItsBed(resident) && !this.followedElsewhere(resident)) {
            return this.submit(resident, Where.BED);
        }
        this.failed(resident, code);
        return 0;
    }

    /** Whether the try a resident is at, or the next one, asks at its bed: from {@link #BED_FROM_TRY} on, or without a kept place. */
    private boolean asksAtItsBed(final VillagerResident resident) {
        return this.place(resident).isEmpty() || this.failures(resident) + 1 >= BED_FROM_TRY;
    }

    private int failures(final VillagerResident resident) {
        return this.store.missing(resident.identityId()).map(VillagerParkingStore.Missing::failures).orElse(0);
    }

    private void failed(final VillagerResident resident, final String code) {
        final UUID identityId = resident.identityId();
        if (this.followedElsewhere(resident)) {
            this.forget(identityId);
            this.logger.warning("EpicAI Villagers could not restore " + resident.identityName() + ": " + code + ". "
                + (this.relocating.test(identityId) ? "It is put back at its place in its new village." : "What is owed at its bed brings it back."));
            return;
        }
        final Optional<String> before = this.store.missing(identityId).map(VillagerParkingStore.Missing::refusal);
        final boolean atItsBed = this.asksAtItsBed(resident);
        final Optional<String> place = this.place(resident).map(VillagerParkedReturns::block);
        final int failures = this.store.failed(identityId, resident.identityName(), code, this.clock.getAsLong()).failures();
        // Said when the reason changes and when its bed has been asked for as well, not at each try.
        if (before.filter(code::equals).isEmpty() || place.isPresent() && failures == BED_FROM_TRY) {
            final String bed = "its bed " + resident.bedSlotKey();
            this.logger.warning("EpicAI Villagers could not restore " + resident.identityName() + " at "
                + place.map(stood -> atItsBed ? stood + " or at " + bed : stood).orElse(bed) + ": " + code
                + " (try " + failures + "). Its bed and goods are kept, and it is tried again.");
        }
    }

    /** Says where a resident came back and how its body was parked, has its goods given, and stops waiting for it. */
    private void returned(final VillagerResident resident, final ActorId actorId, final Where where) {
        this.back.accept(resident, actorId);
        final int failures = this.failures(resident);
        final Optional<VillagerParkedBodies.Body> parked = this.bodies.entry(resident.identityId());
        if (parked.isPresent() || failures > 0) {
            final String stood = parked.map(body -> "where it stood, " + block(body.place())).orElse("");
            final boolean home = where == Where.BED;
            this.logger.info("EpicAI Villagers put " + resident.identityName() + " back "
                + (home ? "at its bed " + resident.bedSlotKey() : stood) + parked.map(VillagerParkedReturns::vitals).orElse("")
                + (failures == 0 ? "" : ", after " + failures + (failures == 1 ? " failed try" : " failed tries")
                    + (home && parked.isPresent() ? " " + stood : "")) + ".");
        }
        this.forget(resident.identityId());
    }

    private static String vitals(final VillagerParkedBodies.Body body) {
        return body.vitals().map(vitals -> ", with " + vitals.shown()
            + (vitals.adjusted().isEmpty() ? "" : " (brought within what Core accepts: " + String.join(", ", vitals.adjusted()) + ")"))
            .orElse(", with what Core gives a new body: Core read no health or hunger at the park");
    }

    /** Whether another owner brings this resident back, or a new character in its place. */
    private boolean followedElsewhere(final VillagerResident resident) {
        return this.relocating.test(resident.identityId()) || this.debts.apply(resident.bedSlotKey()).isPresent();
    }

    /** Stops waiting for a character: its request, its kept place and its record go. */
    private void forget(final UUID identityId) {
        final Attempt attempt = this.attempts.remove(identityId);
        if (attempt != null) {
            this.provisioner.cancel(attempt.requestId());
        }
        this.bodiesChanged |= this.bodies.forget(identityId).isPresent();
        this.store.forget(identityId);
    }

    private Optional<WorldPosition> place(final VillagerResident resident) {
        return this.bodies.entry(resident.identityId()).map(VillagerParkedBodies.Body::place);
    }

    private Map<UUID, VillagerResident> residents() {
        final Map<UUID, VillagerResident> residents = new HashMap<>();
        this.roster.all().forEach(resident -> residents.put(resident.identityId(), resident));
        return residents;
    }

    private static String block(final WorldPosition place) {
        return (int) Math.floor(place.x()) + "," + (int) Math.floor(place.y()) + "," + (int) Math.floor(place.z());
    }

    /**
     * One return Core is running.
     *
     * @param requestId Core's spawn request
     * @param where the place it asks for, from which a refused try goes on
     */
    private record Attempt(ActorSpawnRequestId requestId, Where where) {
    }
}
