package ai.epic.villagers.population;

import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.schedule.VillagerScheduleCatalog;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Location;

/**
 * Selects balanced, deterministic identities for newly eligible village-bed slots.
 *
 * <p>The role is a guard while the village has fewer guards than {@link VillagerGuardStaffing}
 * keeps for it with this bed; otherwise it is the least-populated civilian entry of a fixed
 * rotation across the village roster, the farmer first and then the miner, so every village has
 * someone digging the stone its tools are upgraded with, and the merchant fifth,
 * so a village filled bed by bed has its trader at its eighth bed, after its three guards
 * ({@link #ROLE_ROTATION}). The gender balances the roster, the identity id is derived
 * from the bed position so a retried fill reuses the same identity, and guards alternate night
 * and day shifts.</p>
 *
 * <p>The role chosen here is written into the bed's {@link VillageBedOwnerKey}, which is the
 * resident's Core owner key and is kept with the provision and the roster: it is decided once, when
 * an empty bed is first planned, and never worked out again from the rotation. A change of the
 * rotation therefore reaches only beds planned after it; a living resident and a stored provision
 * keep the role at their bed, and so does a death replacement ({@link VillagerGuardStaffing#replacementFor}),
 * but for the guard and merchant a village still lacks.</p>
 */
final class VillagerPopulationIdentityPolicy {
    /**
     * The order in which a village's civilian roles are filled; the guard entry is passed over, guards being staffed
     * by {@link VillagerGuardStaffing}. The merchant stands fifth among the civilians (
     * "Merchant earlier": "Move the merchant up the order in which a village's roles are filled, so a village has
     * one from about its 8th bed. The role it displaces arrives later. Keeps your no-stand-in rule."). Only a
     * merchant or trader makes the trip between villages ({@code VillagerTraderRule.TRADER_ROLES}); it stood
     * eleventh, which with the guards was a village's fifteenth bed (live 2026-11-29 on the test server: villages of 13
     * and 9 residents had none, and no trader set out all day). The baker, weaver, stone mason, blacksmith,
     * fisherman and priest each come one civilian place later than before.
     */
    private static final List<String> ROLE_ROTATION = List.of(
        "farmer",
        "miner",
        "forester",
        "guard",
        "carpenter",
        "merchant",
        "baker",
        "weaver",
        "stone_mason",
        "blacksmith",
        "fisherman",
        "priest",
        "innkeeper",
        "cartographer",
        "physician",
        "reeve",
        "shepherd",
        "rancher",
        "potter",
        "watchman"
    );

    /** The role a bed takes when the village needs another guard. */
    static final String GUARD_ROLE = "guard";
    /** The role that makes the trip between villages. */
    static final String MERCHANT_ROLE = "merchant";
    /** The bed at which a village filled bed by bed has its merchant: three guards and five civilians. */
    static final int MERCHANT_BED = 8;

    /**
     * Whether a civilian role comes after the merchant in {@link #ROLE_ROTATION}, so a village filled under the
     * earlier order holds it where the merchant now stands; a role the rotation does not name does not.
     */
    static boolean afterMerchant(final String role) {
        return ROLE_ROTATION.indexOf(role) > ROLE_ROTATION.indexOf(MERCHANT_ROLE);
    }

    private final VillagerIdentityNameCatalog names;

    VillagerPopulationIdentityPolicy() {
        this(new VillagerIdentityNameCatalog());
    }

    VillagerPopulationIdentityPolicy(final VillagerIdentityNameCatalog names) {
        this.names = java.util.Objects.requireNonNull(names, "names");
    }

    /**
     * Plans the character for one empty bed.
     *
     * @param bed world-backed bed head location
     * @param villageRoster owner keys already reserving beds in the same village
     * @param reservedNames names already in use anywhere
     * @param createdAtMillis wall-clock creation time
     * @return the durable provision intent
     */
    VillagerPopulationProvision plan(
        final Location bed,
        final Collection<VillageBedOwnerKey> villageRoster,
        final Set<String> reservedNames,
        final long createdAtMillis
    ) {
        if (bed == null || bed.getWorld() == null) {
            throw new IllegalArgumentException("A world-backed population bed is required.");
        }
        final List<VillageBedOwnerKey> roster = villageRoster == null
            ? List.of()
            : List.copyOf(villageRoster);
        final String role = selectRole(roster);
        final UUID identityId = stableIdentityId(bed);
        final String gender = selectGender(roster, identityId);
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(
            bed.getWorld().getUID(),
            bed.getBlockX(),
            bed.getBlockY(),
            bed.getBlockZ(),
            role,
            gender
        );
        return new VillagerPopulationProvision(
            identityId,
            owner,
            scheduleFor(identityId, role, roster),
            this.names.select(gender, role, identityId, reservedNames),
            createdAtMillis
        );
    }

    private static String selectRole(final List<VillageBedOwnerKey> roster) {
        if (VillagerGuardStaffing.nextBedGuards(roster)) {
            return GUARD_ROLE;
        }
        final Map<String, Integer> counts = new HashMap<>();
        for (VillageBedOwnerKey owner : roster) {
            counts.merge(owner.professionId(), 1, Integer::sum);
        }
        return ROLE_ROTATION.stream()
            .filter(role -> !VillagerRolePolicyCatalog.isGuardRole(role))
            .min(Comparator.comparingInt(role -> counts.getOrDefault(role, 0)))
            .orElseThrow();
    }

    private static String selectGender(
        final List<VillageBedOwnerKey> roster,
        final UUID identityId
    ) {
        int male = 0;
        int female = 0;
        for (VillageBedOwnerKey owner : roster) {
            if ("female".equals(owner.genderId())) {
                female++;
            } else if ("male".equals(owner.genderId())) {
                male++;
            }
        }
        if (male < female) {
            return "male";
        }
        if (female < male) {
            return "female";
        }
        return (identityId.getLeastSignificantBits() & 1L) == 0L ? "female" : "male";
    }

    private static VillagerScheduleKind scheduleFor(
        final UUID identityId,
        final String role,
        final List<VillageBedOwnerKey> roster
    ) {
        if (!VillagerRolePolicyCatalog.isGuardRole(role)) {
            return VillagerScheduleCatalog.defaultKind(identityId, role, "", List.of());
        }
        final int guardCount = (int) roster.stream()
            .filter(owner -> VillagerRolePolicyCatalog.isGuardRole(owner.professionId()))
            .count();
        return VillagerScheduleCatalog.guardShiftForIndex(guardCount);
    }

    private static UUID stableIdentityId(final Location bed) {
        final String seed = "epicai-villagers:population:"
            + bed.getWorld().getUID() + ":" + bed.getBlockX() + ":"
            + bed.getBlockY() + ":" + bed.getBlockZ();
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8));
    }
}
