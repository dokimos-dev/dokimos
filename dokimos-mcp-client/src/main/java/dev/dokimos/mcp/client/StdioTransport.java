package dev.dokimos.mcp.client;

import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Runs a server as a child process and exchanges one JSON message per line with it.
 *
 * <p>The transport of the SDK stops reading without an error when a line is not a protocol message, so every later
 * call looks like a timeout. It also gives no access to the process. This one reports why a connection ended.
 */
final class StdioTransport implements McpClientTransport {

    private static final Logger LOGGER = LoggerFactory.getLogger(StdioTransport.class);

    /** The variables that the SDK passes on too. {@code PATHEXT} and {@code COMSPEC} are for scripts on Windows. */
    private static final Set<String> BASIC_VARIABLES = Set.of(
            "HOME",
            "LOGNAME",
            "PATH",
            "SHELL",
            "TERM",
            "USER",
            "APPDATA",
            "COMSPEC",
            "HOMEDRIVE",
            "HOMEPATH",
            "LOCALAPPDATA",
            "PATHEXT",
            "PROCESSOR_ARCHITECTURE",
            "SYSTEMDRIVE",
            "SYSTEMROOT",
            "TEMP",
            "USERNAME",
            "USERPROFILE");

    /** Jackson rejects a longer text. */
    private static final int MAX_JSON_TEXT = 20_000_000;

    private static final int MAX_LINES = 10;
    private static final int MAX_LINE_LENGTH = 200;

    /** How long the exit code or the last output may take to arrive after the first sign that a server is gone. */
    private static final long SETTLE_MILLIS = 1_000;

    private static final long CRASH_MILLIS = 200;

    private static final long SERVER_EXIT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long CHILD_EXIT_NANOS = TimeUnit.SECONDS.toNanos(2);

    private final McpJsonMapper jsonMapper;
    private final Process process;
    private final Deque<String> lastErrors = new ArrayDeque<>();
    private final Thread errorReader;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(task -> daemon("writer", task));
    private volatile Thread reader;
    private volatile Runnable onEnd = () -> {};
    private volatile boolean stopping;
    private volatile End end;

    /** Why a connection ended. A crash is the end of the process itself. */
    record End(boolean crash, String reason) {}

    private StdioTransport(Process process, McpJsonMapper jsonMapper) {
        this.process = process;
        this.jsonMapper = jsonMapper;
        this.errorReader = daemon("stderr", this::readErrors);
        errorReader.start();
    }

    /** Starts the server process. */
    static StdioTransport start(ServerParameters parameters) throws IOException {
        // First, because it can fail
        McpJsonMapper jsonMapper = jsonMapper();
        List<String> command = new ArrayList<>();
        command.add(parameters.getCommand());
        command.addAll(parameters.getArgs());
        ProcessBuilder builder = new ProcessBuilder(command);
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        Map<String, String> environment = environment(System.getenv(), parameters.getEnv(), windows);
        builder.environment().clear();
        builder.environment().putAll(environment);
        return new StdioTransport(builder.start(), jsonMapper);
    }

    /**
     * Returns the variables for the server: the basic ones of this process and the additional ones. Windows writes
     * the names in mixed case, such as {@code Path}, and {@code PATH} is the same variable there. Exported shell
     * functions are left out.
     */
    static Map<String, String> environment(Map<String, String> own, Map<String, String> additional, boolean windows) {
        Map<String, String> result = new HashMap<>();
        own.forEach((name, value) -> {
            if (BASIC_VARIABLES.contains(name.toUpperCase(Locale.ROOT)) && !value.startsWith("()")) {
                result.put(name, value);
            }
        });
        if (windows) {
            additional.keySet().forEach(name -> result.keySet().removeIf(name::equalsIgnoreCase));
        }
        result.putAll(additional);
        return result;
    }

    /** Sets what to do when the connection ends without {@link #stop()}. Must be called before the client connects. */
    void onEnd(Runnable action) {
        this.onEnd = action;
    }

    /** Returns why the connection ended, or null while it works. */
    End end() {
        return end;
    }

    /** Returns the last lines that the server printed to standard error, shortened if they are long. */
    String lastErrors() {
        join(errorReader);
        synchronized (lastErrors) {
            return String.join("\n", lastErrors);
        }
    }

    @Override
    public Mono<Void> connect(Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler) {
        return Mono.fromRunnable(() -> {
            reader = daemon("stdout", () -> readMessages(handler));
            reader.start();
            process.onExit().thenRun(() -> daemon("exit", () -> checkEnd("")).start());
        });
    }

    /** Writes on its own thread, because a server that does not read would block the caller. */
    @Override
    public Mono<Void> sendMessage(JSONRPCMessage message) {
        return Mono.<Void>fromRunnable(() -> write(message)).subscribeOn(Schedulers.fromExecutor(writer));
    }

