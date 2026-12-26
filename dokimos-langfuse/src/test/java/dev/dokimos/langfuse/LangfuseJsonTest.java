package dev.dokimos.langfuse;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.util.RawValue;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class LangfuseJsonTest {

    private static String json(Object value) {
        return LangfuseJson.write(LangfuseJson.toNode(value));
    }

    private static String canonical(Object value) {
        return LangfuseJson.canonical(LangfuseJson.toNode(value));
    }

    record Tree(String name, List<Object> children) {}

    record Pair(Object left, Object right) {}

    static class Broken {
        public String getName() {
            throw new IllegalStateException();
        }

        @Override
        public String toString() {
            throw new StackOverflowError();
        }
    }

    @Test
    void shouldKeepTheOtherValuesWhenOneDoesNotWork() {
        List<Object> children = new ArrayList<>();
        Tree self = new Tree("self", children);
        children.add(self);
        Map<String, Object> cyclic = new HashMap<>();
        cyclic.put("again", List.of(cyclic));
        Map<String, Object> values = new HashMap<>();
        values.put("record", self);
        values.put("map", cyclic);
        values.put("broken", new Broken());
        values.put("empty", new Object());
        values.put("nothing", null);
        values.put("nan", Double.NaN);
        values.put("array", new String[] {"a"});
        values.put("text", "\ud800 \u0000 é");

        String name = LangfuseJsonTest.class.getName();
        JsonNode node = LangfuseJson.parse(json(values));

        assertThat(node.path("record").textValue()).isEqualTo("<" + name + "$Tree>");
        assertThat(node.at("/map/again/0").textValue()).isEqualTo("<contains itself>");
        assertThat(node.path("broken").textValue()).isEqualTo("<" + name + "$Broken>");
        assertThat(node.path("empty").textValue()).isEqualTo("<java.lang.Object>");
        assertThat(node.path("nothing").isNull()).isTrue();
        assertThat(node.path("nan").textValue()).isEqualTo("NaN");
        assertThat(node.at("/array/0").textValue()).isEqualTo("a");
        assertThat(node.path("text").textValue()).endsWith(" \u0000 é");
    }

    @Test
    void shouldNotTakeASharedValueForACycle() {
        List<String> shared = List.of("x");

        assertThat(json(Map.of("a", shared, "b", List.of(shared, shared))))
                .isEqualTo("{\"a\":[\"x\"],\"b\":[[\"x\"],[\"x\"]]}");
        assertThat(json(new Pair(shared, shared))).isEqualTo("{\"left\":[\"x\"],\"right\":[\"x\"]}");
    }

    @Test
    void shouldMarkValuesThatAreTooLarge() {
        assertThat(LangfuseJson.toNode(Collections.nCopies(1_000_000, 1)))
                .hasSizeLessThan(200_002)
                .last()
                .satisfies(last -> assertThat(last.textValue()).isEqualTo("<too large>"));
        Map<Integer, Integer> map = IntStream.range(0, 300_000).boxed().collect(Collectors.toMap(i -> i, i -> i));
        assertThat(LangfuseJson.toNode(map).path("<too large>").textValue()).isEqualTo("<too large>");

        // No cycle, but 2^60 leaves.
        Object list = "leaf";
        Object pair = "leaf";
        for (int i = 0; i < 60; i++) {
            list = List.of(list, list);
            pair = new Pair(pair, pair);
        }
        assertThat(json(list)).contains("leaf", "<too large>").hasSizeLessThan(10_000_000);
        assertThat(json(List.of(pair, "next"))).isEqualTo("[\"<too large>\",\"next\"]");

        Set<Integer> set = IntStream.range(0, 1_000_000).boxed().collect(Collectors.toSet());
        assertThat(json(new Pair(set, 1))).isEqualTo("\"<too large>\"");
        Object deep = "end";
        for (int i = 0; i < 5_000; i++) {
            deep = List.of(deep);
        }
        assertThat(json(deep)).contains("<too large>").hasSizeLessThan(1_000);
        // A long text is data, and no reason to cut it.
        assertThat(LangfuseJson.toNode("x".repeat(6_000_000)).textValue()).hasSize(6_000_000);
    }

    record Account(String name, @JsonIgnore String password, Optional<String> note, OptionalInt age) {}

    record Unwritable(@JsonIgnore String password, Broken broken) {}

    @JsonIgnoreProperties("password")
    record User(String name, String password) {}

    record Owner(
            @JsonIgnoreProperties("password") Optional<Login> login,
            @JsonIgnoreProperties("password") Set<Login> others) {}

    record Login(String name, String password) {}

    @JsonIgnoreProperties("password")
    static class Settings extends HashMap<String, Object> {
        private static final long serialVersionUID = 1;
    }

    @Test
    void shouldNotShowWhatTheAnnotationsHide() {
        Settings settings = new Settings();
        settings.put("password", "SECRET");
        settings.put("theme", "dark");

        assertThat(json(new Account("a", "SECRET", Optional.of("n"), OptionalInt.empty())))
                .isEqualTo("{\"age\":null,\"name\":\"a\",\"note\":\"n\"}");
        assertThat(json(new User("a", "SECRET"))).isEqualTo("{\"name\":\"a\"}");
        assertThat(json(new Owner(Optional.of(new Login("a", "SECRET")), Set.of(new Login("b", "SECRET")))))
                .isEqualTo("{\"login\":{\"name\":\"a\"},\"others\":[{\"name\":\"b\"}]}");
        assertThat(json(settings)).isEqualTo("{\"theme\":\"dark\"}");
        assertThat(json(new Unwritable("SECRET", new Broken()))).isEqualTo("\"<" + Unwritable.class.getName() + ">\"");
        assertThat(json(Map.of(new User("a", "SECRET"), 1)))
                .doesNotContain("SECRET")
                .contains("name");
    }

    public static class Report {
        @JsonProperty("day")
        public LocalDate getDate() {
            return LocalDate.of(2026, 1, 2);
        }

        public Duration getTook() {
            return Duration.ofSeconds(5);
        }

        @JsonRawValue
        public String getRaw() {
            return "{\"who\":\"PRIVATE\"}";
        }

        public byte[] getData() {
            return "PRIVATE".getBytes();
        }
    }

    enum Kind {
        PRIVATE
    }

    @Test
    void shouldWriteDatesInBeans() {
        assertThat(json(new Report()))
                .contains("\"day\":\"2026-01-02\"", "\"took\":\"PT5S\"", "\"data\":\"<7 bytes>\"");
        assertThat(json(Map.of("time", Instant.EPOCH))).isEqualTo("{\"time\":\"1970-01-01T00:00:00Z\"}");
    }

    @Test
    void shouldLetTheFunctionSeeEachText() {
        ObjectNode tree = LangfuseJson.MAPPER.createObjectNode();
        tree.putPOJO("pojo", new Login("PRIVATE", "x"));
        tree.putRawValue("raw", new RawValue("{\"a\":\"PRIVATE\"}"));
        tree.put("bytes", "PRIVATE".getBytes());
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("tree", tree);
        values.put("inside", new Pair(tree, "PRIVATE"));
        values.put("bean", new Report());
        values.put("enum", Kind.PRIVATE);
        values.put("chars", "PRIVATE".toCharArray());
        values.put("builder", new StringBuilder("PRIVATE"));
        values.put("buffer", ByteBuffer.wrap("PRIVATE".getBytes()));
        values.put("optional", Optional.of("PRIVATE"));
        values.put("PRIVATE", Map.of(Kind.PRIVATE, 1));
        values.put("invalid", LangfuseJson.MAPPER.createObjectNode().putRawValue("raw", new RawValue("PRIVATE {")));

        String redacted = LangfuseJson.write(
                LangfuseJson.mapText(LangfuseJson.toNode(values), text -> text.replace("PRIVATE", "***")));

        assertThat(redacted)
                .doesNotContain("PRIVATE")
                // The start of PRIVATE in Base64.
                .doesNotContain("UFJJVkFU")
                .contains("\"raw\":{\"a\":\"***\"}", "\"pojo\":{\"name\":\"***\"", "\"***\":{\"***\":1}");
    }

    @Test
    void shouldNotLoseAValueWhenNamesBecomeEqual() {
        Map<Object, Object> map = new HashMap<>();
        map.put(1, "number");
        map.put("1", "text");
        map.put(null, "nothing");
        map.put("null", "word");

        assertThat(json(map))
                .isEqualTo("{\"1\":\"number\",\"1 (2)\":\"text\",\"null\":\"nothing\",\"null (2)\":\"word\"}");
        assertThat(LangfuseJson.mapText(LangfuseJson.toNode(Map.of("a", 1, "b", 2)), text -> "***")
                        .toString())
                .isEqualTo("{\"***\":1,\"*** (2)\":2}");
        // Jackson writes the map in a record, so the whole record becomes a marker.
        assertThat(json(new Pair(Map.of(1, "number", "1", "text"), 1))).isEqualTo("\"<" + Pair.class.getName() + ">\"");
    }

    @Test
    void shouldNotReadWhatTheApplicationStillNeeds() {
        Iterator<String> iterator = List.of("a", "b").iterator();
        Stream<String> stream = Stream.of("a", "b");

        assertThat(json(List.of(iterator, stream, new Pair(iterator, 1)))).contains("<java.util.", "\"left\":\"<");
        assertThat(json(new Pair(stream, 1))).startsWith("{\"left\":\"<java.util.stream.");

        assertThat(iterator.next()).isEqualTo("a");
        assertThat(stream).containsExactly("a", "b");
    }

    public static class Tags {
        private final Set<String> tags;

        Tags(String... tags) {
            // These have the same hash code, so the order of the set depends on which one came first.
            this.tags = new HashSet<>(List.of(tags));
        }

        public Set<String> getTags() {
            return tags;
        }
    }

    @Test
    void shouldGiveEqualValuesTheSameCanonicalText() {
        Tags first = new Tags("Aa", "BB");
        Tags second = new Tags("BB", "Aa");
        assertThat(json(first)).isNotEqualTo(json(second));

        assertThat(canonical(first)).isEqualTo(canonical(second)).isEqualTo("{\"tags\":[\"Aa\",\"BB\"]}");
        assertThat(canonical(Map.of("x", new Pair(first, first.getTags()))))
                .isEqualTo(canonical(Map.of("x", new Pair(second, second.getTags()))))
                .isNotEqualTo(canonical(Map.of("x", new Pair(new Tags("Aa"), second.getTags()))));
    }
}
