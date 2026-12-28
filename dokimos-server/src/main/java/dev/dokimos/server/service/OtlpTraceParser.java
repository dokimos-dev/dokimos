package dev.dokimos.server.service;

import static java.nio.charset.StandardCharsets.UTF_8;

import dev.dokimos.server.dto.v1.otlp.OtlpExportTraceServiceRequest;
import dev.dokimos.server.dto.v1.otlp.OtlpKeyValue;
import dev.dokimos.server.dto.v1.otlp.OtlpResourceSpans;
import dev.dokimos.server.dto.v1.otlp.OtlpScopeSpans;
import dev.dokimos.server.dto.v1.otlp.OtlpSpan;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Pure translation from the OTLP/HTTP JSON request DTOs into the server's own span model, with no
 * persistence. Malformed spans (without a trace id, span id, or name, or with an id, kind or status code
 * that is too long to store) are skipped non-fatally and
 * reported through the {@link Result} counters so one bad span never fails the whole batch. Resource
 * attributes are merged onto each span so a project-name attribute on the resource is visible to rule
 * matching and to project resolution.
 */
@Component
public class OtlpTraceParser {

    /**
     * Attribute keys, in priority order, from which a span's input text is derived. The first present
     * non-empty value wins. Covers common GenAI and LangChain style conventions.
     */
    private static final List<String> INPUT_KEYS =
            List.of("dokimos.input", "input.value", "gen_ai.prompt", "llm.input", "input", "prompt");

    /** Attribute keys, in priority order, from which a span's output text is derived. */
    private static final List<String> OUTPUT_KEYS =
            List.of("dokimos.output", "output.value", "gen_ai.completion", "llm.output", "output", "completion");

    /** The messages of the OpenTelemetry GenAI conventions. They are read last, and turned into plain text. */
    private static final Set<String> MESSAGE_KEYS =
            Set.of(GenAiMessages.INPUT_KEY, GenAiMessages.INSTRUCTIONS_KEY, GenAiMessages.OUTPUT_KEY);

    /** Resource attribute keys that, when present, name the owning project for soft linkage. */
    private static final List<String> PROJECT_NAME_KEYS = List.of("dokimos.project", "dokimos.project.name");

    /**
     * Flattens the request into parsed spans, skipping malformed ones.
     *
     * @param request the decoded OTLP request
     * @return the parsed spans and the count of rejected (malformed) spans
     */
    public Result parse(OtlpExportTraceServiceRequest request) {
        java.util.ArrayList<ParsedSpan> parsed = new java.util.ArrayList<>();
        int rejected = 0;
        for (OtlpResourceSpans resourceSpans :
                request.resourceSpans().stream().filter(s -> s != null).toList()) {
            Map<String, Object> resourceAttributes = flatten(
                    resourceSpans.resource() == null
                            ? List.of()
                            : resourceSpans.resource().attributes());
            String projectName = firstPresent(resourceAttributes, PROJECT_NAME_KEYS);
            for (OtlpScopeSpans scopeSpans :
                    resourceSpans.scopeSpans().stream().filter(s -> s != null).toList()) {
                for (OtlpSpan span : scopeSpans.spans()) {
                    try {
                        parsed.add(toParsedSpan(span, resourceAttributes, projectName));
                    } catch (RuntimeException e) {
                        // Non-fatal: a single malformed span is skipped and counted, never aborting the
                        // batch. The caller logs at warn with the reason.
                        rejected++;
                    }
                }
            }
        }
        return new Result(parsed, rejected);
    }

