package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillageToolStartup}: nothing opens as shipped, without {@code ai-tools.access} or with a word that is
 * none of the three, which is said; with {@code read} the plugin's folder holds a private socket that answers on the server
 * thread and refuses the change, until the returned step closes it; with {@code full} the change is planned, applied and
 * logged; and a socket that cannot open leaves the plugin running with a warning. A single thread named {@code server} stands
 * in for the server thread, and proxies for the plugin and its scheduler.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillageToolStartupTest {
    private final ExecutorService server = Executors.newSingleThreadExecutor(task -> new Thread(task, "server"));
    private final List<String> ranOn = new CopyOnWriteArrayList<>();
    private final List<String> logged = new CopyOnWriteArrayList<>();
    private final YamlConfiguration config = new YamlConfiguration();
    private final Logger logger = Logger.getAnonymousLogger();
    private VillageToolsFixture village;
    private Path folder;

    @BeforeEach
    void aPluginFolder(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        this.folder = folder;
        this.village = new VillageToolsFixture(database, folder);
        this.logger.setUseParentHandlers(false);
        this.logger.addHandler(new Handler() {
            @Override
            public void publish(final LogRecord line) {
                VillageToolStartupTest.this.logged.add(line.getLevel() + " " + line.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
    }

    @AfterEach
    void stopServer() {
        this.server.shutdownNow();
    }

    private Plugin plugin() {
        final BukkitScheduler scheduler = proxy(BukkitScheduler.class, (name, given) -> {
            assertEquals("runTask", name);
            this.server.execute(() -> {
                this.ranOn.add(Thread.currentThread().getName());
                ((Runnable) given[1]).run();
            });
            return null;
        });
        final Server host = proxy(Server.class, (name, given) -> scheduler);
        return proxy(Plugin.class, (name, given) -> switch (name) {
            case "getLogger" -> this.logger;
            case "getConfig" -> this.config;
            case "getDataFolder" -> this.folder.toFile();
            case "getServer" -> host;
            default -> throw new UnsupportedOperationException(name);
        });
    }

    private interface Answer {
        Object to(String name, Object[] given);
    }

    private static <T> T proxy(final Class<T> type, final Answer answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
            (self, method, given) -> answer.to(method.getName(), given)));
    }

    private Path socket() {
        return this.folder.resolve(ToolSocket.FILE_NAME);
    }

    private Map<?, ?> ask(final String request) throws IOException {
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(this.socket()));
            channel.write(StandardCharsets.UTF_8.encode(request + "\n"));
            final ByteArrayOutputStream answer = new ByteArrayOutputStream();
            final ByteBuffer part = ByteBuffer.allocate(8_192);
            while (channel.read(part) >= 0) {
                answer.write(part.array(), 0, part.position());
                part.clear();
            }
            return (Map<?, ?>) ToolJson.read(answer.toString(StandardCharsets.UTF_8));
        }
    }

    /** Opens the tools with this access and gives the step that closes them. */
    private Runnable open(final Object access) {
        this.config.set("ai-tools.access", access);
        return VillageToolStartup.open(this.plugin(), this.village.owners);
    }

    private Map<?, ?> result(final String request) throws IOException {
        final Map<?, ?> answer = this.ask(request);
        assertEquals(true, answer.get("ok"), answer::toString);
        return (Map<?, ?>) answer.get("result");
    }

    private String refusal(final String request) throws IOException {
        final Map<?, ?> answer = this.ask(request);
        assertEquals(false, answer.get("ok"), answer::toString);
        return (String) ((Map<?, ?>) answer.get("error")).get("code");
    }

    @Test
    void nothingOpensAsShippedWithoutTheSettingOrWhenItSaysOff() throws Exception {
        final YamlConfiguration shipped = YamlConfiguration.loadConfiguration(new InputStreamReader(
            VillageToolStartupTest.class.getResourceAsStream("/config.yml"), StandardCharsets.UTF_8));
        final YamlConfiguration unquoted = new YamlConfiguration();
        unquoted.loadFromString("ai-tools:\n  access: off\n");
        assertEquals("off", shipped.get("ai-tools.access"));

        for (final Object off : new Object[] {shipped.get("ai-tools.access"), null, unquoted.get("ai-tools.access"), "OFF"}) {
            this.open(off).run();
            assertFalse(Files.exists(this.socket()), () -> "access " + off);
        }
        assertTrue(this.logged.isEmpty(), this.logged::toString);
    }

    @Test
    void aWordThatIsNoneOfTheThreeIsSaidAndOpensNothing() {
        for (final Object garbled : List.of("everything", "read full", true)) {
            this.open(garbled).run();
            assertFalse(Files.exists(this.socket()), () -> "access " + garbled);
            assertEquals(List.of("WARNING ai-tools.access must be off, read or full. It is something else, so the AI tools stay off."),
                this.logged);
            this.logged.clear();
        }
    }

    @Test
    void readAccessAnswersOnTheServerThreadAndRefusesTheChangeUntilItIsClosed() throws Exception {
        final Runnable close = this.open("read");
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(this.socket()));

        assertEquals("9.9", this.result("{\"op\":\"call\",\"operation\":\"status\",\"input\":{}}").get("version"));
        assertEquals(List.of("server"), this.ranOn);
        final Map<?, ?> described = this.result("{\"op\":\"describe\"}");
        assertEquals("read", described.get("access"));
        assertFalse(described.get("operations").toString().contains("set_activity_log"));
        assertEquals("forbidden", this.refusal("{\"op\":\"call\",\"operation\":\"set_activity_log\",\"input\":{\"on\":true}}"));
        assertFalse(this.village.activityLog.enabled());

        close.run();
        assertFalse(Files.exists(this.socket()));
        close.run();
        assertTrue(this.logged.isEmpty(), this.logged::toString);
    }

    @Test
    void fullAccessPlansAppliesAndLogsTheChange() throws Exception {
        final Runnable close = this.open("full");
        final String change = "\"operation\":\"set_activity_log\",\"input\":{\"on\":true}}";

        final Object plan = this.result("{\"op\":\"call\"," + change).get("plan");
        assertFalse(this.village.activityLog.enabled(), "a plan changes nothing");
        final Map<?, ?> made = this.result("{\"op\":\"apply\",\"plan\":\"" + plan + "\"," + change);

        assertTrue(this.village.activityLog.enabled());
        assertEquals(Map.of("activityLog", Map.of("on", true, "atNextStart", "on")), made.get("after"));
        assertEquals(List.of("server", "server"), this.ranOn);
        assertEquals(1, this.logged.size(), this.logged::toString);
        assertTrue(this.logged.getFirst().startsWith("INFO An AI assistant changed something: set_activity_log {\"on\":true}. Before: "),
            this.logged::toString);
        assertEquals("not_found", this.refusal("{\"op\":\"apply\",\"plan\":\"" + plan + "\"," + change), "a plan works once");
        close.run();
    }

    @Test
    void aSocketThatCannotOpenIsAWarningOnly() throws Exception {
        Files.writeString(this.socket(), "a file that belongs to somebody");
        this.open("read").run();
        assertEquals(List.of("WARNING The AI tools could not open; the villages run on without them."), this.logged);
        assertTrue(Files.isRegularFile(this.socket()), "and nobody's file is taken away");
    }
}
