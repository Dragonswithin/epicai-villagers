package ai.epic.villagers.runtime;

import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerSlotRole;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Owns the original resident and station reservations and the confirmed physical movements of one
 * cooking order. Server-thread writes commit durably before handing a new key to Core. On reopen,
 * unresolved keys identify the same movements. Absence of items, another smelter, or a matching
 * stack in the oven never proves an old operation. Review reserves the station and actor until the
 * original evidence can be reconciled, or until the review is retired with a record ({@link #retire}; the maintainer,
 * 2026-11-29, in the question dialog: "Retire with a record"). {@code smelt_reviews} holds when each review was
 * first seen and, once retired, when and why, and when its furnace was next seen empty. A fuel, output or storage
 * movement Core refused moved nothing and stays as a closed attempt; the same step may then be prepared once more
 * under the next attempt's key ({@link VillagerCookingBatch#attempt}, {@link #refused}), never an input.
 */
final class VillagerCookingJournal {
    enum Phase { ACTIVE, REVIEW, DONE, CANCELLED }
    enum Role { INPUT, FUEL, OUTPUT, STORAGE }

    record Order(VillagerCookingBatch plan, Phase phase) { }

    /** A stored movement with its exact Core request and, if observed, original terminal result. */
    record Move(Role role, ExactContainerTransfer.Request request, Optional<UUID> operation,
                Optional<ExactContainerTransfer.State> state, List<ExactContainerTransfer.Source> sources) {
        Move {
            sources = List.copyOf(sources);
            if (operation.isPresent() != state.isPresent() || state.filter(s -> s == ExactContainerTransfer.State.PENDING).isPresent()
                    || state.filter(s -> s == ExactContainerTransfer.State.COMPLETED).isPresent() == sources.isEmpty()) {
                throw new IllegalArgumentException("Malformed cooking movement.");
            }
        }
        int moved() { return sources.stream().mapToInt(ExactContainerTransfer.Source::moved).sum(); }
    }

    private final VillagerDatabase database;

    VillagerCookingJournal(VillagerDatabase database) { this.database = java.util.Objects.requireNonNull(database); }

    /** An occupied furnace or actor causes a conflict. The same complete original is idempotent. */
    void reserve(VillagerCookingBatch plan) throws IOException {
        database.writeDurable(connection -> {
            var prior = load(connection, plan.id());
            if (prior.isPresent()) {
                if (!prior.get().plan().equals(plan) || prior.get().phase() != Phase.ACTIVE) {
                    throw new IOException("Different or closed cooking order.");
                }
                return;
            }
            // Both order kinds must share the same actor and physical station exclusion.
            try (var conflict = connection.prepareStatement("SELECT 1 FROM " + (plan.cooking() ? "directed_smelts" : "cooking_batches")
                    + " WHERE phase IN ('ACTIVE','REVIEW') AND (actor_id=? OR (world_id=? AND x=? AND y=? AND z=?)) LIMIT 1")) {
                conflict.setString(1,plan.actor().value().toString()); conflict.setString(2,plan.world().toString());
                conflict.setInt(3,plan.furnace().x()); conflict.setInt(4,plan.furnace().y()); conflict.setInt(5,plan.furnace().z());
                try (var rows = conflict.executeQuery()) { if (rows.next()) { throw new IOException("Furnace or actor already reserved."); } }
            }
            String terms = plan.cooking() ? "" : ",?,?,?";
            try (var insert = connection.prepareStatement("INSERT INTO " + plan.table()
                    + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, 'ACTIVE',0" + terms + ")")) {
                insert.setString(1, plan.id().toString());
                insert.setString(2, plan.actor().value().toString());
                insert.setString(3, plan.character().toString());
                insert.setString(4, plan.body().toString());
                insert.setString(5, plan.world().toString());
                insert.setString(6, plan.worldKey());
                insert.setString(7, plan.village());
                insert.setInt(8, plan.furnace().x()); insert.setInt(9, plan.furnace().y()); insert.setInt(10, plan.furnace().z());
                if (plan.shelves()) {
                    insert.setInt(11,plan.storage().x()); insert.setInt(12,plan.storage().y()); insert.setInt(13,plan.storage().z());
                } else {
                    for (int i=11;i<=13;i++) { insert.setNull(i,java.sql.Types.INTEGER); }
                }
                insert.setString(14, plan.raw().value()); insert.setString(15, plan.cooked().value());
                insert.setInt(16,plan.requested());
                if (!plan.cooking()) {
                    insert.setString(17,plan.destination().name()); insert.setString(18,plan.purpose().name());
                    insert.setString(19,plan.link(Optional.empty()).recipeKey());
                }
                insert.executeUpdate();
            }
            if (plan.recipient().isPresent()) {
                var party = plan.recipient().orElseThrow();
                try (var put=connection.prepareStatement("INSERT INTO smelt_recipients VALUES(?,?,?,?,?)")) {
                    put.setString(1,plan.id().toString()); put.setString(2,plan.world().toString());
                    put.setString(3,party.actor().value().toString()); put.setString(4,party.character().toString());
                    put.setString(5,party.body().toString()); put.executeUpdate();
                }
            }
        });
    }

    List<Order> active() throws IOException {
        return orders(true);
    }

    /** Reads original orders, including terminal ones when reconciling final custody in a private fixture store. */
    List<Order> orders(boolean activeOnly) throws IOException {
        return database.read(connection -> {
            var found = new ArrayList<Order>();
            for (String table : List.of("cooking_batches","directed_smelts")) {
                try (var query = connection.createStatement(); var rows = query.executeQuery(
                        "SELECT * FROM " + table + (activeOnly ? " WHERE phase IN ('ACTIVE','REVIEW')" : "") + " ORDER BY rowid")) {
                    while (rows.next()) { found.add(decode(rows,table)); }
                }
            }
            return List.copyOf(found);
        });
    }

    private static Optional<Order> load(Connection connection, UUID id) throws SQLException, IOException {
        for (String table : List.of("cooking_batches","directed_smelts")) {
            try (var query = connection.prepareStatement("SELECT * FROM " + table + " WHERE batch_id=?")) {
                query.setString(1,id.toString());
                try (var row = query.executeQuery()) { if (row.next()) { return Optional.of(decode(row,table)); } }
            }
        }
        return Optional.empty();
    }

    private static Order decode(ResultSet row, String table) throws SQLException, IOException {
        try {
            boolean food = table.equals("cooking_batches");
            var destination = food ? VillagerCookingBatch.Destination.FOOD_STOCK
                : VillagerCookingBatch.Destination.valueOf(row.getString("destination"));
            if (food != (destination == VillagerCookingBatch.Destination.FOOD_STOCK)) { throw new IOException("Invalid furnace table owner."); }
            boolean chest = row.getObject("storage_x") != null;
            if (chest != (row.getObject("storage_y") != null) || chest != (row.getObject("storage_z") != null)) {
                throw new IOException("Incomplete smelting destination.");
            }
            Optional<VillagerCookingBatch.Recipient> recipient = Optional.empty();
            if (destination == VillagerCookingBatch.Destination.NEIGHBOUR) {
                try (var get=row.getStatement().getConnection().prepareStatement("SELECT * FROM smelt_recipients WHERE batch_id=? AND world_id=?")) {
                    get.setString(1,row.getString("batch_id")); get.setString(2,row.getString("world_id"));
                    try (var party=get.executeQuery()) {
                        if (!party.next()) { throw new IOException("Original smelting beneficiary is missing."); }
                        recipient=Optional.of(new VillagerCookingBatch.Recipient(new ActorId(UUID.fromString(party.getString("receiver_actor"))),
                            UUID.fromString(party.getString("receiver_character")),UUID.fromString(party.getString("receiver_body"))));
                    }
                }
            }
            var batch = new VillagerCookingBatch(UUID.fromString(row.getString("batch_id")),
                new ActorId(UUID.fromString(row.getString("actor_id"))), UUID.fromString(row.getString("identity_id")),
                UUID.fromString(row.getString("body_id")), row.getString("village_key"), UUID.fromString(row.getString("world_id")),
                row.getString("world_key"), new BlockCoordinate(row.getInt("x"),row.getInt("y"),row.getInt("z")),
                chest ? Optional.of(new BlockCoordinate(row.getInt("storage_x"),row.getInt("storage_y"),row.getInt("storage_z"))) : Optional.empty(),
                new ItemKey(row.getString("raw_item")),new ItemKey(row.getString("cooked_item")),row.getInt("requested"),destination,
                food ? ai.epic.villagers.api.VillagerWishPurpose.FOOD : ai.epic.villagers.api.VillagerWishPurpose.valueOf(row.getString("purpose")),recipient);
            if (!food && !batch.link(Optional.empty()).recipeKey().equals(row.getString("recipe_key"))) {
                throw new IOException("Original furnace recipe disagrees with its original input.");
            }
            return new Order(batch,Phase.valueOf(row.getString("phase")));
        } catch (IllegalArgumentException malformed) { throw new IOException("Invalid stored cooking ownership.", malformed); }
    }

    /** Saves immutable terms before any original is eligible to run. */
    void prepare(VillagerCookingBatch batch, Role role, ExactContainerTransfer.Request request) throws IOException {
        validate(batch, role, request);
        database.writeDurable(connection -> {
            requireActive(connection,batch);
            try (var original = connection.prepareStatement("SELECT * FROM cooking_movements WHERE movement_key=?")) {
                original.setString(1, request.key().value());
                try (var row = original.executeQuery()) {
                    if (row.next()) {
                        var existing = move(batch,row);
                        if (existing.role() != role || !existing.request().equals(request)) { throw new IOException("Cooking terms changed."); }
                        return;
                    }
                }
            }
            validateBalance(batch,role,request,movements(batch));
            try (var insert = connection.prepareStatement("INSERT INTO cooking_movements "
                    + "(batch_id,world_id,movement_key,role,item,amount,required_sha,input_operation) VALUES (?,?,?,?,?,?,?,?)")) {
                insert.setString(1,batch.id().toString()); insert.setString(2,batch.world().toString());
                insert.setString(3,request.key().value()); insert.setString(4,role.name()); insert.setString(5,request.item().value());
                insert.setInt(6,request.amount()); insert.setString(7,request.componentSha256().orElse(null));
                insert.setString(8,request.furnaceBatch().flatMap(link -> link.inputOperation()).map(op -> op.value().toString()).orElse(null));
                insert.executeUpdate();
            }
        });
    }

    private static void requireActive(Connection connection, VillagerCookingBatch batch) throws IOException, SQLException {
        var order = load(connection,batch.id());
        if (order.isEmpty() || !order.get().plan().equals(batch) || order.get().phase() != Phase.ACTIVE) {
            throw new IOException("Inactive or different cooking owner.");
        }
    }

    List<Move> movements(VillagerCookingBatch batch) throws IOException {
        return database.read(connection -> {
            var order = load(connection,batch.id());
            if (order.isEmpty() || !order.get().plan().equals(batch)) { throw new IOException("Unknown cooking owner."); }
            var found = new ArrayList<Move>();
            try (var query = connection.prepareStatement("SELECT * FROM cooking_movements WHERE batch_id=? ORDER BY rowid")) {
                query.setString(1,batch.id().toString());
                try (var rows = query.executeQuery()) { while (rows.next()) { found.add(move(batch,rows)); } }
            }
            return List.copyOf(found);
        });
    }

    private static Move move(VillagerCookingBatch batch, ResultSet row) throws SQLException, IOException {
        try {
            if (!batch.id().toString().equals(row.getString("batch_id")) || !batch.world().toString().equals(row.getString("world_id"))) {
                throw new IOException("Cooking movement belongs to another world or batch.");
            }
            var role = Role.valueOf(row.getString("role"));
            var request = new ExactContainerTransfer.Request(VillagerOwnership.PLUGIN_KEY,new SubmissionKey(row.getString("movement_key")),
                batch.actor(),batch.position(role == Role.STORAGE ? batch.storage() : batch.furnace()),
                role == Role.OUTPUT ? ContainerTransferDirection.WITHDRAW : ContainerTransferDirection.DEPOSIT,
                new ItemKey(row.getString("item")),row.getInt("amount"),Optional.ofNullable(row.getString("required_sha")),slot(role),
                role == Role.STORAGE ? Optional.empty() : Optional.of(batch.link(Optional.ofNullable(row.getString("input_operation")).map(UUID::fromString))));
            validate(batch,role,request);
            var sources = new ArrayList<ExactContainerTransfer.Source>();
            var evidence = row.getBytes("evidence");
            if (evidence != null) {
                try (var in = new DataInputStream(new ByteArrayInputStream(evidence))) {
                    int count = in.readUnsignedByte();
                    if (count > request.amount()) { throw new IOException("Invalid cooking source count."); }
                    for (int i=0; i<count; i++) {
                        sources.add(new ExactContainerTransfer.Source(ExactContainerTransfer.Area.valueOf(in.readUTF()),in.readInt(),in.readUTF(),in.readInt()));
                    }
                    if (in.available() != 0) { throw new IOException("Trailing cooking source data."); }
                }
            }
            var result = new Move(role,request,Optional.ofNullable(row.getString("operation_id")).map(UUID::fromString),
                Optional.ofNullable(row.getString("disposition")).map(ExactContainerTransfer.State::valueOf),sources);
            if (result.moved() > request.amount() || result.sources().stream().anyMatch(source ->
                    (role == Role.OUTPUT) != (source.area() == ExactContainerTransfer.Area.CONTAINER)
                    || role == Role.OUTPUT && source.slot() != 2
                    || request.componentSha256().filter(hash -> !hash.equals(source.componentSha256())).isPresent())
                    || result.sources().stream().map(source -> source.area() + "/" + source.slot()).distinct().count() != result.sources().size()) {
                throw new IOException("Cooking source evidence disagrees with the original.");
            }
            return result;
        } catch (IllegalArgumentException malformed) { throw new IOException("Invalid stored cooking movement.", malformed); }
    }

    /** Only a typed original terminal with the original body, request and physical sources can advance a movement. */
    void observe(VillagerCookingBatch batch, ExactContainerTransfer.Receipt receipt) throws IOException {
        if (receipt.original().slot().equals(Optional.of(ContainerSlotRole.OUTPUT))
                && (receipt.original().furnaceBatch().isEmpty() || receipt.sources().stream().anyMatch(source -> source.slot() != 2))) {
            throw new IOException("An ordinary output transfer cannot identify the original cooking recipe.");
        }
        if (!receipt.body().equals(batch.body()) || receipt.state() == ExactContainerTransfer.State.PENDING) {
            throw new IOException("Cooking settlement is not confirmed for the original body.");
        }
        database.writeDurable(connection -> {
            requireActive(connection,batch);
            try (var query = connection.prepareStatement("SELECT * FROM cooking_movements WHERE movement_key=?")) {
                query.setString(1,receipt.original().key().value());
                try (var row = query.executeQuery()) {
                    if (!row.next()) { throw new IOException("No original cooking movement."); }
                    var original = move(batch,row);
                    if (!original.request().equals(receipt.original())) { throw new IOException("Different cooking movement terms."); }
                    if (original.state().isPresent()) {
                        if (original.state().get() != receipt.state() || !original.operation().equals(Optional.of(receipt.operation().value()))
                                || !original.sources().equals(receipt.sources())) { throw new IOException("Conflicting cooking receipt."); }
                        return;
                    }
                }
            }
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(bytes)) {
                out.writeByte(receipt.sources().size());
                for (var source : receipt.sources()) {
                    out.writeUTF(source.area().name()); out.writeInt(source.slot()); out.writeUTF(source.componentSha256()); out.writeInt(source.moved());
                }
            }
            try (var update = connection.prepareStatement("UPDATE cooking_movements SET operation_id=?, disposition=?, evidence=? WHERE movement_key=?")) {
                update.setString(1,receipt.operation().value().toString()); update.setString(2,receipt.state().name());
                update.setBytes(3,bytes.toByteArray()); update.setString(4,receipt.original().key().value()); update.executeUpdate();
            }
        });
    }

    /** Preemption follows the original input across restart, even if its Core ID has not arrived yet. */
    boolean stopBeforeInput(VillagerCookingBatch batch) throws IOException {
        var moves = movements(batch);
        if (!moves.isEmpty() && moves.getFirst().state().isPresent()) { return false; }
        database.writeDurable(connection -> {
            requireActive(connection,batch);
            try (var update = connection.prepareStatement("UPDATE " + batch.table() + " SET stop_input=1 WHERE batch_id=?")) {
                update.setString(1,batch.id().toString());
                update.executeUpdate();
            }
        });
        return true;
    }

    boolean stopping(VillagerCookingBatch batch) throws IOException {
        return database.read(connection -> {
            try (var q = connection.prepareStatement("SELECT stop_input FROM " + batch.table() + " WHERE batch_id=?")) {
                q.setString(1,batch.id().toString());
                try (var result=q.executeQuery()) {
                    if (!result.next()) { throw new IOException("Missing original cooking batch."); }
                    return result.getInt(1) == 1;
                }
            }
        });
    }

    /** A definitive same-key lookup found no original INPUT and this dispatcher has no submission in flight. */
    void cancelAbsentInput(VillagerCookingBatch batch) throws IOException {
        database.writeDurable(connection -> {
            requireActive(connection,batch);
            try (var close = connection.prepareStatement("UPDATE " + batch.table() + " SET phase='CANCELLED' WHERE batch_id=? AND "
                    + "NOT EXISTS (SELECT 1 FROM cooking_movements WHERE batch_id=? AND (role!='INPUT' OR disposition IS NOT NULL))")) {
                close.setString(1,batch.id().toString());
                close.setString(2,batch.id().toString());
                if (close.executeUpdate() != 1) { throw new IOException("Original input was already observed."); }
            }
        });
    }

    private static int confirmed(List<Move> moves, Role role) {
        return moves.stream().filter(move -> move.role() == role).mapToInt(Move::moved).sum();
    }

    /**
     * How many attempts of one step Core refused before anything moved, which is also the number of its next attempt
     * ({@link VillagerCookingBatch#attempt}).
     *
     * @param moves an order's movements
     * @param first the key of the step's first attempt
     */
    static int refused(List<Move> moves, SubmissionKey first) {
        return (int) moves.stream().filter(move -> move.state().filter(state -> state == ExactContainerTransfer.State.REFUSED).isPresent()
            && VillagerCookingBatch.firstKey(move.request().key()).equals(first)).count();
    }

    /**
     * How many fuel, output or storage movements Core refused one after another up to now, the latest movement
     * counting back: a movement that completed, or one still open, ends the row.
     *
     * @param moves an order's movements in the order they were prepared
     */
    static int refusedInARow(List<Move> moves) {
        int row = 0;
        for (int i = moves.size() - 1; i >= 0 && moves.get(i).role() != Role.INPUT
                && moves.get(i).state().filter(state -> state == ExactContainerTransfer.State.REFUSED).isPresent(); i--) {
            row++;
        }
        return row;
    }

    private static ExactContainerTransfer.Request withKey(ExactContainerTransfer.Request request, SubmissionKey key) {
        return new ExactContainerTransfer.Request(request.owner(), key, request.actor(), request.container(), request.direction(),
            request.item(), request.amount(), request.componentSha256(), request.slot(), request.furnaceBatch(), request.placedStorage());
    }

    private static void validateBalance(VillagerCookingBatch batch, Role role, ExactContainerTransfer.Request request,
                                        List<Move> moves) throws IOException {
        if (moves.stream().anyMatch(move -> move.state().isEmpty() || move.state().get() == ExactContainerTransfer.State.REVIEW)) {
            throw new IOException("Resolve the original pending cooking movement first.");
        }
        int loaded = confirmed(moves, Role.INPUT);
        final var first = VillagerCookingBatch.firstKey(request.key());
        if (role != Role.INPUT && !request.key().equals(VillagerCookingBatch.attempt(withKey(request, first), refused(moves, first)).key())) {
            // A further attempt exists only after Core refused every earlier one, and each is the next in turn.
            throw new IOException("A cooking step is asked again only after its refused attempts, in turn.");
        }
        if ((role == Role.FUEL || role == Role.OUTPUT) && (moves.isEmpty() || !request.furnaceBatch().orElseThrow().inputOperation()
                .map(id -> id.value()).equals(moves.getFirst().operation()))) {
            throw new IOException("Different original physical furnace input.");
        }
        if (role == Role.INPUT) {
            if (!moves.isEmpty()) { throw new IOException("The original cooking input was already prepared."); }
        } else if (loaded == 0) {
            throw new IOException("The original cooking input did not move.");
        } else if (role == Role.FUEL) {
            if (request.amount() > ai.epic.villagers.role.VillagerSmeltingRecipes.needed(request.item(),loaded)) {
                throw new IOException("Fuel exceeds the original confirmed batch.");
            }
        } else if (role == Role.OUTPUT) {
            int collected = confirmed(moves,Role.OUTPUT);
            if (request.amount() > loaded - collected || !first.equals(batch.key("output/" + collected))) {
                throw new IOException("Cooked output exceeds the original remaining batch.");
            }
        } else if (!remainingStorage(batch, moves).contains(request)) {
            throw new IOException("Storage is not a remaining physical portion of the original output.");
        }
    }

    /** Rebuilds only still-owed shelf deposits from original physical claim operations and their source components. */
    static List<ExactContainerTransfer.Request> remainingStorage(VillagerCookingBatch batch, List<Move> moves) {
        if (!batch.shelves()) { return List.of(); }
        var result = new ArrayList<ExactContainerTransfer.Request>();
        for (var claim : moves) {
            if (claim.role() != Role.OUTPUT || claim.moved() == 0) { continue; }
            for (int i=0; i<claim.sources().size(); i++) {
                var source = claim.sources().get(i);
                var id = claim.operation().orElseThrow();
                int placed = 0;
                while (placed < source.moved()) {
                    var portion = batch.store(id,i,source.componentSha256(),source.moved(),placed);
                    // The portion as its current attempt asks it: Core refused the earlier ones before anything moved.
                    var due = VillagerCookingBatch.attempt(portion, refused(moves, portion.key()));
                    var stored = moves.stream().filter(move -> move.role() == Role.STORAGE && move.request().equals(due)).findFirst();
                    if (stored.isEmpty() || stored.get().moved() == 0) { result.add(due); break; }
                    placed = Math.addExact(placed,stored.get().moved());
                }
                if (placed > source.moved()) { throw new IllegalStateException("Excess stored cooking portion."); }
            }
        }
        return List.copyOf(result);
    }

    /** One immutable handover obligation per genuine original output source. */
    record Delivery(UUID output, int sourceIndex, String hash, int amount, ai.epic.core.api.inventory.ExactActorDelivery.Request request) { }

    List<Delivery> remainingDeliveries(VillagerCookingBatch batch,List<Move> moves) throws IOException {
        if (batch.recipient().isEmpty()) { return List.of(); }
        var receiver=batch.recipient().orElseThrow();
        return database.read(connection -> {
            var remaining=new ArrayList<Delivery>();
            try (var query=connection.prepareStatement("SELECT * FROM smelt_deliveries WHERE delivery_key=?")) {
                for (var move:moves) {
                    if (move.role()!=Role.OUTPUT) { continue; }
                    for (int i=0;i<move.sources().size();i++) {
                        var source=move.sources().get(i); var op=move.operation().orElseThrow();
                        var key=batch.key("give/"+op+"/"+i);
                        var request=new ai.epic.core.api.inventory.ExactActorDelivery.Request(VillagerOwnership.PLUGIN_KEY,key,
                            batch.actor(),batch.body(),receiver.actor(),receiver.body(),batch.world(),batch.worldKey(),
                            batch.cooked(),source.moved(),source.componentSha256());
                        query.setString(1,key.value());
                        try (var row=query.executeQuery()) {
                            if (!row.next()) { remaining.add(new Delivery(op,i,source.componentSha256(),source.moved(),request)); }
                            else if (!batch.id().toString().equals(row.getString("batch_id")) || !batch.world().toString().equals(row.getString("world_id"))
                                || !op.toString().equals(row.getString("original_output")) || i!=row.getInt("source_index")
                                || !source.componentSha256().equals(row.getString("component_sha")) || source.moved()!=row.getInt("amount")) {
                                throw new IOException("Delivery disagrees with its original smelted source.");
                            }
                        }
                    }
                }
            }
            return List.copyOf(remaining);
        });
    }

    void delivered(VillagerCookingBatch batch,Delivery due,ai.epic.core.api.inventory.ExactActorDelivery.Receipt receipt) throws IOException {
        if (receipt.state()!=ai.epic.core.api.inventory.ExactActorDelivery.State.COMPLETED || !receipt.original().equals(due.request())) {
            throw new IOException("No original smelting handover receipt.");
        }
        database.writeDurable(connection -> {
            requireActive(connection,batch);
            if (!remainingDeliveries(batch,movements(batch)).contains(due)) { throw new IOException("No outstanding original smelting output."); }
            try (var put=connection.prepareStatement("INSERT INTO smelt_deliveries VALUES(?,?,?,?,?,?,?,?,?,?,?)")) {
                put.setString(1,batch.id().toString()); put.setString(2,batch.world().toString()); put.setString(3,due.request().key().value());
                put.setString(4,receipt.operation().toString()); put.setString(5,due.output().toString()); put.setInt(6,due.sourceIndex());
                put.setString(7,due.hash()); put.setInt(8,due.amount()); put.setLong(9,receipt.giverCheckpoint().orElseThrow());
                put.setLong(10,receipt.receiverCheckpoint().orElseThrow()); put.setString(11,receipt.completedAt().orElseThrow().toString());
                put.executeUpdate();
            }
        });
    }

    /**
     * Notes when a review was first seen, once, and reads that time back.
     *
     * @param batch an order in review
     * @param nowMs the wall clock now
     * @return when its review was first seen, {@code nowMs} when this call recorded it
     */
    long reviewSince(VillagerCookingBatch batch, long nowMs) throws IOException {
        final long[] since = {nowMs};
        database.writeDurable(connection -> {
            try (var put = connection.prepareStatement("INSERT OR IGNORE INTO smelt_reviews(batch_id,since_ms) VALUES(?,?)")) {
                put.setString(1,batch.id().toString()); put.setLong(2,nowMs); put.executeUpdate();
            }
            try (var get = connection.prepareStatement("SELECT since_ms FROM smelt_reviews WHERE batch_id=?")) {
                get.setString(1,batch.id().toString());
                try (var row = get.executeQuery()) { if (row.next()) { since[0] = row.getLong(1); } }
            }
        });
        return since[0];
    }

    /**
     * Retires an order in review with a record: its phase becomes {@code CANCELLED}, which frees its station and
     * actor, and {@code smelt_reviews} keeps when and why. The order's row and every movement stay as they are;
     * nothing is refunded or recreated, and what its furnace still holds is whoever next clears it's to take.
     *
     * @param batch the order in review
     * @param nowMs the wall clock now
     * @param detail why, for the record
     */
    void retire(VillagerCookingBatch batch, long nowMs, String detail) throws IOException {
        database.writeDurable(connection -> {
            try (var close = connection.prepareStatement("UPDATE " + batch.table() + " SET phase='CANCELLED' WHERE batch_id=? AND phase='REVIEW'")) {
                close.setString(1,batch.id().toString());
                if (close.executeUpdate()!=1) { throw new IOException("Cooking order is not in review."); }
            }
            try (var put = connection.prepareStatement("INSERT OR IGNORE INTO smelt_reviews(batch_id,since_ms) VALUES(?,?)")) {
                put.setString(1,batch.id().toString()); put.setLong(2,nowMs); put.executeUpdate();
            }
            try (var note = connection.prepareStatement("UPDATE smelt_reviews SET retired_ms=?, detail=? WHERE batch_id=?")) {
                note.setLong(1,nowMs); note.setString(2,detail); note.setString(3,batch.id().toString()); note.executeUpdate();
            }
        });
    }

    /** @return the retired orders whose furnace has not been seen empty since, for whoever next smelts there to clear */
    List<VillagerCookingBatch> retiredUncleared() throws IOException {
        final java.util.Set<String> ids = new java.util.HashSet<>();
        database.read(connection -> {
            try (var query = connection.prepareStatement("SELECT batch_id FROM smelt_reviews WHERE retired_ms IS NOT NULL AND cleared_ms IS NULL");
                 var rows = query.executeQuery()) {
                while (rows.next()) { ids.add(rows.getString(1)); }
            }
            return null;
        });
        return ids.isEmpty() ? List.of() : orders(false).stream().map(Order::plan).filter(plan -> ids.contains(plan.id().toString())).toList();
    }

    /** Notes that a retired order's furnace was seen with its input and output slots empty. */
    void cleared(VillagerCookingBatch batch, long nowMs) throws IOException {
        database.writeDurable(connection -> {
            try (var note = connection.prepareStatement("UPDATE smelt_reviews SET cleared_ms=? WHERE batch_id=? AND retired_ms IS NOT NULL")) {
                note.setLong(1,nowMs); note.setString(2,batch.id().toString()); note.executeUpdate();
            }
        });
    }

    /** Review retains reservations. Only completely shelved confirmed food or an original with no intake may release them. */
    void finish(VillagerCookingBatch batch, Phase next) throws IOException {
        if (next == Phase.ACTIVE) { throw new IOException("A closed cooking order cannot be rearmed."); }
        database.writeDurable(connection -> {
            var current = load(connection,batch.id()).orElseThrow(() -> new IOException("Unknown cooking order."));
            if (!current.plan().equals(batch)) { throw new IOException("Different cooking owner."); }
            if (current.phase() == next) { return; }
            requireActive(connection,batch);
            var moves = movements(batch);
            if (next != Phase.REVIEW && moves.stream().anyMatch(move -> move.state().isEmpty()
                    || move.state().get() == ExactContainerTransfer.State.REVIEW)) { throw new IOException("Cooking remains unresolved."); }
            int loaded = confirmed(moves,Role.INPUT);
            if (next == Phase.CANCELLED && loaded != 0 || next == Phase.DONE && (loaded == 0 || confirmed(moves,Role.OUTPUT) != loaded
                    || confirmed(moves,Role.STORAGE) != (batch.shelves() ? loaded : 0) || !remainingStorage(batch,moves).isEmpty() || !remainingDeliveries(batch,moves).isEmpty())) {
                throw new IOException("Cooking balance cannot be closed.");
            }
            try (var update = connection.prepareStatement("UPDATE " + batch.table() + " SET phase=? WHERE batch_id=? AND phase='ACTIVE'")) {
                update.setString(1,next.name()); update.setString(2,batch.id().toString());
                if (update.executeUpdate()!=1) { throw new IOException("Cooking phase changed."); }
            }
        });
    }

    private static Optional<ContainerSlotRole> slot(Role role) {
        return switch (role) {
            case INPUT -> Optional.of(ContainerSlotRole.INPUT);
            case FUEL -> Optional.of(ContainerSlotRole.FUEL);
            case OUTPUT -> Optional.of(ContainerSlotRole.OUTPUT);
            case STORAGE -> Optional.empty();
        };
    }

    private static void validate(VillagerCookingBatch plan, Role role, ExactContainerTransfer.Request request) throws IOException {
        if (role == Role.STORAGE && !plan.shelves()) { throw new IOException("The receiving worker keeps its own output."); }
        var station = plan.position(role == Role.STORAGE ? plan.storage() : plan.furnace());
        final String firstKey = VillagerCookingBatch.firstKey(request.key()).value();
        if (!request.key().value().substring(firstKey.length()).matches("(/again/[1-9][0-9]{0,2})?")) {
            throw new IOException("Cooking movement names no attempt of its step.");
        }
        boolean itemCorrect = switch (role) {
            case INPUT -> request.equals(plan.input());
            case FUEL -> ai.epic.villagers.role.VillagerSmeltingRecipes.fuels().contains(request.item())
                && firstKey.matches("cook/" + plan.id() + "/fuel/(0|[1-9][0-9]?)");
            case OUTPUT, STORAGE -> request.item().equals(plan.cooked()) && request.amount() <= plan.requested()
                && (role == Role.OUTPUT || request.componentSha256().isPresent());
        };
        boolean linked = switch (role) {
            case STORAGE -> request.furnaceBatch().isEmpty();
            case INPUT -> request.furnaceBatch().equals(Optional.of(plan.link(Optional.empty())));
            case FUEL, OUTPUT -> request.furnaceBatch().filter(link -> link.inputOperation().isPresent()
                && link.equals(plan.link(link.inputOperation().map(op -> op.value())))).isPresent();
        };
        if (!itemCorrect || !linked || !request.owner().equals(VillagerOwnership.PLUGIN_KEY) || !request.actor().equals(plan.actor())
                || !request.container().equals(station) || !request.slot().equals(slot(role))
                || !request.key().value().startsWith("cook/" + plan.id() + "/")
                || request.direction() != (role == Role.OUTPUT ? ContainerTransferDirection.WITHDRAW : ContainerTransferDirection.DEPOSIT)) {
            throw new IOException("Cooking movement does not match original batch terms.");
        }
    }
}
