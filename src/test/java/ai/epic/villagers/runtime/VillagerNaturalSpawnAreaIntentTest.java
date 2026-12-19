package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.WorldPosition;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

final class VillagerNaturalSpawnAreaIntentTest {
    private static final UUID WORLD=UUID.fromString("125c0246-455c-493f-afa1-26d2a47908d5");
    private static WorldPosition at(final UUID world, final double x, final double y, final double z) {
        return new WorldPosition(world,"minecraft:overworld",x,y,z,0,0);
    }
    private static VillagerNaturalSpawnAreaIntent.Intent awake(final Map<String,WorldPosition> areas) {
        return VillagerNaturalSpawnAreaIntent.project(true,false,false,true,()->areas);
    }

    @Test
    void stoppedStatesWithdrawWithoutReadingAnyVillageOrLiveWorldSnapshot() {
        final Supplier<Map<String,WorldPosition>> unread=()->{ throw new AssertionError("stopped intent must not read a snapshot"); };
        final var disabled=VillagerNaturalSpawnAreaIntent.project(false,false,false,true,unread);
        final var parked=VillagerNaturalSpawnAreaIntent.project(true,true,false,true,unread);
        final var resting=VillagerNaturalSpawnAreaIntent.project(true,false,true,true,unread);
        final var incomplete=VillagerNaturalSpawnAreaIntent.project(true,false,false,false,unread);
        assertEquals(List.of(VillagerNaturalSpawnAreaIntent.Reason.DISABLED,VillagerNaturalSpawnAreaIntent.Reason.PARKED,
            VillagerNaturalSpawnAreaIntent.Reason.RESTING,VillagerNaturalSpawnAreaIntent.Reason.CAPTURE_INCOMPLETE),
            List.of(disabled.reason(),parked.reason(),resting.reason(),incomplete.reason()));
        for (var stopped:List.of(disabled,parked,resting,incomplete)) {
            assertTrue(stopped.withdraw());
            assertTrue(stopped.areas().isEmpty());
        }
    }

    @Test
    void canonicalMembershipPreservesActualMeanHeightAndDoesNotDecodeVillageKeyHeight() {
        final String stonefield=WORLD+":723:78:547";
        final WorldPosition mean=at(WORLD,769.654,74.53846153846153,556.423);
        final Map<String,WorldPosition> input=new LinkedHashMap<>();
        input.put(stonefield,mean);
        input.put(WORLD+":-1511:66:213",at(WORLD,-1503.056,64.444,209.833));
        final var first=awake(input);
        final Map<String,WorldPosition> reversed=new LinkedHashMap<>();
        input.entrySet().stream().toList().reversed().forEach(entry -> reversed.put(entry.getKey(),entry.getValue()));
        assertEquals(first,awake(reversed),"input iteration order must not turn the same membership into a changed payload");
        assertFalse(first.withdraw());
        assertEquals(mean,first.areas().stream().filter(area->area.reference().equals(stonefield)).findFirst().orElseThrow().anchor());
    }

    @Test
    void additionsRemovalWorldReplacementAndReturnFromRestAreFullCurrentReplacements() {
        final WorldPosition old=at(WORLD,10.25,66.875,-1329.375);
        final var initial=awake(Map.of("old",old,"other",at(WORLD,638.1,65.3,-1076.8)));
        assertEquals(2,initial.areas().size());
        final var stopped=VillagerNaturalSpawnAreaIntent.project(true,false,true,true,Map::of);
        assertTrue(stopped.withdraw());
        final UUID replacement=UUID.randomUUID();
        final var next=awake(Map.of("new",at(replacement,12,67,-1300)));
        assertEquals(1,next.areas().size());
        assertEquals(replacement,next.areas().getFirst().anchor().worldId());
        assertEquals("new",next.areas().getFirst().reference());
        assertEquals(next,awake(Map.of("new",at(replacement,12,67,-1300))),"no retained work or missed-time burst exists");
        assertTrue(awake(Map.of()).withdraw());
    }

    @Test
    void laterMutationOfCallerSnapshotCannotChangeAnAlreadyProjectedIntent() {
        final Map<String,WorldPosition> mutable=new HashMap<>(Map.of("one",at(WORLD,1,64,2)));
        final var intent=awake(mutable);
        mutable.clear();
        assertEquals(1,intent.areas().size());
        assertThrows(UnsupportedOperationException.class,()->intent.areas().clear());
        assertTrue(awake(mutable).areas().isEmpty());
    }
}
