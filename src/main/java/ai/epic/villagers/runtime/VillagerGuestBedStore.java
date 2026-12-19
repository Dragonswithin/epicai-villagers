package ai.epic.villagers.runtime;

import ai.epic.core.api.world.BlockSide;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Actual native guest-bed custody/placement intents. This table is never a home or population reservation. */
final class VillagerGuestBedStore {
    record Place(UUID identity, UUID world, VillagerGuestBedFloors.Site site, Optional<UUID> request, boolean committed) { }
    private final VillagerDatabase database;
    VillagerGuestBedStore(final VillagerDatabase database) { this.database = database; }

    List<Place> load() throws IOException {
        return this.database.read(connection -> {
            final List<Place> places = new ArrayList<>();
            try (var query = connection.prepareStatement("SELECT identity_id,world_id,x,y,z,facing,request_id,committed FROM guest_beds");
                var row = query.executeQuery()) {
                while (row.next()) {
                    places.add(new Place(UUID.fromString(row.getString(1)), UUID.fromString(row.getString(2)),
                        new VillagerGuestBedFloors.Site(new VillagerGuestBedFloors.Cell(row.getInt(3),row.getInt(4),row.getInt(5)),
                            BlockSide.valueOf(row.getString(6))), row.getString(7).isEmpty() ? Optional.empty() : Optional.of(UUID.fromString(row.getString(7))), row.getInt(8) != 0));
                }
            }
            return List.copyOf(places);
        });
    }

    void save(final Place place) throws IOException {
        this.database.write(connection -> {
            try (var insert = connection.prepareStatement("INSERT INTO guest_beds(identity_id,world_id,x,y,z,facing,request_id,committed)"
                + " VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(identity_id) DO UPDATE SET world_id=excluded.world_id,x=excluded.x,y=excluded.y,"
                + "z=excluded.z,facing=excluded.facing,request_id=excluded.request_id,committed=excluded.committed")) {
                insert.setString(1,place.identity().toString()); insert.setString(2,place.world().toString());
                insert.setInt(3,place.site().foot().x()); insert.setInt(4,place.site().foot().y()); insert.setInt(5,place.site().foot().z());
                insert.setString(6,place.site().facing().name()); insert.setString(7,place.request().map(UUID::toString).orElse(""));
                insert.setInt(8,place.committed() ? 1 : 0); insert.executeUpdate();
            }
        });
    }

    void remove(final UUID identity) throws IOException {
        this.database.write(connection -> {
            try (var delete = connection.prepareStatement("DELETE FROM guest_beds WHERE identity_id=?")) {
                delete.setString(1,identity.toString()); delete.executeUpdate();
            }
        });
    }
}
