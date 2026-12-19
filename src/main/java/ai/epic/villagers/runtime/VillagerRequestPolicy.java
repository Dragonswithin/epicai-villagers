package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerOccupation;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestKind;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.behavior.VillagerThreatPolicy;
import ai.epic.villagers.role.VillagerDispositionEffects;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Villagers' veto over resident requests (Villagers API 2.3): every rule that decides whether a
 * request may be accepted, as pure functions of facts {@link VillagerResidentRequests} gathers
 * from the latest capture, the activity reporter, Core inventory and perception, and the player.
 *
 * <p>The rules, in the order a submission meets them: the kind must be enabled
 * ({@code kind_disabled}); the resident must be awake ({@code asleep}) and not in its scheduled sleep phase, bed or not
 * ({@code resting}): awake and off work, its walk home and its free time included, it is judged
 * as in its working day ("Anything while awake"), off guard duty ({@code on_duty}; a guard on duty may still be hired to guard), outside Core's survival reflexes
 * ({@code fleeing}, {@code fighting}, {@code escaping_harm}; its own requested fight excepted),
 * and of a village whose alarm is down ({@code village_alarmed}); no other plugin may hold it for
 * a conversation ({@code resident_engaged}) or have a live request on it
 * ({@code resident_requested}), its own live request may not be settling an exchange
 * ({@code request_committing}), and no other Villagers work a request does not interrupt may hold
 * it ({@code resident_busy}, since 2.4.1); the player must be online ({@code player_not_online}) and in the
 * resident's world within {@link #PLAYER_REACH_BLOCKS} ({@code player_too_far}), or for a go-to within
 * {@link #GO_TO_PLACE_REACH_BLOCKS} of the place it goes to (Minds as director, 2026-11-15: appointments). Then the
 * arguments: player-item movement requires the actual durable owner approval, not a caller-supplied
 * consent record. {@link VillagerPlayerApprovals} owns the original act/terms/identity and recovery;
 * this pure policy still judges exact carried amounts and normal owner vetoes. A resident gives
 * only what it carries ({@code item_not_carried}) beyond what its role keeps ({@code item_needed}:
 * food down to what it needs, or more for a stingy character, other items as far as
 * {@link VillagerNeedsPolicy#spare} allows, the rules its hand-overs to neighbours keep,
 * {@link VillagerGifts});
 * and it fights only a living hostile mob it sees ({@code target_not_visible},
 * {@code target_is_player}, {@code target_is_actor}, {@code target_not_living},
 * {@code target_not_hostile}), never a player, another actor, or a creeper or warden
 * ({@link VillagerThreatPolicy#isThreat}). Bukkit-free.</p>
 */
public final class VillagerRequestPolicy {
    /** Refusal code of a take or trade whose player does not carry what it would give (Villagers API 2.19). */
    public static final String PLAYER_LACKS_ITEMS = "player_lacks_items";

    /** How far from the resident the asking player may stand, in blocks. */
    public static final double PLAYER_REACH_BLOCKS = 16.0D;

    /** How far from the place a {@code GO_TO} goes to its player may stand instead, in blocks (an appointment). */
    public static final double GO_TO_PLACE_REACH_BLOCKS = 64.0D;

    private final VillagerRequestSettings settings;

    /**
     * Creates the policy.
     *
     * @param settings the operator's enabled kinds
     */
    public VillagerRequestPolicy(final VillagerRequestSettings settings) {
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /**
     * Checks the operator's switch and the resident's and player's present state for one kind.
     *
     * @param kind what would be asked
     * @param holder who would ask
     * @param resident the resident's state
     * @param player where the player is
     * @return the refusal, or empty when the kind may be asked now
     */
    public Optional<Refusal> standing(
        final VillagerRequestKind kind,
        final PluginKey holder,
        final ResidentState resident,
        final PlayerReach player
    ) {
        if (!this.settings.enabledKinds().contains(kind)) {
            return refuse(ApiOutcome.UNSUPPORTED, "kind_disabled", "The operator has not enabled " + kind + " requests.");
        }
        return this.activityStanding(holder, resident, player, kind == VillagerRequestKind.HIRE);
    }

    /** Shared activity and presence checks for work and native gift windows. */
    Optional<Refusal> activityStanding(PluginKey holder, ResidentState resident, PlayerReach player, boolean guardHire) {
        if (resident.inBed()) {
            return refuse(ApiOutcome.CONFLICT, "asleep", "The resident is asleep.");
        }
        // a guest refuses during its night too, even without a bed.
        if (resident.phase() == VillagerDailyPhase.SLEEPING) {
            return refuse(ApiOutcome.CONFLICT, "resting", "The resident is resting.");
        }
        // A guard on duty may still be hired to guard: its whole active day is its duty, so otherwise no guard could ever be
        // hired (Minds, as director, 2026-11-15, Tessa: on_duty before her watch ended, resting after). The hire rule refuses
        // it as a porter, and an alarm still refuses every request below.
        if (resident.onDuty() && !guardHire) {
            return refuse(ApiOutcome.CONFLICT, "on_duty", "The resident is on guard duty.");
        }
        final boolean ownFight = resident.liveRequestHolder().map(holder::equals).orElse(false) && resident.liveRequestFights();
        switch (resident.occupation()) {
            case FLEEING -> {
                return refuse(ApiOutcome.CONFLICT, "fleeing", "The resident is fleeing.");
            }
            case FIGHTING -> {
                if (!ownFight) {
                    return refuse(ApiOutcome.CONFLICT, "fighting", "The resident is fighting.");
                }
            }
            case ESCAPING_HARM -> {
                return refuse(ApiOutcome.CONFLICT, "escaping_harm", "The resident is getting out of harm's way.");
            }
            default -> {
            }
        }
        if (resident.villageAlarmed()) {
            return refuse(ApiOutcome.CONFLICT, "village_alarmed", "The resident's village is under attack.");
        }
        if (resident.holdHolder().filter(other -> !other.equals(holder)).isPresent()) {
            return refuse(ApiOutcome.CONFLICT, "resident_engaged", "Another plugin holds the resident for a conversation.");
        }
        if (resident.liveRequestHolder().filter(other -> !other.equals(holder)).isPresent()) {
            return refuse(ApiOutcome.CONFLICT, "resident_requested", "Another plugin has a request on the resident.");
        }
        if (resident.liveRequestCommitting()) {
            return refuse(ApiOutcome.CONFLICT, "request_committing", "The resident's exchange is being settled.");
        }
        if (resident.busyElsewhere()) {
            return refuse(ApiOutcome.CONFLICT, "resident_busy", "The resident is in the middle of other work.");
        }
        return switch (player) {
            case NEAR -> Optional.empty();
            case OFFLINE -> refuse(ApiOutcome.NOT_FOUND, "player_not_online", "The player is not online.");
            case FAR -> refuse(ApiOutcome.CONFLICT, "player_too_far", "The player is not near the resident.");
        };
    }

    /**
     * Checks that the player carries what a take, or the player's side of a trade, would take from it (Minds, 2026-11-14:
     * a take from PoorBot, who carried none of the items, was accepted and only expired thirty seconds later). Where what the
     * player carries cannot be read the exchange decides, as before.
     *
     * @param action the requested action
     * @param carried what the player carries now, by item, or empty where it cannot be read
     * @return {@link #PLAYER_LACKS_ITEMS}, or empty when it carries every line or takes nothing from the player
     */
    public static Optional<Refusal> playerCarries(final VillagerRequestAction action, final Optional<Map<ItemKey, Integer>> carried) {
        final List<ExchangeLine> fromPlayer = playerGives(action);
        if (fromPlayer.isEmpty() || carried.isEmpty()) {
            return Optional.empty();
        }
        for (Map.Entry<ItemKey, Integer> line : totals(fromPlayer).entrySet()) {
            if (carried.orElseThrow().getOrDefault(line.getKey(), 0) < line.getValue()) {
                return refuse(ApiOutcome.CONFLICT, PLAYER_LACKS_ITEMS, "The player does not carry " + line.getValue() + " "
                    + line.getKey().value() + ".");
            }
        }
        return Optional.empty();
    }

    /**
     * Checks that the resident carries what it would give and keeps what its role needs: food down
     * to its floor across every kind ({@link VillagerNeedsPolicy#FOOD_NEEDED} for a neutral
     * character, as a resident feeds a hungry neighbour; more for a stingy one,
     * {@link VillagerDispositionEffects#playerFoodFloor}), and anything else only as far as
     * {@link VillagerNeedsPolicy#spare} allows, so a guard keeps its sword and a farmer its hoe.
     *
     * @param gives what the resident would give
     * @param carried what it carries, by item
     * @param professionId the resident's role
     * @param foodFloor the food it keeps back, every kind together
     * @return the refusal, or empty when it can give all of it
     */
    public static Optional<Refusal> spares(
        final List<ExchangeLine> gives,
        final Map<ItemKey, Integer> carried,
        final String professionId,
        final int foodFloor
    ) {
        return spares(gives, carried, professionId, foodFloor, false);
    }

    /**
     * {@link #spares}, for a hungry resident buying food when {@code forFood}: then each line not food is spare down to what
     * its food work needs ({@link VillagerNeedsPolicy#spareForFood}), its other keeps not held back (Minds, as director,
     * 2026-11-15, under the maintainer's "A starving villager should value food over emeralds or other items in a trade or deal").
     * What it carries is the Core read with what it owes left out, so nothing owed is traded for food.
     */
    public static Optional<Refusal> spares(
        final List<ExchangeLine> gives,
        final Map<ItemKey, Integer> carried,
        final String professionId,
        final int foodFloor,
        final boolean forFood
    ) {
        int food = 0;
        for (ExchangeLine line : gives) {
            if (carried.getOrDefault(line.item(), 0) < line.amount()) {
                return refuse(ApiOutcome.CONFLICT, "item_not_carried", "The resident does not carry " + line.amount()
                    + " " + line.item().value() + ".");
            }
            if (VillagerNeedsPolicy.FOODS.contains(line.item())) {
                food += line.amount();
            } else if ((forFood ? VillagerNeedsPolicy.spareForFood(professionId, carried, line.item())
                : VillagerNeedsPolicy.spare(professionId, carried, line.item())) < line.amount()) {
                return refuse(ApiOutcome.CONFLICT, "item_needed", "The resident needs its " + line.item().value() + ".");
            }
        }
        final int foodCarried = VillagerNeedsPolicy.FOODS.stream().mapToInt(item -> carried.getOrDefault(item, 0)).sum();
        if (food > 0 && foodCarried - food < foodFloor) {
            return refuse(ApiOutcome.CONFLICT, "item_needed", "The resident needs its food.");
        }
        return Optional.empty();
    }

    /**
     * Checks a fight's target against what the resident sees now.
     *
     * @param target the named entity
     * @param seen the resident's visible scene from Core
     * @return the refusal, or empty when the target may be fought
     */
    public static Optional<Refusal> fightTarget(final UUID target, final List<VisibleEntityFact> seen) {
        final VisibleEntityFact fact = seen.stream().filter(entity -> entity.entityId().equals(target)).findFirst().orElse(null);
        if (fact == null || fact.spectator()) {
            return refuse(ApiOutcome.NOT_FOUND, "target_not_visible", "The resident cannot see that target.");
        }
        if (VillagerThreatPolicy.PLAYER_TYPE.equals(fact.entityTypeKey())) {
            return refuse(ApiOutcome.INVALID, "target_is_player", "Residents never fight players on request.");
        }
        if (fact.actorId().isPresent()) {
            return refuse(ApiOutcome.INVALID, "target_is_actor", "Residents never fight Core actors on request.");
        }
        if (!Boolean.parseBoolean(fact.traits().get("living"))) {
            return refuse(ApiOutcome.INVALID, "target_not_living", "The target is not a living entity.");
        }
        if (!VillagerThreatPolicy.isThreat(fact, false, actor ->
            fact.endermanFocus().kind() == ai.epic.core.api.perception.EndermanFocus.Kind.OBSERVER)) {
            return refuse(ApiOutcome.INVALID, "target_not_hostile", "Residents fight only hostile mobs on request.");
        }
        return Optional.empty();
    }

    /**
     * Lists the items an action moves from the player.
     *
     * @param action the requested action
     * @return the player's lines, empty when none move from the player
     */
    public static List<ExchangeLine> playerGives(final VillagerRequestAction action) {
        return switch (action) {
            case VillagerRequestAction.Take take -> take.items();
            case VillagerRequestAction.Trade trade -> trade.playerGives();
            case VillagerRequestAction.SellFromStore sale -> sale.playerGives();
            case VillagerRequestAction.CraftToOrder order -> order.playerGives();
            case VillagerRequestAction.Hire hire -> VillagerHireRule.merged(hire.carry(), hire.playerGives());
            case VillagerRequestAction.Plant plant -> plant.playerGives();
            case VillagerRequestAction.Place place -> List.of(place.blocks());
            default -> List.of();
        };
    }

    /**
     * Lists the items an action moves from the resident in its exchange with the player: for a store sale, what it
     * fetched from the village's chests for it.
     *
     * @param action the requested action
     * @return the resident's lines, empty when none move from the resident
     */
    public static List<ExchangeLine> residentGives(final VillagerRequestAction action) {
        return switch (action) {
            case VillagerRequestAction.Give give -> give.items();
            case VillagerRequestAction.Trade trade -> trade.residentGives();
            case VillagerRequestAction.SellFromStore sale -> sale.storeGives();
            default -> List.of();
        };
    }

    private static Map<ItemKey, Integer> totals(final List<ExchangeLine> lines) {
        final Map<ItemKey, Integer> totals = new HashMap<>();
        lines.forEach(line -> totals.merge(line.item(), line.amount(), Integer::sum));
        return totals;
    }

    private static Optional<Refusal> refuse(final ApiOutcome outcome, final String code, final String message) {
        return Optional.of(new Refusal(outcome, code, message));
    }

    /** Where the asking player is relative to the resident. */
    public enum PlayerReach {
        /** Online, in the resident's world, within {@link #PLAYER_REACH_BLOCKS}. */
        NEAR,
        /** Online but in another world or farther away. */
        FAR,
        /** Not online. */
        OFFLINE
    }

    /**
     * The resident's state as the policy reads it.
     *
     * @param phase where it is in its day
     * @param onDuty whether it is a guard on duty or called up
     * @param inBed whether it lies in its bed
     * @param occupation its present activity, which names Core's reflexes
     * @param villageAlarmed whether its village's alarm is up
     * @param holdHolder the plugin holding it for a conversation, Villagers' own greeting excluded
     * @param liveRequestHolder the plugin whose request is live on it
     * @param liveRequestFights whether that live request is a fight or a defence
     * @param liveRequestCommitting whether that live request's exchange is being settled
     * @param busyElsewhere whether other Villagers work a request does not interrupt holds it now: a
     *     hand-over, chest trip, pickup, meal, craft, build, guard post, shelter or a walk to its bed; not its walk
     *     home, which a request ends as it ends leisure
     */
    public record ResidentState(
        VillagerDailyPhase phase,
        boolean onDuty,
        boolean inBed,
        VillagerOccupation occupation,
        boolean villageAlarmed,
        Optional<PluginKey> holdHolder,
        Optional<PluginKey> liveRequestHolder,
        boolean liveRequestFights,
        boolean liveRequestCommitting,
        boolean busyElsewhere
    ) {
        /** Validates the components. */
        public ResidentState {
            Objects.requireNonNull(phase, "phase");
            Objects.requireNonNull(occupation, "occupation");
            Objects.requireNonNull(holdHolder, "holdHolder");
            Objects.requireNonNull(liveRequestHolder, "liveRequestHolder");
        }
    }

    /**
     * One refusal, as the public service returns it.
     *
     * @param outcome Core result outcome
     * @param code stable refusal code
     * @param message operator-readable explanation
     */
    public record Refusal(ApiOutcome outcome, String code, String message) {
        /** Validates the components. */
        public Refusal {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }
    }
}
