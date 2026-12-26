package dev.dokimos.langfuse;

import com.fasterxml.jackson.annotation.JacksonAnnotation;
import com.fasterxml.jackson.core.Base64Variant;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.util.JsonGeneratorDelegate;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationConfig;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.cfg.CacheProvider;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ser.ContextualSerializer;
import com.fasterxml.jackson.databind.ser.DefaultSerializerProvider;
import com.fasterxml.jackson.databind.ser.SerializerFactory;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.time.temporal.TemporalAccessor;
import java.time.temporal.TemporalAmount;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.BaseStream;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/**
 * Converts any value to JSON. This class walks through maps, collections and arrays, so that one value that
 * does not work leaves the others in place. Jackson writes everything else.
 * <p>
 * A value that cannot be converted becomes a marker such as {@code <com.example.Answer>}. It never becomes the
 * result of its {@code toString()}, which can hold what the Jackson annotations of the type hide.
 */
final class LangfuseJson {

    static final String CYCLE = "<contains itself>";
    static final String TOO_LARGE = "<too large>";

    private static final int MAX_DEPTH = 100;
    private static final int MAX_NODES = 200_000;
    private static final int MAX_OBJECT_CHARS = 5_000_000;

    static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            // Without this, reading a bean with the map keys 1 and "1" would lose an entry silently.
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .addModule(new SimpleModule()
                    .addSerializer(TemporalAccessor.class, ToStringSerializer.instance)
                    .addSerializer(TemporalAmount.class, ToStringSerializer.instance)
                    .addSerializer(Optional.class, new Replacing<>(value -> value.orElse(null), null))
                    .addSerializer(
                            OptionalInt.class,
                            new Replacing<>(value -> value.isPresent() ? value.getAsInt() : null, null))
                    .addSerializer(
                            OptionalLong.class,
                            new Replacing<>(value -> value.isPresent() ? value.getAsLong() : null, null))
                    .addSerializer(
                            OptionalDouble.class,
                            new Replacing<>(value -> value.isPresent() ? value.getAsDouble() : null, null))
                    // Reading these would leave nothing for the application.
                    .addSerializer(Iterator.class, new Replacing<>(LangfuseJson::marker, null))
                    .addSerializer(BaseStream.class, new Replacing<>(LangfuseJson::marker, null)))
            .build();

    static {
        MAPPER.setSerializerProvider(new MarkingProvider());
    }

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

    /**
     * A text that does not depend on the order of the fields. The order of arrays counts, because the same
     * documents in another order can be another example.
     */
    static String canonical(JsonNode node) {
        if (node.isObject()) {
            List<String> fields = new ArrayList<>();
            node.fields()
                    .forEachRemaining(
                            field -> fields.add(write(text(field.getKey())) + ":" + canonical(field.getValue())));
            return fields.stream().sorted().collect(Collectors.joining(",", "{", "}"));
        }
        if (node.isArray()) {
            return StreamSupport.stream(node.spliterator(), false)
                    .map(LangfuseJson::canonical)
                    .collect(Collectors.joining(",", "[", "]"));
        }
        return write(node);
    }

    static JsonNode parse(String body) {
        try {
            JsonNode node = body != null ? MAPPER.readTree(body) : null;
            return node != null ? node : MAPPER.missingNode();
        } catch (JsonProcessingException e) {
            return MAPPER.missingNode();
        }
    }

    /** Applies the function to every text, also to the names of the fields. Only works on nodes of this class. */
    static JsonNode mapText(JsonNode node, UnaryOperator<String> function) {
        if (node.isTextual()) {
            return text(mapText(node.textValue(), function));
        }
        if (node.isObject()) {
            ObjectNode mapped = MAPPER.createObjectNode();
            node.fields()
                    .forEachRemaining(field ->
                            put(mapped, mapText(field.getKey(), function), mapText(field.getValue(), function)));
            return mapped;
        }
        if (node.isArray()) {
            ArrayNode mapped = MAPPER.createArrayNode();
            node.forEach(item -> mapped.add(mapText(item, function)));
            return mapped;
        }
        return node;
    }

    private static String mapText(String text, UnaryOperator<String> function) {
        String mapped = function.apply(text);
        if (mapped == null) {
            throw new IllegalStateException("The redact function returned null");
        }
        return mapped;
    }

    private JsonNode convert(Object value) {
        nodes++;
        if (value instanceof CharSequence text) {
            return text(text.toString());
        }
        boolean isMap = value instanceof Map<?, ?>;
        boolean isContainer = isMap || value instanceof Collection<?> || value instanceof Object[];
        if (!isContainer || hasJacksonAnnotation(value.getClass())) {
            return convertWithJackson(value);
        }
        if (parents.size() >= MAX_DEPTH || nodes >= MAX_NODES) {
            return text(TOO_LARGE);
        }
        if (!parents.add(value)) {
            return text(CYCLE);
        }
        try {
            return isMap
                    ? convertMap((Map<?, ?>) value)
                    : convertAll(value instanceof Object[] array ? Arrays.asList(array) : (Collection<?>) value);
        } finally {
            parents.remove(value);
        }
    }

