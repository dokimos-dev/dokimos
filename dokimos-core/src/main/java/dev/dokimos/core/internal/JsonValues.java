package dev.dokimos.core.internal;

import com.fasterxml.jackson.databind.util.RawValue;
import java.io.IOException;
import java.lang.reflect.Array;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Prepares any value, such as the output of a task, for showing it as JSON. Internal API. */
public final class JsonValues {

    private JsonValues() {}

    /**
     * Turns a value into maps, lists, texts, numbers and booleans. Other objects become their text and are not read
     * through their getters, because that can lose the content or show what {@code toString()} hides.
     *
     * @param value the value (may be null)
     * @return the value for the JSON mapper
     * @throws IllegalArgumentException if a record cannot be read
     */
    public static Object of(Object value) {
        if (value == null || value instanceof Boolean) {
            return value;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, entry) -> result.put(String.valueOf(key), of(entry)));
            return result;
        }
        if (value instanceof Collection<?> collection) {
            List<Object> list = new ArrayList<>();
            collection.forEach(element -> list.add(of(element)));
            return list;
        }
        // Bytes are images or audio, and as a list of numbers they can fill the memory
        if (value.getClass().isArray() && !(value instanceof byte[])) {
            List<Object> list = new ArrayList<>();
            for (int i = 0; i < Array.getLength(value); i++) {
                list.add(of(Array.get(value, i)));
            }
            return list;
        }
        String text = String.valueOf(value.toString());
        if (value instanceof Record record) {
            Map<String, Object> components = components(record);
            // Without components, only the text has the name that tells Approve[] from Reject[]
            if (components.isEmpty() || !text.equals(generatedText(record, components))) {
                return isJson(text) ? new RawValue(text) : text;
            }
            components.replaceAll((name, component) -> of(component));
            return components;
        }
        if (value.getClass().getName().startsWith("java.")) {
            return value instanceof Number ? value : text;
        }
        // The JSON types of other libraries print JSON
        boolean canBeJson = !(value instanceof CharSequence) && !(value instanceof Enum);
        return canBeJson && isJson(text) ? new RawValue(text) : text;
    }

    private static Map<String, Object> components(Record record) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (RecordComponent component : record.getClass().getRecordComponents()) {
            try {
                component.getAccessor().setAccessible(true);
                result.put(component.getName(), component.getAccessor().invoke(record));
            } catch (ReflectiveOperationException e) {
                throw new IllegalArgumentException("Could not read " + component, e);
            }
        }
        return result;
    }

    /** The text of a record that does not have its own {@code toString()}. */
    private static String generatedText(Record record, Map<String, Object> components) {
        return components.entrySet().stream()
                .map(component -> component.getKey() + "=" + component.getValue())
                .collect(Collectors.joining(", ", record.getClass().getSimpleName() + "[", "]"));
    }

    private static boolean isJson(String text) {
        try {
            return !text.isBlank() && Json.reader().readTree(text) != null;
        } catch (IOException e) {
            return false;
        }
    }
}
