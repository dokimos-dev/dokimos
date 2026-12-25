package dev.dokimos.springai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.dokimos.core.Dataset;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.TaskResult;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import dev.dokimos.core.evaluators.agents.ToolCallValidityEvaluator;
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import reactor.core.publisher.Flux;

/** Runs real tools through a real {@link ChatClient}. Only the model's replies are scripted. */
class SpringAiTraceCollectorTest {

    static class Tools {
        @Tool(description = "Weather for a city")
        public String weather(String city) {
            return "sunny in " + city;
        }

        @Tool(description = "Current time")
        public String time() {
            return "noon";
        }

        @Tool(description = "Always fails")
        public String broken() {
            throw new IllegalStateException("db \"main\" is down");
        }

        @Tool(description = "Reads the tenant")
        public String tenant(ToolContext context) {
            return String.valueOf(context.getContext().get("tenant"));
        }
    }

    /**
     * Replies by the first word of the user message and the number of finished tool rounds. Chat models
     * in Spring AI 1.x run tools inside {@code call}, and in 2.x the client does, so this follows suit.
     */
    static class ScriptedModel implements ChatModel {

        private static final boolean MODEL_RUNS_TOOLS = isSpringAi1();
        private final ToolCallingManager tools = ToolCallingManager.builder().build();

        @Override
        public ChatResponse call(Prompt prompt) {
            ChatResponse reply = reply(prompt);
            if (MODEL_RUNS_TOOLS && reply.hasToolCalls()) {
                return call(next(prompt, reply));
            }
            return reply;
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.defer(() -> {
                ChatResponse reply = reply(prompt);
                if (MODEL_RUNS_TOOLS && reply.hasToolCalls()) {
                    // Emit the text of the round before running the tools, like a provider does.
                    String text = reply.getResult().getOutput().getText();
                    return Flux.just(response(reply.getMetadata().getId(), text, List.of()))
                            .concatWith(Flux.defer(() -> stream(next(prompt, reply))));
                }
                return Flux.just(reply);
            });
        }

        @Override
        public ChatOptions getDefaultOptions() {
            return ToolCallingChatOptions.builder().build();
        }

        // Replaces getDefaultOptions() in Spring AI 2.x, so no @Override: 1.x does not have it.
        public ChatOptions getOptions() {
            return ToolCallingChatOptions.builder().build();
        }

        private Prompt next(Prompt prompt, ChatResponse reply) {
            return new Prompt(tools.executeToolCalls(prompt, reply).conversationHistory(), prompt.getOptions());
        }

        private static ChatResponse reply(Prompt prompt) {
            String question = prompt.getInstructions().stream()
                    .filter(UserMessage.class::isInstance)
                    .map(Message::getText)
                    .findFirst()
                    .orElseThrow();
            long round = prompt.getInstructions().stream()
                    .filter(ToolResponseMessage.class::isInstance)
                    .count();
            String city = question.substring(question.indexOf(' ') + 1);
            List<AssistantMessage.ToolCall> calls =
                    switch (question.split(" ")[0] + round) {
                        case "trip0" ->
                            List.of(
                                    call("weather", "{\"city\":\"" + city + "\"}"),
                                    call("weather", "{\"city\":\"near " + city + "\"}"));
                        case "trip1" -> List.of(call("time", "{}"));
                        case "broken0" -> List.of(call("broken", "{}"));
                        case "tenant0" -> List.of(call("tenant", "{}"));
                        case "missing1" -> List.of(call("doesNotExist", "{}"));
                        case "missing0" -> List.of(call("time", "{}"));
                        default -> List.of();
                    };
            return response("round-" + round, calls.isEmpty() ? "answer for " + city : "let me check. ", calls);
        }

