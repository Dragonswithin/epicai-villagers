package ai.epic.villagers.runtime;

import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Original private movements, persisted before Core submission. Counts here are audit facts, never inventories. */
final class VillagerPersonalStorageMoves {
    enum State { OPEN, COMPLETED, REFUSED, REVIEW }
    record Move(UUID id, UUID placement, UUID identity, UUID body, ContainerTransferDirection direction,
                ItemKey item, int amount, State state, int moved) {
        SubmissionKey key() { return new SubmissionKey("home/" + id); }
        ExactContainerTransfer.Request request(VillagerPersonalStorageClaims.Claim claim) {
            if (!claim.identity().equals(identity) || !claim.placement().equals(placement)) throw new IllegalArgumentException("Foreign personal container");
            return new ExactContainerTransfer.Request(VillagerOwnership.PLUGIN_KEY, key(), claim.actor(), claim.position(),
                direction, item, amount, Optional.empty(), Optional.empty())
                .forPlacedStorage(new ai.epic.core.api.world.WorldActionRequestId(placement));
        }
    }
    private final VillagerDatabase database;
    VillagerPersonalStorageMoves(VillagerDatabase database) { this.database = database; }

    List<Move> pending() throws IOException {
        return database.read(connection -> {
            var moves = new ArrayList<Move>();
            try (var query = connection.prepareStatement("SELECT * FROM personal_storage_moves WHERE state='OPEN' OR state='REVIEW'");
                 var row = query.executeQuery()) {
                while (row.next()) moves.add(new Move(UUID.fromString(row.getString("id")),
                    UUID.fromString(row.getString("placement_id")), UUID.fromString(row.getString("identity_id")),
                    UUID.fromString(row.getString("body_id")), ContainerTransferDirection.valueOf(row.getString("direction")),
                    new ItemKey(row.getString("item")), row.getInt("amount"), State.valueOf(row.getString("state")), row.getInt("moved")));
            }
            return List.copyOf(moves);
        });
    }

    void prepare(Move move, UUID world) throws IOException {
        database.write(connection -> {
            try (var insert = connection.prepareStatement("INSERT INTO personal_storage_moves"
                + "(id,placement_id,identity_id,body_id,world_id,direction,item,amount,state,moved) VALUES(?,?,?,?,?,?,?,?,?,0)")) {
                insert.setString(1, move.id().toString()); insert.setString(2, move.placement().toString());
                insert.setString(3, move.identity().toString()); insert.setString(4, move.body().toString());
                insert.setString(5, world.toString()); insert.setString(6, move.direction().name());
                insert.setString(7, move.item().value()); insert.setInt(8, move.amount()); insert.setString(9, State.OPEN.name());
                insert.executeUpdate();
            }
        });
    }

    void settle(Move move, State state, Optional<ExactContainerTransfer.Receipt> receipt,
                VillagerPersonalStorageClaims.Claim claim) throws IOException {
        int moved = 0;
        if (state == State.COMPLETED) {
            var actual = receipt.orElseThrow(() -> new IOException("A completed home transfer requires its original receipt"));
            if (!actual.original().equals(move.request(claim)) || !actual.body().equals(move.body())
                || actual.state() != ExactContainerTransfer.State.COMPLETED) throw new IOException("Home transfer receipt does not match its original");
            moved = actual.sources().stream().mapToInt(ExactContainerTransfer.Source::moved).sum();
        } else if (receipt.isPresent()) throw new IOException("Only completed home movements adopt an actual quantity");
        final int confirmed = moved;
        database.write(connection -> {
            try (var update = connection.prepareStatement("UPDATE personal_storage_moves SET state=?,moved=? WHERE id=? AND state='OPEN'")) {
                update.setString(1, state.name()); update.setInt(2, confirmed); update.setString(3, move.id().toString());
                if (update.executeUpdate() != 1) throw new IOException("Home transfer original is no longer open");
            }
        });
    }
}
