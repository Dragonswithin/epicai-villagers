package ai.epic.villagers.runtime;

import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.actor.ActorId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.bukkit.Bukkit;

/**
 * The operator's levers and reports of the running village behaviours ({@code /epicaivillagers plan}, whose report is
 * {@link VillagerPlanReport}, {@code meet}, {@code trade}, {@code trader}, {@code guards}, {@code barricades}, {@code melee}),
 * taken out of {@link VillagerRuntimeHost}, which composes the owners and runs the ordered pass.
 *
 * <p>Each lever finds the village or residents an operator means in the host's latest capture and passes the call
 * to the owner whose work it is, with the sets that owner needs (alarmed villages, residents in a reflex, residents
 * busy elsewhere); each report reads owners and the capture. Nothing is decided here that the
 * owners do not decide. What only the host knows, its captures, who is busy and how its passes ran, is read through
 * {@link Host} at the time of each call. Server-thread only; it reads the server tick from Bukkit.</p>
 */
public final class VillagerOperatorLevers {
    /** What the levers read of the host at each call. */
    interface Host {
        /** @return the latest resident capture */
        VillagerResidentCapture capture();

        /** @return the latest capture with duty decided */
        VillagerResidentCapture dutyCapture();

        /** @return residents an encounter must leave alone, each with what drives it */
        Map<ActorId, String> busyForEncounters();

        /** @return residents a trade must leave alone */
        Set<ActorId> busyForTrades();

        /** @return residents a farm, forest, herd or quarry session drives */
        Set<ActorId> working();

        /** @return residents each owner drove at the last pass, by owner */
        Map<String, Set<ActorId>> lastHolders();

        /** @return the tick the last pass began, {@code Long.MIN_VALUE} for never */
        long lastPassBegan();

        /** @return the tick a pass last ran through */
        long lastPassEnded();

        /** @return the tick a pass last rested or was parked */
        long lastPassIdle();

        /** @return passes that failed since the start */
        long passesFailed();
    }

    private final Host host;
    private final VillagerTravellingTraders traders;
    private final VillagerReflexEpisodes episodes;
    private final VillagerGuardPatrolCoordinator guards;
    private final VillagerResidentReconciler reconciler;
    private final VillagerResidentEncounters encounters;
    private final VillagerVillageAlert alert;
    private final VillagerNeighbourTrades neighbourTrades;
    private final VillagerDoorBarricade doorBarricade;
    private final VillagerGuardPosts guardPosts;
    private final VillagerRallyPoints rally;
    private final EpicAiCoreApi api;
    private final VillagerPlanReport plan;

    /**
     * Creates the levers over the host's owners.
     *
     * @param host the host's captures, busy sets and pass counts
     * @param traders the travelling traders
     * @param episodes residents inside a Core reflex
     * @param guards the patrols
     * @param reconciler residents' Core settings
     * @param encounters the encounters
     * @param alert the villages' alarms
     * @param neighbourTrades the neighbour trades
     * @param doorBarricade the door barricades
     * @param guardPosts the guards' raid posts
     * @param rally the gather stances
     * @param api Core, for stocking a staged trade
     * @param plan the report of how the villages run and what each has to do
     */
    VillagerOperatorLevers(
        final Host host,
        final VillagerTravellingTraders traders,
        final VillagerReflexEpisodes episodes,
        final VillagerGuardPatrolCoordinator guards,
        final VillagerResidentReconciler reconciler,
        final VillagerResidentEncounters encounters,
        final VillagerVillageAlert alert,
        final VillagerNeighbourTrades neighbourTrades,
        final VillagerDoorBarricade doorBarricade,
        final VillagerGuardPosts guardPosts,
        final VillagerRallyPoints rally,
        final EpicAiCoreApi api,
        final VillagerPlanReport plan
    ) {
        this.host = Objects.requireNonNull(host, "host");
        this.traders = Objects.requireNonNull(traders, "traders");
        this.episodes = Objects.requireNonNull(episodes, "episodes");
        this.guards = Objects.requireNonNull(guards, "guards");
        this.reconciler = Objects.requireNonNull(reconciler, "reconciler");
        this.encounters = Objects.requireNonNull(encounters, "encounters");
        this.alert = Objects.requireNonNull(alert, "alert");
        this.neighbourTrades = Objects.requireNonNull(neighbourTrades, "neighbourTrades");
        this.doorBarricade = Objects.requireNonNull(doorBarricade, "doorBarricade");
        this.guardPosts = Objects.requireNonNull(guardPosts, "guardPosts");
        this.rally = Objects.requireNonNull(rally, "rally");
        this.api = Objects.requireNonNull(api, "api");
        this.plan = Objects.requireNonNull(plan, "plan");
    }

