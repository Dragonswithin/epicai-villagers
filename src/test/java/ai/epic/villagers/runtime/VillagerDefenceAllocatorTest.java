package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.core.api.actor.ActorId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDefenceAllocator}: every threat is met before any gets a second
 * guard, the nearest free guard goes, a fighting guard keeps its threat, and a guard beyond the
 * response radius is not sent.
 */
final class VillagerDefenceAllocatorTest {
    private static final UUID ZOMBIE = UUID.randomUUID();
    private static final UUID RAVAGER = UUID.randomUUID();

    @Test
    void meetsEveryThreatBeforeDoublingAHeavyOne() {
        final VillagerDefenceAllocator.Guard nearZombie = guard(0.0D, Optional.empty());
        final VillagerDefenceAllocator.Guard nearRavager = guard(20.0D, Optional.empty());
        final VillagerDefenceAllocator.Guard spare = guard(14.0D, Optional.empty());

        final VillagerDefenceAllocator.Allocation allocation = VillagerDefenceAllocator.allocate(
            List.of(threat(RAVAGER, 22.0D, 2), threat(ZOMBIE, 2.0D, 1)),
            List.of(nearZombie, nearRavager, spare),
            48.0D
        );

        assertEquals(Map.of(
            nearRavager.actorId(), RAVAGER, nearZombie.actorId(), ZOMBIE, spare.actorId(), RAVAGER
        ), allocation.dispatch());
        assertEquals(0, allocation.uncovered());
    }

    @Test
    void aFightingGuardKeepsItsThreatAndBusyOrFarGuardsAreNotSent() {
        final VillagerDefenceAllocator.Guard fighting = guard(1.0D, Optional.of(ZOMBIE));
        final VillagerDefenceAllocator.Guard held = new VillagerDefenceAllocator.Guard(
            new ActorId(UUID.randomUUID()), 3.0D, 64.0D, 0.0D, Optional.empty(), false,0.5D
        );
        final VillagerDefenceAllocator.Guard far = guard(200.0D, Optional.empty());

        final VillagerDefenceAllocator.Allocation allocation = VillagerDefenceAllocator.allocate(
            List.of(threat(ZOMBIE, 2.0D, 1), threat(RAVAGER, 4.0D, 2)),
            List.of(fighting, held, far),
            48.0D
        );

        assertEquals(Map.of(), allocation.dispatch());
        assertEquals(2, allocation.uncovered());
    }

    @Test void courageChoosesAmongEligibleVolunteersButCannotExtendRadiusOrMoveAnExistingFight() {
        final var cautious=new VillagerDefenceAllocator.Guard(new ActorId(UUID.randomUUID()),1,64,0,Optional.empty(),true,0.1D);
        final var brave=new VillagerDefenceAllocator.Guard(new ActorId(UUID.randomUUID()),10,64,0,Optional.empty(),true,0.9D);
        final var far=new VillagerDefenceAllocator.Guard(new ActorId(UUID.randomUUID()),80,64,0,Optional.empty(),true,1.0D);
        final var busy=new VillagerDefenceAllocator.Guard(new ActorId(UUID.randomUUID()),2,64,0,Optional.empty(),false,1.0D);
        final var answer=VillagerDefenceAllocator.allocate(List.of(threat(ZOMBIE,0,1)),List.of(cautious,brave,far,busy),48);
        assertEquals(Map.of(brave.actorId(),ZOMBIE),answer.dispatch());
        final var fighting=new VillagerDefenceAllocator.Guard(cautious.actorId(),1,64,0,Optional.of(ZOMBIE),true,0.1D);
        assertEquals(Map.of(),VillagerDefenceAllocator.allocate(List.of(threat(ZOMBIE,0,1)),List.of(fighting,brave),48).dispatch());
    }

    private static VillagerDefenceAllocator.Guard guard(final double x, final Optional<UUID> fighting) {
        return new VillagerDefenceAllocator.Guard(new ActorId(UUID.randomUUID()), x, 64.0D, 0.0D, fighting, true,0.5D);
    }

    private static VillagerDefenceAllocator.Threat threat(final UUID entityId, final double x, final int needed) {
        return new VillagerDefenceAllocator.Threat(entityId, x, 64.0D, 0.0D, needed);
    }
}
