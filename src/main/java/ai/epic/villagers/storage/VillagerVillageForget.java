package ai.epic.villagers.storage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Keeps which villages an operator had forgotten, and clears what Villagers saved of them.
 *
 * <p>A forgotten village is the set of its beds, kept in {@code forgotten_beds}; the runtime owner
 * that bars those beds and removes their residents is
 * {@code ai.epic.villagers.population.VillagerForgottenVillages}. {@link #record} writes the beds
 * durably before anyone leaves or is removed, and {@link #recordRemoved} the characters who were removed
 * and did not travel to another village. {@link #purge} runs at
 * enable, after the database opens and before any store loads: for every forgotten village it
 * deletes the rows kept under its key or its plots' keys, its traders' trips, and the rows of the
 * recorded characters, what they owed players among them. The running stores hold those rows in
 * memory and may write them again before a stop, so the purge repeats at every enable.</p>
 *
 * <p>Never deleted here: the forgotten beds themselves, the resident and replacement rows (the
 * runtime owner removes those through the roster, so the removal is published), and the four
 * publication journals, whose readers keep their own cursors. No Core body, block or inventory is
 * touched. {@link #restore} lifts the bar on a village's beds; it brings nobody back.</p>
 */
public final class VillagerVillageForget {
    /** Delivery journals with consumer cursors, and this owner's own tables: a purge leaves them. */
    private static final Set<String> KEPT=Set.of("village_event_journal","resident_event_journal","merchant_receipt_journal",
        "gift_receipt_journal","forgotten_beds","forgotten_identities");

    /**
     * One barred bed.
     *
     * @param bedSlotKey {@code world:x:y:z} of its head block
     * @param village the forgotten village's key
     * @param world its world
     * @param x head block X
     * @param y head block Y
     * @param z head block Z
     */
    public record Bed(String bedSlotKey,String village,UUID world,int x,int y,int z) {
        /**
         * Reads a bed from its slot key.
         *
         * @param bedSlotKey {@code world:x:y:z}
         * @param village the village it was kept under
         * @return the bed
         * @throws IOException when the key is not a bed slot key
         */
        public static Bed of(final String bedSlotKey,final String village) throws IOException {
            final String[] parts=bedSlotKey.split(":");
            try {
                if(parts.length!=4) { throw new IllegalArgumentException(); }
                return new Bed(bedSlotKey,village,UUID.fromString(parts[0]),Integer.parseInt(parts[1]),Integer.parseInt(parts[2]),Integer.parseInt(parts[3]));
            }catch(IllegalArgumentException malformed) { throw new IOException("Unreadable bed slot key "+bedSlotKey+"."); }
        }
    }

    /**
     * What one forget covers: the operator confirms exactly this.
     *
     * @param village exact saved village key
     * @param beds the beds kept under it
     * @param identities the characters living in them or due to replace one
     */
    public record Scope(String village,List<Bed> beds,List<String> identities) {
        /** Copies and orders both lists. */
        public Scope {
            Objects.requireNonNull(village);
            beds=beds.stream().sorted(java.util.Comparator.comparing(Bed::bedSlotKey)).toList();
            identities=identities.stream().distinct().sorted().toList();
        }
        /** @return a short token naming this village, these beds and these characters */
        public String fingerprint() {
            final StringBuilder text=new StringBuilder(this.village);
            this.beds.forEach(bed->text.append('\n').append(bed.bedSlotKey()));
            text.append("\n--");
            this.identities.forEach(identity->text.append('\n').append(identity));
            try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8))).substring(0,12); }
            catch(NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        }
    }

    /**
     * One open thing a character owes a player.
     *
     * @param identity the character that owes it
     * @param player the player's ID
     * @param item the item key
     * @param amount how many
     */
    public record Owed(String identity,String player,String item,int amount) { }

    private final VillagerDatabase database;

    /** @param database the committed state owner */
    public VillagerVillageForget(final VillagerDatabase database) { this.database=Objects.requireNonNull(database); }

    /** @return every barred bed @throws IOException when the table cannot be read */
    public List<Bed> beds() throws IOException {
        return this.database.read(connection->{
            final List<Bed> beds=new ArrayList<>();
            try(var query=connection.prepareStatement("SELECT bed_slot_key,village_key FROM forgotten_beds ORDER BY bed_slot_key");var rows=query.executeQuery()) {
                while(rows.next()) { beds.add(Bed.of(rows.getString(1),rows.getString(2))); }
            }
            return List.copyOf(beds);
        });
    }

    /**
     * @param village exact saved village key
     * @return the beds the key memory keeps under it
     * @throws IOException when a row cannot be read
     */
    public List<Bed> keptBeds(final String village) throws IOException {
        return this.database.read(connection->{
            final List<Bed> beds=new ArrayList<>();
            try(var query=connection.prepareStatement("SELECT bed_slot_key FROM village_keys WHERE village_key=? ORDER BY bed_slot_key")) {
                query.setString(1,village);
                try(var rows=query.executeQuery()) { while(rows.next()) { beds.add(Bed.of(rows.getString(1),village)); } }
            }
            return List.copyOf(beds);
        });
    }

    /**
     * @param identities characters
     * @return everything they owe a player, one entry for each open row, by character in the order given and then in a fixed order
     * @throws IOException when the read fails
     */
    public List<Owed> owedToPlayers(final List<String> identities) throws IOException {
        return this.database.read(connection->{
            final List<Owed> owed=new ArrayList<>();
            for(String identity:identities) {
                try(var query=connection.prepareStatement(
                    "SELECT player_id,item,amount FROM obligations WHERE identity_id=? AND player_id<>'' ORDER BY player_id,item,amount")) {
                    query.setString(1,identity);
                    try(var rows=query.executeQuery()) {
                        while(rows.next()) { owed.add(new Owed(identity,rows.getString(1),rows.getString(2),rows.getInt(3))); }
                    }
                }
            }
            return List.copyOf(owed);
        });
    }

    /**
     * Bars the scope's beds, durably, before the caller sends anyone away or removes anyone.
     *
     * @param scope the confirmed scope
     * @param now when it was forgotten
     * @throws IOException when the write fails; nothing is then barred
     */
    public void record(final Scope scope,final Instant now) throws IOException {
        this.database.writeDurable(connection->{
            for(Bed bed:scope.beds()) {
                try(var insert=connection.prepareStatement("INSERT OR REPLACE INTO forgotten_beds VALUES(?,?,?,?,?,?,?)")) {
                    insert.setString(1,bed.bedSlotKey());insert.setString(2,scope.village());insert.setString(3,bed.world().toString());
                    insert.setInt(4,bed.x());insert.setInt(5,bed.y());insert.setInt(6,bed.z());insert.setLong(7,now.getEpochSecond());insert.executeUpdate();
                }
            }
        });
    }

    /**
     * Records the characters removed with a forgotten village, whose rows the next purge deletes. A character that
     * travelled to another village is never recorded: its debts and stores go with it.
     *
     * @param village the forgotten village
     * @param world its world
     * @param identities the removed characters
     * @throws IOException when the write fails; their rows are then simply left
     */
    public void recordRemoved(final String village,final UUID world,final List<String> identities) throws IOException {
        if(identities.isEmpty()) { return; }
        this.database.writeDurable(connection->{
            for(String identity:identities) {
                try(var insert=connection.prepareStatement("INSERT OR REPLACE INTO forgotten_identities VALUES(?,?,?)")) {
                    insert.setString(1,identity);insert.setString(2,village);insert.setString(3,world.toString());insert.executeUpdate();
                }
            }
        });
    }

    /**
     * Lifts the bar on a village's beds. Nobody and nothing comes back; the beds may be filled anew.
     *
     * @param village exact forgotten village key
     * @return how many beds were freed
     * @throws IOException when the write fails
     */
    public int restore(final String village) throws IOException {
        final int[] freed={0};
        this.database.writeDurable(connection->{
            freed[0]=delete(connection,"DELETE FROM forgotten_beds WHERE village_key=?",village);
            delete(connection,"DELETE FROM forgotten_identities WHERE village_key=?",village);
        });
        return freed[0];
    }

    /**
     * Deletes what is saved of every forgotten village. Call at enable before any store loads.
     *
     * @param database the committed state owner
     * @return rows deleted by table, empty when nothing was left
     * @throws IOException when the transaction failed and was rolled back
     */
    public static Map<String,Integer> purge(final VillagerDatabase database) throws IOException {
        final Map<String,Integer> rows=new TreeMap<>();
        database.write(connection->{
            final Set<String> villages=strings(connection,"SELECT DISTINCT village_key FROM forgotten_beds");
            final Set<String> identities=strings(connection,"SELECT identity_id FROM forgotten_identities");
            for(String village:villages) {
                for(String table:VillagerWorldReset.VILLAGE_TABLES) {
                    if(!KEPT.contains(table)) { rows.merge(table,delete(connection,"DELETE FROM "+table+" WHERE village_key=?",village),Integer::sum); }
                }
                for(String table:VillagerWorldReset.PLOT_TABLES) {
                    rows.merge(table,delete(connection,"DELETE FROM "+table+" WHERE plot_key=? OR substr(plot_key,1,length(?)+1)=?||'|'",village,village,village),Integer::sum);
                }
                rows.merge("trader_trips",delete(connection,"DELETE FROM trader_trips WHERE home_village=?",village),Integer::sum);
            }
            for(String identity:identities) {
                for(String table:VillagerWorldReset.IDENTITY_TABLES) {
                    if(!KEPT.contains(table)) { rows.merge(table,delete(connection,"DELETE FROM "+table+" WHERE identity_id=?",identity),Integer::sum); }
                }
                rows.merge("relation_standing",delete(connection,"DELETE FROM relation_standing WHERE other_id=?",identity),Integer::sum);
            }
            // The characters' rows are gone; the beds stay barred.
            delete(connection,"DELETE FROM forgotten_identities");
        });
        rows.values().removeIf(count->count==0);
        return rows;
    }

    private static Set<String> strings(final Connection connection,final String sql) throws SQLException {
        final Set<String> found=new LinkedHashSet<>();
        try(var query=connection.prepareStatement(sql);var row=query.executeQuery()) { while(row.next()) { found.add(row.getString(1)); } }
        return found;
    }

    private static int delete(final Connection connection,final String sql,final String... arguments) throws SQLException {
        try(var statement=connection.prepareStatement(sql)) {
            for(int index=0;index<arguments.length;index++) { statement.setString(index+1,arguments[index]); }
            return statement.executeUpdate();
        }
    }
}
