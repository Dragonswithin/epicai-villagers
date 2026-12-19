package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.trade.ExchangeEconomy;
import ai.epic.core.api.trade.PlayerMerchantWindow;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.*;
import java.util.*;

/**
 * Retains the immutable player, actor/body, village chests, price, expiry and market choice
 * before a store sale can move a physical item. The server-thread dispatcher advances these
 * rows. A reopened order uses the original Core submission keys for all physical observations.
 * A village chest and a different incarnation of the same resident cannot inherit an order.
 */
final class VillagerStoreSaleOrders {
    /** A window is attempted once. Unknown market or custody evidence keeps the order in review. */
    enum Phase { FETCHING, OPENING, RETURNING, SOLD, REVIEW, DONE }

    /** Original signed authorization plus its physical sources in their original order. */
    record Plan(VillagerPlayerItemAuthority.Intent intent, ExchangeEconomy economy, VillagerStoreSaleCargo cargo) {
        Plan {
            Objects.requireNonNull(intent);
            Objects.requireNonNull(economy);
            Objects.requireNonNull(cargo);
            var offer = cargo.offer();
            if (!offer.session().equals(intent.offer()) || !offer.actor().equals(intent.actor())
                    || !offer.character().equals(intent.character()) || !offer.body().equals(intent.body())
                    || !offer.world().equals(intent.world()) || !offer.worldKey().equals(intent.worldKey())
                    || !offer.player().equals(intent.player()) || !offer.expiresAt().equals(intent.expiresAt())) {
                throw new IllegalArgumentException("A stored chest plan belongs to the original offer parties.");
            }
        }

        static Plan of(VillagerPlayerItemAuthority.Intent intent, ExchangeEconomy economy, List<VillagerStoreStock.Fetch> fetches)
                throws IOException {
            var proposal = VillagerMerchantTerms.decode(intent.exactTerms());
            if (!(proposal.action() instanceof VillagerRequestAction.SellFromStore)
                    || intent.act() != VillagerPlayerItemAuthority.Act.MERCHANT_RESULT
                    || !intent.actor().equals(proposal.actorId()) || !intent.character().equals(proposal.identityId())
                    || !intent.player().equals(proposal.playerId()) || !intent.holder().equals(proposal.holder())) {
                throw new IOException("Store offer disagrees with its original request.");
            }
            var recipe = VillagerMerchantTerms.recipe(proposal).orElseThrow(() -> new IOException("Unrepresentable store recipe."));
            var offer = new PlayerMerchantWindow.Offer(VillagerOwnership.PLUGIN_KEY,intent.offer(),intent.actor(),intent.character(),
                intent.body(),intent.world(),intent.worldKey(),intent.player(),intent.expiresAt(),"Trade with resident",
                recipe.inputs(),recipe.output());
            return new Plan(intent,economy,new VillagerStoreSaleCargo(offer,fetches));
        }
    }

    /** Only a genuine bound Core result supplies the original take. It survives subsequent repair and cleanup. */
    record Order(Plan original, Phase phase, Optional<UUID> take) {
        Order {
            Objects.requireNonNull(original);
            Objects.requireNonNull(phase);
            Objects.requireNonNull(take);
            if (phase == Phase.SOLD && take.isEmpty()
                    || (phase == Phase.FETCHING || phase == Phase.OPENING || phase == Phase.RETURNING) && take.isPresent()) {
                throw new IllegalArgumentException("Inconsistent original sale result.");
            }
        }
    }

    private final VillagerDatabase database;

    VillagerStoreSaleOrders(VillagerDatabase database) { this.database = Objects.requireNonNull(database); }

    /** An equal originally persisted plan can be observed again without re-admitting a physical movement. */
    boolean prepare(Plan plan) throws IOException {
        var original = encode(plan);
        var digest = VillagerPlayerItemAuthorityCodec.hash(original);
        final boolean[] accepted = {false};
        database.writeDurable(c -> {
            try (var insert = c.prepareStatement("INSERT OR IGNORE INTO store_merchant_orders "
                    + "(session_id,world_id,identity_id,phase,take_id,original,original_sha) VALUES(?,?,?,'FETCHING',NULL,?,?)")) {
                insert.setString(1,plan.intent().offer().toString());
                insert.setString(2,plan.intent().world().toString());
                insert.setString(3,plan.intent().character().toString());
                insert.setBytes(4,original);
                insert.setString(5,digest);
                insert.executeUpdate();
            }
            try (var select = c.prepareStatement("SELECT original_sha,phase FROM store_merchant_orders WHERE session_id=?")) {
                select.setString(1,plan.intent().offer().toString());
                try (var row = select.executeQuery()) {
                    accepted[0] = row.next() && digest.equals(row.getString(1)) && Phase.FETCHING.name().equals(row.getString(2));
                }
            }
        });
        return accepted[0];
    }

