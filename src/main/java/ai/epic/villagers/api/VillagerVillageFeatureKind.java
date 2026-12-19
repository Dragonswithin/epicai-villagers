package ai.epic.villagers.api;

/**
 * Semantic village destinations selected by the Villagers behavior pack. Public through
 * {@link VillagerResidentActivity#visitTarget}.
 */
public enum VillagerVillageFeatureKind {
    /** The village bell: the meeting point. */
    MEETING_WELL,
    /** A profession workstation block such as a smithing table or lectern. */
    WORKSTATION,
    /** A chest or barrel. */
    STORAGE,
    /** The doorstep of another resident's bed. */
    HOMESTEAD
}
