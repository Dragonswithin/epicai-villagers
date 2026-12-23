package ai.epic.villagers.tools;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The named operations that an AI assistant may run in this plugin. Each one has typed inputs and a
 * description; {@link ToolSocket} serves them. The plugin's own commands and these operations should
 * ask the same owner, so that both always give the same answer and follow the same rules.
 *
 * <p><b>Reads</b> answer a question and leave the server as they found it: no world, inventory,
 * configuration, file or database change, no message to a player and no chunk load. A caller may run
 * any of them unasked.</p>
 *
 * <p><b>Changes</b> are offered only while the server's owner gives full access ({@link ToolAccess}).
 * A call never makes one: its {@link Planner} says what would happen, and {@link ToolPlans} carries
 * the plan out when the caller applies it.</p>
 *
 * <p><b>Commands</b> that change something are listed too, and never run here. A caller proposes one
 * to a person when it may not make changes, or when the catalog has no operation for that change.</p>
 *
 * <p>Inputs are checked before an operation sees them. An unknown name, a missing or mistyped
 * value and a number out of range are refused with a message that names what is valid. Immutable
 * and safe for any thread; the operations follow their {@link Lane}.</p>
 *
 * <p>This file is shared: every plugin with AI tools holds the same copy in its own package, so a
 * change belongs in all of them together.</p>
 */
