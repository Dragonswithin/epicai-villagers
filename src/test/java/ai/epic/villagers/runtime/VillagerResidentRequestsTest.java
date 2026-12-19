package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerPlaceOption;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerRequestKind;
import ai.epic.villagers.api.VillagerRequestOffer;
import ai.epic.villagers.api.VillagerRequestPlace;
import ai.epic.villagers.api.VillagerRequestState;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerResidentRequests}: a submission is refused for the wrong character,
 * an absent player, another plugin's live request, other Villagers work holding the resident, or
 * items the resident does not carry; an
 * accepted request releases a Villagers greeting and supersedes the same holder's running request;
 * only the holder cancels; an offer places every kind and lists the places with labels; and a trade
 * is refused {@code price_too_low} by the rule its quote reads, with prices behind the same gate.
 */
final class VillagerResidentRequestsTest {
    private static final PluginKey MINDS = new PluginKey("epicai-minds");
    private static final PluginKey OTHER = new PluginKey("other-plugin");

    final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    final VillagerWorldFixture world = new VillagerWorldFixture();
    final VillagerResidentView baker = VillagerResidentViews.view(
        this.world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 14, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.baker, this.farmer);
    final UUID player = UUID.randomUUID();
    final Map<UUID, Location> online = new HashMap<>();
    private final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();
    private final VillagerRequestRegistry registry = new VillagerRequestRegistry(Logger.getLogger("test"));
    final VillagerResidentRequests desk;
    private final VillagerDailyRhythmCoordinator rhythm;
    private Set<ai.epic.core.api.actor.ActorId> busy = Set.of();
    /** Whether Core's trades accept exchanges and refuse every cancel as committing. */
    private boolean exchangesCommit;
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observed, x, y, z) -> new Location(observed, x, y, z)
    );

    private final ai.epic.villagers.storage.VillagerDatabase database;

    VillagerResidentRequestsTest() throws Exception {
        this.online.put(this.player, this.world.location(12.0D, 64.0D, 0.5D));
        final VillagerVillageFeatureCatalog catalog = this.catalog;
        final VillagerVillageFeatureCatalog.StandpointResolver resolver = (kind, observed, x, y, z) -> new Location(observed, x, y, z + 1);
        final VillagerResidentDirectory directory = new VillagerResidentDirectory();
        directory.refresh(List.of(
            new VillagerResidentDirectory.LiveResident(this.baker.resident(), this.baker.snapshot()),
            new VillagerResidentDirectory.LiveResident(this.farmer.resident(), this.farmer.snapshot())
        ));
        this.rhythm = new VillagerDailyRhythmCoordinator(this.core.navigation, this.core.outcomes(),
            new VillagerBedEntries(this.core.control, this.core.capabilities, this.core.state, Logger.getLogger("test")), resolver);
        final VillagerActivityReporter reporter = new VillagerActivityReporter(
            () -> this.capture, directory, this.engagements,
            new VillagerGuardPatrolCoordinator(this.core.navigation, this.core.outcomes(), catalog),
            new VillagerFeatureRoamCoordinator(this.core.navigation, this.core.outcomes(), catalog),
            this.rhythm,
            new VillagerReflexEpisodes(actorId -> true),
            new VillagerShelterCoordinator(this.core.perception, this.core.navigation, this.core.outcomes(),
                (kind, observed, x, y, z) -> null, actorId -> Optional.empty()),
            Set::of, slot -> false
        );
        final VillagerRequestPlaces places = new VillagerRequestPlaces(catalog, resolver);
        final java.util.function.Function<UUID, Optional<Location>> players = id -> Optional.ofNullable(this.online.get(id));
        final VillagerRequestRunner runner = new VillagerRequestRunner(
            this.registry, this.core.navigation, this.core.outcomes(), this.trades(), this.core.workOutcomes(),
            this.core.control, this.core.perception, places, players, id -> true, Logger.getLogger("test")
        );
        this.desk = new VillagerResidentRequests(
            this.registry, runner, new VillagerRequestPolicy(VillagerRequestSettings.DEFAULTS), places, () -> this.capture,
            reporter, this.engagements, Set::of, () -> VillagerRuntimeHost.busyForRequests(this.busy, this.rhythm.walkingHome()), ai.epic.villagers.api.VillagerDispositions::neutral,
            VillagerTradeAppraiserTest.appraiser(), this.core.inventory,
            this.core.perception, players, () -> 5L, Logger.getLogger("test")
        );
        this.core.actors.register(this.baker.snapshot());this.core.actors.register(this.farmer.snapshot());
        this.database = ai.epic.villagers.storage.VillagerDatabase.open(java.nio.file.Files.createTempDirectory("villagers-request-tests").resolve("state.db"));
        this.desk.approvals(database,this.core.actors);
    }

    @Test
    void refusesTheWrongCharacterAnAbsentPlayerAndItemsNotCarried() {
        assertEquals("identity_mismatch", this.submit(new VillagerResidentRequest(
            MINDS, this.baker.actorId(), UUID.randomUUID(), this.player, new VillagerRequestAction.Follow(), 100)).code());
        assertEquals("player_not_online", this.submit(this.request(MINDS, UUID.randomUUID(), new VillagerRequestAction.Follow())).code());
        final ApiResult<VillagerRequestId> gift = this.submit(this.request(MINDS, this.player,
            new VillagerRequestAction.Give(List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 1)))));
        assertEquals(ApiOutcome.CONFLICT, gift.outcome());
        assertEquals("item_not_carried", gift.code());
        assertEquals("kind_disabled", this.submit(this.request(MINDS, this.player, new VillagerRequestAction.Defend())).code());
        assertEquals("place_unknown", this.submit(this.request(MINDS, this.player,
            new VillagerRequestAction.GoTo(new VillagerRequestPlace.Resident(UUID.randomUUID())))).code());
        assertEquals("place_unknown", this.submit(this.request(MINDS, this.player,
            new VillagerRequestAction.Lead(new VillagerRequestPlace.Resident(UUID.randomUUID())))).code());
        // A lead keeps the maintainer's height band: the village's well thirty blocks up the hill is out of reach for it.
        this.catalog.observe("village-a", this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 20, 94, 0)), 0L);
        assertEquals("place_out_of_reach", this.submit(this.request(MINDS, this.player,
            new VillagerRequestAction.Lead(new VillagerRequestPlace.Feature(ai.epic.villagers.api.VillagerVillageFeatureKind.MEETING_WELL)))).code());
        this.busy = Set.of(this.baker.actorId());
        assertEquals("resident_busy", this.submit(this.request(MINDS, this.player, new VillagerRequestAction.Follow())).code());
        assertEquals("resident_busy", this.desk.offer(MINDS, this.baker.actorId(), this.player).value().orElseThrow()
            .unavailable().get(VillagerRequestKind.FOLLOW));
        assertTrue(this.registry.activeActorIds().isEmpty());
    }

    @Test
    void hostBusyWiringAdmitsAnActualWalkHomeAndKeepsOtherWorkUnavailable() {
        final VillagerResidentView returning = new VillagerResidentView(this.baker.resident(), this.baker.snapshot(),
            this.baker.world(), this.baker.position(), VillagerDailyPhase.RETURNING_HOME, false,
            this.baker.villageKey(), this.baker.villageCenter());
        this.capture = VillagerResidentViews.capture(2L, returning, this.farmer);
        assertEquals(1, this.rhythm.tick(2L, this.capture, Set.of(), Set.of()).homeTripsStarted());
        assertEquals(Set.of(this.baker.actorId()), this.rhythm.walkingHome());
        // As in the host after its pass: both an unfinished daily walk and another resident's work are driven.
        this.busy = Set.of(this.baker.actorId(), this.farmer.actorId());

        assertTrue(this.desk.offer(MINDS, this.baker.actorId(), this.player).value().orElseThrow()
            .available().contains(VillagerRequestKind.FOLLOW));
        assertEquals("resident_busy", this.desk.offer(MINDS, this.farmer.actorId(), this.player).value().orElseThrow()
            .unavailable().get(VillagerRequestKind.FOLLOW));
        assertEquals("resident_busy", this.submit(new VillagerResidentRequest(MINDS, this.farmer.actorId(),
            this.farmer.resident().identityId(), this.player, new VillagerRequestAction.Follow(), 100)).code());
        assertEquals(ApiOutcome.ACCEPTED,
            this.submit(this.request(MINDS, this.player, new VillagerRequestAction.Follow())).outcome());
        assertEquals(Set.of(this.baker.actorId(), this.farmer.actorId()), this.busy,
            "a request's exemption must not change the host snapshot used by other owners");
    }

    @Test
    void anAcceptedRequestReleasesAGreetingAndSupersedesTheHoldersOwnRequest() {
        this.engagements.engage(new VillagerEngagementRequest(
            VillagerOwnership.PLUGIN_KEY, this.baker.actorId(), VillagerPlayerGreetings.REASON, 100, Optional.of(this.player)
        ), 1L);

        final ApiResult<VillagerRequestId> follow = this.submit(this.request(MINDS, this.player, new VillagerRequestAction.Follow()));
        assertEquals(ApiOutcome.ACCEPTED, follow.outcome());
        assertTrue(this.engagements.activeFor(this.baker.actorId()).isEmpty());
        assertEquals("resident_requested",
            this.submit(this.request(OTHER, this.player, new VillagerRequestAction.Stay())).code());

        final VillagerRequestId stay = this.submit(this.request(MINDS, this.player, new VillagerRequestAction.Stay()))
            .value().orElseThrow();
        assertEquals(VillagerRequestState.CANCELLED, this.registry.status(follow.value().orElseThrow()).orElseThrow().state());
        assertEquals("superseded", this.registry.status(follow.value().orElseThrow()).orElseThrow().outcomeCode());

        assertEquals(ApiOutcome.UNAUTHORIZED, this.desk.cancel(OTHER, stay).outcome());
        assertEquals(VillagerRequestState.CANCELLED, this.desk.cancel(MINDS, stay).value().orElseThrow().state());
        assertEquals(ApiOutcome.NOT_FOUND, this.desk.cancel(MINDS, VillagerRequestId.random()).outcome());
    }

    @Test
    void anOfferPlacesEveryKindAndListsPlacesWithLabels() {
        final VillagerRequestOffer offer = this.desk.offer(MINDS, this.baker.actorId(), this.player).value().orElseThrow();

        assertEquals(List.of(VillagerRequestKind.FOLLOW, VillagerRequestKind.STAY, VillagerRequestKind.COME_HERE,
            VillagerRequestKind.GO_TO, VillagerRequestKind.GIVE, VillagerRequestKind.LEAD,
            VillagerRequestKind.CRAFT_TO_ORDER,
            VillagerRequestKind.HIRE, VillagerRequestKind.PLANT, VillagerRequestKind.PLACE), offer.available());
        assertEquals(Map.of(VillagerRequestKind.TAKE, "kind_disabled", VillagerRequestKind.FIGHT, "kind_disabled",
            VillagerRequestKind.DEFEND, "kind_disabled",VillagerRequestKind.TRADE,"merchant_unavailable",
            VillagerRequestKind.SELL_FROM_STORE,"merchant_unavailable"), offer.unavailable());
        assertEquals(List.of(
            new VillagerPlaceOption(new VillagerRequestPlace.Home(), "home"),
            new VillagerPlaceOption(new VillagerRequestPlace.Resident(this.farmer.resident().identityId()), "Resident14 the farmer")
        ), offer.places());
        assertEquals(this.baker.resident().identityId(), offer.identityId());

        final VillagerRequestOffer far = this.desk.offer(MINDS, this.baker.actorId(), UUID.randomUUID()).value().orElseThrow();
        assertEquals("player_not_online", far.unavailable().get(VillagerRequestKind.FOLLOW));
    }

    @Test
    void aTradeIsJudgedByTheQuotesRuleAndPricesShareItsGate() {
        final ItemKey bread = new ItemKey("minecraft:bread");
        final ItemKey emerald = new ItemKey("minecraft:emerald");
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 40);
        final List<ExchangeLine> loaves = List.of(new ExchangeLine(bread, 32));
        final List<ExchangeLine> cheap = List.of(new ExchangeLine(new ItemKey("minecraft:cobblestone"), 1));
        final List<ExchangeLine> fair = List.of(new ExchangeLine(emerald, 1));

        final ai.epic.villagers.api.VillagerTradeQuote quote = this.desk.quotes().quote(this.baker.actorId(), this.player, loaves, cheap)
            .value().orElseThrow();
        assertEquals("price_too_low", quote.refusal().orElseThrow());
        assertEquals(this.baker.resident().identityId(), quote.identityId());
        final ApiResult<VillagerRequestId> low = this.submit(this.trade(loaves, cheap));
        assertEquals(ApiOutcome.UNAVAILABLE, low.outcome());
        assertEquals("merchant_unavailable", low.code());
        assertTrue(this.desk.quotes().quote(this.baker.actorId(), this.player, loaves, fair).value().orElseThrow().acceptable());
        assertEquals("merchant_unavailable",this.submit(this.trade(loaves, fair)).code());
        assertEquals("player_approval_required",this.desk.submit(this.trade(loaves,fair)).code());

        final ai.epic.villagers.api.VillagerPriceList list = this.desk.quotes().prices(this.baker.actorId(), this.player, emerald)
            .value().orElseThrow();
        assertEquals(36, list.sells().getFirst().available(), "a baker keeps four loaves");
        assertEquals("currency_unpriced", this.desk.quotes().prices(this.baker.actorId(), this.player, new ItemKey("minecraft:poppy")).code());
        final UUID absent = UUID.randomUUID();
        assertEquals("player_not_online", this.desk.quotes().quote(this.baker.actorId(), absent, loaves, fair).code());
        assertEquals("player_not_online", this.desk.quotes().prices(this.baker.actorId(), absent, emerald).code());
        assertTrue(this.desk.quotes().prices(ai.epic.core.api.actor.ActorId.random(), this.player, emerald).value().isEmpty());
    }

    @Test
    void aStoreSaleIsJudgedByWhatTheChestsSpareAboveTheKeepAndByThePrice() {
        final ItemKey bread = new ItemKey("minecraft:bread");
        final ItemKey emerald = new ItemKey("minecraft:emerald");
        final List<ExchangeLine> loaves = List.of(new ExchangeLine(bread, 28));
        final List<ExchangeLine> pay = List.of(new ExchangeLine(emerald, 2));
        assertEquals("merchant_unavailable", this.submit(this.sale(loaves, pay)).code());

        final Map<ItemKey, Integer> chest = new HashMap<>(Map.of(bread, 60, new ItemKey("minecraft:cobblestone"), 64));
        final boolean[] loaded = {true};
        this.catalog.observe("village-a", this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
        final VillagerStorehouse.ContentsReader reader = new VillagerStorehouse.ContentsReader() {
            @Override
            public Map<ItemKey, Integer> contents(final org.bukkit.World chestWorld, final int x, final int y, final int z) {
                return Map.copyOf(chest);
            }

            @Override
            public boolean loaded(final org.bukkit.World chestWorld, final int x, final int y, final int z) {
                return loaded[0];
            }
        };
        // Two residents carrying no food keep 32 loaves of the chest's 60.
        final VillagerStoreStock stock = new VillagerStoreStock(this.catalog, reader,
            new VillagerChestReads(this.catalog, reader, id -> this.world.world(), Logger.getLogger("test")),
            (key, at) -> new VillagerReliefRule.Village(2, 0, true, chest, 0, 0, 0, false), (seller, at) -> Map.copyOf(chest));
        this.desk.store(stock, new VillagerStoreErrands(this.core.inventory, this.core.workOutcomes(), stock, Logger.getLogger("test")));

        final ai.epic.villagers.api.VillagerPriceList list = this.desk.quotes().storePrices(this.baker.actorId(), this.player, emerald)
            .value().orElseThrow();
        assertEquals(28, list.sells().stream().filter(terms -> terms.item().equals(bread)).findFirst().orElseThrow().available());
        assertTrue(list.buys().isEmpty(), "the store buys nothing");
        assertEquals("store_short", this.desk.quotes().storeQuote(this.baker.actorId(), this.player, List.of(new ExchangeLine(bread, 29)), pay)
            .value().orElseThrow().refusal().orElseThrow());
        assertEquals("price_too_low",this.desk.quotes().storeQuote(this.baker.actorId(),this.player,loaves,
            List.of(new ExchangeLine(new ItemKey("minecraft:cobblestone"),1))).value().orElseThrow().refusal().orElseThrow());
        assertEquals("merchant_unavailable",this.submit(this.sale(loaves, pay)).code());

        loaded[0] = false;
        assertEquals("store_unread", this.desk.quotes().storePrices(this.baker.actorId(), this.player, emerald).code());
    }

    @Test
    void operatorFullStoreUnitReadKeepsTheWholeCaptureAndNeverSubmitsOrConsents() {
        final ItemKey bread=new ItemKey("minecraft:bread");
        final int[] amount={96};
        this.catalog.observe("village-a",this.world.world(),List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE,this.world.worldId(),12,64,0)),0);
        final VillagerStorehouse.ContentsReader reader=(world,x,y,z)->Map.of(bread,amount[0]);
        final var stock=new VillagerStoreStock(this.catalog,reader,
            new VillagerChestReads(this.catalog,reader,id->this.world.world(),Logger.getLogger("test")),
            (key,at)->{
                assertEquals(2,at.residents().size(),"global reserve evidence needs the actual full capture");
                return new VillagerReliefRule.Village(2,0,true,Map.of(bread,amount[0]),0,0,0,false);
            },(seller,at)->Map.of(bread,amount[0]));
        this.desk.store(stock,new VillagerStoreErrands(this.core.inventory,this.core.workOutcomes(),stock,Logger.getLogger("test")));
        final var lots=new VillagerTradeLots(this.desk,stock);
        final var full=lots.report(this.baker,this.player,this.capture,Optional.of(bread),false);
        assertTrue(full.size()<=5);
        assertTrue(full.getFirst().contains("store_service=merchant_unavailable"));
        assertTrue(full.getLast().contains("full_unit_quote_acceptable=true"));
        assertTrue(full.stream().anyMatch(line->line.contains("global_spare=64 eligible_raw=96")));
        var obligations=new VillagerObligations(new VillagerObligationStore(database),System::currentTimeMillis,Logger.getLogger("test"));
        this.desk.obligations(obligations,new VillagerObligationReads(obligations),id->Optional.of(this.baker.actorId()));
        var storehouse=new VillagerStorehouse(this.core.inventory,this.core.workOutcomes(),this.catalog,reader,
            id->ApiResult.success(List.of()),id->{},Logger.getLogger("test"));
        this.desk.installPlayerWindows(this.core.api(),()->true,Optional.empty(),Optional.of(receipt -> {}));
        this.desk.installStoreWindows(this.core.api(),()->true,database,storehouse);
        var available=lots.report(this.baker,this.player,this.capture,Optional.of(bread),false);
        assertTrue(available.getFirst().contains("store_service=available"),available.toString());
        // A player Core cannot show a native window (creative or spectator) is offered none.
        this.desk.nativeWindowPlayers(id -> false);
        assertTrue(!lots.report(this.baker,this.player,this.capture,Optional.of(bread),false).getFirst().contains("store_service=available"));
        assertEquals("merchant_unavailable",this.desk.offer(MINDS,this.baker.actorId(),this.player)
            .value().orElseThrow().unavailable().get(VillagerRequestKind.SELL_FROM_STORE));
        this.desk.nativeWindowPlayers(id -> true);
        this.busy=Set.of(this.baker.actorId());
        assertTrue(!lots.report(this.baker,this.player,this.capture,Optional.of(bread),false).getFirst().contains("store_service=available"));
        this.busy=Set.of();
        assertTrue(this.core.inventory.transfers.isEmpty());
        amount[0]=33;
        final var shortLot=lots.report(this.baker,this.player,this.capture,Optional.of(bread),false);
        assertTrue(shortLot.getLast().contains("full_unit_ready=false quote=not_checked"));
        assertTrue(shortLot.stream().anyMatch(line->line.contains("eligible_spare=1")));
        assertTrue(lots.report(this.baker,this.player,this.capture,Optional.empty(),false).getFirst().contains("full_unit_items=0"));
        assertTrue(lots.report(this.baker,UUID.randomUUID(),this.capture,Optional.empty(),false).getFirst().contains("player_not_online"));
        assertTrue(lots.report(this.baker,this.player,VillagerResidentCapture.incomplete(5),Optional.empty(),false).getFirst().contains("resident_capture_incomplete"));
        assertTrue(this.registry.activeActorIds().isEmpty());
        assertTrue(this.core.worldActions.submissions.isEmpty());
    }

    @Test
    void theSwapGesturesDirectTradeHoldsOnePlayerAndNothingOpensWithoutANativeMerchant() throws Exception {
        final var bread = new ItemKey("minecraft:bread");
        this.core.inventory.carry(this.baker.actorId(), bread.value(), 44);
        final UUID body = UUID.randomUUID();
        final var hold = this.desk.beginDirectTrade(this.baker.actorId(), this.player).orElseThrow();
        assertTrue(this.desk.beginDirectTrade(this.baker.actorId(), UUID.randomUUID()).isEmpty(),
            "a second player cannot take the resident during the first player's selection");
        assertTrue(this.desk.directTradeStock(this.baker.actorId(), this.baker.resident().identityId(), body, this.player,
            List.of()).isEmpty(), "no stock is listed while no native merchant can open");
        final var opened = this.desk.openDirectMerchant(this.trade(List.of(new ExchangeLine(bread, 4)),
            List.of(new ExchangeLine(new ItemKey("minecraft:emerald"), 1))), body, hold).toCompletableFuture().get();
        assertTrue(!opened.succeeded(), "the selector cannot open a sale the native merchant cannot settle");
        assertTrue(this.core.inventory.transfers.isEmpty());
        this.desk.endDirectTrade(hold);
        assertTrue(this.desk.beginDirectTrade(this.baker.actorId(), UUID.randomUUID()).isPresent(),
            "closing the selector frees the resident for the next player");
    }

    @Test
    void carriedLotsReadPersonalSurplusAndCurrentTermsWithoutOpeningOrCharging() {
        final var bread = new ItemKey("minecraft:bread");
        final var lots = new VillagerTradeLots(this.desk, null);
        this.core.inventory.carry(this.baker.actorId(),bread.value(),40);
        final var listed = lots.report(this.baker,this.player,this.capture,Optional.empty(),true);
        assertTrue(listed.stream().anyMatch(line -> line.contains("hungry=false trade=merchant_unavailable")));
        assertTrue(listed.stream().anyMatch(line -> line.contains("eligible_spare=36") && line.contains("quote=not_checked")));
        assertTrue(lots.report(this.baker,this.player,this.capture,Optional.of(bread),true).getLast().contains("reason=short_full_unit"));
        this.core.inventory.carry(this.baker.actorId(),bread.value(),44);
        final var quote = lots.report(this.baker,this.player,this.capture,Optional.of(bread),true);
        assertTrue(quote.getLast().contains("full_unit_quote_acceptable=true"), quote::toString);
        assertTrue(lots.report(this.baker,UUID.randomUUID(),this.capture,Optional.of(bread),true).getFirst().contains("player_not_online"));
        this.core.inventory.carry(this.baker.actorId(),bread.value(),4);
        assertTrue(lots.report(this.baker,this.player,this.capture,Optional.of(bread),true).getLast().contains("No current sell terms"));
        assertTrue(this.registry.activeActorIds().isEmpty());
        assertTrue(this.core.worldActions.submissions.isEmpty());
    }

    @Test
    void storePricesAdvertiseOnlyCurrentEligibleStockWithoutGivingUpGlobalReserves() {
        final ItemKey bread=new ItemKey("minecraft:bread"),emerald=new ItemKey("minecraft:emerald");
        final Map<ItemKey,Integer> total=Map.of(bread,72);
        this.catalog.observe("village-a",this.world.world(),List.of(
            new VillagerFeatureSighting(ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE,this.world.worldId(),12,64,0),
            new VillagerFeatureSighting(ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE,this.world.worldId(),14,50,0)),0);
        final int[] near={18};
        final VillagerStorehouse.ContentsReader reader=(world,x,y,z)->Map.of(bread,y==64 ? near[0] : 54);
        final var stock=new VillagerStoreStock(this.catalog,reader,
            new VillagerChestReads(this.catalog,reader,id->this.world.world(),Logger.getLogger("test")),
            (key,at)->new VillagerReliefRule.Village(2,0,true,total,0,0,0,false),(seller,at)->Map.of(bread,31));
        this.desk.store(stock,new VillagerStoreErrands(this.core.inventory,this.core.workOutcomes(),stock,Logger.getLogger("test")));
        assertEquals(18,this.desk.quotes().storePrices(this.baker.actorId(),this.player,emerald).value().orElseThrow().sells().stream()
            .filter(line->line.item().equals(bread)).findFirst().orElseThrow().available());
        near[0]=64;
        assertEquals(31,this.desk.quotes().storePrices(this.baker.actorId(),this.player,emerald).value().orElseThrow().sells().stream()
            .filter(line->line.item().equals(bread)).findFirst().orElseThrow().available(),"reachable goods do not bypass existing claims/reserves");
        near[0]=0;
        assertTrue(this.desk.quotes().storePrices(this.baker.actorId(),this.player,emerald).value().orElseThrow().sells().stream()
            .noneMatch(line->line.item().equals(bread)),"out-of-band goods alone do not produce a sale listing");
        assertTrue(this.registry.activeActorIds().isEmpty(),"a price read requests no work or consent");
    }

    @Test
    void storeQuoteRejectsUnfetchableGoodsBeforeConsentAndStillRechecksAtSubmission() {
        final ItemKey bread=new ItemKey("minecraft:bread"),emerald=new ItemKey("minecraft:emerald");
        final var goods=List.of(new ExchangeLine(bread,2));
        final var pay=List.of(new ExchangeLine(emerald,2));
        final int[] actual={64};
        final Map<ItemKey,Integer> advertised=Map.of(bread,64);
        this.catalog.observe("village-a",this.world.world(),List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE,this.world.worldId(),12,90,0)),0);
        final VillagerStorehouse.ContentsReader reader=(world,x,y,z)->Map.of(bread,actual[0]);
        final var stock=new VillagerStoreStock(this.catalog,reader,
            new VillagerChestReads(this.catalog,reader,id->this.world.world(),Logger.getLogger("test")),
            (key,at)->new VillagerReliefRule.Village(2,0,true,advertised,0,0,0,false),(seller,at)->advertised);
        this.desk.store(stock,new VillagerStoreErrands(this.core.inventory,this.core.workOutcomes(),stock,Logger.getLogger("test")));
        final var far=this.desk.quotes().storeQuote(this.baker.actorId(),this.player,goods,pay).value().orElseThrow();
        assertTrue(!far.acceptable(),"the owner must not approve a quote already outside its fetch rule");
        assertEquals("store_out_of_reach",far.refusal().orElseThrow());
        assertTrue(this.registry.activeActorIds().isEmpty(),"quoting submits no request or consent");
        this.catalog.observe("village-a",this.world.world(),List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.STORAGE,this.world.worldId(),13,76,0)),1);
        assertTrue(this.desk.quotes().storeQuote(this.baker.actorId(),this.player,goods,pay).value().orElseThrow().acceptable(),
            "the existing inclusive twelve-block height boundary is unchanged");
        actual[0]=1;
        assertEquals("merchant_unavailable",this.submit(this.sale(goods,pay)).code(),"a prior quote is never merchant consent");
        assertTrue(!this.desk.quotes().storeQuote(this.baker.actorId(),this.player,goods,pay).value().orElseThrow().acceptable(),
            "the next quote also reflects the actual shortfall despite a stale aggregate");
        assertTrue(this.registry.activeActorIds().isEmpty());
    }

    @Test
    void anOrderToACrafterIsRefusedWhereItCannotBeMade() {
        final ItemKey bread = new ItemKey("minecraft:bread");
        final ItemKey emerald = new ItemKey("minecraft:emerald");
        final VillagerResidentRequest order = new VillagerResidentRequest(
            MINDS, this.baker.actorId(), this.baker.resident().identityId(), this.player,
            new VillagerRequestAction.CraftToOrder(new ExchangeLine(bread, 2), List.of(new ExchangeLine(emerald, 1))), 100);
        assertEquals("craft_unavailable", this.submit(order).code());

        final VillagerStorehouse.ContentsReader reader = (chestWorld, x, y, z) -> Map.of();
        final VillagerStoreStock stock = new VillagerStoreStock(this.catalog, reader,
            new VillagerChestReads(this.catalog, reader, id -> this.world.world(), Logger.getLogger("test")),
            (key, at) -> new VillagerReliefRule.Village(2, 0, true, Map.of(), 0, 0, 0, false), (seller, at) -> Map.of());
        final VillagerCraftOrders crafts = new VillagerCraftOrders(stock, actorId -> Map.of(), view -> Optional.empty(),
            (crafter, at, tick) -> Optional.empty(), VillagerTradeAppraiserTest.appraiser());
        this.desk.crafts(crafts, new VillagerCraftErrands(this.core.inventory,VillagerCraftFixture.dispatch(this.core), this.core.workOutcomes(),
            new VillagerStoreErrands(this.core.inventory, this.core.workOutcomes(), stock, Logger.getLogger("test")), crafts,
            view -> Optional.empty(), Logger.getLogger("test")));

        // A baker bakes at a table, and its village has none.
        assertEquals(Optional.of("no_table"), this.desk.quotes().craftOffer(this.baker.actorId(), this.player, emerald).value().orElseThrow().unavailable());
        assertEquals("no_table", this.submit(order).code());
        assertEquals("not_a_crafter", this.desk.quotes().craftQuote(this.farmer.actorId(), this.player, new ExchangeLine(bread, 1),
            List.of(new ExchangeLine(emerald, 1))).value().orElseThrow().refusal().orElseThrow());
    }

    @Test
    void aGoToIsAcceptedWhileItsPlayerWaitsNearThePlace() {
        this.catalog.observe("village-a", this.world.world(), List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 60, 64, 0)), 0L);
        this.online.put(this.player, this.world.location(70.0D, 64.0D, 0.5D));
        assertEquals("player_too_far", this.submit(this.request(MINDS, this.player, new VillagerRequestAction.Follow())).code());
        assertEquals(ApiOutcome.ACCEPTED, this.submit(this.request(MINDS, this.player, new VillagerRequestAction.GoTo(
            new VillagerRequestPlace.Feature(ai.epic.villagers.api.VillagerVillageFeatureKind.MEETING_WELL)))).outcome(),
            "an appointment: the player waits at the well, 60 blocks from the resident");
        this.online.put(this.player, this.world.location(200.0D, 64.0D, 0.5D));
        assertEquals("player_too_far", this.submit(this.request(MINDS, this.player, new VillagerRequestAction.GoTo(
            new VillagerRequestPlace.Feature(ai.epic.villagers.api.VillagerVillageFeatureKind.MEETING_WELL)))).code());
    }

    @Test
    void aNewRequestWaitsWhileTheOneItReplacesStillSettlesItsExchange() {
        // villagers-review, 2026-11-15: stopping the old request left it committing, and accepting beside it threw.
        this.exchangesCommit = true;
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 40);
        final ApiResult<VillagerRequestId> submitted = this.submit(this.request(MINDS, this.player,
            new VillagerRequestAction.Give(List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 1)))));
        assertEquals(ApiOutcome.ACCEPTED, submitted.outcome(), submitted.code());
        final VillagerRequestId gift = submitted.value().orElseThrow();
        for (long tick = 2L; tick < 12L && !"exchanging".equals(this.registry.status(gift).orElseThrow().outcomeCode()); tick++) {
            this.desk.tick(tick, this.capture, Set.of(), Set.of());
        }
        assertEquals("exchanging", this.registry.status(gift).orElseThrow().outcomeCode());
        final ApiResult<VillagerRequestId> stay = this.submit(this.request(MINDS, this.player, new VillagerRequestAction.Stay()));
        assertEquals(ApiOutcome.CONFLICT, stay.outcome());
        assertEquals("request_committing", stay.code());
        assertEquals(VillagerRequestState.RUNNING, this.registry.status(gift).orElseThrow().state(), "the gift still settles");
    }

    @Test
    void aRequestedResidentsHungerFromTheMealChecksEndsItsRequest() {
        // villagers-review, 2026-11-15 (4, D): the meal checks skipped a requested resident, so no request of it ever ended
        // for hunger. The desk reads hunger from them and from the food bar.
        final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, this.core.inventory);
        this.desk.hunger(upkeep);
        this.core.state.food.put(this.baker.actorId(), 20);
        final VillagerRequestId follow = this.submit(this.request(MINDS, this.player, new VillagerRequestAction.Follow()))
            .value().orElseThrow();
        this.desk.tick(2L, this.capture, Set.of(), Set.of());
        assertEquals(VillagerRequestState.RUNNING, this.registry.status(follow).orElseThrow().state());
        this.core.state.food.put(this.baker.actorId(), VillagerMealBreaks.EDGE_FOOD_LEVEL);
        upkeep.tick(3L, this.capture, Map.of(), Set.of());
        this.desk.tick(3L, this.capture, Set.of(), Set.of());
        assertEquals("hungry", this.registry.status(follow).orElseThrow().outcomeCode(), "at the edge, a follow ends too");
    }

    @Test
    void aRequestEndsWhenItsResidentStarvesWithNoFoodButGoesOnWhileItCarriesSome() {
        // Minds, as director, 2026-11-15: a request is a favour, not food work; one that carries food eats and goes on.
        final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, this.core.inventory);
        this.desk.hunger(upkeep);
        this.core.state.food.put(this.baker.actorId(), VillagerMealBreaks.STARVING_FOOD_LEVEL);
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 2);
        final VillagerRequestId fed = this.submit(new VillagerResidentRequest(MINDS, this.baker.actorId(),
            this.baker.resident().identityId(), this.player, new VillagerRequestAction.Follow(), 2_000)).value().orElseThrow();
        upkeep.tick(2L, this.capture, Map.of(), Set.of());
        this.desk.tick(2L, this.capture, Set.of(), Set.of());
        assertEquals(VillagerRequestState.RUNNING, this.registry.status(fed).orElseThrow().state(), "it carries bread: it eats and goes on");

        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", -2);
        for (long tick = 100L; tick <= 1_000L && this.registry.status(fed).orElseThrow().state() == VillagerRequestState.RUNNING; tick += 100L) {
            upkeep.tick(tick, this.capture, Map.of(), Set.of());
            this.desk.tick(tick, this.capture, Set.of(), Set.of());
        }
        assertEquals("hungry", this.registry.status(fed).orElseThrow().outcomeCode(), "starving with none carried, the favour ends");
    }

    @Test
    void aHandBackIsOfferedOnceWhileThePlayerStaysNearThoughTheResidentIsBusyBetween() throws Exception {
        // villagers-review on fbe5197 (2): "near" was false for a resident not free that pass, so the offer came again.
        final VillagerObligations ledger = new VillagerObligations(new VillagerObligationStore(null), () -> 0L, Logger.getLogger("test"));
        final VillagerObligationReads reads = new VillagerObligationReads(ledger);
        reads.coreApi(this.core.api(), actorId -> Optional.of(this.baker.resident().identityId()));
        this.desk.obligations(ledger, reads, identity -> Optional.of(this.baker.actorId()));
        final ai.epic.core.api.trade.ExchangeRequestId in = new ai.epic.core.api.trade.ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(in, VillagerRequestId.random(), this.baker.resident().identityId(), this.player,
            List.of(new VillagerObligations.Line(new ItemKey("minecraft:oak_log"), 3, VillagerObligationStore.Purpose.LOAD)));
        ledger.settled(in, VillagerObligations.Settled.MOVED, identity -> Optional.of(Map.of()));
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 3);
        this.desk.tick(1L, this.capture, Set.of(), Set.of());
        final VillagerRequestId first = this.registry.liveFor(this.baker.actorId()).orElseThrow().status().requestId();
        this.desk.cancel(VillagerOwnership.PLUGIN_KEY, first);
        this.busy = Set.of(this.baker.actorId());
        this.desk.tick(1L + VillagerResidentRequests.OWED_CHECK_TICKS, this.capture, Set.of(), Set.of());
        this.busy = Set.of();
        this.desk.tick(1L + 2 * VillagerResidentRequests.OWED_CHECK_TICKS, this.capture, Set.of(), Set.of());
        assertTrue(this.registry.liveFor(this.baker.actorId()).isEmpty(), "the player stayed near: not offered again this approach");
    }

    @Test
    void aHandBackThatFailedIsOfferedAgainAfterABoundWhileThePlayerStays() throws Exception {
        // villagers-review on fbe5197 (2): after a failed hand-back it waits for the player to leave and come back, or a bound.
        final long[] now = {0L};
        final VillagerObligations ledger = new VillagerObligations(new VillagerObligationStore(null), () -> now[0], Logger.getLogger("test"));
        final VillagerObligationReads reads = new VillagerObligationReads(ledger);
        reads.coreApi(this.core.api(), actorId -> Optional.of(this.baker.resident().identityId()));
        this.desk.obligations(ledger, reads, identity -> Optional.of(this.baker.actorId()));
        final ai.epic.core.api.trade.ExchangeRequestId in = new ai.epic.core.api.trade.ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(in, VillagerRequestId.random(), this.baker.resident().identityId(), this.player,
            List.of(new VillagerObligations.Line(new ItemKey("minecraft:oak_log"), 3, VillagerObligationStore.Purpose.LOAD)));
        ledger.settled(in, VillagerObligations.Settled.MOVED, identity -> Optional.of(Map.of()));
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 3);
        this.desk.tick(1L, this.capture, Set.of(), Set.of());
        this.desk.cancel(VillagerOwnership.PLUGIN_KEY, this.registry.liveFor(this.baker.actorId()).orElseThrow().status().requestId());
        now[0] = VillagerObligations.OFFER_AGAIN_MILLIS - 1L;
        this.desk.tick(1L + VillagerResidentRequests.OWED_CHECK_TICKS, this.capture, Set.of(), Set.of());
        assertTrue(this.registry.liveFor(this.baker.actorId()).isEmpty(), "within the bound the player who stayed is not asked again");
        now[0] = VillagerObligations.OFFER_AGAIN_MILLIS;
        this.desk.tick(1L + 2 * VillagerResidentRequests.OWED_CHECK_TICKS, this.capture, Set.of(), Set.of());
        assertTrue(this.registry.liveFor(this.baker.actorId()).isPresent(), "past the bound it is offered again");
    }

    @Test
    void aHandBackKeepsTheTwelveBlockHeightBand() throws Exception {
        // villagers-review on a9789e5, and the controller's follow-up: a hand-back walk keeps the maintainer's height band (2026-11-13).
        final VillagerObligations ledger = new VillagerObligations(new VillagerObligationStore(null), () -> 0L, Logger.getLogger("test"));
        final VillagerObligationReads reads = new VillagerObligationReads(ledger);
        reads.coreApi(this.core.api(), actorId -> Optional.of(this.baker.resident().identityId()));
        this.desk.obligations(ledger, reads, identity -> Optional.of(this.baker.actorId()));
        final ai.epic.core.api.trade.ExchangeRequestId in = new ai.epic.core.api.trade.ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(in, VillagerRequestId.random(), this.baker.resident().identityId(), this.player,
            List.of(new VillagerObligations.Line(new ItemKey("minecraft:oak_log"), 3, VillagerObligationStore.Purpose.LOAD)));
        ledger.settled(in, VillagerObligations.Settled.MOVED, identity -> Optional.of(Map.of()));
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 3);
        this.online.put(this.player, this.world.location(10.0D, 64.0D + ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB + 4, 0.5D));
        this.desk.tick(1L, this.capture, Set.of(), Set.of());
        assertTrue(this.registry.liveFor(this.baker.actorId()).isEmpty(), "a player 16 blocks up, though within reach, is beyond the band");
        this.online.put(this.player, this.world.location(10.0D, 64.0D + ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB, 0.5D));
        this.desk.tick(1L + VillagerResidentRequests.OWED_CHECK_TICKS, this.capture, Set.of(), Set.of());
        assertTrue(this.registry.liveFor(this.baker.actorId()).isPresent(), "within twelve blocks of the village's height it is handed back");
    }

    @Test
    void aResidentSeenWithNoPositionStopsNoHandBack() throws Exception {
        // villagers-review on 9f0e924: the desk judges near for every captured view, and some have no position.
        final VillagerObligations ledger = new VillagerObligations(new VillagerObligationStore(null), () -> 0L, Logger.getLogger("test"));
        final VillagerObligationReads reads = new VillagerObligationReads(ledger);
        reads.coreApi(this.core.api(), actorId -> Optional.of(this.baker.resident().identityId()));
        this.desk.obligations(ledger, reads, identity -> Optional.of(this.baker.actorId()));
        final ai.epic.core.api.trade.ExchangeRequestId in = new ai.epic.core.api.trade.ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(in, VillagerRequestId.random(), this.baker.resident().identityId(), this.player,
            List.of(new VillagerObligations.Line(new ItemKey("minecraft:oak_log"), 3, VillagerObligationStore.Purpose.LOAD)));
        ledger.settled(in, VillagerObligations.Settled.MOVED, identity -> Optional.of(Map.of()));
        this.core.inventory.carry(this.baker.actorId(), "minecraft:oak_log", 3);
        this.desk.tick(1L, this.capture, Set.of(), Set.of());
        this.desk.cancel(VillagerOwnership.PLUGIN_KEY, this.registry.liveFor(this.baker.actorId()).orElseThrow().status().requestId());
        final VillagerResidentView unplaced = new VillagerResidentView(this.baker.resident(), this.baker.snapshot(), this.baker.world(), null,
            this.baker.phase(), false, this.baker.villageKey(), this.baker.villageCenter());
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> this.desk.tick(1L + VillagerResidentRequests.OWED_CHECK_TICKS,
            VillagerResidentViews.capture(2L, unplaced, this.farmer), Set.of(), Set.of()));
        this.desk.tick(1L + 2 * VillagerResidentRequests.OWED_CHECK_TICKS, this.capture, Set.of(), Set.of());
        assertTrue(this.registry.liveFor(this.baker.actorId()).isEmpty(), "near its village all along, the player is not asked again");
    }

    @Test
    void aStarvingResidentThatOwesAPlayerBreadHandsItBackButNotAtTheEdge() throws Exception {
        // villagers-review on fbe5197 (6): owed bread is not its own food, so it reads as starving, rightly; it still hands the
        // bread back rather than stand on its break where Core's reflex would eat it. At the edge it does nothing at all.
        final VillagerObligations ledger = this.owingBread();
        this.core.state.food.put(this.baker.actorId(), VillagerMealBreaks.EDGE_FOOD_LEVEL);
        this.desk.tick(2L, this.capture, Set.of(), Set.of());
        assertTrue(this.registry.liveFor(this.baker.actorId()).isEmpty(), "at the edge no hand-back is offered");
        this.core.state.food.put(this.baker.actorId(), VillagerMealBreaks.STARVING_FOOD_LEVEL);
        this.exchangesCommit = true;
        this.desk.tick(2L + VillagerResidentRequests.OWED_CHECK_TICKS, this.capture, Set.of(), Set.of());
        final VillagerRequestId handBack = this.registry.liveFor(this.baker.actorId()).orElseThrow().status().requestId();
        assertTrue(ledger.handBack(handBack), "starving short of the edge, it hands the bread back");
        this.desk.tick(3L + VillagerResidentRequests.OWED_CHECK_TICKS, this.capture, Set.of(), Set.of());
        assertEquals(VillagerRequestState.RUNNING, this.registry.status(handBack).orElseThrow().state(), "starving does not end a hand-back");
        assertEquals("exchanging", this.registry.status(handBack).orElseThrow().outcomeCode());
    }

    /** Has the baker owe the player two bread it carries, with no food of its own, starving by one meal check. */
    private VillagerObligations owingBread() throws Exception {
        final VillagerObligations ledger = new VillagerObligations(new VillagerObligationStore(null), () -> 0L, Logger.getLogger("test"));
        final VillagerObligationReads reads = new VillagerObligationReads(ledger);
        final ai.epic.core.api.EpicAiCoreApi wrapped = reads.coreApi(this.core.api(), actorId -> Optional.of(this.baker.resident().identityId()));
        this.desk.obligations(ledger, reads, identity -> Optional.of(this.baker.actorId()));
        final VillagerMealBreaks upkeep = new VillagerMealBreaks(this.core.state, wrapped.inventory());
        this.desk.hunger(upkeep);
        // As the host has it: a starving resident is busy for every owner but a hand-back.
        this.busy = Set.of(this.baker.actorId());
        this.desk.handBackBusy(Set::of);
        final ai.epic.core.api.trade.ExchangeRequestId in = new ai.epic.core.api.trade.ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(in, VillagerRequestId.random(), this.baker.resident().identityId(), this.player,
            List.of(new VillagerObligations.Line(new ItemKey("minecraft:bread"), 2, VillagerObligationStore.Purpose.LOAD)));
        ledger.settled(in, VillagerObligations.Settled.MOVED, identity -> Optional.of(Map.of()));
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 2);
        this.core.state.food.put(this.baker.actorId(), VillagerMealBreaks.STARVING_FOOD_LEVEL);
        upkeep.tick(2L, this.capture, Map.of(), Set.of());
        assertTrue(upkeep.starvingActorIds().contains(this.baker.actorId()), "the player's bread is not its food");
        return ledger;
    }

    @Test
    void whatAHungryResidentOwesIsNeverTradedForFood() throws Exception {
        // villagers-review on the starving-trade design (5): the food-work floor is read with what is owed left out.
        final VillagerObligations ledger = new VillagerObligations(new VillagerObligationStore(null), () -> 0L, Logger.getLogger("test"));
        final VillagerObligationReads reads = new VillagerObligationReads(ledger);
        final ai.epic.core.api.EpicAiCoreApi wrapped = reads.coreApi(this.core.api(), actorId -> Optional.of(this.baker.resident().identityId()));
        final ai.epic.core.api.trade.ExchangeRequestId in = new ai.epic.core.api.trade.ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(in, VillagerRequestId.random(), this.baker.resident().identityId(), this.player,
            List.of(new VillagerObligations.Line(new ItemKey("minecraft:emerald"), 5, VillagerObligationStore.Purpose.LOAD)));
        ledger.settled(in, VillagerObligations.Settled.MOVED, identity -> Optional.of(Map.of()));
        this.core.inventory.carry(this.baker.actorId(), "minecraft:emerald", 5);
        final Map<ItemKey, Integer> carried = wrapped.inventory().snapshot(this.baker.actorId()).value().orElseThrow().aggregateCounts();
        assertEquals(Optional.of("item_not_carried"), VillagerRequestPolicy.spares(List.of(new ExchangeLine(new ItemKey("minecraft:emerald"), 1)),
            carried, "baker", 0, true).map(VillagerRequestPolicy.Refusal::code), "the player's emeralds are not its to give for bread");
    }

    @Test
    void noGiftOrFavourGoesToADislikedPlayer() {
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bread", 40);
        this.desk.standings(new VillagerStandings(identity -> ai.epic.villagers.api.VillagerRelations.of(List.of(), List.of(),
            new ai.epic.villagers.api.VillagerStanding(Set.of(), Set.of(), Set.of(), Set.of(this.player)))));
        assertEquals("disliked", this.submit(this.request(MINDS, this.player,
            new VillagerRequestAction.Give(List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 1))))).code());
        assertEquals(ApiOutcome.ACCEPTED, this.submit(this.request(MINDS, this.player, new VillagerRequestAction.Follow())).outcome(),
            "a follow is no favour it refuses");
    }

    @Test
    void aPlacingGoesWhereThePlayerLookedWhenQuoted() {
        final ExchangeLine planks = new ExchangeLine(new ItemKey("minecraft:oak_planks"), 2);
        final VillagerResidentRequest placing = new VillagerResidentRequest(MINDS, this.baker.actorId(), this.baker.resident().identityId(),
            this.player, new VillagerRequestAction.Place(planks), 600);
        assertEquals("place_unavailable", this.submit(placing).code());
        this.desk.placings(new VillagerPlaceErrands(this.core.inventory, this.core.worldActions, this.core.workOutcomes(), java.time.Instant::now),
            village -> (x, z) -> false);
        final VillagerPlaceRule.Looked[] looking = {new VillagerPlaceRule.Looked(20, 63, 0, 1, 0)};
        this.desk.placePlaces().reads(id -> Optional.ofNullable(looking[0]),
            (world, x, y, z) -> Optional.of(y <= 63 ? "minecraft:grass_block" : "minecraft:air"));
        assertEquals("no_place", this.submit(placing).code(), "not quoted yet");
        assertTrue(this.desk.quotes().placeQuote(this.baker.actorId(), this.player, planks).value().orElseThrow().acceptable());
        looking[0] = null;
        assertEquals(ApiOutcome.ACCEPTED, this.submit(placing).outcome(), "the place quoted is used");
    }

    @Test
    void aPlantingIsJudgedByTheBlockThePlayerLooksAt() {
        final ItemKey sapling = new ItemKey("minecraft:oak_sapling");
        final List<ExchangeLine> own = List.of(new ExchangeLine(sapling, 1));
        final VillagerResidentRequest planting = new VillagerResidentRequest(MINDS, this.baker.actorId(), this.baker.resident().identityId(),
            this.player, new VillagerRequestAction.Plant(sapling, own), 600);
        assertEquals("plant_unavailable", this.submit(planting).code());

        final VillagerStorehouse.ContentsReader reader = (chestWorld, x, y, z) -> Map.of();
        final VillagerStoreStock stock = new VillagerStoreStock(this.catalog, reader,
            new VillagerChestReads(this.catalog, reader, id -> this.world.world(), Logger.getLogger("test")),
            (key, at) -> new VillagerReliefRule.Village(2, 0, true, Map.of(), 0, 0, 0, false), (seller, at) -> Map.of());
        this.desk.plants(new VillagerPlantErrands(this.core.inventory, this.core.worldActions, this.core.workOutcomes(),
            new VillagerStoreErrands(this.core.inventory, this.core.workOutcomes(), stock, Logger.getLogger("test")), java.time.Instant::now),
            village -> (x, z) -> x == 30);
        assertEquals("no_place", this.desk.quotes().plantQuote(this.baker.actorId(), this.player, sapling, own).value().orElseThrow().refusal().orElseThrow());

        final VillagerPlantRule.Pointed[] looking = {new VillagerPlantRule.Pointed(30, 63, 0, "minecraft:grass_block", "minecraft:air")};
        this.desk.plantPlaces().reads(id -> Optional.ofNullable(looking[0]),
            (world, x, y, z) -> Optional.of(new VillagerPlantRule.Pointed(x, y, z, "minecraft:grass_block", "minecraft:air")));
        assertEquals("place_kept_clear", this.desk.quotes().plantQuote(this.baker.actorId(), this.player, sapling, own).value().orElseThrow()
            .refusal().orElseThrow());
        assertEquals("no_place", this.submit(planting).code(), "nothing suitable was shown");

        looking[0] = new VillagerPlantRule.Pointed(20, 63, 0, "minecraft:grass_block", "minecraft:air");
        assertTrue(this.desk.quotes().plantQuote(this.baker.actorId(), this.player, sapling, own).value().orElseThrow().acceptable());
        // The player now looks at the resident to agree: the place shown at the quote is the one planted.
        looking[0] = null;
        assertEquals(ApiOutcome.ACCEPTED, this.submit(planting).outcome());
    }

    private VillagerResidentRequest sale(final List<ExchangeLine> storeGives, final List<ExchangeLine> playerGives) {
        return new VillagerResidentRequest(
            MINDS, this.baker.actorId(), this.baker.resident().identityId(), this.player,
            new VillagerRequestAction.SellFromStore(storeGives, playerGives), 100);
    }

    private VillagerResidentRequest trade(final List<ExchangeLine> residentGives, final List<ExchangeLine> playerGives) {
        return new VillagerResidentRequest(
            MINDS, this.baker.actorId(), this.baker.resident().identityId(), this.player,
            new VillagerRequestAction.Trade(residentGives, playerGives), 100);
    }

    private ApiResult<VillagerRequestId> submit(VillagerResidentRequest request) {
        if(VillagerRequestPolicy.playerGives(request.action()).isEmpty()) {return this.desk.submit(request);}
        var prepared=this.desk.prepareApproval(request);
        if(prepared.value().isEmpty()){return ApiResult.failure(prepared.outcome(),prepared.code(),prepared.message());}
        var offer=prepared.value().orElseThrow();
        var decision=this.desk.decideApproval(request.holder(),offer.offerId(),request.playerId(),ai.epic.villagers.api.VillagerPlayerDecision.AGREE);
        if(decision.value().isEmpty()){return ApiResult.failure(decision.outcome(),decision.code(),decision.message());}
        var answer=decision.value().orElseThrow();
        if(answer.state()==ai.epic.villagers.api.VillagerPlayerApproval.State.SUBMITTED&&answer.requestStatus().map(ai.epic.villagers.api.VillagerRequestStatus::live).orElse(false)) {
            return ApiResult.accepted(answer.requestId().orElseThrow());
        }
        return ApiResult.failure(ApiOutcome.CONFLICT,answer.code(),"Original approval did not submit work.");
    }

    private VillagerResidentRequest request(final PluginKey holder, final UUID playerId, final VillagerRequestAction action) {
        return new VillagerResidentRequest(
            holder, this.baker.actorId(), this.baker.resident().identityId(), playerId, action, 100);
    }

    /**
     * Core's trades: unsupported unless {@link #exchangesCommit}, when every exchange is accepted and settles as soon as it
     * starts, so a cancel is refused as committing.
     */
    private ai.epic.core.api.trade.TradeService trades() {
        return (ai.epic.core.api.trade.TradeService) java.lang.reflect.Proxy.newProxyInstance(
            ai.epic.core.api.trade.TradeService.class.getClassLoader(),
            new Class<?>[]{ai.epic.core.api.trade.TradeService.class},
            (proxy, method, arguments) -> {
                if (!this.exchangesCommit) {
                    throw new UnsupportedOperationException(method.getName());
                }
                return switch (method.getName()) {
                    case "exchange" -> ApiResult.success(((ai.epic.core.api.trade.ExchangeRequest) arguments[0]).requestId());
                    case "cancel" -> ApiResult.failure(ApiOutcome.CONFLICT, "exchange_committing", "fixture");
                    case "status" -> ApiResult.failure(ApiOutcome.NOT_FOUND, "exchange_not_found", "fixture");
                    default -> throw new UnsupportedOperationException(method.getName());
                };
            }
        );
    }
}
