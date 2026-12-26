package dev.dokimos.langfuse;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns Dokimos results into the JSON that Langfuse accepts: one root span per item in the OTLP format, and
 * one score per evaluator result.
 */
final class LangfusePayloads {

    private static final Logger LOGGER = LoggerFactory.getLogger(LangfusePayloads.class);

    private LangfusePayloads() {}

    /** What the items of one run have in common. */
    record RunInfo(String id, String name, String metadata, String datasetId, String environment) {}

    /** One item, ready to send. The scores refer to the span by its ids. */
    record ItemPayload(String span, List<String> scores) {}

    /**
     * How to send the content of the items.
     *
     * @param included false to leave it out
     * @param redact changes each text, or null
     */
    record Content(boolean included, UnaryOperator<String> redact) {

        String text(String text) {
            return node(text).textValue();
        }

        String json(Object value) {
            return LangfuseJson.write(node(value));
        }

        JsonNode node(Object value) {
            JsonNode node = LangfuseJson.toNode(value);
            return redact != null ? LangfuseJson.mapText(node, redact) : node;
        }

        /** The plain text if the map only holds the main value, as in Example.of, and JSON otherwise. */
        String main(Map<String, Object> values, String mainKey) {
            if (values.isEmpty()) {
                return null;
            }
            boolean onlyMain = values.size() == 1 && values.containsKey(mainKey);
            JsonNode node = node(onlyMain ? values.get(mainKey) : values);
            return node.isTextual() ? node.textValue() : LangfuseJson.write(node);
        }
    }

    static ItemPayload item(RunInfo run, String itemId, ItemResult result, Content content, Instant end) {
        String traceId = randomId(32);
        String spanId = randomId(16);
        Example example = result.example();
        CallMetrics metrics = result.metrics();

        ObjectNode span = LangfuseJson.MAPPER.createObjectNode();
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
        if (content.included()) {
            attribute(attributes, "langfuse.observation.input", content.main(example.inputs(), "input"));
            attribute(attributes, "langfuse.observation.output", content.main(result.actualOutputs(), "output"));
            attribute(
                    attributes,
                    "langfuse.experiment.item.expected_output",
                    content.main(example.expectedOutputs(), "output"));
            if (!example.metadata().isEmpty()) {
                attribute(attributes, "langfuse.experiment.item.metadata", content.json(example.metadata()));
            }
        }
        if (metrics != null) {
            ObjectNode usage = LangfuseJson.MAPPER.createObjectNode();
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
                        LangfuseJson.MAPPER
                                .createObjectNode()
                                .put("total", cost)
                                .toString());
            }
        }

        ObjectNode status = span.putObject("status");
        if (result.errored()) {
            String message = result.errors().stream()
                    .map(error -> describe(error, content))
                    .collect(Collectors.joining("; "));
            attribute(attributes, "langfuse.observation.level", "ERROR");
            attribute(attributes, "langfuse.observation.status_message", message);
            status.put("code", 2);
            status.put("message", message);
        } else {
            status.put("code", 1);
        }

        return new ItemPayload(LangfuseJson.write(span), scores(run, traceId, spanId, result, content, end));
    }

    private static List<String> scores(
            RunInfo run, String traceId, String spanId, ItemResult result, Content content, Instant time) {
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
                metadata.set("threshold", LangfuseJson.toNode(eval.threshold()));
            }
            if (eval.lowerIsBetter()) {
                metadata.put("lowerIsBetter", true);
            }
            if (content.included()) {
                if (eval.reason() != null && !eval.reason().isBlank()) {
                    score.put("comment", content.text(eval.reason()));
                }
                if (!eval.metadata().isEmpty()) {
                    metadata.set("details", content.node(eval.metadata()));
                }
            }
            scores.add(LangfuseJson.write(score));
        }
        // An item with an error neither passed nor failed, and without scores there is nothing to pass.
        if (!result.errored() && !result.evalResults().isEmpty()) {
            ObjectNode passed = score(run, uniqueName("passed", names), time);
            passed.put("traceId", traceId);
            passed.put("observationId", spanId);
            passed.put("id", spanId + "-passed");
            passed.put("dataType", "BOOLEAN");
            passed.put("value", result.success() ? 1 : 0);
            scores.add(LangfuseJson.write(passed));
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
        return LangfuseJson.write(score);
    }

    private static ObjectNode score(RunInfo run, String name, Instant time) {
        ObjectNode score = LangfuseJson.MAPPER.createObjectNode();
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
    static String itemId(Example example, Content content) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(LangfuseJson.canonical(content.node(example.inputs()))
                            .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String randomId(int hexDigits) {
        byte[] bytes = new byte[hexDigits / 2];
        ThreadLocalRandom.current().nextBytes(bytes);
        // An id of only zeros is not valid in OpenTelemetry.
        bytes[0] |= 1;
        return HexFormat.of().formatHex(bytes);
    }

    private static String describe(ItemError error, Content content) {
        String source = error.evaluator() != null ? "Evaluator " + error.evaluator() : "Task";
        String message = content.included() && !error.message().isBlank() ? ": " + content.text(error.message()) : "";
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
}
