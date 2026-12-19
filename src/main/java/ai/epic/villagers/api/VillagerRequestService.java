package ai.epic.villagers.api;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import java.util.List;
import java.util.UUID;

/**
 * Resident requests (since Villagers API 2.3): a consumer such as EpicAI-Minds asks a resident to
 * act for the player talking to it, and Villagers decides and acts.
 *
 * <p>The consumer only asks. Villagers checks the request against its own policy (the operator's
 * enabled kinds, the resident's duty, sleep, reflexes and village alarm, the player's presence,
 * what the resident carries and needs, the player's consent, what the resident sees) and refuses
 * with a stable code, or accepts it and carries it out through EpicAI-Core as the resident's
 * owner, on its next pass (at most ten ticks). Nothing here gives the consumer Core control of the
 * resident.</p>
 *
 * <p>Bounds: every request ends on its own after its {@code maxTicks}; Core's survival reflexes
 * always win (a fleeing resident's work is suspended by Core, and its request waits); and a request
 * ends {@code FAILED} when the character dies or is replaced ({@code resident_not_observed},
 * {@code character_replaced}), when the resident's night comes ({@code day_over}; awake, its walk home included, it
 * goes on, since 3.14; since 3.17 a guest without a bed ends at its night too), when it is
 * called to guard duty ({@code called_to_duty}), when its village's alarm rises
 * ({@code village_alarmed}), or, for a request that stays with the player, when the player leaves
 * ({@code player_lost}). The holder's conversation ending does not end a request; cancel it.</p>
 *
 * <p>One live request per resident. The same holder's new request replaces its running one, which
 * ends {@code CANCELLED superseded}; another plugin's live request is a conflict
 * ({@code resident_requested}). Another plugin's conversation hold is a conflict
 * ({@code resident_engaged}); a greeting Villagers holds is ended. The holder's own conversation
 * hold ({@link VillagerEngagementService}) stays: while the request runs it supersedes the hold
 * (the resident walks, and faces where the request says), and once the request ends a hold still
 * active keeps the resident standing again.</p>
 *
 * <p>Live execution is in memory. Player-item approval/known results are durable: after restart
 * uncertain acceptance remains REVIEW and never reissues. Other requests are forgotten without
 * an end event. A Villagers park ends live work {@code FAILED villagers_paused}. Server-thread only; off-thread calls
 * return {@code UNAVAILABLE} ({@code server_thread_required}), and calls before the runtime starts
 * return {@code UNAVAILABLE} ({@code villagers_runtime_not_started}).</p>
 */
public interface VillagerRequestService {
    /**
     * Reads current gift eligibility for the original nearby player and observed resident.
     * @param holder the Minds opener
     * @param actor bound resident actor
     * @param character original roster character
     * @param player authenticated initiating player
     * @return current eligibility. Core checks its native window and custody again on open.
     */
    ApiResult<Boolean> giftAvailable(PluginKey holder, ActorId actor, UUID character, UUID player);

    /**
     * Opens the physical gift window for an explicit player gesture or accepted gift-menu request.
     * @param holder the Minds opener
     * @param actor bound resident actor
     * @param character original roster character
     * @param player authenticated initiating player
     * @return the original session only after Core confirms OPEN. No receipt of goods is implied.
     */
    java.util.concurrent.CompletionStage<ApiResult<UUID>> openGift(PluginKey holder, ActorId actor, UUID character, UUID player);

    /**
     * Opens one owner-judged recipe against the resident's personal goods (since 6.3) or an eligible
     * village store lot (since 6.4). A store seller first collects the exact goods from its original chests.
     * Core installs a native menu for the same online player, resident body and region. Opening does not charge the buyer. Only taking its original result authorizes the displayed bill.
     * @param request exact original goods proposal and parties from the current player dialogue
     * @return server-thread completion with SUCCESS and the installed original session, or refusal
     */
    java.util.concurrent.CompletionStage<ApiResult<UUID>> openMerchant(VillagerResidentRequest request);

    /** Longest a single request may last, in server ticks (five minutes); a hire excepted. */
    int MAX_REQUEST_TICKS = 6_000;

    /** Longest a hire may last, in server ticks (twenty minutes; since 3.6). */
    int MAX_HIRE_TICKS = 24_000;

