package dev.dokimos.server.dto.v1.otlp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The OTLP {@code AnyValue} union in its JSON encoding. Exactly one field is set per value. Attributes are
 * flattened with {@link #unwrap()}, which reads only the scalar variants. {@link #unwrapStructured()} also
 * reads lists and maps, for the few attributes that need them.
 *
 * <p>Lists and maps are kept as plain JSON values, so one with an unexpected shape never fails the whole request.
 *
 * @param arrayValue  a list, in the form {@code {"values": [<any value>]}}
 * @param kvlistValue a map, in the form {@code {"values": [{"key": "a", "value": <any value>}]}}
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OtlpAnyValue(
        String stringValue,
        Boolean boolValue,
        String intValue,
        Double doubleValue,
        Object arrayValue,
        Object kvlistValue) {

    /**
     * Returns the scalar Java value for this attribute, or null when no scalar variant is set.
     * {@code intValue} arrives as a JSON string per the OTLP encoding and is parsed to a long.
     */
    public Object unwrap() {
        if (stringValue != null) {
            return stringValue;
        }
        if (boolValue != null) {
            return boolValue;
        }
        if (intValue != null) {
            return parseInteger(intValue);
        }
        return doubleValue;
    }

    /**
     * Returns the Java value for this attribute, with lists and maps. Returns null when it is empty or a list or map
     * does not have the expected form.
     */
    public Object unwrapStructured() {
        if (arrayValue != null) {
            return list(arrayValue);
        }
        return kvlistValue != null ? map(kvlistValue) : unwrap();
    }

    private static Object parseInteger(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return value;
        }
    }

    private static Object plain(Object anyValue) {
        if (!(anyValue instanceof Map<?, ?> value)) {
            return null;
        }
        if (value.get("arrayValue") != null) {
            return list(value.get("arrayValue"));
        }
        if (value.get("kvlistValue") != null) {
            return map(value.get("kvlistValue"));
        }
        if (value.get("intValue") instanceof String integer) {
            return parseInteger(integer);
        }
        if (value.get("doubleValue") instanceof Number number) {
            // JSON can write 21.0 as 21.
            return number.doubleValue();
        }
        for (String scalar : List.of("stringValue", "boolValue", "intValue", "doubleValue")) {
            if (value.get(scalar) != null) {
                return value.get(scalar);
            }
        }
        return null;
    }

    private static List<Object> list(Object arrayValue) {
        List<?> values = values(arrayValue);
        if (values == null) {
            return null;
        }
        List<Object> result = new ArrayList<>();
        values.forEach(value -> result.add(plain(value)));
        return result;
    }

    private static Map<String, Object> map(Object kvlistValue) {
        List<?> entries = values(kvlistValue);
        if (entries == null) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Object entry : entries) {
            if (entry instanceof Map<?, ?> keyValue && keyValue.get("key") instanceof String key) {
                result.put(key, plain(keyValue.get("value")));
            }
        }
        return result;
    }

    /** Returns the values of a list or map, or null for another shape. Exporters may leave out an empty list. */
    private static List<?> values(Object container) {
        if (!(container instanceof Map<?, ?> fields)) {
            return null;
        }
        Object values = fields.get("values");
        if (values == null) {
            return List.of();
        }
        return values instanceof List<?> list ? list : null;
    }
}
