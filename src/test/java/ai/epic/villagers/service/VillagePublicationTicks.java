package ai.epic.villagers.service;

import java.time.Duration;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Drives {@link VillagerResidentEventPublisher#maintenance()} on the calling test thread while
 * the actual village writer finishes disk work. Each assertion observes the same adoption step
 * used on a server tick. A stalled writer fails the test at a bounded deadline.
 */
final class VillagePublicationTicks {
    private VillagePublicationTicks() { }

    static void until(VillagerResidentEventPublisher publisher, BooleanSupplier observed) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        do {
            publisher.maintenance();
            if (observed.getAsBoolean()) {
                return;
            }
            Thread.sleep(5);
        } while (System.nanoTime() < deadline);
        fail("Village publication did not reach the expected condition during maintenance");
    }

    static void untilCount(VillagerResidentEventPublisher publisher, int expected) throws InterruptedException {
        until(publisher, () -> publisher.replayVillages(Optional.empty(), 256).value()
            .map(page -> page.events().size() == expected).orElse(false));
    }
}
