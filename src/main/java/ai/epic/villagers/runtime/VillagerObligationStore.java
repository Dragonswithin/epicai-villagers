package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The {@code obligations} table of {@link VillagerDatabase}: one row a line of what a character owes a player, or its
 * village's store, for {@link VillagerObligations}, which owns every decision about them. This owner only reads rows,
 * writes a change of several rows in one transaction ({@link #change}), binds a store receipt to its accounting ({@link #changeTransfer}), and takes up once, in one transaction, the
 * tables the ledger replaced ({@code held_goods}, {@code exchange_holds}; no old code kept), dropping
 * them. Server-thread only; its writes are short.
 */
class VillagerObligationStore {
    /** Where a row stands. */
    enum State {
        /** Core is moving the goods from the party to the resident; owed once they moved. */
        PENDING_IN,
        /** The resident carries the goods for the party. */
        OWED,
        /** Core is moving the goods from the resident to the party (a hand-back, a sale, a delivery); closed once they moved. */
        PENDING_OUT
    }

    /** What the goods are, which says what an end forfeits and what a use discharges. */
    enum Purpose {
        /** A craft order's materials. */
        MATERIAL,
        /** What a craft made of the player's materials on the way to the ordered item: the player's share. */
        INTERMEDIATE,
        /** A hire's pay, earned as its time is served. */
        PAY,
        /** What a porter carries for its player. */
        LOAD,
        /** A planting's own seed or sapling. */
        SEED,
        /** A planting's price for a store sapling. */
        PRICE,
        /** A placing's blocks. */
        BLOCKS,
        /** Goods held aside before the ledger, or taken up from it. */
        HELD,
        /** The store's goods a request took from the village's chests. */
        STORE
    }

    /**
     * One line owed.
     *
     * @param id the row
     * @param identityId the character holding the goods
     * @param playerId the player they are owed to, empty for the village's store
     * @param item the item
     * @param amount how many
     * @param state where it stands
     * @param exchange Core's exchange moving it now, for a pending row
     * @param request the request it came with, empty for a row taken up
     * @param purpose what the goods are
     * @param chest for store goods, the chest they came from, as {@code world:x:y:z}
     * @param hireFromMillis for a hire's pay, when its time began (wall clock), 0 until it did
     * @param hireToMillis for a hire's pay, when its time ends (wall clock)
     * @param servedUntilMillis for a hire's pay, the last time its hire was seen running (wall clock)
     * @param endedUnserved for a hire's pay, whether the hire ended before its pay moved, so no time was served
     */
    record Row(
        UUID id, UUID identityId, Optional<UUID> playerId, ItemKey item, int amount, State state, Optional<ExchangeRequestId> exchange,
        Optional<VillagerRequestId> request, Purpose purpose, String chest, long hireFromMillis, long hireToMillis, long servedUntilMillis,
        boolean endedUnserved
    ) {
        /** Validates a row. */
        Row {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(identityId, "identityId");
            Objects.requireNonNull(playerId, "playerId");
            Objects.requireNonNull(item, "item");
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(exchange, "exchange");
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(purpose, "purpose");
            Objects.requireNonNull(chest, "chest");
            if (amount < 1) {
                throw new IllegalArgumentException("An obligation owes at least one.");
            }
        }

        Row withState(final State next, final Optional<ExchangeRequestId> by) {
            return new Row(this.id, this.identityId, this.playerId, this.item, this.amount, next, by, this.request, this.purpose, this.chest,
                this.hireFromMillis, this.hireToMillis, this.servedUntilMillis, this.endedUnserved);
        }

        Row withAmount(final int next) {
            return new Row(this.id, this.identityId, this.playerId, this.item, next, this.state, this.exchange, this.request, this.purpose,
                this.chest, this.hireFromMillis, this.hireToMillis, this.servedUntilMillis, this.endedUnserved);
        }

        Row withHire(final long from, final long to, final long servedUntil, final boolean unserved) {
            return new Row(this.id, this.identityId, this.playerId, this.item, this.amount, this.state, this.exchange, this.request,
                this.purpose, this.chest, from, to, servedUntil, unserved);
        }
    }

    /** One step of a change: a row written as it now stands, or deleted. */
    record Step(Row row, boolean delete) {
    }

    /** Exact craft receipt usage, committed in the same transaction as material/output debt changes. */
    record CraftUse(UUID craft,UUID world,UUID identity,VillagerRequestId request,String evidence) { }

    /** A confirmed original Core store movement and its exact debt and source attribution. */
    record StoreMove(UUID transfer, UUID world, UUID identity, UUID actor, String chest, ItemKey item,
                     ContainerTransferDirection direction, int moved, Optional<VillagerRequestId> request) {
        StoreMove {
            if (moved <= 0) { throw new IllegalArgumentException("A positive confirmed transfer is required."); }
        }
    }

    /** The in-memory variant is used only by the nonpersistent runtime fixtures. */
    private final java.util.Map<UUID, StoreMove> memoryTransfers = new java.util.HashMap<>();
    private final VillagerDatabase database;

    /** @param database the open database, or null to keep nothing on disk */
    VillagerObligationStore(final VillagerDatabase database) {
        this.database = database;
    }

    /** Commits the original movement and its debt update together, rejecting any changed attribution. */
    boolean changeTransfer(StoreMove move, List<Step> steps) throws IOException {
        if (database == null) {
            var prior = memoryTransfers.get(move.transfer());
            if (prior != null) {
                if (!prior.equals(move)) { throw new IOException("Store transfer conflicts with its original attribution."); }
                return false;
            }
            change(steps);
            memoryTransfers.put(move.transfer(), move);
            return true;
        }
        boolean[] recorded = {false};
        database.writeDurable(connection -> {
            try (var lookup = connection.prepareStatement("SELECT world_id,identity_id,actor_id,chest,item,direction,moved,request_id "
                    + "FROM store_transfer_accounts WHERE transfer_id=?")) {
                lookup.setString(1, move.transfer().toString());
                try (var row = lookup.executeQuery()) {
                    if (row.next()) {
                        if (!row.getString(1).equals(move.world().toString()) || !row.getString(2).equals(move.identity().toString())
                            || !row.getString(3).equals(move.actor().toString()) || !row.getString(4).equals(move.chest())
                            || !row.getString(5).equals(move.item().value()) || !row.getString(6).equals(move.direction().name())
                            || row.getInt(7) != move.moved() || !row.getString(8).equals(move.request().map(r -> r.value().toString()).orElse(""))) {
                            throw new IOException("Store transfer conflicts with its original attribution.");
                        }
                        return;
                    }
                }
            }
            change(steps);
            try (var insert = connection.prepareStatement("INSERT INTO store_transfer_accounts "
                    + "(transfer_id,world_id,identity_id,actor_id,chest,item,direction,moved,request_id) VALUES(?,?,?,?,?,?,?,?,?)")) {
                insert.setString(1, move.transfer().toString()); insert.setString(2, move.world().toString());
                insert.setString(3, move.identity().toString()); insert.setString(4, move.actor().toString());
                insert.setString(5, move.chest()); insert.setString(6, move.item().value()); insert.setString(7, move.direction().name());
                insert.setInt(8, move.moved()); insert.setString(9, move.request().map(r -> r.value().toString()).orElse(""));
                insert.executeUpdate();
            }
            recorded[0] = true;
        });
        return recorded[0];
    }

    /** Restores committed rows after a reply was lost, without applying the same movement again. */
    Optional<List<Row>> committedRows(UUID character) throws IOException {
        if (database == null) { return Optional.empty(); }
        return Optional.of(loadRows(Optional.of(character)));
    }

    List<CraftUse> loadCraftUses() throws IOException {
        if(this.database==null) { return List.of(); }
        return this.database.read(connection->{
            final List<CraftUse> uses=new ArrayList<>();
            try(var query=connection.prepareStatement("SELECT craft_id,world_id,identity_id,request_id,evidence FROM craft_uses");var row=query.executeQuery()) {
                while(row.next()) { uses.add(new CraftUse(UUID.fromString(row.getString(1)),UUID.fromString(row.getString(2)),
                    UUID.fromString(row.getString(3)),new VillagerRequestId(UUID.fromString(row.getString(4))),row.getString(5))); }
            }
            return List.copyOf(uses);
        });
    }

    /** False means the same exact receipt was already used; a conflicting association never changes debt. */
    boolean changeCraft(final List<Step> steps,final CraftUse use) throws IOException {
        if(this.database==null) { return true; }
        final boolean[] changed={false};
        this.database.writeDurable(connection->{
            try(var query=connection.prepareStatement("SELECT world_id,identity_id,request_id FROM craft_uses WHERE craft_id=?")) {
                query.setString(1,use.craft().toString());
                try(var row=query.executeQuery()) {
                    if(row.next()) {
                        if(!row.getString(1).equals(use.world().toString()) || !row.getString(2).equals(use.identity().toString())
                            || !row.getString(3).equals(use.request().value().toString())) { throw new IOException("Craft receipt already belongs to another task/character/world."); }
                        return;
                    }
                }
            }
            this.change(steps);
            try(var insert=connection.prepareStatement("INSERT INTO craft_uses(craft_id,world_id,identity_id,request_id,evidence) VALUES(?,?,?,?,?)")) {
                insert.setString(1,use.craft().toString());insert.setString(2,use.world().toString());insert.setString(3,use.identity().toString());
                insert.setString(4,use.request().value().toString());insert.setString(5,use.evidence());insert.executeUpdate();
            }
            changed[0]=true;
        });
        return changed[0];
    }

    /** @return every row kept, and those taken up from the tables the ledger replaced */
    List<Row> load() throws IOException {
        if (this.database == null) {
            return List.of();
        }
        this.takeUp();
        return loadRows(Optional.empty());
    }

    private List<Row> loadRows(Optional<UUID> character) throws IOException {
        return this.database.read(connection -> {
            final List<Row> rows = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id, identity_id, player_id, item, amount, state, exchange_id, request_id, purpose, chest, hire_from, hire_to,"
                    + " served_until, ended_unserved FROM obligations" + (character.isPresent() ? " WHERE identity_id=?" : ""))) {
                if (character.isPresent()) { statement.setString(1, character.get().toString()); }
                try (ResultSet row = statement.executeQuery()) {
                    while (row.next()) {
                        rows.add(new Row(UUID.fromString(row.getString(1)), UUID.fromString(row.getString(2)), uuid(row.getString(3)),
                            new ItemKey(row.getString(4)), row.getInt(5), State.valueOf(row.getString(6)),
                            uuid(row.getString(7)).map(ExchangeRequestId::new), uuid(row.getString(8)).map(VillagerRequestId::new),
                            Purpose.valueOf(row.getString(9)), row.getString(10), row.getLong(11), row.getLong(12), row.getLong(13),
                            row.getInt(14) != 0));
                    }
                }
            }
            return rows;
        });
    }

    /** @return durable return-receipt accounting, including pending transfers */
    List<VillagerReturnCredits.Credit> loadReturns() throws IOException {
        if (this.database == null) {
            return List.of();
        }
        return this.database.read(connection -> {
            final List<VillagerReturnCredits.Credit> returns = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement("SELECT id,identity_id,world_id,player_id,item,amount,"
                    + "outgoing_id,incoming_id,source_row,source_request,state,evidence,at_millis FROM obligation_returns");
                ResultSet row = query.executeQuery()) {
                while (row.next()) {
                    returns.add(new VillagerReturnCredits.Credit(UUID.fromString(row.getString(1)), UUID.fromString(row.getString(2)),
                        uuid(row.getString(3)), UUID.fromString(row.getString(4)), new ItemKey(row.getString(5)), row.getInt(6),
                        new ExchangeRequestId(UUID.fromString(row.getString(7))), uuid(row.getString(8)).map(ExchangeRequestId::new),
                        UUID.fromString(row.getString(9)), uuid(row.getString(10)).map(VillagerRequestId::new),
                        VillagerReturnCredits.State.valueOf(row.getString(11)), row.getString(12), row.getLong(13)));
                }
            }
            return returns;
        });
    }

    /**
     * Writes a change of rows in one transaction: all of it, or nothing.
     *
     * @param steps the rows written or deleted
     * @throws IOException when the transaction failed and was rolled back
     */
    void change(final List<Step> steps) throws IOException {
        this.change(steps, List.of());
    }

    /** Atomically changes debt rows and return-receipt usage; memory is updated only after this commits. */
    void change(final List<Step> steps, final List<VillagerReturnCredits.Change> returns) throws IOException {
        if (this.database == null || steps.isEmpty() && returns.isEmpty()) {
            return;
        }
        this.database.write(connection -> {
            for (Step step : steps) {
                if (step.delete()) {
                    try (PreparedStatement delete = connection.prepareStatement("DELETE FROM obligations WHERE id = ?")) {
                        delete.setString(1, step.row().id().toString());
                        delete.executeUpdate();
                    }
                } else {
                    write(connection, step.row());
                }
            }
            for (VillagerReturnCredits.Change change : returns) {
                if (change.value().isEmpty()) {
                    try (PreparedStatement delete = connection.prepareStatement("DELETE FROM obligation_returns WHERE id=?")) {
                        delete.setString(1, change.id().toString());
                        delete.executeUpdate();
                    }
                } else {
                    writeReturn(connection, change.value().orElseThrow());
                }
            }
        });
    }

    private static void writeReturn(final Connection connection, final VillagerReturnCredits.Credit row) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO obligation_returns"
                + "(id,identity_id,world_id,player_id,item,amount,outgoing_id,incoming_id,source_row,source_request,state,evidence,at_millis)"
                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET state=excluded.state")) {
            insert.setString(1, row.id().toString());
            insert.setString(2, row.identityId().toString());
            insert.setString(3, row.worldId().map(UUID::toString).orElse(""));
            insert.setString(4, row.playerId().toString());
            insert.setString(5, row.item().value());
            insert.setInt(6, row.amount());
            insert.setString(7, row.outgoing().value().toString());
            insert.setString(8, row.incoming().map(id -> id.value().toString()).orElse(null));
            insert.setString(9, row.sourceRow().toString());
            insert.setString(10, row.sourceRequest().map(id -> id.value().toString()).orElse(""));
            insert.setString(11, row.state().name());
            insert.setString(12, row.evidence());
            insert.setLong(13, row.atMillis());
            insert.executeUpdate();
        }
    }

    private static void write(final Connection connection, final Row row) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
            "INSERT OR REPLACE INTO obligations (id, identity_id, player_id, item, amount, state, exchange_id, request_id, purpose, chest,"
                + " hire_from, hire_to, served_until, ended_unserved) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, row.id().toString());
            insert.setString(2, row.identityId().toString());
            insert.setString(3, row.playerId().map(UUID::toString).orElse(""));
            insert.setString(4, row.item().value());
            insert.setInt(5, row.amount());
            insert.setString(6, row.state().name());
            insert.setString(7, row.exchange().map(id -> id.value().toString()).orElse(""));
            insert.setString(8, row.request().map(id -> id.value().toString()).orElse(""));
            insert.setString(9, row.purpose().name());
            insert.setString(10, row.chest());
            insert.setLong(11, row.hireFromMillis());
            insert.setLong(12, row.hireToMillis());
            insert.setLong(13, row.servedUntilMillis());
            insert.setInt(14, row.endedUnserved() ? 1 : 0);
            insert.executeUpdate();
        }
    }

    /**
     * Takes up the tables the ledger replaced, in one transaction, and drops them: goods held aside become owed rows; an
     * exchange a stop caught becomes a pending row in when the player was handing goods over, and moves that much of the
     * held rows out when it was a hand-back of held goods; one the resident was handing over otherwise is not taken up, a
     * warning naming it, since a delivery's made item cannot be told from a hand-back there.
     */
    private void takeUp() throws IOException {
        this.database.write(connection -> {
            final List<Row> held = new ArrayList<>();
            if (exists(connection, "held_goods")) {
                try (PreparedStatement statement = connection.prepareStatement("SELECT identity_id, player_id, item, amount FROM held_goods");
                    ResultSet row = statement.executeQuery()) {
                    while (row.next()) {
                        held.add(new Row(UUID.randomUUID(), UUID.fromString(row.getString(1)), Optional.of(UUID.fromString(row.getString(2))),
                            new ItemKey(row.getString(3)), row.getInt(4), State.OWED, Optional.empty(), Optional.empty(), Purpose.HELD, "",
                            0L, 0L, 0L, false));
                    }
                }
            }
            final List<Row> taken = new ArrayList<>();
            if (exists(connection, "exchange_holds")) {
                try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT exchange_id, identity_id, player_id, way, item, amount FROM exchange_holds");
                    ResultSet row = statement.executeQuery()) {
                    while (row.next()) {
                        final Optional<ExchangeRequestId> exchange = Optional.of(new ExchangeRequestId(UUID.fromString(row.getString(1))));
                        final UUID identity = UUID.fromString(row.getString(2));
                        final Optional<UUID> player = Optional.of(UUID.fromString(row.getString(3)));
                        final ItemKey item = new ItemKey(row.getString(5));
                        final int amount = row.getInt(6);
                        switch (row.getString(4)) {
                            case "FROM_PLAYER" -> taken.add(new Row(UUID.randomUUID(), identity, player, item, amount, State.PENDING_IN, exchange,
                                Optional.empty(), Purpose.HELD, "", 0L, 0L, 0L, false));
                            case "HELD_HAND_BACK" -> {
                                // The goods of a hand-back of held goods are already among the held rows: that much of them goes out in
                                // the exchange, rather than a second debt (villagers-review on fbe5197, 1).
                                int left = amount;
                                for (int index = 0; index < held.size() && left > 0; index++) {
                                    final Row owed = held.get(index);
                                    if (owed.state() != State.OWED || !owed.identityId().equals(identity) || !owed.playerId().equals(player)
                                        || !owed.item().equals(item)) {
                                        continue;
                                    }
                                    final int out = Math.min(left, owed.amount());
                                    left -= out;
                                    if (out == owed.amount()) {
                                        held.set(index, owed.withState(State.PENDING_OUT, exchange));
                                    } else {
                                        held.set(index, owed.withAmount(owed.amount() - out));
                                        held.add(new Row(UUID.randomUUID(), identity, player, item, out, State.PENDING_OUT, exchange,
                                            Optional.empty(), Purpose.HELD, "", 0L, 0L, 0L, false));
                                    }
                                }
                            }
                            default -> {
                                // TO_PLAYER: a hand-back not held, or a craft delivery's made item, which cannot be told apart here. It
                                // is not taken up, so no product is owed that was never paid for; the line names it for an operator.
                                java.util.logging.Logger.getLogger(VillagerObligationStore.class.getName()).warning("Exchange "
                                    + exchange.orElseThrow().value() + " of player " + player.orElseThrow() + " (" + amount + " " + item.value()
                                    + ", resident " + identity + ") is not taken up from exchange_holds: an operator may want to check it.");
                            }
                        }
                    }
                }
            }
            for (Row row : held) {
                write(connection, row);
            }
            for (Row row : taken) {
                write(connection, row);
            }
            if (exists(connection, "held_goods")) {
                drop(connection, "held_goods");
            }
            if (exists(connection, "exchange_holds")) {
                drop(connection, "exchange_holds");
            }
        });
    }

    private static boolean exists(final Connection connection, final String table) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            statement.setString(1, table);
            try (ResultSet row = statement.executeQuery()) {
                return row.next();
            }
        }
    }

    private static void drop(final Connection connection, final String table) throws SQLException {
        try (PreparedStatement drop = connection.prepareStatement("DROP TABLE " + table)) {
            drop.executeUpdate();
        }
    }

    private static Optional<UUID> uuid(final String text) {
        return text == null || text.isEmpty() ? Optional.empty() : Optional.of(UUID.fromString(text));
    }
}
