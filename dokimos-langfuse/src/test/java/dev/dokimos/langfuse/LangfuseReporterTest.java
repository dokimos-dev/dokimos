package dev.dokimos.langfuse;

import static dev.dokimos.langfuse.FakeLangfuse.SCORES;
import static dev.dokimos.langfuse.FakeLangfuse.TRACES;
import static dev.dokimos.langfuse.FakeLangfuse.attribute;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dokimos.core.CallMetrics;
import dev.dokimos.core.Dataset;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Evaluator;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.ItemError;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.RunHandle;
import dev.dokimos.core.RunStatus;
import dev.dokimos.core.evaluators.ExactMatchEvaluator;
import dev.dokimos.langfuse.FakeLangfuse.Answer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(60)
class LangfuseReporterTest {

    private static final String SECRET = "sk-lf-very-secret";

    private final FakeLangfuse langfuse = new FakeLangfuse();
    private final List<LangfuseReporter> reporters = new ArrayList<>();

    @AfterEach
    void close() {
        reporters.forEach(LangfuseReporter::close);
        langfuse.close();
    }

    private LangfuseReporter.Builder builder() {
        return LangfuseReporter.builder()
                .baseUrl(langfuse.url())
                .publicKey("pk-lf-1")
                .secretKey(SECRET)
                .firstRetryWait(Duration.ofMillis(10))
                .flushTimeout(Duration.ofSeconds(10));
    }

    private LangfuseReporter build(LangfuseReporter.Builder builder) {
        LangfuseReporter reporter = builder.build();
        reporters.add(reporter);
        return reporter;
    }

    private static ItemResult item(Example example, EvalResult... results) {
        return new ItemResult(example, Map.of("output", "answer"), List.of(results));
    }

    private static ItemResult item(int number) {
        return item(Example.of("question " + number, "answer"), EvalResult.success("match", 1.0, "same"));
    }

    private static void report(LangfuseReporter reporter, ItemResult... items) {
        RunHandle run = reporter.startRun("qa", Map.of());
        for (ItemResult item : items) {
            reporter.reportItem(run, item);
        }
        reporter.completeRun(run, RunStatus.SUCCESS);
        reporter.flush();
    }

