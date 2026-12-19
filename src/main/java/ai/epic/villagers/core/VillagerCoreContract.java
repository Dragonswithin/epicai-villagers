package ai.epic.villagers.core;

import ai.epic.core.api.ApiVersion;
import ai.epic.core.api.capability.ActorCapability;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

/**
 * Defines the EpicAI-Core API generation and platform capabilities this behavior pack requires.
 *
 * <p>Villagers refuses to enable against a provider older than {@link #REQUIRED_API}, the
 * newest generation its production capabilities require ({@link ApiVersion#supports}).
 * Compile-only compatibility verification may use a newer additive generation without raising
 * that production minimum. Core 3.28 supplies observed Enderman focus, following native gift custody and original close receipts in 3.26. {@link #REQUIRED_CAPABILITIES}
 * are what every resident needs to exist and move; capabilities only some behaviors use (bed
 * use, looks, world actions, container access) are checked per actor at runtime through
 * {@code capabilities().availability}, so an operator gate or a provider without them disables
 * that behavior rather than the plugin.</p>
 */
public final class VillagerCoreContract {
    /**
     * Minimum production API generation is 3.52 for the per-cell block history ({@code VillagerHouseGaps}: who removed
     * a house's recorded block, from CoreProtect). API 3.51 supplies the killer's entity type in a resident's death event
     * ({@code VillagerReplacementCoordinator}: a creeper's blast is typed {@code player_explosion}). API 3.50 supplies
     * hostile sightings that say whether the mob sees the read's centre ({@code VillagerBedsideThreats}). API 3.49 supplies original-ID quarry pickup retry. API 3.48 supplies native forester seed pickup. API 3.47 supplies exact interrupted pickup source recovery. API 3.46 supplies native lead recovery after pen stocking. Parking reads a simulated traveller's capsule vitals through
     * {@code state().vitals}. API 3.44's {@code inventory().carried} reads what a bodiless actor carries
     * ({@code VillagerObligationReads} forwards it with owed goods hidden), following 3.43's horse in an owner's vehicle
     * travel grant ({@code VillagerBoatTravel}) and 3.42's original-placement-bound personal containers.
     * 3.41 supplies bounded non-generating replacement-site leases. 3.40 supplies exact protected escape cells, following 3.39 for pickups whose approach avoids caller-protected supports.
     * API 3.38 supplies material quantities in committed storage and equipment.
     * API 3.37 supplies bounded entity-only lookout observations.
     * API 3.36 supplies restart-readable donor-bound pickup receipts. 3.35 is required for native custody and release of a player's
     * original ground item and for donor-bound agreed pickups. 3.34 supplies origin-bound harvest pickups.
     * API 3.33 supplied original component- and body-bound resident workpiece handovers.
     * 3.32 binds furnace batches to their original input, fuel and output transfers.
     * 3.30 supplies exact keyed store transfers and original-component merchant output.
     * 3.29 retains original market participation, 3.28 identifies visible Enderman targets, 3.26 supplies native gift custody,
     * 3.23 supplies captured labels, UTC expiry and body-bound revision cleanup, and 3.21 (2026-11-17), including complete native growth-envelope reads;3.20 durable native tree felling;3.19 explicit bounded keyed carried-boat permission;3.18 owner-granted loaded-boat travel
     * and exact original-root/body trip evidence; 3.17 coherent native-work activity and3.16 durable crafting;
     * 3.15 includes the native horse read/action
     * contract; no Villagers production taming feature is claimed. Native pen stocking uses3.14, whose loaded
     * leash snapshot distinguishes unresolved attachments and whose directed release owns native drop rules.
     * Awake-area native spawning: 3.13, whose Core-issued
     * epoch/full-replacement heartbeat owns native player-equivalent influence. Native guest bedding: 3.12,
     * whose loaded native-bed snapshot
     * and BED_USE execution include straw beds and their native single-use lifecycle; 3.11, whose world identities name every
     * world a new one replaced, so that Villagers clears what it kept of the old one at enable ({@code VillagerWorldReset};
     * "Automatic on a new world"); 3.10, whose not-counted exchange keeps a
     * hungry resident's trade for food out of Core's economy ({@code VillagerRequestRunner}); 3.9, whose
     * {@code economy.factors.villagers.starving-food-percent} prices what a hungry resident counts food as worth
     * ({@code VillagerTradeTerms}); 3.8, whose craft receipt names the stacks
     * every craft took and left ({@code VillagerCraftErrands}) and whose food reserve keeps the eating reflex off the food a
     * resident owes a player ({@code VillagerFoodReserves}); 3.7, whose stop removes the intent of an
     * exchange that had not moved and waits for its ledger's writes, so that after a restart an exchange id reads completed,
     * not found (never moved) or for review ({@code VillagerObligations}); 3.6's {@code actor_killed} event
     * ({@code CoreEventDetail.ActorKill}) names the resident whose blow or arrow killed a mob ({@code VillagerResidentKills});
     * 3.3's
     * {@code WorldSurveyService.readBlocks} reads a waiting replacement's bed without loading its chunk
     * ({@code VillagerUnloadedBedReads}) and whose random ticks answer a chunk Paper already ticks, or Core is loading,
     * as spent ({@code VillagerUnattendedGrowth}); 3.2's {@code WorldActionKind.FISH} lets a village fish
     * ({@code VillagerFishing}); 3.1's {@code WorldActionService.applyRandomTicks} grows a village's unattended crops;
     * 3.0 dropped the constructors kept for older callers. 2.121's {@code NavigationEnded.startExit} tells a body with no way off where it stands
     * ({@code VillagerTrappedBodies}); 2.119's {@code EnsureMannequinRequest.withBodyState} gives a parked
     * resident its own health, hunger, fire, air and status effects ({@code VillagerResidentParking}).
     */
    public static final ApiVersion REQUIRED_API = new ApiVersion(3, 52);

    /** Platform capabilities without which no village resident can be provisioned or moved. */
    public static final Set<ActorCapability> REQUIRED_CAPABILITIES = Set.copyOf(EnumSet.of(
        ActorCapability.LOCAL_NAVIGATION,
        ActorCapability.PHYSICAL_STATE,
        ActorCapability.INVENTORY
    ));

    private VillagerCoreContract() {
    }

    /**
     * Explains why a provider version is unusable, if it is.
     *
     * @param version provider-reported version, possibly null
     * @return operator-readable incompatibility, or empty when the provider is compatible
     */
    public static Optional<String> incompatibility(final ApiVersion version) {
        if (version != null && version.supports(REQUIRED_API)) {
            return Optional.empty();
        }
        return Optional.of(
            "EpicAI Villagers requires EpicAI-Core API " + REQUIRED_API.major() + "."
                + REQUIRED_API.minor() + " or a later " + REQUIRED_API.major()
                + ".x; found " + (version == null ? "no version" : version) + "."
        );
    }

    /**
     * Lists required capabilities the running platform does not implement.
     *
     * @param platformCapabilities capabilities reported by {@code capabilities().platformCapabilities()}
     * @return missing required capabilities, empty when Villagers can enable
     */
    public static Set<ActorCapability> missingCapabilities(
        final Set<ActorCapability> platformCapabilities
    ) {
        final EnumSet<ActorCapability> missing = EnumSet.copyOf(REQUIRED_CAPABILITIES);
        missing.removeAll(platformCapabilities == null ? Set.of() : platformCapabilities);
        return Set.copyOf(missing);
    }
}
