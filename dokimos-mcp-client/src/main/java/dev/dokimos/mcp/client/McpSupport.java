package dev.dokimos.mcp.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dokimos.core.Experimental;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import reactor.core.Exceptions;

/**
 * Reads the tools of an MCP server and records calls to them, so the agent evaluators can score both.
 *
 * <p><strong>Experimental.</strong> This class may change in any minor release.
 *
 * <p>The methods take an {@link McpSyncClient}, so they work with every transport of the MCP Java SDK. For a
 * local server that talks over standard input and output, {@link McpServerConnection} starts the server and
 * creates the client.
 *
 * <p>A failed call has the metadata entry {@code error=true}, so {@code ToolErrorEvaluator} counts it. The entry
 * {@code errorType} says what failed:
 * <ul>
 *   <li>{@code tool}: the tool ran and reported an error with {@code isError}. A model can read this error and
 *       try again.</li>
 *   <li>{@code protocol}: the server answered with a JSON-RPC error, for example because it does not know the
 *       tool. The entry {@code errorCode} has the code.</li>
 *   <li>{@code timeout}: the server did not answer in time.</li>
 *   <li>{@code crash}: the server process ended during the call. Only {@link McpServerConnection} can tell.</li>
 * </ul>
 */
@Experimental
public final class McpSupport {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private McpSupport() {}

    /**
     * Loads all tools of a server, including those on later pages.
     *
     * @param client a client that is connected to the server
     * @return the tools in the order the server lists them
     * @throws IllegalStateException if the server has no tools or repeats a page
     * @throws McpError if the server answers with an error
     */
    public static List<ToolDefinition> toToolDefinitions(McpSyncClient client) {
        requireNonNull(client, "client");
        List<ToolDefinition> tools = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String cursor = null;
        do {
            McpSchema.ListToolsResult page = client.listTools(cursor);
            tools.addAll(toToolDefinitions(page.tools()));
            cursor = page.nextCursor();
            if (cursor != null && !cursor.isEmpty() && !seen.add(cursor)) {
                throw new IllegalStateException("The MCP server returned the page cursor '" + cursor + "' twice");
            }
        } while (cursor != null && !cursor.isEmpty());
        return List.copyOf(tools);
    }

    /**
     * Converts the tools of an MCP server.
     *
     * @param tools the tools (may be null)
     * @return the tool definitions, or an empty list
     */
    public static List<ToolDefinition> toToolDefinitions(List<McpSchema.Tool> tools) {
        return tools == null
                ? List.of()
                : tools.stream().map(McpSupport::toToolDefinition).toList();
    }

    /**
     * Converts one tool of an MCP server. A missing description becomes an empty one.
     *
     * @param tool the tool
     * @return the tool definition
     * @throws IllegalArgumentException if the tool is null or has no name
     */
    public static ToolDefinition toToolDefinition(McpSchema.Tool tool) {
        requireNonNull(tool, "tool");
        return ToolDefinition.of(tool.name(), Objects.requireNonNullElse(tool.description(), ""), inputSchema(tool));
    }

    /**
     * Converts the result of a call that has already been made, for example by an agent.
     *
     * <p>The text parts of the result are joined with line breaks. Every other part becomes a placeholder, such
     * as {@code [image]} or {@code [resource_link: file:///report.pdf]}. A result without any text or other part is
     * recorded as its structured content, or as {@code [no content]} if there is none. {@code ToolErrorEvaluator}
     * would count a blank result as a failure, but in MCP only {@code isError} reports one. If a result has both
     * text and structured content, the metadata entry {@code structuredContent} has the latter.
     *
     * @param name the name of the tool
     * @param arguments the arguments of the call (may be null)
     * @param result the result
     * @return the tool call
     * @throws IllegalArgumentException if the name is blank or the result is null
     */
    public static ToolCall toToolCall(String name, Map<String, Object> arguments, McpSchema.CallToolResult result) {
        requireNonNull(result, "result");
        ToolCall.Builder call = ToolCall.builder().name(name).arguments(nullToEmpty(arguments));
        List<McpSchema.Content> content = result.content() == null ? List.of() : result.content();
        String text = content.stream().map(McpSupport::describe).collect(Collectors.joining("\n"));
        Object structured = result.structuredContent();
        if (!text.isBlank()) {
            call.result(text);
            if (structured != null) {
                call.metadata("structuredContent", structured);
            }
        } else {
            call.result(structured != null ? toJson(structured) : "[no content]");
        }
        if (Boolean.TRUE.equals(result.isError())) {
            call.metadata("error", true).metadata("errorType", "tool");
        }
        return call.build();
    }

