package ai.epic.villagers.runtime;

import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.PlayerMerchantWindow;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Attributes one native merchant recipe to the village chests that supplied that exact result.
 * The owner persists the offer and original chest plan before a fetch. Every check uses
 * Core's original keyed receipt and bound native body. On an unsold order the return goes
 * to each originating chest. Only the actual price paid in a settled result can be taken to
 * the village as proceeds. These immutable calculations neither submit nor repeat a movement.
 */
record VillagerStoreSaleCargo(PlayerMerchantWindow.Offer offer, List<VillagerStoreStock.Fetch> plan) {
    VillagerStoreSaleCargo {
        Objects.requireNonNull(offer, "offer");
        plan = List.copyOf(plan);
        if (!offer.owner().equals(VillagerOwnership.PLUGIN_KEY) || plan.isEmpty()
                || plan.stream().anyMatch(fetch -> !fetch.item().equals(offer.output().item())
                    || !fetch.chest().worldId().equals(offer.world()) || !fetch.chest().worldKey().equals(offer.worldKey())
                    || fetch.amount() < 1)
                || plan.stream().mapToLong(VillagerStoreStock.Fetch::amount).sum() != offer.output().amount()) {
            throw new IllegalArgumentException("The original chest plan must supply the complete bound output.");
        }
    }

    ExactContainerTransfer.Request withdraw(int ordinal) {
        var fetch = plan.get(ordinal);
        return request("withdraw/" + ordinal, fetch.chest(), ContainerTransferDirection.WITHDRAW,
            fetch.item(), fetch.amount(), Optional.empty());
    }

    /**
     * A single vanilla result can display one component identity. A partial, refused, uncertain
     * or differently styled source keeps the result unavailable. No seller inventory total can
     * supply a missing part.
     */
    Optional<String> resultComponent(List<ExactContainerTransfer.Receipt> originals) {
        if (originals.size() != plan.size()) { return Optional.empty(); }
        String component = null;
        for (int i = 0; i < originals.size(); i++) {
            var receipt = originals.get(i);
            if (!matchesWithdrawal(i,receipt)
                    || receipt.sources().stream().mapToLong(ExactContainerTransfer.Source::moved).sum() != plan.get(i).amount()) {
                return Optional.empty();
            }
            for (var part : receipt.sources()) {
                if (component != null && !component.equals(part.componentSha256())) { return Optional.empty(); }
                component = part.componentSha256();
            }
        }
        return Optional.ofNullable(component);
    }

    /** Return only confirmed contributions of an unsold original leg, keeping its chest and components. */
    List<ExactContainerTransfer.Request> unsold(int ordinal, ExactContainerTransfer.Receipt withdrawal) {
        if (!matchesWithdrawal(ordinal,withdrawal)) { throw new IllegalArgumentException("Unconfirmed original withdrawal."); }
        var amounts = new LinkedHashMap<String,Integer>();
        for (var part : withdrawal.sources()) { amounts.merge(part.componentSha256(),part.moved(),Math::addExact); }
        var result = new ArrayList<ExactContainerTransfer.Request>();
        for (var part : amounts.entrySet()) {
            result.add(request("unsold/" + ordinal + "/" + part.getKey(), withdrawal.original().container(),
                ContainerTransferDirection.DEPOSIT,withdrawal.original().item(),part.getValue(),Optional.of(part.getKey())));
        }
        return List.copyOf(result);
    }

    /**
     * Routes the bill once to the first chest of this original seller's plan. Unpaid excess,
     * including a pending or uncertain separate player return, belongs to Core's player parcel.
     */
    List<ExactContainerTransfer.Request> proceeds(UUID originalTake, List<ExactContainerTransfer.Receipt> withdrawals,
                                                 PlayerMerchantWindow.Receipt sale) {
        var selected = resultComponent(withdrawals);
        if (selected.isEmpty() || !sale.operation().equals(Optional.of(originalTake)) || !offer.equals(sale.offer()) || sale.state() != PlayerMerchantWindow.State.SETTLED
                || !selected.equals(sale.outputComponentSha256())) {
            throw new IllegalArgumentException("Missing original two-sided sale and its matching store output.");
        }
        return sale.inputs().stream().map(input -> request("proceeds/" + input.slot(),plan.getFirst().chest(),
            ContainerTransferDirection.DEPOSIT,input.item(),input.cost(),Optional.of(input.componentSha256()))).toList();
    }

    private boolean matchesWithdrawal(int ordinal, ExactContainerTransfer.Receipt receipt) {
        return receipt.original().equals(withdraw(ordinal)) && receipt.body().equals(offer.body())
            && receipt.state() == ExactContainerTransfer.State.COMPLETED;
    }

    private ExactContainerTransfer.Request request(String suffix, WorldPosition chest, ContainerTransferDirection direction,
                                                  ItemKey item, int amount, Optional<String> component) {
        return new ExactContainerTransfer.Request(offer.owner(),new SubmissionKey("store/" + offer.session() + "/" + suffix),
            offer.actor(),chest,direction,item,amount,component,Optional.empty());
    }
}
