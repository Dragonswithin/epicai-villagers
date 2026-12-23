package ai.epic.villagers.tools;

import java.util.Locale;
import java.util.logging.Logger;

/**
 * What the server's owner lets an AI assistant do with this plugin: the word at
 * {@code ai-tools.access} in the plugin's configuration, read once at startup. {@link ToolSocket}
 * enforces it. No operation can change it, so an assistant cannot widen its own access.
 *
 * <p>This file is shared: every plugin with AI tools holds the same copy in its own package, so a
 * change belongs in all of them together.</p>
 */
public enum ToolAccess {
    /** No socket is opened. This is the default, and what a missing or unknown word means. */
    OFF,
    /** An assistant may look, and is refused every change. */
    READ,
    /** An assistant may also make the changes of the catalog, each one planned first and logged. */
    FULL;

    /**
     * Reads the owner's choice.
     *
     * @param configured the configured value, or null when there is none. YAML reads an unquoted {@code off} as false,
     *     so that counts as off too.
     * @param log the plugin's logger, warned when the value is none of the three words
     * @return the access to give
     */
    public static ToolAccess of(final Object configured, final Logger log) {
        return switch (configured == null ? "off" : configured.toString().strip().toLowerCase(Locale.ROOT)) {
            case "off", "false" -> OFF;
            case "read" -> READ;
            case "full" -> FULL;
            default -> {
                log.warning("ai-tools.access must be off, read or full. It is something else, so the AI tools stay off.");
                yield OFF;
            }
        };
    }
}