        private static ChatResponse response(String id, String text, List<AssistantMessage.ToolCall> calls) {
            AssistantMessage message =
                    AssistantMessage.builder().content(text).toolCalls(calls).build();
            return new ChatResponse(
                    List.of(new Generation(message)),
                    ChatResponseMetadata.builder()
                            .id(id)
                            .usage(new DefaultUsage(10, 5, 15))
                            .build());
        }

        private static AssistantMessage.ToolCall call(String name, String arguments) {
            return new AssistantMessage.ToolCall("id-" + name + arguments.hashCode(), "function", name, arguments);
        }

        private static boolean isSpringAi1() {
            try {
                ToolCallingChatOptions.class.getMethod("setToolCallbacks", List.class);
                return true;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    }

    private final ChatClient client =
            ChatClient.builder(new ScriptedModel()).defaultTools(new Tools()).build();

    @Test
    void shouldRecordEveryToolCallAcrossRounds() {
        AgentTrace trace = SpringAiSupport.toAgentTrace(client, "trip Paris");

        assertThat(trace.toolCalls())
                .extracting(ToolCall::name, ToolCall::arguments, ToolCall::result)
                .containsExactly(
                        tuple("weather", Map.of("city", "Paris"), "\"sunny in Paris\""),
                        tuple("weather", Map.of("city", "near Paris"), "\"sunny in near Paris\""),
                        tuple("time", Map.of(), "\"noon\""));
        assertThat(trace.finalResponse()).isEqualTo("answer for Paris");
    }

    @Test
    void shouldReturnTheAnswerAndNoToolCallsWhenTheModelUsesNoTool() {
        AgentTrace trace = SpringAiSupport.toAgentTrace(client, "hello Paris");

        assertThat(trace.toolCalls()).isEmpty();
        assertThat(trace.finalResponse()).isEqualTo("answer for Paris");
    }

    @Test
    void shouldRecordAClientWithoutTools() {
        ChatClient plain = ChatClient.builder(new ScriptedModel()).build();

        AgentTrace trace = SpringAiSupport.toAgentTrace(plain, "hello Paris");

        assertThat(trace.toolCalls()).isEmpty();
        assertThat(trace.finalResponse()).isEqualTo("answer for Paris");
    }

    @Test
    void shouldRecordAFailingToolAsAnErrorAndLetTheAgentContinue() {
        AgentTrace trace = SpringAiSupport.toAgentTrace(client, "broken Paris");

        ToolCall call = trace.toolCalls().get(0);
        assertThat(call.result()).isEqualTo("{\"error\":\"db \\\"main\\\" is down\"}");
        assertThat(call.metadata()).containsEntry("error", true);
        assertThat(trace.finalResponse()).isEqualTo("answer for Paris");
        EvalResult result = ToolErrorEvaluator.builder().build().evaluate(trace.toTestCase("broken Paris"));
        assertThat(result.success()).isFalse();
    }

    @Test
    void shouldRecordAToolThatThrowsACheckedException() {
        // Java does not allow this in a ToolCallback, but Kotlin does
        ToolCallback tool = mock(ToolCallback.class);
        when(tool.getToolDefinition())
                .thenReturn(DefaultToolDefinition.builder()
                        .name("time")
                        .description("Current time")
                        .inputSchema("{}")
                        .build());
        when(tool.getToolMetadata()).thenReturn(ToolMetadata.builder().build());
        when(tool.call(any(), any())).thenAnswer(invocation -> {
            throw new IOException("clock is unreachable");
        });
        ChatClient withTool = ChatClient.builder(new ScriptedModel())
                .defaultToolCallbacks(tool)
                .build();
        SpringAiTraceCollector collector = new SpringAiTraceCollector();

        assertThatThrownBy(() -> withTool.prompt()
                        .user("missing Paris")
                        .advisors(collector)
                        .call()
                        .content())
                .isInstanceOf(IOException.class);

        assertThat(collector.trace().toolCalls()).singleElement().satisfies(call -> assertThat(call.metadata())
                .containsEntry("error", true));
    }

    @Test
    void shouldKeepEarlierToolCallsWhenTheCallFails() {
        SpringAiTraceCollector collector = new SpringAiTraceCollector();

        assertThatThrownBy(() -> client.prompt()
                        .user("missing Paris")
                        .advisors(collector)
                        .call()
                        .content())
                .hasMessageContaining("doesNotExist");

        assertThat(collector.trace().toolNames()).containsExactly("time");
        assertThat(collector.trace().finalResponse()).isNull();
    }

    @Test
    void shouldPassTheToolContextThrough() {
        SpringAiTraceCollector collector = new SpringAiTraceCollector();

        client.prompt()
                .user("tenant Paris")
                .toolContext(Map.of("tenant", "acme"))
                .advisors(collector)
                .call()
                .content();

        assertThat(collector.trace().toolCalls().get(0).result()).isEqualTo("\"acme\"");
    }

    @Test
    void shouldRecordAStreamedCallWithOnlyTheFinalAnswer() {
        SpringAiTraceCollector collector = new SpringAiTraceCollector();

        client.prompt().user("trip Paris").advisors(collector).stream()
                .content()
                .collectList()
                .block();

        assertThat(collector.trace().toolCalls())
                .extracting(ToolCall::name)
                .containsExactly("weather", "weather", "time");
        assertThat(collector.trace().finalResponse()).isEqualTo("answer for Paris");
    }

    @Test
    void shouldDropStreamedTextThatArrivesAfterTheToolCallItPreceded() {
        AgentTrace trace = traceOfTimeToolThenChunks(
                chunk("round-0", "let me "),
                chunk("round-0", "check. "),
                chunk("round-1", "It is "),
                chunk("round-1", "noon."));

        assertThat(trace.toolNames()).containsExactly("time");
        assertThat(trace.finalResponse()).isEqualTo("It is noon.");
    }

    @Test
    void shouldKeepTheWholeStreamedAnswerWhenEveryChunkHasItsOwnId() {
        AgentTrace trace = traceOfTimeToolThenChunks(chunk("a", "It "), chunk("b", "is "), chunk("c", "noon."));

        assertThat(trace.finalResponse()).isEqualTo("It is noon.");
    }

    @Test
    void shouldKeepTheWholeStreamedAnswerWhenChunksHaveNoId() {
        AgentTrace trace = traceOfTimeToolThenChunks(chunk("", "It is "), chunk("", "noon."));

        assertThat(trace.finalResponse()).isEqualTo("It is noon.");
    }

    /** Streams a call where the tool has finished before any text arrives. */
    private static AgentTrace traceOfTimeToolThenChunks(ChatClientResponse... chunks) {
        SpringAiTraceCollector collector = new SpringAiTraceCollector();
        ChatClientRequest request = ChatClientRequest.builder()
                .prompt(new Prompt(
                        "time Paris",
                        ToolCallingChatOptions.builder()
                                .toolCallbacks(ToolCallbacks.from(new Tools()))
                                .build()))
                .build();
        StreamAdvisorChain chain = mock(StreamAdvisorChain.class);
        when(chain.nextStream(any())).thenAnswer(invocation -> {
            ChatClientRequest advised = invocation.getArgument(0);
            ToolCallingChatOptions options =
                    (ToolCallingChatOptions) advised.prompt().getOptions();
            options.getToolCallbacks().stream()
                    .filter(tool -> tool.getToolDefinition().name().equals("time"))
                    .forEach(tool -> tool.call("{}"));
            return Flux.just(chunks);
        });
        collector.adviseStream(request, chain).blockLast();
        return collector.trace();
    }

    private static ChatClientResponse chunk(String responseId, String text) {
        return ChatClientResponse.builder()
                .chatResponse(ScriptedModel.response(responseId, text, List.of()))
                .build();
    }

    @Test
    void shouldExposeTheToolsForValidityChecks() {
        SpringAiTraceCollector collector = new SpringAiTraceCollector();

        client.prompt().user("trip Paris").advisors(collector).call().content();

        assertThat(collector.toolDefinitions())
                .extracting(ToolDefinition::name)
                .containsExactlyInAnyOrder("weather", "time", "broken", "tenant");
        EvalResult result = ToolCallValidityEvaluator.builder()
                .build()
                .evaluate(collector.trace().toTestCase("trip Paris", collector.toolDefinitions()));
        assertThat(result.success()).isTrue();
    }

    @Test
    void shouldRejectASecondCall() {
        SpringAiTraceCollector collector = new SpringAiTraceCollector();
        client.prompt().user("hello Paris").advisors(collector).call().content();

        assertThatThrownBy(() -> client.prompt()
                        .user("hello Rome")
                        .advisors(collector)
                        .call()
                        .content())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("new SpringAiTraceCollector");
    }

    @Test
    void shouldFailWhenNoCallWasRecorded() {
        assertThatThrownBy(() -> new SpringAiTraceCollector().trace())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(".advisors(collector)");
    }

    @Test
    void agentTaskShouldKeepParallelExamplesApart() {
        Dataset.Builder dataset = Dataset.builder().name("trips");
        for (int i = 0; i < 40; i++) {
            dataset.addExample(Example.of("trip City" + i, "answer for City" + i));
        }

        ExperimentResult result = Experiment.builder()
                .name("trips")
                .dataset(dataset.build())
                .task(SpringAiSupport.agentTask(client))
                .parallelism(8)
                .evaluators(List.of(ToolErrorEvaluator.builder().build()))
                .build()
                .run();

        assertThat(result.passRate()).isEqualTo(1.0);
        List<ItemResult> items = result.runResults().get(0).itemResults();
        assertThat(items).hasSize(40).allSatisfy(item -> {
            String city = item.example().input().substring("trip ".length());
            @SuppressWarnings("unchecked")
            List<ToolCall> calls = (List<ToolCall>) item.actualOutputs().get("toolCalls");
            assertThat(calls).hasSize(3);
            assertThat(calls.get(0).arguments()).containsEntry("city", city);
            assertThat(calls.get(1).arguments()).containsEntry("city", "near " + city);
            assertThat(item.actualOutputs()).containsEntry("output", "answer for " + city);
        });
    }

    @Test
    void measuredAgentTaskShouldAddMetrics() {
        TaskResult result = SpringAiSupport.measuredAgentTask(client, "m", (model, in, out) -> 0.5)
                .run(Example.of("trip Paris", ""));

        assertThat(result.outputs()).containsKeys("output", "toolCalls");
        assertThat(result.metrics().tokensIn()).isPositive();
        assertThat(result.metrics().costUsd()).isEqualTo(0.5);
        assertThat(result.metrics().latencyMs()).isNotNull();
    }

    @Test
    void simpleTaskShouldReturnTheAnswer() {
        assertThat(SpringAiSupport.simpleTask(client).run(Example.of("hello Paris", "")))
                .isEqualTo(Map.of("output", "answer for Paris"));
    }

    @Test
    void measuredTaskShouldReturnTheAnswerWithMetrics() {
        TaskResult result = SpringAiSupport.measuredTask(client, null, null).run(Example.of("hello Paris", ""));

        assertThat(result.outputs()).containsEntry("output", "answer for Paris");
        assertThat(result.metrics().tokensIn()).isEqualTo(10);
        assertThat(result.metrics().tokensOut()).isEqualTo(5);
        assertThat(result.metrics().costUsd()).isNull();
    }

    @Test
    void shouldRejectNullArguments() {
        assertThatThrownBy(() -> SpringAiSupport.agentTask(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SpringAiSupport.measuredAgentTask(null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SpringAiSupport.simpleTask(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SpringAiSupport.measuredTask(null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SpringAiSupport.toAgentTrace(client, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
