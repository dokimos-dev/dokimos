package dev.dokimos.examples.dataset;

import com.sun.net.httpserver.HttpServer;
import dev.dokimos.core.Dataset;
import dev.dokimos.core.DatasetResolutionException;
import dev.dokimos.core.DatasetResolverRegistry;
import dev.dokimos.core.Example;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Objects;

/**
 * Loads a dataset over HTTP with {@link HttpDatasetResolver}, for example from a REST API.
 *
 * <p>Pass a URL to load that dataset. Without an argument, the bundled {@code datasets/qa-dataset.json}
 * is served by a local HTTP server that stands in for a remote host, so the example runs without a
 * network and needs no API key. Set {@code DATASET_API_TOKEN} when the API needs a bearer token.
 *
 * <p>Run with:
 * {@code mvn exec:java -pl dokimos-examples -Dexec.mainClass="dev.dokimos.examples.dataset.HttpDatasetExample"}
 */
public class HttpDatasetExample {

    private static final String DEMO_PATH = "/qa-dataset-v1.json";

    public static void main(String[] args) throws IOException {
        System.out.println("=== HTTP Dataset Resolver Example ===\n");

        // A custom resolver is used only after it is registered. Registered resolvers are tried first,
        // before the built-in classpath and file resolvers.
        HttpDatasetResolver.Builder resolver = HttpDatasetResolver.builder();
        String token = System.getenv("DATASET_API_TOKEN");
        if (token != null && !token.isBlank()) {
            resolver.header("Authorization", "Bearer " + token);
        }
        DatasetResolverRegistry.getInstance().register(resolver.build());

        try {
            if (args.length > 0) {
                print(Dataset.load(args[0]));
                return;
            }
            try (DemoServer demo = startDemoServer()) {
                System.out.println("No URL given, loading the bundled dataset from " + demo.url() + "\n");
                print(Dataset.load(demo.url()));
            }
        } catch (DatasetResolutionException e) {
            System.err.println("Could not load the dataset: " + e.getMessage());
            System.exit(1);
        }
    }

    private static void print(Dataset dataset) {
        System.out.println("Dataset: " + dataset.name() + " (" + dataset.size() + " examples)");
        for (Example example : dataset) {
            System.out.println("  " + example.input() + " -> " + example.expectedOutput());
        }
    }

    /**
     * Starts a local HTTP server that serves the bundled {@code datasets/qa-dataset.json} at a
     * {@code .json} URL.
     *
     * @return the running server
     * @throws IOException if the server cannot start or the dataset is missing
     */
    static DemoServer startDemoServer() throws IOException {
        byte[] body;
        try (InputStream in = Objects.requireNonNull(
                HttpDatasetExample.class.getResourceAsStream("/datasets/qa-dataset.json"),
                "datasets/qa-dataset.json is missing from the classpath")) {
            body = in.readAllBytes();
        }
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(DEMO_PATH, exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return new DemoServer(server);
    }

    /** A running local HTTP server. Close it to stop it. */
    static final class DemoServer implements AutoCloseable {
        private final HttpServer server;

        private DemoServer(HttpServer server) {
            this.server = server;
        }

        /** The URL of the dataset on this server. */
        String url() {
            return "http://localhost:" + server.getAddress().getPort() + DEMO_PATH;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
