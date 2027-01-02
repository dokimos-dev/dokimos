package dev.dokimos.examples.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.dokimos.core.Dataset;
import dev.dokimos.core.DatasetResolutionException;
import dev.dokimos.core.DatasetResolverRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Runs the resolver against a local HTTP server, so it needs no network. */
class HttpDatasetResolverTest {

    private static final String JSON_BODY = """
            {
              "name": "capital-cities",
              "examples": [
                {"inputs": {"input": "Capital of France?"}, "expectedOutputs": {"output": "Paris"}},
                {"inputs": {"input": "Capital of Japan?"}, "expectedOutputs": {"output": "Tokyo"}}
              ]
            }
            """;
    private static final String JSONL_BODY = """
            {"inputs": {"input": "Capital of France?"}, "expectedOutputs": {"output": "Paris"}}
            {"inputs": {"input": "Capital of Japan?"}, "expectedOutputs": {"output": "Tokyo"}}
            """;
    private static final String CSV_BODY = """
            input,expectedOutput
            Capital of France?,Paris
            Capital of Japan?,Tokyo
            """;

    /** What the server answers for a path. */
    private record Reply(int status, String contentType, String body) {}

    /** A request the server received. */
    private record Request(String method, String path, String authorization) {}

    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://localhost:" + server.getAddress().getPort();

        serve("/datasets/capitals.json", 200, "application/json", JSON_BODY);
        serve("/datasets/capitals.jsonl", 200, "application/x-ndjson", JSONL_BODY);
        serve("/datasets/capitals.csv", 200, "text/csv; charset=utf-8", CSV_BODY);
        serve("/api/datasets/capitals", 200, "application/json; charset=utf-8", JSON_BODY);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void supportsOnlyHttpAndHttpsUrls() {
        HttpDatasetResolver resolver = newResolver();

        assertThat(resolver.supports("http://example.com/qa.json")).isTrue();
        assertThat(resolver.supports("https://api.example.com/qa")).isTrue();
        assertThat(resolver.supports("HTTPS://example.com/qa.json")).isTrue();
        assertThat(resolver.supports("file:qa.json")).isFalse();
        assertThat(resolver.supports("classpath:datasets/qa.json")).isFalse();
        assertThat(resolver.supports("dataset://qa@1")).isFalse();
        assertThat(resolver.supports("path/to/qa.json")).isFalse();
        assertThat(resolver.supports(null)).isFalse();

        // The scheme is case-insensitive, so an upper-case URL resolves as well.
        String upperCase = "HTTP://" + baseUrl.substring("http://".length()) + "/datasets/capitals.json";
        assertThat(newResolver().resolve(upperCase).size()).isEqualTo(2);
    }

