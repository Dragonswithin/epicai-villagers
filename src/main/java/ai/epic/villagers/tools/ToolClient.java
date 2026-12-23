package ai.epic.villagers.tools;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * Asks the running plugin for one thing: the caller's side of the protocol that {@link ToolSocket}
 * serves. {@link ToolMcp} uses it in a process of its own, outside the Minecraft server, so nothing
 * here names a class of that server.
 *
 * <p>Each question is a connection of its own to {@link ToolSocket#FILE_NAME} in the plugin's data
 * folder, one JSON object each way. The plugin's refusals are answers and come back as they are.
 * Whatever keeps an answer away is a {@link ToolFailure} that says what to do about it. If a change
 * was sent and no answer came, nobody here knows whether it was made, and the message says so.
 * Several threads may ask at once. Each one blocks until its answer, at most {@link #PATIENCE}, and an
 * interrupt ends its wait.</p>
 *
 * <p>This file is shared: every plugin with AI tools holds the same copy in its own package, so a
 * change belongs in all of them together.</p>
 */
final class ToolClient {
    /** Longer than the 15 seconds after which the plugin itself ends a connection. */
    private static final Duration PATIENCE = Duration.ofSeconds(20);
    private static final int MAX_ANSWER = 8 * 1024 * 1024;
    /** Bytes that fit in a socket's address on every system: macOS allows 103 and Linux 107. */
    private static final int MAX_ADDRESS = 100;

    private final Path folder;
    private final Duration patience;

    /**
     * Names the plugin to ask and connects to nothing yet.
     *
     * @param folder the plugin's data folder, which holds the socket file while the plugin serves it
     */
    ToolClient(final Path folder) {
        this(folder, PATIENCE);
    }

    /** As {@link #ToolClient(Path)}, with the time limit for tests. */
    ToolClient(final Path folder, final Duration patience) {
        this.folder = folder.toAbsolutePath().normalize();
        this.patience = patience;
    }

    /**
     * Asks once and waits for the answer.
     *
     * @param request one request of the protocol, with its {@code op}
     * @return the plugin's answer: {@code ok}, and with it {@code result} or {@code error}
     * @throws ToolFailure when there is no answer
     */
    Map<?, ?> ask(final Map<String, Object> request) throws ToolFailure {
        final SocketChannel channel;
        try {
            channel = connect(this.folder.resolve(ToolSocket.FILE_NAME));
        } catch (final IOException unreachable) {
            throw this.unreachable();
        }
        final Thread limit = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(this.patience);
                channel.close();
            } catch (final InterruptedException answered) {
                // The answer came first.
            } catch (final IOException gone) {
                // It is closed either way.
            }
        });
        try (channel) {
            final ByteBuffer line = StandardCharsets.UTF_8.encode(ToolJson.write(request) + "\n");
            while (line.hasRemaining()) {
                channel.write(line);
            }
            if (ToolJson.read(received(channel)) instanceof Map<?, ?> answer && answer.get("ok") instanceof Boolean) {
                return answer;
            }
            throw silent(request);
        } catch (final IOException | IllegalArgumentException cut) {
            throw silent(request);
        } finally {
            limit.interrupt();
        }
    }

    private static SocketChannel connect(final Path file) throws IOException {
        if (file.toString().getBytes(StandardCharsets.UTF_8).length <= MAX_ADDRESS) {
            return SocketChannel.open(UnixDomainSocketAddress.of(file));
        }
        // Too long for an address. A link in a private folder is a shorter way in, and is needed only to connect.
        final Path shelter = Files.createTempDirectory("mcp");
        final Path link = shelter.resolve("p");
        try {
            Files.createSymbolicLink(link, file.getParent());
            return SocketChannel.open(UnixDomainSocketAddress.of(link.resolve(file.getFileName())));
        } finally {
            Files.deleteIfExists(link);
            Files.delete(shelter);
        }
    }

    private static String received(final SocketChannel channel) throws IOException {
        final ByteArrayOutputStream text = new ByteArrayOutputStream();
        final ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
        while (channel.read(buffer) >= 0) {
            text.write(buffer.array(), 0, buffer.position());
            buffer.clear();
            if (text.size() > MAX_ANSWER) {
                throw new IOException("The answer has no end");
            }
        }
        return text.toString(StandardCharsets.UTF_8);
    }

    private ToolFailure unreachable() {
        final Path file = this.folder.resolve(ToolSocket.FILE_NAME);
        if (!file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return new ToolFailure(ToolFailure.Code.NOT_READY, "This plugin's AI tools need Linux or macOS.");
        }
        if (!Files.notExists(file) && !Files.isWritable(file)) {
            return new ToolFailure(ToolFailure.Code.NOT_READY, "Only the account that runs the Minecraft server may ask this plugin. "
                + "Start this program as that account.");
        }
        return new ToolFailure(ToolFailure.Code.NOT_READY, "The plugin does not answer at " + file + ". Either its Minecraft server does "
            + "not run, or its AI tools are off. They are off until the server's owner sets ai-tools.access to read or full in the "
            + "plugin's configuration and restarts the server.");
    }

    private static ToolFailure silent(final Map<String, Object> request) {
        return "apply".equals(request.get("op"))
            ? new ToolFailure(ToolFailure.Code.FAILED, "No answer came back, so it is not known whether the change was made. Read the "
                + "state before anything else. The server log names every change that was made.")
            : new ToolFailure(ToolFailure.Code.NOT_READY, "The plugin gave no answer, and nothing was changed. Its server may be "
                + "stopping or overloaded, or it runs another version than this file. Try again in a moment.");
    }
}
