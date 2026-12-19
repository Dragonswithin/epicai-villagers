package ai.epic.villagers.runtime;

import java.nio.file.Path;
import java.time.Duration;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;

/** Counts one real forest read method on the fixture's own thread with the test JVM's method trace. */
final class VillagerForestReadCounts {
    @FunctionalInterface
    interface Work { void run() throws Exception; }

    static long count(Path file, Class<?> owner, String method, Work work) throws Exception {
        long thread = Thread.currentThread().threadId();
        try (var recording = new Recording()) {
            recording.enable("jdk.MethodTrace").with("filter", owner.getName() + "::" + method)
                .withThreshold(Duration.ZERO).withoutStackTrace();
            recording.start();
            work.run();
            recording.stop();
            recording.dump(file);
        }
        return RecordingFile.readAllEvents(file).stream()
            .filter(event -> event.getEventType().getName().equals("jdk.MethodTrace")
                && event.getThread().getJavaThreadId() == thread)
            .map(event -> (RecordedMethod) event.getValue("method"))
            .filter(found -> found.getType().getName().equals(owner.getName()) && found.getName().equals(method))
            .count();
    }

    private VillagerForestReadCounts() {}
}
