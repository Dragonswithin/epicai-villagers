package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.inventory.CraftState;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.inventory.CraftRequest;
import ai.epic.core.api.inventory.CraftRequestId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.BlockSide;
import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.role.VillagerCraftingRecipes;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Plans each resident's own spare bedding from its available material counts. Food and duty take priority.
 * The server-thread coordinator submits the selected craft through {@link VillagerCraftDispatch} and records
 * its observed result with {@link VillagerGuestBedCraftProofs}. Outstanding steps are serviced on every
 * duty pass. Ordinary stock and recipe decisions share a hundred-tick census across ten duty passes.
 * Only identities wait between passes. Inventory, current work holds and the chosen station are read
 * when a resident is inspected. A native acceptance starts the hundred-tick admission cooldown.
 *
 * <p>Bread comes before the spare bed ("Bread first": "While a village is under its food cap, wheat
 * goes to bread; spare straw beds get wheat only above that. Guests' spare beds arrive later."). While the host's
 * {@link #breadFirst(Predicate)} read says so for a resident's village, that resident publishes no wheat need and
 * starts no step for its spare bed, and each village says once when its beds begin to wait and once when they are
 * made again. {@link #breadFirst(java.util.function.BooleanSupplier, boolean, boolean)} is the rule itself: a village with a guest actually
 * staying is never held back, so only the bed kept in case waits. A step already under way is not ended for it.</p>
 */
final class VillagerGuestBedCrafting {
    static final ItemKey STRAW_BED = ai.epic.villagers.role.VillagerNeedsPolicy.GUEST_BED;
    private static final long CHECK_TICKS = 100L;
    private static final int DUTY_TICKS = 10;
    private static final long STEP_TIMEOUT = 1_200L;
    private final InventoryService inventory;
    private final VillagerCraftDispatch crafts;
    private final VillagerGuestBedCraftProofs proofs;
    private final Map<ActorId,VillagerResidentView> views = new HashMap<>();
    private final WorldActionService worldActions;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerWorkstationBlocks tables;
    private final Function<UUID, Optional<Boolean>> placedSpare;
    private final Predicate<String> foodNeed;
    private final Predicate<VillagerResidentView> atHome;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<ActorId, Step> steps = new HashMap<>();
    private final Map<UUID, List<VillagerWish>> needs = new HashMap<>();
    private final Map<ActorId, Long> retryAt = new HashMap<>();
    private record Check(long tick, String reason) { }
    private final Map<UUID,Check> checks = new HashMap<>();
    /** One character and physical binding outstanding in the current census, without a saved view or job. */
    private record Member(ActorId actor, UUID identity, ActorProviderKey provider) {
        static Member of(VillagerResidentView view) {
            return new Member(view.actorId(), view.resident().identityId(), view.snapshot().providerKey());
        }
    }
    private final ArrayDeque<Member> remaining = new ArrayDeque<>();
    /** Whether a resident's village keeps its wheat for bread now, so its spare bed waits; nobody's by default. */
    private Predicate<VillagerResidentView> breadFirst = view -> false;
    /** Villages whose spare beds were last said to wait for bread, so each change is said once. */
    private final Set<String> waitingForBread = new java.util.HashSet<>();
    private int perPass;
    private long nextCheck;
    private long nextSlice;
    private long nextStart;

    VillagerGuestBedCrafting(final VillagerGuestBedCraftProofs proofs, final InventoryService inventory,final VillagerCraftDispatch crafts, final WorldActionService worldActions,
        final VillagerWorkOutcomes outcomes, final VillagerVillageFeatureCatalog catalog, final VillagerWorkstationBlocks tables,
        final Function<UUID, Optional<Boolean>> placedSpare, final Predicate<String> foodNeed, final Predicate<VillagerResidentView> atHome,
        final Consumer<ActorId> release,
        final Supplier<Instant> clock, final Logger logger) {
        this.inventory = inventory;
        this.crafts=java.util.Objects.requireNonNull(crafts);
        this.proofs = proofs;
        this.worldActions = worldActions;
        this.outcomes = outcomes;
        this.catalog = catalog;
        this.tables = tables;
        this.placedSpare = placedSpare;
        this.foodNeed = foodNeed;
        this.atHome = atHome;
        this.release = release;
        this.clock = clock;
        this.logger = logger;
    }

    /**
     * Installs the host's read of whether a resident's village keeps its wheat for bread now
     * ({@link #breadFirst(java.util.function.BooleanSupplier, boolean, boolean)} from the village's guests, chest reads and food cap).
     */
    void breadFirst(final Predicate<VillagerResidentView> breadFirst) {
        this.breadFirst = java.util.Objects.requireNonNull(breadFirst, "breadFirst");
    }

    /**
     * the maintainer's rule of 2026-11-30, "Bread first": "While a village is under its food cap, wheat goes to bread; spare straw
     * beds get wheat only above that. Guests' spare beds arrive later." Live 2026-11-29 on the test server: no bread in six game
     * days, while all of Firholt's stored wheat went to its residents' spare-bed needs.
     *
     * @param guestStaying whether a resident of the village is a guest at night now, its own bed being no home: its
     *     host's straw bed is then no bed kept in case, and the bedless-guest rule stands unchanged;
     *     asked only when the beds would otherwise wait
     * @param chestsRead whether every chest of the village is read; a stock not known does not release wheat
     * @param foodUnderCap whether the village's chests still take food: under the cap, or after a pause at the cap
     *     once the stock fell to the producers' resume mark ({@code VillagerStorehouseStock#accepts}), which is also
     *     when its bakers bake spare wheat
     * @return whether the residents' spare straw beds wait and take no wheat
     */
    static boolean breadFirst(final java.util.function.BooleanSupplier guestStaying, final boolean chestsRead, final boolean foodUnderCap) {
        return (!chestsRead || foodUnderCap) && !guestStaying.getAsBoolean();
    }

    String proofReport(final UUID identity) {
        final var check=this.checks.get(identity);
        return this.proofs.report(identity)+" last_craft_check="+(check==null ? "not_checked" : "tick="+check.tick()+" "+check.reason());
    }

    private void checked(final UUID identity, final long tick, final String reason) {
        this.checks.put(identity,new Check(tick,reason.length()<=200 ? reason : reason.substring(0,200)));
    }

    /** Returns only the first actually tested veto, preserving the scheduler's short-circuit reads. */
    private String withheld(final VillagerResidentView view, final Set<String> alarmed) {
        if (view.phase()==VillagerDailyPhase.SLEEPING) { return "sleeping"; }
        if (view.onDuty()) { return "on_duty"; }
        if (view.phase()==VillagerDailyPhase.RETURNING_HOME && !this.atHome.test(view)) { return "returning_home_not_at_home"; }
        if (alarmed.contains(view.villageKey())) { return "village_alarmed"; }
        if (this.foodNeed.test(view.villageKey())) { return "village_food_need"; }
        final boolean waits = this.breadFirst.test(view);
        if (waits && this.waitingForBread.add(view.villageKey())) {
            this.logger.info("Spare straw guest beds of village " + view.villageKey()
                + " wait: its wheat goes to bread first while its food stock is under its cap or its chests are not all read.");
        } else if (!waits && this.waitingForBread.remove(view.villageKey())) {
            this.logger.info("Spare straw guest beds of village " + view.villageKey()
                + " are made again: its food stock is at its cap, or a guest is staying.");
        }
        return waits ? "wheat_goes_to_bread_under_food_cap" : null;
    }

    List<VillagerWish> wishes(final ActorId actor) {
        final var view = this.views.get(actor);
        return view == null ? List.of() : this.needs.getOrDefault(view.resident().identityId(), List.of());
    }
    Set<ActorId> activeActorIds() { return Set.copyOf(this.steps.keySet()); }

    void observe(final VillagerResidentCapture capture, final long tick) {
        if (!capture.complete()) { return; }
        this.views.clear();
        capture.residents().forEach(view -> this.views.put(view.actorId(),view));
        this.proofs.retryObserved();
        for(var ready:this.proofs.ready()) { this.crafts.owned("bed",ready.intent()).ifPresent(request->this.crafts.ack(request.value())); }
        for (var proof:this.proofs.pending()) {
            final var view=this.views.get(proof.actor());
            if (view==null || this.steps.containsKey(proof.actor())) { continue; }
            if (!view.resident().identityId().equals(proof.identity())) {
                this.proofs.unknown(proof.identity(),"character incarnation changed; old work is not the replacement's proof");
                continue;
            }
            final var known=proof.request().or(()->this.crafts.owned("bed",proof.intent()));
            if(known.isEmpty()) { continue; } // Old unknown15 intent has no16 association: never guess/reset it.
            final var request=known.orElseThrow();this.proofs.accepted(proof.identity(),proof.intent(),request);
            if(this.crafts.refused("bed",proof.intent())) { continue; }
            final var receipt=this.crafts.evidence(request.value());
            if(receipt.isPresent()) {
                if(!this.proofs.completed(view,proof.intent(),receipt.orElseThrow())) { this.proofs.unknown(proof.identity(),"Observed receipt does not match own bedding intent."); }
                if(this.proofs.resolved(proof.identity(),proof.intent())) { this.crafts.ack(request.value()); }
                continue;
            }
            final var outcome=this.crafts.poll(request.value());
            if(outcome.isPresent()) {
                if(outcome.orElseThrow().code().startsWith("craft_failed_")) { this.proofs.notAccepted(proof.identity(),proof.intent());this.crafts.ack(request.value()); }
                else { this.proofs.unknown(proof.identity(),"Original craft remains unresolved: "+outcome.orElseThrow().code()); }
            } else {
                this.outcomes.watch(request.value());this.steps.put(proof.actor(),new Step(request.value(),proof.identity(),true,Optional.of(proof.intent()),tick));
            }
        }
    }

    void tick(final long tick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy) {
        this.observe(capture,tick);
        for (Map.Entry<ActorId, Step> entry : Map.copyOf(this.steps).entrySet()) {
            this.follow(entry.getKey(), entry.getValue(), tick, true);
            if (capture.complete() && capture.byActor(entry.getKey())
                .map(view -> !view.resident().identityId().equals(entry.getValue().identity()) || view.phase()==VillagerDailyPhase.SLEEPING
                    || view.onDuty() || alarmed.contains(view.villageKey()) || this.foodNeed.test(view.villageKey())).orElse(true)) {
                this.preempt(entry.getKey(), tick);
            }
        }
        if (!capture.complete()) { return; }
        if (tick >= this.nextCheck) {
            beginCycle(tick, capture);
        }
        if (tick < this.nextSlice || this.remaining.isEmpty()) { return; }
        this.nextSlice = tick + DUTY_TICKS;
        final int slotsLeft = (int) Math.ceilDiv(this.nextCheck - tick, DUTY_TICKS);
        final int budget = Math.min(this.perPass, Math.ceilDiv(this.remaining.size(), slotsLeft));
        for (int i = 0; i < budget; i++) {
            final Member member = this.remaining.removeFirst();
            final VillagerResidentView view = capture.byActor(member.actor()).orElse(null);
            if (view != null && member.identity().equals(view.resident().identityId())
                && member.provider().equals(view.snapshot().providerKey())) {
                inspect(tick, view, alarmed, busy);
            }
        }
    }

    private void beginCycle(long tick, VillagerResidentCapture capture) {
        final var current = new LinkedHashSet<Member>();
        for (VillagerResidentView view : capture.residents()) { current.add(Member.of(view)); }
        // Serve survivors missed on an incomplete or late pass before repeating the head of the roster.
        final var ordered = new LinkedHashSet<>(this.remaining);
        ordered.retainAll(current);
        ordered.addAll(current);
        this.remaining.clear();
        this.remaining.addAll(ordered);
        this.perPass = Math.ceilDiv(current.size(), (int) (CHECK_TICKS / DUTY_TICKS));
        this.nextCheck = tick + CHECK_TICKS;
        this.retryAt.keySet().retainAll(this.views.keySet());
        final var identities = current.stream().map(Member::identity).collect(java.util.stream.Collectors.toSet());
        this.needs.keySet().retainAll(identities);
        this.checks.keySet().retainAll(identities);
    }

    /** Inspects fresh material, duty and physical station evidence for one current character. */
    private void inspect(final long tick, final VillagerResidentView view, final Set<String> alarmed, final Set<ActorId> busy) {
        final ActorId actor = view.actorId();
        final UUID identity=view.resident().identityId();
        if (this.steps.containsKey(actor)) { this.checked(identity,tick,"work_pending request="+this.steps.get(actor).request()); return; }
        final var stock = this.inventory.aggregateCounts(actor);
        final Optional<Map<ItemKey, Integer>> read = stock.value();
        if (read.isEmpty()) {
            this.needs.remove(identity);
            this.checked(identity,tick,"inventory_unavailable outcome="+stock.outcome()+" code="+stock.code());
            return;
        }
        final Optional<Boolean> placed = this.placedSpare.apply(identity);
        final var retryable=this.proofs.unresolved(identity).filter(proof->this.crafts.refused("bed",proof.intent()));
        final boolean proofBlocked=this.proofs.blocked(identity) && retryable.isEmpty();
        if (proofBlocked || placed.isEmpty()
            || this.proofs.crafted(identity) && (read.orElseThrow().getOrDefault(STRAW_BED,0)>0 || placed.orElseThrow())) {
            this.needs.remove(identity);
            this.checked(identity,tick,proofBlocked ? "own_craft_evidence_unknown_or_unreadable"
                : placed.isEmpty() ? "placed_stock_unavailable" : "own_craft_and_spare_present");
            return;
        }
        final Map<ItemKey,Integer> usable=new HashMap<>(read.orElseThrow());
        if (!this.proofs.crafted(identity)) { usable.remove(STRAW_BED); } // Existing stock cannot prove this character crafted it.
        final String withheld=this.withheld(view,alarmed);
        if (withheld!=null) {
            this.needs.remove(identity);
            this.checked(identity,tick,withheld);
            return;
        }
        final List<VillagerVillageFeatureCatalog.Feature> stations = this.catalog.features(view.villageKey(), VillagerVillageFeatureKind.WORKSTATION);
        final Optional<VillagerWorkstationBlocks.Cell> table = this.tables.table(view.world(), stations)
            .filter(cell -> Math.abs(cell.y()-view.villageCenter().getY()) <= VillagerFarmSites.MAX_CLIMB);
        final VillagerCraftingRecipes.Step plan = VillagerCraftingRecipes.plan(STRAW_BED, usable, table.isPresent());
        if (plan instanceof VillagerCraftingRecipes.Gather gather) {
            this.needs.put(identity, gather.missing().stream().map(material -> new VillagerWish(VillagerWishKind.NEED,
                VillagerWishPurpose.BUILDING, material.accepted(), material.held() + material.missing(), material.held(),
                "a resident needs " + material.name() + " to make its own spare straw guest bed")).toList());
            this.checked(identity,tick,"materials_missing "+gather.missing().stream().limit(4)
                .map(material -> material.name()+" x"+material.missing()).toList());
            return;
        }
        this.needs.remove(identity);
        if (tick < this.nextStart || busy.contains(actor) || tick < this.retryAt.getOrDefault(actor, Long.MIN_VALUE)) {
            this.checked(identity,tick,tick < this.nextStart ? "bedding_start_next_tick="+this.nextStart : busy.contains(actor) ? "busy" : "retry_until="+this.retryAt.get(actor));
            return;
        }
        if (plan instanceof VillagerCraftingRecipes.Craft craft) {
            final Optional<ai.epic.core.api.WorldPosition> at = craft.atTable() ? table.map(cell ->
                VillagerWorldPositions.blockCenter(view.world(), cell.x(), cell.y(), cell.z())) : Optional.empty();
            if (craft.atTable() && at.isEmpty()) { this.checked(identity,tick,"craft_table_unavailable"); return; }
            this.release.accept(actor);
            final Optional<UUID> intent=retryable.map(VillagerGuestBedCraftProofs.Proof::intent).or(()->this.proofs.begin(view,craft.recipe(),craft.crafts()));
            if(retryable.isPresent() && !this.proofs.replanRefused(identity,intent.orElseThrow(),craft.recipe(),craft.crafts())) { return; }
            if (intent.isEmpty()) { this.checked(identity,tick,"own_craft_intent_not_saved"); return; }
            final ApiResult<CraftRequestId> submitted = this.crafts.submit(view.world().getUID(),identity,actor,"bed",intent.orElseThrow(),
                VillagerCraftDispatch.context(Map.of("goal","own-spare-straw-bed","intent",intent.orElseThrow().toString(),
                    "provider",view.snapshot().providerKey().toString(),"village",view.villageKey())),craft.recipe(),craft.crafts(),at);
            if (intent.isPresent()) {
                if (submitted.value().isPresent()) { this.proofs.accepted(identity,intent.orElseThrow(),submitted.value().orElseThrow()); }
                else if(this.crafts.refused("bed",intent.orElseThrow())) { this.crafts.owned("bed",intent.orElseThrow()).ifPresent(id->this.proofs.accepted(identity,intent.orElseThrow(),id)); }
                else {
                    if(submitted.code().contains("review") || submitted.code().contains("unresolved") || submitted.code().contains("unavailable")) { this.proofs.unknown(identity,submitted.code()); }
                    else { this.proofs.notAccepted(identity,intent.orElseThrow()); }
                }
            }
            this.started(view, submitted.value().map(CraftRequestId::value), true, intent, tick,
                "crafts " + craft.recipe().value() + " x" + craft.crafts(), submitted.code());
        } else if (plan instanceof VillagerCraftingRecipes.PlaceTable) {
            final Optional<VillagerWorkstationBlocks.Cell> place = this.tables.placement(view.world(), stations, view.position())
                .filter(cell -> Math.abs(cell.y()-view.villageCenter().getY()) <= VillagerFarmSites.MAX_CLIMB);
            if (place.isEmpty()) { this.checked(identity,tick,"craft_table_site_unavailable"); return; }
            final var held=this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, actor,
                Optional.of(VillagerCraftingRecipes.CRAFTING_TABLE));
            if (!held.succeeded()) { this.checked(identity,tick,"craft_table_held_item_refused outcome="+held.outcome()+" code="+held.code()); return; }
            final var cell = place.orElseThrow();
            this.release.accept(actor);
            final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
                new WorldActionRequestId(UUID.randomUUID()), actor, WorldActionKind.PLACE_BLOCK,
                VillagerWorldPositions.blockCenter(view.world(), cell.x(), cell.y(), cell.z()),
                Optional.of(VillagerCraftingRecipes.CRAFTING_TABLE), "minecraft:air",
                new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(),
                    Set.of(WorldActionKind.PLACE_BLOCK), "villagers_guest_bed_table", this.clock.get().plusSeconds(90)),
                MutationConstraints.strictSingleBlock(), true, Optional.empty(), Optional.empty(), Optional.of(BlockSide.DOWN), Optional.empty()));
            this.started(view, submitted.value().map(WorldActionRequestId::value), false, Optional.empty(), tick,
                "places a real crafting table for its spare straw guest bed", submitted.code());
        } else {
            this.checked(identity,tick,"planner_done");
        }
    }

    private void started(final VillagerResidentView view, final Optional<UUID> request, final boolean craft, final Optional<UUID> intent,
        final long tick, final String what, final String code) {
        this.checked(view.resident().identityId(),tick,"submit accepted="+request.isPresent()+" code="+code+" request="+request.map(Object::toString).orElse("none"));
        if (request.isEmpty()) {
            this.retryAt.put(view.actorId(), tick + CHECK_TICKS);
            this.logger.info(view.resident().identityName() + " cannot prepare its spare straw guest bed: " + code);
            return;
        }
        this.nextStart = tick + CHECK_TICKS;
        this.outcomes.watch(request.orElseThrow());
        this.steps.put(view.actorId(), new Step(request.orElseThrow(), view.resident().identityId(), craft, intent, tick));
        this.logger.info(view.resident().identityName() + " " + what + " for its spare straw guest bed; request=" + request.orElseThrow());
    }

    private void follow(final ActorId actor, final Step step, final long tick, final boolean cancelOnTimeout) {
        if(step.craft()) {
            final var actual=this.crafts.evidence(step.request());
            if(actual.isPresent()) {
                final var view=this.views.get(actor);
                if(view==null || !view.resident().identityId().equals(step.identity())
                    || !this.proofs.completed(view,step.intent().orElseThrow(),actual.orElseThrow())) {
                    this.proofs.unknown(step.identity(),"Terminal evidence does not fit current own-craft intent/incarnation.");
                }
                if(this.proofs.resolved(step.identity(),step.intent().orElseThrow())) { this.crafts.ack(step.request()); }
                this.forget(actor,step);this.retryAt.put(actor,tick+CHECK_TICKS);return;
            }
            final var terminal=this.crafts.poll(step.request());
            if(terminal.isPresent()) {
                if(terminal.orElseThrow().code().startsWith("craft_failed_")) { this.proofs.notAccepted(step.identity(),step.intent().orElseThrow());this.crafts.ack(step.request()); }
                else { this.proofs.unknown(step.identity(),"No exact craft completion: "+terminal.orElseThrow().code()); }
                this.forget(actor,step);return;
            }
        } else if(this.worldActions.receipt(new WorldActionRequestId(step.request())).value().filter(value->value.actorId().equals(actor)).isPresent()) {
            this.forget(actor,step);this.retryAt.put(actor,tick+CHECK_TICKS);return;
        }
        final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(step.request());
        if (!step.craft() && outcome.isPresent() && !outcome.orElseThrow().completed()) {
            step.intent().ifPresent(intent->this.proofs.notAccepted(step.identity(),intent));
            this.forget(actor, step);
            this.retryAt.put(actor, tick + CHECK_TICKS);
        } else if (cancelOnTimeout && outcome.isEmpty() && tick - step.tick() > STEP_TIMEOUT) {
            this.preempt(actor, tick);
        }
        // A completed event without an observed receipt is uncertain, never permission to repeat consumption.
    }

    boolean preempt(final ActorId actor, final long tick) {
        final Step step = this.steps.get(actor);
        if (step == null) { return false; }
        this.follow(actor,step,tick,false);
        if (!this.steps.containsKey(actor)) { return true; }
        final boolean stopped = step.craft() ? VillagerCoreCancels.craft(this.inventory, step.request())
            : VillagerCoreCancels.worldAction(this.worldActions, step.request());
        if (stopped) {
            step.intent().ifPresent(intent->this.proofs.notAccepted(step.identity(),intent));
            if(step.craft()) { this.crafts.poll(step.request());this.crafts.ack(step.request()); }
            this.forget(actor, step); this.retryAt.put(actor, tick + CHECK_TICKS);
        }
        return true;
    }

    void stop() {
        for (var entry:Map.copyOf(this.steps).entrySet()) { this.follow(entry.getKey(),entry.getValue(),0L,false); }
        for (ActorId actor : Set.copyOf(this.steps.keySet())) { this.preempt(actor, 0L); }
        this.proofs.retryObserved();
        this.needs.clear();
        this.retryAt.clear();
        this.checks.clear();
        this.waitingForBread.clear();
        this.remaining.clear();
        this.views.keySet().retainAll(this.steps.keySet());
        this.perPass = 0;
        this.nextCheck = 0L;
        this.nextSlice = 0L;
        this.nextStart = 0L;
    }

    private void forget(final ActorId actor, final Step step) {
        this.steps.remove(actor);
        this.outcomes.forget(step.request());
    }

    private record Step(UUID request, UUID identity, boolean craft, Optional<UUID> intent, long tick) { }
}
