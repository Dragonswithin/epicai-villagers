package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionDrop;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.role.VillagerWorkTool;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerFarmWorkCoordinator} and {@link VillagerFarmSessionRunner} (and a
 * village without a crop farmer choosing one stand-in farmer): a
 * full harvest, original pickup from protected field edges, and replant session through Core's world actions (each with Core's
 * approach, so Villagers submits no walk of its own) and pickups, tilling trampled soil with a
 * hoe Core supplies, closed world-action gates, storing surplus harvest, a storage Core cannot
 * reach, cancelling in Core the request walking a farmer whose session ends (and keeping it
 * driven while Core is already committing it), waiting out
 * another walk at the start, leaving cells Core's approach cannot reach alone for a while, and
 * ending the farmer's feature visit before its session starts. The guard-only case feeds the
 * production stand-in selector into the coordinator and checks the harvest request for the selected actor.
 * The multi-crop case checks that each crop gets its own native pickup allowance. At the food cap a farmer tills and sows
 * and harvests nothing until the stock falls back; a named harvest helper keeps the job when a farmer comes free until it
 * has harvested, and a capped village names none; a bank whose protected approach failed is not offered again that day;
 * and an original the farmer could not take is offered again at its next harvest while Core's window for it is open.
 */
final class VillagerFarmWorkCoordinatorTest {
    private final List<ai.epic.core.api.actor.ActorId> claimed = new java.util.ArrayList<>();
    private static final ItemKey WHEAT = new ItemKey("minecraft:wheat");
    private static final ItemKey SEEDS = new ItemKey("minecraft:wheat_seeds");

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Set<UUID> occluded = new java.util.HashSet<>();
    /** How long every located item has lived, in ticks: a fresh drop unless a test ages it. */
    private int dropAge;
    /** Whether the village's chests are at their food cap. */
    private boolean capped;
    private final Map<VillagerFarmCell, VillagerFarmPlotSurvey.FieldState> field = new HashMap<>();
    private final VillagerFarmCell west = this.cell(0);
    private final VillagerFarmCell middle = this.cell(1);
    private final VillagerFarmCell east = this.cell(2);
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 4, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );

    @Test
    void physicalSleepBlocksHarvestEvenWithoutABedHold() {
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        farms.physicalState(this.core.state);
        this.core.state.poses.put(this.farmer.actorId(), ai.epic.core.api.state.ActorPose.SLEEPING);

        assertEquals(0, this.tick(farms, 1L).started());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(this.claimed.isEmpty());

        this.core.state.poses.remove(this.farmer.actorId());
        assertEquals(1, this.tick(farms, 2L).started());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
    }

    @Test
    void activeFarmerWaitsForBedHoldToClearBeforeHarvest() {
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        final var bedHeld = Set.of(this.farmer.actorId());

        final var sleeping = farms.tick(1L, VillagerResidentViews.capture(1L, this.farmer),
            bedHeld, Set.of(), true);
        assertEquals(0, sleeping.started());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(this.claimed.isEmpty());

        final var awake = this.tick(farms, 2L);
        assertEquals(1, awake.started());
        assertEquals(this.farmer.actorId(), this.core.worldActions.last().actorId());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
    }

    @Test
    void collectsBothNativeWheatStacksAndLeavesANearbyPlayersWheatAlone() {
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1L);
        final var origin = this.core.worldActions.last().requestId();
        final var first = this.drop(WHEAT, 2);
        final var second = new WorldActionDrop(UUID.randomUUID(), first.bodyId(), first.worldId(), WHEAT, 1);
        final UUID playersWheat = UUID.randomUUID();
        final Map<UUID, Integer> ground = new HashMap<>(Map.of(playersWheat, 17, first.entityId(), 2, second.entityId(), 1));
        this.core.inventory.droppedItems.add(WHEAT);
        this.harvested(this.west, List.of(first, second));
        long tick = 2;
        for (final var actual : List.of(first, second)) {
            this.tick(farms, tick++);
            final var pickup = this.core.inventory.pickups.getLast();
            assertEquals(origin, pickup.breakOrigin().orElseThrow());
            assertEquals(actual.entityId(), pickup.exactItemEntity().orElseThrow());
            assertEquals(actual.amount(), pickup.maximumAmount());
            final int collected = ground.remove(pickup.exactItemEntity().orElseThrow());
            this.core.inventory.completePickup(collected);
        }
        this.tick(farms, tick);
        assertEquals(2, this.core.inventory.pickups.size());
        assertEquals(3, this.core.inventory.count(this.farmer.actorId(), WHEAT.value()));
        assertEquals(Map.of(playersWheat, 17), ground);
    }

    @Test
    void collectsOriginalWheatFromLaterCropsAfterFourEarlierStacks() {
        this.openGates();
        this.core.inventory.droppedItems.add(WHEAT);
        for (var cell : List.of(this.west, this.middle, this.east)) {
            this.field.put(cell, ripe());
        }
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1L);
        long tick = 2L;
        for (int crop = 0; crop < 3; crop++) {
            final var harvest = this.core.worldActions.last();
            final var cell = List.of(this.west, this.middle, this.east).stream()
                .filter(candidate -> candidate.x() + 0.5D == harvest.target().x()).findFirst().orElseThrow();
            final var first = this.drop(WHEAT, 1);
            final var second = new WorldActionDrop(UUID.randomUUID(), first.bodyId(), first.worldId(), WHEAT, 1);
            this.harvested(cell, List.of(first, second));
            for (var drop : List.of(first, second)) {
                final int submitted = this.core.inventory.pickups.size();
                this.tick(farms, tick++);
                assertEquals(submitted + 1, this.core.inventory.pickups.size(), "pickup for crop " + (crop + 1));
                final var pickup = this.core.inventory.pickups.getLast();
                assertEquals(harvest.requestId(), pickup.breakOrigin().orElseThrow());
                assertEquals(drop.entityId(), pickup.exactItemEntity().orElseThrow());
                this.core.inventory.completePickup(1);
            }
            this.tick(farms, tick++);
        }
        assertEquals(6, this.core.inventory.count(this.farmer.actorId(), WHEAT.value()));
    }

    @Test
    void groundedOriginalOnAssignedFarmlandUsesOrdinaryPickupIfThereIsNoBank() {
        this.openGates();
        this.core.inventory.droppedItems.add(WHEAT);
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1L);
        final var harvest = this.core.worldActions.last();
        final var original = this.drop(WHEAT, 1);
        this.harvested(this.west, List.of(original));
        this.located(org.bukkit.entity.Item.class, original.entityId(), this.world.location(0.5, 63.9375, 0.5));

        this.tick(farms, 2L);

        assertTrue(this.core.inventory.pickupStances.isEmpty());
        final var request = this.core.inventory.pickups.getLast();
        assertEquals(harvest.requestId(), request.breakOrigin().orElseThrow());
        assertEquals(original.entityId(), request.exactItemEntity().orElseThrow());
    }

    @Test
    void directFieldPickupWaitsForTheOriginalWheatToLand() {
        this.openGates();
        this.core.inventory.droppedItems.add(WHEAT);
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1L);
        final var original = this.drop(WHEAT, 1);
        this.harvested(this.west, List.of(original));
        final var feet = this.farmer.position();
        this.world.set(feet.getBlockX(), feet.getBlockY() - 1, feet.getBlockZ(), Material.FARMLAND);
        this.located(org.bukkit.entity.Item.class, original.entityId(), this.world.location(0.5, 65.97, 0.5),
            new org.bukkit.util.Vector(0, 0.1, 0), false);

        this.tick(farms, 2L);
        assertTrue(this.core.inventory.pickups.isEmpty(), "do not plan toward bouncing wheat");
        assertEquals(Set.of(original.entityId()), farms.reservedHarvestDrops());

        this.located(org.bukkit.entity.Item.class, original.entityId(), this.world.location(0.5, 64, 0.5));
        this.tick(farms, 3L);
        assertEquals(original.entityId(), this.core.inventory.pickups.getLast().exactItemEntity().orElseThrow());
        assertEquals(Set.of(original.entityId()), farms.reservedHarvestDrops());
    }

    @Test
    void movingOriginalIsKeptWithoutSubmittalUntilItsFreshDryBankIsInReach() {
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        // This small test field supplies two dry banks. the test server recorded only the selected east bank.
        this.world.set(1, 63, 0, Material.GRASS_BLOCK);
        this.world.set(-1, 63, 0, Material.FARMLAND);
        this.world.set(-2, 63, 0, Material.GRASS_BLOCK);
        this.tick(farms, 1);
        final var origin = this.core.worldActions.last().requestId();
        final var fixture = this.drop(WHEAT, 1);
        final var original = new WorldActionDrop(UUID.fromString("fd0fbd9f-d405-45e1-a4d6-7c4ff296df98"),
            fixture.bodyId(), fixture.worldId(), WHEAT, 1);
        this.harvested(this.west, List.of(original));
        this.core.inventory.droppedItems.add(WHEAT);
        final var feet = this.world.location(553.4752887756201 - 555, 64, -984.5019886559415 + 987);
        this.located(org.bukkit.entity.LivingEntity.class, original.bodyId(), feet);
        final var item = this.world.location(555.0715264658626 - 555, 64.35612585945272, -986.7070243324808 + 987);
        this.located(org.bukkit.entity.Item.class, original.entityId(), item,
            new org.bukkit.util.Vector(-0.058941714452409186, -0.1223518697449284, -0.01022553234301198), false);
        final var eastBank = VillagerFieldPickup.choose(feet, 0.6,
            VillagerCoreApiFixture.position(item.getX(), item.getY(), item.getZ())).orElseThrow();
        assertEquals(VillagerCoreApiFixture.position(1.5, 64, 0.5), eastBank.feet());
        this.tick(farms, 2);
        assertTrue(this.core.inventory.pickups.isEmpty(), "do not spend the original while it is leaving this bank's reach");
        assertTrue(farms.activeActorIds().contains(this.farmer.actorId()), "retain the original under its farm session");

        // No bank reaches this mid-flight sample; the waiting original never routes there.
        this.located(org.bukkit.entity.Item.class, original.entityId(), this.world.location(0.1, 66.0, 0.3),
            new org.bukkit.util.Vector(0, -0.1, 0), false);
        this.tick(farms, 7);
        assertTrue(this.core.inventory.pickups.isEmpty());
        // A synthetic later observation guards fresh selection. The real landing was not retained.
        this.located(org.bukkit.entity.Item.class, original.entityId(), this.world.location(-0.4, 64, 0.5));
        this.tick(farms, 12);
        assertEquals(1, this.core.inventory.pickups.size());
        final var request = this.core.inventory.pickups.getFirst();
        assertEquals(Optional.of(origin), request.breakOrigin());
        assertEquals(Optional.of(original.entityId()), request.exactItemEntity());
        assertEquals(1, request.maximumAmount());
        final var submitted = this.core.inventory.pickupStances.getFirst();
        assertEquals(VillagerCoreApiFixture.position(-1.5, 64, 0.5), submitted.feet());
        assertEquals(Set.of("minecraft:farmland"), submitted.forbiddenSupportKeys());
        this.core.inventory.completePickup(1);
        this.tick(farms, 22);
        assertEquals(1, this.core.inventory.pickups.size());
        assertEquals(1, this.core.inventory.count(this.farmer.actorId(), WHEAT.value()));
    }

    @Test
    void firstAirborneSeedWithNoBankKeepsTheOriginalAndReachesItFromTheIrrigationBank() {
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        // Translate the observed crop (-760,69,678) to (0,63,0). The dry bank's subsoil and
        // the farmer's starting feet are fixture inputs, not historical observations.
        this.world.set(0, 63, -1, Material.WATER);
        this.world.set(-1, 63, -1, Material.SMOOTH_SANDSTONE);
        this.world.set(-1, 62, -1, Material.DIRT);
        this.tick(farms, 1);
        final var origin = this.core.worldActions.last().requestId();
        final var physical = this.drop(SEEDS, 2);
        final var seed = new WorldActionDrop(UUID.fromString("9c200588-f6c9-448f-9672-afc6e34e36b8"),
            physical.bodyId(), physical.worldId(), SEEDS, 2);
        this.harvested(this.west, List.of(seed));
        this.core.inventory.droppedItems.add(SEEDS);
        this.located(org.bukkit.entity.LivingEntity.class, seed.bodyId(), this.world.location(4.5, 64, 0.5));
        // Only the identity and amount are historical. This initial airborne pose is a control.
        this.located(org.bukkit.entity.Item.class, seed.entityId(), this.world.location(0.5, 66.0, 0.5),
            new org.bukkit.util.Vector(0, -0.1, 0), false);
        this.tick(farms, 2);
        assertTrue(this.core.inventory.pickups.isEmpty());
        this.located(org.bukkit.entity.Item.class, seed.entityId(), this.world.location(
            -759.2666054220696 + 760, 69.9375 - 6, 677.9100227223693 - 678));
        this.tick(farms, 12);
        assertEquals(1, this.core.inventory.pickups.size());
        final var request = this.core.inventory.pickups.getFirst();
        assertEquals(Optional.of(origin), request.breakOrigin());
        assertEquals(Optional.of(seed.entityId()), request.exactItemEntity());
        assertEquals(2, request.maximumAmount());
        assertEquals(VillagerCoreApiFixture.position(-0.5, 64, -0.5), this.core.inventory.pickupStances.getFirst().feet());
        assertEquals(Set.of("minecraft:farmland"), this.core.inventory.pickupStances.getFirst().forbiddenSupportKeys());
        this.core.inventory.completePickup(2);
        this.tick(farms, 22);
        assertEquals(1, this.core.inventory.pickups.size());
    }

    @Test
    void irrigationBankSelectionDoesNotRelaxProtectedPlacementForAFarmerOnFarmland() {
        this.world.set(0, 63, 0, Material.FARMLAND);
        this.world.set(1, 63, 0, Material.WATER);
        this.world.set(1, 63, 1, Material.OAK_LOG);
        this.world.set(1, 62, 1, Material.DIRT);
        final var farmer = this.world.location(0.5, 63.9375, 0.5);
        final var drop = VillagerCoreApiFixture.position(1.3, 63.8, 0.7);

        assertFalse(VillagerFieldPickup.permits(farmer, 0.6, drop));
        final var bank = VillagerFieldPickup.choose(farmer, 0.6, drop).orElseThrow();
        assertEquals(VillagerCoreApiFixture.position(1.5, 64, 1.5), bank.feet());
        assertEquals(Set.of("minecraft:farmland"), bank.forbiddenSupportKeys());
    }

    @Test
    void bankWalkKeepsOriginalReservedUntilProtectedPickup() {
        this.bankWalkKeepsOriginal(false, false, false);
    }

    @Test
    void preemptionCancelsBankWalkWithoutStartingPickup() {
        this.bankWalkKeepsOriginal(true, false, false);
    }

    @Test
    void failedBankWalkKeepsExactOriginalForOneProtectedApproachFromAnotherBank() {
        this.bankWalkKeepsOriginal(false, true, false);
    }

    @Test
    void firstPickupAfterAnAlternateBankWalkCountsTowardTheOriginalStackLimit() {
        this.bankWalkKeepsOriginal(false, true, true);
    }

    private void bankWalkKeepsOriginal(final boolean preempt, final boolean fail, final boolean limit) {
        this.openGates();
        this.field.put(this.west, ripe());
        this.world.set(0, 63, 0, Material.FARMLAND);
        this.world.set(1, 63, 1, Material.OAK_LOG);
        this.world.set(1, 62, 1, Material.DIRT);
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.world.set(1, 63, 0, Material.WATER);
        farms.bankNavigation(this.core.navigation);
        this.tick(farms, 1);
        final var crop = this.drop(WHEAT, 1);
        final var origin = this.core.worldActions.last().requestId();
        final var drops = new java.util.ArrayList<>(List.of(crop));
        if (limit) {
            for (int i = 0; i < 4; i++) drops.add(this.drop(WHEAT, 1));
        }
        this.harvested(this.west, drops);
        final var reservations = drops.stream().map(WorldActionDrop::entityId)
            .collect(java.util.stream.Collectors.toSet());
        this.core.inventory.droppedItems.add(WHEAT);
        this.located(org.bukkit.entity.LivingEntity.class, crop.bodyId(), this.world.location(0.5, 63.9375, 0.5));
        this.located(org.bukkit.entity.Item.class, crop.entityId(), this.world.location(1.3, 63.8, 0.7),
            new org.bukkit.util.Vector(), false);

        assertEquals(this.west, this.cellAt(this.core.worldActions.last()));
        this.tick(farms, 2);
        assertEquals(reservations, farms.reservedHarvestDrops(), "original receipt is in collection");
        final var walk = this.core.navigation.requestsFor(this.farmer.actorId()).getFirst();
        assertTrue(farms.carriedActorIds().contains(this.farmer.actorId()));
        assertTrue(this.core.inventory.pickups.isEmpty());

        if (preempt) {
            assertTrue(farms.preempt(this.farmer.actorId(), 3));
            assertEquals(ai.epic.core.api.navigation.NavigationState.CANCELLED,
                this.core.navigation.status(walk).value().orElseThrow().state());
            assertTrue(this.core.inventory.pickups.isEmpty());
            assertTrue(farms.reservedHarvestDrops().isEmpty());
            return;
        }

        if (fail) {
            this.world.set(2, 63, 0, Material.GRASS_BLOCK);
            this.core.navigation.fail(walk);
        } else {
            this.located(org.bukkit.entity.LivingEntity.class, crop.bodyId(), this.world.location(1.5, 64, 1.5));
            this.core.navigation.arrive(walk);
        }
        this.tick(farms, 3);
        if (fail) {
            assertTrue(this.core.inventory.pickups.isEmpty(), "the farmer has not reached the alternate bank");
            final var alternate = this.core.navigation.requestsFor(this.farmer.actorId()).getLast();
            assertFalse(walk.equals(alternate));
            assertEquals(reservations, farms.reservedHarvestDrops());
            this.located(org.bukkit.entity.LivingEntity.class, crop.bodyId(), this.world.location(2.5, 64, 0.5));
            this.core.navigation.arrive(alternate);
            this.tick(farms, 4);
        }
        final var pickup = this.core.inventory.pickups.getFirst();
        assertEquals(Optional.of(crop.entityId()), pickup.exactItemEntity());
        assertEquals(Optional.of(origin), pickup.breakOrigin());
        assertEquals(Set.of("minecraft:farmland"), this.core.inventory.pickupStances.getFirst().forbiddenSupportKeys());
        assertEquals(fail ? 2 : 1, this.core.navigation.requestsFor(this.farmer.actorId()).size());
        if (limit) {
            for (int i = 0; i < 4; i++) {
                this.core.inventory.completePickup(1);
                this.tick(farms, 5 + i);
            }
            assertEquals(4, this.core.inventory.pickups.size());
            assertEquals(Optional.of(drops.get(3).entityId()), this.core.inventory.pickups.getLast().exactItemEntity());
            return;
        }
        if (fail) {
            assertEquals(VillagerCoreApiFixture.position(2.5,64,0.5),
                this.core.inventory.pickupStances.getFirst().feet());
            this.failSeedApproach(crop, "approach_failed_no_route");
            this.tick(farms, 5);
            assertEquals(1, this.core.inventory.pickups.size(), "failed alternate must not start a third approach");
        }
    }

    @Test
    void noRouteOnOriginalThreeSeedsTriesOneDifferentSafeBankAndPreservesExactOrigin() {
        this.seedAtTwoBanks("approach_failed_no_route nav=e2cca89a-0bb3-448c-b4f5-2ae4aba2468d frontier_unresolved_gain=8192", true);
    }

    @Test
    void originalSeedsOutsideReachDuringTravelTryOneDifferentSafeBank() {
        this.seedAtTwoBanks("pickup_stance_changed stage=travel check=item_outside_selected_reach", true);
    }

    @Test
    void forbiddenSupportDuringTravelRetriesTheOriginalFromAnotherBank() {
        this.seedAtTwoBanks("pickup_stance_changed stage=travel check=forbidden_support", true);
    }

    @Test
    void staleVetoOnOriginalThreeSeedsNeverRequestsAnotherApproach() {
        this.seedAtTwoBanks("pickup_stance_changed stage=travel check=stack_changed", false);
    }

    private void seedAtTwoBanks(final String detail, final boolean retries) {
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.world.set(1, 63, 0, Material.GRASS_BLOCK);
        this.world.set(-1, 63, 0, Material.GRASS_BLOCK);
        this.tick(farms, 1);
        final var origin = this.core.worldActions.last().requestId();
        final var physical = this.drop(SEEDS, 3);
        final var seed = new WorldActionDrop(UUID.fromString("0da45dc6-2d7e-41da-bb13-3020b6ecd727"),
            physical.bodyId(), physical.worldId(), SEEDS, 3);
        this.harvested(this.west, List.of(seed));
        this.core.inventory.droppedItems.add(SEEDS);
        this.located(org.bukkit.entity.LivingEntity.class, seed.bodyId(), this.world.location(4.5, 64, 0.5));
        this.located(org.bukkit.entity.Item.class, seed.entityId(), this.world.location(0.5, 64, 0.5));
        this.located(org.bukkit.entity.Item.class, UUID.randomUUID(), this.world.location(0.5, 64, 0.5));
        final int before = this.core.inventory.count(this.farmer.actorId(), SEEDS.value());
        this.tick(farms, 2);
        this.failSeedApproach(seed, detail);
        this.tick(farms, 12);
        assertEquals(retries ? 2 : 1, this.core.inventory.pickups.size());
        if (!retries) return;
        final var old = this.core.inventory.pickupStances.getFirst();
        final var other = this.core.inventory.pickupStances.getLast();
        assertTrue(old.feet().x() != other.feet().x() || old.feet().z() != other.feet().z());
        assertEquals(old.forbiddenSupportKeys(), other.forbiddenSupportKeys());
        final var request = this.core.inventory.pickups.getLast();
        assertEquals(Optional.of(origin), request.breakOrigin());
        assertEquals(Optional.of(seed.entityId()), request.exactItemEntity());
        assertEquals(3, request.maximumAmount());
        this.failSeedApproach(seed, detail);
        this.tick(farms, 22);
        assertEquals(2, this.core.inventory.pickups.size(), "a second genuine refusal ends this original");
        assertEquals(before, this.core.inventory.count(this.farmer.actorId(), SEEDS.value()));
    }

    private void failSeedApproach(final WorldActionDrop seed, final String detail) {
        final var id = new ai.epic.core.api.inventory.PickupRequestId(this.core.inventory.lastPickupId());
        this.core.inventory.pickupDiagnostics.put(id, new ai.epic.core.api.inventory.PickupStatus(
            id, this.farmer.actorId(), ai.epic.core.api.inventory.PickupState.FAILED, Optional.of(seed.entityId()),
            0, detail, Instant.EPOCH));
        this.core.inventory.failPickup("approach_failed");
    }

    @Test
    void expiringOneMovingOriginalLeavesFourPickupSlotsForTheNextRealStacks() {
        this.waitingOriginalReleasesNext(false);
    }

    @Test
    void missingMovingOriginalDoesNotWaitForOrPickUpAReplacementsUuid() {
        this.waitingOriginalReleasesNext(true);
    }

    private void waitingOriginalReleasesNext(final boolean removed) {
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.world.set(1, 63, 0, Material.GRASS_BLOCK);
        this.tick(farms, 1);
        final var origin = this.core.worldActions.last().requestId();
        final var drops = java.util.stream.IntStream.range(0, 5).mapToObj(i -> this.drop(WHEAT, 1)).toList();
        this.harvested(this.west, drops);
        final var waiting = drops.getFirst();
        this.located(org.bukkit.entity.Item.class, waiting.entityId(), this.world.location(0.04, 64, 0.5),
            new org.bukkit.util.Vector(-0.1, 0.01, 0), false);
        this.core.inventory.droppedItems.add(WHEAT);
        this.tick(farms, 2);
        assertEquals(0, this.core.inventory.pickups.size());
        long next;
        if (removed) {
            this.world.entities.remove(waiting.entityId());
            this.located(org.bukkit.entity.Item.class, UUID.randomUUID(), this.world.location(0.04, 64, 0.5));
            next = 12;
        } else {
            this.tick(farms, 12);
            this.tick(farms, 32);
            this.tick(farms, 41);
            assertTrue(this.core.inventory.pickups.isEmpty(), "repeated reads do not reset the deadline");
            next = 42;
        }
        for (final var drop : drops.subList(1, 5)) {
            this.tick(farms, next++);
            final var request = this.core.inventory.pickups.getLast();
            assertEquals(Optional.of(origin), request.breakOrigin());
            assertEquals(Optional.of(drop.entityId()), request.exactItemEntity());
            this.core.inventory.completePickup(1);
        }
        this.tick(farms, next);
        assertEquals(4, this.core.inventory.pickups.size());
        assertEquals(4, this.core.inventory.count(this.farmer.actorId(), WHEAT.value()));
    }

    @Test
    void airborneInwardStationaryGroundedAndImmediatePickupsKeepTheirOpportunity() {
        final var bank = VillagerCoreApiFixture.position(1.5, 64, 0.5);
        final var item = this.world.location(0.04, 64, 0.5);
        final var far = this.world.location(-2.0, 64, 0.5);
        final var out = new org.bukkit.util.Vector(-0.1, 0.01, 0);
        assertTrue(VillagerFarmSessionRunner.leavingBankReach(far, bank, item, out, false));
        assertFalse(VillagerFarmSessionRunner.leavingBankReach(far, bank, item, out, true));
        assertFalse(VillagerFarmSessionRunner.leavingBankReach(far, bank, item, new org.bukkit.util.Vector(), false));
        assertFalse(VillagerFarmSessionRunner.leavingBankReach(far, bank, item, new org.bukkit.util.Vector(0.1, 0, 0), false));
        assertFalse(VillagerFarmSessionRunner.leavingBankReach(far, bank, item, new org.bukkit.util.Vector(-0.01, 0, 0), false));
        assertFalse(VillagerFarmSessionRunner.leavingBankReach(this.world.location(1.5, 64, 0.5), bank, item, out, false));
    }

    @Test
    void aStraightBankKeepsTheOriginalInReachWhenAValidDiagonalArrivalWouldMissIt() {
        // the test server's second wheat plot and adjacent full grass supports. The dropped stack's exact
        // coordinates were not recorded. This control places its stationary original at crop center.
        this.world.set(-1449, 62, 213, Material.FARMLAND);
        this.world.set(-1448, 62, 212, Material.GRASS_BLOCK);
        this.world.set(-1449, 62, 212, Material.GRASS_BLOCK);
        this.world.set(-1445, 62, 213, Material.GRASS_BLOCK);
        final var start = this.world.location(-1444.5, 63, 213.5);
        final var item = VillagerCoreApiFixture.position(-1448.5, 63, 213.5);
        final var diagonal = this.world.location(-1447.5, 63, 212.5);
        final var diagonalArrival = this.world.location(-1447.35, 63, 212.36);
        assertTrue(diagonal.distance(diagonalArrival) < 0.25);
        assertTrue(VillagerFieldPickup.permits(diagonal, 0.6, item));
        assertFalse(VillagerFieldPickup.permits(diagonalArrival, 0.6, item), "approved arrival can be outside hand reach");
        final var selected = VillagerFieldPickup.choose(start, 0.6, item).orElseThrow();
        assertEquals(VillagerCoreApiFixture.position(-1448.5, 63, 212.5), selected.feet(),
            "the straight bank preserves hand reach throughout the allowed arrival");
        assertEquals(Set.of("minecraft:farmland"), selected.forbiddenSupportKeys());
        assertEquals(VillagerCoreApiFixture.position(-1447.5, 63, 212.5),
            VillagerFieldPickup.choose(diagonal, 0.6, item).orElseThrow().feet(), "already within hand reach");
        this.world.set(-1449, 62, 212, Material.FARMLAND);
        assertEquals(VillagerCoreApiFixture.position(-1447.5, 63, 212.5),
            VillagerFieldPickup.choose(start, 0.6, item).orElseThrow().feet(), "keep the only physically valid stance");
    }

    @Test
    void rejectsTheLowerStairFaceWhenItsRiserOverlapsTheFarmer() {
        this.world.set(0, 61, 0, Material.COBBLESTONE_STAIRS);
        final var item = VillagerCoreApiFixture.position(-0.5, 62.1, 0.25);
        final var lowerFace = this.world.location(0.5, 61.5, 0.5);
        this.world.set(-1, 61, 1, Material.STONE);
        final var otherBank = this.world.location(-0.5, 62, 1.5);

        assertFalse(VillagerFieldPickup.permits(lowerFace, 0.6, item));
        assertTrue(VillagerFieldPickup.permits(otherBank, 0.6, item));
        assertEquals(VillagerCoreApiFixture.position(-0.5, 62, 1.5),
            VillagerFieldPickup.choose(this.world.location(2, 62, 0.5), 0.6, item).orElseThrow().feet());
    }

    @Test
    void bankSelectionAccountsForTheVerticalArrivalToleranceAndTheActualPathTop() {
        this.world.set(0, 63, 0, Material.GRASS_BLOCK);
        this.world.set(1, 63, 0, Material.FARMLAND);
        this.world.set(1, 64, 1, Material.DIRT_PATH);
        final var start = this.world.location(-3.5, 64, 0.5);
        final var item = VillagerCoreApiFixture.position(1.5, 64.76, 0.5);
        assertTrue(VillagerFieldPickup.permits(this.world.location(0.5, 64, 0.5), 0.6, item));
        // At the low bank the worst horizontal offset is 1.25 and the worst vertical offset is .885.
        assertTrue(Math.hypot(1.25, 0.76) < 1.5 && Math.hypot(1.25, 0.885) > 1.5);
        assertEquals(VillagerCoreApiFixture.position(1.5, 64.9375, 1.5),
            VillagerFieldPickup.choose(start, 0.6, item).orElseThrow().feet());
    }

    @Test
    void collectedOriginalOnFarmlandRequiresOneProtectedBankWhileTheNextDryOriginalUsesItsOwnRequest() {
        this.openGates();
        this.field.put(this.west, ripe());
        final List<String> activity = new java.util.ArrayList<>();
        final var logger = new java.util.logging.Logger("harvest-edge", null) {
            @Override public void info(String message) { activity.add(message); }
        };
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null), logger);
        this.world.set(0, 63, 1, Material.DIRT_PATH);
        this.world.set(4, 63, 0, Material.GRASS_BLOCK);
        this.tick(farms, 1);
        final var origin = this.core.worldActions.last().requestId();
        final var wheat = this.drop(WHEAT, 3);
        final var seeds = this.drop(SEEDS, 2);
        this.harvested(this.west, List.of(wheat, seeds));
        this.located(org.bukkit.entity.Item.class, wheat.entityId(), this.world.location(0.5, 64, 0.7),
            new org.bukkit.util.Vector(0.12, 0.16, -0.03), false);
        this.located(org.bukkit.entity.Item.class, UUID.randomUUID(), this.world.location(0.5, 64, 0.7));
        this.core.inventory.droppedItems.addAll(List.of(WHEAT, SEEDS));

        this.tick(farms, 2);
        assertEquals(1, this.core.inventory.pickupStances.size(), "original crop pickup from off soil needs a protected route");
        final var stance = this.core.inventory.pickupStances.getFirst();
        assertEquals(VillagerCoreApiFixture.position(0.5, 63.9375, 1.5), stance.feet());
        assertEquals(Set.of("minecraft:farmland"), stance.forbiddenSupportKeys());
        final var request = this.core.inventory.pickups.getFirst();
        assertEquals(Optional.of(origin), request.breakOrigin());
        assertEquals(Optional.of(wheat.entityId()), request.exactItemEntity());
        assertEquals(3, request.maximumAmount());
        this.core.inventory.completePickup(2);
        this.tick(farms, 3);
        assertEquals(1, this.core.inventory.pickupStances.size(), "second original landed off the field");
        assertEquals(2, this.core.inventory.pickups.size());
        final List<String> edgeReads = activity.stream().filter(line -> line.startsWith("Farm pickup from beside the field:")).toList();
        assertEquals(1, edgeReads.size(), "only the protected original receives a bank observation");
        final String edge = edgeReads.getFirst();
        final String originalPickup = edge.substring(edge.indexOf("pickup=") + 7, edge.indexOf(" feet="));
        assertTrue(activity.stream().anyMatch(line -> line.contains("pickup=" + originalPickup + " entity=" + wheat.entityId())));
        final Location start = this.farmer.position();
        assertTrue(edge.contains(" feet=0.5,63.9375,1.5 itemAt=0.5,64.0,0.7"
            + " farmerAt=" + start.getX() + "," + start.getY() + "," + start.getZ()
            + " itemVelocity=0.12,0.16,-0.03 itemGrounded=false"), edge);
        final var next = this.core.inventory.pickups.getLast();
        assertEquals(Optional.of(origin), next.breakOrigin());
        assertEquals(Optional.of(seeds.entityId()), next.exactItemEntity());
        assertEquals(2, next.maximumAmount());
        assertEquals(2, this.core.inventory.count(this.farmer.actorId(), WHEAT.value()));
    }

    @Test
    void hiddenAirborneHarvestStaysReservedUntilTheOriginalBecomesVisible() {
        this.openGates();
        this.field.put(this.west, ripe());
        this.world.set(1, 63, 0, Material.GRASS_BLOCK);
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1);
        final var original = this.drop(WHEAT, 1);
        final var breakId = this.core.worldActions.last().requestId();
        this.harvested(this.west, List.of(original));
        this.core.inventory.droppedItems.add(WHEAT);
        this.located(org.bukkit.entity.Item.class, original.entityId(), this.world.location(0.5, 64, 0.7),
            new org.bukkit.util.Vector(0, 0.1, 0), false);
        this.occluded.add(original.entityId());

        this.tick(farms, 2);
        assertEquals(Set.of(original.entityId()), farms.reservedHarvestDrops());
        assertEquals(0, this.core.inventory.pickupsAsked);

        this.occluded.remove(original.entityId());
        this.located(org.bukkit.entity.Item.class, original.entityId(), this.world.location(1.5, 64, 0.5));
        this.tick(farms, 3);
        final var pickup = this.core.inventory.pickups.getFirst();
        assertEquals(Optional.of(original.entityId()), pickup.exactItemEntity());
        assertEquals(Optional.of(breakId), pickup.breakOrigin());
    }

    @Test
    void skipsLostHiddenAndEdgelessOriginalsWithoutAnUnrestrictedPickup() {
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.world.set(4, 63, 0, Material.STONE);
        this.world.set(0, 63, 0, Material.FARMLAND);
        this.world.set(8, 63, 0, Material.FARMLAND);
        this.tick(farms, 1);
        final var missing = this.drop(WHEAT, 3);
        final var hidden = this.drop(WHEAT, 1);
        final var edgeless = this.drop(SEEDS, 2);
        this.harvested(this.west, List.of(missing, hidden, edgeless));
        this.world.entities.remove(missing.entityId());
        this.located(org.bukkit.entity.Item.class, hidden.entityId(), this.world.location(0.5, 64, 0.7));
        this.occluded.add(hidden.entityId());
        this.world.set(0, 63, 1, Material.GRASS_BLOCK);
        this.located(org.bukkit.entity.Item.class, edgeless.entityId(), this.world.location(8.5, 64, 0.5));
        this.located(org.bukkit.entity.Item.class, UUID.randomUUID(), this.world.location(0.5, 64, 1.6));
        this.core.inventory.droppedItems.addAll(List.of(WHEAT, SEEDS));
        this.tick(farms, 2);
        this.tick(farms, 3);
        assertEquals(0, this.core.inventory.pickupsAsked, "no substitute or unrestricted approach");
        assertEquals(0, this.core.inventory.count(this.farmer.actorId(), WHEAT.value()));
    }

    @Test
    void originalFarmerAlreadyWorkingOnTheSoilKeepsItsOrdinaryPickup() {
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1);
        final var wheat = this.drop(WHEAT, 1);
        this.harvested(this.west, List.of(wheat));
        final var feet = this.world.location(0.5, 63.9375, 0.5);
        this.located(org.bukkit.entity.LivingEntity.class, wheat.bodyId(), feet);
        this.located(org.bukkit.entity.Item.class, wheat.entityId(), feet);
        this.core.inventory.droppedItems.add(WHEAT);
        this.tick(farms, 2);
        assertTrue(this.core.inventory.pickupStances.isEmpty());
        assertEquals(Optional.of(wheat.entityId()), this.core.inventory.pickups.getFirst().exactItemEntity());
        assertEquals(Optional.of(this.core.worldActions.last().requestId()), this.core.inventory.pickups.getFirst().breakOrigin());
    }

    @Test
    void ordinaryPickupThatLosesReachRechecksTheSameOriginalOnce() {
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1);
        final var harvest = this.core.worldActions.last().requestId();
        final var original = this.drop(WHEAT, 2);
        this.harvested(this.west, List.of(original));
        this.core.inventory.droppedItems.add(WHEAT);
        this.tick(farms, 2);
        assertTrue(this.core.inventory.pickupStances.isEmpty());
        this.failSeedApproach(original, "item_out_of_reach");
        this.tick(farms, 12);
        assertEquals(2, this.core.inventory.pickups.size());
        assertEquals(Optional.of(original.entityId()), this.core.inventory.pickups.getLast().exactItemEntity());
        assertEquals(Optional.of(harvest), this.core.inventory.pickups.getLast().breakOrigin());
        this.failSeedApproach(original, "item_out_of_reach");
        this.tick(farms, 22);
        assertEquals(2, this.core.inventory.pickups.size());
    }

    @Test
    void originalDisappearingDuringApproachDoesNotStartAReplacementPickup() {
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1);
        final var original = this.drop(WHEAT, 2);
        this.harvested(this.west, List.of(original));
        this.core.inventory.droppedItems.add(WHEAT);
        this.tick(farms, 2);
        final var asked = this.core.inventory.pickups.getFirst();
        assertEquals(original.entityId(), asked.exactItemEntity().orElseThrow());
        assertEquals(this.core.worldActions.last().requestId(), asked.breakOrigin().orElseThrow());
        this.core.inventory.failPickup("item_gone");
        this.tick(farms, 3);
        this.tick(farms, 4);
        assertEquals(1, this.core.inventory.pickupsAsked);
        assertEquals(0, this.core.inventory.count(this.farmer.actorId(), WHEAT.value()));
    }

    @Test
    void aCompletedBreakWithoutGroundEvidenceDoesNotSearchForMatchingPlayerItems() {
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1);
        this.field.put(this.west, open());
        this.core.worldActions.complete();
        this.core.inventory.droppedItems.add(WHEAT);
        this.tick(farms, 2);
        assertEquals(0, this.core.inventory.pickupsAsked);
    }

    @Test
    void harvestsGathersAndReplantsTheRipeCellsWithCoresApproach() {
        this.openGates();
        this.field.put(this.west, ripe());
        this.field.put(this.middle, ripe());
        this.field.put(this.east, open());
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));

        assertEquals(1, this.tick(farms, 1L).started());
        assertEquals(Set.of(this.farmer.actorId()), farms.activeActorIds());
        assertEquals(List.of(this.farmer.actorId()), this.claimed, "the farmer's feature visit gives way first");
        final WorldActionRequest firstBreak = this.core.worldActions.last();
        assertEquals(WorldActionKind.BREAK_BLOCK, firstBreak.kind());
        assertEquals("minecraft:wheat", firstBreak.expectedBlockKey());
        assertEquals(1.5D, firstBreak.target().x());
        assertEquals(64.0D, firstBreak.target().y());
        assertTrue(firstBreak.approach());
        assertEquals(this.farmer.resident().owner().ownerKey(), firstBreak.authorization().ownerKey());
        assertTrue(firstBreak.constraints().requireProtectionApproval());

        assertTrue(firstBreak.trackBreakDrops());
        this.core.inventory.droppedItems.addAll(List.of(WHEAT, SEEDS));
        this.harvested(this.middle, List.of(this.drop(WHEAT, 3)));
        this.tick(farms, 2L);
        assertEquals(WHEAT, this.core.inventory.pickups.getLast().preferredItem().orElseThrow());
        this.core.inventory.completePickup(3);
        this.core.inventory.droppedItems.remove(WHEAT);
        this.tick(farms, 3L);
        assertEquals(2, this.core.worldActions.submissions.size());
        this.harvested(this.west, List.of(this.drop(SEEDS, 2)));
        this.tick(farms, 4L);
        assertEquals(SEEDS, this.core.inventory.pickups.getLast().preferredItem().orElseThrow());
        this.core.inventory.completePickup(2);
        this.core.inventory.droppedItems.remove(SEEDS);
        this.tick(farms, 5L);

        final WorldActionRequest firstPlant = this.core.worldActions.last();
        assertEquals(WorldActionKind.USE_ITEM_ON_BLOCK, firstPlant.kind());
        assertEquals(VillagerCropKind.FARMLAND, firstPlant.expectedBlockKey());
        assertEquals(SEEDS, firstPlant.carriedItem().orElseThrow());
        assertEquals(63.0D, firstPlant.target().y());
        assertTrue(firstPlant.approach());
        assertEquals(SEEDS, this.core.inventory.held.get(this.farmer.actorId()));

        for (long tick = 6L; tick < 20L && !farms.activeActorIds().isEmpty(); tick++) {
            this.planted(this.cellAt(this.core.worldActions.last()));
            this.tick(farms, tick);
        }

        assertEquals(4, this.core.worldActions.submissions.size());
        assertTrue(farms.activeActorIds().isEmpty());
        assertTrue(this.core.navigation.submissions.isEmpty());
        assertTrue(this.core.inventory.transfers.isEmpty());
        assertTrue(this.field.get(this.west).plantable());
    }

    @Test
    void aCellWhoseHarvestCoreRefusesAsAPlayersPlantingGrowsNoMoreWithNobodyNear() {
        // Minds, as director, 2026-11-15: the surveyed fields grow unattended, a player's own planting never.
        this.openGates();
        this.field.put(this.west, ripe());
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        assertEquals(3, farms.growableFieldCells("village-a").size(), "every surveyed cell, the natural fields being the food");
        assertEquals(1, this.tick(farms, 1L).started());
        this.core.worldActions.fail("player_placed");
        for (long tick = 2L; tick < 20L && !farms.activeActorIds().isEmpty(); tick++) {
            this.tick(farms, tick);
        }
        assertTrue(farms.activeActorIds().isEmpty());
        assertFalse(farms.growableFieldCells("village-a").contains(this.west), "Core's block log says a player planted it");
        assertEquals(2, farms.growableFieldCells("village-a").size());
    }

    @Test
    void tillsTrampledSoilWithACarriedHoeAndPlantsIt() {
        this.openGates();
        this.field.put(this.east, trampled());
        this.core.inventory.carry(this.farmer.actorId(), SEEDS.value(), 3);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:stone_hoe", 1);
        this.core.actors.register(this.farmer.snapshot());
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));

        assertEquals(1, this.tick(farms, 1L).started());
        assertTrue(this.core.mannequins.loadouts.isEmpty());
        final WorldActionRequest till = this.core.worldActions.last();
        assertEquals(WorldActionKind.USE_ITEM_ON_BLOCK, till.kind());
        assertEquals(VillagerCropKind.TRAMPLED_SOIL, till.expectedBlockKey());
        assertEquals(VillagerWorkTool.HOE.preferred(), till.carriedItem().orElseThrow());
        assertEquals(63.0D, till.target().y());
        assertTrue(till.approach());

        this.field.put(this.east, open());
        this.core.worldActions.complete();
        this.tick(farms, 2L);
        final WorldActionRequest plant = this.core.worldActions.last();
        assertEquals(VillagerCropKind.FARMLAND, plant.expectedBlockKey());
        assertEquals(SEEDS, plant.carriedItem().orElseThrow());
        this.planted(this.east);
        this.tick(farms, 3L);
        assertTrue(farms.activeActorIds().isEmpty());
    }

    @Test
    void leavesCellsCoresApproachCannotReachAloneForAWhile() {
        this.openGates();
        this.field.put(this.west, ripe());
        this.field.put(this.middle, ripe());
        this.field.put(this.east, ripe());
        this.core.worldActions.refusal = ApiResult.failure(
            ApiOutcome.CONFLICT, "no_interaction_standpoint", "no stand point reaches the block"
        );
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));

        assertEquals(0, this.tick(farms, 1L).started());
        assertEquals(3, this.core.worldActions.submissions.size());
        this.core.worldActions.refusal = null;
        assertEquals(0, this.tick(farms, 1L + VillagerFarmWorkCoordinator.IDLE_RETRY_TICKS).started());
        assertEquals(3, this.core.worldActions.submissions.size());
        assertEquals(1, this.tick(farms, 1L + VillagerFarmWorkCoordinator.UNREACHABLE_COOLDOWN_TICKS).started());
    }

    @Test
    void endsTheSessionAfterCoresApproachFailsThreeTimesInARow() {
        this.openGates();
        this.field.put(this.west, ripe());
        this.field.put(this.middle, ripe());
        this.field.put(this.east, ripe());
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        assertEquals(1, this.tick(farms, 1L).started());

        for (long tick = 2L; tick <= 4L; tick++) {
            this.core.worldActions.fail("approach_failed_frontier_unresolved_gain=0");
            this.tick(farms, tick);
        }

        assertEquals(3, this.core.worldActions.submissions.size());
        assertTrue(farms.activeActorIds().isEmpty());
    }

    @Test
    void closedWorldActionGatesLeaveTheFarmerToRoam() {
        this.field.put(this.west, ripe());
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.core.capabilities.platform.add(ActorCapability.BLOCK_BREAKING);
        this.core.capabilities.unavailableCodes.put(ActorCapability.BLOCK_BREAKING, "world_actions_disabled");

        assertEquals(0, this.tick(farms, 1L).started());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        this.openGates();
        assertEquals(0, this.tick(farms, 2L).started());
        assertEquals(1, this.tick(farms, 1L + VillagerFarmWorkCoordinator.IDLE_RETRY_TICKS).started());
    }

    @Test
    void waitsOutAnotherWalkBeforeItsFirstHarvest() {
        this.openGates();
        this.field.put(this.west, ripe());
        this.core.worldActions.refusal = ApiResult.failure(
            ApiOutcome.CONFLICT, VillagerFarmSessionRunner.NAVIGATION_ACTIVE, "another walk"
        );
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));

        assertEquals(0, this.tick(farms, 1L).started());
        assertTrue(farms.activeActorIds().isEmpty());
        this.core.worldActions.refusal = null;
        assertEquals(0, this.tick(farms, 1L + VillagerFarmWorkCoordinator.RETRY_TICKS - 1L).started());
        assertEquals(1, this.tick(farms, 1L + VillagerFarmWorkCoordinator.RETRY_TICKS).started());
    }

    @Test
    void storesSurplusHarvestInTheNearestVillageStorage() {
        this.openGates();
        this.field.put(this.west, open());
        this.core.inventory.carry(this.farmer.actorId(), WHEAT.value(), 100);
        this.core.inventory.carry(this.farmer.actorId(), SEEDS.value(), 41);
        final VillagerVillageFeatureCatalog features = new VillagerVillageFeatureCatalog(
            (kind, w, x, y, z) -> new Location(w, x + 0.5D, y, z + 1.5D)
        );
        features.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 3, 64, 6)
        ), 0L);
        final VillagerFarmWorkCoordinator farms = this.farms(features);

        assertEquals(1, this.tick(farms, 1L).started());
        assertEquals(WorldActionKind.USE_ITEM_ON_BLOCK, this.core.worldActions.last().kind());
        this.planted(this.west);
        this.tick(farms, 2L);

        assertEquals(WHEAT, this.core.inventory.transfers.getLast().item());
        assertEquals(100 - VillagerFarmProduce.WHEAT_RESERVE, this.core.inventory.transfers.getLast().amount());
        assertEquals(ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
        assertEquals(3.5D, this.core.inventory.transfers.getLast().container().x());
        this.core.inventory.completeTransfer();
        this.tick(farms, 3L);
        assertEquals(SEEDS, this.core.inventory.transfers.getLast().item());
        assertEquals(40 - VillagerFarmProduce.SEED_RESERVE, this.core.inventory.transfers.getLast().amount());
        this.core.inventory.completeTransfer();
        this.tick(farms, 4L);
        assertTrue(farms.activeActorIds().isEmpty());
        assertEquals(VillagerFarmProduce.SEED_RESERVE, this.core.inventory.count(this.farmer.actorId(), SEEDS.value()));
    }

    @Test
    void storesOnlyTheConfirmedHarvestRemainderAtAnotherVillageChest() {
        final var farms = this.startSurplusFarm();
        assertEquals(3.5D, this.core.inventory.transfers.getFirst().container().x());
        this.core.inventory.completeTransfer(17);
        this.core.inventory.transferStatusUnavailable = true;
        this.tick(farms, 3L);
        assertEquals(1, this.core.inventory.transfers.size(), "keep the original while its quantity is unreadable");
        this.core.inventory.transferStatusUnavailable = false;
        this.core.inventory.carry(this.farmer.actorId(), WHEAT.value(), 60);
        this.tick(farms, 4L);
        final var remainder = this.core.inventory.transfers.getLast();
        assertEquals(WHEAT, remainder.item());
        assertEquals(9.5D, remainder.container().x());
        assertEquals(60 - VillagerFarmProduce.WHEAT_RESERVE, remainder.amount());
        this.core.inventory.completeTransfer();
        this.tick(farms, 5L);
        assertEquals(2, this.core.inventory.transfers.size());
        assertTrue(farms.activeActorIds().isEmpty());
        assertEquals(VillagerFarmProduce.WHEAT_RESERVE, this.core.inventory.count(this.farmer.actorId(), WHEAT.value()));
    }

    @Test
    void aFullWheatChestTriesOnlyOtherVillageStorageAndLeavesUnstoredWheatCarried() {
        final var farms = this.startSurplusFarm();
        this.core.inventory.failTransfer("container_full");
        this.tick(farms, 3L);
        assertEquals(2, this.core.inventory.transfers.size());
        assertEquals(9.5D, this.core.inventory.transfers.getLast().container().x());
        assertEquals(100 - VillagerFarmProduce.WHEAT_RESERVE, this.core.inventory.transfers.getLast().amount());
        this.core.inventory.failTransfer("container_full");
        this.tick(farms, 4L);
        this.tick(farms, 5L);
        assertTrue(farms.activeActorIds().isEmpty());
        assertEquals(2, this.core.inventory.transfers.size());
        assertEquals(100, this.core.inventory.count(this.farmer.actorId(), WHEAT.value()));
    }

    private VillagerFarmWorkCoordinator startSurplusFarm() {
        this.openGates();
        this.field.put(this.west, open());
        this.core.inventory.carry(this.farmer.actorId(), WHEAT.value(), 100);
        this.core.inventory.carry(this.farmer.actorId(), SEEDS.value(), 1);
        final var features = new VillagerVillageFeatureCatalog(
            (kind, w, x, y, z) -> new Location(w, x + 0.5D, y, z + 1.5D)
        );
        features.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 9, 64, 6),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 3, 64, 6)
        ), 0L);
        features.observe("village-b", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 1, 64, 6)
        ), 0L);
        final var farms = this.farms(features);
        assertEquals(1, this.tick(farms, 1L).started());
        this.planted(this.west);
        this.tick(farms, 2L);
        return farms;
    }

    @Test
    void aTalkHoldCancelsTheOriginalWheatApproachWhileUnrelatedCraftHistoryIsCold() {
        this.openGates();
        this.field.put(this.west, ripe());
        this.core.inventory.coldCraftHistory = true;
        this.harvestCancelState(ai.epic.core.api.world.WorldActionState.FAILED);
        var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1L);
        var original = this.core.worldActions.last();
        assertEquals("minecraft:wheat",original.expectedBlockKey());
        assertTrue(original.approach());
        assertTrue(farms.preempt(this.farmer.actorId(),2L));
        assertEquals(List.of(original.requestId()),this.core.worldActions.cancelled);
        assertTrue(farms.carriedActorIds().isEmpty());
        farms.tick(12L,VillagerResidentViews.capture(12L,this.farmer),Set.of(this.farmer.actorId()),Set.of(),true);
        assertEquals(1,this.core.worldActions.submissions.size());
        assertTrue(this.field.get(this.west).harvestable());
    }

    @Test
    void aTalkHoldKeepsTheOriginalHarvestInProgressUntilItsCommitEnds() {
        this.openGates();
        this.field.put(this.west,ripe());
        this.core.inventory.coldCraftHistory = true;
        this.harvestCancelState(ai.epic.core.api.world.WorldActionState.COMMITTING);
        var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms,1L);
        var original = this.core.worldActions.last();
        assertTrue(farms.preempt(this.farmer.actorId(),2L));
        assertEquals(List.of(original.requestId()),this.core.worldActions.cancelled);
        assertEquals(Set.of(this.farmer.actorId()),farms.carriedActorIds());
        this.harvested(this.west);
        farms.tick(12L,VillagerResidentViews.capture(12L,this.farmer),Set.of(this.farmer.actorId()),Set.of(),true);
        assertTrue(farms.carriedActorIds().isEmpty());
        assertEquals(1,this.core.worldActions.submissions.size());
    }

    private void harvestCancelState(ai.epic.core.api.world.WorldActionState state) {
        this.core.worldActions.cancelDecision = id -> ai.epic.core.api.ApiResult.success(
            new ai.epic.core.api.world.WorldActionStatus(id,this.farmer.actorId(),state,0,
                state == ai.epic.core.api.world.WorldActionState.COMMITTING ? "accounting_materials" : "cancelled",Instant.EPOCH));
    }

    @Test
    void endsTheSessionWithTheWorkingDayAndCancelsTheHarvestCoreIsWalkingFor() {
        this.openGates();
        this.harvestCancelState(ai.epic.core.api.world.WorldActionState.FAILED);
        this.field.put(this.west, ripe());
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1L);

        final VillagerFarmWorkCoordinator.FarmSummary evening = farms.tick(2L, VillagerResidentViews.capture(
            2L, VillagerResidentViews.withPhase(this.farmer, VillagerDailyPhase.RETURNING_HOME, false)
        ), Set.of(), Set.of(), true);

        assertEquals(0, evening.activeSessions());
        assertEquals(1, this.core.worldActions.cancelled.size(), "the harvest walking the farmer is cancelled in Core");
        assertTrue(farms.activeActorIds().isEmpty(), "the farmer is free to walk home at once");
    }

    @Test
    void aPreemptedFarmersPickupIsCancelledInCoreAndFreesItAtOnce() {
        this.openGates();
        this.field.put(this.west, ripe());
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1L);
        this.harvested(this.west);
        this.core.inventory.droppedItems.add(WHEAT);
        this.tick(farms, 2L);
        assertEquals(Set.of(this.farmer.actorId()), farms.carriedActorIds());

        assertTrue(farms.preempt(this.farmer.actorId(), 3L));
        assertEquals(List.of(this.core.inventory.lastPickupId()), this.core.inventory.cancelled);
        assertTrue(farms.activeActorIds().isEmpty());
        assertTrue(farms.carriedActorIds().isEmpty());
    }

    @Test
    void aPreemptedFarmerStaysDrivenUntilAPickupCoreIsCommittingEnds() {
        this.openGates();
        this.field.put(this.west, ripe());
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.tick(farms, 1L);
        this.harvested(this.west);
        this.core.inventory.droppedItems.add(WHEAT);
        this.tick(farms, 2L);
        assertEquals(1, this.core.inventory.pickups.size());
        assertEquals(Set.of(this.farmer.actorId()), farms.carriedActorIds());

        this.core.inventory.committing = true;
        assertTrue(farms.preempt(this.farmer.actorId(), 3L));
        this.tick(farms, 4L);
        assertEquals(Set.of(this.farmer.actorId()), farms.activeActorIds());
        assertEquals(Set.of(this.farmer.actorId()), farms.carriedActorIds());

        this.core.inventory.completePickup(1);
        this.tick(farms, 5L);
        assertTrue(farms.activeActorIds().isEmpty());
        assertTrue(farms.carriedActorIds().isEmpty());
    }

    @Test
    void aStorageCoreCannotReachEndsTheSessionInsteadOfRetrying() {
        this.openGates();
        this.field.put(this.west, new VillagerFarmPlotSurvey.FieldState(true, false, Optional.of(VillagerCropKind.WHEAT), false));
        this.field.put(this.middle, open());
        this.core.inventory.carry(this.farmer.actorId(), WHEAT.value(), 100);
        this.core.inventory.carry(this.farmer.actorId(), SEEDS.value(), 1);
        this.core.inventory.transferRefusal = ApiResult.failure(
            ApiOutcome.CONFLICT, "no_interaction_standpoint", "no stand point reaches the container"
        );
        final VillagerVillageFeatureCatalog features = new VillagerVillageFeatureCatalog(
            (kind, w, x, y, z) -> new Location(w, x + 0.5D, y, z + 1.5D)
        );
        features.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 3, 64, 6)
        ), 0L);
        final VillagerFarmWorkCoordinator farms = this.farms(features);
        this.tick(farms, 1L);
        this.planted(this.middle);

        this.tick(farms, 2L);

        assertTrue(farms.activeActorIds().isEmpty());
        assertTrue(this.core.inventory.transfers.isEmpty());
    }

    @Test
    void fieldCellsFarBelowTheVillageAreLeftOnceItHasSomeNearItsHeight() {
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        assertEquals(3, farms.fieldCells("village-a"));
        // A plot built seventy blocks below (live 2026-11-13, Greenhollow) is adopted and then left out.
        final VillagerFarmCell below = new VillagerFarmCell(this.west.worldId(), this.west.x(), this.west.y() - 70, this.west.z());
        farms.adopt("village-a", List.of(below), VillagerCropKind.WHEAT);
        farms.observe("village-a", this.world.world(), this.world.location(8.0D, 64.0D, 0.0D));
        assertEquals(3, farms.fieldCells("village-a"), "nobody is sent to the far cell");
        assertEquals(3, farms.nearFieldCells("village-a"));

        // A village with no field near its height keeps the far ones.
        farms.observe("village-a", this.world.world(), this.world.location(8.0D, 134.0D, 0.0D));
        assertEquals(4, farms.fieldCells("village-a"), "all four, the adopted one among them");
        assertEquals(0, farms.nearFieldCells("village-a"));
    }

    private VillagerFarmWorkCoordinator farms(final VillagerVillageFeatureCatalog features) {
        return this.farms(features, java.util.logging.Logger.getLogger("test"));
    }

    private VillagerFarmWorkCoordinator farms(final VillagerVillageFeatureCatalog features, final java.util.logging.Logger logger) {
        for (VillagerFarmCell cell : List.of(this.west, this.middle, this.east)) {
            this.world.set(cell.x(), cell.y(), cell.z(), Material.FARMLAND);
        }
        final VillagerFarmPlotSurvey survey = new VillagerFarmPlotSurvey(
            (w, center, radius) -> List.of(this.world.location(0.0D, 64.0D, 3.0D)),
            (w, cell) -> this.field.getOrDefault(cell, new VillagerFarmPlotSurvey.FieldState(false, false, Optional.empty(), false))
        );
        final VillagerFarmWorkCoordinator farms = new VillagerFarmWorkCoordinator(
            this.core.worldActions, this.core.inventory,
            this.core.capabilities, this.core.workOutcomes(), survey, features, Instant::now,
            farmer -> this.capped, this.claimed::add, logger
        );
        farms.observe("village-a", this.world.world(), this.world.location(8.0D, 64.0D, 0.0D));
        return farms;
    }

    private VillagerFarmWorkCoordinator.FarmSummary tick(final VillagerFarmWorkCoordinator farms, final long tick) {
        return farms.tick(tick, VillagerResidentViews.capture(tick, this.farmer), Set.of(), Set.of(), true);
    }

    private void openGates() {
        this.core.capabilities.enable(ActorCapability.BLOCK_BREAKING);
        this.core.capabilities.enable(ActorCapability.ITEM_ON_BLOCK_USE);
        this.core.capabilities.enable(ActorCapability.ITEM_PICKUP);
    }

    private WorldActionDrop drop(final ItemKey item, final int amount) {
        return new WorldActionDrop(UUID.randomUUID(),
            ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(this.farmer.snapshot()).orElseThrow(),
            this.farmer.world().getUID(), item, amount);
    }

    private void harvested(final VillagerFarmCell cell) {
        this.harvested(cell, List.of(this.drop(WHEAT, 1)));
    }

    private void harvested(final VillagerFarmCell cell, final List<WorldActionDrop> drops) {
        for (var drop : drops) {
            this.located(org.bukkit.entity.Item.class, drop.entityId(), this.world.location(cell.x()+0.5, 64, 1.5));
            this.located(org.bukkit.entity.LivingEntity.class, drop.bodyId(), this.farmer.position());
        }
        this.field.put(cell, open());
        final var request = this.core.worldActions.last();
        this.core.worldActions.receipts.put(request.requestId(), new WorldActionReceipt(request.requestId(),
            request.actorId(), request.kind(), request.target(), request.expectedBlockKey(), "minecraft:air",
            Map.of(), "field-test", Instant.EPOCH, drops));
        this.core.worldActions.complete();
    }

    /** Places the original loaded native subject at its current feet for this farm pass. */
    private <T extends org.bukkit.entity.Entity> void located(final Class<T> type, final UUID id, final Location feet) {
        this.located(type, id, feet, new org.bukkit.util.Vector(), true);
    }

    private <T extends org.bukkit.entity.Entity> void located(final Class<T> type, final UUID id, final Location feet,
                                                             final org.bukkit.util.Vector velocity, final boolean onGround) {
        final T entity = type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (proxy, method, args) -> switch (method.getName()) {
                case "getUniqueId" -> id;
                case "getLocation" -> feet;
                case "getWidth" -> 0.6D;
                case "isValid", "canPlayerPickup" -> true;
                case "getTicksLived" -> this.dropAge;
                case "isOnGround" -> onGround;
                case "getVelocity" -> velocity;
                case "hasLineOfSight" -> !this.occluded.contains(((org.bukkit.entity.Entity) args[0]).getUniqueId());
                default -> throw new AssertionError(method.getName());
            }));
        this.world.entities.put(id, entity);
    }

    /** Records the seed Core planted on a cell and ends the planting. */
    private void planted(final VillagerFarmCell cell) {
        this.field.put(cell, new VillagerFarmPlotSurvey.FieldState(true, false, Optional.of(VillagerCropKind.WHEAT), false));
        this.core.inventory.carry(
            this.farmer.actorId(), SEEDS.value(), this.core.inventory.count(this.farmer.actorId(), SEEDS.value()) - 1
        );
        this.core.worldActions.complete();
    }

    private VillagerFarmCell cell(final int x) {
        return new VillagerFarmCell(this.world.worldId(), x, 63, 0);
    }

    private VillagerFarmCell cellAt(final WorldActionRequest request) {
        return this.cell((int) Math.floor(request.target().x()));
    }

    private static VillagerFarmPlotSurvey.FieldState ripe() {
        return new VillagerFarmPlotSurvey.FieldState(true, false, Optional.of(VillagerCropKind.WHEAT), true);
    }

    private static VillagerFarmPlotSurvey.FieldState open() {
        return new VillagerFarmPlotSurvey.FieldState(true, true, Optional.empty(), false);
    }

    @Test
    void withoutAHoeBareSoilIsNoWorkSoTheRipeCellIsWhereItGoes() {
        this.openGates();
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:wheat_seeds", 8);
        // Two bare cells and one ripe: with seed and no hoe the session is at the ripe one, not at the bare ones.
        this.field.put(this.west, trampled());
        this.field.put(this.middle, trampled());
        this.field.put(this.east, ripe());
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        assertEquals(1, this.tick(farms, 1L).started());
        final WorldActionRequest first = this.core.worldActions.last();
        assertEquals(WorldActionKind.BREAK_BLOCK, first.kind());
        assertEquals(2.5D, first.target().x(), "the ripe cell");
    }

    @Test
    void theOnDutyGuardKeepsItsHarvestUntilItLosesTheStandIn() {
        this.openGates();
        this.field.put(this.middle, ripe());
        final var guard = VillagerResidentViews.view(
            this.world, 8, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
        final var other = VillagerResidentViews.view(
            this.world, 12, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.RETURNING_HOME, false);
        final var capture = VillagerResidentViews.capture(1L, guard, other);
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        final var selector = new VillagerEdgeStandIns(java.util.logging.Logger.getLogger("test"));
        selector.tick(capture, Set.of(), Set.of(), village -> farms.nearFieldCells(village) > 0);
        assertEquals(Map.of(guard.villageKey(), guard.actorId()), selector.standIns());

        farms.harvestStandIns(selector.standIns());
        assertEquals(1, farms.tick(1L, capture, Set.of(), Set.of(), true).started());
        assertEquals(Set.of(guard.actorId()), farms.activeActorIds());
        final var harvest = this.core.worldActions.last();
        assertEquals(guard.actorId(), harvest.actorId());
        assertEquals(WorldActionKind.BREAK_BLOCK, harvest.kind());
        assertEquals(this.middle.x() + 0.5D, harvest.target().x());
        assertEquals(guard.snapshot().ownerKey(), harvest.authorization().ownerKey());

        farms.tick(2L, capture, Set.of(), Set.of(), true);
        assertEquals(Set.of(guard.actorId()), farms.activeActorIds(), "the guard keeps its accepted harvest");
        this.core.worldActions.complete();
        farms.harvestStandIns(Map.of());
        farms.tick(3L, capture, Set.of(), Set.of(), false);
        assertFalse(farms.activeActorIds().contains(guard.actorId()), "a guard no longer standing in returns to duty");
    }

    @Test
    void aHarvestStandInStartsAtARipeCellOrSowsTilledOnesButTillsNothing() {
        this.openGates();
        final VillagerResidentView shepherd = VillagerResidentViews.view(
            this.world, 8, "shepherd", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.inventory.carry(shepherd.actorId(), "minecraft:wheat_seeds", 8);
        this.core.inventory.carry(shepherd.actorId(), "minecraft:stone_hoe", 1);
        this.field.put(this.west, trampled());
        this.field.put(this.middle, trampled());
        this.field.put(this.east, trampled());
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        // The farmer is kept out, as one at the edge is; the shepherd beside it is nobody's farmer.
        final Set<ai.epic.core.api.actor.ActorId> edge = Set.of(this.farmer.actorId());
        assertEquals(0, farms.tick(1L, VillagerResidentViews.capture(1L, this.farmer, shepherd), edge, Set.of(), true).started());

        farms.harvestStandIns(Map.of(shepherd.villageKey(), shepherd.actorId()));
        assertEquals(0, farms.tick(2_000L, VillagerResidentViews.capture(2_000L, this.farmer, shepherd), edge, Set.of(), true).started(),
            "bare dirt is tilled by a farmer, never by a stand-in, hoe or no hoe");

        // Minds, 2026-11-13: Fallowmere's 8 open cells waited unsown while its only farmer was at the edge.
        this.field.put(this.middle, open());
        assertEquals(1, farms.tick(4_000L, VillagerResidentViews.capture(4_000L, this.farmer, shepherd), edge, Set.of(), true).started(),
            "a cell already tilled is sown with the seed it carries");
        assertEquals(Set.of(shepherd.actorId()), farms.activeActorIds());

        // A ripe cell is a stand-in's work as before.
        this.field.put(this.middle, ripe());
        final VillagerFarmWorkCoordinator again = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        again.harvestStandIns(Map.of(shepherd.villageKey(), shepherd.actorId()));
        assertEquals(1, again.tick(1L, VillagerResidentViews.capture(1L, this.farmer, shepherd), edge, Set.of(), true).started());
        assertEquals(Set.of(shepherd.actorId()), again.activeActorIds());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
    }

    @Test
    void aNeighbourHarvestsWhileRipeCellsPileUpAndTheFarmerIsTaken() {
        // Minds, as director, 2026-11-15, from the one-day watch: the savanna village ended its day with 33 ripe cells and
        // one farmer, always taken.
        this.openGates();
        final VillagerResidentView shepherd = VillagerResidentViews.view(
            this.world, 8, "shepherd", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.field.put(this.west, ripe());
        this.field.put(this.middle, ripe());
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        final Set<ai.epic.core.api.actor.ActorId> taken = Set.of(this.farmer.actorId());
        assertEquals(1, farms.tick(1L, VillagerResidentViews.capture(1L, this.farmer, shepherd), taken, Set.of(), true).started(),
            "two of three cells ripe and the farmer taken: the shepherd harvests");
        assertEquals(Set.of(shepherd.actorId()), farms.activeActorIds());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());

        final VillagerFarmWorkCoordinator free = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        assertEquals(1, free.tick(1L, VillagerResidentViews.capture(1L, this.farmer, shepherd), Set.of(), Set.of(), true).started());
        assertEquals(Set.of(this.farmer.actorId()), free.activeActorIds(), "a free farmer harvests its own field");
    }

    @Test
    void aVillageWithoutACropFarmerHasOneCivilianFarmForIt() {
        final VillagerWorldFixture village = new VillagerWorldFixture();
        final List<VillagerResidentView> residents = java.util.stream.IntStream.of(2, 4, 6)
            .mapToObj(bed -> VillagerResidentViews.view(village, bed, "cleric", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false))
            .toList();
        final VillagerResidentView miner = VillagerResidentViews.view(
            village, 8, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView guard = VillagerResidentViews.view(
            village, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, false);
        final List<VillagerResidentView> all = java.util.stream.Stream.concat(residents.stream(), java.util.stream.Stream.of(miner, guard)).toList();
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, all.toArray(VillagerResidentView[]::new));

        final List<VillagerResidentView> farming = all.stream().filter(view -> VillagerFarmWorkCoordinator.standInFarmer(view, capture)).toList();
        assertEquals(1, farming.size(), "one stand-in farmer");
        assertTrue(!VillagerCraftingRules.standInCrafter(farming.getFirst(), capture), "not the stand-in crafter");
        assertEquals("cleric", farming.getFirst().professionId(), "never the miner or a guard");

        final VillagerResidentView farmer = VillagerResidentViews.view(
            village, 12, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentCapture withFarmer = VillagerResidentViews.capture(1L,
            java.util.stream.Stream.concat(all.stream(), java.util.stream.Stream.of(farmer)).toArray(VillagerResidentView[]::new));
        assertTrue(all.stream().noneMatch(view -> VillagerFarmWorkCoordinator.standInFarmer(view, withFarmer)), "a village with a farmer has none");
    }

    @Test
    void atTheFoodCapAFarmerTillsAndSowsAndHarvestsNothingUntilTheStockFallsBack() {
        // "Keep sowing, leave ripe". Live 2026-11-29 on the test server: Stonefield held 300 food against its cap of
        // 128, and for five game days its 40 ripe cells stood and its 62 open cells stayed unsown.
        this.openGates();
        this.field.put(this.west, ripe());
        this.field.put(this.middle, open());
        this.field.put(this.east, trampled());
        this.core.inventory.carry(this.farmer.actorId(), SEEDS.value(), 3);
        this.core.inventory.carry(this.farmer.actorId(), WHEAT.value(), 100);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:stone_hoe", 1);
        this.core.actors.register(this.farmer.snapshot());
        final VillagerVillageFeatureCatalog features = new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> new Location(w, x + 0.5D, y, z + 0.5D));
        features.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 6, 64, 0)), 0L);
        final VillagerFarmWorkCoordinator farms = this.farms(features);
        this.capped = true;

        assertEquals(1, this.tick(farms, 1L).started(), "the cap stops the harvest, not the field work");
        assertEquals(VillagerCropKind.TRAMPLED_SOIL, this.core.worldActions.last().expectedBlockKey(), "it tills first");
        this.field.put(this.east, open());
        this.core.worldActions.complete();
        for (long tick = 2L; tick < 20L && !farms.activeActorIds().isEmpty(); tick++) {
            this.tick(farms, tick);
            if (!farms.activeActorIds().isEmpty()) {
                assertEquals(VillagerCropKind.FARMLAND, this.core.worldActions.last().expectedBlockKey(), "then it sows");
                this.planted(this.cellAt(this.core.worldActions.last()));
            }
        }
        assertTrue(farms.activeActorIds().isEmpty());
        assertEquals(3, this.core.worldActions.submissions.size(), "one till and two sowings");
        assertTrue(this.core.worldActions.submissions.stream().noneMatch(action -> action.kind() == WorldActionKind.BREAK_BLOCK),
            "the ripe cell waits in the field");
        assertTrue(this.core.inventory.transfers.isEmpty(), "and nothing more goes into the chests");
        assertTrue(this.field.get(this.west).harvestable());

        // Below the resume line the storehouse stock accepts food again, and the farmer harvests.
        this.capped = false;
        assertEquals(1, this.tick(farms, 30L + VillagerFarmWorkCoordinator.SESSION_COOLDOWN_TICKS).started());
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());
        assertEquals(this.west.x() + 0.5D, this.core.worldActions.last().target().x());
    }

    @Test
    void aNamedHelperKeepsTheHarvestWhenAFarmerComesFreeUntilItHasHarvested() {
        // Live 2026-11-29 on the test server: a helper was named and let go 53 times in two hours, each time within seconds, as its
        // village's farmer came free between two jobs, and no helper harvested.
        this.openGates();
        final List<String> said = new java.util.ArrayList<>();
        final java.util.logging.Logger logger = saying(said);
        final VillagerResidentView shepherd = VillagerResidentViews.view(
            this.world, 8, "shepherd", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.field.put(this.west, ripe());
        this.field.put(this.middle, ripe());
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null), logger);
        farms.physicalState(this.core.state);
        // The shepherd is named while it is still getting out of bed, so it has not reached the field yet.
        this.core.state.poses.put(shepherd.actorId(), ai.epic.core.api.state.ActorPose.SLEEPING);
        this.core.state.poses.put(this.farmer.actorId(), ai.epic.core.api.state.ActorPose.SLEEPING);
        final Set<ai.epic.core.api.actor.ActorId> taken = Set.of(this.farmer.actorId());
        assertEquals(0, farms.tick(1L, VillagerResidentViews.capture(1L, this.farmer, shepherd), taken, Set.of(), true).started());
        assertEquals(1L, said.stream().filter(line -> line.contains(" helps harvest village village-a's 2 ripe cells")).count(), said.toString());

        // The farmer comes free between two jobs: the helper keeps the harvest it was named for.
        assertEquals(0, farms.tick(11L, VillagerResidentViews.capture(11L, this.farmer, shepherd), Set.of(), Set.of(), true).started());
        assertTrue(said.stream().noneMatch(line -> line.contains("harvest needs no helper now")), said.toString());
        this.core.state.poses.remove(shepherd.actorId());
        assertEquals(1, farms.tick(21L, VillagerResidentViews.capture(21L, this.farmer, shepherd), Set.of(), Set.of(), true).started());
        assertEquals(shepherd.actorId(), this.core.worldActions.last().actorId(), "the helper harvests");
        assertEquals(WorldActionKind.BREAK_BLOCK, this.core.worldActions.last().kind());

        // Once it has harvested it is let go as before: a farmer is free.
        for (long tick = 22L; tick < 40L && farms.activeActorIds().contains(shepherd.actorId()); tick++) {
            this.field.put(this.cellAt(this.core.worldActions.last()), open());
            this.core.worldActions.complete();
            farms.tick(tick, VillagerResidentViews.capture(tick, this.farmer, shepherd), Set.of(shepherd.actorId()), Set.of(), true);
        }
        assertFalse(farms.activeActorIds().contains(shepherd.actorId()));
        farms.tick(41L, VillagerResidentViews.capture(41L, this.farmer, shepherd), Set.of(), Set.of(), true);
        assertEquals(1L, said.stream().filter(line -> line.contains("harvest needs no helper now: a farmer is free")).count(), said.toString());
        assertEquals(1L, said.stream().filter(line -> line.contains(" helps harvest ")).count(), "named once, let go once");
    }

    @Test
    void aVillageAtItsFoodCapNamesNoHarvestHelperAndLetsItsHelperGo() {
        // "Keep sowing, leave ripe": ripe crops wait at the cap, so nobody is named to harvest them.
        this.openGates();
        final VillagerResidentView shepherd = VillagerResidentViews.view(
            this.world, 8, "shepherd", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.field.put(this.west, ripe());
        this.field.put(this.middle, ripe());
        final List<String> said = new java.util.ArrayList<>();
        final VillagerFarmWorkCoordinator farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null), saying(said));
        final Set<ai.epic.core.api.actor.ActorId> taken = Set.of(this.farmer.actorId());
        this.capped = true;
        assertEquals(0, farms.tick(1L, VillagerResidentViews.capture(1L, this.farmer, shepherd), taken, Set.of(), true).started());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(said.stream().noneMatch(line -> line.contains(" helps harvest ")), "no helper is named at the cap: " + said);

        final long uncapped = 1L + VillagerFarmWorkCoordinator.IDLE_RETRY_TICKS;
        this.capped = false;
        assertEquals(1, farms.tick(uncapped, VillagerResidentViews.capture(uncapped, this.farmer, shepherd), taken, Set.of(), true).started());
        assertEquals(shepherd.actorId(), this.core.worldActions.last().actorId(), "named and at work once food is taken again");

        // The cap is reached again before the helper has harvested: it is let go, and told why once.
        this.capped = true;
        farms.tick(uncapped + 10L, VillagerResidentViews.capture(uncapped + 10L, this.farmer, shepherd), taken, Set.of(), true);
        farms.tick(uncapped + 20L, VillagerResidentViews.capture(uncapped + 20L, this.farmer, shepherd), taken, Set.of(), true);
        assertEquals(1L, said.stream().filter(line -> line.contains("harvest needs no helper now: its chests are at their food cap")).count(),
            said.toString());
    }

    /** A logger that only records its messages. */
    private static java.util.logging.Logger saying(final List<String> said) {
        final java.util.logging.Logger logger = java.util.logging.Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                said.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return logger;
    }

    @Test
    void aGroundedOriginalOutOfSightIsOfferedAgainAtTheNextHarvestInsteadOfBeingGivenUp() {
        // Live 2026-11-29 on the test server: Firholt lost 6 of 33 wheat; "Farm pickup not admitted: ... code=farm_drop_hidden" gave the
        // drop up at once, and Core refuses anyone but its farmer (break_origin_changed).
        final var farms = this.hiddenOriginalThenAnotherHarvest();
        final var hidden = this.core.worldActions.receipts.values().stream().flatMap(receipt -> receipt.breakDrops().stream())
            .findFirst().orElseThrow();
        assertEquals(0, this.core.inventory.pickupsAsked, "out of sight from where it stands now");
        assertEquals(Set.of(hidden.entityId()), farms.reservedHarvestDrops(), "kept for its farmer, and from gleaners");
        assertTrue(farms.reservesHarvestDrop(hidden.entityId()));

        // The farmer has moved on to the next crop and sees the drop from there.
        this.occluded.clear();
        this.harvested(this.west, List.of());
        this.tick(farms, 3);
        assertEquals(1, this.core.inventory.pickupsAsked, "offered again once the next harvest is done");
        assertEquals(Optional.of(hidden.entityId()), this.core.inventory.pickups.getFirst().exactItemEntity());
        assertTrue(this.core.inventory.pickups.getFirst().breakOrigin().isPresent(), "still the original break's own drop");
        assertEquals(Set.of("minecraft:farmland"), this.core.inventory.pickupStances.getFirst().forbiddenSupportKeys(),
            "the farmland-protected stance stays");
    }

    @Test
    void anOriginalPastCoresWindowIsGivenUpAsBefore() {
        this.dropAge = (int) VillagerFarmDropMemory.DROP_WINDOW_TICKS;
        final var farms = this.hiddenOriginalThenAnotherHarvest();
        assertTrue(farms.reservedHarvestDrops().isEmpty(), "after the window a merge may have revoked the farmer's authority");
        this.occluded.clear();
        this.harvested(this.west, List.of());
        this.tick(farms, 3);
        assertEquals(0, this.core.inventory.pickupsAsked);
    }

    /** Harvests the middle cell, whose one wheat lands grounded on the field out of the farmer's sight, and starts on the west one. */
    private VillagerFarmWorkCoordinator hiddenOriginalThenAnotherHarvest() {
        this.openGates();
        this.field.put(this.west, ripe());
        this.field.put(this.middle, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.world.set(0, 63, 1, Material.GRASS_BLOCK);
        this.tick(farms, 1);
        final var hidden = this.drop(WHEAT, 1);
        this.harvested(this.middle, List.of(hidden));
        this.field.put(this.middle, new VillagerFarmPlotSurvey.FieldState(true, false, Optional.of(VillagerCropKind.WHEAT), false));
        this.located(org.bukkit.entity.Item.class, hidden.entityId(), this.world.location(0.5, 64, 0.7));
        this.occluded.add(hidden.entityId());
        this.core.inventory.droppedItems.add(WHEAT);
        this.tick(farms, 2);
        assertEquals(2, this.core.worldActions.submissions.size(), "the next crop is harvested meanwhile");
        return farms;
    }

    @Test
    void aBankWhoseProtectedApproachFailedIsNotOfferedAgainThatDay() {
        // Live 2026-11-29 on the test server: the bank at 590.5,62.0,-1075.5 was chosen and failed on three days; banks are ranked by
        // straight distance, and Core's protected walk may neither jump nor cross farmland.
        this.openGates();
        this.field.put(this.west, ripe());
        final var farms = this.farms(new VillagerVillageFeatureCatalog((kind, w, x, y, z) -> null));
        this.world.set(1, 63, 0, Material.GRASS_BLOCK);
        this.world.set(-1, 63, 0, Material.GRASS_BLOCK);
        this.core.inventory.droppedItems.add(SEEDS);
        final var growing = new VillagerFarmPlotSurvey.FieldState(true, false, Optional.of(VillagerCropKind.WHEAT), false);

        this.tick(farms, 1);
        final var first = this.drop(SEEDS, 1);
        this.harvested(this.west, List.of(first));
        this.field.put(this.west, growing);
        this.located(org.bukkit.entity.Item.class, first.entityId(), this.world.location(0.5, 64, 0.5));
        this.located(org.bukkit.entity.LivingEntity.class, first.bodyId(), this.world.location(4.5, 64, 0.5));
        this.tick(farms, 2);
        assertEquals(1.5D, this.core.inventory.pickupStances.getLast().feet().x(), "the nearer bank is offered first");
        this.failSeedApproach(first, "approach_failed_no_route nav=e2cca89a-0bb3-448c-b4f5-2ae4aba2468d first=protected_ground_footing_at_1.0_63.0_0.0");
        this.tick(farms, 3);
        assertEquals(-0.5D, this.core.inventory.pickupStances.getLast().feet().x(), "the other bank for the same original");
        this.core.inventory.completePickup(1);
        for (long tick = 4L; tick < 20L && !farms.activeActorIds().isEmpty(); tick++) {
            this.tick(farms, tick);
        }
        assertTrue(farms.activeActorIds().isEmpty());

        // The same cell is harvested again later that day: the bank that failed is passed over from the start.
        this.field.put(this.west, ripe());
        final long later = 20L + VillagerFarmWorkCoordinator.SESSION_COOLDOWN_TICKS;
        assertEquals(1, this.tick(farms, later).started());
        final var second = this.drop(SEEDS, 1);
        this.harvested(this.west, List.of(second));
        this.field.put(this.west, growing);
        this.located(org.bukkit.entity.Item.class, second.entityId(), this.world.location(0.5, 64, 0.5));
        this.located(org.bukkit.entity.LivingEntity.class, second.bodyId(), this.world.location(4.5, 64, 0.5));
        this.tick(farms, later + 1L);
        assertEquals(3, this.core.inventory.pickupStances.size());
        assertEquals(-0.5D, this.core.inventory.pickupStances.getLast().feet().x(), "not the bank that failed today");
        assertEquals(Set.of("minecraft:farmland"), this.core.inventory.pickupStances.getLast().forbiddenSupportKeys());

        // Both banks named as failed leave none; the next day the first is offered again.
        final var item = VillagerCoreApiFixture.position(0.5, 64, 0.5);
        final Location feet = this.world.location(4.5, 64, 0.5);
        assertTrue(VillagerFieldPickup.choose(feet, 0.6, item, List.of(VillagerCoreApiFixture.position(1.5, 64, 0.5),
            VillagerCoreApiFixture.position(-0.5, 64, 0.5))).isEmpty());
        assertEquals(1.5D, VillagerFieldPickup.choose(feet, 0.6, item, Optional.empty()).orElseThrow().feet().x());
    }

    private static VillagerFarmPlotSurvey.FieldState trampled() {
        return new VillagerFarmPlotSurvey.FieldState(false, true, Optional.empty(), false, true);
    }
}
