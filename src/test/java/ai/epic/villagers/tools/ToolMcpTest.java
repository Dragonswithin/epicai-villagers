package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Proves the way from an assistant to a plugin: JSON-RPC lines go into {@link ToolMcp}, and
 * {@link ToolClient} asks a real {@link ToolSocket}. Covered are both kinds of client, reads, plans
 * and changes, messages that break the protocol, cancelled calls, and what is said when no plugin
 * answers. {@code main} itself, which ends the process, is not. Shared like the files it covers.
 */
final class ToolMcpTest {
    private static final Map<String, String> ABOUT = Map.of("name", "Demo", "version", "1.0", "description", "Shows the connection.");
    private static final String META = "io.modelcontextprotocol/";
    private static final String ALONE = "\"_meta\":{\"" + META + "protocolVersion\":\"2026-07-28\",\"" + META + "clientCapabilities\":{}}";
    private static final String SESSION = "{\"jsonrpc\":\"2.0\",\"id\":\"open\",\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"%s\"}}";

    @TempDir
    private Path folder;
    private final AtomicInteger level = new AtomicInteger(3);

    @Test
    void answersClientsWithoutASession() throws Exception {
        final Map<Object, Map<?, ?>> answers = this.talk(alone(1, "server/discover", ""), alone(2, "tools/list", ""));
        final Map<?, ?> server = result(answers.get(1L));
        assertEquals(List.of("2026-07-28", "2025-11-25", "2025-06-18", "2024-11-05"), server.get("supportedVersions"));
        assertEquals(Map.of("tools", Map.of()), server.get("capabilities"));
        assertTrue(((String) server.get("instructions")).contains("Demo is a plugin inside a Minecraft server"));
        final Map<?, ?> list = result(answers.get(2L));
        for (final Map<?, ?> result : List.of(server, list)) {
            assertEquals("complete", result.get("resultType"));
            assertEquals("public", result.get("cacheScope"));
            assertEquals(Map.of(META + "serverInfo", Map.of("name", "Demo", "version", "1.0")), result.get("_meta"));
        }
        final List<String> reads = new ArrayList<>();
        for (final Object entry : (List<?>) list.get("tools")) {
            final Map<?, ?> tool = (Map<?, ?>) entry;
            assertEquals(false, ((Map<?, ?>) tool.get("inputSchema")).get("additionalProperties"));
            reads.add(tool.get("name") + " " + ((Map<?, ?>) tool.get("annotations")).get("readOnlyHint"));
        }
        assertEquals(List.of("plugin_tools true", "plugin_call true", "plugin_apply false"), reads);
    }