    List<Order> active() throws IOException {
        return database.read(c -> {
            var orders = new ArrayList<Order>();
            try (var select = c.prepareStatement("SELECT session_id,world_id,identity_id,original,original_sha,phase,take_id "
                    + "FROM store_merchant_orders WHERE phase<>'DONE' ORDER BY rowid"); var row = select.executeQuery()) {
                while (row.next()) {
                    var plan = decode(row.getBytes(4), row.getString(5));
                    if (!plan.intent().offer().toString().equals(row.getString(1))
                            || !plan.intent().world().toString().equals(row.getString(2))
                            || !plan.intent().character().toString().equals(row.getString(3))) {
                        throw new IOException("Store order party or session disagrees with its durable original.");
                    }
                    orders.add(new Order(plan,Phase.valueOf(row.getString(6)),Optional.ofNullable(row.getString(7)).map(UUID::fromString)));
                }
            }
            return List.copyOf(orders);
        });
    }

    Order advance(Order original, Phase next, Optional<UUID> take) throws IOException {
        boolean allowed = switch (original.phase()) {
            case FETCHING -> next == Phase.OPENING || next == Phase.RETURNING || next == Phase.REVIEW;
            case OPENING -> next == Phase.SOLD || next == Phase.RETURNING || next == Phase.REVIEW;
            case RETURNING, SOLD -> next == Phase.DONE || next == Phase.REVIEW;
            // Only an order with no admitted result take may leave review, and only to give its goods back.
            case REVIEW -> next == Phase.RETURNING && original.take().isEmpty();
            case DONE -> false;
        };
        if (!allowed || next != Phase.SOLD && !original.take().equals(take)) {
            throw new IOException("Invalid transition for the original store sale.");
        }
        var updated = new Order(original.original(),next,take);
        database.writeDurable(c -> {
            try (var update = c.prepareStatement("UPDATE store_merchant_orders SET phase=?,take_id=? "
                    + "WHERE session_id=? AND original_sha=? AND phase=? AND take_id IS ?")) {
                update.setString(1,next.name());
                update.setString(2,take.map(UUID::toString).orElse(null));
                update.setString(3,original.original().intent().offer().toString());
                update.setString(4,VillagerPlayerItemAuthorityCodec.hash(encode(original.original())));
                update.setString(5,original.phase().name());
                update.setString(6,original.take().map(UUID::toString).orElse(null));
                if (update.executeUpdate() != 1) { throw new IOException("Original store sale phase changed."); }
            }
        });
        return updated;
    }

    private static byte[] encode(Plan plan) throws IOException {
        var original = VillagerPlayerItemAuthorityCodec.encode(plan.intent());
        var raw = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(raw)) {
            out.writeInt(1); out.writeInt(original.length); out.write(original);
            out.writeUTF(plan.economy().name());
            out.writeInt(plan.cargo().plan().size());
            for (var fetch : plan.cargo().plan()) {
                var chest = fetch.chest();
                out.writeDouble(chest.x()); out.writeDouble(chest.y()); out.writeDouble(chest.z());
                out.writeFloat(chest.yaw()); out.writeFloat(chest.pitch());
                out.writeInt(fetch.amount());
            }
        }
        return raw.toByteArray();
    }

    private static Plan decode(byte[] raw, String sha) throws IOException {
        if (raw == null || raw.length > 300000 || !VillagerPlayerItemAuthorityCodec.hash(raw).equals(sha)) {
            throw new IOException("Unreadable original store sale.");
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(raw))) {
            if (in.readInt() != 1) { throw new IOException("Unknown original store sale version."); }
            int length = in.readInt();
            if (length <= 0 || length > 270000 || length > in.available()) { throw new IOException("Invalid original authority length."); }
            var auth = in.readNBytes(length);
            var intent = VillagerPlayerItemAuthorityCodec.decode(auth,VillagerPlayerItemAuthorityCodec.hash(auth));
            var economy = ExchangeEconomy.valueOf(in.readUTF());
            var proposal = VillagerMerchantTerms.decode(intent.exactTerms());
            var output = VillagerMerchantTerms.recipe(proposal).orElseThrow().output();
            int count = in.readInt();
            if (count < 1 || count > output.amount() || count > 1024) { throw new IOException("Invalid original store source count."); }
            var sources = new ArrayList<VillagerStoreStock.Fetch>(count);
            for (int i = 0; i < count; i++) {
                var chest = new WorldPosition(intent.world(),intent.worldKey(),in.readDouble(),in.readDouble(),in.readDouble(),
                    in.readFloat(),in.readFloat());
                sources.add(new VillagerStoreStock.Fetch(chest,output.item(),in.readInt()));
            }
            var result = Plan.of(intent,economy,sources);
            if (in.available() != 0 || !Arrays.equals(raw,encode(result))) { throw new IOException("Noncanonical original store offer."); }
            return result;
        } catch (IllegalArgumentException | NoSuchElementException bad) { throw new IOException("Invalid original store offer.",bad); }
    }
}
