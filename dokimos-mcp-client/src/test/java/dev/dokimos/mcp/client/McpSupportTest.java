package dev.dokimos.mcp.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dokimos.core.agents.ToolCall;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Reads the MCP types from JSON, because their constructors differ between versions of the SDK. */
class McpSupportTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void keepsTheSchemaOfATool() throws Exception {
        Tool tool = MAPPER.readValue("""
                {"name": "search", "description": "Finds orders", "inputSchema": {
                  "type": "object",
                  "properties": {"status": {"$ref": "#/$defs/Status"}, "limit": {"type": "integer", "default": null}},
                  "required": ["status"],
                  "additionalProperties": false,
                  "$defs": {"Status": {"type": "string", "enum": ["open", "closed"]}}}}""", Tool.class);

        assertThat(McpSupport.toToolDefinition(tool).inputSchema())
                .containsOnlyKeys("type", "properties", "required", "additionalProperties", "$defs")
                .containsEntry("additionalProperties", false)
                .containsEntry("required", List.of("status"))
                .containsEntry("$defs", Map.of("Status", Map.of("type", "string", "enum", List.of("open", "closed"))));
    }

    @Test
    void anErrorCountsWhateverItsTextIs() throws Exception {
        for (String content : List.of("[]", "[{\"type\": \"text\", \"text\": \"0\"}]")) {
            ToolCall call =
                    McpSupport.toToolCall("t", null, result("{\"content\": " + content + ", \"isError\": true}"));

            assertThat(call.metadata()).containsEntry("error", true).containsEntry("errorType", "tool");
        }
    }

    @Test
    void isErrorFalseIsASuccess() throws Exception {
        ToolCall call = McpSupport.toToolCall(
                "t", Map.of(), result("{\"content\": [{\"type\": \"text\", \"text\": \"ok\"}], \"isError\": false}"));

        assertThat(call.result()).isEqualTo("ok");
        assertThat(call.metadata()).isEmpty();
    }

    @Test
    void keepsArgumentsThatAreNull() throws Exception {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("city", null);

        assertThat(McpSupport.toToolCall("t", arguments, result("{\"content\": []}"))
                        .arguments())
                .isEqualTo(Collections.singletonMap("city", null));
        assertThat(McpSupport.toToolCall("t", null, result("{\"content\": []}")).arguments())
                .isEmpty();
    }

    @Test
    void rejectsMissingArguments() {
        assertThat(McpSupport.toToolDefinitions((List<Tool>) null)).isEmpty();
        assertThatThrownBy(() -> McpSupport.toToolDefinitions((McpSyncClient) null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> McpSupport.toToolCall("t", Map.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> McpSupport.callTool(null, "t", Map.of())).isInstanceOf(IllegalArgumentException.class);
    }

    /** An outage says nothing about the tool, so it must not lower the score. */
    @Test
    @Timeout(30)
    void throwsWhenTheServerCannotBeReached() {
        McpSyncClient client = McpClient.sync(HttpClientStreamableHttpTransport.builder("http://localhost:1")
                        .build())
                .requestTimeout(Duration.ofSeconds(3))
                .initializationTimeout(Duration.ofSeconds(3))
                .build();
        try {
            assertThatThrownBy(() -> McpSupport.callTool(client, "t", Map.of())).isInstanceOf(RuntimeException.class);
        } finally {
            client.closeGracefully();
        }
    }

    @Test
    @Timeout(30)
    void throwsWhenTheServerNeverCompletesTheHandshake(@TempDir Path directory) {
        ServerParameters parameters = FixtureServer.parameters(directory.resolve("pids"), "silent");
        StdioTransport transport = new StdioTransport(parameters);
        McpSyncClient client = McpClient.sync(transport)
                .requestTimeout(Duration.ofSeconds(2))
                .initializationTimeout(Duration.ofSeconds(2))
                .build();
        try {
            assertThatThrownBy(() -> McpSupport.callTool(client, "t", Map.of())).isInstanceOf(RuntimeException.class);
        } finally {
            client.closeGracefully();
        }
    }

    private static CallToolResult result(String json) throws Exception {
        return MAPPER.readValue(json, CallToolResult.class);
    }
}
