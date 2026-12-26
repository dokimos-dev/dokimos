package dev.dokimos.langfuse;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.databind.util.TokenBuffer;
import java.io.IOException;
import java.io.StringWriter;
import java.lang.reflect.RecordComponent;
import java.time.temporal.TemporalAccessor;
import java.time.temporal.TemporalAmount;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

/**
 * Converts any value to JSON. Task outputs can hold types that Jackson does not know, objects that contain
 * themselves, and objects that would become far larger as JSON. The conversion is limited in all of these
 * cases. Equal values give equal JSON in every JVM, because item ids are calculated from it.
 */
final class LangfuseJson {

    static final String CUT = "...";

    private static final int MAX_DEPTH = 100;
    private static final int MAX_NODES = 200_000;
    private static final int MAX_OBJECT_CHARS = 5_000_000;

    @SuppressWarnings("unchecked")
    private static final Class<Set<?>> SET = (Class<Set<?>>) (Class<?>) Set.class;

    static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
            .addModule(new SimpleModule()
                    .addSerializer(TemporalAccessor.class, ToStringSerializer.instance)
                    .addSerializer(TemporalAmount.class, ToStringSerializer.instance)
                    .addSerializer(SET, new SetSerializer()))
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private final Set<Object> parents = Collections.newSetFromMap(new IdentityHashMap<>());
    private int nodes;

    private LangfuseJson() {}

    static JsonNode toNode(Object value) {
        return new LangfuseJson().convert(value);
    }

