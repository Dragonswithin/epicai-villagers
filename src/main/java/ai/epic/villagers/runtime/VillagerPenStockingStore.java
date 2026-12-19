package ai.epic.villagers.runtime;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Durable ownership of one real animal/worker intent; no inventory, leash or world mutation. */
final class VillagerPenStockingStore {
    enum Stage { ATTACH, OPEN_GATE, APPROACH_GATE, WAIT_AT_GATE, ALIGN_GATE, WAIT_AFTER_ALIGNMENT, ENTER, WAIT_FOR_ANIMAL, RELEASE, CLOSE_GATE, REVIEW }
    enum Family { CONTROL, NAVIGATION, WORLD, WORLD_SECOND_GATE, PICKUP }

    /** Intent exists before a submission; an unknown Core id is never proof that nothing happened. */
    record Pending(Family family, UUID intent, Optional<UUID> request, long sinceMillis) {
        Pending {
            Objects.requireNonNull(family,"family"); Objects.requireNonNull(intent,"intent");
            request=Objects.requireNonNull(request,"request");
        }
        Pending accepted(final UUID id) { return new Pending(this.family,this.intent,Optional.of(id),this.sinceMillis); }
    }

    /** The persisted stocking step, including the exact released lead awaiting recovery. */
    record Session(UUID pen, UUID world, String village, UUID actor, UUID identity, UUID animal,
        Stage stage, Optional<Pending> pending, boolean stopping, long startedMillis, Optional<UUID> releasedLead) {
        Session(UUID pen, UUID world, String village, UUID actor, UUID identity, UUID animal,
            Stage stage, Optional<Pending> pending, boolean stopping, long startedMillis) {
            this(pen,world,village,actor,identity,animal,stage,pending,stopping,startedMillis,Optional.empty());
        }
        Session {
            Objects.requireNonNull(pen,"pen"); Objects.requireNonNull(world,"world"); Objects.requireNonNull(village,"village");
            Objects.requireNonNull(actor,"actor"); Objects.requireNonNull(identity,"identity"); Objects.requireNonNull(animal,"animal");
            Objects.requireNonNull(stage,"stage"); pending=Objects.requireNonNull(pending,"pending");
            Objects.requireNonNull(releasedLead,"releasedLead");
            if (village.isBlank()) { throw new IllegalArgumentException("stocking village is required"); }
        }
        Session progress(final Stage next, final Optional<Pending> work, final boolean stop) {
            return new Session(this.pen,this.world,this.village,this.actor,this.identity,this.animal,next,work,stop,this.startedMillis,this.releasedLead);
        }
        Session withReleasedLead(Optional<UUID> lead) {
            return new Session(this.pen,this.world,this.village,this.actor,this.identity,this.animal,
                this.stage,this.pending,this.stopping,this.startedMillis,lead);
        }
        boolean sameParties(final Session other) {
            return this.pen.equals(other.pen) && this.world.equals(other.world) && this.village.equals(other.village)
                && this.actor.equals(other.actor) && this.identity.equals(other.identity) && this.animal.equals(other.animal)
                && this.startedMillis==other.startedMillis;
        }
    }

    private static final String COLUMNS="pen_id,world_id,village_key,actor_id,identity_id,animal_id,stage,pending_family,pending_intent,pending_request,pending_since,stopping,started_at,released_lead";
    private final VillagerDatabase database;
    VillagerPenStockingStore(final VillagerDatabase database) { this.database=Objects.requireNonNull(database,"database"); }

    List<Session> load() throws IOException {
        try {
            return this.database.read(connection -> {
                final List<Session> result=new ArrayList<>();
                try (var query=connection.prepareStatement("SELECT "+COLUMNS+" FROM pen_stocking ORDER BY pen_id"); var rows=query.executeQuery()) {
                    while (rows.next()) { result.add(read(rows)); }
                }
                return List.copyOf(result);
            });
        } catch (IllegalArgumentException | NullPointerException failure) { throw new IOException("invalid persisted pen stocking intent",failure); }
    }

