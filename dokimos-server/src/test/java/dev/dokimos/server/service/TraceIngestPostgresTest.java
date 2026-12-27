package dev.dokimos.server.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dokimos.server.config.TraceProperties;
import dev.dokimos.server.dto.v1.TraceIngestResponse;
import dev.dokimos.server.dto.v1.otlp.OtlpExportTraceServiceRequest;
import dev.dokimos.server.entity.LlmConnection;
import dev.dokimos.server.entity.Project;
import dev.dokimos.server.entity.Trace;
import dev.dokimos.server.entity.TraceEvalJob;
import dev.dokimos.server.entity.TraceEvalRule;
import dev.dokimos.server.entity.TraceMatchType;
import dev.dokimos.server.entity.TraceSpan;
import dev.dokimos.server.repository.LlmConnectionRepository;
import dev.dokimos.server.repository.ProjectRepository;
import dev.dokimos.server.repository.TraceEvalJobRepository;
import dev.dokimos.server.repository.TraceEvalRuleRepository;
import dev.dokimos.server.repository.TraceRepository;
import dev.dokimos.server.repository.TraceSpanRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Proves trace ingestion and online-eval enqueueing against a real PostgreSQL instance (Testcontainers)
 * with the production Flyway schema, including the JSONB attributes column and the foreign-key cascades
 * the retention sweeper relies on. Self-skips when Docker is unavailable so it stays safe in the normal
 * build, mirroring {@link RunServiceDedupPostgresTest}.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(TraceIngestPostgresTest.TestConfig.class)
class TraceIngestPostgresTest {

    @org.springframework.boot.test.context.TestConfiguration
    static class TestConfig {
        @org.springframework.context.annotation.Bean
        OtlpTraceParser otlpTraceParser() {
            return new OtlpTraceParser();
        }

        @org.springframework.context.annotation.Bean
        TraceEvalEnqueuer traceEvalEnqueuer(
                TraceEvalRuleRepository ruleRepository, TraceEvalJobRepository jobRepository) {
            return new TraceEvalEnqueuer(ruleRepository, jobRepository);
        }

        @org.springframework.context.annotation.Bean
        TraceProperties traceProperties() {
            return new TraceProperties();
        }

        @org.springframework.context.annotation.Bean
        TraceIngestService traceIngestService(
                OtlpTraceParser parser,
                TraceRepository traceRepository,
                ProjectRepository projectRepository,
                TraceEvalEnqueuer enqueuer,
                TraceProperties properties) {
            return new TraceIngestService(parser, traceRepository, projectRepository, enqueuer, properties);
        }

        @org.springframework.context.annotation.Bean
        TraceRetentionSweeper traceRetentionSweeper(TraceRepository traceRepository) {
            return new TraceRetentionSweeper(traceRepository);
        }
    }

    private static final int PARALLEL_REQUESTS = 8;

    private static final boolean DOCKER_AVAILABLE =
            DockerClientFactory.instance().isDockerAvailable();

    private static final PostgreSQLContainer postgres;

    static {
        if (DOCKER_AVAILABLE) {
            postgres = new PostgreSQLContainer("postgres:16-alpine");
            postgres.start();
            awaitConnectable(postgres);
        } else {
            postgres = null;
        }
    }