    private ParsedSpan toParsedSpan(OtlpSpan span, Map<String, Object> resourceAttributes, String projectName) {
        String traceId = requireFits(requireNonBlank(cleanId(span.traceId()), "traceId"), "traceId", 64);
        String spanId = requireFits(requireNonBlank(cleanId(span.spanId()), "spanId"), "spanId", 32);
        String name = shorten(requireNonBlank(clean(span.name()), "name"), 512);

        Map<String, Object> attributes = new LinkedHashMap<>(resourceAttributes);
        attributes.putAll(flatten(span.attributes()));

        String inputText = firstPresent(attributes, INPUT_KEYS);
        if (inputText == null && attributes.get(GenAiMessages.INPUT_KEY) instanceof String messages) {
            inputText = GenAiMessages.inputText(
                    messages, attributes.get(GenAiMessages.INSTRUCTIONS_KEY) instanceof String text ? text : null);
        }
        String outputText = firstPresent(attributes, OUTPUT_KEYS);
        if (outputText == null && attributes.get(GenAiMessages.OUTPUT_KEY) instanceof String messages) {
            outputText = GenAiMessages.outputText(messages);
        }
        String statusCode = span.status() == null ? null : clean(span.status().code());

        return new ParsedSpan(
                traceId,
                spanId,
                requireFits(blankToNull(cleanId(span.parentSpanId())), "parentSpanId", 32),
                name,
                requireFits(blankToNull(clean(span.kind())), "kind", 32),
                requireFits(statusCode, "status code", 32),
                parseUnixNano(span.startTimeUnixNano()),
                parseUnixNano(span.endTimeUnixNano()),
                attributes,
                inputText,
                outputText,
                projectName);
    }

    /** OTLP/JSON ids are case-insensitive hex strings, so both spellings must become the same id. */
    private static String cleanId(String id) {
        return id == null ? null : clean(id).toLowerCase(Locale.ROOT);
    }

    private static Map<String, Object> flatten(List<OtlpKeyValue> attributes) {
        Map<String, Object> flat = new LinkedHashMap<>();
        if (attributes == null) {
            return flat;
        }
        for (OtlpKeyValue kv : attributes) {
            if (kv == null || kv.key() == null || kv.value() == null) {
                continue;
            }
            Object value = kv.value().unwrap();
            if (value == null && MESSAGE_KEYS.contains(kv.key())) {
                // These can be a JSON string or a list. Both are stored as a JSON string.
                Object structured = kv.value().unwrapStructured();
                value = structured == null ? null : GenAiMessages.toJson(structured);
            }
            if (value != null) {
                flat.put(clean(kv.key()), value instanceof String text ? clean(text) : value);
            }
        }
        return flat;
    }

    private static String firstPresent(Map<String, Object> attributes, List<String> keys) {
        for (String key : keys) {
            Object value = attributes.get(key);
            if (value != null) {
                String text = String.valueOf(value);
                if (!text.isBlank()) {
                    return text;
                }
            }
        }
        return null;
    }

    private static Long parseUnixNano(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Span missing required field: " + field);
        }
        return value;
    }

    private static String requireFits(String value, String field, int maxLength) {
        if (value != null && value.length() > maxLength) {
            throw new IllegalArgumentException("Span field is too long: " + field);
        }
        return value;
    }

    /** Counts characters like PostgreSQL does, so that an emoji is one character and is never cut in half. */
    private static String shorten(String value, int maxLength) {
        return value.codePointCount(0, value.length()) <= maxLength
                ? value
                : value.substring(0, value.offsetByCodePoints(0, maxLength));
    }

    /**
     * Returns the text as PostgreSQL stores it, so that it still equals the stored text when a span is sent
     * again: without the NUL character, and with a question mark for half of a surrogate pair.
     */
    static String clean(String value) {
        return value == null ? null : new String(value.replace("\0", "").getBytes(UTF_8), UTF_8);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** A span translated from OTLP, carrying the merged attributes and derived input/output text. */
    public record ParsedSpan(
            String traceId,
            String spanId,
            String parentSpanId,
            String name,
            String kind,
            String statusCode,
            Long startTimeUnixNano,
            Long endTimeUnixNano,
            Map<String, Object> attributes,
            String inputText,
            String outputText,
            String projectName) {}

    /** The outcome of parsing: the valid spans and the count of malformed spans that were skipped. */
    public record Result(List<ParsedSpan> spans, int rejected) {}
}
