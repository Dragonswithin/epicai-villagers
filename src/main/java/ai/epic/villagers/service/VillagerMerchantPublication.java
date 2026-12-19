package ai.epic.villagers.service;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerEventCursor;
import ai.epic.villagers.api.VillagerMerchantReceipt;
import ai.epic.villagers.api.VillagerMerchantReplay;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;

/**
 * Retains original confirmed sale results on a dedicated private database stream. Publication
 * uses the physical operation ID and both sides of the settled native bill. The server-thread
 * owner can reopen a pending original without the player or actor loaded. Public village or
 * resident listeners never receive these private receipts.
 */
public final class VillagerMerchantPublication implements AutoCloseable {
    // All v1 deeds were resident-carried. Preserve their original bytes and replay hash.
    private static final int CARRIED_FORMAT = 1;
    private static final int STORE_FORMAT = 2;
    private final VillagerPublicationJournal journal;

    VillagerMerchantPublication(final VillagerDatabase database) throws IOException {
        this.journal = new VillagerPublicationJournal(database, VillagerPublicationJournal.Stream.MERCHANT);
    }

    void delivered(final VillagerMerchantReceipt receipt) throws IOException {
        this.journal.append(receipt.operationId(), receipt.worldId(), receipt.identityId().toString(), encode(receipt));
    }

    /** Marks an uncertain publication interval before further reads, without repeating any physical transfer. */
    void maintenance() throws IOException {
        this.journal.recoverGap();
    }

    ApiResult<VillagerMerchantReplay> replay(final PluginKey holder, final Optional<VillagerEventCursor> after, final int limit) {
        if (!VillagerDispositionService.HOLDER.equals(holder)) {
            return ApiResult.failure(ApiOutcome.UNAUTHORIZED, "holder_not_allowed", "Only the private memory consumer may read merchants.");
        }
        if (after == null || limit < 1 || limit > VillagerPublicationJournal.CAPACITY) {
            return ApiResult.failure(ApiOutcome.INVALID, "invalid_replay_page", "A bounded merchant replay page is required.");
        }
        try {
            final var page = this.journal.replay(after.map(VillagerEventCursor::sourceId), after.map(VillagerEventCursor::sequence).orElse(0L), limit);
            final var receipts = new ArrayList<VillagerMerchantReceipt>();
            var gaps = VillagerPrivateHistory.gaps(page, after, VillagerMerchantReplay.Gap.class);
            for (var entry : page.entries()) { if (!entry.isGap()) { receipts.add(decode(entry)); } }
            return ApiResult.success(new VillagerMerchantReplay(receipts, new VillagerEventCursor(page.source(), page.next()), page.head(), gaps));
        } catch (IllegalArgumentException invalidCursor) {
            return ApiResult.failure(ApiOutcome.INVALID, "invalid_replay_cursor", "The cursor exceeds the confirmed merchant history.");
        } catch (IOException unavailable) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "merchant_replay_unavailable", "Original merchant history cannot be verified.");
        }
    }

    private static byte[] encode(final VillagerMerchantReceipt receipt) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(receipt.source() == VillagerMerchantReceipt.StockSource.RESIDENT_CARRIED ? CARRIED_FORMAT : STORE_FORMAT);
            uuid(out, receipt.operationId());
            uuid(out, receipt.sessionId());
            uuid(out, receipt.playerId());
            uuid(out, receipt.actorId().value());
            uuid(out, receipt.identityId());
            uuid(out, receipt.bodyId());
            uuid(out, receipt.worldId());
            out.writeLong(receipt.settledAt().getEpochSecond());
            out.writeInt(receipt.settledAt().getNano());
            out.writeInt(receipt.playerPaid().size());
            for (var line : receipt.playerPaid()) {
                line(out, line);
            }
            line(out, receipt.playerReceived());
        }
        return bytes.toByteArray();
    }

    /** Decodes an already checksum-verified stored receipt, checking its original journal attribution. */
    public static VillagerMerchantReceipt decodeOriginal(UUID operation, UUID world, UUID character, byte[] payload)
            throws IOException {
        return decode(new VillagerPublicationJournal.Entry(0, operation, world, character.toString(), payload, ""));
    }

    private static VillagerMerchantReceipt decode(final VillagerPublicationJournal.Entry entry) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(entry.payload()))) {
            int format = in.readInt();
            if (format != CARRIED_FORMAT && format != STORE_FORMAT) {
                throw new IOException("Unknown merchant receipt format.");
            }
            final UUID operation = uuid(in), session = uuid(in), player = uuid(in);
            final var actor = new ActorId(uuid(in));
            final UUID character = uuid(in), body = uuid(in), world = uuid(in);
            final var accepted = Instant.ofEpochSecond(in.readLong(), in.readInt());
            final int count = in.readInt();
            if (count < 1 || count > 2) {
                throw new IOException("Merchant price count is inconsistent with its payload.");
            }
            final var lines = new ArrayList<ExchangeLine>();
            for (int index = 0; index < count; index++) {
                lines.add(new ExchangeLine(new ItemKey(in.readUTF()), in.readInt()));
            }
            var result = new ExchangeLine(new ItemKey(in.readUTF()), in.readInt());
            if (in.available() != 0 || !entry.event().equals(operation) || !entry.world().equals(world)
                || !entry.subject().equals(character.toString())) {
                throw new IOException("Merchant receipt attribution differs from its journal row.");
            }
            return new VillagerMerchantReceipt(operation, session, player, actor, character, body, world, accepted, lines, result,
                format == CARRIED_FORMAT ? VillagerMerchantReceipt.StockSource.RESIDENT_CARRIED : VillagerMerchantReceipt.StockSource.VILLAGE_STORE);
        } catch (RuntimeException malformed) {
            throw new IOException("Unreadable merchant receipt facts.", malformed);
        }
    }

    private static void line(DataOutputStream out, ExchangeLine line) throws IOException {
        out.writeUTF(line.item().value());
        out.writeInt(line.amount());
    }

    private static void uuid(final DataOutputStream out, final UUID value) throws IOException {
        out.writeLong(value.getMostSignificantBits());
        out.writeLong(value.getLeastSignificantBits());
    }

    private static UUID uuid(final DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }

    @Override public void close() throws IOException {
        this.journal.close();
    }
}
