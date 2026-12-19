package ai.epic.villagers.population;

import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Keeps the small set of unresolved village death replacements in the {@code replacement_debts}
 * table of {@link VillagerDatabase}, keyed by bed slot.
 *
 * <p>The set is written whole in one transaction, since it stays small and an unresolved debt must
 * never half-change, and read fail-closed: a row this build cannot read is an {@link IOException}.
 * A row's {@code profession} is the replacement's; a replacement that changes the bed's role (a
 * dead civilian replaced by a guard) also keeps the dead character's {@code deceased_profession},
 * empty otherwise. Server-thread only.</p>
 */
public final class VillagerReplacementDebtStore {
    private final VillagerDatabase database;

    /**
     * Creates the store.
     *
     * @param database the open database
     */
    public VillagerReplacementDebtStore(final VillagerDatabase database) {
        this.database = java.util.Objects.requireNonNull(database, "database");
    }

    /**
     * Loads pending debts keyed by bed slot.
     *
     * @return mutable map, empty when none are kept
     * @throws IOException on an unreadable row
     */
    public Map<String, VillagerReplacementDebt> load() throws IOException {
        return this.database.read(connection -> {
            final Map<String, VillagerReplacementDebt> debts = new LinkedHashMap<>();
            try (Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery("SELECT * FROM replacement_debts ORDER BY bed_slot_key")) {
                while (row.next()) {
                    final VillagerReplacementDebt debt = decode(row);
                    debts.put(debt.bedSlotKey(), debt);
                }
            }
            return debts;
        });
    }

    /**
     * Replaces the kept set.
     *
     * @param debts complete pending set
     * @throws IOException when the rows cannot be written; the earlier set stays
     */
    public void save(final Collection<VillagerReplacementDebt> debts) throws IOException {
        this.database.write(connection -> {
            try (Statement clear = connection.createStatement()) {
                clear.executeUpdate("DELETE FROM replacement_debts");
            }
            for (VillagerReplacementDebt debt : debts) {
                insert(connection, debt);
            }
        });
    }

    private static void insert(final Connection connection, final VillagerReplacementDebt debt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "INSERT INTO replacement_debts (bed_slot_key, replacement_id, world_id, bed_x, bed_y, bed_z, profession, gender,"
                + " schedule, deceased_name, replacement_name, recorded_at_millis, eligible_at_millis, provisioning_started,"
                + " deceased_profession) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, debt.bedSlotKey());
            statement.setString(2, debt.replacementId().toString());
            statement.setString(3, debt.owner().worldUuid().toString());
            statement.setInt(4, debt.owner().bedX());
            statement.setInt(5, debt.owner().bedY());
            statement.setInt(6, debt.owner().bedZ());
            statement.setString(7, debt.owner().professionId());
            statement.setString(8, debt.owner().genderId());
            statement.setString(9, debt.scheduleKind().name());
            statement.setString(10, debt.deceasedName() == null ? "" : debt.deceasedName());
            statement.setString(11, debt.replacementName());
            statement.setLong(12, debt.recordedAtMillis());
            statement.setLong(13, debt.eligibleAtMillis());
            statement.setBoolean(14, debt.provisioningStarted());
            statement.setString(15, debt.deceasedOwner().equals(debt.owner()) ? "" : debt.deceasedOwner().professionId());
            statement.executeUpdate();
        }
    }

    private static VillagerReplacementDebt decode(final ResultSet row) throws SQLException, IOException {
        try {
            final VillageBedOwnerKey owner = new VillageBedOwnerKey(
                UUID.fromString(row.getString("world_id")), row.getInt("bed_x"), row.getInt("bed_y"), row.getInt("bed_z"),
                row.getString("profession"), row.getString("gender")
            );
            final String deceasedProfession = row.getString("deceased_profession");
            return new VillagerReplacementDebt(
                UUID.fromString(row.getString("replacement_id")),
                owner,
                VillagerScheduleKind.parse(row.getString("schedule")),
                row.getString("deceased_name"),
                row.getString("replacement_name"),
                row.getLong("recorded_at_millis"),
                row.getLong("eligible_at_millis"),
                row.getBoolean("provisioning_started"),
                deceasedProfession.isBlank() ? owner : new VillageBedOwnerKey(
                    owner.worldUuid(), owner.bedX(), owner.bedY(), owner.bedZ(), deceasedProfession, owner.genderId()
                )
            );
        } catch (IllegalArgumentException failure) {
            throw new IOException("Invalid replacement-debt row: " + failure.getMessage(), failure);
        }
    }
}
