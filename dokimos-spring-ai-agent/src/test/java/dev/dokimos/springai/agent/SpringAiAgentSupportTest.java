package dev.dokimos.springai.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import dev.dokimos.core.Dataset;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.TaskResult;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.RunException;
import org.springframework.ai.agent.chatclient.ChatClientAgent;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.graph.ModelGraphAgent;
import org.springframework.ai.agent.graph.builtins.AgentNodes;
import org.springframework.ai.agent.graph.builtins.ToolCallLoop;
import org.springframework.ai.agent.test.ScriptedChatModel;
import org.springframework.ai.agent.tools.AgentTools;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.annotation.Tool;

class SpringAiAgentSupportTest {

    static class Tools {
        @Tool
        String weather(String city) {
            return "sunny in " + city;
        }

        @Tool
        String broken() {
            throw new IllegalStateException("db is down");
        }
    }

    record Answer(String city, int degrees) {}

    /** Calls the weather tool with the user's text as the city, then answers. Safe to share. */
    static class WeatherModel implements ChatModel {

        @Override
        public ChatResponse call(Prompt prompt) {
            String city = prompt.getUserMessage().getText();
            boolean toolRan = prompt.getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance);
            AssistantMessage reply = toolRan
                    ? new AssistantMessage("answer for " + city)
                    : AssistantMessage.builder()
                            .content("")
                            .toolCalls(List.of(new AssistantMessage.ToolCall(
                                    "1", "function", "weather", "{\"city\":\"" + city + "\"}")))
                            .build();
            return new ChatResponse(List.of(new Generation(reply)));
        }

