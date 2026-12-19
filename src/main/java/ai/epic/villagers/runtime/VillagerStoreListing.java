package ai.epic.villagers.runtime;

/** The store's price projection: actual fetchable stock and its existing shared food floor. */
final class VillagerStoreListing {
    private VillagerStoreListing() { }
    static VillagerTradeAppraiser.Trader project(final VillagerStoreStock stock, final VillagerResidentView view,
        final VillagerTradeAppraiser.Trader trader, final VillagerReliefRule.Village village) {
        final var available=stock.fetchable(view,trader.carried());
        return new VillagerTradeAppraiser.Trader(trader.professionId(),available,VillagerStoreStock.foodFloor(village,available),
            trader.shrewdness(),trader.source(),trader.toward(),trader.hunger());
    }
}