    /** One minute of a hire, in server ticks: a hire lasts whole minutes and is priced by them (since 3.6). */
    int HIRE_MINUTE_TICKS = 1_200;

    /** Longest a quoted planting/placing target is remembered, in server ticks (one minute). */
    int MAX_REMEMBERED_TARGET_TICKS = 1_200;
    /** Owner approval button expiry, in UTC seconds from its original presentation. */
    int MAX_APPROVAL_SECONDS = 60;

    /**
     * Submits one request.
     *
     * @param request holder, resident, character, player, action and bound
     * @return {@code ACCEPTED} with the new id, or a typed refusal whose code is listed in
     *     {@code docs/consumer-api.md}; an actor that is not an observed resident is refused as
     *     {@link VillagerResidentService#activity} would be
     */
    ApiResult<VillagerRequestId> submit(VillagerResidentRequest request);

    /**
     * Prepares an exact non-goods paid work offer without reading hidden player contents or
     * moving anything. Supports TAKE/HIRE/CRAFT_TO_ORDER/PLANT/PLACE; immediate goods require
     * a real merchant and are unavailable here. The actor's current character/body/world and
     * complete original targets/terms are bound privately. Server-thread only.
     * @param request full intended action/price
     * @return original V offer and absolute UTC expiry, or current owner-policy refusal
     */
    ApiResult<VillagerPlayerOffer> prepareApproval(VillagerResidentRequest request);

    /**
     * Prepares an explicit, unconditional one-way gift from the player to the named resident.
     * A single exact item line may be given by native button or by the player's directed drop.
     * Both acts consume the same original offer. Prices and requests for information use
     * {@link #prepareApproval} instead. Only a live offer can receive a directed drop.
     * @param request one-way TAKE with the actual agreed material and count
     * @return original offer or a policy refusal
     */
    default ApiResult<VillagerPlayerOffer> prepareGiftApproval(VillagerResidentRequest request) {
        return ApiResult.failure(ai.epic.core.api.ApiOutcome.UNSUPPORTED, "ground_gift_unavailable",
            "Physical one-way gifts are unavailable.");
    }

    /**
     * Withdraws the holder's original unclaimed free gift when it is no longer offered to this player.
     * An in-flight or completed transfer always retains its original result. Server-thread only.
     * @param holder original consumer
     * @param offerId original prepared free gift
     * @param playerId authenticated player who held it
     * @return true when withdrawn, false when there was no eligible offer to withdraw
     */
    default ApiResult<Boolean> withdrawGiftApproval(PluginKey holder, java.util.UUID offerId, java.util.UUID playerId) {
        return ApiResult.failure(ai.epic.core.api.ApiOutcome.UNSUPPORTED, "ground_gift_unavailable",
            "Physical one-way gifts are unavailable.");
    }

    /**
     * Called ONLY by the actual authenticated player's native CUSTOM Agree/Decline callback.
     * Model words, typed chat and right-click are not approval. Rejudges original terms/body/
     * world/policy, records the act once before any request can run, then submits only once.
     * Replay/lost reply reads the same offer; unknown recovery never reissues. Server-thread only.
     * @param holder original consumer owner
     * @param offerId V-issued offer
     * @param playerId actual authenticated clicking player
     * @param decision actual button choice
     * @return same-offer decision and original request/status or explicit REVIEW uncertainty
     */
    ApiResult<VillagerPlayerApproval> decideApproval(PluginKey holder, java.util.UUID offerId,
        java.util.UUID playerId,VillagerPlayerDecision decision);

    /**
     * Read-only same-id recovery; never resubmits or invents an outcome from stock/position.
     * @param holder original owner
     * @param offerId original V offer
     * @param playerId original player
     * @return original decision/request evidence or typed unknown/unavailable
     */
    ApiResult<VillagerPlayerApproval> approval(PluginKey holder,java.util.UUID offerId,java.util.UUID playerId);

    /**
     * Reads a request, live or recently ended.
     *
     * @param requestId request identity
     * @return the status, or {@code NOT_FOUND} ({@code request_not_found}) once an ended request
     *     has aged out of the retained history
     */
    ApiResult<VillagerRequestStatus> status(VillagerRequestId requestId);

