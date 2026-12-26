package dev.dokimos.langfuse;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

/** Sends JSON to Langfuse and repeats a request that failed for a temporary reason. */
final class LangfuseClient {

    private static final int MAX_ATTEMPTS = 4;
    private static final long MAX_WAIT_MS = 60_000;
    private static final int MAX_LOGGED_BODY = 300;

    private final String baseUrl;
    private final String secretKey;
    private final String authorization;
    private final Duration requestTimeout;
    private final long firstWaitMs;
    private final HttpClient http;

    // While Langfuse is down, one attempt per request is enough. Otherwise each batch waits for all retries.
    private boolean down;

    LangfuseClient(String baseUrl, String publicKey, String secretKey, Duration requestTimeout, Duration firstWait) {
        this.baseUrl = baseUrl;
        this.secretKey = secretKey;
        this.authorization = "Basic "
                + Base64.getEncoder().encodeToString((publicKey + ":" + secretKey).getBytes(StandardCharsets.UTF_8));
        this.requestTimeout = requestTimeout;
        this.firstWaitMs = firstWait.toMillis();
        this.http = HttpClient.newBuilder()
                // Langfuse closes the connection when a client offers to upgrade http:// to HTTP/2.
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(requestTimeout)
                // A redirect could send the results to another host.
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * The final answer to a request.
     *
     * @param status the HTTP status, or 0 if there was no answer
     * @param body the response body, or what went wrong if there was no answer
     */
    record Response(int status, String body) {
        boolean accepted() {
            return status >= 200 && status < 300;
        }
    }

    /** Only called by the worker thread of the reporter. */
    Response post(String path, String json) throws InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(requestTimeout)
                .header("Authorization", authorization)
                .header("Content-Type", "application/json")
                // Without this header, Langfuse can take ten minutes to show the results.
                .header("x-langfuse-ingestion-version", "4")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        int attempts = down ? 1 : MAX_ATTEMPTS;
        long waitMs = firstWaitMs;
        Response response = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            long retryAfterMs = 0;
            try {
                HttpResponse<String> answer = http.send(request, HttpResponse.BodyHandlers.ofString());
                response = new Response(answer.statusCode(), answer.body());
                if (!isTemporary(answer.statusCode())) {
                    down = false;
                    return response;
                }
                retryAfterMs = retryAfterMs(answer);
            } catch (IOException e) {
                response = new Response(0, e.toString());
            }
            if (attempt < attempts) {
                Thread.sleep(Math.min(MAX_WAIT_MS, Math.max(waitMs, retryAfterMs)));
                waitMs *= 2;
            }
        }
        down = true;
        return response;
    }

    /** Describes a failed request for the log, without the keys. */
    String describe(Response response) {
        String body = response.body() != null ? response.body() : "";
        body = body.replace(authorization, "***").replace(secretKey, "***");
        if (body.length() > MAX_LOGGED_BODY) {
            body = body.substring(0, MAX_LOGGED_BODY) + "...";
        }
        int status = response.status();
        if (status == 0) {
            return "no answer from " + baseUrl + " (" + body + ")";
        }
        String hint = "";
        if (status == 401 || status == 403) {
            hint = " Check the keys, and that they belong to a project at " + baseUrl + ".";
        } else if (status >= 300 && status < 400) {
            hint = " " + baseUrl + " redirects to another address. Use that one as the base URL.";
        } else if (status == 404) {
            hint = " Check that " + baseUrl + " is the address of Langfuse.";
        }
        return "HTTP " + status + "." + hint + (body.isBlank() ? "" : " " + body);
    }

    private static boolean isTemporary(int status) {
        return status == 408 || status == 429 || status >= 500;
    }

    private static long retryAfterMs(HttpResponse<?> response) {
        try {
            return response.headers()
                    .firstValue("Retry-After")
                    .map(String::trim)
                    .map(Long::parseLong)
                    .map(seconds -> Math.min(MAX_WAIT_MS / 1000, Math.max(0, seconds)) * 1000)
                    .orElse(0L);
        } catch (NumberFormatException e) {
            // Also allowed as a date, but Langfuse sends seconds.
            return 0;
        }
    }
}