    @Test
    void shouldSendOneTraceAndItsScoresPerItem() throws Exception {
        LangfuseReporter reporter = build(builder().datasetId("faq").environment("ci"));
        RunHandle run = reporter.startRun("qa", Map.of("model", "m1", "a", 1));
        ItemResult item = new ItemResult(
                Example.builder()
                        .input("input", "What is 2+2?")
                        .expectedOutput("output", "4")
                        .metadata("topic", "math")
                        .datasetItemId("item-1")
                        .build(),
                Map.of("output", "four", "toolCalls", List.of()),
                List.of(new EvalResult("Judge", 0.25, 0.5, false, "Not a digit", Map.of("votes", 3), true)),
                new CallMetrics(11, 7, 0.0042, 1500L));

        reporter.reportItem(run, item);
        reporter.completeRun(run, RunStatus.SUCCESS);
        reporter.flush();

        JsonNode span = langfuse.spans().get(0);
        String traceId = span.path("traceId").asText();
        String spanId = span.path("spanId").asText();
        long end = Long.parseLong(span.path("endTimeUnixNano").asText());
        String name = attribute(span, "langfuse.experiment.name");
        assertThat(traceId).matches("[0-9a-f]{32}");
        assertThat(spanId).matches("[0-9a-f]{16}");
        assertThat(name).matches("qa - \\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d(\\.\\d+)?Z");
        assertThat(end / 1_000_000).isCloseTo(System.currentTimeMillis(), Offset.offset(20_000L));

        ObjectMapper mapper = new ObjectMapper();
        assertThat(langfuse.requests(TRACES)).hasSize(1);
        assertThat(langfuse.requests(TRACES).get(0).json()).isEqualTo(mapper.readTree("""
                {"resourceSpans": [{
                  "resource": {"attributes": [{"key": "service.name", "value": {"stringValue": "dokimos"}}]},
                  "scopeSpans": [{
                    "scope": {"name": "dokimos-langfuse"},
                    "spans": [{
                      "traceId": "%s", "spanId": "%s", "name": "experiment-item", "kind": 1,
                      "startTimeUnixNano": "%d", "endTimeUnixNano": "%d",
                      "attributes": [
                        {"key": "langfuse.environment", "value": {"stringValue": "ci"}},
                        {"key": "langfuse.experiment.id", "value": {"stringValue": "%s"}},
                        {"key": "langfuse.experiment.name", "value": {"stringValue": "%s"}},
                        {"key": "langfuse.experiment.metadata",
                         "value": {"stringValue": "{\\"a\\":1,\\"model\\":\\"m1\\"}"}},
                        {"key": "langfuse.experiment.dataset.id", "value": {"stringValue": "faq"}},
                        {"key": "langfuse.experiment.item.id", "value": {"stringValue": "item-1"}},
                        {"key": "langfuse.experiment.item.root_observation_id", "value": {"stringValue": "%s"}},
                        {"key": "langfuse.observation.input", "value": {"stringValue": "What is 2+2?"}},
                        {"key": "langfuse.observation.output",
                         "value": {"stringValue": "{\\"output\\":\\"four\\",\\"toolCalls\\":[]}"}},
                        {"key": "langfuse.experiment.item.expected_output", "value": {"stringValue": "4"}},
                        {"key": "langfuse.experiment.item.metadata",
                         "value": {"stringValue": "{\\"topic\\":\\"math\\"}"}},
                        {"key": "langfuse.observation.usage_details",
                         "value": {"stringValue": "{\\"input\\":11,\\"output\\":7}"}},
                        {"key": "langfuse.observation.cost_details",
                         "value": {"stringValue": "{\\"total\\":0.0042}"}}
                      ],
                      "status": {"code": 1}
                    }]
                  }]
                }]}
                """.formatted(
                        traceId, spanId, end - 1_500_000_000L, end, run.runId(), name, spanId)));

        String time = Instant.ofEpochMilli(end / 1_000_000).toString();
        assertThat(langfuse.requests(SCORES)).hasSize(1);
        assertThat(langfuse.requests(SCORES).get(0).json())
                .isEqualTo(mapper.readTree("""
                [
                  {"id": "%2$s-0", "traceId": "%1$s", "observationId": "%2$s", "name": "Judge",
                   "dataType": "NUMERIC", "value": 0.25, "comment": "Not a digit",
                   "environment": "ci", "timestamp": "%3$s",
                   "metadata": {"success": false, "threshold": 0.5, "lowerIsBetter": true, "details": {"votes": 3}}},
                  {"id": "%2$s-passed", "traceId": "%1$s", "observationId": "%2$s", "name": "passed",
                   "dataType": "BOOLEAN", "value": 0, "environment": "ci", "timestamp": "%3$s"}
                ]
                """.formatted(traceId, spanId, time)));

        Map<String, List<String>> headers = langfuse.requests.get(0).headers();
        assertThat(headers.get("Authorization")).containsExactly("Basic cGstbGYtMTpzay1sZi12ZXJ5LXNlY3JldA==");
        assertThat(headers.get("X-langfuse-ingestion-version")).containsExactly("4");
        assertThat(headers.get("Content-type")).containsExactly("application/json");
        assertThat(reporter.getFailedItemCount()).isZero();
    }

    @Test
    void shouldMakeAnExperimentOfEachRunAndKeepTheItemIds() {
        LangfuseReporter reporter = build(builder());

        Experiment.builder()
                .name("qa")
                .dataset(Dataset.builder()
                        .addExample(Example.of("a", "a"))
                        .addExample(Example.of("b", "x"))
                        .addExample(Example.of("a", "a"))
                        .build())
                .task(example -> Map.of("output", example.input()))
                .evaluator(ExactMatchEvaluator.builder().build())
                .runs(3)
                .parallelism(2)
                .reporter(reporter)
                .build()
                .run();

        Map<String, List<String>> idsByExperiment = new HashMap<>();
        langfuse.spans().forEach(span -> idsByExperiment
                .computeIfAbsent(attribute(span, "langfuse.experiment.id"), id -> new ArrayList<>())
                .add(attribute(span, "langfuse.experiment.item.id")));
        assertThat(idsByExperiment).hasSize(3);
        assertThat(new HashSet<>(idsByExperiment.values())).hasSize(1);
        List<String> ids = idsByExperiment.values().iterator().next();
        assertThat(ids).hasSize(3).doesNotHaveDuplicates();
        assertThat(ids.get(2)).isEqualTo(ids.get(0) + "-2");
    }

