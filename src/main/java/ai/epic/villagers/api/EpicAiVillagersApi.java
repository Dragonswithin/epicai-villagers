package ai.epic.villagers.api;

/**
 * Root public service of EpicAI Villagers, registered with Paper's ServicesManager for
 * consumers such as EpicAI-Minds that add dialogue and memory on top of Villagers-owned
 * characters.
 *
 * <p>Villagers owns who lives in a village, each resident's name, profession, gender, and
 * rhythm, and what it is doing with its day; EpicAI-Core owns the body. This root exposes that
 * character truth read-only ({@link #residents()}), publishes identity lifecycle events
 * ({@link #events()}), accepts bounded conversation holds ({@link #engagements()}), since 2.3
 * accepts bounded resident requests ({@link #requests()}) that Villagers validates and carries out
 * through Core itself, and since 2.5 stores characters' dispositions ({@link #dispositions()}),
 * which Villagers applies in its own behavior, since 2.9 reports encounters between residents
 * ({@link #encounters()}), which Villagers starts by its own policy, and since 2.10 shows a consumer's
 * line over a resident in talk ({@link #speech()}), and since 2.14 keeps the name a consumer gives a
 * village and describes each village in plain facts ({@link #villages()}), and since 3.3 keeps characters' friends and
 * pastimes ({@link #relations()}), which Villagers acts on in its own free time. What things are worth is EpicAI-Core's
 * economy service, which a consumer reads from Core (since 3.0 Villagers serves no price catalog). Every call is server-thread only unless its service documents otherwise; nothing
 * here gives a consumer control of an actor, its inventory, or the world: a request asks, and
 * Villagers decides and acts as the resident's owner.</p>
 *
 * <p>Consumers compile against the exact {@code epicai-villagers-api} artifact, resolve this
 * interface from the ServicesManager after {@code EpicAI-Villagers} enables, and check
 * {@link VillagersApiVersion#supports} before use.</p>
 */
public interface EpicAiVillagersApi {
    /** @return the Villagers API generation this provider implements */
    VillagersApiVersion apiVersion();

    /** @return read-only resident identity and live activity lookups */
    VillagerResidentService residents();

    /** @return bounded conversation holds on residents */
    VillagerEngagementService engagements();

    /** @return resident lifecycle event subscriptions */
    VillagerEventService events();

    /** @return bounded requests that a resident act for a player (since 2.3) */
    VillagerRequestService requests();

    /** @return characters' stored dispositions, applied in Villagers' own behavior (since 2.5) */
    VillagerDispositionService dispositions();

    /** @return encounters Villagers starts between residents, for consumers to voice (since 2.9) */
    VillagerEncounterService encounters();

    /** @return lines a consumer says over a resident's head while it talks (since 2.10) */
    VillagerSpeechService speech();

    /** @return optional literal-warning display presenter registration (since5.2) */
    VillagerWarningService warnings();

    /** @return the original player's private found-property return service (since 6.6) */
    VillagerFoundPropertyService foundProperty();

    /** @return village names a consumer stores, and the plain facts Villagers holds about a village (since 2.14) */
    VillagerVillageService villages();

    /** @return characters' friends and pastimes a consumer stores, acted on in Villagers' own free time (since 3.3) */
    VillagerRelationsService relations();
}
