package dev.dokimos.server.service;

import dev.dokimos.server.config.TraceProperties;
import dev.dokimos.server.dto.v1.TraceIngestResponse;
import dev.dokimos.server.dto.v1.otlp.OtlpExportTraceServiceRequest;
import dev.dokimos.server.entity.Project;
import dev.dokimos.server.entity.Trace;
import dev.dokimos.server.entity.TraceSpan;
import dev.dokimos.server.repository.ProjectRepository;
import dev.dokimos.server.repository.TraceRepository;
import dev.dokimos.server.service.OtlpTraceParser.ParsedSpan;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persists OTLP traces and enqueues online evaluations for matching spans. The parse and persist run in
 * one synchronous transaction per request, which is sufficient for v1.
 *
 * <p>For high ingest volume this is where an async write path would go: the controller would hand the
 * decoded request to a bounded queue and return immediately, a pool of writers would drain it, and
 * backpressure (a full queue) would surface as 429 to the client. The synchronous path is kept for v1
 * because it gives the caller an exact accepted/rejected count and the simplest failure semantics.
 */
@Service
public class TraceIngestService {

    private static final Logger LOGGER = LoggerFactory.getLogger(TraceIngestService.class);

    private final OtlpTraceParser parser;
    private final TraceRepository traceRepository;
    private final ProjectRepository projectRepository;
    private final TraceEvalEnqueuer evalEnqueuer;
    private final TraceProperties properties;

    public TraceIngestService(
            OtlpTraceParser parser,
            TraceRepository traceRepository,
            ProjectRepository projectRepository,
            TraceEvalEnqueuer evalEnqueuer,
            TraceProperties properties) {
        this.parser = parser;
        this.traceRepository = traceRepository;
        this.projectRepository = projectRepository;
        this.evalEnqueuer = evalEnqueuer;
        this.properties = properties;
    }

    /**
     * Parses, persists, and schedules online evals for an OTLP request. Malformed spans are skipped and
     * counted; a batch with rejected spans still succeeds. A span that is already stored counts as
     * accepted, but is not stored or scored again, so an exporter can safely resend a request.
     *
     * @param request the decoded OTLP request
     * @return the accepted/rejected span counts and the number of traces touched
     */
    @Transactional
    public TraceIngestResponse ingest(OtlpExportTraceServiceRequest request) {
        OtlpTraceParser.Result parsed = parser.parse(request);
        if (parsed.rejected() > 0) {
            LOGGER.warn("Skipped {} malformed span(s) during OTLP ingestion", parsed.rejected());
        }

        // Sorted, because every trace is locked: all requests must lock their traces in the same order.
        Map<String, List<ParsedSpan>> byTraceId = new TreeMap<>();
        for (ParsedSpan span : parsed.spans()) {
            byTraceId
                    .computeIfAbsent(span.traceId(), k -> new java.util.ArrayList<>())
                    .add(span);
        }

        Instant now = Instant.now();
        Instant expiresAt = now.plus(properties.getRetentionDays(), ChronoUnit.DAYS);
        for (Map.Entry<String, List<ParsedSpan>> entry : byTraceId.entrySet()) {
            Trace trace = persistTrace(entry.getKey(), entry.getValue(), now, expiresAt);
            evalEnqueuer.enqueueForTrace(trace);
        }

        return new TraceIngestResponse(parsed.spans().size(), parsed.rejected(), byTraceId.size());
    }

