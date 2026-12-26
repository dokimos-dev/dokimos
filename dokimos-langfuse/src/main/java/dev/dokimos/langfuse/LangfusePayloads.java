package dev.dokimos.langfuse;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.dokimos.core.CallMetrics;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.Example;
import dev.dokimos.core.ItemError;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.RunStatus;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns Dokimos results into the JSON that Langfuse accepts: one root span per item in the OTLP format, and
 * one score per evaluator result.
 */
final class LangfusePayloads {

    private static final Logger LOGGER = LoggerFactory.getLogger(LangfusePayloads.class);
    private static final int MAX_DEPTH = 100;

    // Sorted, so that equal inputs always give the same item id. Map.of has another order in each JVM.
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();

    private LangfusePayloads() {}

    /** What the items of one run have in common. */
    record RunInfo(String id, String name, String metadata, String datasetId, String environment) {}

    /** One item, ready to send. The scores refer to the span by its ids. */
    record ItemPayload(String span, List<String> scores) {}

    static ItemPayload item(RunInfo run, String itemId, ItemResult result, boolean includeContent, Instant end) {
        String traceId = randomId(32);
        String spanId = randomId(16);
        Example example = result.example();
        CallMetrics metrics = result.metrics();

        ObjectNode span = MAPPER.createObjectNode();
        span.put("traceId", traceId);
        span.put("spanId", spanId);
        span.put("name", "experiment-item");
        span.put("kind", 1);
        long latencyMs = metrics != null && metrics.latencyMs() != null ? Math.max(0, metrics.latencyMs()) : 0;
        span.put("startTimeUnixNano", nanos(end.minusMillis(latencyMs)));
        span.put("endTimeUnixNano", nanos(end));

        ArrayNode attributes = span.putArray("attributes");
        attribute(attributes, "langfuse.environment", run.environment());
        attribute(attributes, "langfuse.experiment.id", run.id());
        attribute(attributes, "langfuse.experiment.name", run.name());
        attribute(attributes, "langfuse.experiment.metadata", run.metadata());
        attribute(attributes, "langfuse.experiment.dataset.id", run.datasetId());
        attribute(attributes, "langfuse.experiment.item.id", itemId);
        // Langfuse does not show the item without this one.
        attribute(attributes, "langfuse.experiment.item.root_observation_id", spanId);
        if (includeContent) {
            attribute(attributes, "langfuse.observation.input", content(example.inputs(), "input"));
            attribute(attributes, "langfuse.observation.output", content(result.actualOutputs(), "output"));
            attribute(
                    attributes,
                    "langfuse.experiment.item.expected_output",
                    content(example.expectedOutputs(), "output"));
            if (!example.metadata().isEmpty()) {
                attribute(attributes, "langfuse.experiment.item.metadata", json(example.metadata()));
            }
        }
        if (metrics != null) {
            ObjectNode usage = MAPPER.createObjectNode();
            putCount(usage, "input", metrics.tokensIn());
            putCount(usage, "output", metrics.tokensOut());
            if (!usage.isEmpty()) {
                attribute(attributes, "langfuse.observation.usage_details", usage.toString());
            }
            Double cost = metrics.costUsd();
            if (cost != null && Double.isFinite(cost) && cost >= 0) {
                attribute(
                        attributes,
                        "langfuse.observation.cost_details",
                        MAPPER.createObjectNode().put("total", cost).toString());
            }
        }

        ObjectNode status = span.putObject("status");
        if (result.errored()) {
            String message = result.errors().stream()
                    .map(error -> describe(error, includeContent))
                    .collect(Collectors.joining("; "));
            attribute(attributes, "langfuse.observation.level", "ERROR");
            attribute(attributes, "langfuse.observation.status_message", message);
            status.put("code", 2);
            status.put("message", message);
        } else {
            status.put("code", 1);
        }

        return new ItemPayload(write(span), scores(run, traceId, spanId, result, includeContent, end));
    }

    private static List<String> scores(
            RunInfo run, String traceId, String spanId, ItemResult result, boolean includeContent, Instant time) {
        List<String> scores = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (EvalResult eval : result.evalResults()) {
            String name = uniqueName(eval.name(), names);
            if (!Double.isFinite(eval.score())) {
                LOGGER.warn("Did not send the score of '{}' to Langfuse, because it is {}", name, eval.score());
                continue;
            }
            ObjectNode score = score(run, name, time);
            score.put("traceId", traceId);
            score.put("observationId", spanId);
            score.put("id", spanId + "-" + scores.size());
            score.put("dataType", "NUMERIC");
            score.put("value", eval.score());
            ObjectNode metadata = score.putObject("metadata");
            metadata.put("success", eval.success());
            if (eval.threshold() != null) {
                metadata.set("threshold", toNode(eval.threshold(), 0));
            }
            if (eval.lowerIsBetter()) {
                metadata.put("lowerIsBetter", true);
            }
            if (includeContent) {
                if (eval.reason() != null && !eval.reason().isBlank()) {
                    score.put("comment", eval.reason());
                }
                if (!eval.metadata().isEmpty()) {
                    metadata.set("details", toNode(eval.metadata(), 0));
                }
            }
            scores.add(write(score));
        }
        // An item with an error neither passed nor failed, and without scores there is nothing to pass.
        if (!result.errored() && !result.evalResults().isEmpty()) {
            ObjectNode passed = score(run, uniqueName("passed", names), time);
            passed.put("traceId", traceId);
            passed.put("observationId", spanId);
            passed.put("id", spanId + "-passed");
            passed.put("dataType", "BOOLEAN");
            passed.put("value", result.success() ? 1 : 0);
            scores.add(write(passed));
        }
        return scores;
    }

