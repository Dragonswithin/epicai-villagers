package ai.epic.villagers.runtime;

import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerWish;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Coordinates the ready pen turn separately from food-first repair and stocking decisions.
 * Owns what a village builds and keeps up: its recorded plan ({@link VillagerVillagePlans}), the
 * repairs of what the plan misses and of the ground explosions emptied ({@link VillagerRepairs},
 * {@link VillagerGroundDamage}), its wall plan ({@link VillagerWallPlans}),
 * the wall and light posts its builders put up ({@link VillagerWallBuilding}, {@link VillagerLightPosts}).
 * It routes witnessed mob damage to those owners ({@link #damageFromMob}, {@link #doorBroken}, {@link #builtDamage}).
 *
 * <p>{@link VillagerRuntimeHost} composes it, ticks its planning owners with the capture
 * ({@link #plan}) and its builders with who drives whom ({@link #build}), merges its builders' needs
 * into the wishlists ({@link #wishes}), treats its builders as driven ({@link #activeActorIds}) and
 * ends a builder's jobs when another owner takes it ({@link #preempt}). Repairs come before the wall,
 * which sees every repair's builder as busy, and a repair may take its builder from routine work
 * the host names ({@link VillagerInterruptibleWork}). A wall builder between two steps
 * ({@link VillagerWallBuilding#sessionActorIds}) counts as driven for every owner but repairs, which still
 * take it. The wall is told which blocks its village's plan records ({@link VillagerVillagePlans#records}), so
 * it leaves a house's logs, and says its progress once a day ({@link VillagerWallDays}); the host supplies the
 * villages' names ({@link #wallLabels}) and chest stock ({@link #wallStock}) and keeps a builder's wall blocks out
 * of its own chest ({@link #wallReserved}). The host may prepare changed repair orders
 * through {@link #groundPreparations()} between checks. It tells the repairs which ground carries a pen, a
 * wall column or a house door ({@link VillagerGroundSupports}), read from its own plans, and passes on the
 * smelting owner's read of its orders ({@link #smelterOrders}). Server-thread only.</p>
 */
public final class VillagerConstruction {
    private final VillagerVillagePlans plans;
    private final VillagerRepairs repairs;
    private final VillagerGroundDamage ground;
    private final VillagerWallPlans walls;
    private final VillagerLightPosts lightPosts;
    private final VillagerWallBuilding wallBuilding;
    private final VillagerWallDays wallDays;
    private VillagerAnimalPenPlans animalPens;
    private VillagerAnimalPenBuilding penBuilding;
    private VillagerPenStocking penStocking;
    private boolean pensEnabled;

    /**
     * Creates the owners.
     *
     * @param api Core's API
     * @param walks navigation ends learned from Core events
     * @param outcomes world-action and transfer ends learned from Core events
     * @param database the plugin's database, for the plan and wall stores
     * @param release ends a builder's patrol or feature visit before a step walks it
     * @param logger plugin logger
     */
    public VillagerConstruction(
        final EpicAiCoreApi api,
        final VillagerNavigationOutcomes walks,
        final VillagerWorkOutcomes outcomes,
        final ai.epic.villagers.storage.VillagerDatabase database,
        final Consumer<ActorId> release,
        final Logger logger
    ) {
        Objects.requireNonNull(api, "api");
        this.plans = new VillagerVillagePlans(
            new ai.epic.villagers.plan.VillagerVillagePlanStore(database),
            new ai.epic.villagers.plan.VillagerPlanDamageStore(database),
            VillagerVillagePlans.paperStructures(), VillagerVillagePlans.paperCells(),
            ai.epic.villagers.population.VillagerPlayerBedClaims.paper()::claimed, logger
        );
        this.ground = new VillagerGroundDamage(
            new ai.epic.villagers.plan.VillagerGroundDamageStore(database), this.plans::records, logger);
        this.repairs = new VillagerRepairs(
            api.worldActions(), api.inventory(), api.capabilities(), outcomes, this.plans, VillagerVillagePlans.paperCells(),
            release, java.time.Instant::now, logger, this.ground
        );
        this.walls = new VillagerWallPlans(
            new ai.epic.villagers.wall.VillagerWallPlanStore(database),
            api.survey(),
            village -> village.world().getBiome(
                village.center().getBlockX(), village.center().getBlockY(), village.center().getBlockZ()
            ).getKey().toString(),
            logger
        );
        // The wall goes around every recorded piece of the village, with room to spare.
        this.walls.footprints(village -> this.plans.plan(village).map(plan -> plan.pieces().stream()
            .map(piece -> new int[] {piece.minX(), piece.minZ(), piece.maxX(), piece.maxZ()}).toList()).orElse(List.of()));
        this.lightPosts = new VillagerLightPosts(api.survey(), this.walls::plan, logger);
        this.wallBuilding = new VillagerWallBuilding(
            api.navigation(), walks, api.worldActions(), api.inventory(), api.capabilities(), outcomes,
            this.walls::plan, this.lightPosts::cells, VillagerWallBuilding.paper(), release, java.time.Instant::now, logger
        );
        // Blasted ground that carries a pen, a wall column or a house door is mended before open ground; the pens
        // count while the livestock switch has them worked.
        this.repairs.groundSupports(new VillagerGroundSupports(this.plans::plan, this.walls::plan,
            village -> this.pensEnabled && this.animalPens != null ? this.animalPens.plans(village) : List.of())::of);
        this.wallBuilding.recordedBlocks(this.plans::records);
        this.wallDays = new VillagerWallDays(logger);
        this.wallBuilding.days(this.wallDays);
    }

    /** @param labels a village's name beside its key, for the wall's daily line ({@link VillagerWallDays#labels}) */
    void wallLabels(final java.util.function.Function<String, String> labels) {
        this.wallDays.labels(labels);
    }

    /** @param chests what a village's storage chests hold, by item ({@link VillagerWallBuilding#villageStock}) */
    void wallStock(final java.util.function.Function<String, Map<ai.epic.core.api.inventory.ItemKey, Integer>> chests) {
        this.wallBuilding.villageStock(chests);
    }

    /** @return the wall blocks a resident keeps in its pockets as its village's builder ({@link VillagerWallBuilding#reserved}) */
    Set<ai.epic.core.api.inventory.ItemKey> wallReserved(final ActorId actorId) {
        return this.wallBuilding.reserved(actorId);
    }

    boolean repairInterest(java.util.UUID world, int x, int y, int z) {
        return this.repairs.repairInterest(world, x, y, z) || this.ground.repairInterest(world, x, y, z)
            || this.plans.repairInterest(world, x, y, z);
    }

    /** Revokes area repair authority and in-flight requests for the player's actual edited coordinate. */
    void playerEdited(java.util.UUID world, int x, int y, int z) {
        this.plans.playerEdited(world, x, y, z);
        this.ground.playerEdited(world, x, y, z);
        this.repairs.playerEdited(world, x, y, z);
    }

    /** Routes witnessed creeper or Enderman damage to both post-event checks on the server thread. */
    void damageFromMob(String villageKey, java.util.List<VillagerVillagePlans.Missing> removed) {
        this.plans.damage(villageKey, removed);
        this.repairs.damageFromMob(villageKey);
    }

    /** Routes a door a zombie broke down to the plan's claim for both its halves, and wakes the village's repairs. */
    void doorBroken(String villageKey, VillagerVillagePlans.Missing half) {
        this.plans.doorBroken(villageKey, half);
        this.repairs.damageFromMob(villageKey);
    }

    private java.util.function.BiConsumer<VillagerResidentCapture.Village, List<VillagerVillagePlans.Missing>> plotFrames =
        (village, removed) -> { };

    /** @param frames the farm plots' owner, which frames a built plot again ({@link VillagerFarmBuilding#framesDamaged}) */
    void plotFrames(final java.util.function.BiConsumer<VillagerResidentCapture.Village, List<VillagerVillagePlans.Missing>> frames) {
        this.plotFrames = Objects.requireNonNull(frames, "frames");
    }

    /**
     * Hands the blocks a creeper blast or an Enderman removed in a village's world to the owners of what its residents
     * built, each of which knows its own cells and puts them back by its ordinary work: the wall and its light posts
     * ({@link VillagerWallBuilding#damaged}) and the farm plots' frames. A pen needs no word: its owner reads its whole
     * fence line at every check, marks a pen with a missing piece unbuilt and has a farmer set it again
     * ({@link VillagerAnimalPenBuilding}).
     */
    void builtDamage(final VillagerResidentCapture.Village village, final List<VillagerVillagePlans.Missing> removed) {
        this.wallBuilding.damaged(village.key(), removed);
        this.plotFrames.accept(village, removed);
    }

    /**
     * Advances the planning owners: the village plans, wall plans and light post reads.
     *
     * @param currentTick server tick
     * @param capture the latest capture
     */
    public void plan(final long currentTick, final VillagerResidentCapture capture) {
        this.walls.tick(currentTick, capture);
        this.lightPosts.tick(currentTick, capture);
        this.plans.tick(currentTick, capture);
        if (this.pensEnabled) { this.animalPens.tick(currentTick,capture); }
    }

    /** Composition only: the existing livestock switch gates the existing farmer-pen order. */
    void animalPens(final boolean enabled, final VillagerAnimalPenPlans plans, final VillagerAnimalPenBuilding building) {
        this.pensEnabled=enabled; this.animalPens=Objects.requireNonNull(plans,"plans"); this.penBuilding=Objects.requireNonNull(building,"building");
    }

    void penStocking(final VillagerPenStocking stocking) {
        this.penStocking=Objects.requireNonNull(stocking,"stocking");
        this.penBuilding.stocking(stocking::reservedPlans);
    }

    /** Only actual closed, settled, owned pens may provide breeding pairs to crop farmers. */
    List<VillagerAnimalPenStore.Plan> breedingPens(final VillagerResidentView view) {
        if(!this.pensEnabled || this.animalPens==null || !this.animalPens.readable() || this.penBuilding==null) { return List.of(); }
        return this.animalPens.plans(view.villageKey()).stream().filter(plan->plan.built() && plan.work().isEmpty()
            && plan.world().equals(view.world().getUID()) && Math.abs(plan.site().feetY()-view.villageCenter().getY())<=ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB)
            .filter(plan->this.penBuilding.closedEnclosure(plan,view.world()))
            .limit(ai.epic.villagers.role.VillagerLivestockKind.values().length).toList(); // one pen per kept kind, mounts included
    }

    List<int[]> penBoxes(final String village) { return this.animalPens==null ? List.of() : this.animalPens.boxes(village); }
    boolean replantRecordsReadable(){return this.walls.recordsReadable()&&this.plans.recordsReadable()
        &&(this.animalPens==null||this.animalPens.readable());}
    java.util.Optional<ai.epic.villagers.wall.VillagerWallPlan> observedWallBoundary(String village){return this.wallBuilding.observedBuiltBoundary(village);}

    java.util.function.BiPredicate<Integer,Integer> penReservedColumns(final String village) {
        final var boxes=this.penBoxes(village);
        return (x,z)->boxes.stream().anyMatch(box->x>=box[0] && x<=box[2] && z>=box[1] && z<=box[3]);
    }

    /** Bounded server-thread metadata and loaded enclosure reads. No planning, chunk loads or work calls. */
    List<String> penReport(final String village, final org.bukkit.World world) {
        final var lines=new ArrayList<>(VillagerAnimalPenReport.lines(this.pensEnabled,this.animalPens,this.penBuilding,village));
        if (this.penStocking!=null && this.animalPens!=null) {
            final var plans=this.animalPens.plans(village).stream().limit(4).toList();
            for (int index=0;index<plans.size();index++) {
                String wait=this.penStocking.lastWait(plans.get(index).id());
                if (wait.length()>96) { wait=wait.substring(0,96); }
                final var plan=plans.get(index);
                final var enclosure=world.getUID().equals(plan.world()) ? this.penBuilding.enclosure(plan,world)
                    : VillagerAnimalPenBuilding.Enclosure.UNAVAILABLE;
                lines.set(index+1,lines.get(index+1)+" enclosure_now="+enclosure.name().toLowerCase(java.util.Locale.ROOT)
                    +" stocking="+wait);
            }
        }
        return List.copyOf(lines);
    }

    /**
     * Advances the builders: repairs first, then the wall, each seeing who other owners drive.
     *
     * @param currentTick server tick
     * @param duty the alert's overlay of the capture
     * @param alarmed villages whose alarm is up
     * @param holders residents other owners drive, by owner; the builders are added to it
     * @param repairWork residents held only by work a repair may take them from, and how it is ended
     */
    public void build(
        final long currentTick,
        final VillagerResidentCapture duty,
        final Set<String> alarmed,
        final Map<String, Set<ActorId>> holders,
        final VillagerInterruptibleWork repairWork
    ) {
        if (this.penBuilding!=null) { holders.put("animal pen",this.penBuilding.activeActorIds()); }
        if (this.penStocking!=null) { holders.put("animal stocking",this.penStocking.activeActorIds()); }
        holders.put("wall", this.wallBuilding.activeActorIds());
        this.repairs.tick(currentTick, duty, alarmed, holders, repairWork);
        holders.put("repair", this.repairs.activeActorIds());
        final Set<ActorId> busy = new java.util.HashSet<>();
        holders.values().forEach(busy::addAll);
        this.wallBuilding.tick(currentTick, duty, alarmed, busy);
        // After its own turn the wall's builder between two steps is held from the owners that follow; before it, as
        // above, only a running step is named, so a repair still takes that builder and the wall sees who has it.
        final Set<ActorId> atTheWall = new java.util.HashSet<>(this.wallBuilding.activeActorIds());
        atTheWall.addAll(this.wallBuilding.sessionActorIds());
        holders.put("wall", atTheWall);
        if (this.penBuilding!=null) {
            final Set<ActorId> otherOwners=new java.util.HashSet<>();
            holders.entrySet().stream().filter(entry->!entry.getKey().equals("animal pen")).forEach(entry->otherOwners.addAll(entry.getValue()));
            otherOwners.addAll(this.penFoodFirst.get());
            this.penBuilding.tick(currentTick,duty,this.pensEnabled,alarmed,otherOwners,
                holders.getOrDefault("the edge of starving",Set.of()));
            holders.put("animal pen",this.penBuilding.activeActorIds());
        }
        if (this.penStocking!=null) {
            final Set<ActorId> others=new java.util.HashSet<>();
            holders.entrySet().stream().filter(entry->!entry.getKey().equals("animal stocking")).forEach(entry->others.addAll(entry.getValue()));
            final Set<ActorId> protectedFood = new java.util.HashSet<>(this.penFoodFirst.get());
            protectedFood.addAll(holders.getOrDefault("the edge of starving", Set.of()));
            this.penStocking.tick(currentTick,duty,this.pensEnabled,alarmed,others,protectedFood);
            holders.put("animal stocking",this.penStocking.activeActorIds());
        }
    }

    /**
     * Reports a resident's needs for the blocks of its repair or wall.
     *
     * @param actorId a resident
     * @return its builder's needs
     */
    public List<VillagerWish> wishes(final ActorId actorId) {
        final List<VillagerWish> wishes = new ArrayList<>(this.repairs.wishes(actorId));
        wishes.addAll(this.wallBuilding.wishes(actorId));
        wishes.addAll(this.penMaterialWishes(actorId));
        if (this.penStocking!=null) { wishes.addAll(this.penStocking.wishes(actorId)); }
        return wishes;
    }

    /** Reads only the current pen placement bill, excluding wall, repair and stocking wishes. */
    List<VillagerWish> penMaterialWishes(ActorId actorId) {
        return this.penBuilding == null ? List.of() : this.penBuilding.wishes(actorId);
    }

    /** @return builders whose step runs in Core, and wall builders between two steps ({@link VillagerWallBuilding#sessionActorIds}) */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new java.util.HashSet<>(this.repairs.activeActorIds());
        active.addAll(this.wallBuilding.activeActorIds());
        active.addAll(this.wallBuilding.sessionActorIds());
        if (this.penBuilding!=null) { active.addAll(this.penBuilding.activeActorIds()); }
        if (this.penStocking!=null) { active.addAll(this.penStocking.activeActorIds()); }
        return Set.copyOf(active);
    }

    /**
     * Ends a builder's repair and wall job because another owner, such as a conversation hold, now
     * has it ({@link VillagerRepairs#preempt}, {@link VillagerWallBuilding#preempt}); their running
     * steps are cancelled and the work is taken up again later.
     *
     * @param actorId the builder
     * @param currentTick server tick
     * @return true when either job was ended
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final boolean repair = this.repairs.preempt(actorId, currentTick);
        final boolean wall = this.wallBuilding.preempt(actorId, currentTick);
        final boolean pen=this.penBuilding!=null && this.penBuilding.activeActorIds().contains(actorId);
        if (this.penBuilding!=null) { this.penBuilding.preempt(actorId,currentTick); }
        final boolean stocking=this.penStocking!=null && this.penStocking.activeActorIds().contains(actorId);
        if (this.penStocking!=null) { this.penStocking.preempt(actorId); }
        return repair || wall || pen || stocking;
    }

    /** Forgets every job and plan in memory; steps already submitted finish in Core. */
    public void stop() {
        this.walls.stop();
        this.wallBuilding.stop();
        this.lightPosts.stop();
        this.plans.stop();
        this.repairs.stop();
        if (this.penBuilding!=null) { this.penBuilding.stop(); }
        if (this.penStocking!=null) { this.penStocking.stop(); }
    }

    /** Gives the host lifecycle control of pure ground order preparation between repair checks. */
    VillagerGroundPreparations groundPreparations() {
        return this.repairs.groundPreparations();
    }

    /** Ground-repair cargo to retain when the same resident also has digging work. */
    int reservedGround(final ActorId actor, final ai.epic.core.api.inventory.ItemKey item) {
        return this.repairs.reservedGround(actor, item);
    }

    /** @return the cells explosions emptied inside villages, which the repairs mend */
    public VillagerGroundDamage groundDamage() {
        return this.ground;
    }

    /**
     * Describes every village's plan and the ground it has to mend, for a command.
     *
     * @return the plans' lines, then one line for each village with ground cells to mend
     */
    public List<String> planSummary() {
        final List<String> lines = new ArrayList<>(this.plans.summary());
        this.ground.villages().stream().sorted().forEach(village -> {
            final int[] status = this.repairs.groundStatus(village);
            lines.add(village + ": " + status[0] + " ground cells to mend, " + status[1] + " mendable now");
        });
        return lines;
    }

    /**
     * Tells repairs what the residents' doors still need, so mending the ground leaves it in the chests.
     *
     * @param reserve the villages' missing door blocks and chest stock
     */
    /** @return the repairs, for what their cells wait on */
    public VillagerRepairs repairs() {
        return this.repairs;
    }

    public void doorReserve(final VillagerRepairs.DoorReserve reserve) {
        this.repairs.doorReserve(reserve);
    }

    /**
     * Tells repairs which needs a smelter has taken an order for, so a builder's need for stone stands while it is made.
     *
     * @param orders the smelting owner's read of its orders
     */
    void smelterOrders(final VillagerRepairs.SmelterOrders orders) {
        this.repairs.smelterOrders(orders);
    }

    private java.util.function.Supplier<Set<ActorId>> penFoodFirst = Set::of;

    /** Protects urgent food work while a ready pen competes for ordinary farm turns. */
    void penFoodFirst(java.util.function.Supplier<Set<ActorId>> protectedFarmers) {
        this.penFoodFirst = Objects.requireNonNull(protectedFarmers, "protectedFarmers");
    }

    /** Active, animal-backed pen demand can request ordinary string gathering. */
    boolean penAwaitsLead(String village) {
        return this.pensEnabled && this.penStocking != null && this.penStocking.awaitsLead(village);
    }

    Set<ActorId> penFarmTurn() {
        final Set<ActorId> turn = new java.util.HashSet<>();
        if (this.penBuilding != null) turn.addAll(this.penBuilding.nextFarmTurn());
        if (this.penStocking != null) turn.addAll(this.penStocking.nextFarmTurn());
        return Set.copyOf(turn);
    }

    /** @param farmersFirst the farmers whose food work ranks ahead of repairs ({@link VillagerRepairs#farmersFirst}) */
    public void farmersFirst(final java.util.function.Supplier<Set<ActorId>> farmersFirst) {
        this.repairs.farmersFirst(farmersFirst);
    }

    /** @return each village's recorded plan */
    public VillagerVillagePlans villagePlans() {
        return this.plans;
    }

    /** @param cells the cells the village builds and breaks, shared with the barricades ({@link VillagerCellChurn}) */
    void churn(final VillagerCellChurn cells) {
        this.repairs.churn(cells);
    }

    /** @return the villages' wall plans */
    public VillagerWallPlans walls() {
        return this.walls;
    }
}
