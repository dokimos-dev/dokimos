package dev.dokimos.langfuse;

import com.fasterxml.jackson.databind.JsonNode;
import dev.dokimos.core.Experimental;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.Reporter;
import dev.dokimos.core.RunHandle;
import dev.dokimos.core.RunStatus;
import dev.dokimos.langfuse.LangfuseClient.Response;
import dev.dokimos.langfuse.LangfusePayloads.Content;
import dev.dokimos.langfuse.LangfusePayloads.ItemPayload;
import dev.dokimos.langfuse.LangfusePayloads.RunInfo;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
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
 * remove private data from them.
 */
@Experimental
public class LangfuseReporter implements Reporter {

    private static final Logger LOGGER = LoggerFactory.getLogger(LangfuseReporter.class);

    private static final String TRACES_PATH = "/api/public/otel/v1/traces";
    private static final String SCORES_PATH = "/api/public/scores";
    private static final String DEFAULT_CLOUD_URL = "https://cloud.langfuse.com";

    private static final int MAX_BATCH_ITEMS = 50;
    // Langfuse accepts at most 4.5 MiB of scores per request.
    private static final int MAX_REQUEST_BYTES = 3_000_000;
    private static final long STOP_WAIT_MS = 2_000;

    private final LangfuseClient client;
    private final String datasetId;
    private final String environment;
    private final Content content;
    private final long flushTimeoutMs;
    private final long batchWaitMs;

    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final BlockingQueue<Entry> queue;
    private final Object queueLock = new Object();
    private final AtomicInteger undeliveredItems = new AtomicInteger();
    private final Thread worker;
    // Guarded by queueLock. The worker takes the entries in the order of the queue, so two counts are enough to
    // know whether an entry is done.
    private long queued;
    private long done;
    // Guarded by queueLock. How long callers may wait for space, or 0 if no one waited since the last success.
    private long waitForSpaceUntil;
    // Guarded by queueLock. Whether the log already says that items are dropped.
    private boolean dropping;
    private volatile boolean closed;
    // Only used by the worker. Older versions of Langfuse accept only one score per request.
    private boolean scoreLists = true;

