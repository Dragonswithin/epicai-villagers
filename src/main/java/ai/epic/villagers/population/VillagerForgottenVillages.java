package ai.epic.villagers.population;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSummary;
import ai.epic.villagers.core.VillagerActorListing;
import ai.epic.villagers.runtime.VillagerVillageClusterSupport;
import ai.epic.villagers.storage.VillagerVillageForget;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.bukkit.Location;

/**
 * The villages an operator had Villagers forget: their beds take no resident, and the area is no
 * village ("The point of this command was not to delete the blocks in the village
 * but to stop villagers from spawning and to stop the plugin from treating the area as a village").
 *
 * <p>A village is its beds, so forgetting one bars its beds. {@link #forgotten} is true for a
 * barred bed and for any bed within {@link VillagerVillageClusterSupport#CLUSTER_LINK_BLOCKS} of
 * one, the reach by which beds join a village, unless the key memory keeps that bed under a
 * village that was not forgotten. {@link #without} filters population fill's bed scan with it,
 * {@code VillagerResidentReconciler} adopts no actor of such a bed, and {@link #sweep} retires the
 * replacement debts, roster rows and Core actors of such beds. The roster removal publishes each
 * resident's removal to the event service, as any other removal does. With no resident the area
 * has no village key, so no behavior coordinator sees it.</p>
 *
 * <p>{@link #forget} is the only way a village is forgotten: the caller names the exact key and the fingerprint that
 * {@link #outcome} gave for its present beds and characters. The bar is written durably through
 * {@link VillagerVillageForget} before anyone leaves or is removed, so a stop in between is finished by the next sweep. A
 * removed body takes what it carried with it, and nothing is dropped. Saved village records are deleted at the next enable
 * ({@link VillagerVillageForget#purge}); the line it logs is then all that is left of what the removed owed players, so it
 * names every debt. No block is changed. {@link #restore} lifts the bar and brings nobody back. Server-thread only.</p>
 *
 * <p>Residents are sent away rather than removed where another village exists (the maintainer, the same day: "we don't even
 * need to kill the villagers they could just be walked to other nearby villages"): {@link #forget} hands each to
 * the {@link Relocator}, which makes it a guest of the nearest village and walks it there. Only a resident that cannot be
 * sent is left in its forgotten bed for the sweep to remove. {@link #outcome} names everyone whom the sweep would take, with
 * where each goes or why it cannot, by the rules the {@link Relocator} itself departs by.</p>
 *
 * <p>{@code /epicaivillagers forget} words an outcome as lines ({@link #preview}, {@link #confirm}); the AI tools' operation
 * {@code forget_village} reads it as it is. Both count the barred beds of each forgotten village from
 * {@link #barredBeds}.</p>
 */
public final class VillagerForgottenVillages {
    private static final double LINK_SQUARED =
        VillagerVillageClusterSupport.CLUSTER_LINK_BLOCKS * VillagerVillageClusterSupport.CLUSTER_LINK_BLOCKS;
    private static final String NOT_KEPT = "No bed is kept under that exact village key.";

    /** Sends a forgotten village's resident to another village, where there is one ({@code VillagerRelocations}). */
    public interface Relocator {
        /** Sends nobody: every resident is removed. */
        Relocator NONE = new Relocator() {
            @Override public VillagerForgetOutcome.Fate fate(final VillagerResident resident, final String fromVillage) {
                return VillagerForgetOutcome.Fate.removed(resident, "nobody can be sent to another village now");
            }
            @Override public boolean depart(final VillagerResident resident, final String fromVillage) { return false; }
        };

        /**
         * Says what {@link #depart} would do now. Changes nothing.
         *
         * @param resident a resident
         * @param fromVillage the village being forgotten, which is never where it goes
         * @return the village it would be sent to, or why it cannot be sent
         */
        VillagerForgetOutcome.Fate fate(VillagerResident resident, String fromVillage);

        /**
         * Makes the resident a member of the village that {@link #fate} names and starts its journey there.
         *
         * @param resident the resident, still in its forgotten bed
         * @param fromVillage the forgotten village's key
         * @return whether it now belongs to another village; false leaves it where it is
         */
        boolean depart(VillagerResident resident, String fromVillage);
    }

    private Relocator relocator = Relocator.NONE;
    private final VillagerVillageForget store;
    private final Function<String, Optional<String>> keptKey;
    private final ActorService actors;
    private final VillagerResidentRoster roster;
    private final VillagerReplacementCoordinator replacements;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private List<VillagerVillageForget.Bed> beds;

