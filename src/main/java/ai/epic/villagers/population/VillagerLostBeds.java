package ai.epic.villagers.population;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Gives a resident whose bed is gone a free bed of its village ("Villagers who still have a
 * village but lose a bed should become guests with the goal of getting a new bed").
 *
 * <p>A resident whose recorded bed block is no longer a bed stays on the roster under its old slot, keeps its
 * village and sleeps by the guest route {@code VillagerDailyRhythmCoordinator} already gives a missing bed. Each
 * {@link #tick} looks at every resident, starting after the one it last served, and moves at most one: the nearest
 * bed the scan finds around the lost one that no resident, replacement debt or forgotten village holds. The move is
 * Core's {@code ActorService.rekey} to the new bed's owner key, which keeps the body and what it carries, and then
 * {@link VillagerResidentRoster#move}; a roster write that fails is undone in Core. Core refuses a key already in
 * use, so a bed a spawn is under way for is never taken twice.</p>
 *
 * <p>A resident Core has no actor for now, such as one an unpark could not bring back yet, keeps its slot and is looked at
 * again once it is back. Only loaded beds are read and nothing is loaded: an unloaded bed is neither lost nor free. The host runs this
 * before population fill, and {@link #keptForTheBedless} takes every bed within {@link #REACH_BLOCKS} of a bedless
 * resident's lost slot out of population fill's scan, so a new character is never made for a bed a guest could
 * have (live 2026-11-22 on the test server: a spare bed set beside two guests went to a new character in the same pass).
 * Server-thread only.</p>
 */
public final class VillagerLostBeds {
    /** How far from its lost slot a bedless resident's claim on free beds reaches: the bed scan's own radius. */
    static final int REACH_BLOCKS = VillagerPhysicalBedScanner.SEARCH_RADIUS_BLOCKS;

    private final ActorService actors;
    private final VillagerResidentRoster roster;
    private final VillagerPopulationCoordinator.BedFinder beds;
    private final Function<UUID, World> worlds;
    private final Supplier<Set<String>> reserved;
    private final Logger logger;
    private java.util.function.Consumer<String> left = slot -> { };
    private int cursor;

    /**
     * @param actors Core's actor service
     * @param roster the resident roster
     * @param beds the scan of loaded village beds a resident may have
     * @param worlds resolves a world id, null when it is not loaded
     * @param reserved bed slots held for someone not on the roster, such as a pending replacement
     * @param logger the plugin's logger
     */
    public VillagerLostBeds(final ActorService actors, final VillagerResidentRoster roster,
        final VillagerPopulationCoordinator.BedFinder beds, final Function<UUID, World> worlds,
        final Supplier<Set<String>> reserved, final Logger logger) {
        this.actors = actors;
        this.roster = roster;
        this.beds = beds;
        this.worlds = worlds;
        this.reserved = reserved;
        this.logger = logger;
    }

    /**
     * Builds the production owner over the same bed scan population fill uses.
     *
     * @param actors Core's actor service
     * @param roster the resident roster
     * @param forgotten the villages whose beds nobody takes
     * @param worlds resolves a world id
     * @param reserved bed slots held for someone not on the roster
     * @param logger the plugin's logger
     * @return the owner
     */
    public static VillagerLostBeds paper(final ActorService actors, final VillagerResidentRoster roster,
        final VillagerForgottenVillages forgotten, final Function<UUID, World> worlds, final Supplier<Set<String>> reserved,
        final Logger logger) {
        return new VillagerLostBeds(actors, roster,
            forgotten.without(VillagerPlayerBedClaims.paper().unclaimed(new VillagerPhysicalBedScanner()::findBedHeads)),
            worlds, reserved, logger);
    }

    /** Sets who is told the slot a resident left for a real bed, so a guest's place ends with its need. */
    public void onLeft(final java.util.function.Consumer<String> left) {
        this.left = java.util.Objects.requireNonNull(left, "left");
    }

    /** @param finder a bed scan @return the same scan without the beds a bedless resident may still take */
    VillagerPopulationCoordinator.BedFinder keptForTheBedless(final VillagerPopulationCoordinator.BedFinder finder) {
        return (world, center) -> {
            final List<Location> found = finder.find(world, center);
            final List<VillagerResident> bedless = found.isEmpty() ? List.of() : this.bedless();
            return bedless.isEmpty() ? found : found.stream().filter(bed -> bedless.stream().noneMatch(resident -> {
                final VillageBedOwnerKey lost = resident.owner();
                final double dx = lost.bedX() - bed.getBlockX();
                final double dz = lost.bedZ() - bed.getBlockZ();
                return lost.worldUuid().equals(world.getUID()) && dx * dx + dz * dz <= (double) REACH_BLOCKS * REACH_BLOCKS;
            })).toList();
        };
    }

    /** @return the residents whose loaded bed block is no longer a bed */
    public List<VillagerResident> bedless() {
        return this.roster.all().stream().filter(this::lostBed).toList();
    }

    /**
     * Moves at most one bedless resident into a free bed.
     *
     * @return the resident moved, in its new bed
     */
    public Optional<VillagerResident> tick() {
        final List<VillagerResident> residents = this.roster.all();
        for (int looked = 0; looked < residents.size(); looked++) {
            final VillagerResident resident = residents.get(Math.floorMod(this.cursor++, residents.size()));
            if (!this.lostBed(resident)) {
                continue;
            }
            final Optional<VillagerResident> moved = this.rehome(resident);
            if (moved.isPresent()) {
                return moved;
            }
        }
        return Optional.empty();
    }

    private boolean lostBed(final VillagerResident resident) {
        final VillageBedOwnerKey owner = resident.owner();
        final World world = this.worlds.apply(owner.worldUuid());
        return world != null && world.isChunkLoaded(owner.bedX() >> 4, owner.bedZ() >> 4)
            && !VillagerBedBlocks.isBed(world.getBlockAt(owner.bedX(), owner.bedY(), owner.bedZ()).getType());
    }

    private Optional<VillagerResident> rehome(final VillagerResident resident) {
        final VillageBedOwnerKey old = resident.owner();
        if (!this.actors.byOwnerKey(old.ownerKey()).succeeded()) {
            // There is nobody to rekey, and the refusal would be in the log at every pass until it is back.
            return Optional.empty();
        }
        final World world = this.worlds.apply(old.worldUuid());
        final Location lost = new Location(world, old.bedX(), old.bedY(), old.bedZ());
        final Set<String> held = this.reserved.get();
        final Optional<Location> free = this.beds.find(world, lost).stream()
            .filter(bed -> {
                final String slot = VillagerPhysicalBedScanner.bedSlotKey(bed);
                return this.roster.byBedSlot(slot).isEmpty() && !held.contains(slot);
            })
            .min(Comparator.comparingDouble(bed -> bed.distanceSquared(lost)));
        if (free.isEmpty()) {
            return Optional.empty();
        }
        final Location bed = free.orElseThrow();
        final VillageBedOwnerKey taken = new VillageBedOwnerKey(
            old.worldUuid(), bed.getBlockX(), bed.getBlockY(), bed.getBlockZ(), old.professionId(), old.genderId());
        final ApiResult<ActorId> rekeyed = this.actors.rekey(VillagerOwnership.PLUGIN_KEY, old.ownerKey(), taken.ownerKey());
        if (!rekeyed.succeeded()) {
            this.logger.info(resident.identityName() + " could not take the free bed " + taken.bedSlotKey() + " (" + rekeyed.code()
                + "); it stays a guest and is asked again.");
            return Optional.empty();
        }
        try {
            final Optional<VillagerResident> moved = this.roster.move(resident.bedSlotKey(), taken);
            if (moved.isPresent()) {
                this.left.accept(old.bedSlotKey());
                this.logger.info(resident.identityName() + ", whose bed " + old.bedSlotKey() + " is gone, takes the free bed "
                    + taken.bedSlotKey() + " as the same character.");
                return moved;
            }
        } catch (IOException failure) {
            this.logger.log(Level.SEVERE, "Could not record " + resident.identityName() + "'s new bed " + taken.bedSlotKey() + ".", failure);
        }
        // The roster did not move: the body goes back under its old key, so both still say the same.
        final ApiResult<ActorId> undone = this.actors.rekey(VillagerOwnership.PLUGIN_KEY, taken.ownerKey(), old.ownerKey());
        if (!undone.succeeded()) {
            this.logger.severe(resident.identityName() + "'s body is keyed to bed " + taken.bedSlotKey() + " but the roster keeps it at "
                + old.bedSlotKey() + " (" + undone.code() + "); the next reconciliation adopts it under the new bed.");
        }
        return Optional.empty();
    }
}
