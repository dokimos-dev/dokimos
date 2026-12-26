package dev.dokimos.mcp.client;

import dev.dokimos.core.Experimental;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/**
 * Starts a local MCP server that talks over standard input and output, and stops it again. What the server prints to
 * standard error is logged.
 *
 * <p><strong>Experimental.</strong> This class may change in any minor release.
 *
 * <pre>{@code
 * try (McpServerConnection server = McpServerConnection.stdio("npx", "-y", "my-mcp-server")) {
 *     List<ToolDefinition> tools = server.toolDefinitions();
 *     ToolCall call = server.callTool("get_weather", Map.of("city", "Zurich"));
 * }
 * }</pre>
 *
 * <p>The server gets only basic environment variables, such as {@code PATH} and {@code HOME}, and not the API keys
 * of this process. Pass all others with {@link ServerParameters}.
 *
 * <p>For a server that runs elsewhere, create a client with the MCP Java SDK and use {@link McpSupport}.
 *
 * <p>A connection can be used by several threads.
 */
@Experimental
public final class McpServerConnection implements AutoCloseable {

    /** The first start of a server with {@code npx} or {@code uvx} can include a download. */
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private final StdioTransport transport;
    private final McpSyncClient client;
    private volatile boolean closed;

    private McpServerConnection(StdioTransport transport, Duration timeout) {
        this.transport = transport;
        this.client = McpClient.sync(transport)
                .requestTimeout(timeout)
                .initializationTimeout(timeout)
                .build();
        // Without this, a call waits for its timeout although the connection is gone
        transport.onEnd(client::closeGracefully);
    }

    /**
     * Starts a server and connects to it, with a timeout of 30 seconds for the start and for each call.
     *
     * @param command the command that starts the server
     * @param arguments the arguments of the command
     * @return the connection. Close it to stop the server.
     * @throws IllegalStateException if the server does not start or does not answer. The server is stopped. The
     *     message contains the last lines that it printed to standard error.
     */
    public static McpServerConnection stdio(String command, String... arguments) {
        return stdio(ServerParameters.builder(command).args(arguments).build());
    }

    /**
     * Starts a server and connects to it, with a timeout of 30 seconds for the start and for each call.
     *
     * @param parameters the command, its arguments and additional environment variables
     * @return the connection. Close it to stop the server.
     * @throws IllegalStateException if the server does not start or does not answer. The server is stopped. The
     *     message contains the last lines that it printed to standard error.
     */
    public static McpServerConnection stdio(ServerParameters parameters) {
        return stdio(parameters, DEFAULT_TIMEOUT);
    }

    /**
     * Starts a server and connects to it.
     *
     * @param parameters the command, its arguments and additional environment variables
     * @param timeout how long the start and each call may take
     * @return the connection. Close it to stop the server.
     * @throws IllegalArgumentException if the parameters are null or the timeout is not positive
     * @throws IllegalStateException if the server does not start or does not answer. The server is stopped. The
     *     message contains the last lines that it printed to standard error.
     */
    public static McpServerConnection stdio(ServerParameters parameters, Duration timeout) {
        McpSupport.requireNonNull(parameters, "parameters");
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        String failure = "Could not connect to the MCP server '" + parameters.getCommand() + "': ";
        StdioTransport transport;
        try {
            transport = StdioTransport.start(parameters);
        } catch (IOException e) {
            throw new IllegalStateException(failure + "the command could not be started", e);
        }
        try {
            McpServerConnection connection = new McpServerConnection(transport, timeout);
            connection.client.initialize();
            return connection;
        } catch (Error e) {
            transport.stop();
            throw e;
        } catch (RuntimeException e) {
            StdioTransport.End end = transport.end();
            transport.stop();
            String errors = transport.lastErrors();
            throw new IllegalStateException(
                    failure
                            + (end != null ? end.reason() : handshakeFailure(e, timeout))
                            + (errors.isEmpty() ? "" : "\nLast lines of its standard error:\n" + errors),
                    e);
        }
    }

    private static String handshakeFailure(Throwable error, Duration timeout) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof TimeoutException) {
                return "it did not answer within " + timeout.toMillis() + " ms";
            }
        }
        return "the handshake failed";
    }

    /**
     * Returns the client, for everything that this class does not cover.
     *
     * @return the connected client
     */
    public McpSyncClient client() {
        return client;
    }

    /**
     * Loads all tools of the server.
     *
     * @return the tools in the order the server lists them
     * @throws IllegalStateException if the connection is closed or broken, or the server has ended or has no tools
     * @see McpSupport#toToolDefinitions(McpSyncClient)
     */
    public List<ToolDefinition> toolDefinitions() {
        requireRunning();
        return McpSupport.toToolDefinitions(client);
    }

    /**
     * Calls a tool and records what happened. If the server ends during the call, the call is recorded as failed
     * with the {@code errorType} {@code crash}. If the server breaks the connection in another way, for example
     * because it prints logs to standard output, this method throws. All later calls throw at once in both cases.
     *
     * <p>If several calls run while the server ends, all of them are recorded as failed, because nothing tells which
     * one was the cause.
     *
     * @param name the name of the tool
     * @param arguments the arguments (may be null)
     * @return the tool call with its result
     * @throws IllegalStateException if the connection is closed or broken, or the server has ended
     * @throws IllegalArgumentException if the name is blank or the arguments cannot be written as JSON
     * @see McpSupport#callTool(McpSyncClient, String, Map)
     */
    public ToolCall callTool(String name, Map<String, Object> arguments) {
        requireRunning();
        try {
            return McpSupport.callTool(client, name, arguments);
        } catch (RuntimeException e) {
            StdioTransport.End end = transport.end();
            if (end != null && end.crash() && !closed) {
                return McpSupport.failedCall(name, arguments, "crash", "The server crashed: " + end.reason())
                        .build();
            }
            if (end != null || closed) {
                throw unusable(end, e);
            }
            throw e;
        }
    }

    /**
     * Stops the server and the processes that it started. A server that does not end is killed after 5 seconds, or
     * at once if the calling thread is interrupted. If the server ended by itself before, processes that it started
     * may keep running.
     */
    @Override
    public void close() {
        closed = true;
        client.closeGracefully();
        transport.stop();
    }

    private void requireRunning() {
        StdioTransport.End end = transport.end();
        if (closed || end != null) {
            throw unusable(end, null);
        }
    }

    private IllegalStateException unusable(StdioTransport.End end, RuntimeException cause) {
        return new IllegalStateException(
                closed
                        ? "The connection to the MCP server is closed"
                        : "The connection to the MCP server is broken: " + end.reason(),
                cause);
    }
}