    /**
     * Ends a request early and stops its Core work. An item exchange Core is already settling
     * cannot be stopped: the status then stays {@code RUNNING} with {@code exchange_committing}
     * and the request ends with the exchange's own result.
     *
     * @param holder the plugin that submitted it
     * @param requestId request identity
     * @return the status after the call ({@code CANCELLED cancelled}, or already terminal),
     *     {@code UNAUTHORIZED} ({@code request_not_held}) for another holder, {@code NOT_FOUND}
     *     ({@code request_not_found}) for an unknown id
     */
    ApiResult<VillagerRequestStatus> cancel(PluginKey holder, VillagerRequestId requestId);

    /**
     * Reads what one holder may ask of a resident for a player now.
     *
     * @param holder the plugin that would ask, which decides whether another plugin's hold or
     *     request stands in the way
     * @param actorId the resident's Core actor
     * @param playerId the player who would ask
     * @return the offer, or the failure {@link VillagerResidentService#activity} would return for
     *     the actor ({@code NOT_FOUND resident_not_found}, {@code UNAVAILABLE
     *     resident_not_observed}, {@code UNAVAILABLE resident_capture_incomplete})
     */
    ApiResult<VillagerRequestOffer> offer(PluginKey holder, ActorId actorId, UUID playerId);

    /**
     * Prices a proposed exchange with a player for one resident, now (since 2.11). Read-only and
     * deterministic: one Core inventory read and Villagers' own needs and wishes; no hold is needed
     * and nothing is stored. A {@code TRADE} submission is judged by the same rule
     * ({@code price_too_low}).
     *
     * @param holder the plugin asking, which must be {@code epicai-minds}
     *     ({@link VillagerDispositionService#HOLDER})
     * @param actorId the resident's Core actor
     * @param playerId the player it would trade with, who must be online
     * @param residentGives what the resident would give, possibly empty
     * @param playerGives what the player would give, possibly empty, but not both
     * @return the quote; {@code INVALID quote_lines_required} when both sides are empty,
     *     {@code UNAUTHORIZED holder_not_allowed}, {@code NOT_FOUND player_not_online}, or the
     *     failure {@link VillagerResidentService#activity} would return for the actor
     *     ({@code UNAVAILABLE resident_not_observed} among them)
     */
    ApiResult<VillagerTradeQuote> quote(
        PluginKey holder,
        ActorId actorId,
        UUID playerId,
        List<ExchangeLine> residentGives,
        List<ExchangeLine> playerGives
    );

    /**
     * Reads what a resident would sell and buy now, priced in one currency (since 2.11): the
     * whole-number terms for a conversation turn, from the same rule as {@link #quote}. Same gate
     * and cost as {@link #quote}.
     *
     * @param holder the plugin asking, which must be {@code epicai-minds}
     * @param actorId the resident's Core actor
     * @param playerId the player it would trade with, who must be online
     * @param currency the item to price in, such as {@code minecraft:emerald}
     * @return the price list; {@code INVALID currency_unpriced} when EpicAI-Core's economy does not price the
     *     currency, {@code UNAVAILABLE economy_unavailable} while it cannot be read (since 2.20), or the failures
     *     {@link #quote} returns
     */
    ApiResult<VillagerPriceList> prices(PluginKey holder, ActorId actorId, UUID playerId, ItemKey currency);

    /**
     * Reads what a resident's village's storage chests would sell the player now, priced in one currency (since 3.4),
     * for a {@code SELL_FROM_STORE} request. The store sells only what its chests hold above what the village keeps: its
     * residents' open needs, food for each of them (none at all while one of them starves or is at the edge), and the
     * seed, saplings, logs and hoes its relief rule keeps back; and only while every chest of the village can be read.
     * {@code spare} lists that, {@code sells} its whole-number terms at the resident's own shrewdness, and {@code buys}
     * is empty: the store buys nothing. {@code currencyCarried} counts the currency the chests spare. Same gate and cost
     * as {@link #quote}.
     *
     * @param holder the plugin asking, which must be {@code epicai-minds}
     * @param actorId the resident who would sell
     * @param playerId the player it would sell to, who must be online
     * @param currency the item to price in, such as {@code minecraft:emerald}
     * @return the store's price list; {@code UNAVAILABLE store_unread} while a chest of the village is not loaded,
     *     {@code NOT_FOUND store_none} for a village with no storage chest, or the failures {@link #prices} returns
     */
    ApiResult<VillagerPriceList> storePrices(PluginKey holder, ActorId actorId, UUID playerId, ItemKey currency);

