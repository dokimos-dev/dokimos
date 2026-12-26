package dev.dokimos.server.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GenAiMessagesTest {

    @Test
    void singleMessageIsReturnedAsPlainText() {
        String json = """
                [{"role": "user", "parts": [{"type": "text", "content": "Weather in Paris?"}]}]""";

        assertThat(GenAiMessages.inputText(json)).isEqualTo("Weather in Paris?");
    }

    /** The example with tool calls from the OpenTelemetry GenAI conventions. */
    @Test
    void conversationKeepsRolesToolCallsAndResults() {
        String json = """
                [{"role": "user", "parts": [{"type": "text", "content": "Weather in Paris?"}]},
                 {"role": "assistant", "parts": [
                   {"type": "reasoning", "content": "I need the weather tool"},
                   {"type": "tool_call", "id": "1", "name": "get_weather", "arguments": {"location": "Paris"}}]},
                 {"role": "tool", "parts": [
                   {"type": "tool_call_response", "id": "1", "response": "rainy, 57°F"}]}]""";

        assertThat(GenAiMessages.inputText(json)).isEqualTo("""
                user: Weather in Paris?

                assistant: [tool call] get_weather {"location":"Paris"}

                tool: rainy, 57°F""");
    }

    /** Koog writes the roles in another case, and the result of a tool as result. */
    @Test
    void readsTheMessagesOfKoog() {
        String json = """
                [{"role": "System", "parts": [{"type": "text", "content": "Be brief"}]},
                 {"role": "tool", "parts": [{"type": "tool_call_response", "id": "1", "result": "18 degrees"}]}]""";

        assertThat(GenAiMessages.inputText(json)).isEqualTo("system: Be brief\n\ntool: 18 degrees");
    }

    @Test
    void inputNamesPartsThatAreNotText() {
        String json = """
                [{"role": "user", "parts": [
                   {"type": "text", "content": "What is this?"},
                   {"type": "uri", "modality": "image", "uri": "https://example.com/a.png"}]}]""";

        assertThat(GenAiMessages.inputText(json)).isEqualTo("What is this?\n[uri]");
    }

    @Test
    void outputIsOnlyWhatTheModelAnswered() {
        String json = """
                [{"role": "assistant", "finish_reason": "stop", "parts": [
                   {"type": "reasoning", "content": "It is raining"},
                   {"type": "text", "content": "It is rainy."},
                   {"type": "tool_call", "name": "save", "arguments": {}}]},
                 {"role": "assistant", "parts": [{"type": "text", "content": "Take an umbrella."}]}]""";

        assertThat(GenAiMessages.outputText(json)).isEqualTo("It is rainy.\n\nTake an umbrella.");
    }

    @Test
    void refusalIsAnAnswer() {
        String json = """
                [{"role": "assistant", "parts": [{"type": "refusal", "content": "I can't help with that."}]}]""";

        assertThat(GenAiMessages.outputText(json)).isEqualTo("I can't help with that.");
    }

    @Test
    void readsMessagesWithTheTextInContent() {
        assertThat(GenAiMessages.outputText("[{\"role\": \"assistant\", \"content\": \"Paris\"}]"))
                .isEqualTo("Paris");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // only a tool call, which a judge can't score as an answer
                "[{\"role\": \"assistant\", \"parts\": [{\"type\": \"tool_call\", \"name\": \"t\"}]}]",
                // Embabel writes a null text for a tool call
                "[{\"role\": \"assistant\", \"parts\": [{\"type\": \"text\", \"content\": null}]}]",
                // cut off by an exporter with a length limit
                "[{\"role\": \"assistant\", \"parts\": [{\"type\": \"text\", \"content\": \"The wea",
                "HIDDEN:non-empty",
                "",
                "null",
                "[]",
                "[null, 1, \"a\", {}]",
                "{\"role\": \"assistant\"}",
                "[{\"parts\": [null, 1, {}, {\"type\": 5}]}]"
            })
    void nothingToScoreGivesNull(String json) {
        assertThat(GenAiMessages.outputText(json)).isNull();
    }

    @Test
    void removesTheCharacterThatPostgresRejects() {
        String json = "[{\"role\": \"user\", \"parts\": [{\"type\": \"text\", \"content\": \"a\\u0000b\"}]}]";

        assertThat(GenAiMessages.inputText(json)).isEqualTo("ab");

        String inTheRole =
                "[{\"role\": \"us\\u0000er\", \"content\": \"a\"}, {\"role\": \"tool\", \"content\": \"b\"}]";
        assertThat(GenAiMessages.inputText(inTheRole)).isEqualTo("user: a\n\ntool: b");
    }
}