    private ObjectNode convertMap(Map<?, ?> map) {
        List<Map.Entry<String, JsonNode>> entries = new ArrayList<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (nodes >= MAX_NODES) {
                entries.add(Map.entry(TOO_LARGE, text(TOO_LARGE)));
                break;
            }
            JsonNode key = convertWithJackson(entry.getKey());
            entries.add(Map.entry(key.isTextual() ? key.textValue() : key.toString(), convert(entry.getValue())));
        }
        // Map.of has another order in each JVM, and the order decides which of two equal names gets a number.
        entries.sort(Map.Entry.<String, JsonNode>comparingByKey()
                .thenComparing(entry -> entry.getValue().toString()));
        ObjectNode node = MAPPER.createObjectNode();
        entries.forEach(entry -> put(node, entry.getKey(), entry.getValue()));
        return node;
    }

    private ArrayNode convertAll(Collection<?> items) {
        List<JsonNode> converted = new ArrayList<>();
        for (Object item : items) {
            if (nodes >= MAX_NODES) {
                converted.add(text(TOO_LARGE));
                break;
            }
            converted.add(convert(item));
        }
        if (items instanceof Set<?>) {
            // Set.of has another order in each JVM, which would change the id of the item.
            converted.sort(Comparator.comparing(LangfuseJson::canonical));
        }
        return MAPPER.createArrayNode().addAll(converted);
    }

    /** The conversion for all other types. Any problem with a part of the value replaces the whole value. */
    private static JsonNode convertWithJackson(Object value) {
        try {
            JsonNode node = throughText(value);
            // Jackson found no properties, so the type says more than an empty object.
            return node.isObject() && node.isEmpty() && !(value instanceof JsonNode) ? text(marker(value)) : node;
        } catch (IOException | RuntimeException | StackOverflowError e) {
            return text(marker(value));
        }
    }

    /**
     * Writes and reads the value, so that only plain JSON is left. A JsonNode can hold any object or prepared
     * JSON, which the redact function would not see otherwise.
     */
    private static JsonNode throughText(Object value) throws IOException {
        Limited writer = new Limited();
        try {
            MAPPER.writeValue(new WithoutBinary(MAPPER.createGenerator(writer)), value);
        } catch (IOException | RuntimeException e) {
            if (writer.full) {
                return text(TOO_LARGE);
            }
            throw e;
        }
        return MAPPER.readTree(writer.text.toString());
    }

    private static boolean hasJacksonAnnotation(Class<?> type) {
        return Arrays.stream(type.getAnnotations())
                .anyMatch(annotation -> annotation.annotationType().isAnnotationPresent(JacksonAnnotation.class));
    }

    /** Adds a number to a name that is already there, instead of replacing its value. */
    private static void put(ObjectNode node, String name, JsonNode value) {
        String unique = name;
        for (int i = 2; node.has(unique); i++) {
            unique = name + " (" + i + ")";
        }
        node.set(unique, value);
    }

    private static String marker(Object value) {
        return "<" + value.getClass().getName() + ">";
    }

    private static JsonNode text(String text) {
        return MAPPER.getNodeFactory().textNode(text);
    }

    /** Jackson would write an object without readable properties as {}, which looks as if it was empty. */
    private static final class MarkingProvider extends DefaultSerializerProvider {
        private MarkingProvider() {}

        private MarkingProvider(MarkingProvider source, CacheProvider caches) {
            super(source, caches);
        }

        private MarkingProvider(SerializerProvider source, SerializationConfig config, SerializerFactory factory) {
            super(source, config, factory);
        }

        @Override
        public DefaultSerializerProvider withCaches(CacheProvider caches) {
            return new MarkingProvider(this, caches);
        }

        @Override
        public DefaultSerializerProvider createInstance(SerializationConfig config, SerializerFactory factory) {
            return new MarkingProvider(this, config, factory);
        }

        @Override
        public JsonSerializer<Object> getUnknownTypeSerializer(Class<?> type) {
            return new Replacing<>(LangfuseJson::marker, null);
        }
    }

    /** Writes another value instead, with the annotations of the property, which can hide fields of the value. */
    private static final class Replacing<T> extends JsonSerializer<T> implements ContextualSerializer {
        private final Function<T, Object> replacement;
        private final BeanProperty property;

        private Replacing(Function<T, Object> replacement, BeanProperty property) {
            this.replacement = replacement;
            this.property = property;
        }

        @Override
        public JsonSerializer<?> createContextual(SerializerProvider provider, BeanProperty property) {
            return new Replacing<>(replacement, property);
        }

        @Override
        public void serialize(T value, JsonGenerator generator, SerializerProvider provider) throws IOException {
            Object other = replacement.apply(value);
            if (other == null) {
                generator.writeNull();
            } else {
                provider.findValueSerializer(other.getClass(), property).serialize(other, generator, provider);
            }
        }
    }

    /** Base64 is no use in Langfuse, and a redact function cannot see what is in it. */
    private static final class WithoutBinary extends JsonGeneratorDelegate {
        private WithoutBinary(JsonGenerator generator) {
            // False, so that nested objects come through this class as well.
            super(generator, false);
        }

        @Override
        public void writeBinary(Base64Variant variant, byte[] data, int offset, int length) throws IOException {
            writeString("<" + length + " bytes>");
        }

        @Override
        public int writeBinary(Base64Variant variant, InputStream data, int length) throws IOException {
            writeString("<binary>");
            return 0;
        }
    }

    private static final class Limited extends Writer {
        private final StringBuilder text = new StringBuilder();
        private boolean full;

        @Override
        public void write(char[] chars, int offset, int length) {
            if (text.length() + length > MAX_OBJECT_CHARS) {
                full = true;
                throw new IllegalStateException("The value is too large");
            }
            text.append(chars, offset, length);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    }
}
