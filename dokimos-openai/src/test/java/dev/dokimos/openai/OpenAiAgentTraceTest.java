
package dev.dokimos.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.annotation.JsonClassDescription;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.openai.client.OpenAIClient;
import com.openai.core.JsonValue;
import com.openai.core.ObjectMappers;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.models.ChatModel;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionFunctionTool;
import com.openai.models.chat.completions.ChatCompletionMessage;
import com.openai.models.chat.completions.ChatCompletionMessageCustomToolCall;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;
import com.openai.models.chat.completions.ChatCompletionMessageToolCall;
import com.openai.models.chat.completions.ChatCompletionTool;
import com.openai.services.blocking.ChatService;
import com.openai.services.blocking.chat.ChatCompletionService;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import dev.dokimos.core.evaluators.agents.ArgMatchMode;
import dev.dokimos.core.evaluators.agents.ArgumentMatcher;
import dev.dokimos.core.evaluators.agents.ToolCallValidityEvaluator;
import dev.dokimos.core.evaluators.agents.ToolTrajectoryEvaluator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class OpenAiAgentTraceTest {

    // These tests use real SDK objects and only methods that exist in versions 4 and 5 of the SDK, because CI runs
    // them with both.

    @JsonClassDescription("Returns the current weather for a city")
    public static class GetWeather {

        @JsonPropertyDescription("Name of the city")
        public String city;
    }

    private static ChatCompletionMessageToolCall functionCall(String id, String name, String arguments) {
        return ChatCompletionMessageToolCall.ofFunction(ChatCompletionMessageFunctionToolCall.builder()
                .id(id)
                .function(ChatCompletionMessageFunctionToolCall.Function.builder()
                        .name(name)
                        .arguments(arguments)
                        .build())
                .build());
    }

    private static ChatCompletionMessage message(String content, List<ChatCompletionMessageToolCall> toolCalls) {
        return ChatCompletionMessage.builder()
                .content(Optional.ofNullable(content))
                .refusal(Optional.empty())
                .toolCalls(toolCalls)
                .build();
    }

    private static OpenAIClient clientReturning(String content) {
        return clientReturningCompletion(ChatCompletion.builder()
                .id("completion")
                .created(0)
                .model("model")
                .addChoice(ChatCompletion.Choice.builder()
                        .index(0)
                        .finishReason(ChatCompletion.Choice.FinishReason.STOP)
                        .logprobs(Optional.empty())
                        .message(message(content, List.of()))
                        .build())
                .build());
    }

    private static OpenAIClient clientReturningCompletion(ChatCompletion completion) {
        ChatCompletionService completions = mock(ChatCompletionService.class);
        when(completions.create(any(ChatCompletionCreateParams.class))).thenReturn(completion);
        ChatService chat = mock(ChatService.class);
        when(chat.completions()).thenReturn(completions);
        OpenAIClient client = mock(OpenAIClient.class);
        when(client.chat()).thenReturn(chat);
        return client;
    }

    @Test
    @DisplayName("maps content and tool calls into a trace")
    void mapsTrace() {
        ChatCompletionMessage message = message(
                "Done",
                List.of(
                        functionCall("c1", "search_flights", "{\"origin\": \"JFK\", \"destination\": \"CDG\"}"),
                        functionCall("c2", "book_hotel", "{\"city\": \"Paris\", \"nights\": 3}")));

        AgentTrace trace = OpenAiSupport.toAgentTrace(message, id -> "result-" + id);

        assertThat(trace.finalResponse()).isEqualTo("Done");
        assertThat(trace.toolCalls()).hasSize(2);
        ToolCall first = trace.toolCalls().get(0);
        assertThat(first.name()).isEqualTo("search_flights");
        assertThat(first.arguments()).containsEntry("origin", "JFK").containsEntry("destination", "CDG");
        assertThat(first.result()).isEqualTo("result-c1");
        ToolCall second = trace.toolCalls().get(1);
        assertThat(second.name()).isEqualTo("book_hotel");
        assertThat(second.result()).isEqualTo("result-c2");
    }

    @Test
    @DisplayName("numeric and nested argument values survive")
    void parsesNumbersAndNesting() {
        ChatCompletionMessageToolCall call =
                functionCall("c1", "search", "{\"nights\": 3, \"filter\": {\"area\": \"EU\"}}");

        ToolCall toolCall = OpenAiSupport.toToolCall(call, "ok");

        assertThat(toolCall.arguments().get("nights")).isEqualTo(3);
        assertThat(toolCall.arguments().get("filter")).isEqualTo(Map.of("area", "EU"));
    }

    @Test
    @DisplayName("malformed argument JSON yields empty arguments without throwing")
    void malformedArgs() {
        ChatCompletionMessageToolCall call = functionCall("c1", "search", "{not json");

        assertThatCode(() -> OpenAiSupport.toToolCall(call, "r")).doesNotThrowAnyException();
        ToolCall toolCall = OpenAiSupport.toToolCall(call, "r");
        assertThat(toolCall.name()).isEqualTo("search");
        assertThat(toolCall.arguments()).isEmpty();
        assertThat(toolCall.result()).isEqualTo("r");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "null"})
    @DisplayName("blank and null arguments yield empty arguments")
    void emptyArgs(String arguments) {
        ToolCall toolCall = OpenAiSupport.toToolCall(functionCall("c1", "search", arguments), "r");

        assertThat(toolCall.arguments()).isEmpty();
    }

    @Test
    @DisplayName("a message with no tool calls yields a trace with the final response only")
    void noToolCalls() {
        ChatCompletionMessage message = message("answer", List.of());

        AgentTrace trace = OpenAiSupport.toAgentTrace(message);

        assertThat(trace.toolCalls()).isEmpty();
        assertThat(trace.finalResponse()).isEqualTo("answer");
    }

    @Test
    @DisplayName("a null message yields an empty trace without throwing")
    void nullMessage() {
        AgentTrace trace = OpenAiSupport.toAgentTrace(null);

        assertThat(trace.toolCalls()).isEmpty();
        assertThat(trace.finalResponse()).isNull();
        assertThat(OpenAiSupport.toToolCalls(null)).isEmpty();
    }

    @Test
    @DisplayName("custom (non-function) tool calls are filtered out")
    void filtersCustomToolCalls() {
        ChatCompletionMessageToolCall custom =
                ChatCompletionMessageToolCall.ofCustom(ChatCompletionMessageCustomToolCall.builder()
                        .id("c0")
                        .custom(ChatCompletionMessageCustomToolCall.Custom.builder()
                                .name("grep")
                                .input("x")
                                .build())
                        .build());
        ChatCompletionMessageToolCall function = functionCall("c1", "search", "{\"q\": \"x\"}");
        ChatCompletionMessage message = message("ok", List.of(custom, function));

        List<ToolCall> calls = OpenAiSupport.toToolCalls(message);

        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).name()).isEqualTo("search");
    }

    @Test
    @DisplayName("tools convert to tool definitions with a nested schema")
    void toolDefinitions() {
        ChatCompletionTool tool = ChatCompletionTool.ofFunction(ChatCompletionFunctionTool.builder()
                .function(FunctionDefinition.builder()
                        .name("book_hotel")
                        .description("Book a hotel")
                        .parameters(FunctionParameters.builder()
                                .putAdditionalProperty("type", JsonValue.from("object"))
                                .putAdditionalProperty(
                                        "properties", JsonValue.from(Map.of("nights", Map.of("type", "integer"))))
                                .putAdditionalProperty("required", JsonValue.from(List.of("nights")))
                                .build())
                        .build())
                .build());

        List<ToolDefinition> defs = OpenAiSupport.toToolDefinitions(List.of(tool));

        assertThat(defs).hasSize(1);
        ToolDefinition def = defs.get(0);
        assertThat(def.name()).isEqualTo("book_hotel");
        assertThat(def.inputSchema())
                .isEqualTo(Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of("nights", Map.of("type", "integer")),
                        "required",
                        List.of("nights")));
        assertThat(def.description()).isEqualTo("Book a hotel");
        assertThat(def.parameterNames()).contains("nights");
        assertThat(def.requiredParameters()).contains("nights");
        assertThat(def.parameterSchema("nights")).containsEntry("type", "integer");
    }

    @Test
    @DisplayName("raw JSON object parameters convert to tool definitions")
    void rawJsonToolParameters() {
        ChatCompletionTool tool = parse("""
                {
                  "type": "function",
                  "function": {
                    "name": "get_weather",
                    "description": "Returns the current weather for a city",
                    "parameters": {
                      "$schema": "https://json-schema.org/draft/2020-12/schema",
                      "type": "object",
                      "properties": {
                        "city": {
                          "type": "string",
                          "description": "Name of the city"
                        }
                      },
                      "required": ["city"],
                      "additionalProperties": false
                    }
                  }
                }
                """, ChatCompletionTool.class);

        ToolDefinition definition = OpenAiSupport.toToolDefinition(tool);

        assertThat(definition.name()).isEqualTo("get_weather");
        assertThat(definition.description())
                .isEqualTo("Returns the current weather for a city");

        assertThat(definition.inputSchema())
                .containsEntry("$schema", "https://json-schema.org/draft/2020-12/schema")
                .containsEntry("type", "object")
                .containsEntry("required", List.of("city"))
                .containsEntry("additionalProperties", false);

        assertThat(definition.inputSchema())
                .containsEntry(
                        "properties",
                        Map.of("city", Map.of(
                                "type", "string",
                                "description", "Name of the city")));
    }

   @Test