    /**
     * Loads the barred beds.
     *
     * @param store the durable record
     * @param keptKey the village key the key memory keeps for a bed slot
     * @param actors Core's actor service
     * @param roster the resident roster
     * @param replacements the replacement debts
     * @param clock the time a forget is stamped with
     * @param logger the plugin's logger
     * @throws IOException when the barred beds cannot be read; the caller must not run without them
     */
    public VillagerForgottenVillages(final VillagerVillageForget store, final Function<String, Optional<String>> keptKey,
        final ActorService actors, final VillagerResidentRoster roster, final VillagerReplacementCoordinator replacements,
        final Supplier<Instant> clock, final Logger logger) throws IOException {
        this.store = store;
        this.keptKey = keptKey;
        this.actors = actors;
        this.roster = roster;
        this.replacements = replacements;
        this.clock = clock;
        this.logger = logger;
        this.beds = store.beds();
    }

    /** Sets who sends a forgotten village's residents to another village. */
    public void relocator(final Relocator relocator) {
        this.relocator = java.util.Objects.requireNonNull(relocator, "relocator");
    }

    /**
     * @param world the bed's world
     * @param x head block X
     * @param y head block Y
     * @param z head block Z
     * @return whether the bed belongs to a forgotten village
     */
    public boolean forgotten(final UUID world, final int x, final int y, final int z) {
        return this.barred(this.beds, world, x, y, z);
    }

    /** Whether barring these beds, of one or more villages, bars the bed at a place. */
    private boolean barred(final List<VillagerVillageForget.Bed> beds, final UUID world, final int x, final int y, final int z) {
        if (beds.isEmpty()) {
            return false;
        }
        final String slot = world + ":" + x + ":" + y + ":" + z;
        for (VillagerVillageForget.Bed bed : beds) {
            if (bed.bedSlotKey().equals(slot)) {
                return true;
            }
        }
        if (this.keptKey.apply(slot).filter(key -> beds.stream().noneMatch(bed -> bed.village().equals(key))).isPresent()) {
            return false;
        }
        for (VillagerVillageForget.Bed bed : beds) {
            final double dx = bed.x() - x;
            final double dz = bed.z() - z;
            if (bed.world().equals(world) && dx * dx + dz * dz <= LINK_SQUARED) {
                return true;
            }
        }
        return false;
    }

    /** @param owner a bed-slot owner @return whether its bed belongs to a forgotten village */
    public boolean forgotten(final VillageBedOwnerKey owner) {
        return this.forgotten(owner.worldUuid(), owner.bedX(), owner.bedY(), owner.bedZ());
    }

    /** @param finder a bed scan @return the same scan without forgotten villages' beds */
    VillagerPopulationCoordinator.BedFinder without(final VillagerPopulationCoordinator.BedFinder finder) {
        return (world, center) -> {
            final List<Location> found = finder.find(world, center);
            return this.beds.isEmpty() ? found : found.stream()
                .filter(bed -> !this.forgotten(world.getUID(), bed.getBlockX(), bed.getBlockY(), bed.getBlockZ())).toList();
        };
    }

    /**
     * Retires every replacement debt, roster row and Core actor of a forgotten village's beds.
     *
     * @return how many of them it removed this pass
     */
    public int sweep() {
        if (this.beds.isEmpty()) {
            return 0;
        }
        int removed = this.replacements.retireForgotten(this::forgotten);
        for (VillagerResident resident : this.roster.all()) {
            if (!this.forgotten(resident.owner())) {
                continue;
            }
            try {
                this.roster.remove(resident.bedSlotKey());
                removed++;
                this.logger.info("Removed " + resident.identityName() + " of forgotten bed " + resident.bedSlotKey() + " from the roster.");
            } catch (IOException failure) {
                this.logger.log(Level.SEVERE, "Could not remove the resident of forgotten bed " + resident.bedSlotKey() + ".", failure);
            }
        }
        for (ActorSummary summary : VillagerActorListing.read(this.actors).actors()) {
            final VillageBedOwnerKey owner = VillageBedOwnerKey.parse(summary.ownerKey()).orElse(null);
            if (owner == null || !this.forgotten(owner)) {
                continue;
            }
            final ApiResult<ActorId> gone = this.actors.remove(VillagerOwnership.PLUGIN_KEY, summary.actorId());
            if (gone.succeeded()) {
                removed++;
                this.logger.info("Removed actor " + summary.actorId() + " of forgotten bed " + owner.bedSlotKey() + " from Core.");
            } else {
                this.logger.warning("Core did not remove actor " + summary.actorId() + " of forgotten bed " + owner.bedSlotKey()
                    + " (" + gone.code() + "); the next pass asks again.");
            }
        }
        return removed;
    }