    /**
     * Calls a tool and records what happened. An error of the tool, an error of the protocol and a timeout are
     * recorded as a failed call. Everything else is thrown, for example if the client cannot reach the server,
     * because it says nothing about the tool.
     *
     * <p>For a server that runs over standard input and output, use {@link McpServerConnection}. The transport of the
     * SDK does not notice when such a server breaks the connection, and every call becomes a timeout.
     *
     * @param client a client that is connected to the server
     * @param name the name of the tool
     * @param arguments the arguments (may be null)
     * @return the tool call with its result
     * @throws IllegalArgumentException if the client is null or the name is blank
     */
    public static ToolCall callTool(McpSyncClient client, String name, Map<String, Object> arguments) {
        requireNonNull(client, "client");
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("name must not be null or blank");
        }
        Map<String, Object> input = nullToEmpty(arguments);
        try {
            return toToolCall(name, input, client.callTool(new McpSchema.CallToolRequest(name, input)));
        } catch (McpError e) {
            ToolCall.Builder call = failedCall(name, input, "protocol", e.getMessage());
            if (e.getJsonRpcError() != null && e.getJsonRpcError().code() != null) {
                call.metadata("errorCode", e.getJsonRpcError().code());
            }
            return call.build();
        } catch (RuntimeException e) {
            // A timeout while connecting is wrapped in another exception, so it is thrown
            if (Exceptions.unwrap(e) instanceof TimeoutException) {
                return failedCall(name, input, "timeout", "The server did not answer in time")
                        .build();
            }
            throw e;
        }
    }

    static ToolCall.Builder failedCall(String name, Map<String, Object> arguments, String errorType, String message) {
        return ToolCall.builder()
                .name(name)
                .arguments(nullToEmpty(arguments))
                .result(toJson(Map.of("error", message == null || message.isBlank() ? "unknown" : message)))
                .metadata("error", true)
                .metadata("errorType", errorType);
    }

    private static String describe(McpSchema.Content content) {
        if (content instanceof McpSchema.TextContent text) {
            return Objects.requireNonNullElse(text.text(), "");
        }
        if (content instanceof McpSchema.EmbeddedResource embedded) {
            if (embedded.resource() instanceof McpSchema.TextResourceContents text && text.text() != null) {
                return text.text();
            }
            return embedded.resource() == null
                    ? "[resource]"
                    : "[resource: " + embedded.resource().uri() + "]";
        }
        if (content instanceof McpSchema.ResourceLink link) {
            return "[resource_link: " + link.uri() + "]";
        }
        return content == null ? "[unknown]" : "[" + content.type() + "]";
    }

    /** Calls {@code inputSchema()} by reflection, because it returns a map since version 2 of the SDK. */
    private static Map<String, Object> inputSchema(McpSchema.Tool tool) {
        Object schema;
        try {
            schema = McpSchema.Tool.class.getMethod("inputSchema").invoke(tool);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("This version of the MCP Java SDK is not supported", e);
        }
        if (schema == null) {
            return Map.of();
        }
        Map<String, Object> map = MAPPER.convertValue(schema, new TypeReference<LinkedHashMap<String, Object>>() {});
        map.values().removeIf(Objects::isNull);
        return map;
    }

    private static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return String.valueOf(value);
        }
    }

    private static Map<String, Object> nullToEmpty(Map<String, Object> arguments) {
        return arguments == null ? Map.of() : arguments;
    }

    static void requireNonNull(Object value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " must not be null");
        }
    }
}
