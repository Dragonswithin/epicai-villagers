package ai.epic.villagers.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.PluginKey;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageEvent;
import ai.epic.villagers.api.VillagerVillageEventKind;
import ai.epic.villagers.api.VillagerVillageService;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.population.VillagerVillageNameStore;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link DefaultVillagerVillageService} and {@link VillagerVillageNameStore}: only
 * EpicAI-Minds names a village, only one recorded residents live in, with 1 to 32 characters of
 * plain text; a name is trimmed, replaced, cleared, published as a later-tick {@code NAMED} village event and
 * kept across a new store; a village whose last resident leaves the roster loses its name, as does a
 * row of an unknown village at load; and a description needs the runtime.
 */
@ExtendWith(VillagerTestDatabase.class)
final class DefaultVillagerVillageServiceTest {
    private static final UUID WORLD_ID = UUID.fromString("0e4ff701-773a-4173-b058-27450b470b60");
    private static final PluginKey MINDS = VillagerVillageService.HOLDER;

    @Test
    void visitReadsNeedTheRuntimeAndAVisitorEventCarriesItsVisit(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        roster.put(this.resident(4, "merchant", "Opal"));
        final VillagerResidentProfiles profiles = new VillagerResidentProfiles(roster);
        final String village = profiles.all().getFirst().villageKey();
        final VillagerResidentEventPublisher events = new VillagerResidentEventPublisher(profiles, () -> 7L, Instant::now, Logger.getLogger("test"), database, ()->true);
        final List<VillagerVillageEvent> heard = new ArrayList<>();
        events.subscribeVillages(heard::add);
        final DefaultVillagerVillageService service = new DefaultVillagerVillageService(
            VillagerVillageNameStore.none(), profiles, Optional::empty, events::named, Optional::empty, () -> true, Logger.getLogger("test"));
        assertEquals("villagers_runtime_not_started", service.visitors(village).code());
        assertEquals("village_not_found", service.visitors("no-such-village").code());
        assertEquals("village_required", service.visitors(" ").code());
        assertEquals("identity_required", service.visit(null).code());
        assertEquals("villagers_runtime_not_started", service.visit(java.util.UUID.randomUUID()).code());

        final ai.epic.villagers.api.VillagerVisit visit = new ai.epic.villagers.api.VillagerVisit(
            ai.epic.villagers.api.VillagerVisitId.random(),
            new ai.epic.villagers.api.VillagerEncounterParty(ai.epic.core.api.actor.ActorId.random(), java.util.UUID.randomUUID()),
            "village-far", village, ai.epic.villagers.api.VillagerVisitState.VISITING, List.of(), List.of(), 1L, Optional.of(5L),
            Optional.empty(), Optional.empty());
        events.visitor(village, visit, true);
        events.visitor(village, visit, false);
        VillagePublicationTicks.until(events, () -> heard.size() == 2);
        assertEquals(List.of(ai.epic.villagers.api.VillagerVillageEventKind.VISITOR_ARRIVED,
            ai.epic.villagers.api.VillagerVillageEventKind.VISITOR_LEFT), heard.stream().map(VillagerVillageEvent::kind).toList());
        assertEquals(Optional.of(visit), heard.getFirst().visit());
        assertEquals(village, heard.getFirst().villageKey());
        events.close();
    }