    static String write(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not write JSON", e);
        }
    }

    static JsonNode parse(String body) {
        try {
            JsonNode node = body != null ? MAPPER.readTree(body) : null;
            return node != null ? node : MAPPER.missingNode();
        } catch (JsonProcessingException e) {
            return MAPPER.missingNode();
        }
    }

    /** Applies the function to every text value, but not to the names of the fields. */
    static JsonNode mapText(JsonNode node, UnaryOperator<String> function) {
        if (node.isTextual()) {
            return text(function.apply(node.textValue()));
        }
        if (node.isObject()) {
            ObjectNode mapped = MAPPER.createObjectNode();
            node.fields().forEachRemaining(field -> mapped.set(field.getKey(), mapText(field.getValue(), function)));
            return mapped;
        }
        if (node.isArray()) {
            ArrayNode mapped = MAPPER.createArrayNode();
            node.forEach(item -> mapped.add(mapText(item, function)));
            return mapped;
        }
        return node;
    }

    private JsonNode convert(Object value) {
        nodes++;
        if (value == null) {
            return MAPPER.nullNode();
        }
        if (value instanceof CharSequence text) {
            return text(text.toString());
        }
        if (value instanceof JsonNode node) {
            return node;
        }
        if (value instanceof Map<?, ?> || value instanceof Collection<?> || value instanceof Object[]) {
            return container(value);
        }
        if (value instanceof Record && !hasJacksonAnnotations(value.getClass())) {
            return container(value);
        }
        if (value instanceof Number || value instanceof Boolean) {
            return MAPPER.valueToTree(value);
        }
        return object(value);
    }

    private JsonNode container(Object value) {
        if (parents.size() >= MAX_DEPTH || nodes >= MAX_NODES || !parents.add(value)) {
            return text(CUT);
        }
        try {
            if (value instanceof Map<?, ?> map) {
                return map(map);
            }
            if (value instanceof Record) {
                return record(value);
            }
            return array(value instanceof Object[] items ? Arrays.asList(items) : (Collection<?>) value);
        } finally {
            parents.remove(value);
        }
    }

    private ObjectNode map(Map<?, ?> map) {
        Map<String, Object> sorted = new TreeMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (nodes + sorted.size() >= MAX_NODES) {
                sorted.put(CUT, null);
                break;
            }
            sorted.put(name(entry.getKey()), entry.getValue());
        }
        ObjectNode node = MAPPER.createObjectNode();
        sorted.forEach((key, entry) -> node.set(key, convert(entry)));
        return node;
    }

    private ObjectNode record(Object value) {
        ObjectNode node = MAPPER.createObjectNode();
        for (RecordComponent component : value.getClass().getRecordComponents()) {
            Object part;
            try {
                component.getAccessor().trySetAccessible();
                part = component.getAccessor().invoke(value);
            } catch (ReflectiveOperationException | RuntimeException e) {
                part = CUT;
            }
            node.set(component.getName(), convert(part));
        }
        return node;
    }

    private ArrayNode array(Collection<?> items) {
        List<JsonNode> converted = new ArrayList<>();
        for (Object item : items) {
            if (nodes >= MAX_NODES) {
                converted.add(text(CUT));
                break;
            }
            converted.add(convert(item));
        }
        if (hasRandomOrder(items)) {
            converted.sort(Comparator.comparing(JsonNode::toString));
        }
        return MAPPER.createArrayNode().addAll(converted);
    }

    /** Any other type, with Jackson. A bean can contain itself too, so this limits the size of the text. */
    private JsonNode object(Object value) {
        try {
            LimitedWriter writer = new LimitedWriter();
            MAPPER.writeValue(writer, value);
            JsonNode node = MAPPER.readTree(writer.toString());
            // Jackson found no properties, but toString can still say something.
            return node.isObject() && node.isEmpty() ? text(name(value)) : node;
        } catch (IOException | RuntimeException | StackOverflowError e) {
            return text(name(value));
        }
    }

    /** The text of a value, without the address in memory that differs each time. */
    private static String name(Object value) {
        if (value == null) {
            return "null";
        }
        String type = value.getClass().getName();
        try {
            String text = String.valueOf(value.toString());
            return text.equals(type + "@" + Integer.toHexString(System.identityHashCode(value))) ? type : text;
        } catch (RuntimeException | StackOverflowError e) {
            return type;
        }
    }

    private static boolean hasJacksonAnnotations(Class<?> type) {
        return Arrays.stream(type.getAnnotations()).anyMatch(annotation -> isJackson(annotation.annotationType()))
                || Arrays.stream(type.getRecordComponents())
                        .flatMap(component ->
                                Arrays.stream(component.getAccessor().getAnnotations()))
                        .anyMatch(annotation -> isJackson(annotation.annotationType()));
    }

    private static boolean isJackson(Class<?> annotation) {
        return annotation.getName().startsWith("com.fasterxml.jackson.");
    }

    private static boolean hasRandomOrder(Object items) {
        return items instanceof Set<?> && !(items instanceof SortedSet<?>) && !(items instanceof LinkedHashSet<?>);
    }

    private static JsonNode text(String text) {
        if (text == null) {
            throw new IllegalStateException("The redact function returned null");
        }
        return MAPPER.getNodeFactory().textNode(text);
    }

    private static final class LimitedWriter extends StringWriter {
        private void check(int length) {
            if (getBuffer().length() + length > MAX_OBJECT_CHARS) {
                throw new IllegalStateException("The object is too large");
            }
        }

        @Override
        public void write(int c) {
            check(1);
            super.write(c);
        }

        @Override
        public void write(char[] chars, int offset, int length) {
            check(length);
            super.write(chars, offset, length);
        }

        @Override
        public void write(String text) {
            check(text.length());
            super.write(text);
        }

        @Override
        public void write(String text, int offset, int length) {
            check(length);
            super.write(text, offset, length);
        }
    }

    /** Sorts the sets inside of beans, as {@link #array} does for the others. */
    private static final class SetSerializer extends JsonSerializer<Set<?>> {
        @Override
        public void serialize(Set<?> items, JsonGenerator generator, SerializerProvider provider) throws IOException {
            List<JsonNode> nodes = new ArrayList<>();
            for (Object item : items) {
                // The nodes are not written yet, so the writer cannot limit them.
                Integer count = (Integer) provider.getAttribute(SetSerializer.class);
                provider.setAttribute(SetSerializer.class, count == null ? 1 : count + 1);
                if (count != null && count >= MAX_NODES) {
                    throw new IllegalStateException("The object is too large");
                }
                TokenBuffer buffer = new TokenBuffer(MAPPER, false);
                provider.defaultSerializeValue(item, buffer);
                nodes.add(MAPPER.readTree(buffer.asParser()));
            }
            if (hasRandomOrder(items)) {
                nodes.sort(Comparator.comparing(JsonNode::toString));
            }
            generator.writeStartArray();
            for (JsonNode node : nodes) {
                generator.writeTree(node);
            }
            generator.writeEndArray();
        }
    }
}
