package dev.dokimos.examples.dataset;

import dev.dokimos.core.Dataset;
import dev.dokimos.core.DatasetResolutionException;
import dev.dokimos.core.DatasetResolver;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Example {@link DatasetResolver} that loads a dataset from an {@code http://} or {@code https://} URL,
 * such as a file on a CDN or the response of a REST API.
 *
 * <p>The format is picked from the URL extension: {@code .json}, {@code .jsonl}, or {@code .csv}. A URL
 * without an extension, which is common for REST APIs, falls back to the {@code Content-Type} header:
 * {@code application/json} for JSON and {@code text/csv} for CSV.
 *
 * <p>Every failure ends in a {@link DatasetResolutionException}: a status outside 2xx, a network problem
 * such as a timeout or an unknown host, or a body that is not a valid dataset.
 *
 * <p>Register it before the first resolve. Registration puts a resolver first, and the built-in file
 * resolver would otherwise claim the URL:
 *
 * <pre>{@code
 * DatasetResolverRegistry.getInstance().register(HttpDatasetResolver.builder()
 *     .header("Authorization", "Bearer " + token)
 *     .build());
 * Dataset dataset = Dataset.load("https://api.example.com/qa-dataset-v1.json");
 * }</pre>
 */
public final class HttpDatasetResolver implements DatasetResolver {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final Map<String, String> headers;

    private HttpDatasetResolver(Builder builder) {
        this.requestTimeout = builder.requestTimeout;
        this.headers = Map.copyOf(builder.headers);
        this.httpClient = builder.httpClient != null
                ? builder.httpClient
                : HttpClient.newBuilder()
                        .connectTimeout(CONNECT_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build();
    }

    /**
     * Creates a builder with a client that connects within 10 seconds and follows redirects, a request
     * timeout of 30 seconds, and no extra headers.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * {@inheritDoc}
     *
     * @param uri the dataset URI
     * @return {@code true} for every {@code http://} and {@code https://} URL, including a malformed one,
     *         which {@link #resolve(String)} then rejects with a precise message
     */
    @Override
    public boolean supports(String uri) {
        return uri != null
                && (uri.regionMatches(true, 0, "http://", 0, 7) || uri.regionMatches(true, 0, "https://", 0, 8));
    }

    /**
     * Downloads the dataset with a GET request.
     *
     * @param uri the dataset URL
     * @return the downloaded dataset
     * @throws DatasetResolutionException if the URL is malformed, the server answers with a status
     *                                    outside 2xx, the request fails, or the body is not a dataset
     */
    @Override
    public Dataset resolve(String uri) {
        URI url;
        try {
            url = URI.create(uri);
        } catch (IllegalArgumentException e) {
            throw new DatasetResolutionException("Malformed dataset URL: " + uri, e);
        }

        HttpRequest.Builder request =
                HttpRequest.newBuilder().uri(url).timeout(requestTimeout).GET();
        for (Map.Entry<String, String> header : headers.entrySet()) {
            request.header(header.getKey(), header.getValue());
        }

        HttpResponse<String> response = send(request.build(), uri);
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw new DatasetResolutionException("Server returned " + status + " for " + uri);
        }

        Format format = Format.fromUrl(uri);
        if (format == null) {
            format = Format.fromContentType(
                    response.headers().firstValue("Content-Type").orElse(""));
        }
        if (format == null) {
            throw new DatasetResolutionException("Cannot tell the format of the dataset at " + uri
                    + ": use a URL ending in .json, .jsonl, or .csv, or answer with a Content-Type of"
                    + " application/json or text/csv");
        }
        return format.parse(response.body(), nameFromUrl(url), uri);
    }

    private HttpResponse<String> send(HttpRequest request, String uri) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new DatasetResolutionException("Failed to fetch " + uri + ": " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DatasetResolutionException("Interrupted while fetching " + uri, e);
        }
    }

    /** The file name without its extension, such as {@code capitals} for {@code /data/capitals.csv}. */
    private static String nameFromUrl(URI url) {
        String path = url.getPath();
        String file = path.substring(path.lastIndexOf('/') + 1);
        if (file.isBlank()) {
            return "dataset";
        }
        int dot = file.lastIndexOf('.');
        return dot > 0 ? file.substring(0, dot) : file;
    }

    /** The dataset formats this resolver reads, and how it tells them apart. */
    enum Format {
        JSON,
        JSONL,
        CSV;

        /** The format from the extension of the URL path, or {@code null} when there is none. */
        static Format fromUrl(String url) {
            String path = url.toLowerCase(Locale.ROOT);
            int query = path.indexOf('?');
            if (query >= 0) {
                path = path.substring(0, query);
            }
            if (path.endsWith(".json")) {
                return JSON;
            }
            if (path.endsWith(".jsonl")) {
                return JSONL;
            }
            if (path.endsWith(".csv")) {
                return CSV;
            }
            return null;
        }

        /** The format from a {@code Content-Type} header, or {@code null} when it names none of them. */
        static Format fromContentType(String contentType) {
            String mediaType = contentType.toLowerCase(Locale.ROOT);
            int parameters = mediaType.indexOf(';');
            if (parameters >= 0) {
                mediaType = mediaType.substring(0, parameters);
            }
            mediaType = mediaType.trim();
            if (mediaType.equals("application/json") || mediaType.endsWith("+json")) {
                return JSON;
            }
            if (mediaType.equals("text/csv") || mediaType.equals("application/csv")) {
                return CSV;
            }
            return null;
        }

        Dataset parse(String body, String name, String uri) {
            try {
                return switch (this) {
                    case JSON -> Dataset.fromJson(body);
                    case JSONL -> Dataset.fromJsonl(body, name);
                    case CSV -> Dataset.fromCsv(body, name);
                };
            } catch (RuntimeException e) {
                // The Dataset parsers report a bad body as UncheckedIOException, IllegalArgumentException,
                // or ClassCastException, depending on what is wrong with it.
                throw new DatasetResolutionException(
                        "The response from " + uri + " is not a valid " + this + " dataset: " + e.getMessage(), e);
            }
        }
    }

    /** Builder for {@link HttpDatasetResolver}. */
    public static final class Builder {
        private HttpClient httpClient;
        private Duration requestTimeout = REQUEST_TIMEOUT;
        private final Map<String, String> headers = new LinkedHashMap<>();

        private Builder() {}

        /**
         * Sets the HTTP client to send the requests with, for example one with a proxy or an
         * authenticator. The default client connects within 10 seconds and follows redirects.
         *
         * @param httpClient the HTTP client
         * @return this builder
         */
        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = httpClient;
            return this;
        }

        /**
         * Sets how long to wait for the response. The default is 30 seconds.
         *
         * @param requestTimeout the request timeout
         * @return this builder
         */
        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
            return this;
        }

        /**
         * Adds a header to every request, such as {@code Authorization: Bearer <token>} for an API
         * that needs one.
         *
         * @param name the header name
         * @param value the header value
         * @return this builder
         */
        public Builder header(String name, String value) {
            headers.put(name, value);
            return this;
        }

        /**
         * Builds the resolver.
         *
         * @return a new resolver
         */
        public HttpDatasetResolver build() {
            return new HttpDatasetResolver(this);
        }
    }
}
