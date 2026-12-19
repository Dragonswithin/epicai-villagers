package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.role.VillagerGuardKit;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * Assigns one available armed guard per village to a visible spider when the village needs string.
 * An active watch guard may hunt when no alarm or other duty holds it. Runs on the server thread. A sword in a pocket qualifies because Core draws it for combat.
 * Core owns the directed fight, and ordinary kill-loot collection
 * owns the drops. The host omits the exact live hunt from defence-alarm evidence;
 * genuine sightings and other reflex episodes still reach defence. Higher-priority busy owners
 * cancel an active hunt, while its own Core episode is excluded from that one busy check. This owner releases only its recorded engagement and keeps uncertain releases
 * reserved until Core can reconcile them. Engagements and retry delays are process-local.
 */
final class VillagerStringHunt {
    static final long CHECK_TICKS = 100;
    private static final long CHASE_TICKS = 600;
    private static final long REST_TICKS = 600;
    private static final Set<String> SPIDERS = Set.of("minecraft:spider", "minecraft:cave_spider");

    /** Original guard and target of the directed engagement. */
    private record Chase(ActorId guard, UUID target, long deadline) { }

    private final ControlService control;
    private final PerceptionService perception;
    private final InventoryService inventory;
    private final Logger logger;
    private final Map<String, Chase> chases = new HashMap<>();
    private final Map<String, Long> rest = new HashMap<>();
    private long nextCheck;

    VillagerStringHunt(ControlService control, PerceptionService perception, InventoryService inventory, Logger logger) {
        this.control = control;
        this.perception = perception;
        this.inventory = inventory;
        this.logger = VillagerActivityLogger.plain(logger);
    }

    void tick(long tick, VillagerResidentCapture capture, Predicate<VillagerResidentView> demand,
        Set<String> alarmed, Set<ActorId> busy, Set<ActorId> hungry) {
        for (var entry : List.copyOf(chases.entrySet())) {
            var chase = entry.getValue();
            var current = control.engagement(VillagerOwnership.PLUGIN_KEY, chase.guard());
            var guard = capture.byActor(chase.guard()).filter(view -> available(view) && view.villageKey().equals(entry.getKey()));
            boolean stop = tick >= chase.deadline() || !capture.complete() || guard.isEmpty()
                || alarmed.contains(entry.getKey()) || hungry.contains(chase.guard()) || busy.contains(chase.guard())
                || guard.filter(demand).isEmpty();
            if (current.value().filter(fight -> fight.directed() && fight.targetEntityId().equals(chase.target())).isPresent()) {
                if (!stop || !preempt(chase.guard(), tick)) continue;
            } else if (current.value().isEmpty() && !notEngaged(current)) {
                continue;
            }
            chases.remove(entry.getKey());
            rest.put(entry.getKey(), tick + REST_TICKS);
        }

        if (!capture.complete() || tick < nextCheck) return;
        nextCheck = tick + CHECK_TICKS;
        rest.values().removeIf(until -> until <= tick);
        for (var guard : capture.residents()) {
            var village = guard.villageKey();
            if (!available(guard) || chases.containsKey(village) || rest.containsKey(village) || alarmed.contains(village)
                || busy.contains(guard.actorId()) || hungry.contains(guard.actorId()) || !demand.test(guard) || !armed(guard.actorId())
                || !notEngaged(control.engagement(VillagerOwnership.PLUGIN_KEY, guard.actorId()))) continue;
            var area = capture.villages().get(village).defendedArea();
            var sight = perception.visibleEntities(guard.actorId()).value();
            if (sight.isEmpty() || sight.orElseThrow().staleAfterTick() < tick || !area.contains(guard.position())) continue;
            var target = sight.orElseThrow().entities().stream().filter(fact -> eligible(fact, area))
                .filter(fact -> chases.values().stream().noneMatch(chase -> chase.target().equals(fact.entityId())))
                .min(Comparator.comparingDouble(fact -> guard.position().distanceSquared(new org.bukkit.Location(
                    guard.world(), fact.position().x(), fact.position().y(), fact.position().z()))));
            if (target.isEmpty()) continue;
            final UUID spider = target.orElseThrow().entityId();
            var result = control.engage(VillagerOwnership.PLUGIN_KEY, guard.actorId(), spider);
            if (result.succeeded() || result.outcome() == ApiOutcome.ACCEPTED) {
                chases.put(village, new Chase(guard.actorId(), spider, tick + CHASE_TICKS));
                logger.info(guard.resident().identityName() + " hunts spider " + spider + " for string in village " + village + ".");
            }
        }
    }

    private static boolean available(VillagerResidentView guard) {
        return guard.phase() == VillagerDailyPhase.ACTIVE && guard.position() != null
            && VillagerRolePolicyCatalog.isGuardRole(guard.professionId());
    }

    private boolean armed(ActorId actor) {
        return inventory.aggregateCounts(actor).value().map(carried ->
            VillagerGuardKit.SWORDS.stream().anyMatch(sword -> carried.getOrDefault(sword, 0) > 0)).orElse(false);
    }

    private static boolean eligible(VisibleEntityFact fact, VillagerDefendedArea area) {
        var at = fact.position();
        return SPIDERS.contains(fact.entityTypeKey()) && fact.actorId().isEmpty() && fact.displayName().isEmpty()
            && at.worldId().equals(area.center().getWorld().getUID()) && area.contains(at.x(), at.y(), at.z());
    }

    /** Matches the exact live hunt when defence classifies an engagement as threat evidence. */
    boolean ownsEpisode(ActorId guard, VillagerReflexEpisodes.Episode episode) {
        if (episode.kind() != ReflexEpisodeKind.GUARD_ENGAGEMENT) return false;
        return chases.values().stream()
            .filter(chase -> chase.guard().equals(guard) && episode.threatEntity().filter(chase.target()::equals).isPresent())
            .anyMatch(chase -> control.engagement(VillagerOwnership.PLUGIN_KEY, guard).value()
                .filter(fight -> fight.directed() && fight.targetEntityId().equals(chase.target())).isPresent());
    }

    /** A hunt's own Core episode holds ordinary work, but does not preempt the hunt itself. */
    Set<ActorId> otherReflexOwners(Map<ActorId, List<VillagerReflexEpisodes.Episode>> episodes) {
        return episodes.entrySet().stream()
            .filter(entry -> entry.getValue().stream().anyMatch(episode -> !this.ownsEpisode(entry.getKey(), episode)))
            .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    Set<ActorId> activeActorIds() {
        return chases.values().stream().map(Chase::guard).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    boolean preempt(ActorId actor, long tick) {
        for (var entry : List.copyOf(chases.entrySet())) {
            if (!entry.getValue().guard().equals(actor)) continue;
            var current = control.engagement(VillagerOwnership.PLUGIN_KEY, actor);
            if (current.value().isEmpty() && !notEngaged(current)) return false;
            if (current.value().filter(fight -> fight.directed() && fight.targetEntityId().equals(entry.getValue().target())).isPresent()) {
                var end = control.disengage(VillagerOwnership.PLUGIN_KEY, actor);
                if (!end.succeeded() && !notEngaged(end)) return false;
            }
            chases.remove(entry.getKey());
            rest.put(entry.getKey(), tick + REST_TICKS);
        }
        return true;
    }

    void stop() {
        for (ActorId actor : activeActorIds()) preempt(actor, org.bukkit.Bukkit.getCurrentTick());
    }

    private static boolean notEngaged(ApiResult<?> result) {
        return result.outcome() == ApiOutcome.NOT_FOUND && result.code().equals("not_engaged");
    }
}
