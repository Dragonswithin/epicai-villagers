package ai.epic.villagers.mining;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PickupReceipt;
import ai.epic.core.api.world.WorldActionDrop;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Optional;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Keeps every village's quarry in the {@code quarries} table of {@link VillagerDatabase}, so a
 * restart neither moves a quarry nor digs its cells again.
 *
 * <p>Each row holds the pit's middle, its surface height, the stair's direction and bottom, the
 * index of the next cell of its {@link VillagerQuarryLayout}, and whether the stair ended early at
 * water, lava, a cave or a block a miner must not take. The {@code quarry_stairs} table, added without
 * a schema bump, holds the stairs a pit has begun: its first stair's direction, every direction begun, and
 * the game day the last one began (Minds, as director, 2026-11-15: a village whose stair ended starts a
 * new one from the pit's next side, at most one a game day); a quarry with no row there has begun only
 * its present stair. A quarry left for a new site once every side of its pit is spent is kept in
 * {@code retired_quarries} ({@link #retire}), so its pit stays kept clear and a body in its stairs still finds its way
 * up. The {@code quarry_ores} rows retain the current pit's known side ore coordinates across
 * restarts and stair turns. The progress owner revalidates terrain before acting.
 * Break intents retain the exact request the runtime must reconcile against Core. An intent alone
 * gives no proof of submission, block change, or item custody. A verified layout cut can
 * save its exact drop obligations atomically with cursor adoption. Receipt settlement reduces
 * only the original obligation bound to the current pickup request, including a receipt that arrives
 * after review. A verified partial late receipt leaves its remaining quantity reviewable. A submitted review whose pickup
 * Core no longer knows and whose item is gone is kept as {@link #LOST} ({@link #markLost}). Refused branch drops
 * enter the same journal for later exact-entity pickup. {@link #save} writes one village's rows, which is the cost of a dug block.
 * A quarry's iron branch is kept beside it in {@link VillagerIronBranchStore} ({@link #branches}). Server-thread only.</p>
 */
public final class VillagerQuarryStore {
    /**
     * One village's quarry.
     *
     * @param x the pit's middle x
     * @param z the pit's middle z
     * @param surfaceY the ground's top block at the middle
     * @param direction where the stair leads, 0 east, 1 south, 2 west, 3 north
     * @param bottomY the stair's lowest feet height
     * @param next the index of the next cell to dig
     * @param stairEnded whether the stair stopped early and only the cells before it remain
     * @param firstDirection the direction of the pit's first stair, away from the village
     * @param stairs every direction a stair has begun from this pit, one bit each ({@code 1 << direction})
     * @param begunDay the game day ({@code World.getGameTime() / 24000}) the present stair began, -1 for the first
     */
    public record Quarry(int x, int z, int surfaceY, int direction, int bottomY, int next, boolean stairEnded,
        int firstDirection, int stairs, long begunDay) {
        /** A new quarry whose first stair leads {@code direction}. */
        public Quarry(final int x, final int z, final int surfaceY, final int direction, final int bottomY, final int next,
            final boolean stairEnded) {
            this(x, z, surfaceY, direction, bottomY, next, stairEnded, direction, 1 << direction, -1L);
        }

        /** @return the quarry with its next cell moved on */
        public Quarry advanced() {
            return new Quarry(this.x, this.z, this.surfaceY, this.direction, this.bottomY, this.next + 1, this.stairEnded,
                this.firstDirection, this.stairs, this.begunDay);
        }

        /** @return the quarry with its stair ended */
        public Quarry ended() {
            return new Quarry(this.x, this.z, this.surfaceY, this.direction, this.bottomY, this.next, true,
                this.firstDirection, this.stairs, this.begunDay);
        }

        /**
         * @param newDirection the side the new stair leads
         * @param pitCells how many of the layout's cells are the pit's, all dug already
         * @param day the game day it begins
         * @return the quarry with a new stair begun from its pit
         */
        public Quarry newStair(final int newDirection, final int pitCells, final long day) {
            return new Quarry(this.x, this.z, this.surfaceY, newDirection, this.bottomY, pitCells, false,
                this.firstDirection, this.stairs | 1 << newDirection, day);
        }

        /** @return the quarry as begun on a game day, so no new stair follows it that day */
        public Quarry begun(final long day) {
            return new Quarry(this.x, this.z, this.surfaceY, this.direction, this.bottomY, this.next, this.stairEnded,
                this.firstDirection, this.stairs, day);
        }

        /** @return every direction a stair has begun from this pit, the present one among them */
        public List<Integer> stairDirections() {
            final List<Integer> directions = new java.util.ArrayList<>();
            for (int candidate = 0; candidate < 4; candidate++) {
                if ((this.stairs & 1 << candidate) != 0) {
                    directions.add(candidate);
                }
            }
            return List.copyOf(directions);
        }
    }

    /**
     * Original quarry input retained before submission. The cursor fields identify the decision
     * that produced the target, which can be a layout cell or a side block.
     *
     * @param request exact Core request ID
     * @param actor resident who requested the cut
     * @param world native world UUID
     * @param pitX pit center block X
     * @param pitZ pit center block Z
     * @param direction active stair direction
     * @param nextCell layout cursor at admission
     * @param target exact block coordinates
     * @param beforeBlock material expected by the original request
     */
    public record BreakIntent(WorldActionRequestId request, ActorId actor, UUID world, int pitX, int pitZ,
                              int direction, int nextCell, BlockCoordinate target, String beforeBlock) {
        /** Validates identity and input before the intent can be encoded. */
        public BreakIntent {
            Objects.requireNonNull(request);
            Objects.requireNonNull(actor);
            Objects.requireNonNull(world);
            Objects.requireNonNull(target);
            if (Objects.requireNonNull(beforeBlock).isBlank() || direction < 0 || direction > 3 || nextCell < 0) {
                throw new IllegalArgumentException("Invalid quarry break intent");
            }
        }
    }

    /**
     * Records one outstanding break per village. An exact duplicate is idempotent and an
     * unresolved original cannot be displaced by a different request or payload.
     *
     * @param villageKey village that owns the request
     * @param intent exact input to retain
     * @return whether this intent owns the outstanding slot
     * @throws IOException on database failure
     */
    public boolean beginBreak(final String villageKey, final BreakIntent intent) throws IOException {
        final boolean[] admitted = {false};
        this.database.writeDurable(connection -> {
            try (var statement = connection.prepareStatement("""
                INSERT INTO quarry_break_intents
                    (village_key,request_id,actor_id,world_id,pit_x,pit_z,direction,next_cell,x,y,z,before_block)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(village_key) DO NOTHING
                """)) {
                statement.setString(1, villageKey);
                statement.setString(2, intent.request().value().toString());
                statement.setString(3, intent.actor().value().toString());
                statement.setString(4, intent.world().toString());
                statement.setInt(5, intent.pitX());
                statement.setInt(6, intent.pitZ());
                statement.setInt(7, intent.direction());
                statement.setInt(8, intent.nextCell());
                statement.setInt(9, intent.target().x());
                statement.setInt(10, intent.target().y());
                statement.setInt(11, intent.target().z());
                statement.setString(12, intent.beforeBlock());
                admitted[0] = statement.executeUpdate() == 1;
            }
            if (!admitted[0]) {
                try (var statement = connection.prepareStatement("SELECT * FROM quarry_break_intents WHERE village_key=?")) {
                    statement.setString(1, villageKey);
                    try (var row = statement.executeQuery()) {
                        admitted[0] = row.next() && intent.equals(readBreak(row));
                    }
                }
            }
        });
        return admitted[0];
    }

    /** @return outstanding exact break intents by village, including unresolved originals from a prior boot */
    public Map<String, BreakIntent> loadBreaks() throws IOException {
        return this.database.read(connection -> {
            final Map<String, BreakIntent> intents = new LinkedHashMap<>();
            try (var statement = connection.prepareStatement("SELECT * FROM quarry_break_intents");
                 var row = statement.executeQuery()) {
                while (row.next()) {
                    intents.put(row.getString("village_key"), readBreak(row));
                }
            }
            return intents;
        });
    }

    /**
     * Adopts an externally verified layout cut. Advances only the recorded pit and cursor
     * and consumes the exact pending request in that same SQLite transaction.
     *
     * @param villageKey village that owns the request
     * @param intent original input already reconciled with Core
     * @param drops original native stacks from the verified break receipt
     * @return whether the saved cursor advanced
     * @throws IOException on database failure
     */
    public boolean adoptLayoutBreak(final String villageKey, final BreakIntent intent, final List<WorldActionDrop> drops) throws IOException {
        final var originals = List.copyOf(drops);
        if (originals.stream().anyMatch(drop -> !intent.world().equals(drop.worldId()))) {
            return false;
        }
        final boolean[] adopted = {false};
        this.database.writeDurable(connection -> {
            try (var statement = connection.prepareStatement("SELECT * FROM quarry_break_intents WHERE village_key=?")) {
                statement.setString(1, villageKey);
                try (var row = statement.executeQuery()) {
                    if (!row.next() || !intent.equals(readBreak(row))) return;
                }
            }
            try (var statement = connection.prepareStatement("SELECT surface_y,bottom_y FROM quarries WHERE village_key=?")) {
                statement.setString(1, villageKey);
                try (var row = statement.executeQuery()) {
                    if (!row.next()) return;
                    var layout = VillagerQuarryLayout.cells(intent.pitX(), intent.pitZ(),
                        row.getInt("surface_y"), intent.direction(), row.getInt("bottom_y"));
                    if (intent.nextCell() >= layout.size()) return;
                    var cell = layout.get(intent.nextCell());
                    if (cell.part() == VillagerQuarryLayout.Part.TORCH
                        || !intent.target().equals(new BlockCoordinate(cell.x(), cell.y(), cell.z()))) return;
                }
            }
            try (var statement = connection.prepareStatement("""
                UPDATE quarries SET next_cell=next_cell+1
                WHERE village_key=? AND x=? AND z=? AND direction=? AND next_cell=? AND stair_ended=0
                """)) {
                statement.setString(1, villageKey);
                statement.setInt(2, intent.pitX());
                statement.setInt(3, intent.pitZ());
                statement.setInt(4, intent.direction());
                statement.setInt(5, intent.nextCell());
                adopted[0] = statement.executeUpdate() == 1;
            }
            if (adopted[0]) {
                try (var statement = connection.prepareStatement("""
                    INSERT INTO quarry_pickup_owed(village_key,request_id,actor_id,world_id,body_id,entity_id,material,amount)
                    VALUES(?,?,?,?,?,?,?,?)
                    """)) {
                    for (final var drop : originals) {
                        statement.setString(1, villageKey);
                        statement.setString(2, intent.request().value().toString());
                        statement.setString(3, intent.actor().value().toString());
                        statement.setString(4, drop.worldId().toString());
                        statement.setString(5, drop.bodyId().toString());
                        statement.setString(6, drop.entityId().toString());
                        statement.setString(7, drop.item().value());
                        statement.setInt(8, drop.amount());
                        statement.addBatch();
                    }
                    statement.executeBatch();
                }
                try (var statement = connection.prepareStatement("DELETE FROM quarry_break_intents WHERE village_key=? AND request_id=?")) {
                    statement.setString(1, villageKey);
                    statement.setString(2, intent.request().value().toString());
                    if (statement.executeUpdate() != 1) throw new java.sql.SQLException("Quarry break intent changed during adoption");
                }
            }
        });
        return adopted[0];
    }

    /**
     * Releases the exact intent after Core proves the request did not commit.
     *
     * @param villageKey village that holds the intent
     * @param request exact refused or failed request
     * @return whether the matching intent was removed
     * @throws IOException on database failure
     */
    public boolean releaseBreak(final String villageKey, final WorldActionRequestId request) throws IOException {
        final boolean[] removed = {false};
        this.database.writeDurable(connection -> {
            try (var statement = connection.prepareStatement("DELETE FROM quarry_break_intents WHERE village_key=? AND request_id=?")) {
                statement.setString(1, villageKey);
                statement.setString(2, request.value().toString());
                removed[0] = statement.executeUpdate() == 1;
            }
        });
        return removed[0];
    }

    /**
     * An original native quarry stack awaiting collection.
     *
     * @param origin original break request
     * @param actor miner who broke it
     * @param drop exact body/world/entity, material and remaining count
     * @param pickup most recent admitted pickup for this obligation, when known
     */
    public record OwedPickup(WorldActionRequestId origin, ActorId actor, WorldActionDrop drop,
                             Optional<PickupRequestId> pickup) {}

    /**
     * @param villageKey village holding the original custody records
     * @return its outstanding pickups, oldest first
     * @throws IOException on database failure
     */
    public List<OwedPickup> loadPickups(final String villageKey) throws IOException {
        return this.loadPickups(villageKey, "review_reason IS NULL");
    }

    /**
     * Reads review rows whose exact source can still be reconsidered because no pickup ID was recorded.
     * @param villageKey village holding the original custody records
     * @return the review candidates in saved order
     * @throws IOException on database failure
     */
    public List<OwedPickup> loadUnsubmittedReviews(final String villageKey) throws IOException {
        return this.loadPickups(villageKey,
            "review_reason IN ('original_drop_unavailable','branch_drop_needs_footing') AND pickup_id IS NULL");
    }

    /** Reads timed-out admissions that can settle only from their original exact receipt. */
    public List<OwedPickup> loadSubmittedPickupReviews(final String villageKey) throws IOException {
        return this.loadPickups(villageKey, "review_reason='original_pickup_unconfirmed' AND pickup_id IS NOT NULL");
    }

    private List<OwedPickup> loadPickups(final String villageKey, final String filter) throws IOException {
        return this.database.read(connection -> {
            final var pickups = new ArrayList<OwedPickup>();
            try (var statement = connection.prepareStatement(
                    "SELECT * FROM quarry_pickup_owed WHERE village_key=? AND " + filter + " ORDER BY rowid")) {
                statement.setString(1, villageKey);
                try (var row = statement.executeQuery()) {
                    while (row.next()) {
                        final String pickup = row.getString("pickup_id");
                        pickups.add(new OwedPickup(new WorldActionRequestId(UUID.fromString(row.getString("request_id"))),
                            new ActorId(UUID.fromString(row.getString("actor_id"))),
                            new WorldActionDrop(UUID.fromString(row.getString("entity_id")), UUID.fromString(row.getString("body_id")),
                                UUID.fromString(row.getString("world_id")), new ItemKey(row.getString("material")), row.getInt("amount")),
                            Optional.ofNullable(pickup).map(UUID::fromString).map(PickupRequestId::new)));
                    }
                }
            }
            return List.copyOf(pickups);
        });
    }

    /**
     * Records the exact branch drop before pickup admission. Until Core accepts it, the row
     * can be reconsidered when the original miner and stack share reachable footing.
     * An existing obligation, including a layout drop or admitted pickup, keeps its state.
     *
     * @param villageKey village holding the obligation
     * @param owed original break, miner and stack observed in the Core receipt
     * @throws IOException on database failure
     */
    public void retainBranchPickup(final String villageKey, final OwedPickup owed) throws IOException {
        final var drop = owed.drop();
        this.database.writeDurable(connection -> {
            try (var statement = connection.prepareStatement("""
                INSERT INTO quarry_pickup_owed(village_key,request_id,actor_id,world_id,body_id,entity_id,material,amount,review_reason)
                VALUES(?,?,?,?,?,?,?,?,'branch_drop_needs_footing')
                ON CONFLICT(world_id,entity_id) DO NOTHING
                """)) {
                statement.setString(1, villageKey);
                statement.setString(2, owed.origin().value().toString());
                statement.setString(3, owed.actor().value().toString());
                statement.setString(4, drop.worldId().toString());
                statement.setString(5, drop.bodyId().toString());
                statement.setString(6, drop.entityId().toString());
                statement.setString(7, drop.item().value());
                statement.setInt(8, drop.amount());
                statement.executeUpdate();
            }
        });
    }

    /**
     * Records the pickup ID returned by Core for the exact original stack.
     *
     * @param villageKey village holding the obligation
     * @param origin original break
     * @param drop exact native stack
     * @param pickup admitted pickup ID
     * @throws IOException on database failure
     */
    public void recordPickup(final String villageKey, final WorldActionRequestId origin, final WorldActionDrop drop,
                             final PickupRequestId pickup) throws IOException {
        this.database.writeDurable(connection -> {
            try (var statement = connection.prepareStatement("""
                UPDATE quarry_pickup_owed SET pickup_id=?,review_reason=NULL
                WHERE village_key=? AND request_id=? AND world_id=? AND entity_id=? AND body_id=? AND material=?
                """)) {
                statement.setString(1, pickup.value().toString());
                statement.setString(2, villageKey);
                statement.setString(3, origin.value().toString());
                statement.setString(4, drop.worldId().toString());
                statement.setString(5, drop.entityId().toString());
                statement.setString(6, drop.bodyId().toString());
                statement.setString(7, drop.item().value());
                statement.executeUpdate();
            }
        });
    }

    /**
     * Settles one matching exact receipt. A partial pickup leaves its remaining count owed.
     *
     * @param villageKey village holding the obligation
     * @param receipt confirmed Core pickup receipt
     * @throws IOException on database failure
     */
    public void settlePickup(final String villageKey, final PickupReceipt receipt) throws IOException {
        this.database.writeDurable(connection -> {
            final String where = " WHERE village_key=? AND actor_id=? AND entity_id=? AND material=? AND pickup_id=?";
            try (var delete = connection.prepareStatement("DELETE FROM quarry_pickup_owed" + where + " AND amount=?");
                 var reduce = connection.prepareStatement("UPDATE quarry_pickup_owed SET amount=amount-?,pickup_id=NULL,"
                     + "review_reason=CASE WHEN review_reason='original_pickup_unconfirmed' THEN 'original_drop_unavailable'"
                     + " ELSE review_reason END" + where + " AND amount>?")) {
                final int amount = receipt.item().amount();
                reduce.setInt(1, amount);
                for (var statement : List.of(delete, reduce)) {
                    final int offset = statement == delete ? 0 : 1;
                    statement.setString(offset + 1, villageKey);
                    statement.setString(offset + 2, receipt.actorId().value().toString());
                    statement.setString(offset + 3, receipt.itemEntity().toString());
                    statement.setString(offset + 4, receipt.item().key().value());
                    statement.setString(offset + 5, receipt.requestId().value().toString());
                    statement.setInt(offset + 6, amount);
                }
                if (delete.executeUpdate() == 0) reduce.executeUpdate();
            }
        });
    }

    /**
     * Retains an unresolved original outside the normal recovery queue.
     *
     * @param villageKey village holding the obligation
     * @param owed exact original being held
     * @param reason why the automatic proof could not complete
     * @throws IOException on database failure
     */
    public void reviewPickup(final String villageKey, final OwedPickup owed, final String reason) throws IOException {
        this.database.writeDurable(connection -> {
            try (var statement = connection.prepareStatement("""
                UPDATE quarry_pickup_owed SET review_reason=?
                WHERE village_key=? AND request_id=? AND world_id=? AND entity_id=? AND amount=? AND review_reason IS NULL
                """)) {
                statement.setString(1, reason);
                statement.setString(2, villageKey);
                statement.setString(3, owed.origin().value().toString());
                statement.setString(4, owed.drop().worldId().toString());
                statement.setString(5, owed.drop().entityId().toString());
                statement.setInt(6, owed.drop().amount());
                statement.executeUpdate();
            }
        });
    }

    /** The review reason of an original whose pickup Core no longer knows and whose item is gone. */
    public static final String LOST = "original_drop_lost";

    /**
     * Marks a submitted review lost: Core no longer knows its pickup and its item is gone. The row stays as the record
     * and is no longer rechecked ({@link #loadSubmittedPickupReviews} reads only {@code original_pickup_unconfirmed});
     * nothing is refunded or recreated (in the question dialog: "Retire with a record").
     *
     * @param villageKey village holding the obligation
     * @param owed exact original under review
     * @return whether the row was marked
     * @throws IOException on database failure
     */
    public boolean markLost(final String villageKey, final OwedPickup owed) throws IOException {
        final boolean[] marked = {false};
        this.database.writeDurable(connection -> {
            try (var statement = connection.prepareStatement("""
                UPDATE quarry_pickup_owed SET review_reason=?
                WHERE village_key=? AND world_id=? AND entity_id=? AND amount=? AND review_reason='original_pickup_unconfirmed'
                """)) {
                statement.setString(1, LOST);
                statement.setString(2, villageKey);
                statement.setString(3, owed.drop().worldId().toString());
                statement.setString(4, owed.drop().entityId().toString());
                statement.setInt(5, owed.drop().amount());
                marked[0] = statement.executeUpdate() == 1;
            }
        });
        return marked[0];
    }

    /**
     * @param villageKey a village
     * @return how many of its quarry's original drops are recorded lost
     * @throws IOException on database failure
     */
    public int lostDrops(final String villageKey) throws IOException {
        return this.database.read(connection -> {
            try (var statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM quarry_pickup_owed WHERE village_key=? AND review_reason=?")) {
                statement.setString(1, villageKey);
                statement.setString(2, LOST);
                try (var rows = statement.executeQuery()) {
                    return rows.next() ? rows.getInt(1) : 0;
                }
            }
        });
    }

    private static BreakIntent readBreak(final ResultSet row) throws java.sql.SQLException {
        return new BreakIntent(new WorldActionRequestId(UUID.fromString(row.getString("request_id"))),
            new ActorId(UUID.fromString(row.getString("actor_id"))), UUID.fromString(row.getString("world_id")),
            row.getInt("pit_x"), row.getInt("pit_z"), row.getInt("direction"), row.getInt("next_cell"),
            new BlockCoordinate(row.getInt("x"), row.getInt("y"), row.getInt("z")), row.getString("before_block"));
    }

    private final VillagerDatabase database;

    /**
     * Creates the store.
     *
     * @param database the open database
     */
    public VillagerQuarryStore(final VillagerDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * Reads every stored quarry.
     *
     * @return quarries by village key
     * @throws IOException on a failed read
     */
    public Map<String, Quarry> load() throws IOException {
        return this.database.read(connection -> {
            final Map<String, Quarry> quarries = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT q.village_key, x, z, surface_y, direction, bottom_y, next_cell, stair_ended, first_direction, stairs, begun_day"
                    + " FROM quarries q LEFT JOIN quarry_stairs s ON s.village_key = q.village_key");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    final int direction = row.getInt("direction");
                    final boolean stairsKept = row.getObject("stairs") != null;
                    quarries.put(row.getString("village_key"), new Quarry(
                        row.getInt("x"), row.getInt("z"), row.getInt("surface_y"), direction,
                        row.getInt("bottom_y"), row.getInt("next_cell"), row.getBoolean("stair_ended"),
                        stairsKept ? row.getInt("first_direction") : direction, stairsKept ? row.getInt("stairs") : 1 << direction,
                        stairsKept ? row.getLong("begun_day") : -1L));
                }
            }
            return quarries;
        });
    }

    /**
     * Reads every quarry a village left for a new site.
     *
     * @return retired quarries by village key, oldest first
     * @throws IOException on a failed read
     */
    public Map<String, List<Quarry>> loadRetired() throws IOException {
        return this.database.read(connection -> {
            final Map<String, List<Quarry>> retired = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT village_key, x, z, surface_y, bottom_y, first_direction, stairs FROM retired_quarries ORDER BY rowid");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    final int first = row.getInt("first_direction");
                    retired.computeIfAbsent(row.getString("village_key"), ignored -> new java.util.ArrayList<>()).add(new Quarry(
                        row.getInt("x"), row.getInt("z"), row.getInt("surface_y"), first, row.getInt("bottom_y"), 0, true,
                        first, row.getInt("stairs"), -1L));
                }
            }
            return retired;
        });
    }

    /**
     * Keeps a quarry a village leaves for a new site.
     *
     * @param villageKey the village
     * @param quarry the quarry left
     * @throws IOException when the row cannot be written
     */
    public void retire(final String villageKey, final Quarry quarry) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO retired_quarries (village_key, x, z, surface_y, bottom_y, first_direction, stairs) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                statement.setString(1, villageKey);
                statement.setInt(2, quarry.x());
                statement.setInt(3, quarry.z());
                statement.setInt(4, quarry.surfaceY());
                statement.setInt(5, quarry.bottomY());
                statement.setInt(6, quarry.firstDirection());
                statement.setInt(7, quarry.stairs());
                statement.executeUpdate();
            }
        });
    }

    /** Reads pending side ore coordinates only for the currently recorded pits. */
    public Map<String, List<VillagerQuarryLayout.Cell>> loadOres() throws IOException {
        return this.database.read(connection -> {
            final Map<String, List<VillagerQuarryLayout.Cell>> ores = new LinkedHashMap<>();
            try (var statement = connection.prepareStatement(
                "SELECT o.village_key, o.x, o.y, o.z FROM quarry_ores o JOIN quarries q"
                    + " ON q.village_key=o.village_key AND q.x=o.pit_x AND q.z=o.pit_z ORDER BY o.rowid");
                var row = statement.executeQuery()) {
                while (row.next()) {
                    ores.computeIfAbsent(row.getString(1), ignored -> new java.util.ArrayList<>())
                        .add(new VillagerQuarryLayout.Cell(row.getInt(2), row.getInt(3), row.getInt(4), VillagerQuarryLayout.Part.BRANCH));
                }
            }
            return ores;
        });
    }

    /** Records or retires a side ore coordinate for the exact current pit. */
    public void ore(final String villageKey, final Quarry quarry, final VillagerQuarryLayout.Cell ore,
                    final boolean pending) throws IOException {
        this.database.write(connection -> {
            final String sql = pending
                ? "INSERT OR IGNORE INTO quarry_ores (village_key,pit_x,pit_z,x,y,z) VALUES (?,?,?,?,?,?)"
                : "DELETE FROM quarry_ores WHERE village_key=? AND pit_x=? AND pit_z=? AND x=? AND y=? AND z=?";
            try (var statement = connection.prepareStatement(sql)) {
                statement.setString(1, villageKey);
                statement.setInt(2, quarry.x());
                statement.setInt(3, quarry.z());
                statement.setInt(4, ore.x());
                statement.setInt(5, ore.y());
                statement.setInt(6, ore.z());
                statement.executeUpdate();
            }
        });
    }

    /** @return the store of the quarries' iron branches, in the same database */
    public VillagerIronBranchStore branches() {
        return new VillagerIronBranchStore(this.database);
    }

    /**
     * Writes one village's quarry.
     *
     * @param villageKey the village
     * @param quarry its quarry
     * @throws IOException when the row cannot be written
     */
    public void save(final String villageKey, final Quarry quarry) throws IOException {
        this.database.write(connection -> {
            try (var statement = connection.prepareStatement(
                "DELETE FROM quarry_ores WHERE village_key=? AND (pit_x<>? OR pit_z<>?)")) {
                statement.setString(1, villageKey);
                statement.setInt(2, quarry.x());
                statement.setInt(3, quarry.z());
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                "INSERT OR REPLACE INTO quarries (village_key, x, z, surface_y, direction, bottom_y, next_cell, stair_ended)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                statement.setString(1, villageKey);
                statement.setInt(2, quarry.x());
                statement.setInt(3, quarry.z());
                statement.setInt(4, quarry.surfaceY());
                statement.setInt(5, quarry.direction());
                statement.setInt(6, quarry.bottomY());
                statement.setInt(7, quarry.next());
                statement.setBoolean(8, quarry.stairEnded());
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                "INSERT OR REPLACE INTO quarry_stairs (village_key, first_direction, stairs, begun_day) VALUES (?, ?, ?, ?)")) {
                statement.setString(1, villageKey);
                statement.setInt(2, quarry.firstDirection());
                statement.setInt(3, quarry.stairs());
                statement.setLong(4, quarry.begunDay());
                statement.executeUpdate();
            }
        });
    }
}
