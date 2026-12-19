package ai.epic.villagers.storage;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.*;
import java.util.*;

/**
 * Read-only original Phase6 planning-row manifest. This is not deletion permission, a runtime
 * quiescence certificate, or authority to remove actors/identities/debts. No mutation method exists.
 */
public final class VillagerVillageForgetPlan {
    private static final List<String> CANDIDATES=List.of("farm_plots","quarries","stumps","walls","village_plans","farm_plot_waits","farm_plot_frames");
    private static final List<String> PROTECTED=List.of("residents","replacement_debts","obligations","obligation_returns","village_keys","trader_trips","animal_pens","tree_felling_tasks");
    private static final int MAX_ROWS=10_000,MAX_FIELD=1_048_576;
    /** Exact row identity and complete original image digest, never an approximate count predicate. */
    public record Row(String table,long rowId,String sha256) { }
    /** Immutable evidence only; historical/unscoped membership remains explicitly unknown. */
    public record Plan(String village,List<Row> candidates,List<Row> protectedRows,Set<String> retainedTables,String sha256) {
        /** Copies the complete manifest. */
        public Plan {candidates=List.copyOf(candidates);protectedRows=List.copyOf(protectedRows);retainedTables=Set.copyOf(retainedTables);}
        /**
         * Confirms just the exact operator-named preview, not execution authority. A future executor
         * must separately obtain the chosen scope, current quiescence and durable original operation.
         * @param key literal requested village key
         * @param fingerprint original preview fingerprint
         * @return whether the literal operator intent matches this exact manifest
         */
        public boolean confirms(String key,String fingerprint) {
            return this.village.equals(key)&&fingerprint!=null&&MessageDigest.isEqual(this.sha256.getBytes(StandardCharsets.US_ASCII),fingerprint.getBytes(StandardCharsets.US_ASCII));
        }
    }
    private final VillagerDatabase database;
    /** @param database existing committed state owner */
    public VillagerVillageForgetPlan(VillagerDatabase database){this.database=Objects.requireNonNull(database);}
    /**
     * Captures exact candidate/protected row evidence, or refuses with no mutation/empty fallback.
     * @param village exact saved key
     * @return immutable preview with no permission to delete
     * @throws IOException bad key, unreadable/missing schema or over-bound evidence
     */
    public Plan capture(String village)throws IOException {
        if(village==null||village.isBlank()||village.length()>256){throw new IOException("An exact saved village key is required.");}
        return this.database.snapshot(connection->{
            var candidates=new ArrayList<Row>();var protectedRows=new ArrayList<Row>();var all=new TreeSet<String>();var budget=new Budget();
            try(var statement=connection.prepareStatement("SELECT name FROM sqlite_schema WHERE type='table' AND name NOT LIKE 'sqlite_%'");var rows=statement.executeQuery()) {
                while(rows.next()){all.add(rows.getString(1));}
            }
            if(!all.containsAll(CANDIDATES)||!all.containsAll(PROTECTED)||!all.contains("village_keys")){throw new IOException("Required village planning/identity schema is unavailable.");}
            for(String table:CANDIDATES) {
                String predicate=table.startsWith("farm_plot_")
                    ?"plot_key=? OR substr(plot_key,1,length(?)+1)=?||'|'":"village_key=?";
                read(connection,table,predicate,village,candidates,budget);
            }
            read(connection,"residents","bed_slot_key IN (SELECT bed_slot_key FROM village_keys WHERE village_key=?)",village,protectedRows,budget);
            read(connection,"replacement_debts","bed_slot_key IN (SELECT bed_slot_key FROM village_keys WHERE village_key=?)",village,protectedRows,budget);
            for(String table:List.of("obligations","obligation_returns")) {
                read(connection,table,"identity_id IN (SELECT identity_id FROM residents WHERE bed_slot_key IN (SELECT bed_slot_key FROM village_keys WHERE village_key=?))",village,protectedRows,budget);
            }
            for(String table:List.of("village_keys","animal_pens","tree_felling_tasks")) {
                read(connection,table,"village_key=?",village,protectedRows,budget);
            }
            read(connection,"trader_trips","home_village=? OR host_village=?",village,protectedRows,budget);
            if(candidates.isEmpty()&&protectedRows.isEmpty()){throw new IOException("No directly scoped planning/member records for that exact saved key.");}
            all.removeAll(CANDIDATES);
            // Other tables, including world-only actual-act/task/history payloads, are retained;
            // current roster membership is not proof that their older records belong elsewhere.
            var bytes=new ByteArrayOutputStream();try(var output=new DataOutputStream(bytes)) {
                output.writeInt(1);output.writeUTF(village);
                rows(output,candidates);rows(output,protectedRows);
                for(String table:all){output.writeUTF(table);}
            }
            return new Plan(village,candidates,protectedRows,all,hash(bytes.toByteArray()));
        });
    }
    private static void read(Connection connection,String table,String predicate,String village,List<Row> result,Budget budget)throws SQLException,IOException {
        var columns=new ArrayList<String>();
        try(var statement=connection.prepareStatement("PRAGMA table_info(\""+table+"\")");var rows=statement.executeQuery()) {
            while(rows.next()){String name=rows.getString("name");if(!name.matches("[a-z][a-z0-9_]*")){throw new IOException("Unknown planning schema column.");}columns.add(name);}
        }
        String lengths=columns.stream().map(column->",length(\""+column+"\")").reduce("",String::concat);
        try(var statement=connection.prepareStatement("SELECT rowid,*"+lengths+" FROM \""+table+"\" WHERE "+predicate+" ORDER BY rowid LIMIT "+(MAX_ROWS+1))) {
            for(int parameter=1;parameter<=predicate.chars().filter(c->c=='?').count();parameter++){statement.setString(parameter,village);}
            try(var rows=statement.executeQuery()) {
                while(rows.next()) {
                    if(++budget.rows>MAX_ROWS){throw new IOException("Village manifest row bound exceeded.");}
                    var bytes=new ByteArrayOutputStream();try(var output=new DataOutputStream(bytes)) {
                        for(int index=1;index<=columns.size();index++) {
                            if(rows.getLong(index+columns.size()+1)>MAX_FIELD){throw new IOException("Village manifest field bound exceeded.");}
                            output.writeUTF(columns.get(index-1));write(output,rows.getObject(index+1));
                        }
                    }
                    budget.bytes+=bytes.size();
                    if(budget.bytes>4L*MAX_FIELD){throw new IOException("Village manifest byte bound exceeded.");}
                    result.add(new Row(table,rows.getLong(1),hash(bytes.toByteArray())));
                }
            }
        }
    }
    private static final class Budget {private int rows;private long bytes;}
    private static void write(DataOutputStream output,Object value)throws IOException {
        if(value==null){output.writeByte(0);return;}
        if(value instanceof byte[] blob){output.writeByte(1);output.writeInt(blob.length);output.write(blob);return;}
        if(value instanceof Byte||value instanceof Short||value instanceof Integer||value instanceof Long){output.writeByte(2);output.writeLong(((Number)value).longValue());return;}
        if(value instanceof Number number){output.writeByte(3);output.writeLong(Double.doubleToLongBits(number.doubleValue()));return;}
        output.writeByte(4);byte[] text=value.toString().getBytes(StandardCharsets.UTF_8);output.writeInt(text.length);output.write(text);
    }
    private static void rows(DataOutputStream output,List<Row> rows)throws IOException {
        output.writeInt(rows.size());for(var row:rows){output.writeUTF(row.table());output.writeLong(row.rowId());output.writeUTF(row.sha256());}
    }
    private static String hash(byte[] bytes) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
}