    @Test
    void answersClientsWithASession() throws Exception {
        for (final Map.Entry<String, String> asked : Map.of("2025-06-18", "2025-06-18", "2024-11-05", "2024-11-05",
            "1999-01-01", "2025-11-25").entrySet()) {
            final Map<Object, Map<?, ?>> answers = this.talk(SESSION.formatted(asked.getKey()),
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", inSession(1, "ping", ""), inSession(2, "tools/list", ""));
            assertEquals(3, answers.size());
            final Map<?, ?> opened = result(answers.get("open"));
            assertEquals(asked.getValue(), opened.get("protocolVersion"));
            assertEquals(Map.of("name", "Demo", "version", "1.0"), opened.get("serverInfo"));
            assertEquals(Map.of(), result(answers.get(1L)));
            assertEquals(Set.of("tools"), result(answers.get(2L)).keySet());
        }
        assertEquals("2025-11-25", result(this.talk(inSession(1, "initialize", "")).get(1L)).get("protocolVersion"));
    }

    @Test
    void passesOnReadsPlansAndChanges() throws Exception {
        try (ToolSocket _ = this.open(ToolAccess.FULL)) {
            final Map<Object, Map<?, ?>> answers = this.talk(use(1, "plugin_tools", "{}"),
                use(2, "plugin_call", "{\"operation\":\"level\",\"input\":null}"), use(3, "plugin_call", "{\"operation\":\"levle\"}"),
                use(4, "plugin_call", "{\"operation\":\"set_level\",\"input\":{\"level\":5}}"));
            assertEquals("full", ((Map<?, ?>) told(answers.get(1L), true).get("result")).get("access"));
            assertEquals(Map.of("level", 3L), told(answers.get(2L), true).get("result"));
            this.refused("unknown_tool", "level, huge, set_level", answers.get(3L));
            final Map<?, ?> planned = (Map<?, ?>) told(answers.get(4L), true).get("result");
            assertEquals("The level becomes 5.", planned.get("effect"));
            assertEquals(3, this.level.get());
            final String change = "{\"operation\":\"set_level\",\"input\":{\"level\":5},\"plan\":\"" + planned.get("plan") + "\"}";
            assertEquals(Map.of("level", 5L), ((Map<?, ?>) told(this.talk(use(5, "plugin_apply", change)).get(5L), true).get("result")).get("after"));
            assertEquals(5, this.level.get());
            this.refused("not_found", "applied once", this.talk(use(6, "plugin_apply", change)).get(6L));
        }
        try (ToolSocket _ = this.open(ToolAccess.READ)) {
            this.refused("forbidden", "Only the server's owner",
                this.talk(use(7, "plugin_call", "{\"operation\":\"set_level\",\"input\":{\"level\":6}}")).get(7L));
        }
    }

    @Test
    void holdsBackAHugeReadButNeverTheOutcomeOfAChange() throws Exception {
        try (ToolSocket _ = this.open(ToolAccess.FULL)) {
            this.refused("failed", "narrower filter", this.talk(use(1, "plugin_call", "{\"operation\":\"huge\"}")).get(1L));
            final Object plan = ((Map<?, ?>) told(this.talk(use(2, "plugin_call", "{\"operation\":\"grow\"}")).get(2L), true).get("result")).get("plan");
            final Map<?, ?> done = this.talk(use(3, "plugin_apply", "{\"operation\":\"grow\",\"plan\":\"" + plan + "\"}")).get(3L);
            assertTrue(ToolJson.write(told(done, true)).length() > ToolMcp.MAX_READ);
        }
    }

    @Test
    void refusesWhatBreaksTheProtocolAndGoesOn() throws Exception {
        final String version = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{\"_meta\":{\"" + META + "protocolVersion\":\"%s\"}}}";
        this.breaks(-32700, null, "nonsense");
        this.breaks(-32700, null, alone(1, "tools/list", ",\"cursor\":\"" + "x".repeat(1024 * 1024) + "\""));
        for (final String line : List.of("[]", "7", "{\"jsonrpc\":\"2.0\",\"id\":1}", "{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"ping\"}",
            "{\"jsonrpc\":\"2.0\",\"id\":1.5,\"method\":\"ping\"}")) {
            this.breaks(-32600, null, line);
        }
        this.breaks(-32602, 1L, inSession(1, "tools/list", ""));
        this.breaks(-32602, 1L, version.formatted("2025-11-25"));
        this.breaks(-32602, 1L, version.formatted("2026-07-28"));
        assertEquals(Map.of("supported", List.of("2026-07-28", "2025-11-25", "2025-06-18", "2024-11-05"), "requested", "2031-01-01"),
            this.breaks(-32022, 1L, version.formatted("2031-01-01")).get("data"));
        this.breaks(-32601, 1L, alone(1, "ping", ""));
        this.breaks(-32601, 1L, alone(1, "resources/list", ""));
        this.breaks(-32602, 1L, use(1, "level", "{}"));
        this.breaks(-32602, 1L, use(1, "plugin_call", "[]"));
        this.refused("invalid_input", "belongs into input", this.talk(use(1, "plugin_call", "{\"operation\":\"set_level\",\"level\":5}")).get(1L));
    }

    @Test
    void staysSilentAboutACancelledCall() throws Exception {
        try (ServerSocketChannel deaf = this.listen()) {
            assertTrue(deaf.isOpen());
            final Map<Object, Map<?, ?>> answers = this.talk(use(1, "plugin_tools", "{}"), use(1, "plugin_tools", "{}"),
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}", alone(2, "tools/list", ""));
            // The one answer under 1 refuses the second use of an ID that was still running.
            assertEquals(-32600L, ((Map<?, ?>) answers.get(1L).get("error")).get("code"));
            assertEquals(Set.of(1L, 2L), answers.keySet());
        }
    }

    @Test
    void saysWhyNothingAnswers() throws Exception {
        final String read = use(1, "plugin_call", "{\"operation\":\"level\"}");
        this.refused("not_ready", "sets ai-tools.access to read or full", this.talk(read).get(1L));
        this.listen().close();
        this.refused("not_ready", "does not run, or its AI tools are off", this.talk(read).get(1L));
        Files.delete(this.folder.resolve(ToolSocket.FILE_NAME));
        try (ServerSocketChannel deaf = this.listen()) {
            assertTrue(deaf.isOpen());
            this.refused("not_ready", "nothing was changed", this.talk(read).get(1L));
            this.refused("failed", "not known whether the change was made",
                this.talk(use(1, "plugin_apply", "{\"operation\":\"set_level\",\"plan\":\"a\"}")).get(1L));
        }
    }

    @Test
    void namesTheAccountWhenTheFileBelongsToAnother() throws Exception {
        try (ToolSocket _ = this.open(ToolAccess.READ)) {
            final Path file = this.folder.resolve(ToolSocket.FILE_NAME);
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"));
            assumeFalse(Files.isWritable(file), "This account may do everything");
            this.refused("not_ready", "Only the account that runs the Minecraft server", this.talk(use(1, "plugin_tools", "{}")).get(1L));
        }
    }

    @Test
    void reachesAFolderWhosePathIsTooLongForAnAddress() throws Exception {
        final Path near = Files.createDirectory(this.folder.resolve("near"));
        final Path far = Files.createSymbolicLink(Files.createDirectory(this.folder.resolve("x".repeat(120))).resolve("Demo"), near);
        try (ToolSocket _ = ToolSocket.open(near, this.catalog(), ToolAccess.READ, Runnable::run, Logger.getAnonymousLogger())) {
            final Map<?, ?> answer = new ToolClient(far).ask(ToolJson.object("op", "call", "operation", "level"));
            assertEquals(Map.of("level", 3L), answer.get("result"));
        }
    }

    @Test
    void readsWhatThePluginIs() {
        assertEquals(Map.of("name", "HEL-Homes", "version", "3.1.0-paper", "description", "Homes: go there."),
            ToolMcp.about("# name: other\nname: HEL-Homes   # shown\r\nversion: '3.1.0-paper'\ndescription: \"Homes: go there.\"\n  name: inner\n"));
        assertEquals(Map.of("name", "Demo", "version", "", "description", ""), ToolMcp.about("name: Demo"));
    }

    /** Sends lines at once, ends the input and returns every answer under its ID; one without an ID is under null. */
    private Map<Object, Map<?, ?>> talk(final String... lines) throws IOException {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        new ToolMcp(ABOUT, new ToolClient(this.folder, Duration.ofMillis(300)), output)
            .serve(new ByteArrayInputStream(String.join("\n", lines).getBytes(StandardCharsets.UTF_8)));
        final Map<Object, Map<?, ?>> answers = new HashMap<>();
        for (final String line : output.toString(StandardCharsets.UTF_8).lines().toList()) {
            final Map<?, ?> answer = (Map<?, ?>) ToolJson.read(line);
            assertEquals("2.0", answer.get("jsonrpc"));
            assertFalse(answers.containsKey(answer.get("id")), "Two answers: " + line);
            answers.put(answer.get("id"), answer);
        }
        return answers;
    }

    /** Sends one message that breaks the protocol, then a good one, and returns the error of the first. */
    private Map<?, ?> breaks(final long code, final Object id, final String line) throws IOException {
        final Map<Object, Map<?, ?>> answers = this.talk(line, alone(99, "tools/list", ""));
        final Map<?, ?> error = (Map<?, ?>) answers.get(id).get("error");
        assertEquals(code, error.get("code"), line);
        result(answers.get(99L));
        return error;
    }

    private void refused(final String code, final String part, final Map<?, ?> answer) {
        final Map<?, ?> error = (Map<?, ?>) told(answer, false).get("error");
        assertEquals(code, error.get("code"));
        assertTrue(((String) error.get("message")).contains(part), error.toString());
    }

    /** What a tool told the assistant: the same object as text and as data, marked as an error or not. */
    private static Map<?, ?> told(final Map<?, ?> answer, final boolean good) {
        final Map<?, ?> result = result(answer);
        final Map<?, ?> told = (Map<?, ?>) result.get("structuredContent");
        assertEquals(!good, result.get("isError"), told.toString());
        assertEquals(good, told.get("ok"));
        assertEquals(List.of(Map.of("type", "text", "text", ToolJson.write(told))), result.get("content"));
        return told;
    }

    private static Map<?, ?> result(final Map<?, ?> answer) {
        assertFalse(answer.containsKey("error"), answer.toString());
        return (Map<?, ?>) answer.get("result");
    }

    private static String use(final int id, final String tool, final String arguments) {
        return alone(id, "tools/call", ",\"name\":\"" + tool + "\",\"arguments\":" + arguments);
    }

    private static String alone(final int id, final String method, final String more) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":{" + ALONE + more + "}}";
    }

    private static String inSession(final int id, final String method, final String more) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":{" + more + "}}";
    }