    @Test
    void shouldGiveEqualInputsTheSameIdInAnyOrder() {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("a", Map.of("x", 1, "y", 2, "z", Set.of("p", "q", "r")));
        first.put("b", "text");
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("b", "text");
        second.put("a", new TreeMap<>(Map.of("z", new HashSet<>(List.of("r", "q", "p")), "y", 2, "x", 1)));

        assertThat(LangfusePayloads.itemId(new Example(first, null, null)))
                .isEqualTo(LangfusePayloads.itemId(new Example(second, Map.of("output", "other"), null)))
                .isNotEqualTo(LangfusePayloads.itemId(Example.of("text", "")));
        // Another version of this module must give the same id.
        assertThat(LangfusePayloads.itemId(Example.of("What is 2+2?", "4")))
                .isEqualTo("5b639dfc21f930c726bef5f3fa836b74");
    }

    @Test
    void shouldReportErrorsAsErrorsAndNotAsScores() {
        ItemResult taskError = new ItemResult(
                Example.of("a", "b"),
                Map.of(),
                List.of(),
                null,
                List.of(ItemError.ofTask(new IllegalStateException("boom"))));
        ItemResult evaluatorError = new ItemResult(
                Example.of("c", "d"),
                Map.of("output", "d"),
                List.of(EvalResult.success("match", 1.0, "same")),
                null,
                List.of(ItemError.ofEvaluator("Judge", new IllegalArgumentException())));

        report(build(builder()), taskError, evaluatorError);

        JsonNode first = langfuse.spans().get(0);
        assertThat(attribute(first, "langfuse.observation.level")).isEqualTo("ERROR");
        assertThat(attribute(first, "langfuse.observation.status_message"))
                .isEqualTo("Task threw java.lang.IllegalStateException: boom");
        assertThat(attribute(first, "langfuse.observation.output")).isNull();
        assertThat(first.at("/status/code").asInt()).isEqualTo(2);
        JsonNode second = langfuse.spans().get(1);
        assertThat(attribute(second, "langfuse.observation.status_message"))
                .isEqualTo("Evaluator Judge threw java.lang.IllegalArgumentException");
        assertThat(langfuse.scores()).singleElement().satisfies(score -> {
            assertThat(score.path("name").asText()).isEqualTo("match");
            assertThat(score.path("traceId")).isEqualTo(second.path("traceId"));
        });
    }

    @Test
    void shouldNotSendAPassedScoreWithoutEvaluators() {
        report(build(builder()), item(Example.of("a", "b")));

        assertThat(langfuse.spans()).hasSize(1);
        assertThat(langfuse.requests(SCORES)).isEmpty();
    }

    @Test
    void shouldKeepScoresWithTheSameNameApartAndSkipScoresThatAreNotNumbers() {
        LangfuseReporter reporter = build(builder());

        report(
                reporter,
                item(
                        Example.of("a", "b"),
                        EvalResult.success("Judge", 1.0, null),
                        EvalResult.success("Judge", 0.9, ""),
                        EvalResult.success("Judge (2)", 0.8, "x"),
                        EvalResult.success("passed", 0.7, "x"),
                        EvalResult.success(null, 0.6, "x"),
                        EvalResult.failure("broken", Double.NaN, "x")));

        assertThat(langfuse.scores())
                .extracting(score -> score.path("name").asText())
                .containsExactly("Judge", "Judge (2)", "Judge (2) (2)", "passed", "unnamed", "passed (2)");
        assertThat(langfuse.scores())
                .extracting(score -> score.path("id").asText())
                .doesNotHaveDuplicates();
        assertThat(langfuse.scores().get(0).has("comment")).isFalse();
        assertThat(langfuse.scores().get(5).path("value").asInt()).isZero();
        assertThat(reporter.getFailedItemCount()).isZero();
    }

    @Test
    void shouldSendOutputsOfAnyType() {
        Map<String, Object> cyclic = new HashMap<>();
        cyclic.put("self", cyclic);
        Map<String, Object> outputs = new HashMap<>();
        outputs.put("time", Instant.EPOCH);
        outputs.put("nothing", null);
        outputs.put("object", new Object());
        outputs.put("array", new String[] {"a"});
        outputs.put("nan", Double.NaN);
        outputs.put("text", "\ud800 \u0000 é");
        outputs.put("cyclic", cyclic);

        report(build(builder()), new ItemResult(Example.of("a", "b"), outputs, List.of()));

        assertThat(attribute(langfuse.spans().get(0), "langfuse.observation.output"))
                .contains("\"time\":\"1970-01-01T00:00:00Z\"", "\"nothing\":null", "\"array\":[\"a\"]", "é");
    }

