package ai.epic.villagers.runtime;

import java.util.Objects;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * The logger every behavior coordinator writes its residents' activity to: what each one starts,
 * finishes, waits for or is refused. Its lines reach the plugin's own logger, under the plugin's
 * prefix, only while activity logging is on; warnings and worse always do.
 *
 * <p>Live 2026-11-07 on the test server with no player online, these lines were about 30 a minute ("digs
 * nothing: it is not awake", "starts no field work", a runtime update each pass), so they are off
 * by default ({@code logging.activity} in {@code config.yml}) and an operator turns them on for a
 * test window with {@code /epicaivillagers activity-log on}, no restart needed, as an AI assistant with full
 * access may with {@code set_activity_log}; the choice is kept in the
 * database ({@link #keepChoiceIn}) and taken up again at the next start. Made by
 * {@code EpicAiVillagersPlugin} and handed to {@link VillagerRuntimeHost}; lifecycle, reconciliation, population and replacement lines keep the
 * plugin's logger. The switch is volatile, so the command may flip it while a pass logs; the
 * records themselves are written on the caller's thread. It counts what it is offered and what it
 * passes on ({@link #tally}), so a silent server log can be told from silent villages.</p>
 */
public final class VillagerActivityLogger extends Logger {
    private final Logger plugin;
    private volatile boolean enabled;
    private volatile long offered;
    private volatile long passed;
    private volatile String lastPassed = "";
    private volatile long lastPassedMillis;

    /**
     * @param plugin the plugin's logger, which writes every record that passes
     * @param enabled whether activity lines pass from the start
     */
    public VillagerActivityLogger(final Logger plugin, final boolean enabled) {
        super(Objects.requireNonNull(plugin, "plugin").getName() + ".activity", null);
        this.plugin = plugin;
        this.enabled = enabled;
        this.setParent(plugin);
        this.setUseParentHandlers(false);
    }

    /**
     * Gives the logger for a line that says a state was taken up at start (a kept plan, a kept hold, a pit left):
     * such a line is written once, before an operator can have switched activity lines on, and under the switch it
     * would be said to nobody (Minds, 2026-11-13).
     *
     * @param logger an owner's logger
     * @return the plugin's own logger when the owner writes through the activity switch, else the logger itself
     */
    public static Logger plain(final Logger logger) {
        return logger instanceof VillagerActivityLogger activity ? activity.plugin : logger;
    }

    /** The database meta name holding an operator's last choice of activity lines, {@code on} or {@code off}. */
    public static final String CHOICE = "activity_log";

    private ai.epic.villagers.storage.VillagerDatabase kept;

    /**
     * Takes up an operator's last choice of activity lines, kept in the database, over the config's start value, and keeps
     * every later choice there, so a restart does not switch them off (Minds, as director, 2026-11-15: after a restart on
     * the test server the lines were off until switched on by hand, and the barricade adoption's lines were never seen).
     *
     * @param database the open database
     * @throws java.io.IOException when the choice cannot be read
     */
    public void keepChoiceIn(final ai.epic.villagers.storage.VillagerDatabase database) throws java.io.IOException {
        this.kept = Objects.requireNonNull(database, "database");
        this.keptChoice().ifPresent(choice -> this.enabled = choice);
    }

    /**
     * Reads what the next start will take up. A choice that {@link #setEnabled} could not keep is not in it.
     *
     * @return the kept choice, or empty while no operator has made one and {@code logging.activity} decides
     * @throws java.io.IOException when the database cannot be read
     */
    public Optional<Boolean> keptChoice() throws java.io.IOException {
        return this.kept == null ? Optional.empty() : this.kept.meta(CHOICE).map("on"::equals);
    }

    /** @param enabled whether activity lines below {@code WARNING} pass from now on, kept for the next start too */
    public void setEnabled(final boolean enabled) {
        this.enabled = enabled;
        if (this.kept != null) {
            try {
                this.kept.meta(CHOICE, enabled ? "on" : "off");
            } catch (java.io.IOException failure) {
                this.plugin.warning("The activity lines' switch could not be kept for the next start (" + failure.getMessage() + ").");
            }
        }
    }

    /** @return whether activity lines below {@code WARNING} pass */
    public boolean enabled() {
        return this.enabled;
    }

    @Override
    public boolean isLoggable(final Level level) {
        return (this.enabled || level.intValue() >= Level.WARNING.intValue()) && this.plugin.isLoggable(level);
    }

    @Override
    public void log(final LogRecord record) {
        this.offered++;
        if (this.isLoggable(record.getLevel())) {
            this.passed++;
            this.lastPassed = String.valueOf(record.getMessage());
            this.lastPassedMillis = record.getMillis();
            this.plugin.log(record);
        }
    }

    /**
     * Says what went through this logger, for an operator who sees no activity lines in the server log: how many
     * records the coordinators offered since the start, how many were passed on to the plugin's logger, and the
     * last of those with its age. Records a coordinator did not build because {@link #isLoggable} said no are not
     * counted as offered.
     *
     * @return one line
     */
    public String tally() {
        return this.offered + " lines offered since the start, " + this.passed + " passed on to the plugin's logger"
            + (this.passed == 0 ? "" : ", the last " + (System.currentTimeMillis() - this.lastPassedMillis) / 1000L + " s ago: \""
                + (this.lastPassed.length() > 120 ? this.lastPassed.substring(0, 120) + "…" : this.lastPassed) + "\"");
    }
}
