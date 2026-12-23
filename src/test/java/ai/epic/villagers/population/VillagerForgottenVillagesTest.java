package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.storage.VillagerVillageForget;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests {@link VillagerForgottenVillages}: a forget needs the exact key and the previewed
 * fingerprint, removes the village's residents from the roster and Core and retires its
 * replacement debt, bars its beds and the beds that would join them from population fill, leaves
 * a neighbouring village alone, removes an actor that appears there later, and is undone only as
 * a bar by a restore. A resident its relocator sends to another village is not removed and keeps what it
 * owes players across the start-time purge. Everyone the forget takes is named beforehand with where it goes or why
 * it is removed, a dead one and a guest whose place no village keeps yet included, and fares so; beds that cannot be
 * saved change nothing, and once they are saved the forget is carried out.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerForgottenVillagesTest {
    private static final String VILLAGE = "village-a";
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Map<String, String> kept = new HashMap<>();
    private final List<String> removedNames = new ArrayList<>();
    private VillagerResidentRoster roster;
    private VillagerReplacementCoordinator replacements;

    private VillageBedOwnerKey bed(final int x, final int z) {
        return new VillageBedOwnerKey(this.world.worldId(), x, 64, z, "farmer", "female");
    }

    private VillageBedOwnerKey resident(final VillagerDatabase database, final int x, final int z, final String name, final String village)
        throws IOException {
        final VillageBedOwnerKey owner = this.bed(x, z);
        this.core.actors.register(VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(), null, false, UUID.randomUUID()));
        this.roster.put(new VillagerResident(owner, UUID.randomUUID(), name, VillagerScheduleKind.STANDARD, 0L));
        this.keep(database, owner, village);
        return owner;
    }

    private void keep(final VillagerDatabase database, final VillageBedOwnerKey owner, final String village) throws IOException {
        this.kept.put(owner.bedSlotKey(), village);
        database.write(c -> {
            try (var insert = c.prepareStatement("INSERT INTO village_keys VALUES(?,?)")) {
                insert.setString(1, owner.bedSlotKey());
                insert.setString(2, village);
                insert.executeUpdate();
            }
        });
    }

    private VillagerForgottenVillages forgotten(final VillagerDatabase database, final Map<String, VillagerReplacementDebt> debts)
        throws IOException {
        if (this.roster == null) {
            this.roster(database);
        }
        this.replacements = new VillagerReplacementCoordinator(
            Logger.getLogger("test"), this.core.actors, this.roster, new VillagerResidentDirectory(),
            new VillagerReplacementDebtStore(database),
            new VillagerResidentProvisioner(this.core.mannequins, this.core.actors, VillagerResidentPresentation.withoutSkins()),
            new VillagerIdentityNameCatalog(), id -> this.world.world(), () -> 1L, VillagerResidentObserver.NONE,
            new VillagerPlayerBedClaims(List::of, () -> 0L), this.core.survey, this.core.perception, debts);
        return new VillagerForgottenVillages(new VillagerVillageForget(database), slot -> Optional.ofNullable(this.kept.get(slot)),
            this.core.actors, this.roster, this.replacements, () -> Instant.EPOCH, Logger.getLogger("test"));
    }

    private void roster(final VillagerDatabase database) throws IOException {
        this.roster = VillagerResidentRoster.load(database);
        this.roster.attach(new VillagerResidentObserver() {
            @Override public void residentRecorded(final VillagerResident recorded) { }
            @Override public void residentDied(final VillagerResident deceased, final String cause) { }
            @Override public void residentReplaced(final VillagerResident previous, final VillagerResident replacement) { }
            @Override public void residentRemoved(final VillagerResident resident) {
                VillagerForgottenVillagesTest.this.removedNames.add(resident.identityName());
            }
        });
    }

    /** Sends the residents of these names to village-b, each to a place of its own from x=900 on, and nobody else. */
    private VillagerForgottenVillages.Relocator sending(final String... names) {
        final List<String> sent = List.of(names);
        return new VillagerForgottenVillages.Relocator() {
            @Override public VillagerForgetOutcome.Fate fate(final VillagerResident resident, final String fromVillage) {
                return sent.contains(resident.identityName()) ? VillagerForgetOutcome.Fate.goes(resident, "village-b")
                    : VillagerForgetOutcome.Fate.removed(resident, "no way out");
            }
            @Override public boolean depart(final VillagerResident resident, final String fromVillage) {
                final VillagerForgottenVillagesTest test = VillagerForgottenVillagesTest.this;
                final VillageBedOwnerKey place = test.bed(900 + sent.indexOf(resident.identityName()), 0);
                try {
                    return test.core.actors.rekey(VillagerOwnership.PLUGIN_KEY, resident.owner().ownerKey(), place.ownerKey()).succeeded()
                        && test.roster.move(resident.bedSlotKey(), place).isPresent();
                } catch (IOException failure) {
                    return false;
                }
            }
        };
    }

    private static void refuseRows(final VillagerDatabase database, final String table) throws IOException {
        database.write(c -> {
            try (var s = c.createStatement()) {
                s.execute("CREATE TRIGGER no_room BEFORE INSERT ON " + table + " BEGIN SELECT RAISE(ABORT, 'no room'); END");
            }
        });
    }

    private static List<String> removedForGood(final VillagerDatabase database) throws IOException {
        return database.read(c -> {
            final List<String> identities = new ArrayList<>();
            try (var s = c.createStatement(); var r = s.executeQuery("SELECT identity_id FROM forgotten_identities ORDER BY identity_id")) {
                while (r.next()) {
                    identities.add(r.getString(1));
                }
            }
            return identities;
        });
    }

    private static String fingerprint(final List<String> preview) {
        final String last = preview.getLast();
        return last.substring(last.lastIndexOf(' ') + 1);
    }

    @Test
    void aForgetNeedsTheExactKeyAndThePreviewedFingerprint(final VillagerDatabase database) throws Exception {
        this.roster(database);
        final VillageBedOwnerKey ada = this.resident(database, 0, 0, "Ada", VILLAGE);
        final VillagerForgottenVillages forgotten = this.forgotten(database, Map.of());
        assertTrue(forgotten.preview("village-missing").getFirst().contains("refused"));
        final List<String> preview = forgotten.preview(VILLAGE);
        assertTrue(preview.getFirst().contains("1 beds would be barred"), preview.getFirst());
        assertTrue(preview.get(1).startsWith("1 residents would be removed: [Ada (nobody can be sent to another village now)]."), preview.get(1));
        assertTrue(forgotten.confirm(VILLAGE, "000000000000").getFirst().contains("refused"));
        assertTrue(this.roster.byOwner(ada).isPresent());
        assertTrue(this.core.actors.removed.isEmpty());
        assertFalse(forgotten.forgotten(ada));
        assertEquals(0, forgotten.sweep(), "nothing is forgotten, so nothing is swept");
        this.resident(database, 4, 0, "Bea", VILLAGE);
        assertTrue(forgotten.confirm(VILLAGE, fingerprint(preview)).getFirst().contains("refused"), "the village gained a resident");
        assertTrue(this.removedNames.isEmpty());
    }

    @Test
    void forgettingRemovesTheVillagesResidentsBodiesAndDebtAndLeavesItsNeighbourAlone(final VillagerDatabase database) throws Exception {
        this.roster(database);
        final VillageBedOwnerKey ada = this.resident(database, 0, 0, "Ada", VILLAGE);
        final VillageBedOwnerKey bea = this.resident(database, 4, 0, "Bea", VILLAGE);
        final VillageBedOwnerKey neighbour = this.resident(database, 40, 0, "Cal", "village-b");
        final VillageBedOwnerKey dead = this.bed(8, 0);
        this.keep(database, dead, VILLAGE);
        final VillagerReplacementDebt debt = new VillagerReplacementDebt(
            UUID.randomUUID(), dead, VillagerScheduleKind.STANDARD, "Dot", "Eve", 0L, 0L, false);
        final VillagerForgottenVillages forgotten = this.forgotten(database, Map.of(debt.bedSlotKey(), debt));

        final List<String> done = forgotten.confirm(VILLAGE, fingerprint(forgotten.preview(VILLAGE)));

        assertTrue(done.getFirst().startsWith("Forgot village village-a: barred 3 beds. 0 residents set out"), done.getFirst());
        assertTrue(done.get(1).startsWith("2 residents were removed: [Ada (nobody can be sent to another village now), Bea (nobody can be sent "
            + "to another village now)]; 0 debts to players dropped."), done.get(1));
        assertTrue(this.roster.byOwner(ada).isEmpty());
        assertTrue(this.roster.byOwner(bea).isEmpty());
        assertEquals(List.of("Ada", "Bea"), this.removedNames, "each removal reaches the roster's observers");
        assertTrue(this.core.actors.removed.containsAll(List.of(ada.actorId(), bea.actorId())));
        assertEquals(0, this.replacements.pendingCount());
        assertTrue(this.roster.byOwner(neighbour).isPresent(), "a bed kept under another village is not forgotten, however near");
        assertFalse(this.core.actors.removed.contains(neighbour.actorId()));
        assertFalse(forgotten.forgotten(neighbour));
        assertEquals(List.of("Forgotten village village-a: 3 beds barred."), forgotten.listing());
        assertEquals(Map.of(VILLAGE, 3), forgotten.barredBeds());
        assertEquals(3, new VillagerVillageForget(database).beds().size(), "the bar is durable");
    }

    @Test
    void aResidentWithAnotherVillageToGoToTravelsAndKeepsItsDebtsWhileOneWithoutIsRemoved(final VillagerDatabase database) throws Exception {
        this.roster(database);
        final VillageBedOwnerKey ada = this.resident(database, 0, 0, "Ada", VILLAGE);
        final VillageBedOwnerKey bea = this.resident(database, 4, 0, "Bea", VILLAGE);
        final UUID adaIdentity = this.roster.byOwner(ada).orElseThrow().identityId();
        final UUID beaIdentity = this.roster.byOwner(bea).orElseThrow().identityId();
        database.write(c -> {
            try (var s = c.createStatement()) {
                s.execute("INSERT INTO obligations VALUES('debt-ada','" + adaIdentity + "','player-a','minecraft:emerald',3,'OWED','','r1','PRICE','',0,0,0,0),"
                    + "('debt-bea','" + beaIdentity + "','player-a','minecraft:emerald',2,'OWED','','r2','PRICE','',0,0,0,0)");
            }
        });
        final VillagerForgottenVillages forgotten = this.forgotten(database, Map.of());
        final VillageBedOwnerKey guestPlace = this.bed(900, 0);
        forgotten.relocator(this.sending("Ada"));
        final List<String> preview = forgotten.preview(VILLAGE);
        assertTrue(preview.getFirst().contains("1 residents would travel the traders' road and live as guests until they have a bed: [Ada to village-b]"), preview.getFirst());

        final List<String> done = forgotten.confirm(VILLAGE, fingerprint(preview));

        assertTrue(done.getFirst().contains("1 residents set out on the traders' road and will live as guests until they have a bed: [Ada to village-b]"), done.getFirst());
        assertTrue(preview.get(1).startsWith("1 residents would be removed: [Bea (no way out)]."), preview.get(1));
        assertTrue(preview.get(1).contains("1 debts of removed residents to players would be dropped"), preview.get(1));
        assertTrue(done.get(1).startsWith("1 residents were removed: [Bea (no way out)]; 1 debts to players dropped"), done.get(1));
        assertEquals(List.of("Bea"), this.removedNames, "the traveller's removal is not published: it was not removed");
        final VillagerResident travelled = this.roster.byOwner(guestPlace).orElseThrow();
        assertEquals(adaIdentity, travelled.identityId());
        assertEquals(ada.actorId(), travelled.actorId(), "the same Core actor, never removed");
        assertFalse(this.core.actors.removed.contains(ada.actorId()));
        assertTrue(this.core.actors.removed.contains(bea.actorId()));
        assertFalse(forgotten.forgotten(guestPlace));
        assertEquals(0, forgotten.sweep(), "nobody is left under a forgotten bed");

        VillagerVillageForget.purge(database);
        final long kept = database.read(c -> {
            try (var s = c.createStatement(); var r = s.executeQuery("SELECT count(*) FROM obligations WHERE id='debt-ada'")) { r.next(); return r.getLong(1); }
        });
        final long dropped = database.read(c -> {
            try (var s = c.createStatement(); var r = s.executeQuery("SELECT count(*) FROM obligations WHERE id='debt-bea'")) { r.next(); return r.getLong(1); }
        });
        assertEquals(1, kept, "what a traveller owes a player goes with it");
        assertEquals(0, dropped, "a removed resident's debt is deleted at the next start");
    }

    @Test
    void everyoneTheForgetTakesIsNamedBeforehandAndFaresSo(final VillagerDatabase database) throws Exception {
        this.roster(database);
        this.resident(database, 0, 0, "Ada", VILLAGE);
        // Dot is dead and stays on the roster until Eve comes; Fay's lost body is back, with her debt still standing.
        final VillageBedOwnerKey dot = this.resident(database, 4, 0, "Dot", VILLAGE);
        final VillageBedOwnerKey fay = this.resident(database, 8, 0, "Fay", VILLAGE);
        final VillagerReplacementDebt eve = new VillagerReplacementDebt(
            UUID.randomUUID(), dot, VillagerScheduleKind.STANDARD, "Dot", "Eve", 0L, 0L, false);
        final UUID fayIdentity = this.roster.byOwner(fay).orElseThrow().identityId();
        final VillagerReplacementDebt back = new VillagerReplacementDebt(
            fayIdentity, fay, VillagerScheduleKind.STANDARD, "Fay", "Fay", 0L, 0L, false);
        final VillagerForgottenVillages forgotten = this.forgotten(database, Map.of(eve.bedSlotKey(), eve, back.bedSlotKey(), back));
        forgotten.relocator(this.sending("Ada", "Dot", "Fay"));
        final String dotIdentity = this.roster.byOwner(dot).orElseThrow().identityId().toString();

        final VillagerForgetOutcome expected = forgotten.outcome(VILLAGE).orElseThrow();

        assertEquals(List.of("Ada", "Fay"), expected.travelling().stream().map(fate -> fate.resident().identityName()).toList());
        assertEquals(List.of("Dot is dead"), expected.removed().stream().map(fate -> fate.resident().identityName() + " is " + fate.reason()).toList());
        assertEquals(List.of(eve), expected.replacements(), "Fay is herself, so nobody replaces her");
        final List<String> lost = Stream.of(dotIdentity, eve.replacementId().toString()).sorted().toList();
        assertEquals(lost, expected.lost());

        assertEquals(expected, forgotten.forget(VILLAGE, expected.scope().fingerprint()), "as it was said beforehand");

        assertEquals(lost, removedForGood(database), "Fay's saved rows stay, since she left as herself");
        assertEquals(List.of("Dot"), this.removedNames);
        assertEquals(0, this.replacements.pendingCount());
        assertEquals(List.of("Ada", "Fay"), this.roster.all().stream().map(VillagerResident::identityName).toList());
        assertTrue(forgotten.outcome(VILLAGE).orElseThrow().scope().identities().isEmpty(), "nobody is left there");
    }

    @Test
    void aGuestWhosePlaceNoVillageKeepsYetIsPartOfTheForget(final VillagerDatabase database) throws Exception {
        this.roster(database);
        this.resident(database, 0, 0, "Ada", VILLAGE);
        this.resident(database, 40, 0, "Cal", "village-b");
        final VillagerForgottenVillages forgotten = this.forgotten(database, Map.of());
        final List<String> beforeTheGuest = forgotten.preview(VILLAGE);
        // Gus was sent here a moment ago, and Far stands beyond a village's reach; the next pass will keep both places.
        for (final var guest : List.of(Map.entry("Gus", 10), Map.entry("Far", 200))) {
            final VillageBedOwnerKey place = this.bed(guest.getValue(), 0);
            this.core.actors.register(VillagerCoreApiFixture.snapshot(place.actorId(), place.ownerKey(), null, false, UUID.randomUUID()));
            this.roster.put(new VillagerResident(place, UUID.randomUUID(), guest.getKey(), VillagerScheduleKind.STANDARD, 0L));
        }

        final VillagerForgetOutcome expected = forgotten.outcome(VILLAGE).orElseThrow();

        assertEquals(List.of("Ada", "Gus"), expected.removed().stream().map(fate -> fate.resident().identityName()).toList());
        assertEquals(1, expected.scope().beds().size(), "only a kept bed is barred by itself");
        assertTrue(forgotten.confirm(VILLAGE, fingerprint(beforeTheGuest)).getFirst().contains("refused"), "Gus was not agreed to");
        assertEquals(expected, forgotten.forget(VILLAGE, expected.scope().fingerprint()));
        assertEquals(List.of("Ada", "Gus"), this.removedNames);
        assertEquals(List.of("Far", "Cal"), this.roster.all().stream().map(VillagerResident::identityName).toList());
    }

    @Test
    void bedsThatCannotBeSavedChangeNothing(final VillagerDatabase database) throws Exception {
        this.roster(database);
        final VillageBedOwnerKey ada = this.resident(database, 0, 0, "Ada", VILLAGE);
        final VillagerForgottenVillages forgotten = this.forgotten(database, Map.of());
        final VillagerForgetOutcome expected = forgotten.outcome(VILLAGE).orElseThrow();
        refuseRows(database, "forgotten_beds");

        final List<String> refused = forgotten.confirm(VILLAGE, expected.scope().fingerprint());

        assertTrue(refused.getFirst().startsWith("Village forget refused: ") && refused.getFirst().endsWith(" Nothing has changed."), refused::toString);
        assertFalse(forgotten.forgotten(ada));
        assertEquals(expected, forgotten.outcome(VILLAGE).orElseThrow());
        assertTrue(this.core.actors.removed.isEmpty() && this.removedNames.isEmpty());
        assertTrue(forgotten.outcome("village-missing").isEmpty());
    }

    @Test
    void onceTheBedsAreSavedTheForgetIsCarriedOut(final VillagerDatabase database) throws Exception {
        this.roster(database);
        final VillageBedOwnerKey ada = this.resident(database, 0, 0, "Ada", VILLAGE);
        final VillagerForgottenVillages forgotten = this.forgotten(database, Map.of());
        final VillagerForgetOutcome expected = forgotten.outcome(VILLAGE).orElseThrow();
        refuseRows(database, "forgotten_identities");

        assertEquals(expected, forgotten.forget(VILLAGE, expected.scope().fingerprint()));

        assertEquals(List.of("Ada"), this.removedNames, "nobody is left half forgotten; only Ada's saved rows stay");
        assertTrue(forgotten.forgotten(ada));
        assertEquals(List.of(), removedForGood(database));
    }

    @Test
    void aForgottenVillagesBedsAndTheBedsThatWouldJoinThemAreNeverFilledAgain(final VillagerDatabase database) throws Exception {
        this.roster(database);
        final VillageBedOwnerKey ada = this.resident(database, 0, 0, "Ada", VILLAGE);
        final VillagerForgottenVillages forgotten = this.forgotten(database, Map.of());
        forgotten.confirm(VILLAGE, fingerprint(forgotten.preview(VILLAGE)));

        final List<Location> scanned = List.of(this.world.location(0, 64, 0), this.world.location(70, 64, 0), this.world.location(200, 64, 0));
        final List<Location> open = forgotten.without((w, center) -> scanned).find(this.world.world(), this.world.location(0, 64, 0));
        assertEquals(List.of(scanned.get(2)), open, "its own bed and an unrecorded bed within a village's reach are barred");
        assertFalse(forgotten.forgotten(UUID.randomUUID(), 0, 64, 0), "another world is another place");

        // A body that appears on a barred bed later, as from a spawn already under way, is removed at the next sweep.
        final VillageBedOwnerKey late = this.bed(10, 10);
        this.core.actors.register(VillagerCoreApiFixture.snapshot(late.actorId(), late.ownerKey(), null, false, UUID.randomUUID()));
        assertEquals(1, forgotten.sweep());
        assertTrue(this.core.actors.removed.contains(late.actorId()));

        assertTrue(forgotten.restore(VILLAGE).getFirst().contains("lifted"));
        assertFalse(forgotten.forgotten(ada));
        assertTrue(this.roster.byOwner(ada).isEmpty(), "a restore brings nobody back");
        assertEquals(List.of("No village is forgotten."), forgotten.listing());
        assertTrue(forgotten.barredBeds().isEmpty());
    }
}