    /**
     * Sends a village's trader at once, says where it would go, or lists the trips under way ({@code /epicaivillagers trader}).
     *
     * @param at where the operator stands
     * @param village the village to send from, by key; empty for the one nearest the operator
     * @param standIn a resident to send though it is no merchant or trader; empty for the village's own trader
     * @param send false only lists the trips
     * @param plan true says where the village's trader would go and what for, sending nobody
     * @return the lines to show
     */
    public java.util.List<String> trader(
        final org.bukkit.Location at, final java.util.Optional<String> village, final java.util.Optional<String> standIn, final boolean send,
        final boolean plan
    ) {
        if (!send && !plan) {
            return this.traders.lines();
        }
        final java.util.Optional<String> key = village.or(() -> this.host.dutyCapture().villages().values().stream()
            .filter(found -> found.world().equals(at.getWorld()))
            .min(java.util.Comparator.comparingDouble(found -> found.center().distanceSquared(at)))
            .map(VillagerResidentCapture.Village::key));
        if (key.isEmpty() || !this.host.dutyCapture().villages().containsKey(key.orElseThrow())) {
            return java.util.List.of("No trader sent: " + (key.isEmpty() ? "no village is observed in this world now"
                : "no observed village has the key " + key.orElseThrow()) + ".");
        }
        if (plan) {
            return java.util.List.of(this.traders.prospect(key.orElseThrow(), this.host.dutyCapture()));
        }
        return java.util.List.of(this.traders.send(key.orElseThrow(), standIn, Bukkit.getCurrentTick(), this.host.dutyCapture(),
            this.episodes.actorIds(), this.host.busyForEncounters().keySet()));
    }

    /** @return how the villages run and what each has to do, for {@code /epicaivillagers plan} ({@link VillagerPlanReport#lines}) */
    public List<String> planSummary() {
        return this.plan.lines();
    }

    /**
     * Limits a resident to swords for a test, or gives its weapons back.
     *
     * @param actorPrefix the start of the resident's actor id
     * @param on true for swords only
     * @return the resident's name, empty when no resident's actor id starts so
     */
    public java.util.Optional<String> meleeOnly(final String actorPrefix, final boolean on) {
        return this.host.capture().residents().stream().filter(view -> view.actorId().toString().startsWith(actorPrefix)).findFirst()
            .map(view -> {
                this.reconciler.meleeOnly(view.actorId(), on);
                return view.resident().identityName();
            });
    }

    /**
     * Starts an encounter at once between two residents an operator named ({@code /epicaivillagers meet}).
     *
     * @param first a resident's name or actor id prefix
     * @param second another resident's name or actor id prefix
     * @return what happened, for the operator
     */
    public String meet(final String first, final String second) {
        final List<VillagerResidentView> firsts = this.named(first);
        final List<VillagerResidentView> seconds = this.named(second);
        for (Map.Entry<String, List<VillagerResidentView>> named : List.of(Map.entry(first, firsts), Map.entry(second, seconds))) {
            if (named.getValue().size() != 1) {
                return named.getValue().isEmpty() ? "No live resident is named " + named.getKey() + "."
                    : "Several residents are named " + named.getKey() + "; use an actor id prefix.";
            }
        }
        final ai.epic.core.api.ApiResult<ai.epic.villagers.api.VillagerEncounter> met = this.encounters.meet(
            firsts.getFirst(), seconds.getFirst(), Bukkit.getCurrentTick(), this.alert.alarmedVillages(), this.episodes.actorIds(),
            this.host.busyForEncounters());
        return met.value().map(encounter -> VillagerResidentEncounters.described(encounter, this.host.capture()))
            .orElseGet(() -> "No encounter: " + met.code() + ". " + met.message());
    }

    /**
     * Starts an encounter between the two free residents nearest an operator
     * ({@code /epicaivillagers meet near [within <seconds>]}), now or within {@code waitTicks}.
     *
     * @param operator where the operator stands now, empty once it has gone
     * @param waitTicks how long to keep looking
     * @param reply hears the one answer
     */
    public void meetNear(final java.util.function.Supplier<java.util.Optional<org.bukkit.Location>> operator, final long waitTicks,
        final java.util.function.Consumer<String> reply) {
        this.encounters.meetNear(operator, waitTicks, reply, Bukkit.getCurrentTick(), this.host.capture(), this.alert.alarmedVillages(),
            this.episodes.actorIds(), this.host.busyForEncounters());
    }

