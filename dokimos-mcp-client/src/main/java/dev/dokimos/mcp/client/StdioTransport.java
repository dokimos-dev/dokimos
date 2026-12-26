package dev.dokimos.mcp.client;

import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import java.lang.reflect.Field;
import java.util.function.Function;
import reactor.core.publisher.Mono;

/** The transport of the SDK, plus access to the server process and safe parallel calls. */
final class StdioTransport extends StdioClientTransport {

    private volatile Runnable onExit = () -> {};
    private volatile Throwable startError;

    StdioTransport(ServerParameters parameters) {
        super(parameters, jsonMapper());
    }

    /** Sets what to do when the server process ends or does not start. Must be called before the client connects. */
    void onExit(Runnable action) {
        this.onExit = action;
    }

    /**
     * Starts the server with an empty environment. The SDK then adds the variables of the {@link ServerParameters}.
     * They contain the basic ones, but the SDK would also pass on all others of this process, such as API keys.
     */
    @Override
    protected ProcessBuilder getProcessBuilder() {
        ProcessBuilder builder = super.getProcessBuilder();
        builder.environment().clear();
        return builder;
    }

    /** Returns why the server process did not start, or null. */
    Throwable startError() {
        return startError;
    }

    @Override
    public Mono<Void> connect(Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler) {
        return super.connect(handler)
                .doOnError(error -> {
                    startError = error;
                    onExit.run();
                })
                .doOnSuccess(ignored -> {
                    Process process = process();
                    if (process != null) {
                        process.onExit().thenRun(() -> onExit.run());
                    }
                });
    }

    /** Older SDK versions reject a message if another thread sends one at the same time. */
    @Override
    public synchronized Mono<Void> sendMessage(JSONRPCMessage message) {
        return super.sendMessage(message);
    }

    /** Returns the server process, or null if it has not started. The SDK has no accessor for it. */
    Process process() {
        try {
            Field field = StdioClientTransport.class.getDeclaredField("process");
            field.setAccessible(true);
            return (Process) field.get(this);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** Finds the JSON mapper of the SDK. Version 0.18 moved the method to another class. */
    private static McpJsonMapper jsonMapper() {
        try {
            Class<?> defaults;
            String method = "getMapper";
            try {
                defaults = Class.forName("io.modelcontextprotocol.json.McpJsonDefaults");
            } catch (ClassNotFoundException e) {
                defaults = McpJsonMapper.class;
                method = "getDefault";
            }
            return (McpJsonMapper) defaults.getMethod(method).invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "The MCP Java SDK found no JSON support. Add mcp-json-jackson2 or mcp-json-jackson3.", e);
        }
    }
}
