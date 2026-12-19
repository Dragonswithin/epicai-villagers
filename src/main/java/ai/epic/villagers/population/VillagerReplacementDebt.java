package ai.epic.villagers.population;

import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.Objects;
import java.util.UUID;

/**
 * Durable intent to replace one dead Villagers-owned character in the same bed slot, or to put
 * back one whose body Core lost ({@link #restore}).
 *
 * <p>The replacement keeps the deceased's bed slot and gender. It keeps the profession and rhythm
 * too, unless its village is short of guards ({@link VillagerGuardStaffing}), in which case a dead
 * civilian is replaced by a guard: {@link #owner} then names the guard's owner key, and
 * {@link #deceasedOwner} the key of the dead body Core still registers, which is removed before
 * the guard is provisioned. A restore keeps the character itself: its identity, name, owner key
 * and rhythm.</p>
 *
 * @param replacementId identity of the new character
 * @param owner bed-slot owner key of the replacement
 * @param scheduleKind rhythm of the replacement
 * @param deceasedName name of the dead character, reserved so the replacement differs
 * @param replacementName name chosen for the new character
 * @param recordedAtMillis when the death was recorded
 * @param eligibleAtMillis earliest provisioning time after the cooldown
 * @param provisioningStarted whether a Core ensure has been submitted for this debt
 * @param deceasedOwner owner key of the dead character, the same bed slot; null means
 *     {@code owner}
 */
public record VillagerReplacementDebt(
    UUID replacementId,
    VillageBedOwnerKey owner,
    VillagerScheduleKind scheduleKind,
    String deceasedName,
    String replacementName,
    long recordedAtMillis,
    long eligibleAtMillis,
    boolean provisioningStarted,
    VillageBedOwnerKey deceasedOwner
) {
    /** Validates names, timestamp ordering, and that both owner keys share the bed slot. */
    public VillagerReplacementDebt {
        Objects.requireNonNull(replacementId, "replacementId");
        Objects.requireNonNull(owner, "owner");
        deceasedOwner = deceasedOwner == null ? owner : deceasedOwner;
        if (!deceasedOwner.bedSlotKey().equals(owner.bedSlotKey())) {
            throw new IllegalArgumentException("A replacement takes the deceased's own bed slot.");
        }
        scheduleKind = scheduleKind == null
            ? VillagerScheduleKind.STANDARD
            : scheduleKind;
        deceasedName = deceasedName == null ? "" : deceasedName.trim();
        replacementName = replacementName == null ? "" : replacementName.trim();
        if (replacementName.isBlank()) {
            throw new IllegalArgumentException("A replacement identity name is required.");
        }
        if (recordedAtMillis < 0L || eligibleAtMillis < recordedAtMillis) {
            throw new IllegalArgumentException(
                "Replacement timestamps must be non-negative and ordered."
            );
        }
    }

    /**
     * Creates a debt whose replacement keeps the deceased's owner key.
     *
     * @param replacementId identity of the new character
     * @param owner bed-slot owner key retained from the deceased
     * @param scheduleKind rhythm retained from the deceased
     * @param deceasedName name of the dead character
     * @param replacementName name chosen for the new character
     * @param recordedAtMillis when the death was recorded
     * @param eligibleAtMillis earliest provisioning time after the cooldown
     * @param provisioningStarted whether a Core ensure has been submitted for this debt
     */
    public VillagerReplacementDebt(
        final UUID replacementId,
        final VillageBedOwnerKey owner,
        final VillagerScheduleKind scheduleKind,
        final String deceasedName,
        final String replacementName,
        final long recordedAtMillis,
        final long eligibleAtMillis,
        final boolean provisioningStarted
    ) {
        this(replacementId, owner, scheduleKind, deceasedName, replacementName, recordedAtMillis,
            eligibleAtMillis, provisioningStarted, owner);
    }

    /** @return the bed-slot reservation key */
    public String bedSlotKey() {
        return this.owner.bedSlotKey();
    }

    /** @return this debt marked as submitted to Core */
    public VillagerReplacementDebt beginProvisioning() {
        if (this.provisioningStarted) {
            return this;
        }
        return new VillagerReplacementDebt(
            this.replacementId,
            this.owner,
            this.scheduleKind,
            this.deceasedName,
            this.replacementName,
            this.recordedAtMillis,
            this.eligibleAtMillis,
            true,
            this.deceasedOwner
        );
    }

    /**
     * Whether this debt puts back the same character, whose body Core lost
     * ({@code BODY_MISSING}), rather than replacing a dead one: a death's replacement always gets
     * a name other than the deceased's.
     *
     * @return true when the replacement keeps the deceased's name
     */
    public boolean restore() {
        return this.replacementName.equals(this.deceasedName);
    }

    /**
     * Builds the roster resident for the completed replacement.
     *
     * @param createdAtMillis wall-clock completion time
     * @return the new resident
     */
    public VillagerResident resident(final long createdAtMillis) {
        return new VillagerResident(
            this.owner,
            this.replacementId,
            this.replacementName,
            this.scheduleKind,
            createdAtMillis
        );
    }
}
