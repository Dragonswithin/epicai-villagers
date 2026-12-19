package ai.epic.villagers.api;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.List;
import java.util.UUID;

/**
 * One village event (since Villagers API 2.4), delivered through
 * {@link VillagerEventService#subscribeVillages} and replayed by
 * {@link VillagerEventService#replayVillages}. Source and sequence are durable and independent
 * of the resident stream. Historical recorded members are not a claim of sight or hearing.
 *
 * @param sequence durable village-stream sequence, independent of the resident stream
 * @param sourceId stable village publication source UUID
 * @param eventId stable identity of this exact publication
 * @param worldId exact world in which this village event occurred
 * @param kind what happened
 * @param villageKey the village, as {@link VillagerResidentProfile#villageKey()}
 * @param raid for {@link VillagerVillageEventKind#ALARM_RAISED}, whether a vanilla raid raised it
 *     rather than threats the residents saw; false for every other kind
 * @param place for {@link VillagerVillageEventKind#FEATURE_ADDED} and
 *     {@link VillagerVillageEventKind#FEATURE_LOST}, the feature with the label it had when first
 *     seen; empty for an alarm
 * @param serverTick server tick when Villagers observed the event
 * @param occurredAt wall-clock time when Villagers observed the event
 * @param name for {@link VillagerVillageEventKind#NAMED} (since 2.14), the name now stored, empty
 *     after a clear; empty for every other kind
 * @param visit for {@link VillagerVillageEventKind#VISITOR_ARRIVED} and
 *     {@link VillagerVillageEventKind#VISITOR_LEFT} (since 2.15), the trader's trip; empty for
 *     every other kind
 * @param kill for {@link VillagerVillageEventKind#HOSTILE_KILLED} (since 3.10), who killed what and where; empty for every
 *     other kind
 * @param villageMembers exact at-event recorded actor/character members, UNKNOWN when absent;
 *     present empty means certified no members, never reconstructed from a later roster
 * @param killerProfile exact at-event killer profile, UNKNOWN when absent; present only for a
 *     matching hostile kill, never substituted from the current occupant of an actor slot
 */
public record VillagerVillageEvent(
    long sequence,
    UUID sourceId,
    UUID eventId,
    UUID worldId,
    VillagerVillageEventKind kind,
    String villageKey,
    boolean raid,
    Optional<VillagerVillagePlace> place,
    long serverTick,
    Instant occurredAt,
    Optional<String> name,
    Optional<VillagerVisit> visit,
    Optional<VillagerKill> kill,
    Optional<List<VillagerEventWitness>> villageMembers,
    Optional<VillagerResidentProfile> killerProfile
) {
    /** Validates the components. */
    public VillagerVillageEvent {
        if (sequence < 1L) {
            throw new IllegalArgumentException("Event sequence must be positive.");
        }
        Objects.requireNonNull(sourceId,"sourceId");Objects.requireNonNull(eventId,"eventId");Objects.requireNonNull(worldId,"worldId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(villageKey, "villageKey");
        if(!villageKey.startsWith(worldId+":")){throw new IllegalArgumentException("Village key must match its exact world.");}
        Objects.requireNonNull(occurredAt, "occurredAt");
        if (raid && kind != VillagerVillageEventKind.ALARM_RAISED) {
            throw new IllegalArgumentException("Only a raised alarm names a raid.");
        }
        place = place == null ? Optional.empty() : place;
        final boolean feature = kind == VillagerVillageEventKind.FEATURE_ADDED || kind == VillagerVillageEventKind.FEATURE_LOST;
        if (feature != place.isPresent()) {
            throw new IllegalArgumentException("Exactly a feature event carries its place.");
        }
        name = name == null ? Optional.empty() : name;
        if (name.isPresent() && kind != VillagerVillageEventKind.NAMED) {
            throw new IllegalArgumentException("Only a naming carries a name.");
        }
        visit = visit == null ? Optional.empty() : visit;
        final boolean visitor = kind == VillagerVillageEventKind.VISITOR_ARRIVED || kind == VillagerVillageEventKind.VISITOR_LEFT;
        if (visitor != visit.isPresent()) {
            throw new IllegalArgumentException("Exactly a visitor event carries its visit.");
        }
        kill = kill == null ? Optional.empty() : kill;
        if ((kind == VillagerVillageEventKind.HOSTILE_KILLED) != kill.isPresent()) {
            throw new IllegalArgumentException("Exactly a kill event carries its kill.");
        }
        villageMembers=villageMembers==null ? Optional.empty() : villageMembers.map(List::copyOf);
        if(villageMembers.filter(members->members.size()>VillagerEventService.MAX_EVENT_MEMBERS
            || members.stream().map(VillagerEventWitness::characterId).distinct().count()!=members.size()).isPresent()) {
            throw new IllegalArgumentException("Historical members must be bounded and unique by character.");
        }
        killerProfile=killerProfile==null ? Optional.empty() : killerProfile;
        if(killerProfile.isPresent() && (kill.isEmpty() || !killerProfile.orElseThrow().identityId().equals(kill.orElseThrow().identityId())
            || !killerProfile.orElseThrow().villageKey().equals(villageKey))) {
            throw new IllegalArgumentException("A historical killer profile must match this exact kill character and village.");
        }
        if(place.filter(value->!value.position().worldId().equals(worldId)).isPresent()
            || kill.filter(value->!value.worldId().equals(worldId)).isPresent()) {
            throw new IllegalArgumentException("Village event facts must match the event world.");
        }
    }

    /** @return this confirmed village publication's cursor */
    public VillagerEventCursor cursor() { return new VillagerEventCursor(this.sourceId,this.sequence); }
}
