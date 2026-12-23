package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Proves the shared part of the AI tools over a real Unix socket. {@link ToolSocket}, {@link ToolCatalog}
 * and {@link ToolJson}: input checks, lanes, faults, limits, the private file and its life.
 * {@link ToolAccess} and {@link ToolPlans}: who may change something, and that a change happens once,
 * as planned, or not at all. A single thread named {@code server} stands in for the server thread, and
 * a number, {@code level}, for the state of a plugin. What this plugin's own operations answer is
 * proved beside them. Shared like the files it covers.
 */
final class ToolSocketTest {
    private static final Duration SHORT = Duration.ofMillis(200);

    @TempDir
    private Path folder;
    private final ExecutorService server = Executors.newSingleThreadExecutor(task -> new Thread(task, "server"));
    private final List<String> log = new CopyOnWriteArrayList<>();
    private final Logger logger = new Logger(null, null) {
        @Override
        public void log(final LogRecord entry) {
            ToolSocketTest.this.log.add(entry.getLevel() + " " + entry.getMessage() + " " + entry.getThrown());
        }
    };
    private final AtomicInteger level = new AtomicInteger(3);
    private volatile String unit = "points";

    @AfterEach
    void stopServer() {
        this.server.shutdownNow();
    }

    @Test
    void describesEachOperationWithItsInputs() throws Exception {
        try (ToolSocket _ = this.open(catalog())) {
            final Map<?, ?> result = result(this.send("{\"op\":\"describe\"}"));
            assertEquals("Demo", result.get("plugin"));
            final Map<?, ?> echo = (Map<?, ?>) ((List<?>) result.get("operations")).getFirst();
            assertEquals("echo", echo.get("name"));
            assertEquals("read", echo.get("effect"));
            final Map<?, ?> input = (Map<?, ?>) echo.get("input");
            assertEquals(List.of("text"), input.get("required"));
            assertEquals(false, input.get("additionalProperties"));
            assertEquals(List.of("text", "size", "loud", "limit"), List.copyOf(((Map<?, ?>) input.get("properties")).keySet()));
            assertEquals("/demo reload", ((Map<?, ?>) ((List<?>) result.get("commands")).getFirst()).get("usage"));
        }
    }

    @Test
    void runsEachReadOnItsLaneAndDatesTheAnswer() throws Exception {
        final Instant before = Instant.now();
        try (ToolSocket _ = this.open(catalog())) {
            final Map<?, ?> answer = this.send(call("echo", "{\"text\":\"h\\u00e9 \\ud83d\\ude00\\n\",\"loud\":true}"));
            assertFalse(Instant.parse((String) answer.get("observedAt")).isBefore(before));
            assertEquals(Map.of("text", "hé 😀\n", "loud", true, "limit", 25L, "thread", "server"), result(answer));
            assertNotEquals("server", result(this.send(call("worker", "{}"))).get("thread"));
        }
    }

    @Test
    void refusesWrongInputsAndNamesTheValidOnes() throws Exception {
        try (ToolSocket _ = this.open(catalog())) {
            this.refused("unknown_tool", "echo, worker", call("ech", "{}"));
            this.refused("invalid_input", "text is required", call("echo", "{}"));
            this.refused("invalid_input", "text is required", call("echo", "{\"text\":null}"));
            this.refused("invalid_input", "text, size, loud, limit", call("echo", "{\"text\":\"a\",\"txt\":1}"));
            this.refused("invalid_input", "1 to 256", call("echo", "{\"text\":\" \"}"));
            this.refused("invalid_input", "1 to 256", call("echo", "{\"text\":5}"));
            this.refused("invalid_input", "one of small, large", call("echo", "{\"text\":\"a\",\"size\":\"big\"}"));
            this.refused("invalid_input", "from 1 to 100", call("echo", "{\"text\":\"a\",\"limit\":101}"));
            this.refused("invalid_input", "from 1 to 100", call("echo", "{\"text\":\"a\",\"limit\":2.0}"));
            this.refused("invalid_input", "true or false", call("echo", "{\"text\":\"a\",\"loud\":\"yes\"}"));
            this.refused("invalid_input", "takes none", call("worker", "{\"a\":1}"));
            this.refused("invalid_input", "input must be an object", "{\"op\":\"call\",\"operation\":\"echo\",\"input\":[]}");
            this.refused("invalid_input", "describe, call or apply", "{\"op\":\"run\"}");
            this.refused("invalid_input", "JSON object", "[]");
        }
    }

