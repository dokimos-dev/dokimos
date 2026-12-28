package dev.dokimos.mcp.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.transport.ServerParameters;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;

/**
 * A small MCP server that the tests start as a real process. It speaks the protocol without the SDK, because the
 * server of the SDK has no pages and never misbehaves.
 *
 * <p>The first argument is a file for the process ids, the second one is the mode.
 */
final class FixtureServer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private FixtureServer() {}

    static ServerParameters parameters(Path pidFile, String mode) {
        return ServerParameters.builder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString())
                .args(
                        "-XX:TieredStopAtLevel=1",
                        "-cp",
                        System.getProperty("java.class.path"),
                        FixtureServer.class.getName(),
                        pidFile.toString(),
                        mode)
                .addEnvVar("FIXTURE_TOKEN", "test")
                .build();
    }

    public static void main(String[] args) throws Exception {
        String mode = args[1];
        List<String> pids =
                new ArrayList<>(List.of(String.valueOf(ProcessHandle.current().pid())));
        if (mode.startsWith("with-child")) {
            pids.add(String.valueOf(startChild(mode.equals("with-child-output")).pid()));
        }
        Files.writeString(Path.of(args[0]), String.join("\n", pids));
        switch (mode) {
            case "exits" -> {
                for (int i = 1; i <= 100; i++) {
                    System.err.println("line " + i + " " + "x".repeat(1_000));
                }
                System.err.println("Missing WEATHER_API_KEY");
                System.exit(3);
            }
            case "banner" -> System.out.println("Server listening on stdio");
            case "silent" -> new CountDownLatch(1).await();
            // A hook that never ends makes the process survive everything except a kill
            case "stubborn", "ends-with-input" ->
                Runtime.getRuntime().addShutdownHook(new Thread(FixtureServer::waitForever));
            default -> {}
        }
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            JsonNode request = MAPPER.readTree(line);
            if (request.has("id")) {
                handle(mode, request);
            }
        }
        if (mode.equals("stubborn")) {
            waitForever();
        }
        if (mode.equals("ends-with-input")) {
            Files.writeString(Path.of(args[0] + ".end"), "end of input");
            Runtime.getRuntime().halt(0);
        }
    }

    private static Process startChild(boolean sharesOutput) throws Exception {
        return new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        Sleeper.class.getName())
                .redirectOutput(sharesOutput ? ProcessBuilder.Redirect.INHERIT : ProcessBuilder.Redirect.PIPE)
                .start();
    }

    /** Ignores that its parent is gone. */
    static final class Sleeper {
        public static void main(String[] args) {
            waitForever();
        }
    }

    private static void waitForever() {
        while (true) {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                // Keep waiting
            }
        }
    }

    private static void handle(String mode, JsonNode request) throws Exception {
        JsonNode params = request.path("params");
        switch (request.get("method").asText()) {
            case "initialize" ->
                result(
                        request,
                        Map.of(
                                "protocolVersion",
                                params.get("protocolVersion").asText(),
                                "capabilities",
                                mode.equals("no-tools") ? Map.of() : Map.of("tools", Map.of()),
                                "serverInfo",
                                Map.of("name", "fixture", "version", "1")));
            case "tools/list" ->
                result(request, page(mode, params.path("cursor").asText("")));
            case "tools/call" -> call(request, params.get("name").asText(), params.path("arguments"));
            default -> error(request, -32601, "Method not found");
        }
    }

    private static Map<String, Object> page(String mode, String cursor) {
        if (mode.equals("endless")) {
            return Map.of("tools", List.of(tool("again", "Comes back on every page", Map.of())), "nextCursor", "same");
        }
        return switch (cursor) {
            case "" ->
                Map.of(
                        "tools",
                        List.of(
                                tool(
                                        "get_weather",
                                        "Returns the current weather of a city. Use it when a user asks about the weather.",
                                        Map.of(
                                                "city",
                                                Map.of("type", "string", "description", "The name of the city"))),
                                Map.of("name", "do_it", "inputSchema", Map.of("type", "object"))),
                        "nextCursor",
                        "2");
            case "2" -> Map.of("tools", List.of(tool("fail", "Always fails", Map.of())), "nextCursor", "3");
            // Some servers send an empty cursor with the last page
            case "3" -> Map.of("tools", List.of(tool("image", "Returns an image", Map.of())), "nextCursor", "");
            default -> throw new IllegalArgumentException(cursor);
        };
    }

    private static Map<String, Object> tool(String name, String description, Map<String, Object> properties) {
        return Map.of(
                "name",
                name,
                "description",
                description,
                "inputSchema",
                Map.of("type", "object", "properties", properties, "required", List.copyOf(properties.keySet())));
    }

    private static void call(JsonNode request, String name, JsonNode arguments) throws Exception {
        switch (name) {
            case "get_weather" ->
                content(request, text("Sunny in " + arguments.path("city").asText()));
            case "fail" -> result(request, Map.of("content", List.of(text("The database is down")), "isError", true));
            case "image" ->
                content(
                        request,
                        text("The chart:"),
                        Map.of("type", "image", "data", "AAAA", "mimeType", "image/png"),
                        Map.of("type", "audio", "data", "AAAA", "mimeType", "audio/wav"),
                        Map.of("type", "resource_link", "uri", "file:///a.pdf", "name", "a.pdf"),
                        Map.of("type", "resource", "resource", Map.of("uri", "file:///b.txt", "text", "Text of b")),
                        Map.of("type", "resource", "resource", Map.of("uri", "file:///c.bin", "blob", "AAAA")));
            case "nothing" -> content(request);
            case "structured" ->
                result(request, Map.of("content", List.of(), "structuredContent", Map.of("degrees", 21)));
            case "both" ->
                result(
                        request,
                        Map.of("content", List.of(text("21 degrees")), "structuredContent", Map.of("degrees", 21)));
            case "environment" ->
                content(
                        request,
                        text(String.join(",", new TreeSet<>(System.getenv().keySet()))));
            case "blank" -> content(request, text(" \n"), text(""));
            case "blank_structured" ->
                result(request, Map.of("content", List.of(text("")), "structuredContent", Map.of("degrees", 21)));
            case "blank_error" -> error(request, -32603, " ");
            case "stray_line" -> {
                System.out.println("DEBUG: handling the call");
                content(request, text("ok"));
            }
            case "stray_json" -> {
                System.out.println("{\"level\": \"debug\"}");
                content(request, text("ok"));
            }
            case "empty_line" -> {
                System.out.println();
                content(request, text("ok"));
            }
            case "close_output" -> System.out.close();
            case "close_errors" -> {
                System.err.close();
                content(request, text("ok"));
            }
            case "large" -> content(request, text("x".repeat(18_000_000)));
            case "too_large" -> content(request, text("x".repeat(21_000_000)));
            case "stop_reading" -> waitForever();
            case "close_input" -> {
                System.in.close();
                content(request, text("ok"));
                waitForever();
            }
            case "hang" -> {}
            case "crash_while_answering", "delayed_crash_while_answering" -> {
                System.out.print("{\"jsonrpc\": \"2.0\", ");
                System.out.flush();
                if (name.equals("delayed_crash_while_answering")) {
                    // Let the client read the incomplete line before the process exits.
                    System.out.close();
                    Thread.sleep(400);
                }
                Runtime.getRuntime().halt(9);
            }
            case "crash" -> Runtime.getRuntime().halt(9);
            case "answer_and_exit" -> {
                // Large, so that the client still reads it when the process has ended
                content(request, text("Bye".repeat(2_000_000)));
                Runtime.getRuntime().halt(0);
            }
            default -> error(request, -32602, "Unknown tool: " + name);
        }
    }

    private static Map<String, Object> text(String text) {
        return Map.of("type", "text", "text", text);
    }

    @SafeVarargs
    private static void content(JsonNode request, Map<String, Object>... parts) throws Exception {
        result(request, Map.of("content", List.of(parts)));
    }

    private static void result(JsonNode request, Map<String, Object> result) throws Exception {
        send(Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", result));
    }

    private static void error(JsonNode request, int code, String message) throws Exception {
        send(Map.of("jsonrpc", "2.0", "id", request.get("id"), "error", Map.of("code", code, "message", message)));
    }

    private static void send(Map<String, Object> message) throws Exception {
        System.out.write((MAPPER.writeValueAsString(message) + "\n").getBytes(StandardCharsets.UTF_8));
        System.out.flush();
    }
}
