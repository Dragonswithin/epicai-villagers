package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.*;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.service.DefaultVillagerRequestService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/** Public menu demand is resident knowledge, never knowledge of a player's private possessions. */
final class VillagerPlayerPossessionPrivacyTest {
    private static final PluginKey MINDS = new PluginKey("epicai-minds");
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey CANARY = new ItemKey("minecraft:nether_star");

    @Test
    void publicMenusPricesStoreCraftAndHireIgnoreHiddenHotbarAndBackpack() {
        final Fixture f = new Fixture();
        final List<Object> before = f.menu();
        assertTrue(((VillagerPriceList) before.get(1)).buys().stream().anyMatch(line -> line.item().equals(BREAD)),
            "the resident genuinely wants food independently of what the player carries");
        f.playerContents = Map.of(BREAD, 3); // hidden hotbar contents, not selected/held or shown
        assertEquals(before, f.menu());
        f.playerContents = Map.of(CANARY, 47, BREAD, 3, new ItemKey("minecraft:diamond"), 64); // backpack
        assertEquals(before, f.menu());
        assertEquals(0, f.privateReads, "no generic public menu may inspect private player contents at all");
        assertFalse(before.toString().contains(CANARY.value()));
    }

    @Test
    void explicitRequestedTransferMayRefuseMissingItemsWithoutEnumeratingPossessions() {
        final Fixture f = new Fixture();
        final List<ExchangeLine> pay = List.of(new ExchangeLine(EMERALD, 1));
        final VillagerResidentRequest request = new VillagerResidentRequest(MINDS, f.view.actorId(),
            f.view.resident().identityId(), f.player, new VillagerRequestAction.Take(pay), 100);
        f.playerContents = Map.of(CANARY, 47, BREAD, 3);
        final var offered=f.publicApi.prepareApproval(request).value().orElseThrow();
        assertEquals(0,f.privateReads,"preparing exact owner demand must not inspect private contents");
        final var refused = f.publicApi.decideApproval(MINDS,offered.offerId(),f.player,VillagerPlayerDecision.AGREE);
        assertEquals("player_lacks_items", refused.value().orElseThrow().code());
        assertEquals(VillagerPlayerApproval.State.REFUSED,refused.value().orElseThrow().state());
        assertFalse(refused.toString().contains(CANARY.value()));
        assertEquals(VillagerRequestKind.TAKE,refused.value().orElseThrow().requestStatus().orElseThrow().kind());
        f.playerContents = Map.of(CANARY, 47, BREAD, 3, EMERALD, 1);
        final var next=f.publicApi.prepareApproval(request).value().orElseThrow();
        assertEquals(VillagerPlayerApproval.State.SUBMITTED,f.publicApi.decideApproval(MINDS,next.offerId(),f.player,VillagerPlayerDecision.AGREE).value().orElseThrow().state());
        assertEquals(3, f.privateReads,"specific approval/final acceptance may recheck only its exact requested cost");
    }

    @Test
    void consentIsCheckedBeforeEvenTheSpecificPrivatePossessionRead() {
        final Fixture f = new Fixture();
        final var refused = f.publicApi.submit(new VillagerResidentRequest(MINDS, f.view.actorId(),
            f.view.resident().identityId(), f.player,
            new VillagerRequestAction.Trade(List.of(new ExchangeLine(new ItemKey("minecraft:oak_log"), 1)), List.of(new ExchangeLine(EMERALD, 1))), 100));
        assertEquals("player_approval_required", refused.code());
        assertEquals(0, f.privateReads);
    }

