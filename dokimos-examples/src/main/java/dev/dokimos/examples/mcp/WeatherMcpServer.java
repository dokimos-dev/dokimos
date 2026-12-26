package dev.dokimos.examples.mcp;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** A small MCP server with one good tool and one that needs work. {@link McpServerExample} evaluates it. */
public class WeatherMcpServer {

    public static void main(String[] args) {
        // Standard output belongs to the protocol, so everything else that prints must use standard error
        OutputStream protocol = System.out;
        System.setOut(System.err);

        McpServer.sync(new StdioServerTransportProvider(McpJsonDefaults.getMapper(), System.in, protocol))
                .serverInfo("weather", "1.0.0")
                .tools(
                        tool(
                                "get_weather",
                                "Returns the current weather of a city as one sentence.",
                                Map.of("city", Map.of("type", "string", "description", "The city, such as Paris")),
                                arguments -> "It is sunny in " + arguments.get("city") + "."),
                        // The name is not in snake case, and nothing explains the argument
                        tool("fetchForecastHTTP", "Forecast", Map.of("d", Map.of()), arguments -> {
                            throw new IllegalStateException("The forecast service is down");
                        }))
                .build();
    }

    private static SyncToolSpecification tool(
            String name,
            String description,
            Map<String, Object> properties,
            Function<Map<String, Object>, String> implementation) {
        Map<String, Object> schema =
                Map.of("type", "object", "properties", properties, "required", List.copyOf(properties.keySet()));
        return SyncToolSpecification.builder()
                .tool(Tool.builder(name, schema).description(description).build())
                .callHandler((exchange, request) -> {
                    try {
                        return CallToolResult.builder()
                                .addTextContent(implementation.apply(request.arguments()))
                                .build();
                    } catch (RuntimeException e) {
                        return CallToolResult.builder()
                                .addTextContent(e.getMessage())
                                .isError(true)
                                .build();
                    }
                })
                .build();
    }
}