    @Test
    void passesOnARefusalAndHidesAnUnexpectedFault() throws Exception {
        final ToolCatalog catalog = ToolCatalog.of("Demo", "1", "Faults.")
            .read("missing", "Missing", "Finds nothing.", ToolCatalog.Lane.SERVER, List.of(), input -> {
                throw new ToolFailure(ToolFailure.Code.NOT_FOUND, "No home named den");
            })
            .read("broken", "Broken", "Breaks.", ToolCatalog.Lane.WORKER, List.of(), input -> {
                throw new IllegalStateException("password=hunter2");
            })
            .read("untyped", "Untyped", "Answers with an object that has no JSON form.", ToolCatalog.Lane.SERVER, List.of(),
                input -> ToolJson.object("path", Path.of("/secret")))
            .build();
        try (ToolSocket _ = this.open(catalog)) {
            this.refused("not_found", "No home named den", call("missing", "{}"));
            assertTrue(this.log.isEmpty());
            for (final String name : List.of("broken", "untyped")) {
                final Map<?, ?> error = this.refused("failed", "server log", call(name, "{}"));
                assertFalse(error.toString().contains("hunter2") || error.toString().contains("secret"));
            }
            assertEquals(2, this.log.size());
        }
    }

    @Test
    void givesUpOnAStuckServerThreadAndNeverStartsTheReadLater() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger runs = new AtomicInteger();
        final ToolCatalog catalog = ToolCatalog.of("Demo", "1", "Counts.")
            .read("count", "Count", "Counts runs.", ToolCatalog.Lane.SERVER, List.of(),
                input -> ToolJson.object("runs", runs.incrementAndGet()))
            .build();
        this.server.execute(() -> await(release));
        try (ToolSocket _ = this.open(catalog)) {
            this.refused("busy", "server thread", call("count", "{}"));
            release.countDown();
            assertEquals(1L, result(this.send(call("count", "{}"))).get("runs"));
        }
    }

    @Test
    void limitsParallelCallsRequestsAnswersAndTheLifeOfAConnection() throws Exception {
        final CountDownLatch started = new CountDownLatch(ToolSocket.MAX_CALLS);
        final CountDownLatch release = new CountDownLatch(1);
        final ToolCatalog catalog = ToolCatalog.of("Demo", "1", "Limits.")
            .read("wait", "Wait", "Waits.", ToolCatalog.Lane.WORKER, List.of(), input -> {
                started.countDown();
                await(release);
                return Map.of();
            })
            .read("huge", "Huge", "Answers too much.", ToolCatalog.Lane.WORKER, List.of(),
                input -> ToolJson.object("text", "x".repeat(ToolSocket.MAX_ANSWER)))
            .build();
        try (ToolSocket _ = this.open(catalog);
             ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int call = 0; call < ToolSocket.MAX_CALLS; call++) {
                callers.submit(() -> this.send(call("wait", "{}")));
            }
            assertTrue(started.await(5, TimeUnit.SECONDS));
            this.refused("busy", "already running", call("wait", "{}"));
            release.countDown();
        }
        try (ToolSocket _ = this.open(catalog)) {
            this.refused("failed", "narrower filter", call("huge", "{}"));
            this.refused("invalid_input", "larger than", "{\"op\":\"" + "x".repeat(ToolSocket.MAX_REQUEST + 5000) + "\"}");
        }
        try (ToolSocket _ = ToolSocket.open(this.folder, catalog, ToolAccess.READ, this.server, this.logger, SHORT, SHORT);
             SocketChannel silent = this.connect()) {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertEquals(-1, silent.read(ByteBuffer.allocate(1))));
        }
    }

    @Test
    void keepsTheFilePrivateAndRemovesItWithoutWaitingForACall() throws Exception {
        final CountDownLatch started = new CountDownLatch(1);
        final ToolCatalog catalog = ToolCatalog.of("Demo", "1", "Hangs.")
            .read("hang", "Hang", "Never answers.", ToolCatalog.Lane.WORKER, List.of(), input -> {
                started.countDown();
                Thread.sleep(Duration.ofMinutes(1));
                return Map.of();
            })
            .build();
        final Path file = this.folder.resolve(ToolSocket.FILE_NAME);
        final ToolSocket socket = this.open(catalog);
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        try (SocketChannel caller = this.connect()) {
            caller.write(StandardCharsets.UTF_8.encode(call("hang", "{}") + "\n"));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(1), socket::close);
            assertFalse(Files.exists(file));
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> readAll(caller));
        }
        socket.close();
    }

    @Test
    void replacesWhatACrashLeftAndNothingElse() throws Exception {
        final Path file = this.folder.resolve(ToolSocket.FILE_NAME);
        try (ServerSocketChannel crashed = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            crashed.bind(UnixDomainSocketAddress.of(file));
        }
        assertTrue(Files.exists(file));
        try (ToolSocket _ = this.open(catalog())) {
            assertThrows(IOException.class, () -> this.open(catalog()));
            assertNotNull(result(this.send("{\"op\":\"describe\"}")));
        }
        Files.writeString(file, "a file that belongs to somebody");
        assertThrows(IOException.class, () -> this.open(catalog()));
        assertTrue(Files.exists(file));
    }

    @Test
    void answersNotReadyOnceThePluginIsDisabled() throws Exception {
        try (ToolSocket _ = ToolSocket.open(this.folder, catalog(), ToolAccess.READ, task -> {
            throw new IllegalStateException("Plugin attempted to register task while disabled");
        }, this.logger, SHORT, Duration.ofSeconds(5))) {
            this.refused("not_ready", "shutting down", call("echo", "{\"text\":\"a\"}"));
        }
    }

    @Test
    void readsTheOwnersChoiceAndStaysOffWhenInDoubt() throws Exception {
        for (final Object off : new Object[] {null, "off", "OFF", false}) {
            assertEquals(ToolAccess.OFF, ToolAccess.of(off, this.logger));
        }
        assertEquals(ToolAccess.READ, ToolAccess.of("read", this.logger));
        assertEquals(ToolAccess.FULL, ToolAccess.of(" Full ", this.logger));
        assertTrue(this.log.isEmpty());
        for (final Object unknown : new Object[] {"", "on", true, "everything", 1}) {
            assertEquals(ToolAccess.OFF, ToolAccess.of(unknown, this.logger));
        }
        assertEquals(5, this.log.size());
        assertThrows(IllegalArgumentException.class, () -> this.open(catalog(), ToolAccess.OFF));
        assertFalse(Files.exists(this.folder.resolve(ToolSocket.FILE_NAME)));
    }

    @Test
    void offersAndMakesChangesWithFullAccessOnly() throws Exception {
        try (ToolSocket _ = this.open(this.levels(null), ToolAccess.READ)) {
            final Map<?, ?> catalog = result(this.send("{\"op\":\"describe\"}"));
            assertEquals("read", catalog.get("access"));
            assertTrue(((String) catalog.get("accessNote")).contains("ai-tools.access: full"));
            assertEquals(1, ((List<?>) catalog.get("operations")).size());
            this.refused("forbidden", "Only the server's owner", setLevel(5));
            this.refused("forbidden", "Only the server's owner", apply("0123456789abcdef", 5));
        }
        try (ToolSocket _ = this.open(this.levels(null), ToolAccess.FULL)) {
            final Map<?, ?> catalog = result(this.send("{\"op\":\"describe\"}"));
            assertEquals("full", catalog.get("access"));
            assertFalse(catalog.containsKey("accessNote"));
            final Map<?, ?> change = (Map<?, ?>) ((List<?>) catalog.get("operations")).get(1);
            assertEquals("change", change.get("effect"));
            assertEquals(List.of("level"), ((Map<?, ?>) change.get("input")).get("required"));
        }
        assertEquals(3, this.level.get());
    }

    @Test
    void makesAChangeOnceAndOnlyAsPlanned() throws Exception {
        try (ToolSocket _ = this.open(this.levels(null), ToolAccess.FULL)) {
            final Map<?, ?> planned = result(this.send(setLevel(5)));
            assertEquals(Map.of("level", 3L), planned.get("before"));
            assertEquals("The level becomes 5 points.", planned.get("effect"));
            assertEquals("Call set_level with 3.", planned.get("undo"));
            assertEquals(false, planned.get("permanent"));
            assertTrue(Instant.parse((String) planned.get("expiresAt")).isAfter(Instant.now()));
            assertEquals(3, this.level.get());
            assertTrue(this.log.isEmpty());

            final String plan = (String) planned.get("plan");
            assertEquals(Map.of("operation", "set_level", "input", Map.of("level", 5L), "before", Map.of("level", 3L),
                "after", Map.of("level", 5L), "undo", "Call set_level with 3."), result(this.send(apply(plan, 5))));
            assertEquals(5, this.level.get());
            assertEquals(List.of("INFO An AI assistant changed something: set_level {\"level\":5}. Before: {\"level\":3}. "
                + "Now: {\"level\":5}. null"), this.log);

            this.level.set(3);
            this.refused("not_found", "applied once", apply(plan, 5));
            this.refused("invalid_input", "set_level {\"level\":5}", apply(this.plan(5), 6));
            this.refused("invalid_input", "plan must be", "{\"op\":\"apply\",\"operation\":\"set_level\",\"input\":{\"level\":5}}");
            this.refused("invalid_input", "only reads", "{\"op\":\"apply\",\"plan\":\"x\",\"operation\":\"level\"}");
            assertEquals(3, this.level.get());
        }
    }

    @Test
    void makesAChangeForGoodOnlyForACallerThatSaysSo() throws Exception {
        try (ToolSocket _ = this.open(this.levels(null), ToolAccess.FULL)) {
            final String apply = "{\"op\":\"apply\",\"operation\":\"reset\",\"plan\":\"%s\"%s}";
            for (final String agreed : List.of("", ",\"permanent\":false", ",\"permanent\":\"true\"")) {
                final Map<?, ?> planned = result(this.send(call("reset", "{}")));
                assertEquals(List.of(true, "Nothing can undo this."), List.of(planned.get("permanent"), planned.get("undo")));
                this.refused("invalid_input", "nothing was done", apply.formatted(planned.get("plan"), agreed));
                assertEquals(3, this.level.get());
            }
            final Object plan = result(this.send(call("reset", "{}"))).get("plan");
            assertEquals(Map.of("level", 0L), result(this.send(apply.formatted(plan, ",\"permanent\":true"))).get("after"));
            assertEquals(List.of("INFO An AI assistant changed something for good: reset {}. Before: {\"level\":3}. Now: {\"level\":0}."
                + " null"), this.log);
        }
    }

    @Test
    void refusesAChangeWhoseStateOrRuleMovedOn() throws Exception {
        try (ToolSocket _ = this.open(this.levels(null), ToolAccess.FULL)) {
            this.refused("refused", "is 3 already", setLevel(3));
            final String outdated = this.plan(5);
            this.level.set(4);
            this.refused("changed", "nothing was done", apply(outdated, 5));
            this.refused("not_found", "no such plan", apply(outdated, 5));
            assertEquals(4, this.level.get());
            final String other = this.plan(5);
            this.unit = "steps";
            this.refused("changed", "nothing was done", apply(other, 5));
            assertEquals(4, this.level.get());
            final String forbidden = this.plan(5);
            this.level.set(9);
            this.refused("refused", "locked", apply(forbidden, 5));
            assertEquals(9, this.level.get());
            assertTrue(this.log.isEmpty());
        }
    }

    @Test
    void neverCallsAChangeDoneThatBrokeOffOrChangedNothing() throws Exception {
        final ToolCatalog.Action breaks = () -> {
            throw new IllegalStateException("password=hunter2");
        };
        final ToolCatalog.Action nothing = () -> ToolJson.object("level", 3);
        for (final ToolCatalog.Action action : List.of(breaks, nothing)) {
            this.level.set(3);
            try (ToolSocket _ = this.open(this.levels(action), ToolAccess.FULL)) {
                assertFalse(this.refused("failed", "part of it may be done", apply(this.plan(5), 5)).toString().contains("hunter2"));
            }
        }
        assertEquals(2, this.log.size());
        assertTrue(this.log.getFirst().startsWith("WARNING A change by an AI assistant broke off: set_level {\"level\":5}. Before: "
            + "{\"level\":3}."));
    }

    @Test
    void neverSaysBusyAboutAChangeThatStarted() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final ToolCatalog.Action slow = () -> {
            Thread.sleep(SHORT.multipliedBy(3));
            return ToolJson.object("level", this.level.get());
        };
        try (ToolSocket _ = this.open(this.levels(slow), ToolAccess.FULL)) {
            assertEquals(Map.of("level", 5L), result(this.send(apply(this.plan(5), 5))).get("after"));
            final String waiting = this.plan(7);
            this.server.execute(() -> await(release));
            this.refused("busy", "nothing was done", apply(waiting, 7));
            release.countDown();
            assertEquals(5L, result(this.send(call("level", "{}"))).get("level"));
        }
    }

    @Test
    void forgetsOldPlans() throws Exception {
        final ToolCatalog.Call call = this.levels(null).prepare("set_level", Map.of("level", 5L), ToolAccess.FULL);
        final ToolPlans late = new ToolPlans(Duration.ofMillis(-1), this.logger);
        final String expired = (String) late.propose(call).get("plan");
        assertThrows(ToolFailure.class, () -> late.apply(expired, call, false));
        final ToolPlans plans = new ToolPlans(Duration.ofMinutes(1), this.logger);
        final String first = (String) plans.propose(call).get("plan");
        final String second = (String) plans.propose(call).get("plan");
        for (int more = 1; more < ToolPlans.MAX_PLANS; more++) {
            plans.propose(call);
        }
        assertThrows(ToolFailure.class, () -> plans.apply(first, call, false));
        assertEquals(3, this.level.get());
        assertEquals(5, ((Map<?, ?>) plans.apply(second, call, false).get("after")).get("level"));
    }

    @Test
    void readsAndWritesStrictJson() {
        for (final String wrong : List.of("", "{", "{\"a\":1,\"a\":2}", "{\"a\" 1}", "{a:1}", "[1,]", "[1 2]", "01", "-", "1.",
            "1e", "1e999", "nul", "\"\n\"", "\"\\x\"", "\"\\u12g4\"", "\"open", "1 1", "[".repeat(40) + "]".repeat(40))) {
            assertThrows(IllegalArgumentException.class, () -> ToolJson.read(wrong), wrong);
        }
        final String text = "{\"a\":[1,-2,2.5,true,false,null,\"\\\"\\\\\\n\\u0001\"],\"b\":{}}";
        assertEquals(text, ToolJson.write(ToolJson.read(text)));
        assertEquals("\"\\ud83d\"", ToolJson.write("\ud83d"));
        assertEquals(12345678901234567890d, ToolJson.read("12345678901234567890"));
        assertThrows(IllegalArgumentException.class, () -> ToolJson.write(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> ToolJson.write(new AtomicInteger(1)));
        assertThrows(IllegalArgumentException.class, () -> ToolJson.object("a"));
    }

    private static ToolCatalog catalog() {
        return ToolCatalog.of("Demo", "1.0", "Shows the transport.")
            .read("echo", "Echo", "Returns its inputs.", ToolCatalog.Lane.SERVER,
                List.of(ToolCatalog.Field.text("text", "Any text"),
                    ToolCatalog.Field.choice("size", "How big", List.of("small", "large")),
                    ToolCatalog.Field.flag("loud", "Louder"),
                    ToolCatalog.Field.integer("limit", "How many", 1, 100, 25)),
                input -> {
                    final Map<String, Object> answer = ToolJson.object("text", input.text("text"), "loud", input.flag("loud"),
                        "limit", input.integer("limit"), "thread", Thread.currentThread().getName());
                    if (input.text("size") != null) {
                        answer.put("size", input.text("size"));
                    }
                    return answer;
                })
            .read("worker", "Worker", "Names its thread.", ToolCatalog.Lane.WORKER, List.of(),
                input -> ToolJson.object("thread", Thread.currentThread().getName()))
            .command("/demo reload", "Reads the settings again.")
            .build();
    }

    private ToolSocket open(final ToolCatalog catalog) throws IOException {
        return this.open(catalog, ToolAccess.READ);
    }

    private ToolSocket open(final ToolCatalog catalog, final ToolAccess access) throws IOException {
        return ToolSocket.open(this.folder, catalog, access, this.server, this.logger, SHORT, Duration.ofSeconds(5));
    }

    /** A plugin whose only state is a number from 0 to 9 that locks at 9. */
    private ToolCatalog levels(final ToolCatalog.Action after) {
        return ToolCatalog.of("Demo", "1", "Has a level.")
            .read("level", "Level", "Reads the level.", ToolCatalog.Lane.SERVER, List.of(),
                input -> ToolJson.object("level", this.level.get()))
            .change("set_level", "Set the level", "Sets the level.",
                List.of(ToolCatalog.Field.integer("level", "The new level", 0, 9, 0).mandatory()), input -> {
                    final int was = this.level.get();
                    if (was == 9 || was == input.integer("level")) {
                        throw new ToolFailure(ToolFailure.Code.REFUSED,
                            was == 9 ? "The level is locked at 9" : "The level is " + was + " already");
                    }
                    return new ToolCatalog.Change("The level becomes " + input.integer("level") + " " + this.unit + ".",
                        ToolJson.object("level", was),
                        "Call set_level with " + was + ".", () -> {
                            this.level.set(input.integer("level"));
                            return after == null ? ToolJson.object("level", this.level.get()) : after.run();
                        });
                })
            .change("reset", "Reset", "Forgets the level for good.", List.of(), input -> ToolCatalog.Change.permanent(
                "The level is forgotten.", ToolJson.object("level", this.level.get()), () -> {
                    this.level.set(0);
                    return ToolJson.object("level", this.level.get());
                }))
            .build();
    }

    private String plan(final int value) throws IOException {
        return (String) result(this.send(setLevel(value))).get("plan");
    }

    private static String setLevel(final int value) {
        return call("set_level", "{\"level\":" + value + "}");
    }

    private static String apply(final String plan, final int value) {
        return "{\"op\":\"apply\",\"plan\":\"" + plan + "\",\"operation\":\"set_level\",\"input\":{\"level\":" + value + "}}";
    }

    private SocketChannel connect() throws IOException {
        final SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        channel.connect(UnixDomainSocketAddress.of(this.folder.resolve(ToolSocket.FILE_NAME)));
        return channel;
    }

    private Map<?, ?> send(final String request) throws IOException {
        try (SocketChannel channel = this.connect()) {
            final ByteBuffer bytes = StandardCharsets.UTF_8.encode(request + "\n");
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            return (Map<?, ?>) ToolJson.read(readAll(channel));
        }
    }

    private Map<?, ?> refused(final String code, final String part, final String request) throws IOException {
        final Map<?, ?> answer = this.send(request);
        assertEquals(false, answer.get("ok"), request);
        final Map<?, ?> error = (Map<?, ?>) answer.get("error");
        assertEquals(code, error.get("code"), request);
        assertTrue(((String) error.get("message")).contains(part), error.toString());
        return error;
    }

    private static Map<?, ?> result(final Map<?, ?> answer) {
        assertEquals(true, answer.get("ok"), answer.toString());
        return (Map<?, ?>) answer.get("result");
    }

    private static String call(final String operation, final String input) {
        return "{\"op\":\"call\",\"operation\":\"" + operation + "\",\"input\":" + input + "}";
    }

    private static String readAll(final SocketChannel channel) throws IOException {
        final ByteArrayOutputStream text = new ByteArrayOutputStream();
        final ByteBuffer buffer = ByteBuffer.allocate(4096);
        while (channel.read(buffer) >= 0) {
            text.write(buffer.array(), 0, buffer.position());
            buffer.clear();
        }
        return text.toString(StandardCharsets.UTF_8);
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }
}
