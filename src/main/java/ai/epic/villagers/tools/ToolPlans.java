package ai.epic.villagers.tools;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The changes that an assistant has asked for and not made yet. {@link #propose} looks at a change
 * and hands out a plan for it, and {@link #apply} carries a plan out once.
 *
 * <p>Between the two, a person can read what will happen. Whoever applies a plan repeats the call it
 * was made for, so that an approval shows the change and not only a number. A plan is applied only
 * while its effect and the state it would replace are still the ones it showed: the change is planned
 * again in the same server tick in which it is made, and a difference refuses it as {@code changed}.
 * A plan is used up by the first attempt, whatever comes of it, so nothing can happen twice. One that
 * nothing can undo is applied only by a caller that says so.</p>
 *
 * <p>Every change that was made or broke off is a line in the server log, with the state it replaced.
 * Plans live in memory: at most {@value #MAX_PLANS}, of which the oldest gives way, each for a
 * limited time and none beyond a stop of the plugin. Server thread only.</p>
 *
 * <p>This file is shared: every plugin with AI tools holds the same copy in its own package, so a
 * change belongs in all of them together.</p>
 */
final class ToolPlans {
    static final int MAX_PLANS = 32;

    private final Duration life;
    private final Logger log;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Plan> open = new LinkedHashMap<>();

    /**
     * Starts without plans.
     *
     * @param life how long a plan can be applied after it was made
     * @param log the plugin's logger
     */
    ToolPlans(final Duration life, final Logger log) {
        this.life = life;
        this.log = log;
    }

    private record Plan(ToolCatalog.Call call, String effect, String before, Instant expires) {
    }

    /**
     * Looks at a change without making it.
     *
     * @param call a checked call of an operation that changes something
     * @return the plan for the caller: its ID, the effect, the state it would replace and how to undo it
     * @throws Exception as the operation's planner refuses or fails
     */
    Map<String, Object> propose(final ToolCatalog.Call call) throws Exception {
        final ToolCatalog.Change change = call.plan();
        final byte[] bytes = new byte[8];
        this.random.nextBytes(bytes);
        final String id = HexFormat.of().formatHex(bytes);
        final Instant expires = Instant.now().plus(this.life);
        while (this.open.size() >= MAX_PLANS) {
            this.open.remove(this.open.keySet().iterator().next());
        }
        this.open.put(id, new Plan(call, change.effect(), ToolJson.write(change.before()), expires));
        return ToolJson.object("plan", id, "expiresAt", expires.toString(), "operation", call.name(), "input", call.input().values(),
            "effect", change.effect(), "before", change.before(), "undo", undo(change), "permanent", change.undo() == null);
    }

    /**
     * Makes a planned change, or refuses it.
     *
     * @param id the plan's ID
     * @param call the call that the plan was made for, given again
     * @param permanent whether the caller agrees to a change that nothing can undo
     * @return what the change replaced, what is there now and how to undo it
     * @throws Exception a {@link ToolFailure} when the plan does not fit, the state has changed or the change broke off
     */
    Map<String, Object> apply(final String id, final ToolCatalog.Call call, final boolean permanent) throws Exception {
        final Plan plan = this.open.remove(id);
        if (plan == null || Instant.now().isAfter(plan.expires())) {
            throw new ToolFailure(ToolFailure.Code.NOT_FOUND, "There is no such plan, so nothing was done. A plan can be applied once, "
                + "within " + this.life.toMinutes() + " minutes and until the plugin stops. Call the operation again to get a new one.");
        }
        if (!plan.call().equals(call)) {
            throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, "The plan was made for " + text(plan.call())
                + ", which is not this call, so nothing was done and the plan is used up.");
        }
        final ToolCatalog.Change change = call.plan();
        final String before = ToolJson.write(change.before());
        if (!before.equals(plan.before()) || !change.effect().equals(plan.effect())) {
            throw new ToolFailure(ToolFailure.Code.CHANGED, "Something changed since the plan was made, so nothing was done. Call the "
                + "operation again to see how it is now.");
        }
        if (change.undo() == null && !permanent) {
            throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, "Nothing can undo this change, so nothing was done. Call the operation "
                + "again, and apply the new plan with permanent set to true only when the person agreed to exactly that.");
        }
        final Map<String, Object> after = this.make(call, change, before);
        // Read back from the text: the map may be a live view, which would show the state after the change by now.
        return ToolJson.object("operation", call.name(), "input", call.input().values(), "before", ToolJson.read(before),
            "after", after, "undo", undo(change));
    }

    private Map<String, Object> make(final ToolCatalog.Call call, final ToolCatalog.Change change, final String before) throws ToolFailure {
        try {
            final Map<String, Object> after = change.action().run();
            final String now = ToolJson.write(after);
            if (now.equals(before)) {
                throw new IllegalStateException("The state is the same as before the change");
            }
            this.log.info("An AI assistant changed something" + (change.undo() == null ? " for good: " : ": ") + text(call) + ". Before: "
                + before + ". Now: " + now + ".");
            return after;
        } catch (final ToolFailure nothingDone) {
            throw nothingDone;
        } catch (final Exception broken) {
            this.log.log(Level.WARNING, "A change by an AI assistant broke off: " + text(call) + ". Before: " + before + ".", broken);
            throw new ToolFailure(ToolFailure.Code.FAILED, call.name() + " broke off, and part of it may be done. Read the state before "
                + "anything else. The server log has the details.");
        }
    }

    private static String undo(final ToolCatalog.Change change) {
        return change.undo() == null ? "Nothing can undo this." : change.undo();
    }

    private static String text(final ToolCatalog.Call call) {
        return call.name() + " " + ToolJson.write(call.input().values());
    }
}
