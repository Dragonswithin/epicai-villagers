package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Has a village in famine kill an animal for meat ("Only a village that has no food at all, and
 * only animals beyond a herd size it keeps for breeding. Herds survive; a village in famine eats."; and 2026-11-13,
 * "Only when starving"). The rule on what may be hunted and by whom is Minds', 2026-11-13.
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS}, for each village the host says is in famine ({@code famine}: someone of it
 * starves, its chests, all read, hold no food and nobody of it carries any) that has no hunt running and no alarm
 * up, one hunter is sent after one animal. The hunter is an awake resident nobody else drives and who is not at
 * the edge of starving (one that only starves may hunt: food work is still its), a guard off duty first, standing
 * within {@link VillagerFarmSites#MAX_CLIMB} of the village's height. The animal is one of {@link #HUNTED} that
 * the hunter sees: an available guard who cannot see qualifying prey leaves the hunt to the next eyewitness.
 * A target must be an adult with no name shown, within that same height band and {@link #RANGE_BLOCKS} of the
 * village's middle, of a kind of which the village's residents together see more than {@link #HERD_KEPT} there,
 * the young and the named counted in. Built farm pens from every village are excluded from both the
 * hunt and its wild herd count. A chase ends when the original prey enters an enclosure or the
 * village can no longer establish wild surplus at any active chase check. The nearest such is taken. So a herd of eight or fewer is never touched,
 * and a kind is hunted down to eight and no further. When two villages see some of the same animals,
 * existing hunts reserve their actual prey and the last eight of their observed kind before another
 * village chooses. A recount keeps earlier hunts first. No village owns animals it merely sees.</p>
 *
 * <p>The hunt is Core's directed fight ({@code control().engage}): Core walks the hunter to the animal and strikes
 * it with what it holds until it is dead or lost. Core keeps no clock on it, so this owner ends it with
 * {@code disengage} after {@link #HUNT_TICKS}, or sooner when the hunter leaves the height band or the range, or
 * comes to the edge itself. At the regular famine check the complete resident roster, pockets and stores must still
 * establish that the village has no food. An unreadable original engagement stays reserved until it can be reconciled. A hunt is over when Core no longer reports the fight. The village then rests
 * {@link #AFTER_HUNT_TICKS} before another, so the meat can be picked up and eaten first; with no animal to hunt
 * it looks again after {@link #NONE_FOUND_TICKS}. The meat drops raw with no thrower: the pickup, hand-over and
 * storehouse rules move it as any food, and for {@link #FEEDS_TICKS} after a hunt the hunter's food goes first to
 * its village's residents at the edge ({@link #feeds}). Nothing here cooks it. Each hunt's start and end is a plain
 * line. Memory only. Server-thread only.</p>
 */
final class VillagerFamineHunt {
    static final long CHECK_PERIOD_TICKS = 100L;
    /** How long one hunt may run before it is called off. */
    static final long HUNT_TICKS = 1_200L;
    /** How long a village rests after a hunt. */
    static final long AFTER_HUNT_TICKS = 600L;
    /** How long a village with no animal to hunt waits before it looks again. */
    static final long NONE_FOUND_TICKS = 1_200L;
    /** How long after a hunt its hunter's food goes first to those at the edge. */
    static final long FEEDS_TICKS = 6_000L;
    /** Animals of a kind a village keeps for breeding, the young counted in. */
    static final int HERD_KEPT = 8;
    /** Blocks from a village's middle within which animals count as its herd and may be hunted. */
    static final double RANGE_BLOCKS = 64.0D;
    /** The kinds hunted: none of them can be tamed. */
    static final Set<String> HUNTED = Set.of("minecraft:cow", "minecraft:pig", "minecraft:sheep", "minecraft:chicken");

    private final ControlService control;
    private final Function<ActorId, List<VisibleEntityFact>> readSight;
    private final Logger logger;
    private final Supplier<Optional<List<VillagerAnimalPenStore.Plan>>> pens;
    private final Map<String, Hunt> hunts = new LinkedHashMap<>();
    private final Map<String, Long> restUntil = new HashMap<>();
    /** Each village's last hunter and until when its food goes first to those at the edge. */
    private final Map<String, Hunt> lastHunters = new HashMap<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner.
     *
     * @param control Core control, for the directed fight
     * @param perception Core perception, for the animals residents see
     * @param pens current physical pen plans, empty when the store could not be read
     * @param logger the residents' activity log
     */
    VillagerFamineHunt(final ControlService control, final PerceptionService perception,
        final Supplier<Optional<List<VillagerAnimalPenStore.Plan>>> pens, final Logger logger) {
        this(control, actor -> perception.scene(actor).value().map(scene -> scene.entities()).orElse(List.of()), pens, logger);
    }

    VillagerFamineHunt(final ControlService control, final Function<ActorId, List<VisibleEntityFact>> readSight,
        final Supplier<Optional<List<VillagerAnimalPenStore.Plan>>> pens, final Logger logger) {
        this.pens = Objects.requireNonNull(pens, "pens");
        this.control = Objects.requireNonNull(control, "control");
        this.readSight = Objects.requireNonNull(readSight, "readSight");
        this.logger = VillagerActivityLogger.plain(Objects.requireNonNull(logger, "logger"));
    }

    /**
     * Ends hunts that are over or out of bounds and, once a check is due, starts at most one a village in famine.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param famine whether a village, by key, has someone starving and no food at all
     * @param edge residents at the edge of starving
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives now
     */
    void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Predicate<String> famine,
        final Set<ActorId> edge,
        final Set<String> alarmed,
        final Set<ActorId> busy
    ) {
        final boolean checkDue = currentTick >= this.nextCheckTick;
        if (!capture.complete() && this.hunts.isEmpty()) return;
        final var pens = capture.complete() && (checkDue || !this.hunts.isEmpty())
            ? this.pens.get() : Optional.<List<VillagerAnimalPenStore.Plan>>empty();
        for (Map.Entry<String, Hunt> entry : new ArrayList<>(this.hunts.entrySet())) {
            final Hunt hunt = entry.getValue();
            final Optional<VillagerResidentView> hunter = capture.byActor(hunt.hunter());
            final var engagement = this.control.engagement(VillagerOwnership.PLUGIN_KEY, hunt.hunter());
            if (engagement.value().isEmpty() && !notEngaged(engagement)) {
                continue;
            }
            final boolean fighting = engagement.value().filter(fight -> fight.directed() && fight.targetEntityId().equals(hunt.animal())).isPresent();
            final String off = !fighting ? null
                : !capture.complete() ? "the village's resident roster is incomplete"
                : hunter.isEmpty() ? "the hunter is gone"
                : currentTick >= hunt.startedTick() + HUNT_TICKS ? "it ran " + HUNT_TICKS / 20L + " seconds"
                : edge.contains(hunt.hunter()) ? "the hunter is at the edge of starving itself"
                : alarmed.contains(entry.getKey()) ? "the village's alarm is up"
                : checkDue && !famine.test(entry.getKey()) ? "the village's famine is no longer confirmed"
                : !inBounds(hunter.orElseThrow().position(), capture.villages().get(entry.getKey())) ? "the chase left the village's ground"
                : !this.stillWild(hunt, capture, entry.getKey(), pens) ? "wild prey or herd surplus is no longer confirmed"
                : null;
            if (off != null && !this.release(hunt)) {
                continue;
            }
            if (!fighting || off != null) {
                this.hunts.remove(entry.getKey());
                this.restUntil.put(entry.getKey(), currentTick + AFTER_HUNT_TICKS);
                this.lastHunters.put(entry.getKey(), new Hunt(hunt.hunter(), hunt.animal(), hunt.who(), hunt.kind(), currentTick + FEEDS_TICKS, Set.of()));
                this.logger.info(hunt.who() + "'s hunt of a " + hunt.kind() + " for village " + entry.getKey() + " "
                    + (off == null ? "is over: the animal is dead or lost" : "is called off: " + off) + ".");
            }
        }
        this.restUntil.values().removeIf(until -> until <= currentTick);
        this.lastHunters.values().removeIf(last -> last.startedTick() <= currentTick);
        if (!checkDue || !capture.complete()) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        if (pens.isEmpty()) {
            return;
        }
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            if (this.hunts.containsKey(key) || this.restUntil.containsKey(key) || alarmed.contains(key) || !famine.test(key)) {
                continue;
            }
            final List<VillagerResidentView> residents = capture.residents().stream().filter(view -> view.villageKey().equals(key)).toList();
            final var sightings = this.sightings(residents);
            final var seen = wildHerd(sightings, village, pens.orElseThrow());
            final Map<String, Set<UUID>> herds = new HashMap<>();
            seen.values().forEach(fact -> herds.computeIfAbsent(fact.entityTypeKey(), ignored -> new HashSet<>()).add(fact.entityId()));
            final Set<UUID> unavailable = this.reservedAnimals(herds.values(), Optional.empty());
            final List<VillagerResidentView> free = residents.stream()
                .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null)
                .filter(view -> !busy.contains(view.actorId()) && !edge.contains(view.actorId()) && inBounds(view.position(), village))
                .filter(view -> notEngaged(this.control.engagement(VillagerOwnership.PLUGIN_KEY, view.actorId())))
                .sorted(Comparator.comparing((VillagerResidentView view) -> !VillagerRolePolicyCatalog.isGuardRole(view.professionId()))
                    .thenComparing(view -> view.actorId().toString()))
                .toList();
            if (free.isEmpty()) {
                continue;
            }
            Optional<HuntTarget> selected = Optional.empty();
            for (VillagerResidentView resident : free) {
                final var prey = sightings.get(resident.actorId()).stream()
                    .filter(fact -> seen.containsKey(fact.entityId()) && near(fact, village) && huntable(fact))
                    .filter(fact -> !unavailable.contains(fact.entityId()))
                    .min(Comparator.comparingDouble((VisibleEntityFact fact) -> distance(fact, resident.position()))
                        .thenComparing(fact -> fact.entityId().toString()));
                if (prey.isPresent()) {
                    selected = Optional.of(new HuntTarget(resident, prey.orElseThrow()));
                    break;
                }
            }
            if (selected.isEmpty()) {
                this.restUntil.put(key, currentTick + NONE_FOUND_TICKS);
                continue;
            }
            final VillagerResidentView who = selected.orElseThrow().hunter();
            final VisibleEntityFact animal = selected.orElseThrow().prey();
            final String kind = animal.entityTypeKey().substring(animal.entityTypeKey().indexOf(':') + 1);
            final ApiResult<ActorId> engaged = this.control.engage(VillagerOwnership.PLUGIN_KEY, who.actorId(), animal.entityId());
            if (!engaged.succeeded() && engaged.outcome() != ApiOutcome.ACCEPTED) {
                this.restUntil.put(key, currentTick + AFTER_HUNT_TICKS);
                this.logger.info(who.resident().identityName() + "'s hunt of a " + kind + " for village " + key + " was refused: " + engaged.code() + ".");
                continue;
            }
            this.hunts.put(key, new Hunt(who.actorId(), animal.entityId(), who.resident().identityName(), kind, currentTick,
                herds.get(animal.entityTypeKey())));
            this.logger.info(who.resident().identityName() + " hunts a " + kind + " at " + (int) Math.floor(animal.position().x()) + ","
                + (int) Math.floor(animal.position().y()) + "," + (int) Math.floor(animal.position().z()) + " for village " + key
                + ": someone of it starves, its chests hold no food and nobody carries any; its residents see "
                + herds.get(animal.entityTypeKey()).size() + " of the kind there and keep " + HERD_KEPT + ".");
        }
        this.restUntil.keySet().retainAll(capture.villages().keySet());
    }

    /** Uses the whole recorded fence footprint, including the gate and its inside face. */
    private static boolean penned(final VisibleEntityFact fact, final List<VillagerAnimalPenStore.Plan> pens) {
        final var at = fact.position();
        return pens.stream().anyMatch(pen -> pen.built() && pen.world().equals(at.worldId())
            && pen.site().contains((int) Math.floor(at.x()), (int) Math.floor(at.z()))
            && at.y() >= pen.site().feetY() - 0.25D && at.y() < pen.site().feetY() + 2.0D);
    }

    /** One current scene per resident supplies both the village's herd and each hunter's personal sight. */
    private Map<ActorId, List<VisibleEntityFact>> sightings(final List<VillagerResidentView> residents) {
        final Map<ActorId, List<VisibleEntityFact>> sightings = new HashMap<>();
        for (VillagerResidentView resident : residents) {
            sightings.put(resident.actorId(), this.readSight.apply(resident.actorId()));
        }
        return sightings;
    }

    /** A sighting inside a pen takes precedence if two residents saw the same moving animal. */
    private static Map<UUID, VisibleEntityFact> wildHerd(final Map<ActorId, List<VisibleEntityFact>> sightings,
        final VillagerResidentCapture.Village village, final List<VillagerAnimalPenStore.Plan> pens) {
        final Map<UUID, VisibleEntityFact> seen = new HashMap<>();
        final Set<UUID> captive = new HashSet<>();
        for (List<VisibleEntityFact> sight : sightings.values()) {
            for (VisibleEntityFact fact : sight) {
                if (HUNTED.contains(fact.entityTypeKey()) && near(fact, village)) {
                    if (penned(fact, pens)) {
                        captive.add(fact.entityId());
                    } else {
                        seen.putIfAbsent(fact.entityId(), fact);
                    }
                }
            }
        }
        captive.forEach(seen::remove);
        return seen;
    }

    private boolean stillWild(final Hunt hunt, final VillagerResidentCapture capture, final String villageKey,
        final Optional<List<VillagerAnimalPenStore.Plan>> pens) {
        if (pens.isEmpty()) {
            return false;
        }
        final var village = capture.villages().get(villageKey);
        final var residents = capture.residents().stream().filter(view -> view.villageKey().equals(villageKey)).toList();
        final var sightings = this.sightings(residents);
        final var prey = sightings.getOrDefault(hunt.hunter(), List.of()).stream()
            .filter(animal -> animal.entityId().equals(hunt.animal())).findFirst();
        if (prey.isEmpty() || !huntable(prey.orElseThrow()) || !near(prey.orElseThrow(), village)
            || penned(prey.orElseThrow(), pens.orElseThrow())) {
            return false;
        }
        final var herd = wildHerd(sightings, village, pens.orElseThrow());
        final Set<UUID> sameKind = new HashSet<>();
        herd.values().stream().filter(animal -> animal.entityTypeKey().equals(prey.orElseThrow().entityTypeKey()))
            .forEach(animal -> sameKind.add(animal.entityId()));
        if (!sameKind.contains(hunt.animal()) || this.reservedAnimals(List.of(sameKind), Optional.of(hunt.animal())).contains(hunt.animal())) {
            return false;
        }
        this.hunts.put(villageKey, new Hunt(hunt.hunter(), hunt.animal(), hunt.who(), hunt.kind(), hunt.startedTick(), sameKind));
        return true;
    }

    /** Earlier admitted prey consume one animal each within every herd that actually saw them. */
    private Set<UUID> reservedAnimals(final Collection<Set<UUID>> villageHerds, final Optional<UUID> rechecking) {
        final Set<UUID> prey = new HashSet<>();
        final List<Set<UUID>> herds = new ArrayList<>(villageHerds);
        for (Hunt earlier : this.hunts.values()) {
            if (rechecking.filter(earlier.animal()::equals).isPresent()) {
                break;
            }
            prey.add(earlier.animal());
            herds.add(earlier.observedHerd());
        }
        final Set<UUID> unavailable = new HashSet<>(prey);
        for (Set<UUID> herd : herds) {
            if (herd.stream().filter(animal -> !prey.contains(animal)).limit(HERD_KEPT + 1L).count() <= HERD_KEPT) {
                unavailable.addAll(herd);
            }
        }
        return unavailable;
    }

    private static boolean notEngaged(final ApiResult<?> result) {
        return result.outcome() == ApiOutcome.NOT_FOUND && result.code().equals("not_engaged");
    }

    /** Releases only the original prey. Unknown outcomes keep a live hunt reserved for another read. */
    private boolean release(final Hunt hunt) {
        final var current = this.control.engagement(VillagerOwnership.PLUGIN_KEY, hunt.hunter());
        if (current.value().isEmpty()) {
            return notEngaged(current);
        }
        if (current.value().filter(fight -> fight.directed() && fight.targetEntityId().equals(hunt.animal())).isEmpty()) {
            return true;
        }
        final var end = this.control.disengage(VillagerOwnership.PLUGIN_KEY, hunt.hunter());
        return end.succeeded() || notEngaged(end);
    }

    /** Whether an animal may be struck: an adult, with no name shown. The kind and the herd are judged by the caller. */
    static boolean huntable(final VisibleEntityFact fact) {
        return HUNTED.contains(fact.entityTypeKey()) && fact.actorId().isEmpty() && fact.displayName().isEmpty()
            && !Boolean.parseBoolean(fact.traits().get("baby"));
    }

    private static boolean near(final VisibleEntityFact fact, final VillagerResidentCapture.Village village) {
        final Location middle = village.center();
        return Math.hypot(fact.position().x() - middle.getX(), fact.position().z() - middle.getZ()) <= RANGE_BLOCKS
            && Math.abs(fact.position().y() - middle.getY()) <= VillagerFarmSites.MAX_CLIMB;
    }

    private static boolean inBounds(final Location at, final VillagerResidentCapture.Village village) {
        return at != null && village != null && Math.abs(at.getY() - village.center().getY()) <= VillagerFarmSites.MAX_CLIMB
            && Math.hypot(at.getX() - village.center().getX(), at.getZ() - village.center().getZ()) <= RANGE_BLOCKS + 32.0D;
    }

    private static double distance(final VisibleEntityFact fact, final Location at) {
        return Math.hypot(fact.position().x() - at.getX(), fact.position().z() - at.getZ());
    }

    /** @return residents whose hunt runs in Core */
    Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new HashSet<>();
        this.hunts.values().forEach(hunt -> active.add(hunt.hunter()));
        return Set.copyOf(active);
    }

    /**
     * @param capture the resident capture
     * @param edge residents at the edge of starving
     * @return each village's hunter of a hunt running or lately over, with its village's residents at the edge, whom
     *     its food goes to first ({@link VillagerGifts#feedFirst})
     */
    Map<ActorId, Set<ActorId>> feeds(final VillagerResidentCapture capture, final Set<ActorId> edge) {
        final Map<ActorId, Set<ActorId>> feeds = new HashMap<>();
        final Map<String, Hunt> hunters = new HashMap<>(this.lastHunters);
        hunters.putAll(this.hunts);
        hunters.forEach((village, hunt) -> {
            final Set<ActorId> hungry = new HashSet<>();
            capture.residents().stream().filter(view -> view.villageKey().equals(village) && edge.contains(view.actorId())
                && !view.actorId().equals(hunt.hunter())).forEach(view -> hungry.add(view.actorId()));
            if (!hungry.isEmpty()) {
                feeds.put(hunt.hunter(), hungry);
            }
        });
        return feeds;
    }

    /**
     * Calls a resident's hunt off because a conversation hold has it now.
     *
     * @return true when a hunt was called off
     */
    boolean preempt(final ActorId actorId, final long currentTick) {
        for (Map.Entry<String, Hunt> entry : Map.copyOf(this.hunts).entrySet()) {
            if (entry.getValue().hunter().equals(actorId)) {
                if (!this.release(entry.getValue())) {
                    return false;
                }
                this.hunts.remove(entry.getKey());
                this.restUntil.put(entry.getKey(), currentTick + AFTER_HUNT_TICKS);
                this.logger.info(entry.getValue().who() + "'s hunt of a " + entry.getValue().kind() + " is called off: another owner has it.");
                return true;
            }
        }
        return false;
    }

    /** Calls every hunt off and forgets the rests. */
    void stop() {
        this.hunts.values().forEach(this::release);
        this.hunts.clear();
        this.restUntil.clear();
        this.lastHunters.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /** One available hunter and the qualifying wild animal in that resident's own current scene. */
    private record HuntTarget(VillagerResidentView hunter, VisibleEntityFact prey) { }

    /** Current hunt and its last observed wild herd. A past feeding priority keeps only the hunter and its expiry. */
    private record Hunt(ActorId hunter, UUID animal, String who, String kind, long startedTick, Set<UUID> observedHerd) {
        private Hunt {
            observedHerd = Set.copyOf(observedHerd);
        }
    }
}
