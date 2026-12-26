package dev.dokimos.langfuse;

import com.fasterxml.jackson.databind.JsonNode;
import dev.dokimos.core.Experimental;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.Reporter;
import dev.dokimos.core.RunHandle;
import dev.dokimos.core.RunStatus;
import dev.dokimos.langfuse.LangfuseClient.Response;
import dev.dokimos.langfuse.LangfusePayloads.ItemPayload;
import dev.dokimos.langfuse.LangfusePayloads.RunInfo;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToIntFunction;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A {@link Reporter} that shows experiments, their items and their scores in Langfuse.
 * <p>
 * Each run becomes one Langfuse experiment, and each item one trace. A background thread sends the results in
 * batches and repeats a request that failed for a temporary reason. If Langfuse cannot be reached, the
 * reporter logs a warning and the evaluation continues.
 * <p>
 * The inputs, outputs, expected outputs, metadata and reasons of the evaluators are sent to Langfuse. Use
 * {@link Builder#includeContent(boolean)} to leave them out, or {@link Builder#redact(UnaryOperator)} to
 * change them first.
 */
@Experimental
public class LangfuseReporter implements Reporter {

    private static final Logger LOGGER = LoggerFactory.getLogger(LangfuseReporter.class);

    private static final String TRACES_PATH = "/api/public/otel/v1/traces";
    private static final String SCORES_PATH = "/api/public/scores";
    private static final String DEFAULT_CLOUD_URL = "https://cloud.langfuse.com";

    private static final int MAX_BATCH_ITEMS = 50;
    // Langfuse accepts at most 4.5 MiB of scores per request.
    private static final int MAX_REQUEST_CHARS = 3_000_000;
    private static final long BATCH_WAIT_MS = 200;
    private static final long STOP_WAIT_MS = 2_000;

    private final LangfuseClient client;
    private final String datasetId;
    private final String environment;
    private final boolean includeContent;
    private final UnaryOperator<ItemResult> redact;
    private final long flushTimeoutMs;

    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final BlockingQueue<Entry> queue;
    private final Object pendingLock = new Object();
    private final AtomicInteger failedItems = new AtomicInteger();
    private final Thread worker;
    // Guarded by pendingLock.
    private int pending;
    private volatile boolean queueStuck;
    private volatile boolean closed;
    // Only used by the worker. Older versions of Langfuse accept only one score per request.
    private boolean scoreLists = true;

    private LangfuseReporter(Builder builder) {
        this.client = new LangfuseClient(
                builder.baseUrl, builder.publicKey, builder.secretKey, builder.requestTimeout, builder.firstRetryWait);
        this.datasetId = builder.datasetId;
        this.environment = builder.environment;
        this.includeContent = builder.includeContent;
        this.redact = builder.redact;
        this.flushTimeoutMs = builder.flushTimeout.toMillis();
        this.queue = new LinkedBlockingQueue<>(builder.queueCapacity);
        this.worker = new Thread(this::work, "dokimos-langfuse-reporter");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    /**
     * Creates a new builder.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Creates a reporter from the environment variables that the Langfuse SDKs use:
     * {@code LANGFUSE_PUBLIC_KEY} and {@code LANGFUSE_SECRET_KEY} are required.
     * {@code LANGFUSE_BASE_URL} is the address of Langfuse, by default the EU region of Langfuse Cloud, and
     * {@code LANGFUSE_TRACING_ENVIRONMENT} is the environment.
     *
     * @return a new reporter
     * @throws IllegalStateException if a key is missing or a value is not valid
     */
    public static LangfuseReporter fromEnvironment() {
        return fromEnvironment(System::getenv);
    }

    static LangfuseReporter fromEnvironment(UnaryOperator<String> variables) {
        for (String key : List.of("LANGFUSE_PUBLIC_KEY", "LANGFUSE_SECRET_KEY")) {
            if (isBlank(variables.apply(key))) {
                throw new IllegalStateException("The environment variable " + key + " is not set");
            }
        }
        String baseUrl = variables.apply("LANGFUSE_BASE_URL");
        if (isBlank(baseUrl)) {
            // The old name, which the Langfuse SDKs still accept.
            baseUrl = variables.apply("LANGFUSE_HOST");
        }
        Builder builder = builder()
                .baseUrl(isBlank(baseUrl) ? DEFAULT_CLOUD_URL : baseUrl)
                .publicKey(variables.apply("LANGFUSE_PUBLIC_KEY"))
                .secretKey(variables.apply("LANGFUSE_SECRET_KEY"));
        String environment = variables.apply("LANGFUSE_TRACING_ENVIRONMENT");
        if (!isBlank(environment)) {
            builder.environment(environment.strip());
        }
        return builder.build();
    }

    /**
     * Starts a new Langfuse experiment. Its name is the experiment name followed by the current time, because
     * each run is an experiment of its own in Langfuse.
     *
     * @param experimentName the name of the experiment
     * @param metadata the metadata of the experiment, which Langfuse shows next to the results
     * @return a handle that holds the id of the Langfuse experiment
     */
    @Override
    public RunHandle startRun(String experimentName, Map<String, Object> metadata) {
        String id = LangfusePayloads.randomId(32);
        String name = experimentName + " - " + Instant.now().truncatedTo(ChronoUnit.MILLIS);
        String metadataJson = null;
        if (metadata != null && !metadata.isEmpty()) {
            try {
                metadataJson = LangfusePayloads.json(metadata);
            } catch (RuntimeException e) {
                LOGGER.warn("Could not convert the metadata of experiment '{}' for Langfuse: {}", name, e.toString());
            }
        }
        runs.put(id, new Run(new RunInfo(id, name, metadataJson, datasetId, environment)));
        return new RunHandle(id);
    }

    @Override
    public void reportItem(RunHandle handle, ItemResult result) {
        Run run = runs.get(handle.runId());
        if (run == null || closed) {
            LOGGER.warn("Did not send an item to Langfuse, because the {} is closed", run == null ? "run" : "reporter");
            failedItems.incrementAndGet();
            return;
        }
        run.items.incrementAndGet();
        ItemPayload payload;
        try {
            payload = toPayload(run, result);
        } catch (RuntimeException e) {
            // The message can hold the content that should not be sent or logged.
            LOGGER.warn(
                    "Could not prepare an item for Langfuse: {}", e.getClass().getName());
            LOGGER.debug("Could not prepare an item for Langfuse", e);
            run.failed(1);
            return;
        }
        enqueue(new Entry(run, payload, null));
    }

    private ItemPayload toPayload(Run run, ItemResult original) {
        Instant end = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        ItemResult result = original;
        if (redact != null) {
            result = redact.apply(original);
            if (result == null) {
                throw new IllegalStateException("The redact function returned null");
            }
        }
        // From the original inputs, so that a redacted input does not give all items the same id.
        String id = result.example().datasetItemId();
        if (isBlank(id)) {
            id = LangfusePayloads.itemId(original.example());
        }
        // Langfuse expects one trace per item id in an experiment, but a dataset can hold an example twice.
        int occurrence = run.itemIds.merge(id, 1, Integer::sum);
        String itemId = occurrence == 1 ? id : id + "-" + occurrence;
        return LangfusePayloads.item(run.info, itemId, result, includeContent, end);
    }

    @Override
    public void completeRun(RunHandle handle, RunStatus status) {
        Run run = runs.remove(handle.runId());
        if (run != null && !closed) {
            enqueue(new Entry(run, null, status));
        }
    }

    /**
     * Waits until all results are sent, but at most for the {@linkplain Builder#flushTimeout(Duration) flush
     * timeout}. The background thread keeps trying after that.
     */
    @Override
    public void flush() {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(flushTimeoutMs);
        synchronized (pendingLock) {
            while (pending > 0) {
                long leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (leftMs <= 0) {
                    LOGGER.warn("Langfuse did not accept all results within {} ms", flushTimeoutMs);
                    return;
                }
                try {
                    pendingLock.wait(leftMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * Waits like {@link #flush()}, then stops the background thread. Results that are not sent by then are lost.
     */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        flush();
        closed = true;
        worker.interrupt();
        try {
            worker.join(STOP_WAIT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        dropQueue();
    }

    /**
     * Returns how many items did not reach Langfuse completely, so that a build can check it.
     *
     * @return the number of items that Langfuse did not accept, or of which it did not accept all scores
     */
    public int getFailedItemCount() {
        return failedItems.get();
    }

    private void enqueue(Entry entry) {
        synchronized (pendingLock) {
            pending++;
        }
        boolean added = false;
        try {
            // Wait once for space. If there is none, Langfuse is down, and waiting again would delay every item.
            added = queue.offer(entry) || (!queueStuck && queue.offer(entry, flushTimeoutMs, TimeUnit.MILLISECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!added) {
            if (!queueStuck) {
                LOGGER.warn("Too many items wait for Langfuse. New ones are not sent until there is space");
            }
            entry.fail();
            done(1);
        } else if (closed && !worker.isAlive()) {
            dropQueue();
        }
        queueStuck = !added;
    }

    private void done(int count) {
        synchronized (pendingLock) {
            pending -= count;
            pendingLock.notifyAll();
        }
    }

    private void dropQueue() {
        List<Entry> left = new ArrayList<>();
        queue.drainTo(left);
        drop(left);
        done(left.size());
    }

    private void drop(List<Entry> entries) {
        int before = failedItems.get();
        entries.forEach(Entry::fail);
        int dropped = failedItems.get() - before;
        if (dropped > 0) {
            LOGGER.warn("{} items were not sent to Langfuse, because the reporter was closed", dropped);
        }
    }

    private void work() {
        while (!closed) {
            List<Entry> batch = new ArrayList<>();
            try {
                collect(batch);
                send(batch);
            } catch (InterruptedException e) {
                // Only close() interrupts this thread.
                drop(batch);
            } catch (RuntimeException e) {
                LOGGER.warn("Could not send results to Langfuse", e);
                batch.forEach(Entry::fail);
            } finally {
                done(batch.size());
            }
        }
    }

    private void collect(List<Entry> batch) throws InterruptedException {
        batch.add(queue.take());
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BATCH_WAIT_MS);
        while (batch.size() < MAX_BATCH_ITEMS) {
            // The end of a run is worth sending at once, because the experiment waits for it.
            if (batch.get(batch.size() - 1).status != null && queue.isEmpty()) {
                return;
            }
            Entry next = queue.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (next == null) {
                return;
            }
            batch.add(next);
        }
    }

    private void send(List<Entry> batch) throws InterruptedException {
        List<Entry> items =
                batch.stream().filter(entry -> entry.payload != null).toList();
        for (List<Entry> part : split(items, entry -> entry.payload.span().length())) {
            sendSpans(part);
        }
        List<Score> scores = new ArrayList<>();
        for (Entry entry : items) {
            // A score without its trace would not be visible anywhere.
            if (!entry.failed) {
                entry.payload.scores().forEach(json -> scores.add(new Score(entry, json)));
            }
        }
        for (List<Score> part : split(scores, score -> score.json.length())) {
            sendScores(part);
        }
        for (Entry entry : batch) {
            if (entry.status != null) {
                finish(entry);
            }
        }
    }

    private void sendSpans(List<Entry> entries) throws InterruptedException {
        Response response = client.post(
                TRACES_PATH,
                LangfusePayloads.traceRequest(
                        entries.stream().map(entry -> entry.payload.span()).toList()));
        if (response.accepted()) {
            JsonNode partial = LangfusePayloads.parse(response.body()).path("partialSuccess");
            int rejected = Math.min(partial.path("rejectedSpans").asInt(0), entries.size());
            if (rejected > 0) {
                LOGGER.warn(
                        "Langfuse rejected {} of {} items: {}",
                        rejected,
                        entries.size(),
                        partial.path("errorMessage").asText());
                // The answer does not say which items these are.
                entries.get(0).run.failed(rejected);
            }
        } else if (isAboutContent(response) && entries.size() > 1) {
            int half = entries.size() / 2;
            sendSpans(entries.subList(0, half));
            sendSpans(entries.subList(half, entries.size()));
        } else {
            LOGGER.warn("Could not send {} items to Langfuse: {}", entries.size(), client.describe(response));
            entries.forEach(Entry::fail);
        }
    }

    private void sendScores(List<Score> scores) throws InterruptedException {
        if (!scoreLists) {
            for (Score score : scores) {
                Response response = client.post(SCORES_PATH, score.json);
                if (!response.accepted()) {
                    scoresFailed(List.of(score), response);
                }
            }
            return;
        }
        Response response = client.post(
                SCORES_PATH,
                LangfusePayloads.scoreRequest(scores.stream().map(Score::json).toList()));
        if (response.status() == 207) {
            JsonNode body = LangfusePayloads.parse(response.body());
            int rejected = body.path("rejected").asInt(0);
            if (rejected > 0) {
                LOGGER.warn(
                        "Langfuse rejected {} of {} scores: {}", rejected, scores.size(), client.describe(response));
                // The answer does not say which scores these are.
                long items = scores.stream().map(Score::entry).distinct().count();
                scores.get(0).entry.run.failed((int) Math.min(rejected, items));
            }
        } else if (response.status() == 400) {
            // A new version answers 207 if a score is not valid, so this one does not know lists.
            scoreLists = false;
            sendScores(scores);
        } else if (response.status() == 413 && scores.size() > 1) {
            int half = scores.size() / 2;
            sendScores(scores.subList(0, half));
            sendScores(scores.subList(half, scores.size()));
        } else if (!response.accepted()) {
            scoresFailed(scores, response);
        }
    }

    private void scoresFailed(List<Score> scores, Response response) {
        LOGGER.warn("Could not send {} scores to Langfuse: {}", scores.size(), client.describe(response));
        scores.forEach(score -> score.entry.fail());
    }

    private void finish(Entry entry) throws InterruptedException {
        Run run = entry.run;
        int failed = run.failed.get();
        int items = run.items.get();
        if (entry.status != RunStatus.SUCCESS && failed < items) {
            String score = LangfusePayloads.runStatusScore(run.info, entry.status, Instant.now());
            Response response = client.post(SCORES_PATH, score);
            if (!response.accepted()) {
                LOGGER.warn("Could not send the run status to Langfuse: {}", client.describe(response));
            }
        }
        if (failed > 0) {
            LOGGER.warn(
                    "Experiment '{}' is incomplete in Langfuse: {} of {} items were not sent completely",
                    run.info.name(),
                    failed,
                    items);
        } else {
            LOGGER.info("Sent experiment '{}' with {} items to Langfuse", run.info.name(), items);
        }
    }

    private static boolean isAboutContent(Response response) {
        return response.status() == 400 || response.status() == 413 || response.status() == 422;
    }

    private static <T> List<List<T>> split(List<T> values, ToIntFunction<T> length) {
        List<List<T>> parts = new ArrayList<>();
        List<T> part = new ArrayList<>();
        long size = 0;
        for (T value : values) {
            int next = length.applyAsInt(value);
            if (!part.isEmpty() && size + next > MAX_REQUEST_CHARS) {
                parts.add(part);
                part = new ArrayList<>();
                size = 0;
            }
            part.add(value);
            size += next;
        }
        if (!part.isEmpty()) {
            parts.add(part);
        }
        return parts;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private record Score(Entry entry, String json) {}

    private final class Run {
        private final RunInfo info;
        private final Map<String, Integer> itemIds = new ConcurrentHashMap<>();
        private final AtomicInteger items = new AtomicInteger();
        private final AtomicInteger failed = new AtomicInteger();

        private Run(RunInfo info) {
            this.info = info;
        }

        private void failed(int count) {
            failed.addAndGet(count);
            failedItems.addAndGet(count);
        }
    }

    /** One item to send, or the end of a run. */
    private static final class Entry {
        private final Run run;
        private final ItemPayload payload;
        private final RunStatus status;
        private boolean failed;

        private Entry(Run run, ItemPayload payload, RunStatus status) {
            this.run = run;
            this.payload = payload;
            this.status = status;
        }

        private void fail() {
            if (!failed && payload != null) {
                failed = true;
                run.failed(1);
            }
        }
    }

    /** Builder for {@link LangfuseReporter}. */
    @Experimental
    public static class Builder {

        private static final Pattern ENVIRONMENT = Pattern.compile("(?!langfuse)[a-z0-9_-]{1,40}");

        private String baseUrl;
        private String publicKey;
        private String secretKey;
        private String datasetId;
        private String environment = "experiment";
        private boolean includeContent = true;
        private UnaryOperator<ItemResult> redact;
        private Duration flushTimeout = Duration.ofSeconds(30);
        private Duration requestTimeout = Duration.ofSeconds(10);
        private Duration firstRetryWait = Duration.ofMillis(500);
        private int queueCapacity = 10_000;

        private Builder() {}

        /**
         * Sets the address of Langfuse, such as {@code https://cloud.langfuse.com} or your own server.
         *
         * @param baseUrl the address
         * @return this builder
         */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /**
         * Sets the public key of the Langfuse project.
         *
         * @param publicKey the key, which starts with {@code pk-lf-}
         * @return this builder
         */
        public Builder publicKey(String publicKey) {
            this.publicKey = publicKey;
            return this;
        }

        /**
         * Sets the secret key of the Langfuse project.
         *
         * @param secretKey the key, which starts with {@code sk-lf-}
         * @return this builder
         */
        public Builder secretKey(String secretKey) {
            this.secretKey = secretKey;
            return this;
        }

        /**
         * Sets the dataset that the experiments belong to. For a dataset in Langfuse, use its id there, and set
         * {@code datasetItemId} of each example to the id of the Langfuse item. For other datasets, any name
         * works, as long as it stays the same.
         *
         * @param datasetId the id, or null for none, which is the default
         * @return this builder
         */
        public Builder datasetId(String datasetId) {
            this.datasetId = datasetId;
            return this;
        }

        /**
         * Sets the Langfuse environment, which keeps the experiments apart from production traces.
         *
         * @param environment up to 40 lowercase letters, digits, hyphens and underscores that do not start with
         *     {@code langfuse}. The default is {@code experiment}
         * @return this builder
         */
        public Builder environment(String environment) {
            this.environment = environment;
            return this;
        }

        /**
         * Sets whether to send the content of the items. Without it, Langfuse gets the scores, whether an item
         * passed, the names of the evaluators and the types of the errors, the token counts, the cost and the
         * latency. The inputs, outputs, expected outputs, item metadata, reasons and error messages stay out.
         * The name and the metadata of the experiment are always sent.
         *
         * @param includeContent false to leave the content out. The default is true
         * @return this builder
         */
        public Builder includeContent(boolean includeContent) {
            this.includeContent = includeContent;
            return this;
        }

        /**
         * Sets a function that changes each item before it is sent, for example to remove personal data. The
         * experiment result keeps the original. If the function throws or returns null, the item is not sent.
         * The function can run on several threads at once.
         *
         * @param redact the function, or null for none, which is the default
         * @return this builder
         */
        public Builder redact(UnaryOperator<ItemResult> redact) {
            this.redact = redact;
            return this;
        }

        /**
         * Sets how long {@link LangfuseReporter#flush()} and {@link LangfuseReporter#close()} wait for Langfuse.
         * An experiment calls {@code flush()} after each run.
         *
         * @param flushTimeout the longest time to wait. The default is 30 seconds
         * @return this builder
         */
        public Builder flushTimeout(Duration flushTimeout) {
            this.flushTimeout = flushTimeout;
            return this;
        }

        Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = requestTimeout;
            return this;
        }

        Builder firstRetryWait(Duration firstRetryWait) {
            this.firstRetryWait = firstRetryWait;
            return this;
        }

        Builder queueCapacity(int queueCapacity) {
            this.queueCapacity = queueCapacity;
            return this;
        }

        /**
         * Creates the reporter and starts its background thread.
         *
         * @return a new reporter
         * @throws IllegalStateException if the address or a key is missing, or a value is not valid
         */
        public LangfuseReporter build() {
            baseUrl = checkUrl(baseUrl);
            publicKey = checkKey("publicKey", publicKey);
            secretKey = checkKey("secretKey", secretKey);
            if (environment == null || !ENVIRONMENT.matcher(environment).matches()) {
                throw new IllegalStateException("environment must have 1 to 40 lowercase letters, digits, hyphens or"
                        + " underscores, and must not start with 'langfuse': " + environment);
            }
            if (flushTimeout == null || flushTimeout.isNegative()) {
                throw new IllegalStateException("flushTimeout must not be negative");
            }
            return new LangfuseReporter(this);
        }

        private static String checkUrl(String value) {
            if (isBlank(value)) {
                throw new IllegalStateException("baseUrl is required");
            }
            URI uri;
            try {
                uri = URI.create(value.strip().replaceAll("/+$", ""));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("baseUrl is not a valid URL");
            }
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
            // The value stays out of the message, because it could hold a password.
            if (!(scheme.equals("http") || scheme.equals("https"))
                    || uri.getHost() == null
                    || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null) {
                throw new IllegalStateException(
                        "baseUrl must start with http:// or https:// and must not have a user, query or fragment");
            }
            return uri.toString();
        }

        private static String checkKey(String name, String value) {
            if (isBlank(value)) {
                throw new IllegalStateException(name + " is required");
            }
            return value.strip();
        }
    }
}
