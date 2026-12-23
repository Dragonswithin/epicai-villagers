package ai.epic.villagers.population;

import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Durable registry of every Villagers-owned character, keyed by bed slot.
 *
 * <p>The roster is the only place a resident's name and rhythm are recorded: Core persists the
 * body and its presentation but exposes neither back. Every mutation is written to one row of the
 * {@code residents} table of {@link VillagerDatabase} before the in-memory map changes, so a failed
 * write leaves the previous roster in force. All access happens on the server thread.
 * One {@link VillagerResidentObserver} may be attached after loading; it is told about each
 * recorded, replaced, or removed row after the write succeeds. A resident that changed beds
 * ({@link #move}) keeps its Core actor, whose id its new bed no longer derives; that id is kept in
 * {@code resident_bodies}. A move tells the observer nothing: the character is the same.</p>
 */
public final class VillagerResidentRoster {
    private VillagerResident visitingSeller;

    /** Enrolls the exact seller for ordinary player interactions without founding a settlement.
     * A restarted booth detaches its resident before the scheduler starts. */
    public void putVisitingSeller(VillagerResident seller) throws IOException {
        if (visitingSeller != null || byBedSlot(seller.bedSlotKey()).isPresent())
            throw new IllegalStateException("private seller bed already occupied");
        visitingSeller=seller;
        try { put(seller); }
        catch (IOException | RuntimeException failed) { visitingSeller=null; throw failed; }
    }

    /** Only the original character, actor and bed of this live registration qualify. */
    public boolean visitingSeller(VillagerResident resident) {
        return visitingSeller != null && visitingSeller.owner().equals(resident.owner())
            && visitingSeller.actorId().equals(resident.actorId()) && visitingSeller.identityId().equals(resident.identityId())
            && byOwner(resident.owner()).filter(current -> current.identityId().equals(resident.identityId())
                && current.actorId().equals(resident.actorId())).isPresent();
    }

    private final VillagerDatabase database;
    private final Map<String, VillagerResident> residents;
    private VillagerResidentObserver observer = VillagerResidentObserver.NONE;

    private VillagerResidentRoster(
        final VillagerDatabase database,
        final Map<String, VillagerResident> residents
    ) {
        this.database = java.util.Objects.requireNonNull(database, "database");
        this.residents = new LinkedHashMap<>(residents);
    }

    /**
     * Loads the roster.
     *
     * @param database the open database
     * @return the roster
     * @throws IOException when a row is unreadable
     */
    public static VillagerResidentRoster load(final VillagerDatabase database) throws IOException {
        return new VillagerResidentRoster(database, database.read(connection -> {
            final Map<String, VillagerResident> residents = new LinkedHashMap<>();
            try (Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery("SELECT * FROM residents ORDER BY bed_slot_key")) {
                while (row.next()) {
                    final VillagerResident resident = decode(row);
                    residents.put(resident.bedSlotKey(), resident);
                }
            }
            try (Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery("SELECT bed_slot_key, actor_id FROM resident_bodies")) {
                while (row.next()) {
                    final VillagerResident resident = residents.get(row.getString(1));
                    if (resident != null) {
                        try {
                            residents.put(resident.bedSlotKey(), new VillagerResident(resident.owner(), resident.identityId(),
                                resident.identityName(), resident.scheduleKind(), resident.createdAtMillis(),
                                new ai.epic.core.api.actor.ActorId(java.util.UUID.fromString(row.getString(2)))));
                        } catch (IllegalArgumentException failure) {
                            throw new IOException("Invalid resident body row: " + failure.getMessage(), failure);
                        }
                    }
                }
            }
            return residents;
        }));
    }

    /**
     * Attaches the single observer told about roster transitions.
     *
     * @param observer transition observer
     * @throws IllegalStateException when an observer is already attached
     */
    public void attach(final VillagerResidentObserver observer) {
        java.util.Objects.requireNonNull(observer, "observer");
        if (this.observer != VillagerResidentObserver.NONE) {
            throw new IllegalStateException("A resident observer is already attached.");
        }
        this.observer = observer;
    }

    /** @return residents ordered by bed slot */
    public List<VillagerResident> all() {
        return this.residents.values().stream()
            .sorted(Comparator.comparing(VillagerResident::bedSlotKey))
            .toList();
    }

    /**
     * Finds residents by name, as an operator types it. Two residents may share a name.
     *
     * @param identityName a name, in any case
     * @return the residents so named, ordered by bed slot
     */
    public List<VillagerResident> named(final String identityName) {
        return this.all().stream().filter(resident -> resident.identityName().equalsIgnoreCase(identityName)).toList();
    }

    /** @return the number of recorded residents */
    public int size() {
        return this.residents.size();
    }

    /**
     * Looks up the resident recorded for a bed slot.
     *
     * @param bedSlotKey slot key from {@link VillageBedOwnerKey#bedSlotKey()}
     * @return the resident or empty
     */
    public Optional<VillagerResident> byBedSlot(final String bedSlotKey) {
        return Optional.ofNullable(this.residents.get(bedSlotKey));
    }

    /**
     * Looks up the resident recorded for an owner key with the same profession and gender.
     *
     * @param owner bed-slot owner key
     * @return the resident or empty when the slot is empty or claimed by another owner
     */
    public Optional<VillagerResident> byOwner(final VillageBedOwnerKey owner) {
        return this.byBedSlot(owner.bedSlotKey())
            .filter(resident -> resident.owner().equals(owner));
    }

    /** @return every recorded identity name, trimmed */
    public Set<String> identityNames() {
        final LinkedHashSet<String> names = new LinkedHashSet<>();
        for (VillagerResident resident : this.residents.values()) {
            names.add(resident.identityName());
        }
        return Set.copyOf(names);
    }

    /**
     * Records or replaces the resident for its bed slot. The observer learns of a new row or
     * of a changed character identity; re-recording the same identity is silent.
     *
     * @param resident resident to persist
     * @throws IOException when the row cannot be written; the map is unchanged
     */
    public void put(final VillagerResident resident) throws IOException {
        final VillagerResident previous = this.residents.get(resident.bedSlotKey());
        this.database.write(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "INSERT OR REPLACE INTO residents (bed_slot_key, identity_id, world_id, bed_x, bed_y, bed_z, profession, gender,"
                    + " schedule, identity_name, created_at_millis) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                statement.setString(1, resident.bedSlotKey());
                statement.setString(2, resident.identityId().toString());
                statement.setString(3, resident.owner().worldUuid().toString());
                statement.setInt(4, resident.owner().bedX());
                statement.setInt(5, resident.owner().bedY());
                statement.setInt(6, resident.owner().bedZ());
                statement.setString(7, resident.owner().professionId());
                statement.setString(8, resident.owner().genderId());
                statement.setString(9, resident.scheduleKind().name());
                statement.setString(10, resident.identityName());
                statement.setLong(11, resident.createdAtMillis());
                statement.executeUpdate();
            }
            body(connection, resident);
        });
        this.residents.put(resident.bedSlotKey(), resident);
        if (previous == null) {
            this.observer.residentRecorded(resident);
        } else if (!previous.identityId().equals(resident.identityId())) {
            this.observer.residentReplaced(previous, resident);
        }
    }

    /**
     * Removes the resident recorded for a bed slot.
     *
     * @param bedSlotKey slot key
     * @throws IOException when the row cannot be written; the map is unchanged
     */
    public void remove(final String bedSlotKey) throws IOException {
        final VillagerResident previous = this.residents.get(bedSlotKey);
        if (previous == null) {
            return;
        }
        this.database.write(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("DELETE FROM residents WHERE bed_slot_key = ?")) {
                statement.setString(1, bedSlotKey);
                statement.executeUpdate();
            }
            noBody(connection, bedSlotKey);
        });
        this.residents.remove(bedSlotKey);
        if (visitingSeller != null && visitingSeller.bedSlotKey().equals(bedSlotKey)) visitingSeller=null;
        this.observer.residentRemoved(previous);
    }

    /**
     * Moves a resident to another bed slot, the same character in the same Core actor. The caller has already had
     * Core rekey the actor to the new slot's owner key.
     *
     * @param bedSlotKey the slot it leaves
     * @param bed the free slot it takes
     * @return the resident in its new bed, or empty when the old slot holds nobody or the new one is taken
     * @throws IOException when the rows cannot be written; the roster is unchanged
     */
    public Optional<VillagerResident> move(final String bedSlotKey, final VillageBedOwnerKey bed) throws IOException {
        final VillagerResident previous = this.residents.get(bedSlotKey);
        if (previous == null || this.residents.containsKey(bed.bedSlotKey())) {
            return Optional.empty();
        }
        final VillagerResident moved = previous.inBed(bed);
        this.database.write(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE residents SET bed_slot_key = ?, world_id = ?, bed_x = ?, bed_y = ?, bed_z = ?, profession = ?, gender = ?"
                    + " WHERE bed_slot_key = ?")) {
                statement.setString(1, moved.bedSlotKey());
                statement.setString(2, bed.worldUuid().toString());
                statement.setInt(3, bed.bedX());
                statement.setInt(4, bed.bedY());
                statement.setInt(5, bed.bedZ());
                statement.setString(6, bed.professionId());
                statement.setString(7, bed.genderId());
                statement.setString(8, bedSlotKey);
                if (statement.executeUpdate() != 1) {
                    throw new IOException("The resident's row was not there to move.");
                }
            }
            noBody(connection, bedSlotKey);
            body(connection, moved);
        });
        this.residents.remove(bedSlotKey);
        this.residents.put(moved.bedSlotKey(), moved);
        return Optional.of(moved);
    }

    /**
     * Records the Core actor that now carries a resident, when Core made it a new one under the same owner key, as at
     * an unpark.
     *
     * @param bedSlotKey the resident's slot
     * @param actor the actor Core lists for its owner key
     * @throws IOException when the row cannot be written; the roster is unchanged
     */
    public void body(final String bedSlotKey, final ai.epic.core.api.actor.ActorId actor) throws IOException {
        final VillagerResident previous = this.residents.get(bedSlotKey);
        if (previous == null || previous.actorId().equals(actor)) {
            return;
        }
        final VillagerResident now = new VillagerResident(previous.owner(), previous.identityId(), previous.identityName(),
            previous.scheduleKind(), previous.createdAtMillis(), actor);
        this.database.write(connection -> body(connection, now));
        this.residents.put(bedSlotKey, now);
    }

    private static void body(final java.sql.Connection connection, final VillagerResident resident) throws SQLException {
        noBody(connection, resident.bedSlotKey());
        if (resident.moved()) {
            try (PreparedStatement statement = connection.prepareStatement("INSERT INTO resident_bodies VALUES (?, ?, ?)")) {
                statement.setString(1, resident.bedSlotKey());
                statement.setString(2, resident.actorId().value().toString());
                statement.setString(3, resident.owner().worldUuid().toString());
                statement.executeUpdate();
            }
        }
    }

    private static void noBody(final java.sql.Connection connection, final String bedSlotKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM resident_bodies WHERE bed_slot_key = ?")) {
            statement.setString(1, bedSlotKey);
            statement.executeUpdate();
        }
    }

    private static VillagerResident decode(final ResultSet row) throws SQLException, IOException {
        try {
            return new VillagerResident(
                new VillageBedOwnerKey(
                    UUID.fromString(row.getString("world_id")),
                    row.getInt("bed_x"),
                    row.getInt("bed_y"),
                    row.getInt("bed_z"),
                    row.getString("profession"),
                    row.getString("gender")
                ),
                UUID.fromString(row.getString("identity_id")),
                row.getString("identity_name"),
                VillagerScheduleKind.parse(row.getString("schedule")),
                row.getLong("created_at_millis")
            );
        } catch (IllegalArgumentException failure) {
            throw new IOException("Invalid resident roster row: " + failure.getMessage(), failure);
        }
    }
}
