package dev.dokimos.examples.springai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.dokimos.core.CallMetrics;
import dev.dokimos.core.ExperimentResult;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

class SpringAiCostMetricsExampleTest {

    @Test
    void exampleCapturesTokenUsageCostAndLatencyWithoutExternalServices() {
        ChatModel model = prompt -> {
            String answer =
                    switch (prompt.getInstructions().get(0).getText()) {
                        case "What is the capital of France?" -> "Paris";
                        case "What is the capital of Japan?" -> "Tokyo";
                        default -> throw new IllegalArgumentException("Unexpected question");
                    };
            return new ChatResponse(
                    List.of(new Generation(new AssistantMessage(answer))),
                    ChatResponseMetadata.builder()
                            .usage(new DefaultUsage(20, 10, 30))
                            .build());
        };

        ExperimentResult result = SpringAiCostMetricsExample.runExperiment(
                ChatClient.builder(model).build(), null);

        assertThat(result.itemResults()).hasSize(2).allSatisfy(item -> {
            assertThat(item.success()).isTrue();
            CallMetrics metrics = item.metrics();
            assertThat(metrics).isNotNull();
            assertThat(metrics.tokensIn()).isEqualTo(20);
            assertThat(metrics.tokensOut()).isEqualTo(10);
            assertThat(metrics.costUsd()).isEqualTo(0.000005);
            assertThat(metrics.latencyMs()).isNotNull().isGreaterThanOrEqualTo(0L);
        });
    }

    @Test
    void exampleLeavesUnmeasuredTokensAndCostUnknown() {
        ChatModel model = prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage("Paris"))));

        ExperimentResult result = SpringAiCostMetricsExample.runExperiment(
                ChatClient.builder(model).build(), null);

        assertThat(result.itemResults()).hasSize(2).allSatisfy(item -> {
            CallMetrics metrics = item.metrics();
            assertThat(metrics).isNotNull();
            assertThat(metrics.tokensIn()).isNull();
            assertThat(metrics.tokensOut()).isNull();
            assertThat(metrics.costUsd()).isNull();
            assertThat(metrics.latencyMs()).isNotNull().isGreaterThanOrEqualTo(0L);
        });
    }
}