    /** A socket in the plugin's place that takes a connection and never answers. */
    private ServerSocketChannel listen() throws IOException {
        final ServerSocketChannel listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        listener.bind(UnixDomainSocketAddress.of(this.folder.resolve(ToolSocket.FILE_NAME)));
        return listener;
    }

    private ToolSocket open(final ToolAccess access) throws IOException {
        return ToolSocket.open(this.folder, this.catalog(), access, Runnable::run, Logger.getAnonymousLogger());
    }

    private ToolCatalog catalog() {
        final String huge = "x".repeat(ToolMcp.MAX_READ);
        return ToolCatalog.of("Demo", "1.0", "Shows the connection.")
            .read("level", "Level", "The level.", ToolCatalog.Lane.SERVER, List.of(), input -> ToolJson.object("level", this.level.get()))
            .read("huge", "Huge", "Answers too much.", ToolCatalog.Lane.WORKER, List.of(), input -> ToolJson.object("text", huge))
            .change("set_level", "Set the level", "Sets it.", List.of(ToolCatalog.Field.integer("level", "The level", 0, 9, 0).mandatory()),
                input -> new ToolCatalog.Change("The level becomes " + input.integer("level") + ".", ToolJson.object("level", this.level.get()),
                    "Set it back.", () -> {
                        this.level.set(input.integer("level"));
                        return ToolJson.object("level", this.level.get());
                    }))
            .change("grow", "Grow", "Grows.", List.of(), input -> new ToolCatalog.Change("It grows.", ToolJson.object("text", ""),
                "Nothing to do.", () -> ToolJson.object("text", huge)))
            .build();
    }
}
