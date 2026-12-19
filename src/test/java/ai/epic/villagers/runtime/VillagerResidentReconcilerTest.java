package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorChunkResidencyPolicy;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.ActorConduct;
import ai.epic.core.api.capability.HungerMode;
import ai.epic.core.api.capability.MobTargeting;
import ai.epic.core.api.capability.ThreatReaction;
import ai.epic.core.api.control.BedAction;
import ai.epic.core.api.mannequin.MannequinPresentation;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.population.VillagerResidentPresentation;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.population.VillagerSkinCatalog;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.role.VillagerGuardKit;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerResidentReconciler}: adoption under Core's presentation name
 * (but not of a body population fill is still recording), bed-aware hold release, residency,
 * presentation and role conduct (both applied again when a same-role replacement takes the body; the configured mob targeting included), and
 * phases, an unarmed guard sheltering in bed, off duty, until someone in its village carries a
 * weapon it could be handed; every resident's hunger paused while the villages rest; and the
 * restored bound body receiving the current catalog skin for its original character identity.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerResidentReconcilerTest {
    @Test
    void aVisitingSellerKeepsItsActualTradingViewWithoutFoundingASettlement(final VillagerDatabase database) throws Exception {
        var api=new VillagerCoreApiFixture();
        var world=new VillagerWorldFixture();
        var roster=VillagerResidentRoster.load(database);
        var slot=new VillageBedOwnerKey(world.worldId(),0,65,0,"farmer","male");
        var seller=new VillagerResident(slot,UUID.randomUUID(),"Visiting seller",VillagerScheduleKind.STANDARD,0L);
        roster.putVisitingSeller(seller);
        api.actors.register(VillagerCoreApiFixture.snapshot(seller.actorId(),slot.ownerKey(),
            VillagerCoreApiFixture.position(.5,65,.5),true,UUID.randomUUID()));
        var reconciler=new VillagerResidentReconciler(api.actors,api.mannequins,
            new VillagerResidentPresentation(VillagerSkinCatalog.load(getClass().getClassLoader())),beds(api),roster,
            new VillagerResidentDirectory(),id->world.world(),()->5L,Logger.getLogger("test"),key->false,MobTargeting.AS_VILLAGER);
        var keys=VillagerVillageKeys.load(database,Logger.getLogger("test"));
        VillagerVillageClusterSupport.keyMemory(keys);
        try {
            var duty=reconciler.reconcile(100).capture();
            assertTrue(duty.complete());
            assertTrue(duty.residents().isEmpty());
            assertTrue(duty.villages().isEmpty());
            assertTrue(keys.keyOf(slot.bedSlotKey()).isEmpty());
            var trading=reconciler.interactions(duty).byActor(seller.actorId()).orElseThrow();
            assertEquals(seller,trading.resident());
            assertTrue(trading.snapshot().bindingAvailable());
            roster.remove(slot.bedSlotKey());
            assertTrue(reconciler.interactions(duty).byActor(seller.actorId()).isEmpty());
            roster.put(seller);
            var ordinary=reconciler.reconcile(200).capture();
            assertEquals(seller,ordinary.byActor(seller.actorId()).orElseThrow().resident());
            assertTrue(ordinary.villages().containsKey(slot.bedSlotKey()));
            assertEquals(Optional.of(slot.bedSlotKey()),keys.keyOf(slot.bedSlotKey()));
        } finally { VillagerVillageClusterSupport.keyMemory(VillagerVillageClusterSupport.KeyMemory.NONE); }
    }


    @Test
    void restoresTheSameForesterWithHerCurrentSignedSkin(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(world.worldId(), -757, 70, 693, "forester", "female");
        final UUID character = UUID.fromString("2610097c-7c20-4d0d-8345-63731c089417");
        final UUID body = UUID.fromString("6b66d136-fcab-40b6-b51d-922473e3016c");
        final VillagerResident original = new VillagerResident(owner, character, "Kate", VillagerScheduleKind.STANDARD, 0L);
        VillagerResidentRoster.load(database).put(original);
        final VillagerResidentRoster restored = VillagerResidentRoster.load(database);
        core.actors.register(VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(),
            VillagerCoreApiFixture.position(-757.5D, 70.0D, 692.5D), true, body));
        final VillagerSkinCatalog current = ai.epic.villagers.population.VillagerSkinFixtures.catalog(
            "forester:male:forester-male-07", "forester:female:forester-female-06");
        final var priorSkin = current.pool("forester", "male").stream()
            .filter(entry -> entry.id().equals("forester-male-07")).findFirst().orElseThrow().skin();
        final var prior = new MannequinPresentation("Kate", Optional.of("Forester"), Optional.empty(),
            Optional.of(priorSkin), true, Optional.empty(), Optional.empty(), Optional.empty());
        core.mannequins.presentations.put(owner.ownerKey(), prior);
        final VillagerSkinCatalog.Entry expected = current.choose("forester", "female", character).orElseThrow();
        assertEquals("forester-female-06", expected.id());
        assertFalse(prior.skin().orElseThrow().equals(expected.skin()));
        final VillagerResidentReconciler reconciler = new VillagerResidentReconciler(
            core.actors, core.mannequins, new VillagerResidentPresentation(current), beds(core), restored,
            new VillagerResidentDirectory(), id -> world.world(), () -> 5L, Logger.getLogger("test"),
            key -> false, MobTargeting.AS_VILLAGER
        );

        assertEquals(1, reconciler.reconcile(100L).summary().presentationUpdated());
        assertEquals(Optional.of(expected.skin()), core.mannequins.presentations.get(owner.ownerKey()).skin());
        assertEquals(original, restored.byOwner(owner).orElseThrow());
        assertEquals(0, reconciler.reconcile(110L).summary().presentationUpdated());
    }

    @Test
    void adoptsReleasesRetainsAndPresentsResidentsThenComputesPhases(
        final VillagerDatabase database
    ) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.time(14_000L);
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillageBedOwnerKey known = new VillageBedOwnerKey(world.worldId(), 0, 64, 0, "guard", "male");
        roster.put(new VillagerResident(known, UUID.randomUUID(), "Rhys", VillagerScheduleKind.NIGHT_GUARD, 0L));
        final VillageBedOwnerKey unknown = new VillageBedOwnerKey(world.worldId(), 8, 64, 0, "baker", "female");
        final VillageBedOwnerKey dead = new VillageBedOwnerKey(world.worldId(), 16, 64, 0, "miner", "male");
        final UUID unknownEntity = UUID.randomUUID();
        core.actors.register(VillagerCoreApiFixture.snapshot(
            known.actorId(), known.ownerKey(), VillagerCoreApiFixture.position(0.5D, 64.0D, 0.5D), true,
            UUID.randomUUID(), ActorLifecycleState.HELD, ActorChunkResidencyPolicy.PLAYER_LOADED_ONLY
        ));
        core.actors.register(VillagerCoreApiFixture.snapshot(
            unknown.actorId(), unknown.ownerKey(), VillagerCoreApiFixture.position(8.5D, 64.0D, 0.5D), true, unknownEntity
        ));
        core.actors.register(VillagerCoreApiFixture.snapshot(
            dead.actorId(), dead.ownerKey(), null, false, UUID.randomUUID()
        ));
        core.mannequins.presentations.put(
            unknown.ownerKey(), new MannequinPresentation(
                "Mabel", Optional.empty(), Optional.empty(), Optional.empty(), true, Optional.empty(),
                Optional.empty(), Optional.empty()
            )
        );
        final VillagerResidentDirectory index = new VillagerResidentDirectory();
        final VillagerResidentReconciler reconciler = new VillagerResidentReconciler(
            core.actors, core.mannequins, VillagerResidentPresentation.withoutSkins(), beds(core), roster, index,
            id -> world.world(), () -> 5L, Logger.getLogger("test"), owner -> false, MobTargeting.AS_VILLAGER
        );

        final VillagerResidentReconciler.Result result = reconciler.reconcile(100L);

        final VillagerResidentReconciler.ReconciliationSummary summary = result.summary();
        assertTrue(summary.listingComplete());
        assertEquals(3, summary.managed());
        assertEquals(1, summary.unbound());
        assertEquals(1, summary.adopted());
        assertEquals(1, summary.released());
        assertEquals(1, summary.residencyUpdated());
        assertEquals(2, summary.presentationUpdated());
        assertEquals(0, summary.deferred());
        assertEquals("Mabel", roster.byOwner(unknown).orElseThrow().identityName());
        assertEquals(Boolean.FALSE, core.control.holds.get(known.actorId()));
        assertEquals(ActorChunkResidencyPolicy.CORE_TICKETS, core.actors.residencyUpdates.get(known.actorId()));
        assertEquals("Rhys", core.mannequins.presentations.get(known.ownerKey()).displayName());
        assertEquals("Guard", core.mannequins.presentations.get(known.ownerKey()).secondaryText().orElseThrow());
        assertTrue(index.residentForActor(unknown.actorId()).isPresent());
        assertEquals(ThreatReaction.GUARD, core.actors.conducts.get(known.actorId()).threatResponse().reaction());
        assertFalse(core.actors.conducts.get(known.actorId()).threatResponse().answerPlayerStrikes());
        assertEquals(HungerMode.PLAYER_PARITY, core.actors.conducts.get(known.actorId()).hunger());
        assertEquals(MobTargeting.AS_VILLAGER, core.actors.conducts.get(known.actorId()).mobTargeting());
        assertEquals(ThreatReaction.FLEE, core.actors.conducts.get(unknown.actorId()).threatResponse().reaction());
        assertFalse(core.actors.conducts.get(unknown.actorId()).threatResponse().answerPlayerStrikes());
        assertFalse(core.actors.conducts.get(unknown.actorId()).threatResponse().fightsWhenCornered());
        assertTrue(core.actors.conducts.get(known.actorId()).threatResponse().fightsWhenCornered());
        assertEquals(0.5D, core.actors.healings.get(known.actorId()).emergencyHealthFraction());
        assertFalse(core.actors.healings.containsKey(unknown.actorId()));
        assertEquals(VillagerGuardKit.CARRIED_WEAPONS.size(), core.actors.weaponChoices.get(known.actorId()).carriedWeapons().size());
        assertFalse(core.actors.weaponChoices.containsKey(unknown.actorId()));
        assertEquals(HungerMode.PLAYER_PARITY, core.actors.conducts.get(unknown.actorId()).hunger());
        assertEquals(MobTargeting.AS_VILLAGER, core.actors.conducts.get(unknown.actorId()).mobTargeting());

        final VillagerResidentCapture capture = result.capture();
        assertTrue(capture.complete());
        assertEquals(2, capture.residents().size());
        final VillagerResidentView guard = capture.byActor(known.actorId()).orElseThrow();
        assertEquals(VillagerDailyPhase.ACTIVE, guard.phase());
        assertTrue(guard.onDuty());
        assertEquals(guard.villageKey(), capture.byActor(unknown.actorId()).orElseThrow().villageKey());
        assertFalse(capture.byActor(unknown.actorId()).orElseThrow().onDuty());
        assertEquals(1, capture.villages().size());
        assertEquals(2, capture.villages().values().iterator().next().homesteads().size());

        final VillagerResidentReconciler.ReconciliationSummary second = reconciler.reconcile(200L).summary();
        assertEquals(0, second.presentationUpdated());
        assertEquals(0, second.adopted());

        roster.put(new VillagerResident(known, UUID.randomUUID(), "Thea", VillagerScheduleKind.NIGHT_GUARD, 0L));
        final VillagerResidentReconciler.ReconciliationSummary replaced = reconciler.reconcile(300L).summary();
        assertEquals(1, replaced.presentationUpdated());
        assertEquals("Thea", core.mannequins.presentations.get(known.ownerKey()).displayName());

        core.actors.healings.remove(known.actorId());
        roster.put(new VillagerResident(known, UUID.randomUUID(), "Ines", VillagerScheduleKind.NIGHT_GUARD, 0L));
        reconciler.reconcile(400L);
        assertEquals(0.5D, core.actors.healings.get(known.actorId()).emergencyHealthFraction());
    }

    @Test
    void aVillageKeepsItsKeyWhileTheResidentWhoseBedNamesItIsDead(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillageBedOwnerKey first = new VillageBedOwnerKey(world.worldId(), 0, 64, 0, "guard", "male");
        final VillageBedOwnerKey second = new VillageBedOwnerKey(world.worldId(), 8, 64, 0, "baker", "female");
        roster.put(new VillagerResident(first, UUID.randomUUID(), "Rhys", VillagerScheduleKind.NIGHT_GUARD, 0L));
        roster.put(new VillagerResident(second, UUID.randomUUID(), "Mabel", VillagerScheduleKind.STANDARD, 0L));
        core.actors.register(VillagerCoreApiFixture.snapshot(first.actorId(), first.ownerKey(), null, false, UUID.randomUUID()));
        core.actors.register(VillagerCoreApiFixture.snapshot(
            second.actorId(), second.ownerKey(), VillagerCoreApiFixture.position(8.5D, 64.0D, 0.5D), true, UUID.randomUUID()
        ));
        final VillagerResidentReconciler reconciler = new VillagerResidentReconciler(
            core.actors, core.mannequins, VillagerResidentPresentation.withoutSkins(), beds(core), roster,
            new VillagerResidentDirectory(), id -> world.world(), () -> 5L, Logger.getLogger("test"), owner -> false, MobTargeting.AS_PLAYER
        );

        final VillagerResidentCapture capture = reconciler.reconcile(100L).capture();

        assertEquals(1, capture.residents().size());
        assertEquals(first.bedSlotKey(), capture.byActor(second.actorId()).orElseThrow().villageKey());
        assertEquals(4.5D, capture.byActor(second.actorId()).orElseThrow().villageCenter().getX(), 1.0E-9D);
    }

    @Test
    void anUnarmedGuardSheltersAtHomeUntilAWeaponIsAtHandInItsVillage(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillageBedOwnerKey guard = new VillageBedOwnerKey(world.worldId(), 0, 64, 0, "guard", "male");
        final VillageBedOwnerKey carpenter = new VillageBedOwnerKey(world.worldId(), 8, 64, 0, "carpenter", "female");
        roster.put(new VillagerResident(guard, UUID.randomUUID(), "Rhys", VillagerScheduleKind.DAY_GUARD, 0L));
        roster.put(new VillagerResident(carpenter, UUID.randomUUID(), "Mabel", VillagerScheduleKind.STANDARD, 0L));
        core.actors.register(VillagerCoreApiFixture.snapshot(
            guard.actorId(), guard.ownerKey(), VillagerCoreApiFixture.position(0.5D, 64.0D, 0.5D), true, UUID.randomUUID()
        ));
        core.actors.register(VillagerCoreApiFixture.snapshot(
            carpenter.actorId(), carpenter.ownerKey(), VillagerCoreApiFixture.position(8.5D, 64.0D, 0.5D), true, UUID.randomUUID()
        ));
        final UUID maker = roster.byOwner(carpenter).orElseThrow().identityId();
        final var obligations = new VillagerObligations(new VillagerObligationStore(database), () -> 0L, Logger.getLogger("test"));
        final var sword = new ItemKey("minecraft:wooden_sword");
        core.inventory.carry(carpenter.actorId(), sword.value(), 1);
        obligations.receiving(new ExchangeRequestId(UUID.randomUUID()), VillagerRequestId.random(), maker, UUID.randomUUID(),
            List.of(new VillagerObligations.Line(sword, 1, VillagerObligationStore.Purpose.MATERIAL)));
        obligations.settle(id -> VillagerObligations.Settled.MOVED, identity -> Optional.of(core.inventory.counts.get(carpenter.actorId())));
        final var inventory = new VillagerObligationReads(obligations).inventory(core.inventory,
            actor -> actor.equals(carpenter.actorId()) ? Optional.of(maker) : Optional.empty());
        final VillagerResidentReconciler reconciler = new VillagerResidentReconciler(
            core.actors, core.mannequins, VillagerResidentPresentation.withoutSkins(), beds(core), roster,
            new VillagerResidentDirectory(), id -> world.world(), () -> 5L, Logger.getLogger("test"), owner -> false,
            MobTargeting.AS_PLAYER, actor -> VillagerRuntimeHost.nightReady(inventory, actor),
            actor -> VillagerRuntimeHost.armed(inventory, actor)
        );
        world.time(6_000L);

        final VillagerResidentView sheltering = reconciler.reconcile(100L).capture().byActor(guard.actorId()).orElseThrow();
        assertEquals(VillagerDailyPhase.SLEEPING, sheltering.phase(), "unarmed, it keeps to its bed");
        assertTrue(!sheltering.onDuty());

        core.inventory.carry(carpenter.actorId(), sword.value(), 2);
        final VillagerResidentView handedOne = reconciler.reconcile(200L).capture().byActor(guard.actorId()).orElseThrow();
        assertEquals(VillagerDailyPhase.ACTIVE, handedOne.phase(), "a weapon at hand in its village wakes it for the hand-over");
        assertTrue(handedOne.onDuty());

        core.inventory.carry(carpenter.actorId(), sword.value(), 1);
        assertEquals(VillagerDailyPhase.SLEEPING, reconciler.reconcile(300L).capture().byActor(guard.actorId()).orElseThrow().phase(),
            "only the player's reserved sword remains");
        core.inventory.unreadable.add(guard.actorId());
        assertEquals(VillagerDailyPhase.ACTIVE, reconciler.reconcile(400L).capture().byActor(guard.actorId()).orElseThrow().phase(),
            "an unreadable guard is not newly treated as unarmed");
        assertTrue(core.inventory.aggregateReads.containsKey(guard.actorId()));
        assertTrue(core.inventory.aggregateReads.containsKey(carpenter.actorId()));
        assertTrue(core.inventory.snapshotReads.isEmpty());
    }

    @Test
    void incompleteListingYieldsAnIncompleteCapture(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        core.actors.listingFails = true;
        final VillagerResidentReconciler reconciler = new VillagerResidentReconciler(
            core.actors, core.mannequins, VillagerResidentPresentation.withoutSkins(), beds(core),
            VillagerResidentRoster.load(database),
            new VillagerResidentDirectory(), id -> null, () -> 0L,
            Logger.getLogger("test"),
            owner -> false,
            MobTargeting.AS_PLAYER
        );

        final VillagerResidentReconciler.Result result = reconciler.reconcile(1L);

        assertFalse(result.capture().complete());
        assertFalse(result.summary().listingComplete());
        assertEquals("actor_registry_not_ready", result.summary().code());
    }

    @Test
    void leavesASleeperHeldWakesALyingStrayAndReleasesARouteHold(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        core.capabilities.enable(ActorCapability.BED_USE);
        core.control.bedUseSupported = true;
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.time(18_000L);
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillageBedOwnerKey sleeper = new VillageBedOwnerKey(world.worldId(), 0, 64, 0, "baker", "male");
        final VillageBedOwnerKey stray = new VillageBedOwnerKey(world.worldId(), 8, 64, 0, "potter", "female");
        final VillageBedOwnerKey arrived = new VillageBedOwnerKey(world.worldId(), 16, 64, 0, "mason", "male");
        roster.put(new VillagerResident(sleeper, UUID.randomUUID(), "Ash", VillagerScheduleKind.STANDARD, 0L));
        roster.put(new VillagerResident(stray, UUID.randomUUID(), "Bree", VillagerScheduleKind.STANDARD, 0L));
        roster.put(new VillagerResident(arrived, UUID.randomUUID(), "Cole", VillagerScheduleKind.STANDARD, 0L));
        core.state.poses.put(stray.actorId(), ai.epic.core.api.state.ActorPose.SLEEPING);
        for (VillageBedOwnerKey owner : java.util.List.of(sleeper, stray, arrived)) {
            core.actors.register(VillagerCoreApiFixture.snapshot(
                owner.actorId(), owner.ownerKey(), VillagerCoreApiFixture.position(owner.bedX() + 0.5D, 64.0D, 0.5D), true,
                UUID.randomUUID(), ActorLifecycleState.HELD, ActorChunkResidencyPolicy.CORE_TICKETS
            ));
        }
        final VillagerBedEntries beds = beds(core);
        final VillagerResidentView sleeperView = VillagerResidentViews.view(
            world, 0, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false
        );
        beds.enter(sleeperView, 1L);
        core.control.finishBed(core.control.lastBedRequestId(), ai.epic.core.api.control.ControlState.COMPLETED, "sleeping_in_bed");
        beds.advance(sleeperView, 2L, true);
        final VillagerResidentReconciler reconciler = new VillagerResidentReconciler(
            core.actors, core.mannequins, VillagerResidentPresentation.withoutSkins(), beds, roster, new VillagerResidentDirectory(),
            id -> world.world(), () -> 5L, Logger.getLogger("test"), owner -> false, MobTargeting.AS_PLAYER
        );

        final VillagerResidentReconciler.ReconciliationSummary summary = reconciler.reconcile(10L).summary();

        assertEquals(2, summary.released());
        assertEquals(BedAction.WAKE, core.control.bedRequests.getLast().action());
        assertEquals(stray.actorId(), core.control.bedRequests.getLast().actorId());
        assertEquals(2, core.control.bedRequests.size());
        assertEquals(java.util.Map.of(arrived.actorId(), false), core.control.holds);
    }

    @Test
    void leavesABodyPopulationFillIsStillRecordingToPopulationFill(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillageBedOwnerKey filling = new VillageBedOwnerKey(world.worldId(), 8, 64, 0, "baker", "female");
        core.actors.register(VillagerCoreApiFixture.snapshot(
            filling.actorId(), filling.ownerKey(), VillagerCoreApiFixture.position(8.5D, 64.0D, 0.5D), true, UUID.randomUUID()
        ));
        core.mannequins.presentations.put(
            filling.ownerKey(), new MannequinPresentation(
                "Mabel", Optional.empty(), Optional.empty(), Optional.empty(), true, Optional.empty(),
                Optional.empty(), Optional.empty()
            )
        );
        final VillagerResidentReconciler reconciler = new VillagerResidentReconciler(
            core.actors, core.mannequins, VillagerResidentPresentation.withoutSkins(), beds(core), roster,
            new VillagerResidentDirectory(), id -> world.world(), () -> 5L, Logger.getLogger("test"), filling::equals,
            MobTargeting.AS_PLAYER
        );

        final VillagerResidentReconciler.ReconciliationSummary summary = reconciler.reconcile(100L).summary();

        assertEquals(0, summary.adopted());
        assertEquals(0, summary.deferred());
        assertEquals(0, roster.size());
    }

    @Test
    void pausesEveryResidentsHungerWhileTheVillagesRestAndResumesIt(final VillagerDatabase database) throws Exception {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        final VillageBedOwnerKey baker = new VillageBedOwnerKey(world.worldId(), 0, 64, 0, "baker", "female");
        roster.put(new VillagerResident(baker, UUID.randomUUID(), "Mabel", VillagerScheduleKind.STANDARD, 0L));
        core.actors.register(VillagerCoreApiFixture.snapshot(
            baker.actorId(), baker.ownerKey(), VillagerCoreApiFixture.position(0.5D, 64.0D, 0.5D), true, UUID.randomUUID()
        ));
        final VillagerResidentReconciler reconciler = new VillagerResidentReconciler(
            core.actors, core.mannequins, VillagerResidentPresentation.withoutSkins(), beds(core), roster,
            new VillagerResidentDirectory(), id -> world.world(), () -> 5L, Logger.getLogger("test"), owner -> false,
            MobTargeting.AS_VILLAGER
        );
        reconciler.reconcile(100L);
        assertEquals(HungerMode.PLAYER_PARITY, core.actors.conducts.get(baker.actorId()).hunger());

        assertTrue(reconciler.pauseHunger(true));
        assertFalse(reconciler.pauseHunger(true));
        reconciler.reconcile(200L);
        assertEquals(HungerMode.STATIC, core.actors.conducts.get(baker.actorId()).hunger());

        assertTrue(reconciler.pauseHunger(false));
        reconciler.reconcile(300L);
        assertEquals(HungerMode.PLAYER_PARITY, core.actors.conducts.get(baker.actorId()).hunger());
    }

    private static VillagerBedEntries beds(final VillagerCoreApiFixture core) {
        return new VillagerBedEntries(core.control, core.capabilities, core.state, Logger.getLogger("test"));
    }
}
