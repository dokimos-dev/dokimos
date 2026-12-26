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
import dev.dokimos.langfuse.LangfuseClient.Response;
import dev.dokimos.langfuse.LangfusePayloads.Content;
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
import java.util.function.Function;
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

    private static String itemId(Example example) {
        return LangfusePayloads.itemId(example, new Content(true, null));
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
        assertThat(reporter.getUndeliveredItemCount()).isZero();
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
    void shouldNotGiveTwoItemsTheSameId() {
        List<ItemResult> items = new ArrayList<>();
        for (String id : List.of("a", "a", "a-2", "a", "a-2")) {
            items.add(
                    item(Example.builder().input("input", "x").datasetItemId(id).build()));
        }

        report(build(builder()), items.toArray(ItemResult[]::new));

        assertThat(langfuse.spans())
                .extracting(span -> attribute(span, "langfuse.experiment.item.id"))
                .startsWith("a", "a-2")
                .doesNotHaveDuplicates();
    }

    @Test
    void shouldLeaveOutMetricsThatMakeNoSense() {
        ItemResult item = new ItemResult(
                Example.of("a", "b"), Map.of("output", "b"), List.of(), new CallMetrics(-1, -2, -0.5, -100L));

        report(build(builder()), item);

        JsonNode span = langfuse.spans().get(0);
        assertThat(attribute(span, "langfuse.observation.usage_details")).isNull();
        assertThat(attribute(span, "langfuse.observation.cost_details")).isNull();
        assertThat(span.path("startTimeUnixNano")).isEqualTo(span.path("endTimeUnixNano"));
    }

    @Test
    void shouldGiveEqualInputsTheSameIdInAnyOrder() {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("a", Map.of("x", 1, "y", 2, "z", Set.of("p", "q", "r")));
        first.put("b", "text");
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("b", "text");
        second.put("a", new TreeMap<>(Map.of("z", new HashSet<>(List.of("r", "q", "p")), "y", 2, "x", 1)));

        assertThat(itemId(new Example(first, null, null)))
                .isEqualTo(itemId(new Example(second, Map.of("output", "other"), null)))
                .isNotEqualTo(itemId(Example.of("text", "")));
        // Another version of this module must give the same id.
        assertThat(itemId(Example.of("What is 2+2?", "4"))).isEqualTo("5b639dfc21f930c726bef5f3fa836b74");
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
        assertThat(reporter.getUndeliveredItemCount()).isZero();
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
    void shouldRedactEachText() {
        LangfuseReporter reporter = build(builder().redact(text -> text.replace("PRIVATE", "***")));
        RunHandle run = reporter.startRun("qa", Map.of("author", "PRIVATE"));
        ItemResult original = new ItemResult(
                Example.builder()
                        .input("question", "Who is PRIVATE?")
                        .input("PRIVATE", true)
                        .input("number", 7)
                        .metadata("customer", List.of("PRIVATE"))
                        .build(),
                Map.of("output", "I know PRIVATE"),
                List.of(new EvalResult("Judge", 0.5, 0.5, true, "It says PRIVATE", Map.of("quote", "PRIVATE"))),
                new CallMetrics(1, 2, null, null),
                List.of(ItemError.ofEvaluator("Other", new IllegalStateException("PRIVATE is missing"))));

        reporter.reportItem(run, original);
        reporter.completeRun(run, RunStatus.SUCCESS);
        reporter.flush();

        assertThat(langfuse.requests).hasSize(2).noneMatch(request -> request.body()
                .contains("PRIVATE"));
        JsonNode span = langfuse.spans().get(0);
        assertThat(attribute(span, "langfuse.observation.input"))
                .isEqualTo("{\"***\":true,\"number\":7,\"question\":\"Who is ***?\"}");
        assertThat(attribute(span, "langfuse.observation.output")).isEqualTo("I know ***");
        assertThat(attribute(span, "langfuse.experiment.item.expected_output")).isNull();
        assertThat(attribute(span, "langfuse.experiment.item.metadata")).isEqualTo("{\"customer\":[\"***\"]}");
        assertThat(attribute(span, "langfuse.experiment.metadata")).isEqualTo("{\"author\":\"***\"}");
        assertThat(attribute(span, "langfuse.observation.status_message")).endsWith(": *** is missing");
        assertThat(langfuse.scores().get(0).path("comment").asText()).isEqualTo("It says ***");
        // The hash of the original input would let someone check a guess.
        assertThat(attribute(span, "langfuse.experiment.item.id"))
                .isNotEqualTo(itemId(original.example()))
                .isEqualTo(
                        itemId(new Example(Map.of("***", true, "question", "Who is ***?", "number", 7), null, null)));
        assertThat(original.actualOutputs()).containsEntry("output", "I know PRIVATE");
    }

    @Test
    void shouldKeepTheDatasetItemIdWhenItRedacts() {
        LangfuseReporter reporter = build(builder().redact(text -> "***"));

        report(
                reporter,
                item(Example.builder().input("input", "a").datasetItemId("lf-1").build()),
                item(Example.of("b", "b")),
                item(Example.of("c", "c")));

        List<String> ids = langfuse.spans().stream()
                .map(span -> attribute(span, "langfuse.experiment.item.id"))
                .toList();
        assertThat(ids).startsWith("lf-1").hasSize(3).doesNotHaveDuplicates();
    }

    @Test
    void shouldPassOnAnErrorOfTheJvm() {
        LangfuseReporter reporter = build(builder().redact(text -> {
            throw new OutOfMemoryError("test");
        }));
        RunHandle run = reporter.startRun("qa", Map.of());

        assertThatThrownBy(() -> reporter.reportItem(run, item(1))).isInstanceOf(OutOfMemoryError.class);
    }

    @Test
    void shouldNotSendAnItemThatCouldNotBeRedacted() {
        LangfuseReporter reporter = build(builder().redact(text -> {
            switch (text) {
                case "error" -> throw new StackOverflowError("PRIVATE");
                case "exception" -> throw new IllegalStateException("PRIVATE");
                case "null" -> {
                    return null;
                }
                default -> {
                    return text;
                }
            }
        }));

        String log = captureLog(() -> assertThat(Experiment.builder()
                        .name("qa")
                        .dataset(Dataset.builder()
                                .addExample(Example.of("error", "a"))
                                .addExample(Example.of("exception", "a"))
                                .addExample(Example.of("null", "a"))
                                .addExample(Example.of("fine", "fine"))
                                .build())
                        .task(example -> Map.of("output", example.input()))
                        .evaluator(ExactMatchEvaluator.builder().build())
                        .reporter(reporter)
                        .build()
                        .run()
                        .totalCount())
                .isEqualTo(4));

        assertThat(langfuse.spans())
                .extracting(span -> attribute(span, "langfuse.observation.input"))
                .containsExactly("fine");
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(3);
        assertThat(log).doesNotContain("PRIVATE").contains("3 of 4 items were not sent completely");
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
        assertThat(reporter.getUndeliveredItemCount()).isZero();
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
        langfuse.answers = request -> new Answer(
                status,
                "Invalid credentials "
                        + request.headers().get("Authorization").get(0).substring("Basic ".length()) + " " + SECRET);
        LangfuseReporter reporter = build(builder().batchWait(Duration.ofSeconds(5)));

        String log = captureLog(() -> report(reporter, item(1), item(2)));

        assertThat(langfuse.requests).hasSize(1);
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(2);
        assertThat(log)
                .contains("Could not send 2 items to Langfuse: HTTP " + status, "Invalid credentials *** ***")
                .doesNotContain(SECRET)
                .doesNotContain("cGstbGYtMTpzay1sZi12ZXJ5LXNlY3JldA");
    }

    @Test
    void shouldLimitAndIncreaseTheWaitBetweenRetries() {
        assertThat(LangfuseClient.retryAfterMs("5")).isEqualTo(5_000);
        assertThat(LangfuseClient.retryAfterMs("86400")).isEqualTo(60_000);
        assertThat(LangfuseClient.retryAfterMs("-5")).isZero();
        assertThat(LangfuseClient.retryAfterMs("99999999999999999999")).isZero();
        assertThat(LangfuseClient.retryAfterMs("Wed, 21 Oct 2026 07:28:00 GMT")).isZero();
        assertThat(LangfuseClient.retryAfterMs("")).isZero();

        langfuse.answers = request -> new Answer(503, "");
        long start = System.nanoTime();
        report(build(builder().firstRetryWait(Duration.ofMillis(40))), item(1));

        // 40 + 80 + 160 + 320 + 640. Without the increase it would be 200.
        assertThat(langfuse.requests).hasSize(6);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThan(Duration.ofMillis(1_200));
    }

    @Test
    void shouldWaitForLangfuseBeyondTheBudgetAndAfterAnOutage() {
        langfuse.answers = request -> new Answer(503, "");
        LangfuseReporter reporter = build(builder().retryBudget(Duration.ZERO));
        report(reporter, item(1));
        int before = langfuse.requests.size();
        AtomicInteger calls = new AtomicInteger();
        langfuse.answers = request -> calls.incrementAndGet() == 1
                ? new Answer(429, "", Map.of("Retry-After", "1"), 0)
                : FakeLangfuse.accept(request);

        report(reporter, item(2));

        assertThat(langfuse.requests).hasSize(before + 3);
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 500})
    void shouldCountTheItemsWithoutTheirScores(int status) {
        langfuse.answers =
                request -> request.path().equals(SCORES) ? new Answer(status, "") : FakeLangfuse.accept(request);
        LangfuseReporter reporter = build(builder().batchWait(Duration.ofSeconds(5)));

        String log = captureLog(() -> report(reporter, item(1), item(2), item(Example.of("no scores", "a"))));

        assertThat(langfuse.spans()).hasSize(3);
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(2);
        assertThat(log).contains("Could not send 4 scores", "2 of 3 items were not sent completely");
    }

    @Test
    void shouldNotWaitForResultsThatWereReportedLater() throws Exception {
        CountDownLatch firstSent = new CountDownLatch(1);
        CountDownLatch open = new CountDownLatch(1);
        langfuse.answers = request -> {
            if (request.body().contains("later")) {
                await(open);
            }
            return FakeLangfuse.accept(request);
        };
        LangfuseReporter reporter = build(builder().flushTimeout(Duration.ofSeconds(15)));
        RunHandle small = reporter.startRun("small", Map.of());
        RunHandle large = reporter.startRun("large", Map.of());
        reporter.reportItem(small, item(1));
        reporter.completeRun(small, RunStatus.SUCCESS);
        Thread other = new Thread(() -> {
            await(firstSent);
            for (int i = 0; i < 200; i++) {
                reporter.reportItem(large, item(Example.of("later " + i, "a")));
            }
        });
        other.start();
        langfuse.answers = andThen(langfuse.answers, firstSent::countDown);
        long start = System.nanoTime();

        reporter.flush();
        other.join();
        // Everything that is queued now waits for the server, but the first run is already done.
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        assertThat(langfuse.scores()).hasSizeGreaterThanOrEqualTo(2);
        open.countDown();
    }

    @Test
    void shouldStopRetryingAfterTheBudget() {
        langfuse.answers = request -> new Answer(503, "");
        LangfuseReporter reporter =
                build(builder().firstRetryWait(Duration.ofMillis(200)).retryBudget(Duration.ofMillis(500)));

        report(reporter, item(1));

        assertThat(langfuse.requests).hasSizeBetween(1, 2);
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(1);
    }

    @Test
    void shouldNotFollowARedirectWithTheKeys() {
        try (FakeLangfuse other = new FakeLangfuse()) {
            langfuse.answers = request -> new Answer(308, "", Map.of("Location", other.url() + request.path()), 0);
            LangfuseReporter reporter = build(builder());

            String log = captureLog(() -> report(reporter, item(1)));

            assertThat(other.requests).isEmpty();
            assertThat(reporter.getUndeliveredItemCount()).isEqualTo(1);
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
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(1000);
    }

    @Test
    void shouldRecoverAfterAnOutage() {
        langfuse.answers = request -> new Answer(503, "");
        LangfuseReporter reporter = build(builder());
        report(reporter, item(1));
        assertThat(langfuse.requests).hasSize(6);
        report(reporter, item(2));
        assertThat(langfuse.requests).hasSize(7);
        langfuse.answers = FakeLangfuse::accept;

        report(reporter, item(3));

        assertThat(langfuse.scores()).hasSize(2);
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(2);
    }

    @Test
    void shouldCountTheItemsThatAreStillOnTheirWay() {
        CountDownLatch open = new CountDownLatch(1);
        langfuse.answers = request -> {
            await(open);
            return FakeLangfuse.accept(request);
        };
        LangfuseReporter reporter = build(builder().flushTimeout(Duration.ofMillis(300)));
        long start = System.nanoTime();

        String log = captureLog(() -> report(reporter, item(1), item(2)));

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(2);
        assertThat(log).contains("did not accept all results within 300 ms");

        open.countDown();
        for (int i = 0; i < 100 && reporter.getUndeliveredItemCount() > 0; i++) {
            reporter.flush();
        }
        assertThat(reporter.getUndeliveredItemCount()).isZero();
    }

    @Test
    void shouldNotCountAnItemTwiceWhenItClosesDuringASend() {
        langfuse.answers = request ->
                request.path().equals(TRACES) ? FakeLangfuse.accept(request) : new Answer(202, "{}", Map.of(), 20_000);
        LangfuseReporter reporter = build(builder().flushTimeout(Duration.ofSeconds(1)));

        long start = System.nanoTime();
        String log = captureLog(() -> {
            report(reporter, item(1));
            reporter.close();
        });

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(1);
        assertThat(log).contains("did not confirm 1 items before the reporter was closed");
    }

    @Test
    void shouldDropAnItemThatArrivesWhileItCloses() {
        LangfuseReporter[] holder = new LangfuseReporter[1];
        LangfuseReporter reporter =
                build(builder().flushTimeout(Duration.ofSeconds(20)).redact(text -> {
                    holder[0].close();
                    return text;
                }));
        holder[0] = reporter;
        long start = System.nanoTime();

        report(reporter, item(1));

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(1);
    }

    @Test
    void shouldContinueAfterABodyThatNeverEnds() {
        AtomicInteger calls = new AtomicInteger();
        langfuse.answers = request -> calls.incrementAndGet() == 1
                ? new Answer(200, "{}", Map.of("X-Stall", "true"), 0)
                : FakeLangfuse.accept(request);
        LangfuseReporter reporter = build(builder().requestTimeout(Duration.ofSeconds(1)));

        report(reporter, item(1));

        assertThat(langfuse.requests(TRACES)).hasSize(2);
        assertThat(reporter.getUndeliveredItemCount()).isZero();
    }

    @Test
    void shouldContinueAfterAnUnexpectedError() {
        AtomicInteger calls = new AtomicInteger();
        LangfuseClient broken =
                new LangfuseClient(
                        "http://localhost", "pk", "sk", Duration.ZERO.plusSeconds(1), Duration.ZERO, Duration.ZERO) {
                    @Override
                    Response post(String path, String json) {
                        if (calls.incrementAndGet() == 1) {
                            throw new IllegalArgumentException("unexpected");
                        }
                        return new Response(200, "{}");
                    }
                };
        LangfuseReporter reporter = build(builder().client(broken));

        report(reporter, item(1));
        report(reporter, item(2));

        assertThat(calls).hasValue(3);
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(1);
    }

    @Test
    void shouldNotKeepTheJvmAlive() {
        build(builder());

        assertThat(Thread.getAllStackTraces().keySet())
                .filteredOn(thread -> thread.getName().equals("dokimos-langfuse-reporter"))
                .isNotEmpty()
                .allMatch(Thread::isDaemon);
    }

    @Test
    void shouldRepeatARequestThatTimedOut() {
        AtomicInteger calls = new AtomicInteger();
        langfuse.answers = request ->
                calls.incrementAndGet() == 1 ? new Answer(200, "{}", Map.of(), 4_000) : FakeLangfuse.accept(request);
        LangfuseReporter reporter = build(builder().requestTimeout(Duration.ofSeconds(2)));

        report(reporter, item(1));

        assertThat(langfuse.requests(TRACES)).hasSize(2);
        assertThat(reporter.getUndeliveredItemCount()).isZero();
    }

    @Test
    void shouldWaitForSpaceOnlyOncePerOutage() {
        // Each dropped batch makes some space, which must not start the wait again.
        langfuse.answers = request -> new Answer(503, "", Map.of(), 150);
        LangfuseReporter reporter = build(
                builder().queueCapacity(50).batchWait(Duration.ofMillis(1)).flushTimeout(Duration.ofSeconds(1)));
        RunHandle run = reporter.startRun("qa", Map.of());
        long start = System.nanoTime();

        for (int i = 0; i < 5_000; i++) {
            reporter.reportItem(run, item(i));
        }

        // 100 batches of 150 ms would be 15 seconds.
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(6));
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(5_000);
    }

    @Test
    void shouldWaitForSpaceWhenLangfuseIsOnlySlow() {
        langfuse.answers = request -> {
            Answer answer = FakeLangfuse.accept(request);
            return new Answer(answer.status(), answer.body(), Map.of(), 60);
        };
        // Takes about three times as long as the timeout, but no single wait does.
        LangfuseReporter reporter = build(
                builder().queueCapacity(10).batchWait(Duration.ofMillis(1)).flushTimeout(Duration.ofSeconds(1)));

        report(
                reporter,
                IntStream.range(0, 1_000).mapToObj(LangfuseReporterTest::item).toArray(ItemResult[]::new));

        assertThat(reporter.getUndeliveredItemCount()).isZero();
        assertThat(langfuse.spans()).hasSize(1_000);
    }

    @Test
    void shouldNotSayThatAConfirmedItemIsMissing() {
        langfuse.answers = request -> request.body().contains("run_status")
                ? new Answer(202, "{}", Map.of(), 20_000)
                : FakeLangfuse.accept(request);
        LangfuseReporter reporter = build(builder().flushTimeout(Duration.ofSeconds(1)));
        RunHandle run = reporter.startRun("qa", Map.of());

        String log = captureLog(() -> {
            reporter.reportItem(run, item(1));
            reporter.completeRun(run, RunStatus.FAILED);
            reporter.close();
        });

        assertThat(reporter.getUndeliveredItemCount()).isZero();
        assertThat(log).doesNotContain("did not confirm");
    }

    @Test
    void shouldNotWaitForeverWhenTheQueueIsFull() throws Exception {
        CountDownLatch open = new CountDownLatch(1);
        langfuse.answers = request -> {
            await(open);
            return FakeLangfuse.accept(request);
        };
        LangfuseReporter reporter = build(builder().queueCapacity(1).flushTimeout(Duration.ofMillis(500)));
        RunHandle run = reporter.startRun("qa", Map.of());
        long start = System.nanoTime();

        for (int i = 0; i < 1000; i++) {
            reporter.reportItem(run, item(i));
        }

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(1000);
        open.countDown();
        for (int i = 0; i < 40 && langfuse.spans().size() + reporter.getUndeliveredItemCount() != 1000; i++) {
            reporter.flush();
        }
        assertThat(langfuse.spans()).isNotEmpty();
        assertThat(reporter.getUndeliveredItemCount())
                .isPositive()
                .isEqualTo(1000 - langfuse.spans().size());
    }

    @Test
    void shouldNoticeWhenLangfuseRejectsAPart() {
        langfuse.answers = request -> request.path().equals(TRACES)
                ? new Answer(200, "{\"partialSuccess\":{\"rejectedSpans\":\"1\",\"errorMessage\":\"too old\"}}")
                : new Answer(207, "{\"accepted\":3,\"rejected\":1,\"errors\":[{\"message\":\"bad name\"}]}");
        LangfuseReporter reporter = build(builder().batchWait(Duration.ofSeconds(5)));

        String log = captureLog(() -> report(reporter, item(1), item(2)));

        assertThat(langfuse.requests).hasSize(2);
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(2);
        assertThat(log)
                .contains("Langfuse rejected 1 of 2 items: too old")
                .contains("Langfuse rejected 1 of 4 scores")
                .contains("bad name");
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 413})
    void shouldSendTheOtherItemsWhenOneIsNotAccepted(int status) {
        langfuse.answers =
                request -> request.path().equals(TRACES) && request.body().contains("question 3")
                        ? new Answer(status, "")
                        : FakeLangfuse.accept(request);
        LangfuseReporter reporter = build(builder().batchWait(Duration.ofSeconds(5)));

        report(
                reporter,
                IntStream.range(0, 8).mapToObj(LangfuseReporterTest::item).toArray(ItemResult[]::new));

        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(1);
        assertThat(langfuse.scores()).hasSize(14);
    }

    @Test
    void shouldSplitScoresThatAreTooLargeTogether() {
        langfuse.answers =
                request -> request.path().equals(SCORES) && request.json().size() > 3
                        ? new Answer(413, "")
                        : FakeLangfuse.accept(request);
        LangfuseReporter reporter = build(builder().batchWait(Duration.ofSeconds(5)));

        report(
                reporter,
                IntStream.range(0, 8).mapToObj(LangfuseReporterTest::item).toArray(ItemResult[]::new));

        assertThat(langfuse.requests(SCORES).stream()
                        .map(FakeLangfuse.Request::json)
                        .filter(scores -> scores.size() <= 3)
                        .mapToInt(JsonNode::size)
                        .sum())
                .isEqualTo(16);
        assertThat(reporter.getUndeliveredItemCount()).isZero();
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
        assertThat(reporter.getUndeliveredItemCount()).isZero();
    }

    @Test
    void shouldSplitLargeRequests() {
        // Three bytes per character, and Langfuse counts bytes.
        String large = "\u20ac".repeat(400_000);
        LangfuseReporter reporter = build(builder().batchWait(Duration.ofSeconds(5)));

        report(
                reporter,
                IntStream.range(0, 7)
                        .mapToObj(i -> item(Example.of(i + large, "b"), EvalResult.success("a", 1, large)))
                        .toArray(ItemResult[]::new));

        assertThat(langfuse.spans()).hasSize(7);
        assertThat(langfuse.scores()).hasSize(14);
        assertThat(langfuse.requests)
                .allMatch(request -> request.body().getBytes(StandardCharsets.UTF_8).length < 4_000_000);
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
                    expected.add(run.runId() + itemId(item(i).example()));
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
        assertThat(reporter.getUndeliveredItemCount()).isEqualTo(1);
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

    private static Function<FakeLangfuse.Request, Answer> andThen(
            Function<FakeLangfuse.Request, Answer> answers, Runnable action) {
        return request -> {
            Answer answer = answers.apply(request);
            action.run();
            return answer;
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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