    void insert(final Session session) throws IOException {
        this.database.write(connection -> {
            try (var insert=connection.prepareStatement("INSERT INTO pen_stocking("+COLUMNS+") SELECT ?,?,?,?,?,?,?,?,?,?,?,?,?,?"
                +" WHERE EXISTS(SELECT 1 FROM animal_pens WHERE id=? AND world_id=? AND village_key=? AND built=1)")) {
                insert.setString(1,session.pen().toString()); insert.setString(2,session.world().toString()); insert.setString(3,session.village());
                insert.setString(4,session.actor().toString()); insert.setString(5,session.identity().toString()); insert.setString(6,session.animal().toString());
                fields(insert,7,session);
                insert.setString(15,session.pen().toString()); insert.setString(16,session.world().toString()); insert.setString(17,session.village());
                if (insert.executeUpdate()!=1) { throw new SQLException("stocking needs its recorded complete pen"); }
            }
        });
    }

    /** Compare the entire previously committed state; a stale callback may not change a newer intent. */
    void save(final Session expected, final Session next) throws IOException {
        if (!expected.sameParties(next)) { throw new IOException("stocking identity or target changed within an intent"); }
        this.database.write(connection -> {
            require(connection,expected);
            try (var update=connection.prepareStatement("UPDATE pen_stocking SET stage=?,pending_family=?,pending_intent=?,pending_request=?,pending_since=?,stopping=?,started_at=?,released_lead=? WHERE pen_id=?")) {
                fields(update,1,next); update.setString(9,next.pen().toString());
                if (update.executeUpdate()!=1) { throw new SQLException("stocking intent disappeared"); }
            }
        });
    }

    /** Caller must first establish actual detach/closed-gate truth; this deletes metadata only. */
    void delete(final Session expected) throws IOException {
        this.database.write(connection -> {
            require(connection,expected);
            try (var delete=connection.prepareStatement("DELETE FROM pen_stocking WHERE pen_id=?")) {
                delete.setString(1,expected.pen().toString());
                if (delete.executeUpdate()!=1) { throw new SQLException("stocking intent disappeared"); }
            }
        });
    }

    private static void require(final Connection connection, final Session expected) throws SQLException {
        try (var query=connection.prepareStatement("SELECT "+COLUMNS+" FROM pen_stocking WHERE pen_id=?")) {
            query.setString(1,expected.pen().toString());
            try (var row=query.executeQuery()) {
                if (!row.next() || !read(row).equals(expected)) { throw new SQLException("stocking state changed before metadata commit"); }
            }
        }
    }

    private static void fields(final java.sql.PreparedStatement statement, final int start, final Session session) throws SQLException {
        statement.setString(start,session.stage().name());
        statement.setString(start+1,session.pending().map(work->work.family().name()).orElse(""));
        statement.setString(start+2,session.pending().map(work->work.intent().toString()).orElse(""));
        statement.setString(start+3,session.pending().flatMap(Pending::request).map(UUID::toString).orElse(""));
        statement.setLong(start+4,session.pending().map(Pending::sinceMillis).orElse(0L));
        statement.setInt(start+5,session.stopping() ? 1 : 0); statement.setLong(start+6,session.startedMillis());
        statement.setString(start+7,session.releasedLead().map(UUID::toString).orElse(null));
    }

    private static Session read(final ResultSet row) throws SQLException {
        final Optional<Pending> pending=row.getString(8).isEmpty() ? Optional.empty() : Optional.of(new Pending(Family.valueOf(row.getString(8)),
            UUID.fromString(row.getString(9)),row.getString(10).isEmpty() ? Optional.empty() : Optional.of(UUID.fromString(row.getString(10))),row.getLong(11)));
        return new Session(UUID.fromString(row.getString(1)),UUID.fromString(row.getString(2)),row.getString(3),UUID.fromString(row.getString(4)),
            UUID.fromString(row.getString(5)),UUID.fromString(row.getString(6)),Stage.valueOf(row.getString(7)),pending,row.getInt(12)!=0,row.getLong(13),Optional.ofNullable(row.getString(14)).map(UUID::fromString));
    }
}