    private static final class Fixture {
        private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        private final VillagerWorldFixture world = new VillagerWorldFixture();
        private final VillagerResidentView view = VillagerResidentViews.view(world, 10, "baker",
            VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        private final UUID player = UUID.randomUUID();
        private final VillagerResidentRequests desk;
        private final VillagerRequestService publicApi;
        private Map<ItemKey, Integer> playerContents = Map.of();
        private int privateReads;

        private Fixture() {
            final var capture = VillagerResidentViews.capture(1L, view);
            final var directory = new VillagerResidentDirectory();
            directory.refresh(List.of(new VillagerResidentDirectory.LiveResident(view.resident(), view.snapshot())));
            final var engagements = new VillagerEngagementRegistry();
            final var catalog = new VillagerVillageFeatureCatalog((kind, observed, x, y, z) -> world.location(x, y, z));
            final VillagerVillageFeatureCatalog.StandpointResolver resolver =
                (kind, observed, x, y, z) -> world.location(x, y, z + 1);
            final var rhythm = new VillagerDailyRhythmCoordinator(core.navigation, core.outcomes(),
                new VillagerBedEntries(core.control, core.capabilities, core.state, Logger.getLogger("test")), resolver);
            final var reporter = new VillagerActivityReporter(() -> capture, directory, engagements,
                new VillagerGuardPatrolCoordinator(core.navigation, core.outcomes(), catalog),
                new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog), rhythm,
                new VillagerReflexEpisodes(actor -> true),
                new VillagerShelterCoordinator(core.perception, core.navigation, core.outcomes(),
                    (kind, observed, x, y, z) -> null, actor -> Optional.empty()), Set::of, slot -> false);
            final var registry = new VillagerRequestRegistry(Logger.getLogger("test"));
            final var places = new VillagerRequestPlaces(catalog, resolver);
            final java.util.function.Function<UUID, Optional<org.bukkit.Location>> players =
                id -> id.equals(player) ? Optional.of(world.location(12, 64, 0.5)) : Optional.empty();
            final var runner = new VillagerRequestRunner(registry, core.navigation, core.outcomes(), core.api().trades(),
                core.workOutcomes(), core.control, core.perception, places, players, id -> true, Logger.getLogger("test"));
            final var factors = new java.util.HashMap<>(ai.epic.villagers.economy.VillagerTradeValuesFixture.FACTORS);
            factors.put(VillagerHireRule.LOAVES_KEY, 2.0D);
            factors.put(VillagerHireRule.GUARD_KEY, 2.0D);
            final var valuation = new ai.epic.villagers.economy.VillagerTradeValues.Valuation(
                ai.epic.villagers.economy.VillagerTradeValuesFixture.snapshot(
                    Map.of(EMERALD, 32.0D, BREAD, 1.0D, new ItemKey("minecraft:oak_log"), 1.0D,
                        new ItemKey("minecraft:cobblestone"), 1.0D), factors),
                ai.epic.villagers.economy.VillagerTradeValuesFixture.TERMS,
                ai.epic.villagers.economy.VillagerItemMakers.of(Map.of()));
            final var appraiser = new VillagerTradeAppraiser(() -> Optional.of(valuation));
            desk = new VillagerResidentRequests(registry, runner, new VillagerRequestPolicy(new VillagerRequestSettings(java.util.EnumSet.allOf(VillagerRequestKind.class))),
                places, () -> capture, reporter, engagements, Set::of, Set::of, VillagerDispositions::neutral,
                appraiser, core.inventory, core.perception, players, () -> 5L, Logger.getLogger("test"));
            desk.playerCarried(id -> { privateReads++; return Optional.of(playerContents); });
            core.actors.register(view.snapshot());
            try {desk.approvals(ai.epic.villagers.storage.VillagerDatabase.open(java.nio.file.Files.createTempDirectory("possession-privacy").resolve("state.db")),core.actors);}
            catch(java.io.IOException failure){throw new AssertionError(failure);}
            publicApi = new DefaultVillagerRequestService(registry, () -> Optional.of(desk), () -> true);
            core.inventory.carry(view.actorId(), "minecraft:emerald", 5);
            core.inventory.carry(view.actorId(), "minecraft:oak_log", 20);
            final Map<ItemKey, Integer> chest = Map.of(BREAD, 64, new ItemKey("minecraft:cobblestone"), 40);
            catalog.observe("village-a", world.world(), List.of(new VillagerFeatureSighting(
                VillagerVillageFeatureKind.STORAGE, world.worldId(), 12, 64, 0)), 0L);
            final VillagerStorehouse.ContentsReader contents = (observed, x, y, z) -> chest;
            final var stock = new VillagerStoreStock(catalog, contents,
                new VillagerChestReads(catalog, contents, id -> world.world(), Logger.getLogger("test")),
                (key, at) -> new VillagerReliefRule.Village(1, 0, true, chest, 0, 0, 0, false), (seller, at) -> chest);
            final var errands = new VillagerStoreErrands(core.inventory, core.workOutcomes(), stock, Logger.getLogger("test"));
            desk.store(stock, errands);
            final var crafts = new VillagerCraftOrders(stock, actor -> Map.of(), observed -> Optional.empty(),
                (crafter, at, tick) -> Optional.empty(), appraiser);
            desk.crafts(crafts, new VillagerCraftErrands(core.inventory, VillagerCraftFixture.dispatch(core),
                core.workOutcomes(), errands, crafts, observed -> Optional.empty(), Logger.getLogger("test")));
        }

        private List<Object> menu() {
            return List.of(
                publicApi.offer(MINDS, view.actorId(), player).value().orElseThrow(),
                publicApi.prices(MINDS, view.actorId(), player, EMERALD).value().orElseThrow(),
                publicApi.storePrices(MINDS, view.actorId(), player, EMERALD).value().orElseThrow(),
                publicApi.craftOffer(MINDS, view.actorId(), player, EMERALD).value().orElseThrow(),
                publicApi.hireOffer(MINDS, view.actorId(), player, EMERALD).value().orElseThrow()
            );
        }
    }
}
