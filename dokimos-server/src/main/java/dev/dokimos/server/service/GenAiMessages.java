package dev.dokimos.server.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Turns the messages of the OpenTelemetry GenAI conventions into plain text, so that a judge and the web UI get the
 * conversation without its JSON. The value is a list of messages with a {@code role} and a list of {@code parts}.
 *
 * <p>Both methods return null for a value that is not such a list. This includes JSON that an exporter cut off, and
 * placeholders for hidden content.
 */
final class GenAiMessages {

    static final String INPUT_KEY = "gen_ai.input.messages";
    static final String INSTRUCTIONS_KEY = "gen_ai.system_instructions";
    static final String OUTPUT_KEY = "gen_ai.output.messages";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private GenAiMessages() {}

    /** Writes a value that arrived as a list and not as a JSON string. Returns null when that fails. */
    static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /**
     * Returns the input as text. Each message starts with its role, except for a single user message, which is returned
     * as it is. Tool calls and their results are part of the text, because the answer often depends on them.
     *
     * @param json         the messages
     * @param instructions the system instructions, which some exporters send in their own attribute, or null
     */
    static String inputText(String json, String instructions) {
        List<String> roles = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        for (JsonNode message : list(json)) {
            String text = text(message, true);
            if (!text.isEmpty()) {
                roles.add(message.path("role").asText("").toLowerCase(Locale.ROOT));
                texts.add(text);
            }
        }
        if (!texts.isEmpty() && instructions != null && !roles.contains("system")) {
            String system = partsText(list(instructions), true);
            if (!system.isEmpty()) {
                roles.add(0, "system");
                texts.add(0, system);
            }
        }
        if (roles.equals(List.of("user"))) {
            return joinOrNull(texts);
        }
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            lines.add(roles.get(i).isEmpty() ? texts.get(i) : roles.get(i) + ": " + texts.get(i));
        }
        return joinOrNull(lines);
    }

    /**
     * Returns what the model answered as text. Reasoning and tool calls are left out, so an output that only calls
     * tools gives null and is not scored.
     */
    static String outputText(String json) {
        List<String> texts = new ArrayList<>();
        for (JsonNode message : list(json)) {
            String text = text(message, false);
            if (!text.isEmpty()) {
                texts.add(text);
            }
        }
        return joinOrNull(texts);
    }

    private static JsonNode list(String json) {
        try {
            JsonNode node = MAPPER.readTree(json);
            return node != null && node.isArray() ? node : MAPPER.createArrayNode();
        } catch (JsonProcessingException e) {
            return MAPPER.createArrayNode();
        }
    }

    private static String text(JsonNode message, boolean input) {
        // Some exporters write the text directly into the message.
        if (!message.path("parts").isArray()) {
            return message.path("content").isTextual()
                    ? message.path("content").asText().strip()
                    : "";
        }
        return partsText(message.path("parts"), input);
    }

    private static String partsText(JsonNode parts, boolean input) {
        List<String> texts = new ArrayList<>();
        for (JsonNode part : parts) {
            String text = partText(part, input).strip();
            if (!text.isEmpty()) {
                texts.add(text);
            }
        }
        return String.join("\n", texts);
    }

    private static String partText(JsonNode part, boolean input) {
        String type = part.path("type").asText("");
        return switch (type) {
            case "text", "transcription", "refusal" -> plain(part.path("content"));
            // The summary of an earlier conversation, which is not an answer.
            case "compaction" -> input ? plain(part.path("content")) : "";
            case "reasoning", "" -> "";
            case "tool_call" ->
                input ? "[tool call] " + part.path("name").asText("") + " " + plain(part.path("arguments")) : "";
            // Labelled, because some exporters put it in a message of the user. Koog writes result, not response.
            case "tool_call_response" ->
                input
                        ? "[tool result] " + plain(part.has("response") ? part.path("response") : part.path("result"))
                        : "";
            // Images, files and other parts without text. A judge should know that something is missing here.
            default -> input ? "[" + part.path("modality").asText(type) + "]" : "";
        };
    }

    private static String plain(JsonNode value) {
        if (value.isMissingNode() || value.isNull()) {
            return "";
        }
        return value.isTextual() ? value.asText() : value.toString();
    }

    private static String joinOrNull(List<String> texts) {
        // PostgreSQL rejects the NUL character in a text, and the whole batch with it.
        String text = OtlpTraceParser.clean(String.join("\n\n", texts));
        return text.isBlank() ? null : text;
    }
}