    @Test
    void resolvesJsonFromTheUrlExtension() {
        Dataset dataset = newResolver().resolve(baseUrl + "/datasets/capitals.json");

        // A JSON dataset names itself.
        assertThat(dataset.name()).isEqualTo("capital-cities");
        assertThat(dataset.size()).isEqualTo(2);
        assertThat(dataset.get(0).input()).isEqualTo("Capital of France?");
        assertThat(dataset.get(0).expectedOutput()).isEqualTo("Paris");
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).method()).isEqualTo("GET");
        assertThat(requests.get(0).path()).isEqualTo("/datasets/capitals.json");
    }

    @Test
    void resolvesJsonlAndCsvFromTheUrlExtension() {
        // A query string is not part of the extension.
        Dataset jsonl = newResolver().resolve(baseUrl + "/datasets/capitals.jsonl?download=true");
        Dataset csv = newResolver().resolve(baseUrl + "/datasets/capitals.csv");

        // These formats carry no name, so it comes from the file name.
        assertThat(jsonl.name()).isEqualTo("capitals");
        assertThat(jsonl.get(1).expectedOutput()).isEqualTo("Tokyo");
        assertThat(csv.name()).isEqualTo("capitals");
        assertThat(csv.size()).isEqualTo(2);
        assertThat(csv.get(0).input()).isEqualTo("Capital of France?");
        assertThat(csv.get(0).expectedOutput()).isEqualTo("Paris");
    }

    @Test
    void resolvesAUrlWithoutAnExtensionFromTheContentType() {
        // REST APIs rarely end their URLs in .json.
        Dataset dataset = newResolver().resolve(baseUrl + "/api/datasets/capitals");

        assertThat(dataset.name()).isEqualTo("capital-cities");
        assertThat(dataset.size()).isEqualTo(2);
    }

    @Test
    void sendsTheConfiguredHeaders() {
        HttpDatasetResolver resolver = HttpDatasetResolver.builder()
                .header("Authorization", "Bearer secret-token")
                .build();

        resolver.resolve(baseUrl + "/datasets/capitals.json");

        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).authorization()).isEqualTo("Bearer secret-token");
    }

    @Test
    void rejectsAStatusOutside2xx() {
        // Nothing is served here, so the server answers 404.
        assertUnresolvable(baseUrl + "/api/datasets/missing", "Server returned 404");

        serve("/datasets/capitals.json", 503, "application/json", "{\"error\":\"maintenance\"}");
        assertUnresolvable(baseUrl + "/datasets/capitals.json", "Server returned 503");
    }

    @Test
    void reportsAnUnreachableServer() {
        server.stop(0);
        server = null;

        assertThatThrownBy(() -> newResolver().resolve(baseUrl + "/datasets/capitals.json"))
                .isInstanceOf(DatasetResolutionException.class)
                .hasMessageContaining("Failed to fetch")
                .hasCauseInstanceOf(IOException.class);
    }

    @Test
    void timesOutWhenTheServerDoesNotAnswer() {
        serve("/slow", 200, "application/json", JSON_BODY);
        HttpDatasetResolver resolver = HttpDatasetResolver.builder()
                .requestTimeout(Duration.ofMillis(100))
                .build();

        assertThatThrownBy(() -> resolver.resolve(baseUrl + "/slow"))
                .isInstanceOf(DatasetResolutionException.class)
                .hasMessageContaining("Failed to fetch")
                .hasCauseInstanceOf(HttpTimeoutException.class);
    }

    @Test
    void rejectsABodyThatIsNotADataset() {
        serve("/datasets/no-examples.json", 200, "application/json", "{\"name\": \"no examples\"}");
        assertUnresolvable(baseUrl + "/datasets/no-examples.json", "not a valid JSON dataset");

        serve("/datasets/wrong-columns.csv", 200, "text/csv", "question,answer\ncapital,country\n");
        assertUnresolvable(baseUrl + "/datasets/wrong-columns.csv", "not a valid CSV dataset");
    }

    @Test
    void rejectsAResponseWhoseFormatItCannotTell() {
        serve("/api/datasets/plain", 200, "text/plain; charset=utf-8", JSON_BODY);

        assertUnresolvable(baseUrl + "/api/datasets/plain", "Cannot tell the format");
    }

    @Test
    void rejectsAMalformedUrl() {
        assertUnresolvable("https://exa mple.com/qa.json", "Malformed dataset URL");
    }

    @Test
    void theRegistryTriesItBeforeTheBuiltInResolvers() {
        String url = baseUrl + "/datasets/capitals.json";
        // Unregistered, the URL reaches the built-in file resolver, which treats it as a path.
        assertThatThrownBy(() -> new DatasetResolverRegistry().resolve(url))
                .isInstanceOfAny(IllegalArgumentException.class, DatasetResolutionException.class);

        // register() puts a resolver first.
        DatasetResolverRegistry registry = new DatasetResolverRegistry();
        registry.register(newResolver());

        assertThat(registry.resolve(url).size()).isEqualTo(2);
    }

    // helpers

    private HttpDatasetResolver newResolver() {
        return HttpDatasetResolver.builder().build();
    }

    private void assertUnresolvable(String url, String messagePart) {
        assertThatThrownBy(() -> newResolver().resolve(url))
                .isInstanceOf(DatasetResolutionException.class)
                .hasMessageContaining(messagePart);
    }

    private void serve(String path, int status, String contentType, String body) {
        replies.put(path, new Reply(status, contentType, body));
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        requests.add(new Request(
                exchange.getRequestMethod(), path, exchange.getRequestHeaders().getFirst("Authorization")));
        if (path.equals("/slow")) {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        Reply reply = replies.get(path);
        byte[] payload = (reply != null ? reply.body() : "{\"error\":\"not found\"}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", reply != null ? reply.contentType() : "application/json");
        exchange.sendResponseHeaders(reply != null ? reply.status() : 404, payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }
}