    @Test
    void shouldLeaveOutTheContent() {
        LangfuseReporter reporter = build(builder().includeContent(false));
        ItemResult item = new ItemResult(
                Example.builder()
                        .input("input", "PRIVATE")
                        .expectedOutput("output", "PRIVATE")
                        .metadata("customer", "PRIVATE")
                        .build(),
                Map.of("output", "PRIVATE"),
                List.of(new EvalResult("Judge", 0.5, 0.5, true, "PRIVATE", Map.of("quote", "PRIVATE"))),
                new CallMetrics(1, 2, null, null),
                List.of(ItemError.ofEvaluator("Other", new IllegalStateException("PRIVATE"))));

        report(reporter, item);

        assertThat(langfuse.requests).hasSize(2).noneMatch(request -> request.body()
                .contains("PRIVATE"));
        assertThat(attribute(langfuse.spans().get(0), "langfuse.observation.status_message"))
                .isEqualTo("Evaluator Other threw java.lang.IllegalStateException");
        assertThat(langfuse.scores().get(0).at("/metadata/threshold").asDouble())
                .isEqualTo(0.5);
        assertThat(attribute(langfuse.spans().get(0), "langfuse.observation.usage_details"))
                .isNotNull();
    }

    @Test
    void shouldRedactAndKeepTheItemId() {
        LangfuseReporter reporter = build(builder().redact(item -> {
            if (item.example().input().equals("fail")) {
                throw new IllegalStateException("PRIVATE");
            }
            if (item.example().input().equals("null")) {
                return null;
            }
            return new ItemResult(Example.of("***", "***"), Map.of("output", "***"), item.evalResults());
        }));

        String log = captureLog(() -> report(
                reporter, item(1), item(2), item(Example.of("fail", "b")), item(Example.of("null", "b")), item(3)));

        assertThat(langfuse.spans())
                .extracting(span -> attribute(span, "langfuse.observation.input"))
                .containsExactly("***", "***", "***");
        assertThat(langfuse.spans())
                .extracting(span -> attribute(span, "langfuse.experiment.item.id"))
                .containsExactlyElementsOf(IntStream.of(1, 2, 3)
                        .mapToObj(i -> LangfusePayloads.itemId(item(i).example()))
                        .toList());
        assertThat(reporter.getFailedItemCount()).isEqualTo(2);
        assertThat(log).doesNotContain("PRIVATE").contains("2 of 5 items were not sent completely");
    }

    @Test
    void shouldReportARunThatFailed() {
        LangfuseReporter reporter = build(builder());
        Experiment experiment = Experiment.builder()
                .name("qa")
                .dataset(Dataset.builder()
                        .addExample(Example.of("a", "a"))
                        .addExample(Example.of("b", "b"))
                        .build())
                .task(example -> {
                    if (example.input().equals("b")) {
                        throw new AssertionError("stop");
                    }
                    return Map.of("output", "a");
                })
                .evaluator(ExactMatchEvaluator.builder().build())
                .reporter(reporter)
                .build();

        assertThatThrownBy(experiment::run).isInstanceOf(AssertionError.class);

        assertThat(langfuse.scores()).hasSize(3).last().satisfies(score -> {
            assertThat(score.path("name").asText()).isEqualTo("run_status");
            assertThat(score.path("value").asText()).isEqualTo("FAILED");
            assertThat(score.path("datasetRunId").asText())
                    .isEqualTo(attribute(langfuse.spans().get(0), "langfuse.experiment.id"));
        });
    }

    @ParameterizedTest
    @ValueSource(ints = {408, 429, 500, 503})
    void shouldRepeatARequestThatFailedForATemporaryReason(int status) {
        AtomicInteger calls = new AtomicInteger();
        langfuse.answers = request -> request.path().equals(TRACES) && calls.incrementAndGet() < 3
                ? new Answer(status, "later")
                : FakeLangfuse.accept(request);
        LangfuseReporter reporter = build(builder());

        report(reporter, item(1));

        List<FakeLangfuse.Request> traces = langfuse.requests(TRACES);
        assertThat(traces).hasSize(3);
        // Langfuse only stores a repeated request once if the ids and times are the same.
        assertThat(traces.get(2).body()).isEqualTo(traces.get(0).body());
        assertThat(langfuse.scores()).hasSize(2);
        assertThat(reporter.getFailedItemCount()).isZero();
    }