    private Trace persistTrace(String traceId, List<ParsedSpan> spans, Instant now, Instant expiresAt) {
        // A trace id may arrive across batches, also in parallel; its spans accumulate in one trace row.
        // The lock lets the code below see the spans of the other batches. A columnar replacement could
        // instead append.
        Trace trace = traceRepository.findOrCreateLocked(traceId, now, expiresAt);

        Project project = resolveProject(spans);
        if (project != null) {
            trace.setProjectId(project.getId());
            // Ingestion has no tenant-scoped principal, so the project is the only tenant signal.
            trace.setTenantId(project.getTenantId());
        }

        // Until the root arrives, the first span gives the trace its name.
        ParsedSpan root = findRoot(spans);
        if (root != null) {
            trace.setRootSpanName(root.name());
        } else if (trace.getRootSpanName() == null) {
            trace.setRootSpanName(spans.get(0).name());
        }
        trace.setStartTimeUnixNano(minStart(spans, trace.getStartTimeUnixNano()));
        trace.setEndTimeUnixNano(maxEnd(spans, trace.getEndTimeUnixNano()));

        Set<SpanKey> stored = trace.getSpans().stream().map(SpanKey::of).collect(Collectors.toSet());
        for (ParsedSpan parsed : spans) {
            if (!stored.add(SpanKey.of(parsed))) {
                continue;
            }
            TraceSpan span = new TraceSpan(parsed.traceId(), parsed.spanId(), parsed.name(), now);
            span.setTenantId(trace.getTenantId());
            span.setParentSpanId(parsed.parentSpanId());
            span.setKind(parsed.kind());
            span.setStatusCode(parsed.statusCode());
            span.setStartTimeUnixNano(parsed.startTimeUnixNano());
            span.setEndTimeUnixNano(parsed.endTimeUnixNano());
            span.setAttributes(parsed.attributes());
            span.setInputText(parsed.inputText());
            span.setOutputText(parsed.outputText());
            trace.addSpan(span);
        }
        trace.setSpanCount(trace.getSpans().size());
        return traceRepository.save(trace);
    }

    /**
     * Tells whether a span was sent before. The span id alone is not enough: a client span and a server
     * span can share one, and an application that sets its own ids can use one twice. An exporter that
     * sends a request again sends the same content.
     */
    private record SpanKey(
            String spanId,
            String parentSpanId,
            String kind,
            String name,
            String statusCode,
            Long start,
            Long end,
            String inputText,
            String outputText) {

        static SpanKey of(TraceSpan span) {
            return new SpanKey(
                    span.getSpanId(),
                    span.getParentSpanId(),
                    span.getKind(),
                    span.getName(),
                    span.getStatusCode(),
                    span.getStartTimeUnixNano(),
                    span.getEndTimeUnixNano(),
                    span.getInputText(),
                    span.getOutputText());
        }

        static SpanKey of(ParsedSpan span) {
            return new SpanKey(
                    span.spanId(),
                    span.parentSpanId(),
                    span.kind(),
                    span.name(),
                    span.statusCode(),
                    span.startTimeUnixNano(),
                    span.endTimeUnixNano(),
                    span.inputText(),
                    span.outputText());
        }
    }

    private Project resolveProject(List<ParsedSpan> spans) {
        for (ParsedSpan span : spans) {
            if (span.projectName() != null && !span.projectName().isBlank()) {
                // The soft project link is derived regardless of tenant, so the lookup is unrestricted.
                Optional<Project> project = projectRepository.findByName(
                        span.projectName(), dev.dokimos.server.tenant.TenantScope.unrestricted());
                if (project.isPresent()) {
                    return project.get();
                }
            }
        }
        return null;
    }

    private static ParsedSpan findRoot(List<ParsedSpan> spans) {
        for (ParsedSpan span : spans) {
            if (span.parentSpanId() == null) {
                return span;
            }
        }
        return null;
    }

    private static Long minStart(List<ParsedSpan> spans, Long current) {
        Long min = current;
        for (ParsedSpan span : spans) {
            Long start = span.startTimeUnixNano();
            if (start != null && (min == null || start < min)) {
                min = start;
            }
        }
        return min;
    }

    private static Long maxEnd(List<ParsedSpan> spans, Long current) {
        Long max = current;
        for (ParsedSpan span : spans) {
            Long end = span.endTimeUnixNano();
            if (end != null && (max == null || end > max)) {
                max = end;
            }
        }
        return max;
    }
}
