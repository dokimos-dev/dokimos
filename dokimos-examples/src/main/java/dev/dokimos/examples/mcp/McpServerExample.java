package dev.dokimos.examples.mcp;

import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Evaluator;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import dev.dokimos.core.evaluators.agents.ToolDescriptionReliabilityEvaluator;
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator;
import dev.dokimos.core.evaluators.agents.ToolNameReliabilityEvaluator;
import dev.dokimos.mcp.client.McpServerConnection;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Evaluates the tools of an MCP server. It needs no API key, because the evaluators run without a judge. To let a
 * model check the wording of the descriptions too, call {@code .judge(...)} on the first two evaluators.
 */
public class McpServerExample {

    public static void main(String[] args) {
        try (McpServerConnection server = startServer()) {
            List<ToolDefinition> tools = server.toolDefinitions();
            List<ToolCall> calls = List.of(
                    server.callTool("get_weather", Map.of("city", "Paris")),
                    server.callTool("fetchForecastHTTP", Map.of("d", "tomorrow")));
            calls.forEach(call -> System.out.println(call.name() + ": " + call.result()));

            EvalTestCase testCase = EvalTestCase.builder()
                    .actualOutput("toolCalls", calls)
                    .metadata("tools", tools)
                    .build();
            List<Evaluator> evaluators = List.of(
                    ToolNameReliabilityEvaluator.builder().build(),
                    ToolDescriptionReliabilityEvaluator.builder().build(),
                    ToolErrorEvaluator.builder().build());
            for (Evaluator evaluator : evaluators) {
                EvalResult result = evaluator.evaluate(testCase);
                System.out.printf("%s: %.2f, %s%n", result.name(), result.score(), result.reason());
            }
        }
    }

    /** Starts {@link WeatherMcpServer} in its own process. Use the command of your server instead. */
    static McpServerConnection startServer() {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return McpServerConnection.stdio(
                java, "-cp", System.getProperty("java.class.path"), WeatherMcpServer.class.getName());
    }
}
