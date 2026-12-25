package dev.dokimos.core.internal;

import java.lang.reflect.Array;
import java.util.Collection;
import java.util.Map;

/** Rules for reading a tool failure from a value, shared by the evaluator and the integrations. */
public final class ToolErrors {

    private ToolErrors() {}

    /**
     * Returns whether the value of an {@code error} entry reports a failure.
     *
     * <p>Tools often send an empty entry when they succeed, so {@code null}, {@code false}, zero, blank text, the
     * text {@code "false"} and empty collections do not count.
     *
     * @param value the value of the entry (may be null)
     * @return true if the value reports a failure
     */
    public static boolean isErrorValue(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0;
        }
        if (value instanceof CharSequence text) {
            String trimmed = text.toString().trim();
            return !trimmed.isEmpty() && !trimmed.equalsIgnoreCase("false");
        }
        if (value instanceof Collection<?> collection) {
            return !collection.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        return !value.getClass().isArray() || Array.getLength(value) > 0;
    }

    /**
     * Returns whether a flag such as {@code isError} in the result of an MCP tool is set.
     *
     * @param value the value of the flag (may be null)
     * @return true if the value is {@code true}, as a boolean or as text
     */
    public static boolean isSet(Object value) {
        return value != null && "true".equalsIgnoreCase(value.toString().trim());
    }
}