    /**
     * Prices a proposed sale from a resident's village's storage chests (since 3.4), by the rule a {@code SELL_FROM_STORE}
     * submission is judged by: the quote's {@code residentLines} are the store's lines, {@code refusal} is
     * {@code store_short} for a line beyond what the store spares and {@code price_too_low} below its price, with the
     * counters a {@link #quote} gives. Same gate and cost as {@link #quote}.
     *
     * @param holder the plugin asking, which must be {@code epicai-minds}
     * @param actorId the resident who would sell
     * @param playerId the player it would sell to, who must be online
     * @param storeGives what the chests would give, at least one line
     * @param playerGives what the player would give, at least one line
     * @return the quote; {@code INVALID quote_lines_required} when either side is empty, the failures
     *     {@link #storePrices} returns, or those {@link #quote} returns
     */
    ApiResult<VillagerTradeQuote> storeQuote(
        PluginKey holder,
        ActorId actorId,
        UUID playerId,
        List<ExchangeLine> storeGives,
        List<ExchangeLine> playerGives
    );

    /**
     * Reads what a resident would make to a player's order now, priced in one currency (since 3.5), for a
     * {@code CRAFT_TO_ORDER} request. Only a crafter makes to order: a carpenter, blacksmith or stone mason, the stand-in
     * crafter of a village without one (basic items only), or a baker (bread only); and only while its village comes
     * first no more: it holds no order of its village and no resident's need it would take waits. An item whose recipe
     * needs a crafting table is offered only where its village has one within twelve blocks of its height. The price is
     * the item's worth at the crafter's own-make factor and shrewdness. Same gate and cost as {@link #quote}.
     *
     * @param holder the plugin asking, which must be {@code epicai-minds}
     * @param actorId the resident who would make it
     * @param playerId the player who would order it, who must be online
     * @param currency the item to price in, such as {@code minecraft:emerald}
     * @return the offer, with {@code unavailable} saying why it is empty; or the failures {@link #prices} returns
     */
    ApiResult<VillagerCraftOffer> craftOffer(PluginKey holder, ActorId actorId, UUID playerId, ItemKey currency);

    /**
     * Prices a proposed order (since 3.5), by the rule a {@code CRAFT_TO_ORDER} submission is judged by: the quote's
     * {@code residentLines} hold the item made; {@code playerLines} value everything the player gives, its raw materials
     * at their worth among them; {@code refusal} is {@code materials_short} when the player's materials, the crafter's
     * own and its village's store's spare together do not cover the bill, a code {@link #craftOffer} would give as
     * {@code unavailable}, {@code not_made_here} for an item it does not make, or {@code price_too_low} with the counters
     * a {@link #quote} gives. Same gate and cost as {@link #quote}.
     *
     * @param holder the plugin asking, which must be {@code epicai-minds}
     * @param actorId the resident who would make it
     * @param playerId the player who would order it, who must be online
     * @param made the item and how many, 1 to {@link VillagerRequestAction#MAX_MADE}
     * @param playerGives what the player would give, materials and payment together, at least one line
     * @return the quote; {@code INVALID quote_lines_required} when {@code playerGives} is empty, or the failures
     *     {@link #craftOffer} returns
     */
    ApiResult<VillagerTradeQuote> craftQuote(PluginKey holder, ActorId actorId, UUID playerId, ExchangeLine made, List<ExchangeLine> playerGives);

    /**
     * Reads what a resident would take to be hired by a player now, per work, priced in one currency (since 3.6), for a
     * {@code HIRE} request. Its wage is a minute's keep: Core's value of a loaf times Core's
     * {@code economy.factors.villagers.hire-loaves-per-minute}, times {@code hire-guard-factor} to guard, asked at its
     * shrewdness. Guarding takes a guard or a resident carrying a weapon ({@code not_armed} otherwise), and not its
     * village's last guard on watch that no player has hired ({@code last_guard_on_watch}, since 3.13); a guard on its
     * watch is not hired to carry ({@code on_duty}). A resident that
     * is not a guard serves only until its night (since 3.14; its active day before), so {@code maxTicks} is the longest
     * hire it takes now. Same gate and
     * cost as {@link #quote}.
     *
     * @param holder the plugin asking, which must be {@code epicai-minds}
     * @param actorId the resident who would be hired
     * @param playerId the player who would hire it, who must be online
     * @param currency the item to price in, such as {@code minecraft:emerald}
     * @return the offer; {@code UNAVAILABLE hire_unpriced} while Core's economy lacks the hire factors, or the failures
     *     {@link #prices} returns
     */
    ApiResult<VillagerHireOffer> hireOffer(PluginKey holder, ActorId actorId, UUID playerId, ItemKey currency);