    private void write(JSONRPCMessage message) {
        if (stopping || end != null) {
            throw new IllegalStateException("The connection to the MCP server has ended");
        }
        byte[] line;
        try {
            line = (jsonMapper.writeValueAsString(message) + "\n").getBytes(StandardCharsets.UTF_8);
        } catch (IOException e) {
            // Not a problem of the server, so the connection stays
            throw new IllegalArgumentException("Could not write the call as JSON: " + e.getMessage(), e);
        }
        try {
            OutputStream output = process.getOutputStream();
            output.write(line);
            output.flush();
        } catch (IOException e) {
            LOGGER.debug("Could not write to the MCP server", e);
            checkEnd("it stopped reading its standard input");
        }
    }

    private void readMessages(Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler) {
        try (BufferedReader lines = lines(process.getInputStream())) {
            String line;
            while ((line = lines.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JSONRPCMessage message;
                try {
                    message = McpSchema.deserializeJsonRpcMessage(jsonMapper, line);
                } catch (IOException | RuntimeException e) {
                    endWithUnreadable(line);
                    LOGGER.debug("Could not read a line of the MCP server", e);
                    return;
                }
                handler.apply(Mono.just(message))
                        .subscribe(
                                ignored -> {}, error -> LOGGER.warn("Could not handle a message of the server", error));
            }
        } catch (IOException e) {
            LOGGER.debug("Could not read from the MCP server", e);
        }
        daemon("end", () -> checkEnd("it closed its standard output")).start();
    }

    /** A server that crashes while it answers leaves an incomplete line, so this looks at the process first. */
    private void endWithUnreadable(String line) {
        try {
            boolean exited = process.waitFor(CRASH_MILLIS, TimeUnit.MILLISECONDS);
            String reason = unreadable(line);
            end(new End(exited, exited ? exitReason() + ". Before that, " + reason : reason));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String exitReason() {
        return "it ended with exit code " + process.exitValue();
    }

    private static String unreadable(String line) {
        if (line.length() > MAX_JSON_TEXT) {
            return "it sent a message of " + line.length() + " characters, which is too large";
        }
        return "it printed a line that is not a protocol message to standard output: " + shorten(line)
                + "\nLogs of the server must go to standard error.";
    }

    private void readErrors() {
        try (BufferedReader lines = lines(process.getErrorStream())) {
            String line;
            while ((line = lines.readLine()) != null) {
                LOGGER.info("MCP server: {}", line);
                synchronized (lastErrors) {
                    lastErrors.add(shorten(line));
                    if (lastErrors.size() > MAX_LINES) {
                        lastErrors.remove();
                    }
                }
            }
        } catch (IOException e) {
            LOGGER.debug("Could not read the errors of the MCP server", e);
        }
    }

    /** Ends the connection, and finds out first if the process has exited. */
    private void checkEnd(String reasonWhileAlive) {
        try {
            if (process.waitFor(SETTLE_MILLIS, TimeUnit.MILLISECONDS)) {
                // The server can have sent an answer just before it exited
                join(reader);
                end(new End(true, exitReason()));
            } else {
                end(new End(false, reasonWhileAlive));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void end(End reason) {
        synchronized (this) {
            if (stopping || end != null) {
                return;
            }
            end = reason;
        }
        daemon("end", onEnd).start();
    }

    /**
     * Stops the server and the processes that it started, and waits until they are gone. A server that has already
     * exited does not tell which processes it started, so those keep running.
     */
    synchronized void stop() {
        if (stopping) {
            return;
        }
        stopping = true;
        List<ProcessHandle> children = process.descendants().toList();
        // A server in Docker or behind a script often does not get the signal, but it sees the end of its input. On
        // another thread, and not with process.destroy(), because closing waits for a write that nobody reads.
        daemon("stdin", this::closeInput).start();
        process.toHandle().destroy();
        awaitExit(process.toHandle(), System.nanoTime() + SERVER_EXIT_NANOS);
        long deadline = System.nanoTime() + CHILD_EXIT_NANOS;
        children.forEach(child -> awaitExit(child, deadline));
        writer.shutdownNow();
    }

    private void closeInput() {
        try {
            process.getOutputStream().close();
        } catch (IOException e) {
            LOGGER.debug("Could not close the standard input of the MCP server", e);
        }
    }

    private static void awaitExit(ProcessHandle handle, long deadline) {
        try {
            handle.onExit().get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // Killed below
        }
        handle.destroyForcibly();
    }

    @Override
    public Mono<Void> closeGracefully() {
        return Mono.fromRunnable(this::stop);
    }

    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> type) {
        return jsonMapper.convertValue(data, type);
    }

    private static void join(Thread thread) {
        try {
            thread.join(SETTLE_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static BufferedReader lines(InputStream stream) {
        return new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
    }

    private static String shorten(String line) {
        return line.length() <= MAX_LINE_LENGTH ? line : line.substring(0, MAX_LINE_LENGTH) + "...";
    }

    private static Thread daemon(String name, Runnable task) {
        Thread thread = new Thread(task, "dokimos-mcp-" + name);
        thread.setDaemon(true);
        return thread;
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
