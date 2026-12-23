package ai.epic.villagers.tools;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Strict JSON for this plugin's AI tools: reads one request and writes one answer with the JDK
 * alone, because some of the plugins that share this file may not name a Paper class.
 *
 * <p>Reading gives {@code Map<String, Object>} in document order, {@code List<Object>},
 * {@code String}, {@code Long}, {@code Double}, {@code Boolean} and {@code null}. A repeated key,
 * text after the value, nesting deeper than {@link #MAX_DEPTH} and every other departure from
 * RFC 8259 is an {@link IllegalArgumentException}. Writing accepts the same values and any other
 * {@link Number} that is finite. It refuses every other type: an answer names each thing it gives
 * away, so a new private field cannot appear in one by accident. Stateless.</p>
 *
 * <p>This file is shared: every plugin with AI tools holds the same copy in its own package, so a
 * change belongs in all of them together.</p>
 */
public final class ToolJson {
    static final int MAX_DEPTH = 32;

    private ToolJson() {
    }

    /**
     * Builds an ordered object from alternating names and values.
     *
     * @param namesAndValues a name, its value, the next name and so on
     * @return a new mutable map in the given order
     */
    public static Map<String, Object> object(final Object... namesAndValues) {
        if (namesAndValues.length % 2 != 0) {
            throw new IllegalArgumentException("A name has no value");
        }
        final Map<String, Object> object = new LinkedHashMap<>();
        for (int index = 0; index < namesAndValues.length; index += 2) {
            if (object.put((String) namesAndValues[index], namesAndValues[index + 1]) != null) {
                throw new IllegalArgumentException("Repeated name " + namesAndValues[index]);
            }
        }
        return object;
    }

    /**
     * Writes a value as compact JSON on one line.
     *
     * @param value a map with string keys, an iterable, a string, a finite number, a boolean or null
     * @return its JSON text
     */
    public static String write(final Object value) {
        final StringBuilder out = new StringBuilder(256);
        write(value, out, 0);
        return out.toString();
    }

    /**
     * Reads one JSON value.
     *
     * @param text the whole document
     * @return the value, in the types this class names
     */
    static Object read(final String text) {
        final Reader reader = new Reader(text);
        final Object value = reader.value(0);
        reader.end();
        return value;
    }

    private static void write(final Object value, final StringBuilder out, final int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("Nested too deeply");
        }
        switch (value) {
            case null -> out.append("null");
            case CharSequence text -> quote(text, out);
            case Boolean flag -> out.append(flag.booleanValue());
            case Number number -> number(number, out);
            case Map<?, ?> object -> {
                out.append('{');
                String separator = "";
                for (final Map.Entry<?, ?> entry : object.entrySet()) {
                    out.append(separator);
                    quote((String) entry.getKey(), out);
                    out.append(':');
                    write(entry.getValue(), out, depth + 1);
                    separator = ",";
                }
                out.append('}');
            }
            case Iterable<?> list -> {
                out.append('[');
                String separator = "";
                for (final Object item : list) {
                    out.append(separator);
                    write(item, out, depth + 1);
                    separator = ",";
                }
                out.append(']');
            }
            default -> throw new IllegalArgumentException("No JSON form for " + value.getClass().getName());
        }
    }

    private static void number(final Number number, final StringBuilder out) {
        if (number instanceof Double || number instanceof Float) {
            final double value = number.doubleValue();
            if (!Double.isFinite(value)) {
                throw new IllegalArgumentException("Not a finite number");
            }
        } else if (!(number instanceof Long || number instanceof Integer || number instanceof Short
            || number instanceof Byte || number instanceof BigInteger || number instanceof BigDecimal)) {
            throw new IllegalArgumentException("No JSON form for " + number.getClass().getName());
        }
        out.append(number);
    }

    private static void quote(final CharSequence text, final StringBuilder out) {
        out.append('"');
        for (int index = 0; index < text.length(); index++) {
            final char character = text.charAt(index);
            switch (character) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (character < 0x20 || loneSurrogate(text, index)) {
                        out.append(String.format("\\u%04x", (int) character));
                    } else {
                        out.append(character);
                    }
                }
            }
        }
        out.append('"');
    }

    /** Half of a surrogate pair has no UTF-8 form, so it must leave as an escape. */
    private static boolean loneSurrogate(final CharSequence text, final int index) {
        final char character = text.charAt(index);
        if (Character.isHighSurrogate(character)) {
            return index + 1 == text.length() || !Character.isLowSurrogate(text.charAt(index + 1));
        }
        return Character.isLowSurrogate(character) && (index == 0 || !Character.isHighSurrogate(text.charAt(index - 1)));
    }

    /** A cursor over one document. */
    private static final class Reader {
        private final String text;
        private int at;

        Reader(final String text) {
            this.text = text;
        }

        Object value(final int depth) {
            if (depth > MAX_DEPTH) {
                throw this.wrong("nested too deeply");
            }
            this.space();
            if (this.at == this.text.length()) {
                throw this.wrong("ends too early");
            }
            return switch (this.text.charAt(this.at)) {
                case '{' -> this.object(depth);
                case '[' -> this.list(depth);
                case '"' -> this.string();
                case 't' -> this.word("true", Boolean.TRUE);
                case 'f' -> this.word("false", Boolean.FALSE);
                case 'n' -> this.word("null", null);
                default -> this.numeral();
            };
        }

        void end() {
            this.space();
            if (this.at != this.text.length()) {
                throw this.wrong("has text after the value");
            }
        }

        private Map<String, Object> object(final int depth) {
            final Map<String, Object> object = new LinkedHashMap<>();
            this.at++;
            this.space();
            if (this.take('}')) {
                return object;
            }
            do {
                this.space();
                if (this.at == this.text.length() || this.text.charAt(this.at) != '"') {
                    throw this.wrong("needs a quoted name");
                }
                final String name = this.string();
                this.space();
                this.need(':');
                if (object.containsKey(name)) {
                    throw this.wrong("repeats a name");
                }
                object.put(name, this.value(depth + 1));
                this.space();
            } while (this.take(','));
            this.need('}');
            return object;
        }

        private List<Object> list(final int depth) {
            final List<Object> list = new ArrayList<>();
            this.at++;
            this.space();
            if (this.take(']')) {
                return list;
            }
            do {
                list.add(this.value(depth + 1));
                this.space();
            } while (this.take(','));
            this.need(']');
            return list;
        }

        private String string() {
            final StringBuilder out = new StringBuilder();
            this.at++;
            while (this.at < this.text.length()) {
                final char character = this.text.charAt(this.at++);
                if (character == '"') {
                    return out.toString();
                }
                if (character < 0x20) {
                    throw this.wrong("has an unescaped control character");
                }
                out.append(character == '\\' ? this.escape() : character);
            }
            throw this.wrong("has an unfinished string");
        }

        private char escape() {
            if (this.at == this.text.length()) {
                throw this.wrong("has an unfinished escape");
            }
            final char kind = this.text.charAt(this.at++);
            return switch (kind) {
                case '"', '\\', '/' -> kind;
                case 'b' -> '\b';
                case 'f' -> '\f';
                case 'n' -> '\n';
                case 'r' -> '\r';
                case 't' -> '\t';
                case 'u' -> {
                    int code = 0;
                    for (int digit = 0; digit < 4; digit++) {
                        final int value = this.at < this.text.length() ? hex(this.text.charAt(this.at++)) : -1;
                        if (value < 0) {
                            throw this.wrong("has a broken \\u escape");
                        }
                        code = code * 16 + value;
                    }
                    yield (char) code;
                }
                default -> throw this.wrong("has an unknown escape");
            };
        }

        private static int hex(final char character) {
            return character < 0x80 ? Character.digit(character, 16) : -1;
        }

        private Object numeral() {
            final int start = this.at;
            this.take('-');
            final int whole = this.digits();
            if (whole == 0 || whole > 1 && this.text.charAt(this.at - whole) == '0') {
                throw this.wrong("has an unexpected character");
            }
            boolean integer = true;
            if (this.take('.')) {
                integer = false;
                if (this.digits() == 0) {
                    throw this.wrong("has a broken number");
                }
            }
            if (this.take('e') || this.take('E')) {
                integer = false;
                if (!this.take('+')) {
                    this.take('-');
                }
                if (this.digits() == 0) {
                    throw this.wrong("has a broken number");
                }
            }
            final String number = this.text.substring(start, this.at);
            if (integer && number.length() <= 18) {
                return Long.valueOf(number);
            }
            final double value = Double.parseDouble(number);
            if (!Double.isFinite(value)) {
                throw this.wrong("has a number out of range");
            }
            return value;
        }

        private int digits() {
            final int start = this.at;
            while (this.at < this.text.length() && this.text.charAt(this.at) >= '0' && this.text.charAt(this.at) <= '9') {
                this.at++;
            }
            return this.at - start;
        }

        private Object word(final String word, final Object value) {
            if (!this.text.startsWith(word, this.at)) {
                throw this.wrong("has an unexpected character");
            }
            this.at += word.length();
            return value;
        }

        private void space() {
            while (this.at < this.text.length() && " \t\r\n".indexOf(this.text.charAt(this.at)) >= 0) {
                this.at++;
            }
        }

        private boolean take(final char expected) {
            if (this.at < this.text.length() && this.text.charAt(this.at) == expected) {
                this.at++;
                return true;
            }
            return false;
        }

        private void need(final char expected) {
            if (!this.take(expected)) {
                throw this.wrong("needs '" + expected + "'");
            }
        }

        private IllegalArgumentException wrong(final String what) {
            return new IllegalArgumentException("The JSON " + what + " at character " + this.at);
        }
    }
}