    /**
     * Prices a proposed hire (since 3.6), by the rule a {@code HIRE} submission is judged by: {@code residentLines} is
     * empty, {@code gives} the wage for the time, and {@code playerLines} value what the player pays; the refusal is
     * {@code not_armed}, {@code on_duty}, {@code last_guard_on_watch}, {@code hire_too_long} (past {@code maxTicks} of
     * {@link #hireOffer}), or {@code price_too_low}
     * with {@code counterPlayerGives}. Same gate and cost as {@link #quote}.
     *
     * @param holder the plugin asking, which must be {@code epicai-minds}
     * @param actorId the resident who would be hired
     * @param playerId the player who would hire it, who must be online
     * @param work the work
     * @param ticks the hire's length, whole minutes of {@link #HIRE_MINUTE_TICKS} up to {@link #MAX_HIRE_TICKS}
     * @param playerGives what the player pays, at least one line; what a porter carries is not pay and is not named here
     * @return the quote; {@code INVALID quote_lines_required} for no pay or a length out of range, or the failures
     *     {@link #hireOffer} returns
     */
    ApiResult<VillagerTradeQuote> hireQuote(
        PluginKey holder, ActorId actorId, UUID playerId, VillagerHireWork work, int ticks, List<ExchangeLine> playerGives
    );

    /**
     * Judges a proposed planting (since 3.7), by the rule a {@code PLANT} submission is judged by, against the block the
     * player looks at now, and remembers a suitable one for a {@code PLANT} submitted for this player and resident within
     * {@link #MAX_REMEMBERED_TARGET_TICKS}: by then the player looks at the resident to agree, not at the soil. For the player's own item ({@code playerGives} exactly one of {@code item}) the quote gives
     * and asks nothing and is refused only for the place; for the store's it prices one {@code item} as
     * {@link #storeQuote} does. Refusals: {@code not_plantable}, {@code no_place}, {@code place_unsuitable},
     * {@code place_out_of_reach}, {@code place_kept_clear}, and the store's ({@code store_short}, {@code price_too_low} with
     * counters, {@code store_unread}, {@code store_none}). Same gate and cost as {@link #quote}.
     *
     * @param holder the plugin asking, which must be {@code epicai-minds}
     * @param actorId the resident who would plant
     * @param playerId the player, who must be online
     * @param item the sapling or seed
     * @param playerGives the player's own item, or the price
     * @return the quote; {@code INVALID quote_lines_required} when {@code playerGives} is empty, or the failures
     *     {@link #storeQuote} returns
     */
    ApiResult<VillagerTradeQuote> plantQuote(PluginKey holder, ActorId actorId, UUID playerId, ItemKey item, List<ExchangeLine> playerGives);

    /**
     * Judges a proposed placing (since 3.9), by the rule a {@code PLACE} submission is judged by, against the block the
     * player looks at now and the way it faces, and remembers a suitable place for a {@code PLACE} submitted for this
     * player and resident within {@link #MAX_REMEMBERED_TARGET_TICKS}. The quote gives and asks nothing; its refusal is
     * {@code not_placeable}, {@code no_place}, {@code place_unsuitable}, {@code place_out_of_reach},
     * {@code place_kept_clear} or {@code beside_door}. Same gate and cost as {@link #quote}.
     *
     * @param holder the plugin asking, which must be {@code epicai-minds}
     * @param actorId the resident who would place them
     * @param playerId the player, who must be online
     * @param blocks the block and how many, up to {@link VillagerRequestAction#MAX_PLACED}
     * @return the quote, or the failures {@link #quote} returns
     */
    ApiResult<VillagerTradeQuote> placeQuote(PluginKey holder, ActorId actorId, UUID playerId, ExchangeLine blocks);

    /**
     * Subscribes to every request's end, whoever holds it.
     *
     * @param listener callback invoked on the server thread with each terminal status
     * @return the subscription; close it when the consumer disables
     */
    VillagerEventSubscription subscribe(VillagerRequestListener listener);
}