    /**
     * Says what would become of everyone in a village if it were forgotten now. Changes nothing.
     *
     * <p>It covers everyone whom {@link #sweep} would take once the village's beds are barred: the characters of the beds kept
     * under the key, and those of a bed among them that no village keeps yet, such as a guest that was sent here within the
     * last pass. Of a village that is forgotten already it names whoever a sweep could not remove yet.</p>
     *
     * @param village exact saved village key
     * @return the outcome with the fingerprint to confirm with, or empty when no bed is kept under that key
     * @throws IOException when the kept beds or the debts cannot be read
     */
    public Optional<VillagerForgetOutcome> outcome(final String village) throws IOException {
        final List<VillagerVillageForget.Bed> beds = this.store.keptBeds(village);
        if (beds.isEmpty()) {
            return Optional.empty();
        }
        final Predicate<VillageBedOwnerKey> there = owner -> this.barred(beds, owner.worldUuid(), owner.bedX(), owner.bedY(), owner.bedZ());
        final List<VillagerResident> residents = this.roster.all().stream().filter(resident -> there.test(resident.owner())).toList();
        final List<VillagerReplacementDebt> debts = this.replacements.pendingDebts().stream().filter(debt -> there.test(debt.owner())).toList();
        final VillagerVillageForget.Scope scope = new VillagerVillageForget.Scope(village, beds, Stream.concat(
            residents.stream().map(VillagerResident::identityId), debts.stream().map(VillagerReplacementDebt::replacementId))
            .map(UUID::toString).toList());
        // A debt that restores a lost body is for the resident itself, which is among the fates.
        final List<VillagerReplacementDebt> deaths = debts.stream().filter(debt -> !debt.restore()).toList();
        return Optional.of(new VillagerForgetOutcome(scope, residents.stream().map(resident -> this.fate(resident, village, deaths)).toList(),
            deaths, this.store.owedToPlayers(scope.identities())));
    }

    private VillagerForgetOutcome.Fate fate(final VillagerResident resident, final String village, final List<VillagerReplacementDebt> deaths) {
        return deaths.stream().anyMatch(debt -> debt.bedSlotKey().equals(resident.bedSlotKey()))
            ? VillagerForgetOutcome.Fate.removed(resident, "dead") : this.relocator.fate(resident, village);
    }

    /**
     * Forgets a village after the literal key and fingerprint match its present beds and characters.
     *
     * @param village exact saved village key
     * @param fingerprint the fingerprint of the {@link #outcome} that was agreed to
     * @return what became of everyone; it differs from that outcome only when Core or the database refused somebody's journey
     * @throws IOException when it is refused or the bar cannot be saved; nothing has changed then
     */
    public VillagerForgetOutcome forget(final String village, final String fingerprint) throws IOException {
        final VillagerForgetOutcome expected = this.outcome(village).orElseThrow(() -> new IOException(NOT_KEPT));
        final VillagerVillageForget.Scope scope = expected.scope();
        if (!scope.fingerprint().equals(fingerprint)) {
            throw new IOException("the village's beds or residents changed since that preview, or the fingerprint is wrong. Preview again.");
        }
        this.store.record(scope, this.clock.get());
        // The bar is durable now, so nothing below may give up: whoever stays under it is removed by a later sweep anyway.
        final Map<String, VillagerVillageForget.Bed> barred = new TreeMap<>();
        Stream.concat(this.beds.stream(), scope.beds().stream()).forEach(bed -> barred.put(bed.bedSlotKey(), bed));
        this.beds = List.copyOf(barred.values());
        final List<VillagerForgetOutcome.Fate> fates = new ArrayList<>();
        for (VillagerForgetOutcome.Fate before : expected.fates()) {
            final VillagerForgetOutcome.Fate now = this.fate(before.resident(), village, expected.replacements());
            fates.add(now.goesTo().isEmpty() || this.relocator.depart(now.resident(), village) ? now
                : VillagerForgetOutcome.Fate.removed(now.resident(), "its journey could not begin; the log says why"));
        }
        final VillagerForgetOutcome done = new VillagerForgetOutcome(scope, fates, expected.replacements(), expected.owed());
        try {
            this.store.recordRemoved(village, scope.beds().getFirst().world(), done.lost());
        } catch (IOException failure) {
            this.logger.log(Level.SEVERE, "Could not record who was removed with village " + village
                + "; the saved rows of these characters stay: " + done.lost() + ".", failure);
        }
        this.sweep();
        this.logger.warning("Village " + village + " was forgotten: " + scope.beds().size() + " beds barred, " + done.travelling().size()
            + " residents travel " + words(done.travelling()) + ", " + done.removed().size() + " removed " + words(done.removed()) + ", "
            + done.dropped().size() + " debts to players dropped " + done.dropped().stream().map(debt -> debt.identity() + " owed "
                + debt.player() + " " + debt.amount() + " " + debt.item()).toList() + ".");
        return done;
    }

