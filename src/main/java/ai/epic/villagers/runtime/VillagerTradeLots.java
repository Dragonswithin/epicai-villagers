package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerPriceTerms;
import ai.epic.villagers.api.VillagerRequestKind;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Reads the server-thread request desk's personal or store price for one authenticated buyer.
 * Personal lots use the original resident's spare stock, hunger and native-window standing.
 * Store lots independently check the village keeps and reachable chests. Both reports end
 * at the current quote. The desk and Core retain ownership of consent and physical settlement.
 */
final class VillagerTradeLots {
    private static final ItemKey CURRENCY=new ItemKey("minecraft:emerald");
    private final VillagerResidentRequests requests;
    private final VillagerStoreStock stock;

    VillagerTradeLots(final VillagerResidentRequests requests,final VillagerStoreStock stock) {
        this.requests=requests; this.stock=stock;
    }

    List<String> report(final VillagerResidentView view,final UUID buyer,final VillagerResidentCapture capture,final Optional<ItemKey> selected, final boolean carried) {
        final String title = carried ? "Carried lots" : "Store lots";
        final VillagerRequestQuotes quotes = requests.quotes();
        if (!capture.complete()) { return List.of(title + " unavailable: resident_capture_incomplete"); }
        final var priced=carried ? quotes.prices(view.actorId(),buyer,CURRENCY) : quotes.storePrices(view.actorId(),buyer,CURRENCY);
        if (!priced.succeeded() || priced.value().isEmpty()) { return List.of(title+" unavailable: "+priced.code()); }
        final var prices=priced.value().orElseThrow();
        if (!prices.actorId().equals(view.actorId()) || !prices.identityId().equals(view.resident().identityId())) {
            return List.of(title+" unavailable: resident_identity_changed");
        }
        final var terms=prices.sells().stream().sorted(Comparator.comparing((VillagerPriceTerms line)->line.available()<line.items())
            .thenComparing(line->line.item().value())).toList();
        final long full=terms.stream().filter(line->line.available()>=line.items()).count();
        final List<String> lines=new ArrayList<>();
        var offer = requests.offer(VillagerDispositionService.HOLDER, view.actorId(), buyer);
        var kind = carried ? VillagerRequestKind.TRADE : VillagerRequestKind.SELL_FROM_STORE;
        String standing = offer.value().filter(value -> value.identityId().equals(prices.identityId()))
            .map(value -> value.available().contains(kind) ? "available" : value.unavailable().getOrDefault(kind, "unavailable"))
            .orElse(offer.succeeded() ? "resident_identity_changed" : offer.code());
        lines.add(title+" actor="+view.actorId().value()+" character="+view.resident().identityId()+" buyer="+buyer
            +" capture_tick="+capture.capturedTick()+" phase="+view.phase()+" full_unit_items="+full
            +(carried ? "" : " store_service="+standing));
        if (carried) { lines.add("hungry=" + requests.hungry(view.actorId()) + " trade=" + standing); }
        if (selected.isEmpty()) {
            terms.stream().limit(4).forEach(line->lines.add(describe(line)+" quote=not_checked"));
            if (terms.isEmpty()) { lines.add("No currently priced eligible stock."); }
            return List.copyOf(lines);
        }
        final var found=terms.stream().filter(line->line.item().equals(selected.orElseThrow())).findFirst();
        if (found.isEmpty()) { lines.add("No current sell terms for "+selected.orElseThrow().value()+"."); return List.copyOf(lines); }
        final var line=found.orElseThrow();
        lines.add(describe(line));
        boolean available = line.available() >= line.items();
        if (!carried) {
            final var reading = stock.read(view,capture);
            if (reading.refusal().isPresent()) {
                lines.add("Stock recheck unavailable: " + reading.refusal().orElseThrow().code());
                return List.copyOf(lines);
            }
            final int global = reading.spare().getOrDefault(line.item(),0);
            final int eligible = stock.fetchable(view,java.util.Map.of(line.item(),Integer.MAX_VALUE)).getOrDefault(line.item(),0);
            lines.add("global_spare="+global+" eligible_raw="+eligible+"; current reader counts, request rechecks still apply");
            available = available && global >= line.items() && eligible >= line.items();
        }
        if (!available) {
            lines.add("full_unit_ready=false quote=not_checked reason=short_full_unit");
            return List.copyOf(lines);
        }
        final var output = List.of(new ExchangeLine(line.item(),line.items()));
        final var input = List.of(new ExchangeLine(CURRENCY,line.currencyAmount()));
        final var quoted = carried ? quotes.quote(view.actorId(),buyer,output,input)
            : quotes.storeQuote(view.actorId(),buyer,output,input);
        lines.add(quoted.succeeded() && quoted.value().isPresent()
            ? "full_unit_quote_acceptable="+quoted.value().orElseThrow().acceptable()+" code="+quoted.value().orElseThrow().refusal().orElse("accepted")
            : "Full unit quote unavailable: "+quoted.code());
        return List.copyOf(lines);
    }

    private static String describe(final VillagerPriceTerms line) {
        return "item="+line.item().value()+" unit_items="+line.items()+" unit_emeralds="+line.currencyAmount()
            +" eligible_spare="+line.available()+" full_unit="+(line.available()>=line.items());
    }
}
