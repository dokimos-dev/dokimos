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
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OtlpAnyValue(
        String stringValue,
        Boolean boolValue,
        String intValue,
        Double doubleValue,
        ArrayValue arrayValue,
        KeyValueList kvlistValue) {

    /** A list of values. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ArrayValue(List<OtlpAnyValue> values) {}

    /** A map, written as a list of its entries. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record KeyValueList(List<OtlpKeyValue> values) {}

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
            try {
                return Long.parseLong(intValue);
            } catch (NumberFormatException e) {
                return intValue;
            }
        }
        return doubleValue;
    }

    /** Returns the Java value for this attribute, with lists and maps, or null when it is empty. */
    public Object unwrapStructured() {
        if (arrayValue != null) {
            List<Object> list = new ArrayList<>();
            if (arrayValue.values() != null) {
                for (OtlpAnyValue value : arrayValue.values()) {
                    list.add(value == null ? null : value.unwrapStructured());
                }
            }
            return list;
        }
        if (kvlistValue != null) {
            Map<String, Object> map = new LinkedHashMap<>();
            if (kvlistValue.values() != null) {
                for (OtlpKeyValue entry : kvlistValue.values()) {
                    if (entry != null && entry.key() != null) {
                        map.put(
                                entry.key(),
                                entry.value() == null ? null : entry.value().unwrapStructured());
                    }
                }
            }
            return map;
        }
        return unwrap();
    }
}