        @Override
        public ChatOptions getOptions() {
            return ToolCallingChatOptions.builder().build();
        }
    }

    private static Agent<String, String> graphAgent(ChatModel model) {
        return ModelGraphAgent.builder(ToolCallLoop.create(), model)
                .tools(new Tools())
                .build();
    }

    private static Agent<String, String> clientAgent(ChatModel model) {
        return ChatClientAgent.of(
                ChatClient.builder(model).defaultTools(new Tools()).build());
    }

    static Stream<Agent<String, String>> weatherAgents() {
        return Stream.of(graphAgent(new WeatherModel()), clientAgent(new WeatherModel()));
    }

    @ParameterizedTest
    @MethodSource("weatherAgents")
    void shouldRecordToolCallsAndTheAnswer(Agent<String, String> agent) {
        AgentTrace trace = SpringAiAgentSupport.toAgentTrace(agent, "Paris");

        assertThat(trace.toolCalls())
                .extracting(ToolCall::name, ToolCall::arguments, ToolCall::result, ToolCall::metadata)
                .containsExactly(tuple("weather", Map.of("city", "Paris"), "\"sunny in Paris\"", Map.of()));
        assertThat(trace.finalResponse()).isEqualTo("answer for Paris");
    }

    @ParameterizedTest
    @MethodSource("weatherAgents")
    void agentTaskShouldKeepParallelExamplesApart(Agent<String, String> agent) {
        Dataset.Builder dataset = Dataset.builder().name("cities");
        for (int i = 0; i < 40; i++) {
            dataset.addExample(Example.of("City" + i, ""));
        }

        ExperimentResult result = Experiment.builder()
                .name("cities")
                .dataset(dataset.build())
                .task(SpringAiAgentSupport.agentTask(agent))
                .parallelism(8)
                .evaluators(List.of(ToolErrorEvaluator.builder().build()))
                .build()
                .run();

        assertThat(result.itemResults()).hasSize(40).allSatisfy(item -> {
            String city = item.example().input();
            @SuppressWarnings("unchecked")
            List<ToolCall> calls = (List<ToolCall>) item.actualOutputs().get("toolCalls");
            assertThat(calls).hasSize(1);
            assertThat(calls.get(0).arguments()).containsEntry("city", city);
            assertThat(item.actualOutputs()).containsEntry("output", "answer for " + city);
        });
    }

    @Test
    void shouldRecordAFailingToolAsAnErrorAndLetTheAgentContinue() {
        Agent<String, String> agent = graphAgent(
                new ScriptedChatModel().replyWithToolCall("broken", "{}").reply("sorry"));

        AgentTrace trace = SpringAiAgentSupport.toAgentTrace(agent, "hi");

        assertThat(trace.toolCalls().get(0).result()).isEqualTo("{\"error\":\"db is down\"}");
        assertThat(trace.toolCalls().get(0).metadata()).containsEntry("error", true);
        assertThat(trace.finalResponse()).isEqualTo("sorry");
        assertThat(ToolErrorEvaluator.builder()
                        .build()
                        .evaluate(trace.toTestCase("hi"))
                        .success())
                .isFalse();
    }

    @Test
    void shouldIncludeTheToolCallsOfASubagentWithItsPath() {
        Agent<String, String> forecaster = ChatClientAgent.builder(ChatClient.builder(new WeatherModel())
                        .defaultTools(new Tools())
                        .build())
                .name("forecaster")
                .description("Forecasts the weather")
                .build();
        ChatModel model = new ScriptedChatModel()
                .replyWithToolCall("forecaster", "{\"input\":\"Rome\"}")
                .reply("done");
        Agent<String, String> agent = ModelGraphAgent.builder(ToolCallLoop.create(), model)
                .toolCallbacks(AgentTools.asToolCallback(forecaster))
                .build();

        AgentTrace trace = SpringAiAgentSupport.toAgentTrace(agent, "hi");

        assertThat(trace.toolCalls())
                .extracting(ToolCall::name, call -> call.metadata().get("path"))
                .containsExactly(tuple("weather", "forecaster/"), tuple("forecaster", null));
    }

    @Test
    void shouldRecordAStructuredAnswerAsJson() {
        Agent<String, Answer> agent = GraphAgent.builder(Graph.sequence(AgentNodes.builder("answer")
                                .inputType(String.class)
                                .outputType(Answer.class)
                                .action(city -> new Answer(city, 21))
                                .build())
                        .build())
                .build();

        assertThat(SpringAiAgentSupport.toAgentTrace(agent, "Paris").finalResponse())
                .isEqualTo("{\"city\":\"Paris\",\"degrees\":21}");
    }

    @Test
    void measuredAgentTaskShouldAddUpTheTokensOfAllModelCalls() {
        ChatModel model = new ScriptedChatModel()
                .replyWithToolCall("weather", "{\"city\":\"Paris\"}")
                .reply("sunny")
                .usage(10, 5);

        TaskResult result = SpringAiAgentSupport.measuredAgentTask(graphAgent(model), "m", (id, in, out) -> 0.5)
                .run(Example.of("hi", ""));

        assertThat(result.outputs()).containsEntry("output", "sunny").containsKey("toolCalls");
        assertThat(result.metrics().tokensIn()).isEqualTo(20);
        assertThat(result.metrics().tokensOut()).isEqualTo(10);
        assertThat(result.metrics().costUsd()).isEqualTo(0.5);
        assertThat(result.metrics().latencyMs()).isNotNull();
    }

    @Test
    void measuredAgentTaskShouldLeaveTokensEmptyWhenTheModelReportsNone() {
        TaskResult result = SpringAiAgentSupport.measuredAgentTask(graphAgent(new WeatherModel()), null, null)
                .run(Example.of("Paris", ""));

        assertThat(result.metrics().tokensIn()).isNull();
        assertThat(result.metrics().tokensOut()).isNull();
        assertThat(result.metrics().costUsd()).isNull();
    }

    @Test
    void shouldThrowWhenTheAgentFails() {
        Agent<String, String> agent = graphAgent(new ScriptedChatModel().failure("model is down"));

        assertThatThrownBy(() -> SpringAiAgentSupport.toAgentTrace(agent, "hi"))
                .isInstanceOf(RunException.class)
                .hasMessageContaining("model is down");
    }

    @Test
    void shouldThrowWhenTheRunWaitsForHumanInput() {
        Agent<String, String> agent = GraphAgent.builder(
                        Graph.sequence(AgentNodes.interrupt("approve", String.class, String.class, text -> "Publish?"))
                                .build())
                .build();

        assertThatThrownBy(() -> SpringAiAgentSupport.toAgentTrace(agent, "hi"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("human input");
    }

    @Test
    void shouldRejectNullArguments() {
        assertThatThrownBy(() -> SpringAiAgentSupport.agentTask(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SpringAiAgentSupport.measuredAgentTask(null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SpringAiAgentSupport.toAgentTrace(graphAgent(new WeatherModel()), null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