    @Test
    void shouldWaitAsLongAsLangfuseAsks() {
        AtomicInteger calls = new AtomicInteger();
        langfuse.answers = request -> calls.incrementAndGet() == 1
                ? new Answer(429, "", Map.of("Retry-After", "1"), 0)
                : FakeLangfuse.accept(request);
        long start = System.nanoTime();

        report(build(builder()), item(1));

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThan(Duration.ofMillis(990));
        assertThat(langfuse.spans()).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404})
    void shouldNotRepeatARequestThatCannotWork(int status) {
        langfuse.answers = request -> new Answer(status, "Invalid credentials " + SECRET);
        LangfuseReporter reporter = build(builder());

        String log = captureLog(() -> report(reporter, item(1), item(2)));

        assertThat(langfuse.requests).hasSize(1);
        assertThat(reporter.getFailedItemCount()).isEqualTo(2);
        assertThat(log)
                .contains("Could not send 2 items to Langfuse: HTTP " + status)
                .doesNotContain(SECRET)
                .doesNotContain("c2stbGYtdmVyeS1zZWNyZXQ");
    }

    @Test
    void shouldNotFollowARedirectWithTheKeys() {
        try (FakeLangfuse other = new FakeLangfuse()) {
            langfuse.answers = request -> new Answer(308, "", Map.of("Location", other.url() + request.path()), 0);
            LangfuseReporter reporter = build(builder());

            String log = captureLog(() -> report(reporter, item(1)));

            assertThat(other.requests).isEmpty();
            assertThat(reporter.getFailedItemCount()).isEqualTo(1);
            assertThat(log).contains("redirects to another address");
        }
    }

    @Test
    void shouldNotFailOrSlowDownTheExperimentWhenLangfuseIsDown() {
        String url = langfuse.url();
        langfuse.close();
        LangfuseReporter reporter = build(builder().baseUrl(url));

        ExperimentResult result = Experiment.builder()
                .name("qa")
                .dataset(Dataset.builder()
                        .addExamples(IntStream.range(0, 200)
                                .mapToObj(i -> Example.of("q" + i, "q" + i))
                                .toList())
                        .build())
                .task(example -> Map.of("output", example.input()))
                .evaluator(ExactMatchEvaluator.builder().build())
                .runs(5)
                .reporter(reporter)
                .autoCloseReporter(true)
                .build()
                .run();

        assertThat(result.passRate()).isEqualTo(1.0);
        assertThat(reporter.getFailedItemCount()).isEqualTo(1000);
    }

    @Test
    void shouldRecoverAfterAnOutage() {
        langfuse.answers = request -> new Answer(503, "");
        LangfuseReporter reporter = build(builder());
        report(reporter, item(1));
        assertThat(langfuse.requests).hasSize(4);
        report(reporter, item(2));
        assertThat(langfuse.requests).hasSize(5);
        langfuse.answers = FakeLangfuse::accept;

        report(reporter, item(3));

        assertThat(langfuse.scores()).hasSize(2);
        assertThat(reporter.getFailedItemCount()).isEqualTo(2);
    }

    @Test
    void shouldLimitTheWaitForASlowServer() {
        langfuse.answers = request -> new Answer(200, "{}", Map.of(), 5_000);
        LangfuseReporter reporter = build(builder().flushTimeout(Duration.ofMillis(300)));
        long start = System.nanoTime();

        String log = captureLog(() -> {
            report(reporter, item(1));
            reporter.close();
        });

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
        assertThat(reporter.getFailedItemCount()).isEqualTo(1);
        assertThat(log)
                .contains("did not accept all results within 300 ms")
                .contains("1 items were not sent to Langfuse, because the reporter was closed");
    }

    @Test
    void shouldRepeatARequestThatTimedOut() {
        AtomicInteger calls = new AtomicInteger();
        langfuse.answers = request ->
                calls.incrementAndGet() == 1 ? new Answer(200, "{}", Map.of(), 4_000) : FakeLangfuse.accept(request);
        LangfuseReporter reporter = build(builder().requestTimeout(Duration.ofSeconds(2)));

        report(reporter, item(1));

        assertThat(langfuse.requests(TRACES)).hasSize(2);
        assertThat(reporter.getFailedItemCount()).isZero();
    }

    @Test
    void shouldNotWaitForeverWhenTheQueueIsFull() throws Exception {
        CountDownLatch open = new CountDownLatch(1);
        langfuse.answers = request -> {
            try {
                open.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return FakeLangfuse.accept(request);
        };
        LangfuseReporter reporter = build(builder().queueCapacity(1).flushTimeout(Duration.ofMillis(500)));
        RunHandle run = reporter.startRun("qa", Map.of());
        long start = System.nanoTime();

        for (int i = 0; i < 1000; i++) {
            reporter.reportItem(run, item(i));
        }

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        assertThat(reporter.getFailedItemCount()).isPositive();
        open.countDown();
        for (int i = 0; i < 40 && langfuse.spans().size() < 1000 - reporter.getFailedItemCount(); i++) {
            reporter.flush();
        }
        assertThat(langfuse.spans()).hasSize(1000 - reporter.getFailedItemCount());
    }

    @Test
    void shouldNoticeWhenLangfuseRejectsAPart() {
        langfuse.answers = request -> request.path().equals(TRACES)
                ? new Answer(200, "{\"partialSuccess\":{\"rejectedSpans\":\"1\",\"errorMessage\":\"too old\"}}")
                : new Answer(207, "{\"accepted\":3,\"rejected\":1,\"errors\":[{\"message\":\"bad name\"}]}");
        LangfuseReporter reporter = build(builder());

        String log = captureLog(() -> report(reporter, item(1), item(2)));

        assertThat(langfuse.requests).hasSize(2);
        assertThat(reporter.getFailedItemCount()).isEqualTo(2);
        assertThat(log)
                .contains("Langfuse rejected 1 of 2 items: too old")
                .contains("Langfuse rejected 1 of 4 scores")
                .contains("bad name");
    }

    @Test
    void shouldSendTheOtherItemsWhenOneIsNotAccepted() {
        langfuse.answers =
                request -> request.path().equals(TRACES) && request.body().contains("question 3")
                        ? new Answer(413, "")
                        : FakeLangfuse.accept(request);
        LangfuseReporter reporter = build(builder());

        report(
                reporter,
                IntStream.range(0, 8).mapToObj(LangfuseReporterTest::item).toArray(ItemResult[]::new));

        assertThat(reporter.getFailedItemCount()).isEqualTo(1);
        assertThat(langfuse.scores()).hasSize(14);
    }

    @Test
    void shouldSendScoresOneByOneToAnOlderVersion() {
        langfuse.answers =
                request -> request.path().equals(SCORES) && request.json().isArray()
                        ? new Answer(400, "{\"message\":\"Invalid request data\"}")
                        : FakeLangfuse.accept(request);
        LangfuseReporter reporter = build(builder());

        report(reporter, item(1), item(2));
        report(reporter, item(3));

        assertThat(langfuse.requests(SCORES))
                .filteredOn(r -> r.json().isArray())
                .hasSize(1);
        assertThat(langfuse.requests(SCORES))
                .filteredOn(r -> r.json().isObject())
                .hasSize(6);
        assertThat(reporter.getFailedItemCount()).isZero();
    }

    @Test
    void shouldSplitLargeRequests() {
        String large = "x".repeat(1_100_000);
        LangfuseReporter reporter = build(builder());

        report(
                reporter,
                IntStream.range(0, 7)
                        .mapToObj(i -> item(Example.of(i + large, "b"), EvalResult.success("a", 1, large)))
                        .toArray(ItemResult[]::new));

        assertThat(langfuse.spans()).hasSize(7);
        assertThat(langfuse.scores()).hasSize(14);
        assertThat(langfuse.requests).allMatch(request -> request.body().length() < 4_000_000);
    }

    @Test
    void shouldAcceptItemsFromSeveralThreadsAndRuns() throws Exception {
        LangfuseReporter reporter = build(builder());
        ExecutorService threads = Executors.newFixedThreadPool(8);
        List<String> expected = Collections.synchronizedList(new ArrayList<>());
        for (int t = 0; t < 8; t++) {
            int thread = t;
            threads.submit(() -> {
                RunHandle run = reporter.startRun("run " + thread, Map.of());
                for (int i = 0; i < 100; i++) {
                    reporter.reportItem(run, item(i));
                    expected.add(run.runId() + LangfusePayloads.itemId(item(i).example()));
                }
                reporter.completeRun(run, RunStatus.SUCCESS);
                reporter.flush();
            });
        }
        threads.shutdown();
        assertThat(threads.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        assertThat(langfuse.spans())
                .extracting(span ->
                        attribute(span, "langfuse.experiment.id") + attribute(span, "langfuse.experiment.item.id"))
                .containsExactlyInAnyOrderElementsOf(expected);
        assertThat(langfuse.requests(TRACES).size()).isLessThan(400);
    }

    @Test
    void shouldSendWhatIsLeftWhenItCloses() {
        LangfuseReporter reporter = build(builder());
        RunHandle run = reporter.startRun("qa", Map.of());
        reporter.reportItem(run, item(1));

        reporter.close();
        reporter.close();
        reporter.reportItem(run, item(2));
        reporter.completeRun(run, RunStatus.SUCCESS);
        reporter.flush();

        assertThat(langfuse.spans()).hasSize(1);
        assertThat(reporter.getFailedItemCount()).isEqualTo(1);
    }

    @Test
    void shouldKeepTheInterruptOfTheCaller() {
        LangfuseReporter reporter = build(builder());
        RunHandle run = reporter.startRun("qa", Map.of());
        Thread.currentThread().interrupt();

        reporter.reportItem(run, item(1));
        reporter.flush();

        assertThat(Thread.interrupted()).isTrue();
        reporter.flush();
        assertThat(langfuse.spans()).hasSize(1);
    }

    @Test
    void shouldReadTheVariablesOfTheLangfuseSdks() {
        Map<String, String> variables = new HashMap<>(Map.of(
                "LANGFUSE_PUBLIC_KEY",
                "pk-lf-1\n",
                "LANGFUSE_SECRET_KEY",
                SECRET,
                "LANGFUSE_HOST",
                langfuse.url() + "/",
                "LANGFUSE_TRACING_ENVIRONMENT",
                "nightly"));
        LangfuseReporter reporter = LangfuseReporter.fromEnvironment(variables::get);
        reporters.add(reporter);

        report(reporter, item(1));

        assertThat(attribute(langfuse.spans().get(0), "langfuse.environment")).isEqualTo("nightly");
        assertThat(langfuse.requests.get(0).headers().get("Authorization"))
                .containsExactly("Basic cGstbGYtMTpzay1sZi12ZXJ5LXNlY3JldA==");
        variables.remove("LANGFUSE_SECRET_KEY");
        assertThatThrownBy(() -> LangfuseReporter.fromEnvironment(variables::get))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("LANGFUSE_SECRET_KEY");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "localhost:3000", "ftp://host", "https://user:pass@host", "https://", "http://a b"})
    void shouldRejectAnAddressThatCannotWork(String url) {
        assertThatThrownBy(() -> builder().baseUrl(url).build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("baseUrl")
                .hasMessageNotContaining("pass@");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "Prod", "langfuse-ci", "a b"})
    void shouldRejectAnEnvironmentThatLangfuseWouldChange(String environment) {
        assertThatThrownBy(() -> builder().environment(environment).build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("environment");
    }

    @Test
    void shouldWorkWithAnEvaluatorThatThrows() {
        Evaluator broken = new Evaluator() {
            @Override
            public EvalResult evaluate(EvalTestCase testCase) {
                throw new IllegalStateException("no answer from the judge");
            }

            @Override
            public String name() {
                return "Judge";
            }

            @Override
            public double threshold() {
                return 0.5;
            }
        };

        Experiment.builder()
                .name("qa")
                .dataset(Dataset.builder().addExample(Example.of("a", "a")).build())
                .task(example -> Map.of("output", "a"))
                .evaluators(List.of(ExactMatchEvaluator.builder().build(), broken))
                .reporter(build(builder()))
                .build()
                .run();

        assertThat(attribute(langfuse.spans().get(0), "langfuse.observation.status_message"))
                .contains("Evaluator Judge threw", "no answer from the judge");
        assertThat(langfuse.scores()).hasSize(1);
    }

    /** slf4j-simple writes to the error output. */
    private static String captureLog(Runnable action) {
        PrintStream original = System.err;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        System.setErr(new PrintStream(output, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setErr(original);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
