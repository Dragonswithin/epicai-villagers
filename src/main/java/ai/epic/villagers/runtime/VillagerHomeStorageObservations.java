package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.villagers.api.VillagerHomeStorageObservation;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.logging.Logger;

/** Persistent firsthand knowledge. Public lookups read this journal, never a remote chest. Server-thread only. */
public final class VillagerHomeStorageObservations {
    private final VillagerPersonalStorageClaims claims;
    private final VillagerDatabase database;
    private final InventoryService inventory;
    private final Logger logger;
    private final Map<UUID, VillagerHomeStorageObservation> observed = new HashMap<>();
    private boolean readable;
    private long nextLook;
    private int cursor;

    VillagerHomeStorageObservations(VillagerPersonalStorageClaims claims, VillagerDatabase database, InventoryService inventory, Logger logger) {
        this.claims = claims; this.database = database; this.inventory = inventory; this.logger = logger;
        try {
            database.read(connection -> {
                try (var query = connection.prepareStatement("SELECT * FROM personal_storage_observations"); var row = query.executeQuery()) {
                    while (row.next()) {
                        UUID placement = UUID.fromString(row.getString("placement_id"));
                        var claim = claims.all().stream().filter(value -> value.placement().equals(placement)).findFirst();
                        if (claim.isEmpty()) continue;
                        byte[] payload = row.getBytes("contents");
                        if (!hash(payload).equals(row.getString("contents_hash"))
                            || !claim.get().identity().toString().equals(row.getString("identity_id"))
                            || !claim.get().world().toString().equals(row.getString("world_id"))) throw new IOException("Mismatched home observation original");
                        observed.put(placement, new VillagerHomeStorageObservation(claim.get().actor(), claim.get().identity(),
                            Instant.parse(row.getString("observed_at")), decode(payload)));
                    }
                }
                return null;
            });
            readable = claims.readable();
        } catch (IOException | RuntimeException failure) { logger.warning("Home storage knowledge is unavailable: " + failure.getMessage()); }
    }

    /** At most one prospective firsthand read per hundred ticks; Core itself requires native block reach. */
    void capture(long tick, VillagerResidentCapture capture) {
        if (!readable || !capture.complete() || capture.residents().isEmpty() || tick < nextLook) return;
        nextLook = tick + 100;
        look(capture.residents().get(Math.floorMod(cursor++, capture.residents().size())));
    }

    /** Called only from the runtime's server-thread pass or after its confirmed original transfer. */
    void look(VillagerResidentView view) {
        var claim = claims.forResident(view).filter(value -> value.state() == VillagerPersonalStorageClaims.State.OWNED);
        if (!readable || claim.isEmpty() || view.position() == null || !view.snapshot().bindingAvailable()) return;
        var own = claim.get();
        double dx = view.position().getX() - own.position().x(), dy = view.position().getY() - own.position().y(), dz = view.position().getZ() - own.position().z();
        if (dx * dx + dy * dy + dz * dz > 16) return;
        var original = new WorldActionRequestId(own.placement());
        var guard = inventory.placedStorage(VillagerOwnership.PLUGIN_KEY, view.actorId(), own.position(), original);
        if (!guard.value().orElse(false)) {
            if (guard.succeeded() && guard.value().filter(value -> !value).isPresent()) claims.retire(own);
            return;
        }
        String id = own.worldKey() + "@" + own.x() + "," + own.y() + "," + own.z();
        var read = inventory.container(VillagerOwnership.PLUGIN_KEY, view.actorId(), id);
        if (read.value().isEmpty()) return;
        var snapshot = read.value().get();
        var current = inventory.placedStorage(VillagerOwnership.PLUGIN_KEY, view.actorId(), own.position(), original);
        if (!current.value().orElse(false)) {
            if (current.succeeded() && current.value().filter(value -> !value).isPresent()) claims.retire(own);
            return;
        }
        // Every native slot, including explicit empty slots, is required. Partial never means empty.
        if (!snapshot.containerId().equals(id) || !snapshot.position().worldId().equals(own.world())
            || (int) Math.floor(snapshot.position().x()) != own.x() || (int) Math.floor(snapshot.position().y()) != own.y()
            || (int) Math.floor(snapshot.position().z()) != own.z() || snapshot.slots().size() != 27) return;
        var seen = new HashSet<Integer>();
        var counts = new TreeMap<String, Integer>();
        for (var slot : snapshot.slots()) {
            if (slot.slot() >= 27 || !seen.add(slot.slot())) return;
            slot.item().ifPresent(item -> counts.merge(item.key().value(), item.amount(), Math::addExact));
        }
        var observation = new VillagerHomeStorageObservation(view.actorId(), view.resident().identityId(), snapshot.capturedAt(), counts);
        try {
            byte[] payload = encode(counts);
            database.write(connection -> {
                try (var insert = connection.prepareStatement("INSERT INTO personal_storage_observations"
                    + "(placement_id,identity_id,world_id,observed_at,contents,contents_hash) VALUES(?,?,?,?,?,?)"
                    + " ON CONFLICT(placement_id) DO UPDATE SET observed_at=excluded.observed_at,contents=excluded.contents,contents_hash=excluded.contents_hash")) {
                    insert.setString(1, own.placement().toString()); insert.setString(2, own.identity().toString());
                    insert.setString(3, own.world().toString()); insert.setString(4, observation.observedAt().toString());
                    insert.setBytes(5, payload); insert.setString(6, hash(payload)); insert.executeUpdate();
                }
            });
            observed.put(own.placement(), observation);
        } catch (IOException failure) { logger.warning("Home storage observation was not retained: " + failure.getMessage()); }
    }

    /** Validates the current roster character and its unchanged ownership; this performs no world or inventory read. */
    public ApiResult<VillagerHomeStorageObservation> lastObserved(VillagerResident current) {
        var claim = claims.forResident(current).filter(value -> value.state() == VillagerPersonalStorageClaims.State.OWNED);
        if (!readable || claim.isEmpty()) return unknown();
        var observation = observed.get(claim.get().placement());
        return observation != null && observation.actorId().equals(current.actorId()) && observation.identityId().equals(current.identityId())
            ? ApiResult.success(observation) : unknown();
    }

    private static ApiResult<VillagerHomeStorageObservation> unknown() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "home_storage_unknown", "No complete firsthand observation of this character's own unchanged home chest is known.");
    }

    private static byte[] encode(Map<String, Integer> counts) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(counts.size());
            for (var entry : new TreeMap<>(counts).entrySet()) { out.writeUTF(entry.getKey()); out.writeInt(entry.getValue()); }
        }
        return bytes.toByteArray();
    }

    private static Map<String, Integer> decode(byte[] payload) throws IOException {
        if (payload.length > 8192) throw new IOException("Oversized home observation");
        try (var in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int count = in.readInt();
            if (count < 0 || count > 27) throw new IOException("Invalid home observation length");
            var result = new TreeMap<String, Integer>();
            for (int i = 0; i < count; i++) if (result.put(in.readUTF(), in.readInt()) != null) throw new IOException("Duplicate home observation material");
            if (in.read() != -1) throw new IOException("Trailing home observation data");
            return result;
        }
    }

    private static String hash(byte[] payload) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