    /**
     * Sets up one trade between two free residents near an operator ({@code /epicaivillagers trade near}).
     *
     * @param at where the operator stands
     * @return what was set up, or why nothing was
     */
    public String tradeNear(final org.bukkit.Location at) {
        return this.neighbourTrades.tradeNear(at, Bukkit.getCurrentTick(), this.host.dutyCapture(), this.alert.alarmedVillages(),
            this.episodes.actorIds(), this.host.busyForTrades(), this.host.busyForEncounters());
    }

    /**
     * Says what the look for barricades left standing reads in the village an operator stands in
     * ({@code /epicaivillagers barricades [x y z]}).
     *
     * @param at where the operator stands
     * @param cell a cell to read as well, or null
     * @return the lines to show
     */
    public java.util.List<String> barricades(final org.bukkit.Location at, final int[] cell) {
        return this.host.dutyCapture().villages().values().stream()
            .filter(village -> village.world().equals(at.getWorld()))
            .min(java.util.Comparator.comparingDouble(village -> village.center().distanceSquared(at)))
            .map(village -> this.doorBarricade.describe(village, this.host.dutyCapture(), this.alert.alarmedVillages(), cell))
            .orElse(java.util.List.of("No village is observed in this world now."));
    }

    /**
     * Says where the guards of the village an operator stands in are and may be sent
     * ({@code /epicaivillagers guards [x y z]}), reading only: each guard with its post, gather stance
     * and bed, the patrol's candidate points and the raid's stances, each with what stands at it.
     *
     * @param at where the operator stands
     * @param point a point to measure every goal against, or null
     * @return the lines to show
     */
    public java.util.List<String> guards(final org.bukkit.Location at, final int[] point) {
        final VillagerResidentCapture.Village village = this.host.dutyCapture().villages().values().stream()
            .filter(found -> found.world().equals(at.getWorld()))
            .min(java.util.Comparator.comparingDouble(found -> found.center().distanceSquared(at))).orElse(null);
        if (village == null) {
            return java.util.List.of("No village is observed in this world now.");
        }
        final org.bukkit.World world = village.world();
        final java.util.List<VillagerGuardGoals.Goal> goals = new java.util.ArrayList<>();
        final java.util.List<String> lines = new java.util.ArrayList<>();
        final java.util.List<VillagerResidentView> guards = this.host.dutyCapture().residents().stream()
            .filter(view -> view.villageKey().equals(village.key())
                && ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isGuardRole(view.professionId()))
            .toList();
        for (VillagerResidentView guard : guards) {
            final String name = guard.resident().identityName();
            final java.util.Optional<ai.epic.core.api.WorldPosition> post = this.guardPosts.cell(guard.actorId());
            final java.util.Optional<ai.epic.core.api.WorldPosition> stance = this.rally.stance(guard.actorId());
            lines.add(" guard " + name + " (" + guard.resident().scheduleKind().name().toLowerCase(java.util.Locale.ROOT) + ", "
                + guard.phase().name().toLowerCase(java.util.Locale.ROOT) + (guard.onDuty() ? ", on duty" : ", off duty")
                + (this.guards.activeActorIds().contains(guard.actorId()) ? ", patrolling" : "") + ") at "
                + (guard.position() == null ? "no position" : guard.position().getBlockX() + "," + guard.position().getBlockY() + ","
                    + guard.position().getBlockZ())
                + "; raid post " + post.map(cell -> block(cell.x()) + "," + block(cell.y()) + "," + block(cell.z())).orElse("none")
                + "; gather stance " + stance.map(cell -> block(cell.x()) + "," + block(cell.y()) + "," + block(cell.z())).orElse("none"));
            post.ifPresent(cell -> goals.add(goal(world, name + "'s raid post", block(cell.x()), block(cell.y()), block(cell.z()))));
            stance.ifPresent(cell -> goals.add(goal(world, name + "'s gather stance", block(cell.x()), block(cell.y()), block(cell.z()))));
            goals.add(goal(world, name + "'s bed", guard.resident().owner().bedX(), guard.resident().owner().bedY(),
                guard.resident().owner().bedZ()));
        }
        this.guards.goals(village).forEach(found -> goals.add(goal(world, found.getKey(), found.getValue().getBlockX(),
            found.getValue().getBlockY(), found.getValue().getBlockZ())));
        this.guardPosts.raidStances(village.key()).forEach(found -> goals.add(goal(world, found.getKey(), block(found.getValue().x()),
            block(found.getValue().y()), block(found.getValue().z()))));
        final VillagerDefendedArea area = village.defendedArea();
        lines.addFirst("Village " + village.key() + ": " + guards.size() + " guards, " + goals.size() + " goals, "
            + VillagerGuardGoals.doubtful(goals) + " not on dry ground; alarm " + (this.alert.alarmedVillages().contains(village.key()) ? "up" : "down")
            + "; defended area centre " + area.center().getBlockX() + "," + area.center().getBlockY() + "," + area.center().getBlockZ()
            + " radius " + (int) Math.round(area.radiusBlocks()) + ".");
        lines.addAll(VillagerGuardGoals.lines(goals, point));
        lines.add(" A guard answering a call or a threat walks to the threat itself, anywhere in the defended area; those goals are not listed.");
        return lines;
    }

