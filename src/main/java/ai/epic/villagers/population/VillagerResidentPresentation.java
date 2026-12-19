package ai.epic.villagers.population;

import ai.epic.core.api.mannequin.MannequinPresentation;
import ai.epic.villagers.role.VillagerProfessionDisplayName;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.Optional;
import java.util.UUID;

/**
 * Builds the Core presentation Villagers applies to a resident: the character name as the
 * primary overhead text, the title-cased profession as the secondary text, and the skin
 * {@link VillagerSkinCatalog} chooses for the character's role family, gender, and identity.
 * A family with no bundled skin names none, which leaves the body's current skin alone.
 *
 * <p>With per-player labels on, the mannequin's own name tag, which every player sees, is
 * hidden and carries no profession; the name and profession move into the Core overhead label
 * {@link #labelText} describes, which each player may hide.</p>
 */
public final class VillagerResidentPresentation {
    /** Longest overhead label text Core accepts. */
    static final int MAX_LABEL_CHARACTERS = 128;

    private final VillagerSkinCatalog skins;
    private final boolean perPlayerLabels;

    /**
     * Creates the builder with names on the mannequin's own name tag.
     *
     * @param skins bundled resident skins
     */
    public VillagerResidentPresentation(final VillagerSkinCatalog skins) {
        this(skins, false);
    }

    /**
     * Creates the builder.
     *
     * @param skins bundled resident skins
     * @param perPlayerLabels whether names move from the global name tag into per-player labels
     */
    public VillagerResidentPresentation(final VillagerSkinCatalog skins, final boolean perPlayerLabels) {
        this.skins = java.util.Objects.requireNonNull(skins, "skins");
        this.perPlayerLabels = perPlayerLabels;
    }

    /** @return a builder that names no skin */
    public static VillagerResidentPresentation withoutSkins() {
        return new VillagerResidentPresentation(VillagerSkinCatalog.empty());
    }

    /** @return whether residents' names are shown through per-player labels */
    public boolean perPlayerLabels() {
        return this.perPlayerLabels;
    }

    /**
     * Writes a resident's overhead label: its name above its profession.
     *
     * @param resident roster resident
     * @return label text within Core's bound
     */
    public String labelText(final VillagerResident resident) {
        final String text = resident.identityName() + "\n"
            + VillagerProfessionDisplayName.displayName(resident.owner().professionId());
        return text.length() <= MAX_LABEL_CHARACTERS ? text : text.substring(0, MAX_LABEL_CHARACTERS);
    }

    /**
     * Builds the presentation for a character.
     *
     * @param owner bed-slot owner key supplying the profession and gender
     * @param identityName primary display name
     * @param identityId character identity the skin is chosen for
     * @return immutable presentation, its name tag visible unless per-player labels are on
     */
    public MannequinPresentation of(
        final VillageBedOwnerKey owner,
        final String identityName,
        final UUID identityId
    ) {
        return new MannequinPresentation(
            identityName,
            this.perPlayerLabels
                ? Optional.empty()
                : Optional.of(VillagerProfessionDisplayName.displayName(owner.professionId())),
            Optional.empty(),
            VillagerSkinPolicy.supports(owner.professionId())
                ? this.skins.choose(VillagerSkinPolicy.familyFor(owner.professionId()), owner.genderId(), identityId)
                    .map(VillagerSkinCatalog.Entry::skin)
                : Optional.empty(),
            !this.perPlayerLabels, Optional.empty(), Optional.empty(), Optional.empty()
        );
    }

    /**
     * Builds the presentation for a recorded resident.
     *
     * @param resident roster resident
     * @return its presentation
     */
    public MannequinPresentation of(final VillagerResident resident) {
        return this.of(resident.owner(), resident.identityName(), resident.identityId());
    }
}
