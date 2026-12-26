package dev.dokimos.langfuse;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Sends JSON to Langfuse and repeats a request that failed for a temporary reason. */
class LangfuseClient {

    private static final int MAX_ATTEMPTS = 6;
    private static final long MAX_WAIT_MS = 60_000;
    private static final int MAX_LOGGED_BODY = 300;

    private final String baseUrl;
    private final String secretKey;
    private final String token;
    private final Duration requestTimeout;
    private final Duration retryBudget;
    private final long firstWaitMs;
    private final HttpClient http;

    // While Langfuse is down, one attempt per request is enough. Otherwise each batch waits for all retries.
    private boolean down;

    LangfuseClient(
            String baseUrl,
            String publicKey,
            String secretKey,
            Duration requestTimeout,
            Duration retryBudget,
            Duration firstWait) {
        this.baseUrl = baseUrl;
        this.secretKey = secretKey;
        this.token = Base64.getEncoder().encodeToString((publicKey + ":" + secretKey).getBytes(StandardCharsets.UTF_8));
        this.requestTimeout = requestTimeout;
        this.retryBudget = retryBudget;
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
                .header("Authorization", "Basic " + token)
                .header("Content-Type", "application/json")
                // Without this header, Langfuse can take ten minutes to show the results.
                .header("x-langfuse-ingestion-version", "4")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        long deadline = System.nanoTime() + retryBudget.toNanos();
        long waitMs = firstWaitMs;
        for (int attempt = 1; ; attempt++) {
            Answer answer = send(request);
            if (!answer.temporary) {
                down = false;
                return answer.response;
            }
            boolean late = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs) > deadline;
            // Langfuse knows best how long to wait, so a Retry-After counts more than the budget.
            boolean stop = answer.retryAfterMs == 0 && (down || late);
            if (stop || attempt == MAX_ATTEMPTS) {
                down = true;
                return answer.response;
            }
            Thread.sleep(Math.max(waitMs, answer.retryAfterMs));
            waitMs *= 2;
        }
    }

    private Answer send(HttpRequest request) throws InterruptedException {
        // The timeout of the request ends with the headers, so a body that never ends needs this one.
        CompletableFuture<HttpResponse<String>> exchange =
                http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            HttpResponse<String> response = exchange.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
            int status = response.statusCode();
            boolean temporary = status == 408 || status == 429 || status >= 500;
            long retryAfterMs = temporary
                    ? retryAfterMs(response.headers().firstValue("Retry-After").orElse(""))
                    : 0;
            return new Answer(new Response(status, response.body()), temporary, retryAfterMs);
        } catch (TimeoutException e) {
            return new Answer(
                    new Response(0, "no complete answer within " + requestTimeout.toMillis() + " ms"), true, 0);
        } catch (ExecutionException e) {
            return new Answer(new Response(0, String.valueOf(e.getCause())), true, 0);
        } finally {
            exchange.cancel(true);
        }
    }

    private record Answer(Response response, boolean temporary, long retryAfterMs) {}

    /** Removes the keys from a text of the server, and shortens it for the log. */
    String clean(String text) {
        if (text == null) {
            return "";
        }
        String clean = text.replace(token, "***").replace(secretKey, "***");
        return clean.length() > MAX_LOGGED_BODY ? clean.substring(0, MAX_LOGGED_BODY) + "..." : clean;
    }

    /** Describes a failed request for the log, without the keys. */
    String describe(Response response) {
        String body = clean(response.body());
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

    /** Langfuse sends seconds. The header can also be a date, which counts as no value here. */
    static long retryAfterMs(String header) {
        try {
            return Math.min(MAX_WAIT_MS / 1000, Math.max(0, Long.parseLong(header.trim()))) * 1000;
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