    @Test
    void namesAVillageForMindsWithinItsLimitsAndPublishesIt(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        roster.put(this.resident(4, "baker", "Opal"));
        final VillagerResidentProfiles profiles = new VillagerResidentProfiles(roster);
        final String village = profiles.all().getFirst().villageKey();
        final VillagerResidentEventPublisher events = new VillagerResidentEventPublisher(profiles, () -> 7L, Instant::now, Logger.getLogger("test"), database, ()->true);
        final List<VillagerVillageEvent> heard = new ArrayList<>();
        events.subscribeVillages(heard::add);
        final VillagerVillageNameStore store = new VillagerVillageNameStore(database);
        store.load(clusters(profiles));
        final DefaultVillagerVillageService service =
            new DefaultVillagerVillageService(store, profiles, Optional::empty, events::named, Optional::empty, () -> true, Logger.getLogger("test"));

        assertEquals(Optional.empty(), service.name(village).value().orElseThrow());
        assertEquals("holder_not_allowed", service.setName(new PluginKey("other-plugin"), village, Optional.of("Hollowmere")).code());
        assertEquals("village_not_found", service.setName(MINDS, "no-such-village", Optional.of("Hollowmere")).code());
        assertEquals("village_required", service.setName(MINDS, " ", Optional.of("Hollowmere")).code());
        assertEquals(ApiOutcome.INVALID, service.setName(MINDS, village, null).outcome());
        for (String bad : List.of("   ", "x".repeat(33), "Hollow\nmere", "Hollow\u0007mere", "Hollow mere")) {
            assertEquals("name_out_of_range", service.setName(MINDS, village, Optional.of(bad)).code(), bad);
        }
        assertTrue(heard.isEmpty(), "a refusal publishes nothing");

        assertEquals(Optional.of("Hollowmere"), service.setName(MINDS, village, Optional.of("  Hollowmere ")).value().orElseThrow());
        assertEquals(Optional.of("x".repeat(32)), service.setName(MINDS, village, Optional.of("x".repeat(32))).value().orElseThrow());
        assertEquals(Optional.of("Hollowmere"), service.setName(MINDS, village, Optional.of("Hollowmere")).value().orElseThrow());
        assertEquals(Optional.of("Hollowmere"), service.setName(MINDS, village, Optional.of("Hollowmere")).value().orElseThrow());
        VillagePublicationTicks.until(events, () -> heard.size() == 3);
        assertEquals(3, heard.size(), "the same name set again changes nothing and is not published");
        assertEquals(VillagerVillageEventKind.NAMED, heard.getLast().kind());
        assertEquals(village, heard.getLast().villageKey());
        assertEquals(Optional.of("Hollowmere"), heard.getLast().name());
        assertEquals(Optional.of("Hollowmere"), service.name(village).value().orElseThrow());

        final VillagerVillageNameStore reloaded = new VillagerVillageNameStore(database);
        reloaded.load(clusters(profiles));
        assertEquals(Optional.of("Hollowmere"), reloaded.name(village), "the name survives a restart");

        assertEquals(Optional.empty(), service.setName(MINDS, village, Optional.empty()).value().orElseThrow());
        VillagePublicationTicks.until(events, () -> heard.size() == 4);
        assertEquals(Optional.empty(), heard.getLast().name());
        final VillagerVillageNameStore cleared = new VillagerVillageNameStore(database);
        cleared.load(clusters(profiles));
        assertEquals(Optional.empty(), cleared.name(village));

        assertEquals("villagers_runtime_not_started", service.description(village).code());
        assertEquals("village_not_found", service.description("no-such-village").code());
        final DefaultVillagerVillageService offThread =
            new DefaultVillagerVillageService(store, profiles, Optional::empty, events::named, Optional::empty, () -> false, Logger.getLogger("test"));
        assertEquals("server_thread_required", offThread.setName(MINDS, village, Optional.of("Hollowmere")).code());
        assertEquals("server_thread_required", offThread.name(village).code());
        assertEquals("server_thread_required", offThread.description(village).code());
        events.close();
    }

    @Test
    void aVillageWithoutARecordedResidentLosesItsName(final VillagerDatabase database) throws Exception {
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillagerResident opal = this.resident(4, "baker", "Opal");
        final VillagerResident far = this.resident(900, "farmer", "Wren");
        roster.put(opal);
        roster.put(far);
        final VillagerResidentProfiles profiles = new VillagerResidentProfiles(roster);
        final String near = profiles.of(opal).villageKey();
        final String away = profiles.of(far).villageKey();
        assertFalse(near.equals(away));
        final VillagerVillageNameStore store = new VillagerVillageNameStore(database);
        store.load(clusters(profiles));
        store.set(near, Optional.of("Hollowmere"), MINDS);
        store.set(away, Optional.of("Farholt"), MINDS);

        assertTrue(store.follow(clusters(profiles)).dropped().isEmpty(), "an unobserved village keeps its name while it has residents");
        roster.remove(far.bedSlotKey());
        assertEquals(List.of(away), store.follow(clusters(profiles)).dropped().stream().map(drop -> drop.villageKey()).toList());
        assertEquals(Optional.empty(), store.name(away));
        assertEquals(Optional.of("Hollowmere"), store.name(near));

        final VillagerVillageNameStore again = new VillagerVillageNameStore(database);
        again.load(clusters(profiles));
        assertEquals(Optional.empty(), again.name(away), "and its row is gone");
        assertEquals(Optional.of("Hollowmere"), again.name(near));
    }

    private static java.util.Map<String, String> clusters(final VillagerResidentProfiles profiles) {
        final java.util.Map<String, String> byBed = new java.util.HashMap<>();
        profiles.all().forEach(profile -> byBed.put(profile.bedSlotKey(), profile.villageKey()));
        return byBed;
    }

    private VillagerResident resident(final int bedX, final String profession, final String name) {
        return new VillagerResident(
            new VillageBedOwnerKey(WORLD_ID, bedX, 64, 0, profession, "female"), UUID.randomUUID(), name, VillagerScheduleKind.STANDARD, 1L
        );
    }
}
