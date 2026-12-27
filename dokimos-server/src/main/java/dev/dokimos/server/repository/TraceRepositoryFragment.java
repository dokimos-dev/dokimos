package dev.dokimos.server.repository;

import dev.dokimos.server.entity.Trace;
import dev.dokimos.server.tenant.ScopedRepository;
import dev.dokimos.server.tenant.TenantScope;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

/** Entity-specific scoped finders for {@link Trace} plus the unrestricted ingestion and sweeper paths. */
public interface TraceRepositoryFragment extends ScopedRepository<Trace> {

    /**
     * Looks up a trace by its OTLP trace id regardless of tenant. Ingestion reuses an existing trace row
     * so spans accumulate across batches, so this lookup is unrestricted.
     */
    Optional<Trace> findByTraceId(String traceId);

    /**
     * Returns the trace with this OTLP trace id, and creates it if it does not exist. Also sets when it
     * expires. The row stays locked until the transaction ends, so parallel requests for the same trace
     * run one after another. A transaction that calls this for several traces must do so in the order of
     * their ids, or two transactions can wait for each other. Regardless of tenant, like {@link
     * #findByTraceId}.
     */
    Trace findOrCreateLocked(String traceId, Instant now, Instant expiresAt);

    /** Lists traces newest first within the scope, paginated. */
    Page<Trace> findAllOrdered(Pageable pageable, TenantScope scope);

    /** Lists a project's traces newest first within the scope, paginated. */
    Page<Trace> findByProjectId(UUID projectId, Pageable pageable, TenantScope scope);

    /**
     * Deletes traces whose retention window has closed, across all tenants; spans and trace eval jobs
     * cascade. Skips a trace that an ingest request has locked, because the request extends its retention.
     * Runs off the request thread, so it is unrestricted.
     */
    int deleteExpired(Instant cutoff);
}
