package ai.epic.villagers.subject;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.OwnerKey;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Stable, parseable Villagers owner identity for one village-bed population slot.
 *
 * <p>The key reserves one physical bed head (world and block coordinates) for one profession
 * and gender; the character occupying it changes over time (see
 * {@code ai.epic.villagers.population.VillagerResident}). Its Core form is
 * {@code epicai-villagers:village-bed/<world>/<x>/<y>/<z>/<profession>/<gender>} with slash
 * separators because Core's {@link OwnerKey} rejects colons. The Core {@link ActorId} is derived
 * from the key ({@link ActorId#derived}) so the same slot always names the same actor and a
 * script can compute it without asking Core.</p>
 *
 * @param worldUuid world holding the bed
 * @param bedX bed head block X
 * @param bedY bed head block Y
 * @param bedZ bed head block Z
 * @param professionId canonical lowercase profession, 1..32 of {@code [a-z0-9_]}
 * @param genderId canonical lowercase gender, 1..16 of {@code [a-z0-9_]}
 */
public record VillageBedOwnerKey(
    UUID worldUuid,
    int bedX,
    int bedY,
    int bedZ,
    String professionId,
    String genderId
) {
    private static final String PREFIX = "village-bed";
    private static final String SEPARATOR = "/";
    private static final Pattern PROFESSION = Pattern.compile("[a-z0-9_]{1,32}");
    private static final Pattern GENDER = Pattern.compile("[a-z0-9_]{1,16}");

    /** Normalizes the profession and gender and validates every component. */
    public VillageBedOwnerKey {
        if (worldUuid == null) {
            throw new IllegalArgumentException("World is required for a village owner key.");
        }
        professionId = normalize(professionId);
        genderId = normalize(genderId);
        if (!PROFESSION.matcher(professionId).matches()) {
            throw new IllegalArgumentException(
                "A canonical profession ID is required for a village owner key."
            );
        }
        if (!GENDER.matcher(genderId).matches()) {
            throw new IllegalArgumentException(
                "A canonical gender ID is required for a village owner key."
            );
        }
    }

    /**
     * Returns the Core owner key for this slot.
     *
     * @return owner key in the {@link VillagerOwnership#OWNER_NAMESPACE} namespace
     */
    public OwnerKey ownerKey() {
        return new OwnerKey(
            VillagerOwnership.OWNER_NAMESPACE,
            PREFIX + SEPARATOR + this.worldUuid + SEPARATOR + this.bedX + SEPARATOR + this.bedY
                + SEPARATOR + this.bedZ + SEPARATOR + this.professionId + SEPARATOR
                + this.genderId
        );
    }

    /**
     * Returns the actor identity Core assigns this slot under
     * {@link ai.epic.core.api.actor.ActorIdPolicy#DERIVED_FROM_OWNER_KEY}.
     *
     * @return derived stable actor identity
     */
    public ActorId actorId() {
        return ActorId.derived(VillagerOwnership.PLUGIN_KEY, this.ownerKey());
    }

    /**
     * Returns the physical-bed reservation key; profession and gender never let two owners
     * reserve one bed.
     *
     * @return {@code world:x:y:z}
     */
    public String bedSlotKey() {
        return this.worldUuid + ":" + this.bedX + ":" + this.bedY + ":" + this.bedZ;
    }

    /**
     * Parses a Villagers owner key; keys from other namespaces or shapes are not claimed.
     *
     * @param ownerKey Core owner key, possibly null
     * @return the parsed slot, or empty when the key is not a Villagers village-bed key
     */
    public static Optional<VillageBedOwnerKey> parse(final OwnerKey ownerKey) {
        if (!VillagerOwnership.owns(ownerKey)) {
            return Optional.empty();
        }
        final String[] parts = ownerKey.value().split(SEPARATOR, -1);
        if (parts.length != 7 || !PREFIX.equals(parts[0])) {
            return Optional.empty();
        }
        try {
            return Optional.of(new VillageBedOwnerKey(
                UUID.fromString(parts[1]),
                Integer.parseInt(parts[2]),
                Integer.parseInt(parts[3]),
                Integer.parseInt(parts[4]),
                parts[5],
                parts[6]
            ));
        } catch (IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    private static String normalize(final String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