    private static void awaitConnectable(PostgreSQLContainer container) {
        org.postgresql.ds.PGSimpleDataSource ds = new org.postgresql.ds.PGSimpleDataSource();
        ds.setUrl(container.getJdbcUrl());
        ds.setUser(container.getUsername());
        ds.setPassword(container.getPassword());
        RuntimeException last = null;
        for (int attempt = 0; attempt < 30; attempt++) {
            try (java.sql.Connection ignored = ds.getConnection()) {
                return;
            } catch (Exception e) {
                last = new IllegalStateException("Postgres not yet connectable", e);
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting for Postgres", ie);
                }
            }
        }
        throw new IllegalStateException("Postgres did not become connectable in time", last);
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        if (!DOCKER_AVAILABLE) {
            return;
        }
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.flyway.enabled", () -> "true");
    }

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    private jakarta.persistence.EntityManager entityManager;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private TraceIngestService ingestService;

    @Autowired
    private TraceRetentionSweeper sweeper;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private LlmConnectionRepository connectionRepository;

    @Autowired
    private TraceEvalRuleRepository ruleRepository;

    @Autowired
    private TraceRepository traceRepository;

    @Autowired
    private TraceSpanRepository spanRepository;

    @Autowired
    private TraceEvalJobRepository jobRepository;

    @Test
    void ingestPersistsTraceAndEnqueuesMatchingEval() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres trace ingestion verification");

        Project project = projectRepository.save(new Project("checkout-" + UUID.randomUUID()));
        LlmConnection connection = new LlmConnection("conn-" + UUID.randomUUID(), "https://api.example.com", "gpt-4");
        connection.setCredentialRef("OPENAI_API_KEY");
        connection = connectionRepository.save(connection);
        ruleRepository.save(new TraceEvalRule(
                project.getId(),
                "answer-quality",
                TraceMatchType.SPAN_NAME,
                "llm.generate",
                connection,
                "judge",
                "is correct"));

        TraceIngestResponse response = ingestService.ingest(decode(otlpJson(project.getName())));

        assertThat(response.acceptedSpans()).isEqualTo(2);
        assertThat(response.rejectedSpans()).isEqualTo(1);
        assertThat(response.traces()).isEqualTo(1);

        Trace trace = traceRepository.findByTraceId("trace-abc").orElseThrow();
        assertThat(trace.getProjectId()).isEqualTo(project.getId());
        assertThat(spanRepository.findByTrace_IdOrderByStartTimeUnixNanoAsc(trace.getId()))
                .hasSize(2);

        List<TraceEvalJob> jobs = jobRepository.findByTracePk(trace.getId());
        assertThat(jobs).hasSize(1);
        assertThat(jobs.get(0).getEvaluatorName()).isEqualTo("judge");
    }

    /** An exporter sends a long trace in several requests. The rule has already matched a span of the first one. */
    @Test
    void acceptsMoreSpansOfATraceThatAlreadyHasAnEval() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres multi-request verification");

        Project project = projectRepository.save(new Project("batches-" + UUID.randomUUID()));
        LlmConnection connection = new LlmConnection("conn-" + UUID.randomUUID(), "https://api.example.com", "gpt-4");
        connection.setCredentialRef("OPENAI_API_KEY");
        connection = connectionRepository.save(connection);
        ruleRepository.save(new TraceEvalRule(
                project.getId(), "quality", TraceMatchType.SPAN_NAME, "chat", connection, "judge", "is correct"));

        for (String spanId : List.of("span-1", "span-2")) {
            ingestService.ingest(decode("""
                    {"resourceSpans": [{
                      "resource": {"attributes": [{"key": "dokimos.project", "value": {"stringValue": "%s"}}]},
                      "scopeSpans": [{"spans": [
                        {"traceId": "trace-batches", "spanId": "%s", "name": "chat",
                         "attributes": [{"key": "output", "value": {"stringValue": "4"}}]}
                      ]}]}]}""".formatted(project.getName(), spanId)));
            entityManager.flush();
            entityManager.clear();
        }

        Trace trace = traceRepository.findByTraceId("trace-batches").orElseThrow();
        assertThat(trace.getSpanCount()).isEqualTo(2);
        assertThat(jobRepository.findByTracePk(trace.getId()))
                .extracting(job -> job.getSpan().getSpanId())
                .containsExactlyInAnyOrder("span-1", "span-2");
    }

    @Test
    void storesGenAiMessagesWithACharacterThatPostgresRejects() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres message verification");

        ingestService.ingest(decode("""
                {"resourceSpans": [{"scopeSpans": [{"spans": [
                  {"traceId": "trace-nul", "spanId": "span-1", "name": "chat", "attributes": [
                    {"key": "gen_ai.output.messages", "value": {"stringValue":
                      "[{\\"role\\":\\"assistant\\",\\"parts\\":[{\\"type\\":\\"text\\",\\"content\\":\\"Pa\\\\u0000ris\\"}]}]"}}
                  ]}]}]}]}"""));
        entityManager.flush();
        entityManager.clear();

        Trace trace = traceRepository.findByTraceId("trace-nul").orElseThrow();
        assertThat(spanRepository.findByTrace_IdOrderByStartTimeUnixNanoAsc(trace.getId()))
                .singleElement()
                .extracting(span -> span.getOutputText())
                .isEqualTo("Paris");
    }

    @Test
    void sweeperDeletesExpiredTracesAndCascades() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres retention verification");

        Project project = projectRepository.save(new Project("expiry-" + UUID.randomUUID()));
        ingestService.ingest(decode(otlpJson(project.getName())));
        Trace trace = traceRepository.findByTraceId("trace-abc").orElseThrow();

        trace.setExpiresAt(Instant.now().minusSeconds(60));
        traceRepository.save(trace);

        sweeper.sweep();

        assertThat(traceRepository.findByTraceId("trace-abc")).isEmpty();
        assertThat(spanRepository.findByTrace_IdOrderByStartTimeUnixNanoAsc(trace.getId()))
                .isEmpty();
    }

    /** An exporter with several workers sends the spans of one new trace in parallel requests. */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void keepsEverySpanOfATraceThatArrivesInParallelRequests() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres parallel verification");

        Project project = projectWithRuleFor("chat");
        for (int round = 0; round < 10; round++) {
            String traceId = "trace-parallel-" + round;
            List<OtlpExportTraceServiceRequest> requests = new ArrayList<>();
            for (int i = 0; i < PARALLEL_REQUESTS; i++) {
                requests.add(decode(request(project, span(traceId, "span-" + i, "chat", null))));
            }

            List<TraceIngestResponse> responses = ingestInParallel(requests);

            assertThat(responses).extracting(TraceIngestResponse::acceptedSpans).containsOnly(1);
            Trace trace = traceRepository.findByTraceId(traceId).orElseThrow();
            assertThat(trace.getSpanCount()).isEqualTo(PARALLEL_REQUESTS);
            assertThat(spanRepository.findByTrace_IdOrderByStartTimeUnixNanoAsc(trace.getId()))
                    .hasSize(PARALLEL_REQUESTS);
            assertThat(jobRepository.findByTracePk(trace.getId())).hasSize(PARALLEL_REQUESTS);
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void parallelRequestsWithTheSameTracesInAnotherOrderDoNotDeadlock() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres deadlock verification");

        Project project = projectWithRuleFor("chat");
        for (int round = 0; round < 10; round++) {
            String first = "trace-order-a-" + round;
            String second = "trace-order-b-" + round;
            List<OtlpExportTraceServiceRequest> requests = new ArrayList<>();
            for (int i = 0; i < PARALLEL_REQUESTS; i++) {
                String spanOfFirst = span(first, "span-" + i, "chat", null);
                String spanOfSecond = span(second, "span-" + i, "chat", null);
                requests.add(decode(
                        i % 2 == 0
                                ? request(project, spanOfFirst, spanOfSecond)
                                : request(project, spanOfSecond, spanOfFirst)));
            }

            ingestInParallel(requests);

            for (String traceId : List.of(first, second)) {
                assertThat(traceRepository.findByTraceId(traceId).orElseThrow().getSpanCount())
                        .isEqualTo(PARALLEL_REQUESTS);
            }
        }
    }

    /** An exporter sends a request again when it did not get the response. */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void storesAndScoresASpanOnceWhenTheRequestIsSentAgain() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres resend verification");

        Project project = projectWithRuleFor("chat");
        OtlpExportTraceServiceRequest request = decode(request(
                project,
                span("trace-resend", "span-1", "chat", null),
                span("trace-resend", "span-2", "chat", "span-1"),
                span("trace-resend", "span-2", "chat", "span-1")));

        ingestInParallel(List.of(request, request, request, request));
        TraceIngestResponse again = ingestService.ingest(request);

        assertThat(again.acceptedSpans()).isEqualTo(3);
        Trace trace = traceRepository.findByTraceId("trace-resend").orElseThrow();
        assertThat(trace.getSpanCount()).isEqualTo(2);
        assertThat(spanRepository.findByTrace_IdOrderByStartTimeUnixNanoAsc(trace.getId()))
                .extracting(span -> span.getSpanId())
                .containsExactlyInAnyOrder("span-1", "span-2");
        assertThat(jobRepository.findByTracePk(trace.getId())).hasSize(2);
    }

    /** PostgreSQL stores half of an emoji as a question mark. */
    @Test
    void recognizesASpanAgainWhenItsTextEndsInHalfAnEmoji() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres text verification");

        Project project = projectWithRuleFor("chat");
        String output = span("trace-emoji", "span-1", "chat", null).replace("\"4\"", "\"hi \\ud83d\"");
        String message =
                "[{\\\"role\\\":\\\"assistant\\\",\\\"parts\\\":[{\\\"type\\\":\\\"text\\\",\\\"content\\\":\\\"hi \\\\ud83d\\\"}]}]";
        String messages = span("trace-emoji", "span-2", "chat", null)
                .replace("\"output\"", "\"gen_ai.output.messages\"")
                .replace("\"4\"", "\"" + message + "\"");
        for (int i = 0; i < 2; i++) {
            ingestService.ingest(decode(request(project, output, messages)));
            entityManager.flush();
            entityManager.clear();
        }

        assertThat(traceRepository.findByTraceId("trace-emoji").orElseThrow().getSpans())
                .extracting(TraceSpan::getOutputText)
                .containsExactly("hi ?", "hi ?");
    }

    /** A client span and a server span can share one ID, as in Zipkin. Neither may be dropped. */
    @Test
    void keepsDifferentSpansThatShareAnId() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres shared ID verification");

        Project project = projectWithRuleFor("chat");
        ingestService.ingest(decode(request(
                project,
                span("trace-shared", "span-1", "call", null).replaceFirst("\\{", "{\"kind\": \"CLIENT\", "),
                span("trace-shared", "span-1", "call", null).replaceFirst("\\{", "{\"kind\": \"SERVER\", "),
                span("trace-shared", "span-1", "other", null),
                span("trace-shared", "span-1", "other", null).replace("\"4\"", "\"5\""))));

        assertThat(traceRepository.findByTraceId("trace-shared").orElseThrow().getSpanCount())
                .isEqualTo(4);
    }

    @Test
    void doesNotWriteStoredSpansAgain() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres update verification");

        Project project = projectWithRuleFor("chat");
        Statistics statistics = entityManager
                .getEntityManagerFactory()
                .unwrap(SessionFactory.class)
                .getStatistics();
        statistics.setStatisticsEnabled(true);
        long updatesBefore =
                statistics.getEntityStatistics(TraceSpan.class.getName()).getUpdateCount();

        String[] spans = new String[5];
        for (int i = 0; i < spans.length; i++) {
            spans[i] = span("trace-update-" + i, "span-1", "chat", null)
                    .replace("[{", "[{\"key\": \"gen_ai.usage.input_tokens\", \"value\": {\"intValue\": \"12\"}}, {");
        }
        ingestService.ingest(decode(request(project, spans)));
        entityManager.flush();

        assertThat(statistics.getEntityStatistics(TraceSpan.class.getName()).getUpdateCount())
                .isEqualTo(updatesBefore);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void sweeperSkipsAnExpiredTraceThatARequestHasLocked() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres sweep verification");

        Instant past = Instant.now().minusSeconds(60);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        for (String traceId : List.of("trace-sweep-locked", "trace-sweep-free")) {
            transaction.executeWithoutResult(status -> traceRepository.findOrCreateLocked(traceId, past, past));
        }

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            transaction.executeWithoutResult(status -> {
                traceRepository.findOrCreateLocked(
                        "trace-sweep-locked", past, Instant.now().plusSeconds(60));
                assertThat(executor.submit(() -> sweeper.sweep())).succeedsWithin(Duration.ofSeconds(10));
            });
        } finally {
            executor.shutdownNow();
        }

        assertThat(traceRepository.findByTraceId("trace-sweep-locked")).isPresent();
        assertThat(traceRepository.findByTraceId("trace-sweep-free")).isEmpty();
    }

    @Test
    void storesTheOtherSpansWhenOneHasValuesThatDoNotFit() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres value verification");

        Project project = projectWithRuleFor("chat");
        TraceIngestResponse response = ingestService.ingest(decode(request(
                project,
                span("trace-values", "span-1", "chat", null),
                span("trace-values", "s".repeat(33), "chat", null),
                span("trace-values", "span-2", "n".repeat(600), null),
                span("trace-values", "span-3", "a\\u0000b", null).replace("\"4\"", "\"4\\u0000\""))));
        entityManager.flush();

        assertThat(response.acceptedSpans()).isEqualTo(3);
        assertThat(response.rejectedSpans()).isEqualTo(1);
        assertThat(traceRepository.findByTraceId("trace-values").orElseThrow().getSpans())
                .extracting(TraceSpan::getName)
                .containsExactlyInAnyOrder("chat", "n".repeat(512), "ab");
    }

    @Test
    void laterRequestDoesNotReplaceTheNameOfTheRootSpan() throws Exception {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres root name verification");

        Project project = projectWithRuleFor("chat");
        ingestService.ingest(decode(request(project, span("trace-root", "span-2", "early child", "span-1"))));
        assertThat(traceRepository.findByTraceId("trace-root").orElseThrow().getRootSpanName())
                .isEqualTo("early child");

        ingestService.ingest(decode(request(project, span("trace-root", "span-1", "root", null))));
        ingestService.ingest(decode(request(project, span("trace-root", "span-3", "late child", "span-1"))));

        assertThat(traceRepository.findByTraceId("trace-root").orElseThrow().getRootSpanName())
                .isEqualTo("root");
    }

    private Project projectWithRuleFor(String spanName) {
        Project project = projectRepository.save(new Project("project-" + UUID.randomUUID()));
        LlmConnection connection = new LlmConnection("conn-" + UUID.randomUUID(), "https://api.example.com", "gpt-4");
        connection.setCredentialRef("OPENAI_API_KEY");
        connection = connectionRepository.save(connection);
        ruleRepository.save(new TraceEvalRule(
                project.getId(), "quality", TraceMatchType.SPAN_NAME, spanName, connection, "judge", "is correct"));
        return project;
    }

    /** Starts all requests at the same moment and fails if one of them fails. */
    private List<TraceIngestResponse> ingestInParallel(List<OtlpExportTraceServiceRequest> requests) throws Exception {
        CyclicBarrier start = new CyclicBarrier(requests.size());
        ExecutorService executor = Executors.newFixedThreadPool(requests.size());
        try {
            List<Future<TraceIngestResponse>> futures = new ArrayList<>();
            for (OtlpExportTraceServiceRequest request : requests) {
                futures.add(executor.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    return ingestService.ingest(request);
                }));
            }
            List<TraceIngestResponse> responses = new ArrayList<>();
            for (Future<TraceIngestResponse> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            executor.shutdownNow();
        }
    }

    private static String span(String traceId, String spanId, String name, String parentSpanId) {
        return """
                {"traceId": "%s", "spanId": "%s", "name": "%s", "parentSpanId": "%s",
                 "startTimeUnixNano": "1700000000000000000", "endTimeUnixNano": "1700000001000000000",
                 "attributes": [{"key": "output", "value": {"stringValue": "4"}}]}""".formatted(traceId, spanId, name, parentSpanId == null ? "" : parentSpanId);
    }

    private static String request(Project project, String... spans) {
        return """
                {"resourceSpans": [{
                  "resource": {"attributes": [{"key": "dokimos.project", "value": {"stringValue": "%s"}}]},
                  "scopeSpans": [{"spans": [%s]}]}]}""".formatted(project.getName(), String.join(",", spans));
    }

    private OtlpExportTraceServiceRequest decode(String json) throws Exception {
        return objectMapper.readValue(json, OtlpExportTraceServiceRequest.class);
    }

    private String otlpJson(String projectName) {
        return """
                {
                  "resourceSpans": [{
                    "resource": {"attributes": [{"key": "dokimos.project", "value": {"stringValue": "%s"}}]},
                    "scopeSpans": [{
                      "spans": [
                        {
                          "traceId": "trace-abc",
                          "spanId": "span-1",
                          "name": "llm.generate",
                          "startTimeUnixNano": "1700000000000000000",
                          "endTimeUnixNano": "1700000001000000000",
                          "attributes": [
                            {"key": "input", "value": {"stringValue": "what is 2+2"}},
                            {"key": "output", "value": {"stringValue": "4"}}
                          ]
                        },
                        {
                          "traceId": "trace-abc",
                          "spanId": "span-2",
                          "parentSpanId": "span-1",
                          "name": "db.query",
                          "attributes": [{"key": "rows", "value": {"intValue": "3"}}]
                        },
                        {"spanId": "no-trace", "name": "broken"}
                      ]
                    }]
                  }]
                }
                """.formatted(projectName);
    }
}
