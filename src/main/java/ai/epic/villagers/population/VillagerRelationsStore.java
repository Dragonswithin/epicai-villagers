package ai.epic.villagers.population;

import ai.epic.core.api.PluginKey;
import ai.epic.villagers.api.VillagerPastime;
import ai.epic.villagers.api.VillagerRelations;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Keeps characters' friends and pastimes (Villagers API 3.3) in the {@code relations} table of {@link VillagerDatabase},
 * one row per character, and whom each likes and dislikes (API 3.8) in {@code relation_standing}, one row a person.
 * Complete actual-met player UUID sets (3.19) live in {@code relation_met_players}; a missing or
 * invalid row means UNKNOWN, while a valid empty row certifies complete coverage with no meetings.
 * Leisure, standing and greeting policy read the immutable whole relations in memory.
 *
 * <p>{@link #load} reads every row once at startup, dropping rows of characters no longer in the roster, friends no
 * longer in it, and pastime names this build does not know. {@link #set} replaces a character's row in one write and
 * only then updates memory, so a failed write leaves both as they were. {@link #of} answers
 * {@link VillagerRelations#NONE} for a character with no row. {@link #forget} drops a retired character (its death,
 * replacement or removal); a friend that has retired stays in its friends' rows and is passed over by the reader.
 * {@link #none} keeps everything in memory only, for tests. Server-thread only.</p>
 */
public class VillagerRelationsStore {
    private static final String LIKED_RESIDENT = "liked_resident";
    private static final String DISLIKED_RESIDENT = "disliked_resident";
    private static final String LIKED_PLAYER = "liked_player";
    private static final String DISLIKED_PLAYER = "disliked_player";
    private final VillagerDatabase database;
    private final Map<UUID, VillagerRelations> byIdentity = new HashMap<>();
    private final Set<UUID> recognitionUncertain=new java.util.HashSet<>();

    /**
     * @param database the open database, or null for {@link #none}
     */
    public VillagerRelationsStore(final VillagerDatabase database) {
        this.database = database;
    }

    /** @return a store that keeps nothing on disk */
    public static VillagerRelationsStore none() {
        return new VillagerRelationsStore(null);
    }

    /**
     * Reads every stored row of the given characters.
     *
     * @param living the identities in the roster; rows of anyone else are deleted
     * @throws IOException when the table cannot be read or cleaned
     */
    public void load(final Set<UUID> living) throws IOException {
        this.byIdentity.clear();
        if (this.database == null) {
            return;
        }
        final List<String> stale = new ArrayList<>();
        this.database.read(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT identity_id, friends, pastimes FROM relations");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    final String key = row.getString("identity_id");
                    final UUID identity = parse(key);
                    if (identity == null || !living.contains(identity)) {
                        stale.add(key);
                        continue;
                    }
                    final List<UUID> friends = split(row.getString("friends")).stream().map(VillagerRelationsStore::parse)
                        .filter(friend -> friend != null && living.contains(friend) && !friend.equals(identity)).distinct()
                        .limit(ai.epic.villagers.api.VillagerRelationsService.MAX_FRIENDS).toList();
                    final List<VillagerPastime> pastimes = split(row.getString("pastimes")).stream().map(VillagerRelationsStore::pastime)
                        .filter(java.util.Objects::nonNull).distinct().limit(ai.epic.villagers.api.VillagerRelationsService.MAX_PASTIMES).toList();
                    this.byIdentity.put(identity, VillagerRelations.of(friends, pastimes));
                }
            }
            final Map<UUID, Map<String, Set<UUID>>> standing = new HashMap<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT identity_id, kind, other_id FROM relation_standing");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    final UUID identity = parse(row.getString("identity_id"));
                    final UUID other = parse(row.getString("other_id"));
                    if (identity != null && other != null && this.byIdentity.containsKey(identity)) {
                        standing.computeIfAbsent(identity, ignored -> new HashMap<>())
                            .computeIfAbsent(row.getString("kind"), ignored -> new java.util.LinkedHashSet<>()).add(other);
                    }
                }
            }
            standing.forEach((identity, kinds) -> {
                final VillagerRelations kept = this.byIdentity.get(identity);
                try {
                    this.byIdentity.put(identity, VillagerRelations.of(kept.friends(), kept.pastimes(), new ai.epic.villagers.api.VillagerStanding(
                        kinds.getOrDefault(LIKED_RESIDENT, Set.of()), kinds.getOrDefault(DISLIKED_RESIDENT, Set.of()),
                        kinds.getOrDefault(LIKED_PLAYER, Set.of()), kinds.getOrDefault(DISLIKED_PLAYER, Set.of()))));
                } catch (IllegalArgumentException unreadable) {
                    // A stored standing this build would not accept is dropped: the character keeps its friends and pastimes.
                }
            });
            try(var query=connection.prepareStatement("SELECT identity_id,players FROM relation_met_players");var row=query.executeQuery()) {
                while(row.next()) {
                    final UUID identity=parse(row.getString(1));
                    if(identity==null || !living.contains(identity)) { stale.add(row.getString(1));continue; }
                    final var known=this.byIdentity.get(identity);
                    if(known==null) { continue; } // A detached row is not a completeness certificate.
                    final var values=split(row.getString(2));
                    final var players=new java.util.HashSet<UUID>();
                    boolean valid=values.size()<=ai.epic.villagers.api.VillagerRelationsService.MAX_MET_PLAYERS;
                    for(String value:values) {
                        final var player=parse(value);
                        if(player==null || !players.add(player)) { valid=false;break; }
                    }
                    if(valid) { this.byIdentity.put(identity,known.withMetPlayers(java.util.Optional.of(players))); }
                    // Malformed/oversized evidence remains UNKNOWN, never a truncated stranger certificate.
                }
            }
            return null;
        });
        if (!stale.isEmpty()) {
            this.database.write(connection -> {
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM relations WHERE identity_id = ?")) {
                    for (String key : stale) {
                        delete.setString(1, key);
                        delete.addBatch();
                    }
                    delete.executeBatch();
                }
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM relation_standing WHERE identity_id = ?")) {
                    for (String key : stale) {
                        delete.setString(1, key);
                        delete.addBatch();
                    }
                    delete.executeBatch();
                }
                try(var delete=connection.prepareStatement("DELETE FROM relation_met_players WHERE identity_id = ?")) {
                    for(String key:stale) { delete.setString(1,key);delete.addBatch(); }delete.executeBatch();
                }
            });
        }
    }

    /**
     * Replaces a character's row.
     *
     * @param identityId the character
     * @param relations its friends and pastimes; {@link VillagerRelations#NONE} deletes the row
     * @param setBy the plugin that set them
     * @throws IOException when the row cannot be written; nothing changes then
     */
    public void set(final UUID identityId, final VillagerRelations relations, final PluginKey setBy) throws IOException {
        try {
        if (this.database != null) {
            this.database.write(connection -> {
                try (PreparedStatement clear = connection.prepareStatement("DELETE FROM relations WHERE identity_id = ?")) {
                    clear.setString(1, identityId.toString());
                    clear.executeUpdate();
                }
                try (PreparedStatement clear = connection.prepareStatement("DELETE FROM relation_standing WHERE identity_id = ?")) {
                    clear.setString(1, identityId.toString());
                    clear.executeUpdate();
                }
                try(var clear=connection.prepareStatement("DELETE FROM relation_met_players WHERE identity_id = ?")) {
                    clear.setString(1,identityId.toString());clear.executeUpdate();
                }
                if(relations.metPlayers().isPresent()) {
                    try(var insert=connection.prepareStatement("INSERT INTO relation_met_players(identity_id,players) VALUES(?,?)")) {
                        insert.setString(1,identityId.toString());insert.setString(2,String.join(",",relations.metPlayers().orElseThrow().stream().map(UUID::toString).sorted().toList()));
                        insert.executeUpdate();
                    }
                }
                try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO relation_standing (identity_id, kind, other_id) VALUES (?, ?, ?)")) {
                    final ai.epic.villagers.api.VillagerStanding standing = relations.standing();
                    for (Map.Entry<String, Set<UUID>> kind : Map.of(LIKED_RESIDENT, standing.likedResidents(), DISLIKED_RESIDENT,
                        standing.dislikedResidents(), LIKED_PLAYER, standing.likedPlayers(), DISLIKED_PLAYER, standing.dislikedPlayers()).entrySet()) {
                        for (UUID other : kind.getValue()) {
                            insert.setString(1, identityId.toString());
                            insert.setString(2, kind.getKey());
                            insert.setString(3, other.toString());
                            insert.addBatch();
                        }
                    }
                    insert.executeBatch();
                }
                if (!relations.empty()) {
                    try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO relations (identity_id, friends, pastimes, set_by) VALUES (?, ?, ?, ?)")) {
                        insert.setString(1, identityId.toString());
                        insert.setString(2, String.join(",", relations.friends().stream().map(UUID::toString).toList()));
                        insert.setString(3, String.join(",", relations.pastimes().stream().map(Enum::name).toList()));
                        insert.setString(4, setBy.value());
                        insert.executeUpdate();
                    }
                }
            });
        }
        }catch(IOException failure) {
            this.recognitionUncertain.add(identityId);
            throw failure;
        }
        this.recognitionUncertain.remove(identityId);
        if (relations.empty()) {
            this.byIdentity.remove(identityId);
        } else {
            this.byIdentity.put(identityId, relations);
        }
    }

    /**
     * @param identityId the character
     * @return its relations, or {@link VillagerRelations#NONE}
     */
    public VillagerRelations of(final UUID identityId) {
        final var stored=this.byIdentity.getOrDefault(identityId, VillagerRelations.NONE);
        return this.recognitionUncertain.contains(identityId) ? stored.withMetPlayers(java.util.Optional.empty()) : stored;
    }

    /**
     * Forgets a retired character.
     *
     * @param identityId the character
     * @throws IOException when its row cannot be deleted; memory forgets it anyway
     */
    public void forget(final UUID identityId) throws IOException {
        final boolean held = this.byIdentity.remove(identityId) != null;
        if (held && this.database != null) {
            this.database.write(connection -> {
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM relations WHERE identity_id = ?")) {
                    delete.setString(1, identityId.toString());
                    delete.executeUpdate();
                }
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM relation_standing WHERE identity_id = ?")) {
                    delete.setString(1, identityId.toString());
                    delete.executeUpdate();
                }
                try(var delete=connection.prepareStatement("DELETE FROM relation_met_players WHERE identity_id = ?")) {
                    delete.setString(1,identityId.toString());delete.executeUpdate();
                }
            });
        }
    }

    private static List<String> split(final String joined) {
        return joined == null || joined.isBlank() ? List.of() : Arrays.stream(joined.split(",")).map(String::trim).toList();
    }

    private static VillagerPastime pastime(final String name) {
        try {
            return VillagerPastime.valueOf(name);
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }

    private static UUID parse(final String identity) {
        try {
            return UUID.fromString(identity);
        } catch (IllegalArgumentException | NullPointerException malformed) {
            return null;
        }
    }
}
