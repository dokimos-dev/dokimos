package dev.dokimos.langfuse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** Records the requests, and answers like Langfuse unless a test sets another answer. */
final class FakeLangfuse implements AutoCloseable {

    static final String TRACES = "/api/public/otel/v1/traces";
    static final String SCORES = "/api/public/scores";

    record Request(String path, Map<String, List<String>> headers, String body) {
        JsonNode json() {
            try {
                return new ObjectMapper().readTree(body);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    record Answer(int status, String body, Map<String, String> headers, long delayMs) {
        Answer(int status, String body) {
            this(status, body, Map.of(), 0);
        }
    }

    final List<Request> requests = new CopyOnWriteArrayList<>();
    volatile Function<Request, Answer> answers = FakeLangfuse::accept;
    private final HttpServer server;
    private final ExecutorService threads = Executors.newCachedThreadPool();

    FakeLangfuse() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", this::handle);
        server.setExecutor(threads);
        server.start();
    }

    static Answer accept(Request request) {
        return request.path().equals(SCORES)
                ? new Answer(202, "{\"message\":\"Accepted\"}")
                : new Answer(200, "{\"id\":\"1\"}");
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    List<Request> requests(String path) {
        return requests.stream().filter(request -> request.path().equals(path)).toList();
    }

    /** The spans of all requests to the trace endpoint, in the order they arrived. */
    List<JsonNode> spans() {
        List<JsonNode> spans = new ArrayList<>();
        requests(TRACES)
                .forEach(request ->
                        request.json().at("/resourceSpans/0/scopeSpans/0/spans").forEach(spans::add));
        return spans;
    }

    List<JsonNode> scores() {
        List<JsonNode> scores = new ArrayList<>();
        requests(SCORES).forEach(request -> {
            JsonNode body = request.json();
            if (body.isArray()) {
                body.forEach(scores::add);
            } else {
                scores.add(body);
            }
        });
        return scores;
    }

    static String attribute(JsonNode span, String key) {
        for (JsonNode attribute : span.path("attributes")) {
            if (attribute.path("key").asText().equals(key)) {
                return attribute.at("/value/stringValue").asText();
            }
        }
        return null;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Request request = new Request(exchange.getRequestURI().getPath(), exchange.getRequestHeaders(), body);
            requests.add(request);
            Answer answer = answers.apply(request);
            if (answer.delayMs() > 0) {
                Thread.sleep(answer.delayMs());
            }
            answer.headers().forEach(exchange.getResponseHeaders()::set);
            byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(answer.status(), bytes.length == 0 ? -1 : bytes.length);
            if (answer.headers().containsKey("X-Stall")) {
                // The headers are complete, but the last byte never comes.
                exchange.getResponseBody().write(bytes, 0, bytes.length - 1);
                exchange.getResponseBody().flush();
                Thread.sleep(60_000);
            }
            exchange.getResponseBody().write(bytes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        threads.shutdownNow();
    }
}