    /** Each resident by name, with where it goes or why it is removed. */
    private static List<String> words(final List<VillagerForgetOutcome.Fate> fates) {
        return fates.stream().map(fate -> fate.resident().identityName()
            + fate.goesTo().map(village -> " to " + village).orElse(" (" + fate.reason() + ")")).toList();
    }

    /**
     * Words {@link #outcome} for an operator. Changes nothing.
     *
     * @param village exact saved village key
     * @return operator lines, the last naming the fingerprint to confirm with
     */
    public List<String> preview(final String village) {
        try {
            final VillagerForgetOutcome expected = this.outcome(village).orElseThrow(() -> new IOException(NOT_KEPT));
            return List.of("Forget preview for " + village + ": " + expected.scope().beds().size()
                    + " beds would be barred from ever taking a resident. " + expected.travelling().size()
                    + " residents would travel the traders' road and live as guests until they have a bed: " + words(expected.travelling()) + ".",
                expected.removed().size() + " residents would be removed: " + words(expected.removed()) + ". Travellers keep what they carry"
                    + " and owe; " + expected.dropped().size() + " debts of removed residents to players would be dropped. No block is changed;"
                    + " saved village records go at the next start.",
                "Nothing has changed. To do it: forget " + village + " " + expected.scope().fingerprint());
        } catch (IOException refused) {
            return List.of("Village forget refused: " + refused.getMessage());
        }
    }

    /**
     * Forgets a village for an operator, as {@link #forget} does, and words what became of everyone.
     *
     * @param village exact saved village key
     * @param fingerprint the fingerprint a preview printed
     * @return operator lines saying what was done or why nothing was
     */
    public List<String> confirm(final String village, final String fingerprint) {
        try {
            final VillagerForgetOutcome done = this.forget(village, fingerprint);
            return List.of("Forgot village " + village + ": barred " + done.scope().beds().size() + " beds. " + done.travelling().size()
                    + " residents set out on the traders' road and will live as guests until they have a bed: " + words(done.travelling()) + ".",
                done.removed().size() + " residents were removed: " + words(done.removed()) + "; " + done.dropped().size()
                    + " debts to players dropped. Saved records go at the next server start. Undo the bar only with: forget restore " + village);
        } catch (IOException refused) {
            return List.of("Village forget refused: " + refused.getMessage() + " Nothing has changed.");
        }
    }

    /** @return how many beds are barred, by forgotten village key in key order */
    public Map<String, Integer> barredBeds() {
        final Map<String, Integer> barred = new TreeMap<>();
        this.beds.forEach(bed -> barred.merge(bed.village(), 1, Integer::sum));
        return barred;
    }

    /** @return one line per forgotten village with its bed count */
    public List<String> listing() {
        final List<String> lines = new ArrayList<>();
        this.barredBeds().forEach((village, beds) -> lines.add("Forgotten village " + village + ": " + beds + " beds barred."));
        return lines.isEmpty() ? List.of("No village is forgotten.") : lines;
    }

    /**
     * Lifts the bar on a forgotten village's beds.
     *
     * @param village exact forgotten village key
     * @return operator lines
     */
    public List<String> restore(final String village) {
        try {
            final int freed = this.store.restore(village);
            this.beds = this.store.beds();
            return List.of(freed == 0 ? "No forgotten village has that exact key."
                : "The bar on " + freed + " beds of " + village + " is lifted. Nobody was brought back; the beds may be filled anew.");
        } catch (IOException failure) {
            return List.of("The bar could not be lifted: " + failure.getMessage());
        }
    }
}
