package dev.dokimos.examples.mcp;

import static dev.dokimos.core.Assertions.assertEval;
import static org.assertj.core.api.Assertions.assertThat;

import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import dev.dokimos.core.evaluators.agents.ToolDescriptionReliabilityEvaluator;
import dev.dokimos.core.evaluators.agents.ToolNameReliabilityEvaluator;
import dev.dokimos.mcp.client.McpServerConnection;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Tests an MCP server with JUnit. The server runs once for all tests. */
class McpServerExampleTest {

    private static McpServerConnection server;

    @BeforeAll
    static void startServer() {
        server = McpServerExample.startServer();
    }

    @AfterAll
    static void stopServer() {
        server.close();
    }

    @Test
    void theWeatherToolIsWellDescribed() {
        List<ToolDefinition> tools = server.toolDefinitions().stream()
                .filter(tool -> tool.name().equals("get_weather"))
                .toList();
        assertThat(tools).hasSize(1);

        assertEval(
                EvalTestCase.builder().metadata("tools", tools).build(),
                ToolNameReliabilityEvaluator.builder().threshold(1.0).build(),
                ToolDescriptionReliabilityEvaluator.builder().threshold(1.0).build());
    }

    @Test
    void theOtherToolNeedsABetterDescription() {
        EvalTestCase testCase = EvalTestCase.builder()
                .metadata(
                        "tools",
                        server.toolDefinitions().stream()
                                .filter(tool -> tool.name().equals("fetchForecastHTTP"))
                                .toList())
                .build();

        assertThat(ToolNameReliabilityEvaluator.builder()
                        .build()
                        .evaluate(testCase)
                        .success())
                .isFalse();
        assertThat(ToolDescriptionReliabilityEvaluator.builder()
                        .build()
                        .evaluate(testCase)
                        .success())
                .isFalse();
    }

    @Test
    void recordsTheErrorOfATool() {
        ToolCall call = server.callTool("fetchForecastHTTP", Map.of("d", "tomorrow"));

        assertThat(call.result()).isEqualTo("The forecast service is down");
        assertThat(call.metadata()).containsEntry("error", true).containsEntry("errorType", "tool");
    }
}