    /** What stands at and under a goal's feet, read in loaded chunks only. */
    private static VillagerGuardGoals.Goal goal(final org.bukkit.World world, final String kind, final int x, final int y, final int z) {
        final String ground;
        if (!world.isChunkLoaded(x >> 4, z >> 4)) {
            ground = "unloaded";
        } else {
            final org.bukkit.Material feet = world.getBlockAt(x, y, z).getType();
            final org.bukkit.Material below = world.getBlockAt(x, y - 1, z).getType();
            ground = feet == org.bukkit.Material.WATER ? "water at the feet" : below == org.bukkit.Material.WATER ? "water below"
                : feet.isSolid() && !kind.endsWith("bed") ? "blocked" : !below.isSolid() && !kind.endsWith("bed") ? "no floor" : "ok";
        }
        return new VillagerGuardGoals.Goal(kind, x, y, z, ground);
    }

    private static int block(final double coordinate) {
        return (int) Math.floor(coordinate);
    }

    /**
     * Gives two free residents near an operator what a trade needs ({@code /epicaivillagers trade stage}):
     * Core tops up what each carries, its equipment kept as it is.
     *
     * @param at where the operator stands
     * @return what was given to whom, or why nothing was
     */
    public String tradeStage(final org.bukkit.Location at) {
        return this.tradeStage(at, false);
    }

    /**
     * As {@link #tradeStage(org.bukkit.Location)}; with {@code buyerOnly} only a buyer is given bread
     * ({@code /epicaivillagers trade buyer}), for a sale by a seller already there.
     *
     * @param at where the operator stands
     * @param buyerOnly whether to stock no seller
     * @return what was given to whom, or why nothing was
     */
    public String tradeStage(final org.bukkit.Location at, final boolean buyerOnly) {
        return this.neighbourTrades.tradeStage(at, this.host.dutyCapture(), this.alert.alarmedVillages(), this.episodes.actorIds(),
            this.host.busyForTrades(), (actorId, item, amount) -> {
                final var snapshot = this.api.inventory().snapshot(actorId);
                if (snapshot.value().isEmpty()) {
                    return java.util.Optional.of(snapshot.code());
                }
                final var given = this.api.mannequins().ensureLoadout(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY, actorId,
                    new ai.epic.core.api.inventory.Loadout(snapshot.value().orElseThrow().equipment(), java.util.List.of(
                        new ai.epic.core.api.inventory.ItemStackSnapshot(item, amount, 64, java.util.OptionalInt.empty(),
                            java.util.OptionalInt.empty(), false, java.util.Map.of(), true,
                            Optional.empty(), Optional.empty(), Map.of()))));
                return given.succeeded() ? java.util.Optional.empty() : java.util.Optional.of(given.code());
            }, buyerOnly);
    }

    /** Live residents whose name matches, ignoring case, or else whose actor id starts with {@code key}. */
    private List<VillagerResidentView> named(final String key) {
        final List<VillagerResidentView> byName = this.host.capture().residents().stream()
            .filter(view -> view.resident().identityName().equalsIgnoreCase(key)).toList();
        return byName.isEmpty()
            ? this.host.capture().residents().stream().filter(view -> view.actorId().toString().startsWith(key)).toList()
            : byName;
    }
}
