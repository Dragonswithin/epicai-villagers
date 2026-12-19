package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.mannequin.MannequinBodyState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerParkedBodies}: a place with and without vitals survives a new store over
 * the same file, a forgotten entry is gone after the next save, and a file of an unknown schema or with an
 * unreadable entry fails the load; kept vitals become Core's body state as they were, or brought within what
 * Core accepts, each change named; fire, air and status effects are kept and given back too (Core API 2.119).
 */
final class VillagerParkedBodiesTest {
    @Test
    void placesAndVitalsSurviveAReloadAndAForgottenOneIsGone(@TempDir final Path directory) throws IOException {
        final Path file = directory.resolve(VillagerParkedBodies.FILE_NAME);
        final UUID ida = UUID.randomUUID();
        final UUID rhys = UUID.randomUUID();
        final WorldPosition shaft = new WorldPosition(UUID.randomUUID(), "minecraft:overworld", 40.5D, 31.0D, -12.5D, 90.0F, 0.0F);
        final WorldPosition road = new WorldPosition(shaft.worldId(), "minecraft:overworld", -1200.0D, 70.0D, 400.0D, 0.0F, 0.0F);
        final VillagerParkedBodies store = VillagerParkedBodies.load(file);
        store.keep(ida, new VillagerParkedBodies.Body("Ida", shaft,
            Optional.of(new VillagerParkedBodies.Vitals(13.0D, 20.0D, 0.0D, 5, 0.5F, 2.25F, 0,
                ai.epic.core.api.mannequin.MannequinBodyState.FULL_AIR, List.of()))));
        store.keep(rhys, new VillagerParkedBodies.Body("Rhys", road, Optional.empty()));
        final UUID wren = UUID.randomUUID();
        store.keep(wren, new VillagerParkedBodies.Body("Wren", shaft, Optional.of(new VillagerParkedBodies.Vitals(
            9.0D, 20.0D, 0.0D, 12, 2.0F, 1.0F, 140, 85, List.of(
                new VillagerParkedBodies.Effect("minecraft:poison", 1, 300, false),
                new VillagerParkedBodies.Effect("minecraft:water_breathing", 0, ai.epic.core.api.mannequin.MannequinEffect.INFINITE, true))))));
        store.save();

        final VillagerParkedBodies reloaded = VillagerParkedBodies.load(file);
        assertEquals(List.of(ida, rhys, wren), reloaded.identities());
        assertEquals(store.entry(ida), reloaded.entry(ida));
        assertEquals(store.entry(wren), reloaded.entry(wren), "fire, air and effects kept too");
        assertEquals(store.entry(rhys), reloaded.entry(rhys));

        reloaded.forget(ida);
        reloaded.save();
        assertEquals(List.of(rhys, wren), VillagerParkedBodies.load(file).identities());
    }

    @Test
    void keptVitalsAreGivenAsTheyWereOrBroughtWithinWhatCoreAccepts() {
        final VillagerParkedBodies.Vitals hungry = new VillagerParkedBodies.Vitals(13.0D, 20.0D, 2.0D, 5, 1.5F, 3.25F, 0,
            ai.epic.core.api.mannequin.MannequinBodyState.FULL_AIR, List.of());
        assertEquals(new ai.epic.core.api.mannequin.MannequinBodyState(13.0D, 2.0D, 5, 1.5F, 3.25F, 0, MannequinBodyState.FULL_AIR, java.util.List.of()), hungry.bodyState());
        assertTrue(hungry.adjusted().isEmpty());

        // Parked at no health, with values Core would refuse: no ensure fails for them, and nothing is healed or fed.
        final VillagerParkedBodies.Vitals refused = new VillagerParkedBodies.Vitals(0.0D, 20.0D, -1.0D, 25, 30.0F, 50.0F, 0,
            ai.epic.core.api.mannequin.MannequinBodyState.FULL_AIR, List.of());
        assertEquals(new ai.epic.core.api.mannequin.MannequinBodyState(
            VillagerParkedBodies.Vitals.LEAST_HEALTH, 0.0D, 20, 20.0F, 40.0F,
            0, MannequinBodyState.FULL_AIR, java.util.List.of()), refused.bodyState());
        assertEquals(5, refused.adjusted().size());
        final VillagerParkedBodies.Vitals starving = new VillagerParkedBodies.Vitals(Double.NaN, 20.0D, 0.0D, 2, 4.0F, Float.NaN, 0,
            ai.epic.core.api.mannequin.MannequinBodyState.FULL_AIR, List.of());
        assertEquals(new ai.epic.core.api.mannequin.MannequinBodyState(VillagerParkedBodies.Vitals.LEAST_HEALTH, 0.0D, 2, 2.0F, 0.0F, 0, MannequinBodyState.FULL_AIR, java.util.List.of()),
            starving.bodyState(), "saturation never above the food");
    }