@DisplayName("Java class tools convert to tool definitions")
void javaClassToolDefinitions() {
    ChatCompletionCreateParams params = ChatCompletionCreateParams.builder()
            .model(ChatModel.GPT_4O)
            .addMessage(
                    com.openai.models.chat.completions.ChatCompletionUserMessageParam.builder()
                            .content("What is the weather in London?")
                            .build())
            .addTool(GetWeather.class)
            .build();

    List<ToolDefinition> definitions =
            OpenAiSupport.toToolDefinitions(params.tools().get());

    assertThat(definitions).hasSize(1);

    ToolDefinition definition = definitions.get(0);

    assertThat(definition.name()).isNotBlank();
    assertThat(definition.description())
            .isEqualTo("Returns the current weather for a city");

    assertThat(definition.inputSchema())
            .containsEntry("type", "object")
            .containsKey("properties");

    Map<String, Object> properties =
            (Map<String, Object>) definition.inputSchema().get("properties");

    assertThat(properties).containsKey("city");

    Map<String, Object> city =
            (Map<String, Object>) properties.get("city");

    assertThat(city)
            .containsEntry("type", "string")
            .containsEntry("description", "Name of the city");
}
    

    @ParameterizedTest
    @ValueSource(strings = {
        "\"invalid\"",
        "42",
        "[]"
    })
    @DisplayName("non-object tool parameters are rejected")
    void rejectsNonObjectToolParameters(String parameters) {
        ChatCompletionTool tool = parse(
                """
                {
                  "type": "function",
                  "function": {
                    "name": "test_tool",
                    "parameters": %s
                  }
                }
                """.formatted(parameters),
                ChatCompletionTool.class);

        assertThatThrownBy(() -> OpenAiSupport.toToolDefinition(tool))
                .isInstanceOf(OpenAIInvalidDataException.class)
                .hasMessageContaining("`parameters` is invalid");
    }

    @Test
    @DisplayName("a tool without a description and parameters converts too")
    void minimalToolDefinition() {
        ChatCompletionTool tool = ChatCompletionTool.ofFunction(ChatCompletionFunctionTool.builder()
                .function(FunctionDefinition.builder().name("ping").build())
                .build());

        ToolDefinition def = OpenAiSupport.toToolDefinition(tool);

        assertThat(def.name()).isEqualTo("ping");
        assertThat(def.description()).isEmpty();
        assertThat(def.inputSchema()).isEmpty();
    }

    @Test
    @DisplayName("null tool definitions yield an empty list")
    void nullToolDefinitions() {
        assertThat(OpenAiSupport.toToolDefinitions(null)).isEmpty();
    }

    @Test
    @DisplayName("asJudge delegates to the client and returns the response content")
    void asJudgeDelegates() {
        OpenAIClient client = clientReturning("Judge response");

        String response = OpenAiSupport.asJudge(client, ChatModel.GPT_5_NANO).generate("Test prompt");

        assertThat(response).isEqualTo("Judge response");
    }

    @Test
    @DisplayName("asJudge throws when the response has no content")
    void asJudgeThrowsWhenContentAbsent() {
        OpenAIClient client = clientReturning(null);

        assertThatThrownBy(() ->
                        OpenAiSupport.asJudge(client, ChatModel.GPT_5_NANO).generate("Test prompt"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Judge response content was null");
    }

    @Test
    @DisplayName("the produced trace satisfies the agent evaluators without throwing")
    void roundTripThroughEvaluators() {
        ChatCompletionMessage message = message(
                "done",
                List.of(functionCall("c1", "search_flights", "{\"origin\": \"JFK\", \"destination\": \"CDG\"}")));

        EvalTestCase testCase = OpenAiSupport.toAgentTrace(message).toTestCase("Fly JFK to CDG", List.of());
        testCase = EvalTestCase.builder()
                .inputs(testCase.inputs())
                .actualOutputs(testCase.actualOutputs())
                .expectedOutput("toolCalls", List.of(ToolCall.of("search_flights", Map.of())))
                .metadata(testCase.metadata())
                .build();

        EvalTestCase tc = testCase;
        assertThatCode(() -> ToolCallValidityEvaluator.builder().build().evaluate(tc))
                .doesNotThrowAnyException();
        assertThat(ToolTrajectoryEvaluator.builder()
                        .matchMode(ToolTrajectoryEvaluator.MatchMode.ANY_ORDER)
                        .argumentMatcher(ArgumentMatcher.of(ArgMatchMode.IGNORE))
                        .build()
                        .evaluate(tc)
                        .score())
                .isEqualTo(1.0);
    }

    // OpenAI-compatible servers can leave out fields or send another type. The errors are the ones that the SDK
    // itself throws in version 4.

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            {}                                                 | `choices` is not set
            {'choices': null}                                  | `choices` is null
            {'choices': 'x'}                                   | `choices` is invalid, received x
            {'choices': [{}]}                                  | `message` is not set
            {'choices': [{'message': {'content': [1]}}]}       | `content` is invalid, received [1]
            """)
    @DisplayName("asJudge names the broken field of a response")
    void judgeRejectsBrokenResponse(String json, String message) {
        OpenAIClient client = clientReturningCompletion(parse(json, ChatCompletion.class));

        assertThatThrownBy(() ->
                        OpenAiSupport.asJudge(client, ChatModel.GPT_5_NANO).generate("Test prompt"))
                .isInstanceOf(OpenAIInvalidDataException.class)
                .hasMessage(message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            {'type': 'function', 'function': {'name': 'a', 'arguments': '{}'}}            | `id` is not set
            {'type': 'function', 'id': 'c1'}                                              | `function` is not set
            {'type': 'function', 'id': 'c1', 'function': {'arguments': '{}'}}             | `name` is not set
            {'type': 'function', 'id': 'c1', 'function': {'name': null, 'arguments': '{}'}} | `name` is null
            """)
    @DisplayName("toToolCalls names the broken field of a tool call")
    void toolCallsRejectBrokenCall(String json, String message) {
        ChatCompletionMessage broken = parse("{'tool_calls': [" + json + "]}", ChatCompletionMessage.class);

        assertThatThrownBy(() -> OpenAiSupport.toToolCalls(broken))
                .isInstanceOf(OpenAIInvalidDataException.class)
                .hasMessage(message);
    }

    private static <T> T parse(String json, Class<T> type) {
        try {
            return ObjectMappers.jsonMapper().readValue(json.replace('\'', '"'), type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