    private LangfuseReporter(Builder builder) {
        this.client = builder.client != null
                ? builder.client
                : new LangfuseClient(
                        builder.baseUrl,
                        builder.publicKey,
                        builder.secretKey,
                        builder.requestTimeout,
                        builder.retryBudget,
                        builder.firstRetryWait);
        this.datasetId = builder.datasetId;
        this.environment = builder.environment;
        this.content = new Content(builder.includeContent, builder.redact);
        this.batchWaitMs = builder.batchWait.toMillis();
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
                metadataJson = content.json(metadata);
            } catch (Throwable e) {
                rethrowIfFatal(e);
                LOGGER.warn(
                        "Could not convert the metadata of experiment '{}' for Langfuse: {}",
                        name,
                        e.getClass().getName());
            }
        }
        runs.put(id, new Run(new RunInfo(id, name, metadataJson, datasetId, environment)));
        return new RunHandle(id);
    }

    @Override
    public void reportItem(RunHandle handle, ItemResult result) {
        undeliveredItems.incrementAndGet();
        Run run = runs.get(handle.runId());
        if (run == null || closed) {
            LOGGER.warn("Did not send an item to Langfuse, because the {} is closed", run == null ? "run" : "reporter");
            return;
        }
        run.items.incrementAndGet();
        ItemPayload payload;
        try {
            payload = toPayload(run, result);
        } catch (Throwable e) {
            // Also an error, such as a StackOverflowError in toString of an output. It must not stop the evaluation.
            rethrowIfFatal(e);
            // The message can hold the content that should not be sent or logged.
            LOGGER.warn(
                    "Could not prepare an item for Langfuse: {}", e.getClass().getName());
            LOGGER.debug("Could not prepare an item for Langfuse", e);
            return;
        }
        enqueue(new Entry(run, payload, null));
    }

    /** The JVM cannot be trusted after an OutOfMemoryError or InternalError, so the caller has to see it. */
    private static void rethrowIfFatal(Throwable e) {
        if (e instanceof VirtualMachineError fatal && !(e instanceof StackOverflowError)) {
            throw fatal;
        }
    }

    private ItemPayload toPayload(Run run, ItemResult result) {
        Instant end = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        String id = result.example().datasetItemId();
        if (isBlank(id)) {
            id = LangfusePayloads.itemId(result.example(), content);
        }
        return LangfusePayloads.item(run.info, run.uniqueItemId(id), result, content, end);
    }

    @Override
    public void completeRun(RunHandle handle, RunStatus status) {
        Run run = runs.remove(handle.runId());
        if (run != null && !closed) {
            enqueue(new Entry(run, null, status));
        }
    }

    /**
     * Waits until all results that were reported before this call are sent, but at most for the {@linkplain Builder#flushTimeout(Duration) flush
     * timeout}. The background thread keeps trying after that.
     */
    @Override
    public void flush() {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(flushTimeoutMs);
        synchronized (queueLock) {
            long target = queued;
            while (done < target) {
                long leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (leftMs <= 0) {
                    LOGGER.warn("Langfuse did not accept all results within {} ms", flushTimeoutMs);
                    return;
                }
                try {
                    queueLock.wait(leftMs);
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
     * Returns how many of the reported items Langfuse has not confirmed, together with the scores that were sent
     * for them. It includes the items that are still on their way, so it can go down after a run, until it is 0.
     * <p>
     * It does not include two things, which are only logged: scores that are NaN or infinite, because Langfuse
     * does not accept them, and the score for the status of a run that failed.
     *
     * @return the number of items that Langfuse has not confirmed yet, or did not accept
     */
    public int getUndeliveredItemCount() {
        return undeliveredItems.get();
    }

    private void enqueue(Entry entry) {
        synchronized (queueLock) {
            if (!offer(entry)) {
                return;
            }
            queued++;
        }
        if (closed && !worker.isAlive()) {
            dropQueue();
        }
    }

    /** Waits for space, but in total only once for the flush timeout, until Langfuse accepts a request again. */
    private boolean offer(Entry entry) {
        while (!queue.offer(entry)) {
            long now = System.nanoTime();
            if (waitForSpaceUntil == 0) {
                waitForSpaceUntil = now + TimeUnit.MILLISECONDS.toNanos(flushTimeoutMs);
            }
            long leftMs = TimeUnit.NANOSECONDS.toMillis(waitForSpaceUntil - now);
            if (leftMs <= 0 || Thread.currentThread().isInterrupted()) {
                if (!dropping) {
                    dropping = true;
                    LOGGER.warn("Too many items wait for Langfuse. New ones are not sent until there is space");
                }
                return false;
            }
            try {
                queueLock.wait(leftMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return true;
    }

    private void done(int count) {
        synchronized (queueLock) {
            done += count;
            queueLock.notifyAll();
        }
    }

    private void accepted() {
        synchronized (queueLock) {
            waitForSpaceUntil = 0;
            dropping = false;
        }
    }

    private void dropQueue() {
        List<Entry> left = new ArrayList<>();
        queue.drainTo(left);
        logDropped(left);
        done(left.size());
    }

    private static void logDropped(List<Entry> entries) {
        long items = entries.stream()
                .filter(entry -> entry.payload != null && !entry.confirmed)
                .count();
        if (items > 0) {
            LOGGER.warn("Langfuse did not confirm {} items before the reporter was closed", items);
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
                logDropped(batch);
            } catch (Throwable e) {
                // Without this thread, each flush would wait until its timeout.
                LOGGER.warn("Could not send results to Langfuse", e);
            } finally {
                done(batch.size());
            }
        }
    }

    private void collect(List<Entry> batch) throws InterruptedException {
        batch.add(queue.take());
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(batchWaitMs);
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
        for (List<Entry> part : split(items, entry -> entry.payload.span())) {
            sendSpans(part);
        }
        List<Score> scores = new ArrayList<>();
        for (Entry entry : items) {
            // A score without its trace would not be visible anywhere.
            if (entry.sent) {
                entry.payload.scores().forEach(json -> scores.add(new Score(entry, json)));
            }
        }
        for (List<Score> part : split(scores, Score::json)) {
            sendScores(part);
        }
        for (Entry entry : items) {
            if (entry.sent && !entry.incomplete) {
                entry.confirmed = true;
                entry.run.delivered.incrementAndGet();
                undeliveredItems.decrementAndGet();
            }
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
            accepted();
            entries.forEach(entry -> {
                entry.sent = true;
                entry.run.visible = true;
            });
            JsonNode partial = LangfuseJson.parse(response.body()).path("partialSuccess");
            int rejected = partial.path("rejectedSpans").asInt(0);
            if (rejected > 0) {
                LOGGER.warn(
                        "Langfuse rejected {} of {} items: {}",
                        rejected,
                        entries.size(),
                        client.clean(partial.path("errorMessage").asText()));
                markIncomplete(entries, rejected);
            }
        } else if (isAboutContent(response) && entries.size() > 1) {
            int half = entries.size() / 2;
            sendSpans(entries.subList(0, half));
            sendSpans(entries.subList(half, entries.size()));
        } else {
            LOGGER.warn("Could not send {} items to Langfuse: {}", entries.size(), client.describe(response));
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
            int rejected = LangfuseJson.parse(response.body()).path("rejected").asInt(0);
            if (rejected > 0) {
                LOGGER.warn(
                        "Langfuse rejected {} of {} scores: {}", rejected, scores.size(), client.describe(response));
                markIncomplete(scores.stream().map(Score::entry).distinct().toList(), rejected);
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
        scores.forEach(score -> score.entry.incomplete = true);
    }

    /** Langfuse only says how many it rejected, not which ones, so this marks any of them. */
    private static void markIncomplete(List<Entry> entries, int count) {
        entries.stream().filter(entry -> !entry.incomplete).limit(count).forEach(entry -> entry.incomplete = true);
    }

    private void finish(Entry entry) throws InterruptedException {
        Run run = entry.run;
        int items = run.items.get();
        int delivered = run.delivered.get();
        if (entry.status != RunStatus.SUCCESS && run.visible) {
            String score = LangfusePayloads.runStatusScore(run.info, entry.status, Instant.now());
            Response response = client.post(SCORES_PATH, score);
            if (!response.accepted()) {
                LOGGER.warn("Could not send the run status to Langfuse: {}", client.describe(response));
            }
        }
        if (delivered < items) {
            LOGGER.warn(
                    "Experiment '{}' is incomplete in Langfuse: {} of {} items were not sent completely",
                    run.info.name(),
                    items - delivered,
                    items);
        } else {
            LOGGER.info("Sent experiment '{}' with {} items to Langfuse", run.info.name(), items);
        }
    }

    private static boolean isAboutContent(Response response) {
        return response.status() == 400 || response.status() == 413 || response.status() == 422;
    }

    private static <T> List<List<T>> split(List<T> values, Function<T, String> json) {
        List<List<T>> parts = new ArrayList<>();
        List<T> part = new ArrayList<>();
        long size = 0;
        for (T value : values) {
            int next = json.apply(value).getBytes(StandardCharsets.UTF_8).length;
            if (!part.isEmpty() && size + next > MAX_REQUEST_BYTES) {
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

    private static final class Run {
        private final RunInfo info;
        private final Map<String, Integer> lastNumbers = new HashMap<>();
        private final Set<String> itemIds = new HashSet<>();
        private final AtomicInteger items = new AtomicInteger();
        private final AtomicInteger delivered = new AtomicInteger();
        // Only used by the worker. Langfuse knows the experiment as soon as it has one item.
        private boolean visible;

        private Run(RunInfo info) {
            this.info = info;
        }

        /** Langfuse expects one trace per item id in an experiment, but a dataset can hold an example twice. */
        private synchronized String uniqueItemId(String id) {
            String unique = id;
            while (!itemIds.add(unique)) {
                unique = id + "-" + lastNumbers.merge(id, 2, (last, first) -> last + 1);
            }
            return unique;
        }
    }

    /** One item to send, or the end of a run. */
    private static final class Entry {
        private final Run run;
        private final ItemPayload payload;
        private final RunStatus status;
        private boolean sent;
        private boolean incomplete;
        private boolean confirmed;

        private Entry(Run run, ItemPayload payload, RunStatus status) {
            this.run = run;
            this.payload = payload;
            this.status = status;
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
        private UnaryOperator<String> redact;
        private Duration flushTimeout = Duration.ofSeconds(30);
        // Shorter than the wait of flush(), so that the log says what is wrong before a run returns.
        private Duration requestTimeout = Duration.ofSeconds(8);
        private Duration retryBudget = Duration.ofSeconds(18);
        private Duration batchWait = Duration.ofMillis(200);
        private LangfuseClient client;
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
         * Sets a function that removes private data. The reporter calls it for each text in the inputs, outputs,
         * expected outputs and metadata, for each reason and error message, and for each text in the metadata of
         * the experiment. This includes the names of fields, but not numbers. The experiment result keeps the
         * original. If the function throws or returns null, the item is not sent. The function can run on several
         * threads at once.
         *
         * @param redact returns the text to send, or null for no function, which is the default
         * @return this builder
         */
        public Builder redact(UnaryOperator<String> redact) {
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

        Builder retryBudget(Duration retryBudget) {
            this.retryBudget = retryBudget;
            return this;
        }

        Builder batchWait(Duration batchWait) {
            this.batchWait = batchWait;
            return this;
        }

        Builder client(LangfuseClient client) {
            this.client = client;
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
