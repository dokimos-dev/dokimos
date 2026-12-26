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
     * Returns the input as text. A single message is returned as it is. In a longer conversation, each message starts
     * with its role. Tool calls and their results are part of the text, because the answer often depends on them.
     */
    static String inputText(String json) {
        List<String> roles = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        for (JsonNode message : messages(json)) {
            String text = text(message, true);
            if (!text.isEmpty()) {
                roles.add(message.path("role").asText("").toLowerCase(Locale.ROOT));
                texts.add(text);
            }
        }
        if (texts.size() == 1) {
            return texts.get(0);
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
        for (JsonNode message : messages(json)) {
            String text = text(message, false);
            if (!text.isEmpty()) {
                texts.add(text);
            }
        }
        return joinOrNull(texts);
    }

    private static JsonNode messages(String json) {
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
                    ? withoutNul(message.path("content").asText()).strip()
                    : "";
        }
        List<String> texts = new ArrayList<>();
        for (JsonNode part : message.path("parts")) {
            String text = withoutNul(partText(part, input)).strip();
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
            case "reasoning", "" -> "";
            case "tool_call" ->
                input ? "[tool call] " + part.path("name").asText("") + " " + plain(part.path("arguments")) : "";
            // The conventions say response, and Koog writes result.
            case "tool_call_response" ->
                input ? plain(part.has("response") ? part.path("response") : part.path("result")) : "";
            // Images, files and types that are not known yet. A judge should know that something is missing here.
            default -> input ? "[" + type + "]" : "";
        };
    }

    private static String plain(JsonNode value) {
        if (value.isMissingNode() || value.isNull()) {
            return "";
        }
        return value.isTextual() ? value.asText() : value.toString();
    }

    private static String joinOrNull(List<String> texts) {
        return texts.isEmpty() ? null : String.join("\n\n", texts);
    }

    /** PostgreSQL rejects this character in a text, and the whole batch with it. */
    private static String withoutNul(String text) {
        return text.replace("\0", "");
    }
}