public final class ToolCatalog {
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,47}");
    private static final int MAX_TEXT = 256;
    private static final String READ_ONLY = "This plugin lets an assistant look and change nothing. Only the server's owner can allow "
        + "changes: with ai-tools.access: full in the plugin's configuration and a restart.";

    private final String plugin;
    private final String version;
    private final String summary;
    private final Map<String, Operation> operations;
    private final List<Map<String, Object>> commands;
    private final List<String> order;

    private ToolCatalog(final Builder builder) {
        this.plugin = builder.plugin;
        this.version = builder.version;
        this.summary = builder.summary;
        this.operations = Map.copyOf(builder.operations);
        this.commands = List.copyOf(builder.commands);
        this.order = List.copyOf(builder.operations.keySet());
    }

    /** Where an operation runs. */
    public enum Lane {
        /**
         * The server thread, for everything that Bukkit or Paper owns. Keep it to a lookup: the
         * server does not tick meanwhile, and the caller gives up after a few seconds.
         */
        SERVER,
        /** A thread of its own, for files and databases. It may not touch Bukkit, Paper or live plugin state. */
        WORKER
    }

    /** Answers one checked call. */
    @FunctionalInterface
    public interface Handler {
        /**
         * Reads the answer.
         *
         * @param input the checked input, with defaults filled in
         * @return the answer, in the types {@link ToolJson#write} accepts; see {@link ToolJson#object}
         * @throws Exception a {@link ToolFailure} with a reason for the caller, or anything else for a fault
         */
        Map<String, Object> answer(Input input) throws Exception;
    }

    /**
     * Looks at a requested change on the server thread and says what it would do. It runs for the plan and again when the
     * plan is applied, and changes nothing itself. It refuses what the plugin's own command would refuse, by the same
     * rules, and a change that would change nothing.
     */
    @FunctionalInterface
    public interface Planner {
        /**
         * Decides one change.
         *
         * @param input the checked input, with defaults filled in
         * @return the change, ready to be made
         * @throws Exception a {@link ToolFailure} with the rule that forbids it, or anything else for a fault
         */
        Change plan(Input input) throws Exception;
    }

    /** Makes one planned change through the owner that the plugin's command uses. */
    @FunctionalInterface
    public interface Action {
        /**
         * Makes the change on the server thread, in the tick in which it was planned again.
         *
         * @return the same state as {@link Change#before()}, read back from its owner after the change and not repeated from the input
         * @throws Exception a {@link ToolFailure} when nothing was changed after all, or anything else for a fault
         */
        Map<String, Object> run() throws Exception;
    }

    /**
     * One change that was looked at and not made.
     *
     * <p>A plan is refused when its effect or its state before is another one by the time it is applied. Together they hold
     * what the decision rests on, and nothing that moves by itself, such as a time.</p>
     *
     * @param effect what will be different, in one or two sentences for the person who decides
     * @param before the state it replaces, in the types {@link ToolJson#write} accepts
     * @param undo how to get that state back, or null when nothing can, see {@link #permanent}
     * @param action makes the change
     */
    public record Change(String effect, Map<String, Object> before, String undo, Action action) {
        /** Requires every part, so that no plan can hide what it does. */
        public Change {
            if (effect.isBlank() || undo != null && undo.isBlank()) {
                throw new IllegalArgumentException("A change names its effect and how to undo it");
            }
            Objects.requireNonNull(before);
            Objects.requireNonNull(action);
        }

        /**
         * A change that nothing takes back. The plan says so, and applying it needs a second agreement.
         *
         * @param effect what will be different, and what is lost
         * @param before what is lost: the server log keeps it
         * @param action makes the change
         * @return the change
         */
        public static Change permanent(final String effect, final Map<String, Object> before, final Action action) {
            return new Change(effect, before, null, action);
        }
    }

    /**
     * One typed input of an operation.
     *
     * @param name lower-case name
     * @param kind what values it takes
     * @param required whether a call without it is refused
     * @param description what it selects, with an example when the form is not obvious
     * @param choices the only values allowed for a text, or empty for any text up to 256 characters
     * @param minimum the smallest whole number allowed
     * @param maximum the largest whole number allowed
     * @param fallback the value used when an optional input is left out, or null for none
     */
    public record Field(String name, Kind kind, boolean required, String description, List<String> choices,
                        long minimum, long maximum, Object fallback) {
        /** The JSON type of an input. */
        public enum Kind { STRING, INTEGER, BOOLEAN }

        /** Checks the declaration itself, so that a mistake fails in the plugin's tests. */
        public Field {
            if (!NAME.matcher(name).matches() || description.isBlank() || minimum > maximum) {
                throw new IllegalArgumentException("Bad input declaration " + name);
            }
            choices = List.copyOf(choices);
        }

        /**
         * A text that a call must give.
         *
         * @param name its name
         * @param description what it selects
         * @return the input
         */
        public static Field text(final String name, final String description) {
            return new Field(name, Kind.STRING, true, description, List.of(), 0, 0, null);
        }

        /**
         * A text that a call may leave out.
         *
         * @param name its name
         * @param description what it selects, and what happens without it
         * @return the input
         */
        public static Field optionalText(final String name, final String description) {
            return new Field(name, Kind.STRING, false, description, List.of(), 0, 0, null);
        }

        /**
         * One of a fixed set of words, which a call may leave out.
         *
         * @param name its name
         * @param description what it selects, and what happens without it
         * @param choices the words
         * @return the input
         */
        public static Field choice(final String name, final String description, final List<String> choices) {
            return new Field(name, Kind.STRING, false, description, choices, 0, 0, null);
        }

        /**
         * A whole number with a default.
         *
         * @param name its name
         * @param description what it sets
         * @param minimum the smallest allowed
         * @param maximum the largest allowed
         * @param fallback the value when it is left out
         * @return the input
         */
        public static Field integer(final String name, final String description, final long minimum, final long maximum,
                                    final long fallback) {
            return new Field(name, Kind.INTEGER, false, description, List.of(), minimum, maximum, fallback);
        }

        /**
         * A switch that is off unless a call turns it on.
         *
         * @param name its name
         * @param description what turning it on adds
         * @return the input
         */
        public static Field flag(final String name, final String description) {
            return new Field(name, Kind.BOOLEAN, false, description, List.of(), 0, 0, Boolean.FALSE);
        }

        /**
         * The same input for a call that has to give it, such as the word or number that a change sets.
         *
         * @return this input without a default
         */
        public Field mandatory() {
            return new Field(this.name, this.kind, true, this.description, this.choices, this.minimum, this.maximum, null);
        }

        private Map<String, Object> schema() {
            final Map<String, Object> schema = ToolJson.object("type", this.kind.name().toLowerCase(Locale.ROOT),
                "description", this.description);
            if (!this.choices.isEmpty()) {
                schema.put("enum", this.choices);
            } else if (this.kind == Kind.STRING) {
                schema.put("maxLength", MAX_TEXT);
            } else if (this.kind == Kind.INTEGER) {
                schema.put("minimum", this.minimum);
                schema.put("maximum", this.maximum);
            }
            if (this.fallback != null) {
                schema.put("default", this.fallback);
            }
            return schema;
        }

        private Object check(final Object value) throws ToolFailure {
            final boolean fits = switch (this.kind) {
                case STRING -> value instanceof String text && !text.isBlank() && text.length() <= MAX_TEXT
                    && (this.choices.isEmpty() || this.choices.contains(text));
                case INTEGER -> value instanceof Long number && number >= this.minimum && number <= this.maximum;
                case BOOLEAN -> value instanceof Boolean;
            };
            if (fits) {
                return value;
            }
            throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, this.name + " must be " + switch (this.kind) {
                case STRING -> this.choices.isEmpty() ? "a text of 1 to " + MAX_TEXT + " characters"
                    : "one of " + String.join(", ", this.choices);
                case INTEGER -> "a whole number from " + this.minimum + " to " + this.maximum;
                case BOOLEAN -> "true or false";
            });
        }
    }

    /** The checked inputs of one call. Two are equal when every value is. */
    public static final class Input {
        private final Map<String, Object> values;

        private Input(final Map<String, Object> values) {
            this.values = Collections.unmodifiableMap(values);
        }

        /**
         * A text input.
         *
         * @param name its declared name
         * @return the text, or null when an optional one was left out
         */
        public String text(final String name) {
            return (String) this.value(name);
        }

        /**
         * A whole-number input.
         *
         * @param name its declared name
         * @return the number, or its default
         */
        public int integer(final String name) {
            return Math.toIntExact((Long) this.value(name));
        }

        /**
         * A switch.
         *
         * @param name its declared name
         * @return whether the call turned it on
         */
        public boolean flag(final String name) {
            return (Boolean) this.value(name);
        }

        /** Every input with its value, for a plan and the server log. */
        Map<String, Object> values() {
            return this.values;
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof Input input && this.values.equals(input.values);
        }

        @Override
        public int hashCode() {
            return this.values.hashCode();
        }

        private Object value(final String name) {
            if (!this.values.containsKey(name)) {
                throw new IllegalArgumentException("Undeclared input " + name);
            }
            return this.values.get(name);
        }
    }

    /** A checked call: a read that is ready to run, or a change that is ready to be planned. Equal for the same operation and input. */
    record Call(Operation operation, Input input) {
        String name() {
            return this.operation.name();
        }

        boolean changes() {
            return this.operation.planner() != null;
        }

        Lane lane() {
            return this.operation.lane();
        }

        Map<String, Object> read() throws Exception {
            return this.operation.handler().answer(this.input);
        }

        Change plan() throws Exception {
            return Objects.requireNonNull(this.operation.planner().plan(this.input));
        }
    }

    /** One declared operation, with a handler when it reads and a planner when it changes something. */
    record Operation(String name, String title, String description, Lane lane, List<Field> fields, Handler handler, Planner planner) {
        Map<String, Object> describe() {
            final Map<String, Object> properties = new LinkedHashMap<>();
            final List<String> required = new ArrayList<>();
            for (final Field field : this.fields) {
                properties.put(field.name(), field.schema());
                if (field.required()) {
                    required.add(field.name());
                }
            }
            return ToolJson.object("name", this.name, "title", this.title, "description", this.description,
                "effect", this.planner == null ? "read" : "change",
                "input", ToolJson.object("type", "object", "properties", properties, "required", required,
                    "additionalProperties", false));
        }
    }

    /**
     * Starts the catalog of a plugin.
     *
     * @param plugin the plugin's name as in {@code plugin.yml}
     * @param version the running version
     * @param summary one sentence on what an assistant can find out here
     * @return an empty builder
     */
    public static Builder of(final String plugin, final String version, final String summary) {
        return new Builder(plugin, version, summary);
    }

    /** Everything a caller needs: the operations it may use with their input schemas, and the commands that change something. */
    Map<String, Object> describe(final ToolAccess access) {
        final Map<String, Object> catalog = ToolJson.object("plugin", this.plugin, "version", this.version, "summary", this.summary,
            "access", access.name().toLowerCase(Locale.ROOT));
        final List<Operation> offered = this.order.stream().map(this.operations::get)
            .filter(operation -> access == ToolAccess.FULL || operation.planner() == null).toList();
        if (offered.size() < this.order.size()) {
            catalog.put("accessNote", READ_ONLY);
        }
        catalog.put("operations", offered.stream().map(Operation::describe).toList());
        catalog.put("commands", this.commands);
        return catalog;
    }

    /** Checks a call without running it. A change is refused before anything else unless the access is full. */
    Call prepare(final String name, final Map<?, ?> given, final ToolAccess access) throws ToolFailure {
        final Operation operation = this.operations.get(name);
        if (operation == null) {
            throw new ToolFailure(ToolFailure.Code.UNKNOWN_TOOL, "Unknown operation. Valid: " + String.join(", ", this.order));
        }
        if (operation.planner() != null && access != ToolAccess.FULL) {
            throw new ToolFailure(ToolFailure.Code.FORBIDDEN, READ_ONLY);
        }
        final Map<String, Object> values = new LinkedHashMap<>();
        for (final Field field : operation.fields()) {
            final Object value = given.get(field.name());
            if (value != null) {
                values.put(field.name(), field.check(value));
            } else if (field.required()) {
                throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, field.name() + " is required: " + field.description());
            } else {
                values.put(field.name(), field.fallback());
            }
        }
        for (final Object unknown : given.keySet()) {
            if (!values.containsKey(unknown)) {
                throw new ToolFailure(ToolFailure.Code.INVALID_INPUT, "Unknown input. " + name + " takes "
                    + (values.isEmpty() ? "none" : String.join(", ", values.keySet())));
            }
        }
        return new Call(operation, new Input(values));
    }

    /** The plugin's name, for messages and thread names. */
    String plugin() {
        return this.plugin;
    }

    /** Collects a plugin's operations in the order in which callers should see them. */
    public static final class Builder {
        private final String plugin;
        private final String version;
        private final String summary;
        private final Map<String, Operation> operations = new LinkedHashMap<>();
        private final List<Map<String, Object>> commands = new ArrayList<>();

        private Builder(final String plugin, final String version, final String summary) {
            this.plugin = Objects.requireNonNull(plugin);
            this.version = Objects.requireNonNull(version);
            this.summary = Objects.requireNonNull(summary);
        }

        /**
         * Adds an operation that only reads.
         *
         * @param name lower-case name with underscores, unique in this plugin
         * @param title a short label
         * @param description what it answers and when to use it
         * @param lane where the handler runs
         * @param fields its inputs
         * @param handler the read itself
         * @return this builder
         */
        public Builder read(final String name, final String title, final String description, final Lane lane,
                            final List<Field> fields, final Handler handler) {
            return this.add(new Operation(name, title, description, lane, List.copyOf(fields), Objects.requireNonNull(handler), null));
        }

        /**
         * Adds an operation that changes something. It is offered with full access only, and a call gets a plan.
         *
         * @param name lower-case name with underscores, unique in this plugin
         * @param title a short label
         * @param description what it changes, for whom, and when to use it
         * @param fields its inputs; a value to set should be {@link Field#mandatory()}
         * @param planner decides the change
         * @return this builder
         */
        public Builder change(final String name, final String title, final String description, final List<Field> fields,
                              final Planner planner) {
            return this.add(new Operation(name, title, description, Lane.SERVER, List.copyOf(fields), null,
                Objects.requireNonNull(planner)));
        }

        private Builder add(final Operation operation) {
            if (!NAME.matcher(operation.name()).matches() || operation.description().isBlank()
                || operation.fields().stream().map(Field::name).distinct().count() != operation.fields().size()) {
                throw new IllegalArgumentException("Bad operation declaration " + operation.name());
            }
            if (this.operations.putIfAbsent(operation.name(), operation) != null) {
                throw new IllegalArgumentException("Repeated operation " + operation.name());
            }
            return this;
        }

        /**
         * Names a command that changes something, whether or not an operation does the same. It is only described here, never run.
         *
         * @param usage the command as typed, with its arguments
         * @param effect what it changes, and whether and how that can be undone
         * @return this builder
         */
        public Builder command(final String usage, final String effect) {
            this.commands.add(ToolJson.object("usage", usage, "effect", effect));
            return this;
        }

        /**
         * Finishes the catalog.
         *
         * @return the immutable catalog
         */
        public ToolCatalog build() {
            if (this.operations.isEmpty()) {
                throw new IllegalArgumentException("A catalog needs an operation");
            }
            return new ToolCatalog(this);
        }
    }
}
