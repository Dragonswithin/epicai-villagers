package ai.epic.villagers.service;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerEventCursor;
import ai.epic.villagers.api.VillagerAcceptedGiftReceipt;
import ai.epic.villagers.api.VillagerAcceptedGiftReplay;
import ai.epic.villagers.api.VillagerGroundPickup;
import ai.epic.villagers.api.VillagerGiftReceipt;
import ai.epic.villagers.api.VillagerGiftReplay;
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
 * Stores confirmed gift deliveries for the original resident's private memory in a distinct
 * {@link VillagerPublicationJournal} stream. Its owning native settlement adapter supplies only
 * accepted delivery facts. Opening a menu, obtaining custody, or returning an item publishes
 * nothing. The sole server-thread owner closes the writer at shutdown. Minds may recover pages
 * after a restart or a missed callback regardless of who is currently online.
 */
final class VillagerGiftPublication implements AutoCloseable {
    private static final int WINDOW_FORMAT = 1;
    private static final int GROUND_FORMAT = 2;
    private final VillagerPublicationJournal journal;

    VillagerGiftPublication(final VillagerDatabase database) throws IOException {
        this.journal = new VillagerPublicationJournal(database, VillagerPublicationJournal.Stream.GIFT);
    }

    void delivered(final VillagerGiftReceipt receipt) throws IOException {
        delivered(VillagerAcceptedGiftReceipt.window(receipt));
    }

    void delivered(final VillagerAcceptedGiftReceipt receipt) throws IOException {
        this.journal.append(receipt.operationId(), receipt.worldId(), receipt.identityId().toString(), encode(receipt));
    }

    /** Marks an uncertain publication interval before further reads, without repeating any physical transfer. */
    void maintenance() throws IOException {
        this.journal.recoverGap();
    }

    ApiResult<VillagerGiftReplay> replay(final PluginKey holder, final Optional<VillagerEventCursor> after, final int limit) {
        var mixed = accepted(holder,after,limit);
        if (mixed.value().isEmpty()) return ApiResult.failure(mixed.outcome(),mixed.code(),mixed.message());
        var page = mixed.value().orElseThrow();
        var windows = page.receipts().stream().flatMap(receipt -> receipt.windowReceipt().stream()).toList();
        return ApiResult.success(new VillagerGiftReplay(windows,page.nextCursor(),page.highWater(),page.gaps()));
    }

    ApiResult<VillagerAcceptedGiftReplay> accepted(PluginKey holder, Optional<VillagerEventCursor> after, int limit) {
        if (!VillagerDispositionService.HOLDER.equals(holder)) {
            return ApiResult.failure(ApiOutcome.UNAUTHORIZED, "holder_not_allowed", "Only the private memory consumer may read gifts.");
        }
        if (after == null || limit < 1 || limit > VillagerPublicationJournal.CAPACITY) {
            return ApiResult.failure(ApiOutcome.INVALID, "invalid_replay_page", "A bounded gift replay page is required.");
        }
        try {
            final var page = this.journal.replay(after.map(VillagerEventCursor::sourceId), after.map(VillagerEventCursor::sequence).orElse(0L), limit);
            final var receipts = new ArrayList<VillagerAcceptedGiftReceipt>();
            var gaps = VillagerPrivateHistory.gaps(page, after, VillagerGiftReplay.Gap.class);
            for (var entry : page.entries()) { if (!entry.isGap()) { receipts.add(decode(entry)); } }
            return ApiResult.success(new VillagerAcceptedGiftReplay(receipts, new VillagerEventCursor(page.source(), page.next()), page.head(), gaps));
        } catch (IllegalArgumentException invalidCursor) {
            return ApiResult.failure(ApiOutcome.INVALID, "invalid_replay_cursor", "The cursor exceeds the confirmed gift history.");
        } catch (IOException unavailable) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "gift_replay_unavailable", "Original gift history cannot be verified.");
        }
    }

    private static byte[] encode(final VillagerAcceptedGiftReceipt receipt) throws IOException {
        final var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            boolean window = receipt.source() == VillagerAcceptedGiftReceipt.Source.WINDOW_CLOSE;
            out.writeInt(window ? WINDOW_FORMAT : GROUND_FORMAT);
            uuid(out, receipt.operationId());
            uuid(out, receipt.offerId());
            if (window) {
                uuid(out, receipt.windowCloseEvent().orElseThrow());
            } else {
                var pickup = receipt.groundPickup().orElseThrow();
                uuid(out, pickup.requestId().value());
                uuid(out, pickup.itemEntityId());
            }
            uuid(out, receipt.playerId());
            uuid(out, receipt.actorId().value());
            uuid(out, receipt.identityId());
            uuid(out, receipt.bodyId());
            uuid(out, receipt.worldId());
            out.writeLong(receipt.acceptedAt().getEpochSecond());
            out.writeInt(receipt.acceptedAt().getNano());
            out.writeInt(receipt.delivered().size());
            for (var line : receipt.delivered()) {
                out.writeUTF(line.item().value());
                out.writeInt(line.amount());
            }
        }
        return bytes.toByteArray();
    }

    private static VillagerAcceptedGiftReceipt decode(final VillagerPublicationJournal.Entry entry) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(entry.payload()))) {
            int format = in.readInt();
            if (format != WINDOW_FORMAT && format != GROUND_FORMAT) {
                throw new IOException("Unknown gift receipt format.");
            }
            final UUID operation = uuid(in), session = uuid(in), event = uuid(in);
            final UUID entity = format == GROUND_FORMAT ? uuid(in) : null;
            final UUID player = uuid(in);
            final var actor = new ActorId(uuid(in));
            final UUID character = uuid(in), body = uuid(in), world = uuid(in);
            final var accepted = Instant.ofEpochSecond(in.readLong(), in.readInt());
            final int count = in.readInt();
            if (count < 1 || count > in.available() / (Short.BYTES + Integer.BYTES)) {
                throw new IOException("Gift item count is inconsistent with its payload.");
            }
            final var lines = new ArrayList<ExchangeLine>();
            for (int index = 0; index < count; index++) {
                lines.add(new ExchangeLine(new ItemKey(in.readUTF()), in.readInt()));
            }
            if (in.available() != 0 || !entry.event().equals(operation) || !entry.world().equals(world)
                || !entry.subject().equals(character.toString())) {
                throw new IOException("Gift receipt attribution differs from its journal row.");
            }
            if (format == WINDOW_FORMAT) {
                return VillagerAcceptedGiftReceipt.window(new VillagerGiftReceipt(operation,session,event,player,actor,
                    character,body,world,accepted,lines));
            }
            if (count != 1) throw new IOException("An agreed ground gift has one original source.");
            var line = lines.getFirst();
            var pickup = new VillagerGroundPickup(new PickupRequestId(event), operation, entity, line.item(), line.amount());
            return new VillagerAcceptedGiftReceipt(operation,session,player,actor,character,body,world,accepted,lines,
                VillagerAcceptedGiftReceipt.Source.AGREED_GROUND_PICKUP, Optional.empty(), Optional.of(pickup));
        } catch (RuntimeException malformed) {
            throw new IOException("Unreadable gift receipt facts.", malformed);
        }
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
