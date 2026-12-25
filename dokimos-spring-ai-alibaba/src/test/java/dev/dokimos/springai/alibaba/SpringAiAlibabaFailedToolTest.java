package dev.dokimos.springai.alibaba;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import dev.dokimos.core.agents.ToolCall;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.util.ClassUtils;
import reactor.core.publisher.Flux;

/** Runs a real agent whose tool fails. Only the replies of the model are scripted. */
class SpringAiAlibabaFailedToolTest {

    /** Calls the weather tool once, then answers. */
    static class ScriptedModel implements ChatModel {

        @Override
        public ChatResponse call(Prompt prompt) {
            boolean toolRan = prompt.getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance);
            AssistantMessage reply = toolRan
                    ? new AssistantMessage("I do not know.")
                    : AssistantMessage.builder()
                            .content("")
                            .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "weather", "{}")))
                            .build();
            return new ChatResponse(List.of(new Generation(reply)));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.defer(() -> Flux.just(call(prompt)));
        }

        @Override
        public ChatOptions getDefaultOptions() {
            return ToolCallingChatOptions.builder().build();
        }

        // Replaces getDefaultOptions() in Spring AI 2.x, so no @Override: 1.x does not have it.
        public ChatOptions getOptions() {
            return ToolCallingChatOptions.builder().build();
        }
    }

    static class BrokenTool implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return DefaultToolDefinition.builder()
                    .name("weather")
                    .description("Weather")
                    .inputSchema("{}")
                    .build();
        }

        @Override
        public String call(String input) {
            throw new IllegalStateException("station is offline");
        }
    }

    @Test
    void marksAToolThatTheAgentReportsAsFailed() throws Exception {
        ReactAgent agent = ReactAgent.builder()
                .name("assistant")
                .model(new ScriptedModel())
                .tools(List.of(new BrokenTool()))
                .build();

        var trace = SpringAiAlibabaSupport.toAgentTrace(
                agent, Map.of(SpringAiAlibabaSupport.MESSAGES_KEY, List.of(new UserMessage("Weather?"))), null);

        ToolCall call = trace.toolCalls().get(0);
        assertThat(call.result()).contains("station is offline");
        // Before version 2.1, a message cannot say that a tool failed
        boolean canReportFailure =
                ClassUtils.isPresent("org.springframework.ai.chat.messages.part.ToolResultPart", null);
        assertThat(call.metadata()).isEqualTo(canReportFailure ? Map.of("error", true) : Map.of());
    }
}
