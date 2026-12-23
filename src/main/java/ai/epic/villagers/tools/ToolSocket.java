package ai.epic.villagers.tools;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Serves this plugin's {@link ToolCatalog} to an AI assistant on the same computer, through a Unix
 * socket file named {@link #FILE_NAME} in the plugin's data folder. No network port is opened. The
 * file belongs to the account that runs the server and only that account can connect, which already
 * owns everything the plugin stores.
 *
 * <p><b>Protocol 2.</b> A caller connects, sends one JSON object on one line and reads one JSON
 * object back; then the connection closes. {@code {"op":"describe"}} returns the catalog.
 * {@code {"op":"call","operation":NAME,"input":{...}}} runs a read, or plans a change and returns the
 * plan. {@code {"op":"apply","plan":ID,"operation":NAME,"input":{...}}} makes a planned change, and
 * needs {@code "permanent":true} as well for one that nothing can undo. An answer has {@code ok:true},
 * {@code observedAt} (when it ran, UTC) and {@code result}, or {@code ok:false} with
 * {@code error.code} and {@code error.message}. The caller is a program on this computer that relays
 * for the assistant: {@link ToolMcp} in this plugin's jar, or an MCP server that covers several plugins.</p>
 *
 * <p><b>Authority.</b> The {@link ToolAccess} given to {@link #open} holds until the plugin stops.
 * Without full access a change is neither offered nor planned nor made. {@link ToolPlans} owns the
 * changes that wait to be applied.</p>
 *
 * <p><b>Threads.</b> One daemon thread accepts, and each connection has a virtual thread. A
 * {@link ToolCatalog.Lane#SERVER} operation, including the encoding of its answer, runs through the
 * executor given to {@link #open}; the connection waits for it and gives up as {@code busy} when
 * the server does not reach it in time, after which it never starts. One that has started is waited
 * for, so {@code busy} always means that nothing was done. At most {@value #MAX_CALLS} calls run at
 * once. Requests, answers and the life of a connection are bounded; a connection that ends without an
 * answer leaves open whether a change was made, and the server log says it.</p>
 *
 * <p><b>Lifecycle.</b> The plugin opens it at the end of its enable and closes it first in its
 * disable, both on the server thread. {@link #close} never waits for a call, so it cannot deadlock
 * with one that waits for that thread. A socket file left by a crash is replaced; one that still
 * answers belongs to another running server and is left alone. A failure to open is an
 * {@link IOException} that the plugin logs, and it runs on without AI tools.</p>
 *
 * <p>This file is shared: every plugin with AI tools holds the same copy in its own package, so a
 * change belongs in all of them together.</p>
 */
public final class ToolSocket implements AutoCloseable {
    /** The socket's file name in the plugin's data folder. */
    public static final String FILE_NAME = "ai-tools.sock";
    static final int PROTOCOL = 2;
    static final int MAX_REQUEST = 64 * 1024;
    static final int MAX_ANSWER = 1024 * 1024;
    static final int MAX_CALLS = 4;
    private static final Duration SERVER_WAIT = Duration.ofSeconds(5);
    private static final Duration CONNECTION_LIFE = Duration.ofSeconds(15);
    private static final Duration PLAN_LIFE = Duration.ofMinutes(10);

    private final Path file;
    private final ServerSocketChannel listener;
    private final ToolCatalog catalog;
    private final ToolAccess access;
    private final ToolPlans plans;
    private final Executor serverThread;
    private final Logger log;
    private final Duration serverWait;
    private final Duration connectionLife;
    private final Semaphore calls = new Semaphore(MAX_CALLS);
    private final Set<Thread> connections = ConcurrentHashMap.newKeySet();

    private ToolSocket(final Path file, final ServerSocketChannel listener, final ToolCatalog catalog, final ToolAccess access,
                       final Executor serverThread, final Logger log, final Duration serverWait, final Duration connectionLife) {
        this.file = file;
        this.listener = listener;
        this.catalog = catalog;
        this.access = access;
        this.plans = new ToolPlans(PLAN_LIFE, log);
        this.serverThread = serverThread;
        this.log = log;
        this.serverWait = serverWait;
        this.connectionLife = connectionLife;
    }

    /**
     * Starts serving.
     *
     * @param folder the plugin's data folder, created if it is missing
     * @param catalog the operations
     * @param access what the owner allows; a plugin whose access is {@link ToolAccess#OFF} does not call this
     * @param serverThread runs a task on the server thread, or throws when the plugin is disabled
     * @param log the plugin's logger, for faults that an operator should see and for every change that was made
     * @return the running socket, to be closed when the plugin is disabled
     * @throws IOException when the socket cannot be opened privately; nothing is left behind
     */
    public static ToolSocket open(final Path folder, final ToolCatalog catalog, final ToolAccess access,
                                  final Executor serverThread, final Logger log) throws IOException {
        return open(folder, catalog, access, serverThread, log, SERVER_WAIT, CONNECTION_LIFE);
    }

    /** As {@link #open(Path, ToolCatalog, ToolAccess, Executor, Logger)}, with the two time limits for tests. */
    static ToolSocket open(final Path folder, final ToolCatalog catalog, final ToolAccess access, final Executor serverThread,
                           final Logger log, final Duration serverWait, final Duration connectionLife) throws IOException {
        if (access == ToolAccess.OFF) {
            throw new IllegalArgumentException("The AI tools are off");
        }
        Objects.requireNonNull(catalog);
        Objects.requireNonNull(serverThread);
        Objects.requireNonNull(log);
        Files.createDirectories(folder);
        final Path file = folder.resolve(FILE_NAME);
        removeStale(file);
        final ServerSocketChannel listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            listener.bind(UnixDomainSocketAddress.of(file));
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (final IOException | RuntimeException refused) {
            final boolean bound = listener.getLocalAddress() != null;
            listener.close();
            if (bound) {
                Files.deleteIfExists(file);
            }
            throw refused instanceof IOException io ? io : new IOException("No private socket on this system", refused);
        }
        final ToolSocket socket = new ToolSocket(file, listener, catalog, access, serverThread, log, serverWait, connectionLife);
        Thread.ofPlatform().daemon().name(catalog.plugin() + " AI tools").start(socket::accept);
        return socket;
    }

    /** Stops serving, ends open connections and removes the socket file. Never waits; closing again does nothing. */
    @Override
    public void close() {
        if (!this.listener.isOpen()) {
            return;
        }
        try {
            this.listener.close();
            Files.deleteIfExists(this.file);
        } catch (final IOException fault) {
            this.log.log(Level.WARNING, "The AI tools socket did not close cleanly", fault);
        }
        this.connections.forEach(Thread::interrupt);
    }

    private static void removeStale(final Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)
            || Files.isSymbolicLink(file)) {
            throw new IOException(file + " exists and is not a socket");
        }
        try (SocketChannel probe = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            probe.connect(UnixDomainSocketAddress.of(file));
        } catch (final IOException nobody) {
            Files.delete(file);
            return;
        }
        throw new IOException(file + " is in use by another running server");
    }

    private void accept() {
        while (this.listener.isOpen()) {
            try {
                final SocketChannel channel = this.listener.accept();
                Thread.ofVirtual().name(this.catalog.plugin() + " AI call").start(() -> this.serve(channel));
            } catch (final ClosedChannelException closed) {
                return;
            } catch (final IOException fault) {
                this.log.log(Level.WARNING, "The AI tools socket stopped accepting calls", fault);
                this.close();
                return;
            }
        }
    }

    private void serve(final SocketChannel channel) {
        final Thread self = Thread.currentThread();
        this.connections.add(self);
        final Thread limit = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(this.connectionLife);
                channel.close();
            } catch (final InterruptedException finished) {
                // The connection ended first.
            } catch (final IOException gone) {
                // It is closed either way.
            }
        });
        try (channel) {
            final ByteBuffer answer = StandardCharsets.UTF_8.encode(this.answer(channel) + "\n");
            while (answer.hasRemaining()) {
                channel.write(answer);
            }
        } catch (final IOException gone) {
            // The caller left, was too slow, or the plugin is closing. The caller sees a closed connection.
        } finally {
            limit.interrupt();
            this.connections.remove(self);
        }
    }

    private String answer(final SocketChannel channel) throws IOException {
        try {
            final Map<?, ?> request = request(channel);
            return switch (String.valueOf(request.get("op"))) {
                case "describe" -> success(ToolJson.write(this.catalog.describe(this.access)), Instant.now());
                case "call" -> this.call(request);
                case "apply" -> this.apply(request);
                default -> throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, "op must be describe, call or apply");
            };
        } catch (final ToolFailure refused) {
            return ToolJson.write(ToolJson.object("ok", false, "protocol", PROTOCOL, "error",
                ToolJson.object("code", refused.code().wire(), "message", refused.getMessage())));
        }
    }

    private static Map<?, ?> request(final SocketChannel channel) throws IOException, ToolFailure {
        final ByteArrayOutputStream line = new ByteArrayOutputStream();
        final ByteBuffer buffer = ByteBuffer.allocate(4096);
        boolean more = true;
        while (more && channel.read(buffer) >= 0) {
            buffer.flip();
            while (more && buffer.hasRemaining()) {
                final byte next = buffer.get();
                more = next != '\n';
                // Too long a line is still read to its end: closing on unread bytes would reset the
                // connection before the caller sees the refusal.
                if (more && line.size() <= MAX_REQUEST) {
                    line.write(next);
                }
            }
            buffer.clear();
        }
        if (line.size() > MAX_REQUEST) {
            throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, "The request is larger than " + MAX_REQUEST + " bytes");
        }
        return parse(line);
    }

    private static Map<?, ?> parse(final ByteArrayOutputStream line) throws ToolFailure {
        try {
            if (ToolJson.read(line.toString(StandardCharsets.UTF_8)) instanceof Map<?, ?> request) {
                return request;
            }
        } catch (final IllegalArgumentException malformed) {
            throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, malformed.getMessage());
        }
        throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, "The request must be a JSON object");
    }

    private String call(final Map<?, ?> request) throws ToolFailure {
        final ToolCatalog.Call call = this.prepared(request);
        return this.run(call, call.changes() ? () -> this.plans.propose(call) : call::read);
    }

    private String apply(final Map<?, ?> request) throws ToolFailure {
        final ToolCatalog.Call call = this.prepared(request);
        if (!call.changes()) {
            throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, call.name() + " only reads, so there is nothing to apply. Call it.");
        }
        if (!(request.get("plan") instanceof String plan)) {
            throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, "plan must be the ID of a plan. Call " + call.name() + " to get one.");
        }
        final boolean permanent = Boolean.TRUE.equals(request.get("permanent"));
        return this.run(call, () -> this.plans.apply(plan, call, permanent));
    }

    private ToolCatalog.Call prepared(final Map<?, ?> request) throws ToolFailure {
        if (!(request.get("operation") instanceof String name)) {
            throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, "operation must be a text");
        }
        final Object given = request.get("input");
        if (given != null && !(given instanceof Map<?, ?>)) {
            throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, "input must be an object");
        }
        return this.catalog.prepare(name, given == null ? Map.of() : (Map<?, ?>) given, this.access);
    }

    private String run(final ToolCatalog.Call call, final Callable<Map<String, Object>> work) throws ToolFailure {
        if (!this.calls.tryAcquire()) {
            throw new ToolFailure(ToolFailure.Code.BUSY, MAX_CALLS + " calls are already running, so nothing was done. Try again in a "
                + "moment.");
        }
        try {
            // Encoded where it ran: an answer may still hold live collections of its lane.
            final FutureTask<String> task = new FutureTask<>(() -> {
                final Instant observed = Instant.now();
                return success(ToolJson.write(work.call()), observed);
            });
            return call.lane() == ToolCatalog.Lane.WORKER ? onThisThread(task) : this.onServerThread(task);
        } catch (final ExecutionException broken) {
            if (broken.getCause() instanceof ToolFailure refused) {
                throw refused;
            }
            this.log.log(Level.WARNING, "The AI tool " + call.name() + " failed", broken.getCause());
            throw new ToolFailure(ToolFailure.Code.FAILED, call.name() + " failed. The server log has the details.");
        } finally {
            this.calls.release();
        }
    }

    private static String onThisThread(final FutureTask<String> task) throws ExecutionException, ToolFailure {
        task.run();
        try {
            return task.get();
        } catch (final InterruptedException closing) {
            throw closing(true);
        }
    }

    private String onServerThread(final FutureTask<String> task) throws ExecutionException, ToolFailure {
        // Whoever claims it first decides: the server thread to run it, or this one to give up on it for good.
        final AtomicBoolean claimed = new AtomicBoolean();
        try {
            this.serverThread.execute(() -> {
                if (claimed.compareAndSet(false, true)) {
                    task.run();
                }
            });
        } catch (final RuntimeException disabled) {
            throw closing(false);
        }
        try {
            return this.awaited(task, claimed);
        } catch (final InterruptedException closing) {
            throw closing(!claimed.compareAndSet(false, true));
        }
    }

    private String awaited(final FutureTask<String> task, final AtomicBoolean claimed)
        throws ExecutionException, InterruptedException, ToolFailure {
        try {
            return task.get(this.serverWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final TimeoutException late) {
            if (claimed.compareAndSet(false, true)) {
                throw new ToolFailure(ToolFailure.Code.BUSY, "The server thread did not get to it within "
                    + this.serverWait.toSeconds() + " seconds, so nothing was done. The server may be starting or overloaded.");
            }
            return task.get();
        }
    }

    private static ToolFailure closing(final boolean started) {
        return new ToolFailure(ToolFailure.Code.NOT_READY, started
            ? "The plugin stopped while this ran. Read the state when it is back before you do anything else."
            : "The plugin is shutting down, so nothing was done.");
    }

    private static String success(final String result, final Instant observed) throws ToolFailure {
        if (result.length() > MAX_ANSWER) {
            throw new ToolFailure(ToolFailure.Code.FAILED, "The answer is larger than " + MAX_ANSWER
                + " characters. Ask for fewer items or a narrower filter.");
        }
        return "{\"ok\":true,\"protocol\":" + PROTOCOL + ",\"observedAt\":" + ToolJson.write(observed.toString())
            + ",\"result\":" + result + "}";
    }
}
