package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerFoundItem;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Stores original drop addresses and the player's request for release in Villagers SQLite.
 * The protected stack itself stays in Core. Every write that authorizes a physical change
 * finishes durably first. A cold PREPARED row permits only a read of prior native custody.
 */
final class VillagerFoundInbox {
    /** Private journal state, including the interval before physical custody is confirmed. */
    enum Phase { PREPARED, HELD, PENDING_RETURN, RETURNED, DISMISSED }

    /** Original authority tuple and the saved chunk needed for recovery without a live finder. */
    record Row(UUID claim, UUID player, ActorId actor, UUID character, UUID body, UUID world,
               int chunkX, int chunkZ, String name, ItemKey item, int amount, Phase phase) {
        VillagerFoundItem describe() {
            return new VillagerFoundItem(claim, player, actor, character, body, world, name, item, amount,
                VillagerFoundItem.State.valueOf(phase.name()));
        }

        Row phase(Phase next) {
            return new Row(claim, player, actor, character, body, world, chunkX, chunkZ, name, item, amount, next);
        }
    }

    private final VillagerDatabase database;

    VillagerFoundInbox(VillagerDatabase database) { this.database = database; }

    boolean reserve(Row row) throws IOException {
        final boolean[] inserted = { false };
        database.writeDurable(connection -> {
            try (var s = connection.prepareStatement("""
                INSERT INTO found_player_items(entity_id,player_id,actor_id,character_id,body_id,world_id,
                    chunk_x,chunk_z,resident_name,item,amount,state) VALUES(?,?,?,?,?,?,?,?,?,?,?,'PREPARED')
                    ON CONFLICT(entity_id) DO NOTHING""")) {
                s.setString(1,row.claim().toString()); s.setString(2,row.player().toString());
                s.setString(3,row.actor().value().toString()); s.setString(4,row.character().toString());
                s.setString(5,row.body().toString()); s.setString(6,row.world().toString());
                s.setInt(7,row.chunkX()); s.setInt(8,row.chunkZ()); s.setString(9,row.name());
                s.setString(10,row.item().value()); s.setInt(11,row.amount());
                inserted[0] = s.executeUpdate() == 1;
            }
        });
        return inserted[0];
    }

    Row advance(Row row, Phase next) throws IOException {
        database.writeDurable(connection -> {
            try (var s = connection.prepareStatement(
                "UPDATE found_player_items SET state=? WHERE entity_id=? AND player_id=? AND state=?")) {
                s.setString(1,next.name()); s.setString(2,row.claim().toString());
                s.setString(3,row.player().toString()); s.setString(4,row.phase().name());
                if (s.executeUpdate() != 1) throw new IOException("Original found item changed.");
            }
        });
        return row.phase(next);
    }

    Optional<Row> get(UUID player, UUID claim) throws IOException {
        return database.read(connection -> {
            try (var s = connection.prepareStatement("SELECT * FROM found_player_items WHERE player_id=? AND entity_id=?")) {
                s.setString(1,player.toString()); s.setString(2,claim.toString());
                try (var rows = s.executeQuery()) { return rows.next() ? Optional.of(row(rows)) : Optional.empty(); }
            }
        });
    }

    List<Row> pending(UUID player) throws IOException {
        return database.read(connection -> {
            var result = new ArrayList<Row>();
            try (var s = connection.prepareStatement("""
                SELECT * FROM found_player_items WHERE player_id=?
                    AND state IN ('PREPARED','HELD','PENDING_RETURN') ORDER BY rowid""")) {
                s.setString(1,player.toString());
                try (var rows = s.executeQuery()) { while (rows.next()) result.add(row(rows)); }
            }
            return List.copyOf(result);
        });
    }

    private static Row row(ResultSet r) throws SQLException {
        return new Row(UUID.fromString(r.getString("entity_id")), UUID.fromString(r.getString("player_id")),
            new ActorId(UUID.fromString(r.getString("actor_id"))), UUID.fromString(r.getString("character_id")),
            UUID.fromString(r.getString("body_id")), UUID.fromString(r.getString("world_id")), r.getInt("chunk_x"),
            r.getInt("chunk_z"),r.getString("resident_name"),new ItemKey(r.getString("item")),r.getInt("amount"),
            Phase.valueOf(r.getString("state")));
    }
}