    /** A score on the whole experiment that says why its results are incomplete. */
    static String runStatusScore(RunInfo run, RunStatus status, Instant time) {
        ObjectNode score = score(run, "run_status", time);
        score.put("id", run.id() + "-status");
        score.put("datasetRunId", run.id());
        score.put("dataType", "CATEGORICAL");
        score.put("value", status.name());
        return write(score);
    }

    private static ObjectNode score(RunInfo run, String name, Instant time) {
        ObjectNode score = MAPPER.createObjectNode();
        score.put("name", name);
        score.put("environment", run.environment());
        // With the same id and time, Langfuse stores a repeated request only once.
        score.put("timestamp", time.toString());
        return score;
    }

    static String traceRequest(List<String> spans) {
        return "{\"resourceSpans\":[{\"resource\":{\"attributes\":[{\"key\":\"service.name\",\"value\":"
                + "{\"stringValue\":\"dokimos\"}}]},\"scopeSpans\":[{\"scope\":{\"name\":\"dokimos-langfuse\"},"
                + "\"spans\":[" + String.join(",", spans) + "]}]}]}";
    }

    static String scoreRequest(List<String> scores) {
        return "[" + String.join(",", scores) + "]";
    }

    /** An id that is the same for equal inputs, so that Langfuse can compare the item between experiments. */
    static String itemId(Example example) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(json(example.inputs()).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String json(Object value) {
        return write(toNode(value, 0));
    }

    static JsonNode parse(String body) {
        try {
            JsonNode node = MAPPER.readTree(body);
            return node != null ? node : MAPPER.missingNode();
        } catch (JsonProcessingException e) {
            return MAPPER.missingNode();
        }
    }

    static String randomId(int hexDigits) {
        byte[] bytes = new byte[hexDigits / 2];
        ThreadLocalRandom.current().nextBytes(bytes);
        // An id of only zeros is not valid in OpenTelemetry.
        bytes[0] |= 1;
        return HexFormat.of().formatHex(bytes);
    }

    /** The plain text if the map only holds the main value, as in Example.of, and JSON otherwise. */
    private static String content(Map<String, Object> values, String mainKey) {
        if (values.isEmpty()) {
            return null;
        }
        Object value = values.size() == 1 && values.containsKey(mainKey) ? values.get(mainKey) : values;
        return value instanceof String text ? text : json(value);
    }

    private static String describe(ItemError error, boolean includeContent) {
        String source = error.evaluator() != null ? "Evaluator " + error.evaluator() : "Task";
        String message = includeContent && !error.message().isBlank() ? ": " + error.message() : "";
        return source + " threw " + error.type() + message;
    }

    private static String uniqueName(String name, Set<String> used) {
        String base = name == null || name.isBlank() ? "unnamed" : name;
        String unique = base;
        for (int i = 2; !used.add(unique); i++) {
            unique = base + " (" + i + ")";
        }
        return unique;
    }

    private static void attribute(ArrayNode attributes, String key, String value) {
        if (value != null) {
            attributes.addObject().put("key", key).putObject("value").put("stringValue", value);
        }
    }

    private static void putCount(ObjectNode node, String key, Integer count) {
        if (count != null && count >= 0) {
            node.put(key, count);
        }
    }

    private static String nanos(Instant time) {
        return Long.toString(Math.addExact(Math.multiplyExact(time.getEpochSecond(), 1_000_000_000L), time.getNano()));
    }

    private static String write(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not write JSON", e);
        }
    }

    /** Converts any value, because task outputs can hold types that Jackson does not know. */
    private static JsonNode toNode(Object value, int depth) {
        if (value instanceof JsonNode node) {
            return node;
        }
        if (value == null) {
            return MAPPER.nullNode();
        }
        if (value instanceof CharSequence text) {
            return MAPPER.getNodeFactory().textNode(text.toString());
        }
        if (depth >= MAX_DEPTH) {
            return MAPPER.getNodeFactory().textNode("...");
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, entry) -> sorted.put(String.valueOf(key), entry));
            ObjectNode node = MAPPER.createObjectNode();
            sorted.forEach((key, entry) -> node.set(key, toNode(entry, depth + 1)));
            return node;
        }
        if (value instanceof Object[] array) {
            return toArray(Arrays.asList(array), depth);
        }
        if (value instanceof Iterable<?> items && !(value instanceof java.nio.file.Path)) {
            return toArray(items, depth);
        }
        try {
            return MAPPER.valueToTree(value);
        } catch (RuntimeException | StackOverflowError e) {
            return MAPPER.getNodeFactory().textNode(String.valueOf(value));
        }
    }

    private static ArrayNode toArray(Iterable<?> items, int depth) {
        List<JsonNode> nodes = new ArrayList<>();
        items.forEach(item -> nodes.add(toNode(item, depth + 1)));
        if (items instanceof Set<?> && !(items instanceof SortedSet<?>) && !(items instanceof LinkedHashSet<?>)) {
            nodes.sort(Comparator.comparing(JsonNode::toString));
        }
        return MAPPER.createArrayNode().addAll(nodes);
    }
}