    @Test
    void fireAirAndEffectsAreGivenBackAsTheyWere() {
        // Core API 2.119: a park neither puts out a burning body, nor gives a drowning one breath, nor cures a poisoned one.
        final VillagerParkedBodies.Vitals burning = new VillagerParkedBodies.Vitals(9.0D, 20.0D, 0.0D, 12, 2.0F, 1.0F, 140, 85,
            List.of(new VillagerParkedBodies.Effect("minecraft:poison", 1, 300, false)));
        assertEquals(new ai.epic.core.api.mannequin.MannequinBodyState(9.0D, 0.0D, 12, 2.0F, 1.0F, 140, 85,
            List.of(new ai.epic.core.api.mannequin.MannequinEffect("minecraft:poison", 1, 300, false))), burning.bodyState());
        assertTrue(burning.adjusted().isEmpty());

        // Paper's negative fire count of a body not alight is no fire; an effect Core would refuse is left off and said.
        final VillagerParkedBodies.Vitals odd = new VillagerParkedBodies.Vitals(9.0D, 20.0D, 0.0D, 12, 2.0F, 1.0F, -20, -3,
            List.of(new VillagerParkedBodies.Effect("Not A Key", 0, 100, false),
                new VillagerParkedBodies.Effect("minecraft:speed", 300, 0, false)));
        assertEquals(new ai.epic.core.api.mannequin.MannequinBodyState(9.0D, 0.0D, 12, 2.0F, 1.0F, 0, 0,
            List.of(new ai.epic.core.api.mannequin.MannequinEffect("minecraft:speed", 255, 1, false))), odd.bodyState());
        assertEquals(List.of("air -3→0", "effect Not A Key left off", "effect minecraft:speed 300/0→255/1"), odd.adjusted());

        // Core's effect without end, read as the longest duration there is, is given as one without end.
        assertEquals(ai.epic.core.api.mannequin.MannequinEffect.INFINITE, VillagerParkedBodies.Effect.of(
            new ai.epic.core.api.state.StatusEffectSnapshot("minecraft:water_breathing", 0, java.time.Duration.ofSeconds(Long.MAX_VALUE),
                true, false)).durationTicks());
        assertEquals(60, VillagerParkedBodies.Effect.of(
            new ai.epic.core.api.state.StatusEffectSnapshot("minecraft:poison", 0, java.time.Duration.ofSeconds(3), false, true)).durationTicks());
    }

    @Test
    void refusesAFileItCannotTrust(@TempDir final Path directory) throws IOException {
        final Path file = directory.resolve(VillagerParkedBodies.FILE_NAME);
        assertTrue(VillagerParkedBodies.load(file).identities().isEmpty(), "no file, nothing kept");
        Files.writeString(file, "schema-version: 9\n");
        assertThrows(IOException.class, () -> VillagerParkedBodies.load(file));
        Files.writeString(file, "schema-version: 1\nresidents:\n  " + UUID.randomUUID() + ":\n    name: Ida\n    x: 1.0\n");
        assertThrows(IOException.class, () -> VillagerParkedBodies.load(file));
    }
}
