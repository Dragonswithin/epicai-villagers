package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/** Durable character-owned container reservations. These are ownership facts, never item balances. */
final class VillagerPersonalStorageClaims {
    static final ItemKey CHEST = new ItemKey("minecraft:chest");
    enum State { PLACING, OWNED, RETIRED, REVIEW }

    record Claim(UUID identity, ActorId actor, UUID body, UUID world, String worldKey,
                 int bedX, int bedY, int bedZ, int x, int y, int z, UUID placement, State state) {
        WorldPosition position() { return new WorldPosition(world, worldKey, x + 0.5, y, z + 0.5, 0, 0); }
        Claim withState(State next) {
            return new Claim(identity, actor, body, world, worldKey, bedX, bedY, bedZ, x, y, z, placement, next);
        }
        boolean belongsTo(VillagerResidentView view) {
            return belongsTo(view.resident());
        }
        boolean belongsTo(ai.epic.villagers.population.VillagerResident resident) {
            var owner = resident.owner();
            return identity.equals(resident.identityId()) && actor.equals(resident.actorId())
                && world.equals(owner.worldUuid()) && bedX == owner.bedX() && bedY == owner.bedY() && bedZ == owner.bedZ();
        }
    }

    private final VillagerDatabase database;
    private final Logger logger;
    private final Map<UUID, Claim> claims = new LinkedHashMap<>();
    private boolean readable;

    VillagerPersonalStorageClaims(VillagerDatabase database, Logger logger) {
        this.database = database;
        this.logger = logger;
        try {
            database.read(connection -> {
                try (var query = connection.prepareStatement("SELECT * FROM personal_storage"); var row = query.executeQuery()) {
                    while (row.next()) {
                        var claim = new Claim(UUID.fromString(row.getString("identity_id")),
                            new ActorId(UUID.fromString(row.getString("actor_id"))), UUID.fromString(row.getString("body_id")),
                            UUID.fromString(row.getString("world_id")), row.getString("world_key"),
                            row.getInt("bed_x"), row.getInt("bed_y"), row.getInt("bed_z"),
                            row.getInt("x"), row.getInt("y"), row.getInt("z"), UUID.fromString(row.getString("placement_id")),
                            State.valueOf(row.getString("state")));
                        claims.put(claim.placement(), claim);
                    }
                }
                return null;
            });
            readable = true;
        } catch (IOException | IllegalArgumentException failure) {
            logger.warning("Personal storage ownership is unavailable; no communal container is admitted: " + failure.getMessage());
        }
    }

    boolean readable() { return readable; }
    List<Claim> all() { return List.copyOf(claims.values()); }
    Optional<Claim> forResident(VillagerResidentView view) {
        return forResident(view.resident());
    }
    Optional<Claim> forResident(ai.epic.villagers.population.VillagerResident resident) {
        return readable ? claims.values().stream().filter(claim -> claim.state() != State.RETIRED && claim.belongsTo(resident)).findFirst() : Optional.empty();
    }

    /** Includes placement reservations and dead characters' chests; no replacement inherits their possessions. */
    boolean communal(UUID world, int x, int y, int z) {
        if (!readable) return false;
        return claims.values().stream().noneMatch(claim -> claim.world().equals(world) && claim.y() == y
            && Math.abs((long) claim.x() - x) + Math.abs((long) claim.z() - z) <= 1);
    }

    boolean reserve(VillagerResidentView view, int x, int y, int z, UUID request) {
        if (!readable || forResident(view).isPresent() || !communal(view.world().getUID(), x, y, z)) return false;
        var owner = view.resident().owner();
        return write(new Claim(view.resident().identityId(), view.actorId(), UUID.fromString(view.snapshot().providerKey().value()),
            view.world().getUID(), view.world().getKey().toString(), owner.bedX(), owner.bedY(), owner.bedZ(), x, y, z, request, State.PLACING));
    }

    /** A block merely looking like a chest is insufficient evidence of our placement. */
    boolean confirm(Claim original, WorldActionReceipt receipt) {
        if (!readable || !original.equals(claims.get(original.placement())) || original.state() != State.PLACING
            || !receipt.requestId().value().equals(original.placement()) || !receipt.actorId().equals(original.actor())
            || receipt.kind() != WorldActionKind.PLACE_BLOCK || !sameCell(original, receipt.target())
            || !receipt.beforeBlockKey().equals("minecraft:air") || !receipt.afterBlockKey().equals(CHEST.value())
            || !receipt.inventoryDelta().equals(Map.of(CHEST, -1))) return false;
        return write(original.withState(State.OWNED));
    }

    boolean retire(Claim original) { return change(original, State.RETIRED); }
    boolean review(Claim original) { return change(original, State.REVIEW); }

    /** Only the caller's proven pre-submit failure may release a reservation. No physical action was requested. */
    boolean abandonUnsubmitted(Claim original) {
        if (!readable || original.state() != State.PLACING || !original.equals(claims.get(original.placement()))) return false;
        try {
            database.write(connection -> {
                try (var delete = connection.prepareStatement("DELETE FROM personal_storage WHERE placement_id=? AND state='PLACING'")) {
                    delete.setString(1, original.placement().toString());
                    if (delete.executeUpdate() != 1) throw new IOException("The unsubmitted home reservation changed");
                }
            });
            claims.remove(original.placement());
            return true;
        } catch (IOException failure) {
            logger.warning("The unsubmitted personal storage reservation remains protected: " + failure.getMessage());
            return false;
        }
    }

    private boolean change(Claim original, State next) {
        return readable && original.equals(claims.get(original.placement())) && write(original.withState(next));
    }

    private static boolean sameCell(Claim claim, WorldPosition at) {
        return claim.world().equals(at.worldId()) && claim.worldKey().equals(at.worldKey())
            && claim.x() == (int) Math.floor(at.x()) && claim.y() == (int) Math.floor(at.y()) && claim.z() == (int) Math.floor(at.z());
    }

    private boolean write(Claim claim) {
        try {
            database.write(connection -> {
                try (var insert = connection.prepareStatement("INSERT INTO personal_storage"
                    + "(identity_id,actor_id,body_id,world_id,world_key,bed_x,bed_y,bed_z,x,y,z,placement_id,state)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(placement_id) DO UPDATE SET state=excluded.state")) {
                    insert.setString(1, claim.identity().toString()); insert.setString(2, claim.actor().value().toString());
                    insert.setString(3, claim.body().toString()); insert.setString(4, claim.world().toString());
                    insert.setString(5, claim.worldKey()); insert.setInt(6, claim.bedX()); insert.setInt(7, claim.bedY());
                    insert.setInt(8, claim.bedZ()); insert.setInt(9, claim.x()); insert.setInt(10, claim.y()); insert.setInt(11, claim.z());
                    insert.setString(12, claim.placement().toString()); insert.setString(13, claim.state().name()); insert.executeUpdate();
                }
            });
            claims.put(claim.placement(), claim);
            return true;
        } catch (IOException failure) {
            // A failed write leaves both the reservation and the original physical outcome unmodified.
            logger.warning("Personal storage ownership was not written: " + failure.getMessage());
            return false;
        }
    }
}
