package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.world.*;
import java.io.IOException;
import java.util.*;
import java.util.function.BiPredicate;

/** Verifies every current durable observation against the original owner request and native body.
 * The server-thread coordinator keeps a bounded set of decoded immutable receipts; authority still
 * comes from a fresh journal read, full byte comparison or hash validation, original identity and all
 * current observations. The journal can reuse an immutable verified payload from this same
 * bounded store. Only previously successful structural request equality is reused, and
 * only for the identical parent request object and freshly verified receipt bytes. Stopping the
 * coordinator discards both the decodes and those comparisons. The encoded payload budget bounds
 * retained source data and the entry ceiling separately bounds the number of small decoded trees.
 * {@link #verified(UUID)} pairs a receipt with the exact committed journal entry it was checked
 * against, so {@link VillagerTreeFellingTasks#completed(Verified)} can close that task without
 * repeating the read while the entry is still the installed one.
 * Native drops remain world evidence and never become stock credit.
 */
final class VillagerTreeFellingEvidence implements VillagerTreeReplanting.Confirmation {
    private final VillagerTreeFellingTasks tasks;
    /** Decodes the stored native format after the journal has verified its bytes. */
    @FunctionalInterface
    interface Decoder {
        TreeFellingReceipt decode(byte[] payload) throws IOException;
    }

    /**
     * How many decoded receipts are kept, and their stored bytes at most. Live 2026-12-01 on the test server about 395 open
     * fellings held 938 receipts (2.2 MB); at 128 and 1 MiB every pass decoded them again, about 14% of the server
     * thread with the request comparisons it repeats (Core JFR, 240 s).
     */
    static final int MAX_DECODED_OBSERVATIONS = 4_096;
    static final int MAX_RETAINED_PAYLOAD_BYTES = 16 << 20;
    private int retainedPayloadBytes;
    private final LinkedHashMap<VillagerTreeFellingTasks.ObservationKey, Decoded> decoded = new LinkedHashMap<>(16, 0.75f, true);

    /** Original native bytes and the exact immutable parent request against which they were checked. */
    private record Decoded(VillagerTreeFellingTasks.Observation source, TreeFellingReceipt receipt,
                           TreeFellingRequest matchedRequest) {}

    private final Decoder decoder;
    private final BiPredicate<TreeFellingRequest, TreeFellingRequest> sameRequest;

    VillagerTreeFellingEvidence(VillagerTreeFellingTasks tasks) {
        this(tasks, VillagerTreeReceiptCodec::decode);
    }

    VillagerTreeFellingEvidence(VillagerTreeFellingTasks tasks, Decoder decoder) {
        this(tasks, decoder, TreeFellingRequest::equals);
    }

    VillagerTreeFellingEvidence(VillagerTreeFellingTasks tasks, Decoder decoder,
                               BiPredicate<TreeFellingRequest, TreeFellingRequest> sameRequest) {
        this.sameRequest = Objects.requireNonNull(sameRequest);
        this.tasks = Objects.requireNonNull(tasks);
        this.decoder = Objects.requireNonNull(decoder);
    }
    boolean retain(UUID task,TreeFellingReceipt receipt) {
        try{return this.tasks.observe(task,receipt.requestId().value(),VillagerTreeReceiptCodec.FORMAT,VillagerTreeReceiptCodec.encode(receipt));}
        catch(IOException|RuntimeException unavailable){this.tasks.review(task);return false;}
    }
    /** A receipt and the committed journal entry whose request, body and Core ID it was verified against. */
    record Verified(VillagerTreeFellingTasks.Entry parent, TreeFellingReceipt receipt) {
        Verified {
            Objects.requireNonNull(parent);
            Objects.requireNonNull(receipt);
        }
    }

    Optional<TreeFellingReceipt> receipt(UUID task) {
        return verified(task).map(Verified::receipt);
    }

    /** One journal read. A failed check sends the task to review, replacing its entry, and returns empty. */
    Optional<Verified> verified(UUID task) {
        return this.tasks.get(task).flatMap(parent -> receipt(parent).map(read -> new Verified(parent, read)));
    }
    private Optional<TreeFellingReceipt> receipt(VillagerTreeFellingTasks.Entry parent) {
        var task = parent.intent().task();
        var observations = this.tasks.observations(task, key -> {
            var previous = this.decoded.get(key);
            return previous == null ? null : previous.source();
        });
        if (observations.isEmpty() || observations.orElseThrow().isEmpty()) {
            forget(task);
            return Optional.empty();
        }
        TreeFellingReceipt found = null;
        try {
            for (var observation : observations.orElseThrow()) {
                var key = observation.key();
                if (!key.codec().equals(VillagerTreeReceiptCodec.FORMAT)) continue;
                Decoded prior = this.decoded.get(key);
                boolean same = prior != null && observation == prior.source();
                var read = same ? prior.receipt() : this.decoder.decode(observation.payload());
                boolean requestAlreadyMatched = same && prior.matchedRequest() == parent.request();
                if ((!requestAlreadyMatched && !this.sameRequest.test(read.request(), parent.request()))
                        || !matchesNativeIdentityAndCells(parent, read) || !read.requestId().value().equals(key.coreId())
                        || found != null && !VillagerTreeReceiptCodec.sameOutcome(found, read)) {
                    forget(task);
                    this.tasks.review(task);
                    return Optional.empty();
                }
                if (!requestAlreadyMatched && observation.payloadSize() <= MAX_RETAINED_PAYLOAD_BYTES) {
                    var replaced = this.decoded.put(key, new Decoded(observation, read, parent.request()));
                    if (replaced != null) this.retainedPayloadBytes -= replaced.source().payloadSize();
                    this.retainedPayloadBytes += observation.payloadSize();
                    while (this.retainedPayloadBytes > MAX_RETAINED_PAYLOAD_BYTES
                            || this.decoded.size() > MAX_DECODED_OBSERVATIONS) {
                        this.retainedPayloadBytes -= this.decoded.pollFirstEntry().getValue().source().payloadSize();
                    }
                }
                found = read;
            }
        } catch (IOException | RuntimeException corrupt) {
            forget(task);
            this.tasks.review(task);
            return Optional.empty();
        }
        return Optional.ofNullable(found);
    }

    private void forget(UUID task) {
        for (var entries = this.decoded.values().iterator(); entries.hasNext();) {
            var observation = entries.next().source();
            if (observation.key().task().equals(task)) {
                entries.remove();
                this.retainedPayloadBytes -= observation.payloadSize();
            }
        }
    }

    /** Release immutable receipts when the owning forest coordinator stops. */
    void clear() {
        this.decoded.clear();
        this.retainedPayloadBytes = 0;
    }
    private static boolean matchesNativeIdentityAndCells(VillagerTreeFellingTasks.Entry parent, TreeFellingReceipt receipt) {
        return receipt.requestId().equals(parent.expectedId())
            && receipt.originalBody().equals(ActorProviderKey.paperMannequin(parent.intent().body()))
            && receipt.cells().stream().noneMatch(cell -> parent.request().retainedRoots().contains(cell.cell()));
    }
    static boolean completed(TreeFellingReceipt receipt) {
        return receipt.state() == TreeFellingState.COMPLETED && receipt.mutationEvidenceComplete();
    }
    @Override public boolean confirmed(VillagerTreeFellingIntent intent,UUID coreId) {
        return this.tasks.get(intent.task()).filter(entry -> entry.intent().equals(intent) && entry.expectedId().value().equals(coreId))
            .flatMap(this::receipt).filter(VillagerTreeFellingEvidence::completed).isPresent();
    }
}
