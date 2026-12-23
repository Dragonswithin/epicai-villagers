package ai.epic.villagers.tools;

import java.util.Locale;

/**
 * A refused or failed tool call: the stable code a caller branches on, and a sentence that says
 * what to do next. {@link ToolCatalog} and the operations raise it, and {@link ToolSocket} writes
 * it as the {@code error} object of an answer. Every other exception from an operation becomes
 * {@link Code#FAILED} without its message, so an internal text cannot carry a path or a secret out.
 *
 * <p>The codes are those of the shared contract for all applications.</p>
 *
 * <p>This file is shared: every plugin with AI tools holds the same copy in its own package, so a
 * change belongs in all of them together.</p>
 */
public final class ToolFailure extends Exception {
    private static final long serialVersionUID = 1L;

    /** Why a call gave no result. The lower-case name is the code on the wire. */
    public enum Code {
        /** No operation has the requested name. */
        UNKNOWN_TOOL,
        /** An input is missing, unknown, of the wrong type or out of range. */
        INVALID_INPUT,
        /** The input is valid, and nothing matches it. */
        NOT_FOUND,
        /** The server's owner has not allowed an assistant to make changes. */
        FORBIDDEN,
        /** A rule of the plugin forbids this change now, or it would change nothing. The message says which and what would satisfy it. */
        REFUSED,
        /** The state is no longer the one that the plan showed, so nothing was done. */
        CHANGED,
        /** The plugin cannot answer yet, or no longer. */
        NOT_READY,
        /** Too many calls at once, or the server thread did not reach this one in time. */
        BUSY,
        /** The operation broke. The server log has the details. */
        FAILED;

        /**
         * The code as callers see it.
         *
         * @return the lower-case name
         */
        String wire() {
            return this.name().toLowerCase(Locale.ROOT);
        }
    }

    private final Code code;

    /**
     * Refuses a call.
     *
     * @param code why there is no result
     * @param message one or two sentences for the caller; never a credential, a key or a stack trace
     */
    public ToolFailure(final Code code, final String message) {
        super(message, null, false, false);
        this.code = code;
    }

    /**
     * Why there is no result.
     *
     * @return the stable code
     */
    public Code code() {
        return this.code;
    }
}
