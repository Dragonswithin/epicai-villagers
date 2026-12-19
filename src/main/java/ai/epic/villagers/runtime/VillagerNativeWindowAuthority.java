package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerGiftReceipt;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.api.VillagerTradeQuote;
import java.io.IOException;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Decides Villagers' merchant result-takes and gift closes against the original durable offer.
 * The server-thread native bridge owns the live wrapper and obtains the actual event, player and
 * physical subject from Core. This owner rejudges terms and claims the {@link VillagerPlayerItemAuthority}
 * shared with commissioned work. Personal merchant proposals come from Minds or the Villagers-owned player selector. It never opens a Paper view, touches stacks or retries a movement.
 */
final class VillagerNativeWindowAuthority {
    private final VillagerPlayerItemAuthority authority;
    private final Supplier<Instant> clock;

    /** Current physical incarnation observed at the interaction, including its original dimension. */
    record Resident(ActorId actor, UUID character, UUID body, UUID world, String worldKey) {
        Resident {
            Objects.requireNonNull(actor);
            Objects.requireNonNull(character);
            Objects.requireNonNull(body);
            Objects.requireNonNull(world);
            Objects.requireNonNull(worldKey);
        }

        boolean matches(final VillagerPlayerItemAuthority.Intent intent) {
            return actor.equals(intent.actor()) && character.equals(intent.character()) && body.equals(intent.body())
                && world.equals(intent.world()) && worldKey.equals(intent.worldKey());
        }
    }

    VillagerNativeWindowAuthority(final VillagerPlayerItemAuthority authority, final Supplier<Instant> clock) {
        this.authority = Objects.requireNonNull(authority);
        this.clock = Objects.requireNonNull(clock);
    }

    static boolean merchantHolder(VillagerResidentRequest request) {
        return VillagerDispositionService.HOLDER.equals(request.holder())
            || (ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY.equals(request.holder())
                && request.action() instanceof ai.epic.villagers.api.VillagerRequestAction.Trade);
    }

    Optional<VillagerMerchantTerms.Recipe> prepareMerchant(final UUID session, final Resident resident,
            final VillagerResidentRequest proposal, final VillagerTradeQuote currentQuote, final Instant expiresAt) throws IOException {
        if (!merchantHolder(proposal) || !resident.actor().equals(proposal.actorId())
            || !resident.character().equals(proposal.identityId())) {
            return Optional.empty();
        }
        final var terms = VillagerMerchantTerms.intent(session, proposal, currentQuote, resident.body(), resident.world(),
            resident.worldKey(), expiresAt);
        if (terms.isEmpty() || !this.authority.prepare(terms.orElseThrow())) {
            return Optional.empty();
        }
        return VillagerMerchantTerms.judge(proposal, currentQuote).recipe();
    }

    boolean prepareGift(final UUID session, final Resident resident, final UUID player, final Instant expiresAt) {
        final var intent = new VillagerPlayerItemAuthority.Intent(session, VillagerDispositionService.HOLDER,
            resident.actor(), resident.character(), resident.body(), resident.world(), resident.worldKey(), player,
            VillagerPlayerItemAuthority.Act.GIFT_CLOSE, expiresAt, "free_gift_on_actual_close_v1");
        return this.authority.prepare(intent);
    }

    boolean merchantResult(final UUID session, final UUID eventId, final UUID player, final Resident resident,
                           final VillagerResidentRequest currentProposal, final VillagerTradeQuote currentQuote) throws IOException {
        final var original = this.original(session, player, resident, VillagerPlayerItemAuthority.Act.MERCHANT_RESULT);
        if (original.isEmpty()) {
            return false;
        }
        final var intent = original.orElseThrow();
        if (!VillagerMerchantTerms.JUDGED.equals(VillagerMerchantTerms.rejudge(intent, currentProposal, currentQuote,
            resident.body(), resident.world(), resident.worldKey(), this.clock.get()))) {
            return false;
        }
        return this.claim(intent, eventId);
    }

    boolean giftClose(final UUID session, final UUID eventId, final UUID player, final Resident resident) {
        return this.original(session, player, resident, VillagerPlayerItemAuthority.Act.GIFT_CLOSE)
            .map(intent -> this.claim(intent, eventId)).orElse(false);
    }

    /** Native close without a result or delivered item may retire only an untouched original window. */
    boolean abandon(final UUID session, final UUID player, final Resident resident, final VillagerPlayerItemAuthority.Act act) {
        if (act == VillagerPlayerItemAuthority.Act.CHAT_APPROVAL) {
            return false;
        }
        return this.original(session, player, resident, act).isPresent() && this.authority.abandonUnconsumed(session);
    }

    /** A deed must match the actual original close even if the resident was subsequently replaced. */
    boolean matchesGiftClose(final VillagerGiftReceipt receipt) {
        final var entry = this.authority.get(receipt.sessionId()).orElse(null);
        if (entry == null) {
            return false;
        }
        final var intent = entry.intent();
        return intent.act() == VillagerPlayerItemAuthority.Act.GIFT_CLOSE
            && (entry.state() == VillagerPlayerItemAuthority.State.CLAIMED || entry.state() == VillagerPlayerItemAuthority.State.REVIEW_REQUIRED
                || entry.state() == VillagerPlayerItemAuthority.State.RESOLVED)
            && intent.actor().equals(receipt.actorId()) && intent.character().equals(receipt.identityId())
            && intent.body().equals(receipt.bodyId()) && intent.world().equals(receipt.worldId())
            && intent.player().equals(receipt.playerId()) && receipt.operationId().equals(receipt.closeEventId())
            && entry.evidence().filter(evidence ->
                evidence.act() == intent.act() && evidence.player().equals(receipt.playerId())
                    && evidence.event().equals(receipt.closeEventId())).isPresent();
    }

    private Optional<VillagerPlayerItemAuthority.Intent> original(final UUID session, final UUID player, final Resident resident,
                                                                  final VillagerPlayerItemAuthority.Act act) {
        return this.authority.get(session).map(VillagerPlayerItemAuthority.Entry::intent)
            .filter(intent -> intent.act() == act && intent.player().equals(player) && resident.matches(intent));
    }

    private boolean claim(final VillagerPlayerItemAuthority.Intent intent, final UUID actualEvent) {
        return this.authority.decide(intent, new VillagerPlayerItemAuthority.Evidence(intent.act(), intent.player(), actualEvent), true)
            .filter(VillagerPlayerItemAuthority.Admission::movementAuthorized).isPresent();
    }
}
