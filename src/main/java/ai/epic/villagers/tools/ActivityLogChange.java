package ai.epic.villagers.tools;

import ai.epic.villagers.runtime.VillagerActivityLogger;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;

/**
 * Plans and makes the change {@code set_activity_log}: the residents' activity lines in the server log on or off, as
 * {@code /epicaivillagers activity-log on|off} switches them, through the same {@link VillagerActivityLogger#setEnabled}.
 *
 * <p>Two facts make up the state: whether the lines are written now, and the choice kept in the database, which decides at
 * every server start once somebody has made one. A wish that both already meet is refused; one that only the kept choice
 * misses goes through, because the command keeps it too. The logger only warns when the database does not take the choice,
 * so both are read back, and a missing one breaks the change off with the lines switched for this run alone. A database
 * that cannot be read fails the plan. Server thread only.</p>
 */
final class ActivityLogChange {
    private final VillagerActivityLogger lines;

    /** @param lines the owner of the switch and of the kept choice */
    ActivityLogChange(final VillagerActivityLogger lines) {
        this.lines = lines;
    }

    /** What decides whether the lines are written: the switch now, and the choice for the next starts where one is kept. */
    private record State(boolean on, Optional<Boolean> kept) {
        boolean is(final boolean wished) {
            return this.on == wished && this.kept.equals(Optional.of(wished));
        }

        Map<String, Object> shown() {
            return ToolJson.object("activityLog", ToolJson.object("on", this.on, "atNextStart",
                this.kept.map(ActivityLogChange::word).orElse("as logging.activity in config.yml says")));
        }
    }

    private State state() throws IOException {
        return new State(this.lines.enabled(), this.lines.keptChoice());
    }

    /**
     * Looks at a wished switch without touching it.
     *
     * @param input holds {@code on}, the wished state
     * @return the change with its effect, the state it replaces and the way back
     * @throws ToolFailure when the lines are so already, now and for the next starts
     * @throws IOException when the kept choice cannot be read
     */
    ToolCatalog.Change plan(final ToolCatalog.Input input) throws ToolFailure, IOException {
        final boolean wished = input.flag("on");
        final State before = this.state();
        if (before.is(wished)) {
            throw new ToolFailure(ToolFailure.Code.REFUSED, "The residents' activity lines are " + word(wished)
                + " already and stay so at the next server starts, so nothing would change.");
        }
        return new ToolCatalog.Change(effect(before, wished), before.shown(), undo(before, wished), () -> {
            this.lines.setEnabled(wished);
            final State after = this.state();
            if (!after.is(wished)) {
                throw new IllegalStateException("The activity lines are switched for this run, but the choice was not kept for the next starts");
            }
            return after.shown();
        });
    }

    private static String effect(final State before, final boolean wished) {
        final String now = before.on() == wished ? "The residents' activity lines stay " + word(wished) + "."
            : wished ? "The server log also shows what each resident starts, finishes, waits for or is refused, which can be many lines a minute."
            : "The server log no longer shows what each resident starts, finishes, waits for or is refused. Warnings still appear.";
        return now + (before.kept().isPresent() ? " This also holds after restarts."
            : " This also holds after restarts, and logging.activity in config.yml no longer decides.");
    }

    private static String undo(final State before, final boolean wished) {
        final String back = before.on() == wished ? "The lines themselves stay as they are, so there is nothing to switch back."
            : "Call set_activity_log with on: " + before.on() + ", or type /epicaivillagers activity-log " + word(before.on()) + ".";
        return before.kept().isPresent() ? back
            : back + " A kept choice can be changed but not taken away, so logging.activity in config.yml does not decide again.";
    }

    private static String word(final boolean on) {
        return on ? "on" : "off";
    }
}
