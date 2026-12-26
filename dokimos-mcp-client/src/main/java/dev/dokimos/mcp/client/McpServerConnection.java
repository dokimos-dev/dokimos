package dev.dokimos.mcp.client;

import dev.dokimos.core.Experimental;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Starts a local MCP server that talks over standard input and output, and stops it again.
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

    /** How long an answer that the server sent before it ended may still take to arrive. */
    private static final long DRAIN_MILLIS = 500;

    private static final long CHILD_EXIT_MILLIS = 2_000;

    private final StdioTransport transport;
    private final McpSyncClient client;
    private final AtomicBoolean closed = new AtomicBoolean();

    private McpServerConnection(ServerParameters parameters, Duration timeout) {
        this.transport = new StdioTransport(parameters);
        this.client = McpClient.sync(transport)
                .requestTimeout(timeout)
                .initializationTimeout(timeout)
                .build();
        // Without this, a call waits for its timeout although the server is gone
        transport.onExit(() -> CompletableFuture.delayedExecutor(DRAIN_MILLIS, TimeUnit.MILLISECONDS)
                .execute(this::dropCalls));
    }

    /**
     * Starts a server and connects to it, with a timeout of 30 seconds for the start and for each call.
     *
     * @param command the command that starts the server
     * @param arguments the arguments of the command
     * @return the connection. Close it to stop the server.
     * @throws IllegalStateException if the server does not start or does not answer. The server is stopped.
     */
    public static McpServerConnection stdio(String command, String... arguments) {
        return stdio(ServerParameters.builder(command).args(arguments).build());
    }

    /**
     * Starts a server and connects to it, with a timeout of 30 seconds for the start and for each call.
     *
     * @param parameters the command, its arguments and additional environment variables
     * @return the connection. Close it to stop the server.
     * @throws IllegalStateException if the server does not start or does not answer. The server is stopped.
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
     * @throws IllegalStateException if the server does not start or does not answer. The server is stopped.
     */
    public static McpServerConnection stdio(ServerParameters parameters, Duration timeout) {
        McpSupport.requireNonNull(parameters, "parameters");
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        McpServerConnection connection = new McpServerConnection(parameters, timeout);
        try {
            connection.client.initialize();
            return connection;
        } catch (RuntimeException | Error e) {
            String reason = connection.startFailure(e, timeout);
            try {
                connection.close();
            } catch (RuntimeException suppressed) {
                e.addSuppressed(suppressed);
            }
            if (e instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(
                    "Could not connect to the MCP server '" + parameters.getCommand() + "': " + reason,
                    connection.transport.startError() != null ? connection.transport.startError() : e);
        }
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
     * @throws IllegalStateException if the connection is closed, or the server has ended or has no tools
     * @see McpSupport#toToolDefinitions(McpSyncClient)
     */
    public List<ToolDefinition> toolDefinitions() {
        requireRunning();
        return McpSupport.toToolDefinitions(client);
    }

    /**
     * Calls a tool and records what happened. If the server ends during the call, the call is recorded as failed
     * with the {@code errorType} {@code crash}. Later calls throw.
     *
     * @param name the name of the tool
     * @param arguments the arguments (may be null)
     * @return the tool call with its result
     * @throws IllegalStateException if the connection is closed or the server has ended
     * @see McpSupport#callTool(McpSyncClient, String, Map)
     */
    public ToolCall callTool(String name, Map<String, Object> arguments) {
        requireRunning();
        try {
            return McpSupport.callTool(client, name, arguments);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            Integer exitCode = exitCode();
            if (exitCode == null || closed.get()) {
                throw e;
            }
            return McpSupport.failedCall(
                            name, arguments, "crash", "The server ended during the call with exit code " + exitCode)
                    .build();
        }
    }

    /** Stops the server and every process it started. Waits up to 10 seconds before it kills the server. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // An interrupted thread could not wait for the server and would leave it running
        boolean interrupted = Thread.interrupted();
        try {
            Process process = transport.process();
            List<ProcessHandle> processes = process == null
                    ? List.of()
                    : Stream.concat(process.descendants(), Stream.of(process.toHandle()))
                            .toList();
            boolean stopped = client.closeGracefully();
            for (ProcessHandle handle : processes) {
                if (stopped && !handle.equals(process.toHandle())) {
                    awaitExit(handle);
                }
                handle.destroyForcibly();
            }
            if (!stopped) {
                // Ends the threads of the SDK, which now no longer wait for the server
                client.closeGracefully();
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void awaitExit(ProcessHandle handle) {
        try {
            handle.onExit().get(CHILD_EXIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            // The caller kills it
        }
    }

    private void requireRunning() {
        if (closed.get()) {
            throw new IllegalStateException("The connection to the MCP server is closed");
        }
        Integer exitCode = exitCode();
        if (exitCode != null) {
            throw new IllegalStateException("The MCP server has ended with exit code " + exitCode);
        }
    }

    /** Ends the calls that still wait for the server. */
    private void dropCalls() {
        if (!closed.get()) {
            client.closeGracefully();
        }
    }

    private String startFailure(Throwable error, Duration timeout) {
        if (transport.startError() != null) {
            return "the command could not be started";
        }
        Integer exitCode = exitCode();
        if (exitCode != null) {
            return "it ended with exit code " + exitCode;
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof TimeoutException) {
                return "it did not answer within " + timeout.toMillis() + " ms";
            }
        }
        return "the handshake failed";
    }

    /** Returns the exit code of the server, or null while it runs. */
    private Integer exitCode() {
        Process process = transport.process();
        return process == null || process.isAlive() ? null : process.exitValue();
    }
}
