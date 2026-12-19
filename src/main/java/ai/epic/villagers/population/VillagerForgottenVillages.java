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
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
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
 * <p>{@link #confirm} is the only way a village is forgotten: the operator names the exact key and
 * the fingerprint {@link #preview} printed for its present beds and characters. The bar is written
 * durably through {@link VillagerVillageForget} before anyone is removed, so a stop in between is
 * finished by the next sweep. A removed body takes what it carried with it, and nothing is
 * dropped. Saved village records are deleted at the next enable ({@link VillagerVillageForget#purge}).
 * No block is changed. {@link #restore} lifts the bar and brings nobody back. Server-thread only.</p>
 *
 * <p>Residents are sent away rather than removed where another village exists (the maintainer, the same day: "we don't even
 * need to kill the villagers they could just be walked to other nearby villages"): {@link #confirm} hands each to
 * the {@link Relocator}, which makes it a guest of the nearest village and walks it there. Only a resident with
 * nowhere to go is left in its forgotten bed for the sweep to remove.</p>
 */
public final class VillagerForgottenVillages {
    private static final double LINK_SQUARED =
        VillagerVillageClusterSupport.CLUSTER_LINK_BLOCKS * VillagerVillageClusterSupport.CLUSTER_LINK_BLOCKS;

    /** Sends a forgotten village's resident to another village, where there is one ({@code VillagerRelocations}). */
    public interface Relocator {
        /** Sends nobody: every resident is removed. */
        Relocator NONE = new Relocator() {
            @Override public Optional<String> destination(final VillagerResident resident, final String fromVillage) { return Optional.empty(); }
            @Override public boolean depart(final VillagerResident resident, final String fromVillage) { return false; }
        };

        /**
         * @param resident a resident
         * @param fromVillage the village being forgotten, which is never the answer
         * @return the village it would be sent to, empty when there is none
         */
        Optional<String> destination(VillagerResident resident, String fromVillage);

        /**
         * Makes the resident a member of another village and starts its journey there.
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
        if (this.beds.isEmpty()) {
            return false;
        }
        final String slot = world + ":" + x + ":" + y + ":" + z;
        final Set<String> villages = this.villages();
        for (VillagerVillageForget.Bed bed : this.beds) {
            if (bed.bedSlotKey().equals(slot)) {
                return true;
            }
        }
        if (this.keptKey.apply(slot).filter(key -> !villages.contains(key)).isPresent()) {
            return false;
        }
        for (VillagerVillageForget.Bed bed : this.beds) {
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
     * Says what forgetting a village would do. Changes nothing.
     *
     * @param village exact saved village key
     * @return operator lines, the last naming the fingerprint to confirm with
     */
    public List<String> preview(final String village) {
        try {
            final VillagerVillageForget.Scope scope = this.scope(village);
            final List<VillagerResident> residents = this.residents(scope);
            final List<String> travel = new ArrayList<>();
            final List<String> removed = new ArrayList<>();
            for (VillagerResident resident : residents) {
                final Optional<String> to = this.relocator.destination(resident, village);
                (to.isPresent() ? travel : removed).add(resident.identityName() + to.map(key -> " to " + key).orElse(""));
            }
            return List.of("Forget preview for " + village + ": " + scope.beds().size() + " beds would be barred from ever taking a resident. "
                    + travel.size() + " residents would travel the traders' road and live as guests until they have a bed: " + travel + ".",
                removed.size() + " residents would be removed, having no other village to go to: " + removed + ". Travellers keep what they carry"
                    + " and owe; a removed resident's debts to players are dropped. No block is changed; saved village records go at the next start.",
                "Nothing has changed. To do it: forget " + village + " " + scope.fingerprint());
        } catch (IOException refused) {
            return List.of("Village forget refused: " + refused.getMessage());
        }
    }

    /**
     * Forgets a village after the operator's literal key and fingerprint match its present scope.
     *
     * @param village exact saved village key
     * @param fingerprint the fingerprint a preview printed
     * @return operator lines saying what was done or why nothing was
     */
    public List<String> confirm(final String village, final String fingerprint) {
        try {
            final VillagerVillageForget.Scope scope = this.scope(village);
            if (!scope.fingerprint().equals(fingerprint)) {
                return List.of("Village forget refused: the village's beds or residents changed since that preview, or the"
                    + " fingerprint is wrong. Preview again. Nothing has changed.");
            }
            final List<VillagerResident> residents = this.residents(scope);
            this.store.record(scope, this.clock.get());
            this.beds = this.store.beds();
            final List<String> travel = new ArrayList<>();
            final List<String> removed = new ArrayList<>();
            final List<String> removedIdentities = new ArrayList<>();
            for (VillagerResident resident : residents) {
                final Optional<String> to = this.relocator.destination(resident, village);
                if (to.isPresent() && this.relocator.depart(resident, village)) {
                    travel.add(resident.identityName() + " to " + to.orElseThrow());
                } else {
                    removed.add(resident.identityName());
                    removedIdentities.add(resident.identityId().toString());
                }
            }
            for (VillagerReplacementDebt debt : this.replacements.pendingDebts()) {
                if (this.forgotten(debt.owner())) {
                    removedIdentities.add(debt.replacementId().toString());
                }
            }
            final int owed = this.store.owedToPlayers(removedIdentities);
            this.store.recordRemoved(village, scope.beds().getFirst().world(), removedIdentities);
            this.sweep();
            this.logger.warning("Village " + village + " was forgotten by an operator: " + scope.beds().size() + " beds barred, "
                + travel.size() + " residents travel " + travel + ", " + removed.size() + " removed " + removed + ", " + owed
                + " debts to players dropped.");
            return List.of("Forgot village " + village + ": barred " + scope.beds().size() + " beds. " + travel.size()
                    + " residents set out on the traders' road and will live as guests until they have a bed: " + travel + ".",
                removed.size() + " residents were removed, having no other village to go to or no body to send: " + removed + "; " + owed
                    + " debts to players dropped. Saved records go at the next server start. Undo the bar only with: forget restore " + village);
        } catch (IOException refused) {
            return List.of("Village forget refused: " + refused.getMessage() + " Nothing was removed.");
        }
    }

    /** @return one line per forgotten village with its bed count */
    public List<String> listing() {
        final List<String> lines = new ArrayList<>();
        for (String village : this.villages()) {
            lines.add("Forgotten village " + village + ": " + this.beds.stream().filter(bed -> bed.village().equals(village)).count()
                + " beds barred.");
        }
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

    private VillagerVillageForget.Scope scope(final String village) throws IOException {
        if (village == null || village.isBlank() || village.length() > 256) {
            throw new IOException("An exact saved village key is required.");
        }
        final List<VillagerVillageForget.Bed> kept = this.store.keptBeds(village);
        if (kept.isEmpty()) {
            throw new IOException("No bed is kept under that exact village key.");
        }
        final List<String> identities = new ArrayList<>();
        for (VillagerVillageForget.Bed bed : kept) {
            this.roster.byBedSlot(bed.bedSlotKey()).ifPresent(resident -> identities.add(resident.identityId().toString()));
        }
        for (VillagerReplacementDebt debt : this.replacements.pendingDebts()) {
            if (kept.stream().anyMatch(bed -> bed.bedSlotKey().equals(debt.bedSlotKey()))) {
                identities.add(debt.replacementId().toString());
            }
        }
        return new VillagerVillageForget.Scope(village, kept, identities);
    }

    private List<VillagerResident> residents(final VillagerVillageForget.Scope scope) {
        final List<VillagerResident> residents = new ArrayList<>();
        for (VillagerVillageForget.Bed bed : scope.beds()) {
            this.roster.byBedSlot(bed.bedSlotKey()).ifPresent(residents::add);
        }
        return residents;
    }

    private Set<String> villages() {
        final Set<String> villages = new TreeSet<>();
        this.beds.forEach(bed -> villages.add(bed.village()));
        return villages;
    }
}
