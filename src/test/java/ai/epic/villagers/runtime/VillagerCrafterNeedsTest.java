package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerCrafterNeeds}: a hoe, bread and a rod are food work everywhere and a pickaxe only where the
 * plots wait on dirt, said once; a hoe, a pickaxe and a furnace are first needs.
 */
final class VillagerCrafterNeedsTest {
    @Test
    void foodWorkAndFirstNeedsByWhatAnOrderMakes() {
        final List<String> said = new ArrayList<>();
        final Logger logger = Logger.getAnonymousLogger();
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
        final VillagerCrafterNeeds needs = new VillagerCrafterNeeds(logger);
        final ActorId crafter = ActorId.random();
        final ItemKey pickaxe = new ItemKey("minecraft:wooden_pickaxe");
        assertTrue(needs.foodWork(crafter, "village-a", new ItemKey("minecraft:stone_hoe")));
        assertTrue(needs.foodWork(crafter, "village-a", new ItemKey("minecraft:bread")));
        assertTrue(needs.foodWork(crafter, "village-a", new ItemKey("minecraft:fishing_rod")));
        assertFalse(needs.foodWork(crafter, "village-a", pickaxe), "a pickaxe is no food work where nothing waits on dirt");
        needs.waitsOnDirt("village-a"::equals);
        assertTrue(needs.foodWork(crafter, "village-a", pickaxe));
        assertTrue(needs.foodWork(crafter, "village-a", pickaxe));
        assertEquals(1, said.size(), "said once: " + said);
        needs.forget(Set.of());
        needs.foodWork(crafter, "village-a", pickaxe);
        assertEquals(2, said.size(), "said again once its order ended and another came");

        assertTrue(VillagerCrafterNeeds.firstNeed(pickaxe));
        assertTrue(VillagerCrafterNeeds.firstNeed(VillagerCrafting.FURNACE));
        assertFalse(VillagerCrafterNeeds.firstNeed(new ItemKey("minecraft:bread")));
    }
}
