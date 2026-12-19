package ai.epic.villagers.storage;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/**
 * Writes an operator's bounded village and current-member records from a read-only SQLite snapshot.
 * {@link VillageJournalStorage} attaches the authoritative village publication file during an active
 * publisher session. The dump uses saved membership and does not access Paper entities.
 */
public final class VillagerVillageDump {
    static final int MAX_BYTES=1_048_576,MAX_ROWS=10_000;
    /** Immutable completed artifact, published only after the whole snapshot and atomic write succeed. */
    public record Report(Path file,String sha256,int rows,int bytes,List<String> unscoped) {
        /** Copies unscoped table names. */
        public Report {unscoped=List.copyOf(unscoped);}
    }
    private record Capture(byte[] bytes,int rows,List<String> unscoped) { }
    private record Scope(String code,String predicate) { }
    private final VillagerDatabase database;
    private final Path output;
    /** @param database existing state owner @param output private operator artifact directory */
    public VillagerVillageDump(VillagerDatabase database,Path output){this.database=Objects.requireNonNull(database);this.output=Objects.requireNonNull(output);}

    /**
     * Exports existing direct village and current-member records, or refuses without publishing a partial file.
     * The dump reads the active public village journal from its attached file.
     * Unscoped tables are explicit; this is not a whole-world backup or historical membership reconstruction.
     * @param village exact saved village key, never a SQL expression or output path
     * @return completed artifact evidence
     * @throws IOException unknown village, over bounds, snapshot or atomic file failure
     */
    public Report capture(String village)throws IOException {
        if(village==null||village.isBlank()||village.length()>256){throw new IOException("An exact bounded village key is required.");}
        Capture capture=this.database.snapshot(connection->read(connection,village,VillageJournalStorage.snapshotSchema(this.database,connection)));
        Files.createDirectories(this.output);
        Path staged=Files.createTempFile(this.output,"village-",".partial");
        Path complete=this.output.resolve("village-"+UUID.randomUUID()+".jsonl");
        try {
            Files.write(staged,capture.bytes());
            Files.move(staged,complete,StandardCopyOption.ATOMIC_MOVE);
        }finally{Files.deleteIfExists(staged);}
        try {
            return new Report(complete,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(capture.bytes())),
                capture.rows(),capture.bytes().length,capture.unscoped());
        }catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    private static Capture read(Connection connection,String village,String publicationSchema)throws SQLException,IOException {
        var bytes=new ByteArrayOutputStream();int rows=0;boolean known=false;
        var unscoped=new ArrayList<String>();
        append(bytes,"{\"format\":1,\"village\":"+text(village)+",\"capturedAt\":"+text(Instant.now().toString())+
            ",\"membership\":\"current_recorded_beds_only\",\"unscoped_is_not_empty\":true}");
        var tables=new ArrayList<String>();
        try(var query=connection.prepareStatement("SELECT name FROM sqlite_schema WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name");var data=query.executeQuery()) {
            while(data.next()){tables.add(data.getString(1));}
        }
        for(String table:tables) {
            if(!table.matches("[a-z][a-z0-9_]*")){throw new IOException("Unknown table identifier in village snapshot.");}
            var columns=new ArrayList<String>();
            try(var query=connection.prepareStatement("PRAGMA table_info(\""+table+"\")");var data=query.executeQuery()) {
                while(data.next()){String name=data.getString("name");if(!name.matches("[a-z][a-z0-9_]*")){throw new IOException("Unknown column identifier.");}columns.add(name);}
            }
            Scope scope=scope(columns);
            if(scope==null){unscoped.add(table);append(bytes,"{\"table\":"+text(table)+",\"scope\":\"not_village_addressable\"}");continue;}
            String lengths=columns.stream().map(column->",length(\""+column+"\")").reduce("",String::concat);
            String schema=table.equals("village_event_journal") ? publicationSchema : "main";
            try(var query=connection.prepareStatement("SELECT *"+lengths+" FROM "+schema+".\""+table+"\" WHERE "+scope.predicate()+" ORDER BY rowid LIMIT "+(MAX_ROWS+1))) {
                for(int parameter=1;parameter<=scope.predicate().chars().filter(c->c=='?').count();parameter++){query.setString(parameter,village);}
                int count=0;
                try(var data=query.executeQuery()) {
                    while(data.next()) {
                        if(++rows>MAX_ROWS){throw new IOException("Village dump exceeds the exact row bound; no partial dump published.");}
                        count++;known=true;
                        var line=new StringBuilder("{\"table\":").append(text(table)).append(",\"scope\":").append(text(scope.code())).append(",\"record\":{");
                        for(int index=1;index<=columns.size();index++) {
                            if(data.getLong(index+columns.size())>MAX_BYTES){throw new IOException("Village field exceeds dump bound.");}
                            if(index>1){line.append(',');}line.append(text(columns.get(index-1))).append(':').append(value(data.getObject(index)));
                        }
                        append(bytes,line.append("}}").toString());
                    }
                }
                append(bytes,"{\"table\":"+text(table)+",\"scope\":"+text(scope.code())+",\"rows\":"+count+"}");
            }
        }
        if(!known){throw new IOException("No directly scoped records for that exact saved village key.");}
        return new Capture(bytes.toByteArray(),rows,List.copyOf(unscoped));
    }
    private static Scope scope(List<String> columns) {
        if(columns.contains("village_key")){return new Scope("village_key","village_key=?");}
        if(columns.contains("home_village")&&columns.contains("host_village")){return new Scope("trip_endpoint","home_village=? OR host_village=?");}
        if(columns.contains("plot_key")){return new Scope("recorded_plot_key","plot_key=? OR substr(plot_key,1,length(?)+1)=?||'|'");}
        if(columns.contains("bed_slot_key")){return new Scope("current_member_bed","bed_slot_key IN (SELECT bed_slot_key FROM village_keys WHERE village_key=?)");}
        if(columns.contains("identity_id")){return new Scope("current_member_identity","identity_id IN (SELECT identity_id FROM residents WHERE bed_slot_key IN (SELECT bed_slot_key FROM village_keys WHERE village_key=?))");}
        // Opaque/world-only journals cannot safely be assigned to a village from current membership.
        return null;
    }
    private static void append(ByteArrayOutputStream bytes,String line)throws IOException {
        byte[] next=(line+"\n").getBytes(StandardCharsets.UTF_8);
        if((long)bytes.size()+next.length>MAX_BYTES){throw new IOException("Village dump exceeds the exact byte bound; no partial dump published.");}
        bytes.write(next);
    }
    private static String value(Object value)throws IOException {
        if(value==null){return "{\"type\":\"null\"}";}
        if(value instanceof byte[] blob){return "{\"type\":\"blob_base64\",\"value\":"+text(Base64.getEncoder().encodeToString(blob))+"}";}
        String type=value instanceof Byte||value instanceof Short||value instanceof Integer||value instanceof Long?"integer":value instanceof Number?"real":"text";
        return "{\"type\":"+text(type)+",\"value\":"+text(value.toString())+"}";
    }
    private static String text(String value) {
        var out=new StringBuilder("\"");for(int i=0;i<value.length();i++) {
            char c=value.charAt(i);
            switch(c){case '"'->out.append("\\\"");case '\\'->out.append("\\\\");case '\n'->out.append("\\n");case '\r'->out.append("\\r");case '\t'->out.append("\\t");
                default->{if(c<32||Character.isSurrogate(c)){out.append(String.format(Locale.ROOT,"\\u%04x",(int)c));}else{out.append(c);}}}
        }return out.append('"').toString();
    }
}
