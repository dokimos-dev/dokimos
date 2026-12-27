package dev.dokimos.server.repository;

import dev.dokimos.server.entity.Trace;
import dev.dokimos.server.tenant.AbstractScopedRepository;
import dev.dokimos.server.tenant.TenantScope;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

/** Tenant-scoped implementation of the {@link Trace} finders plus the unrestricted ingestion paths. */
public class TraceRepositoryFragmentImpl extends AbstractScopedRepository<Trace> implements TraceRepositoryFragment {

    public TraceRepositoryFragmentImpl() {
        super(Trace.class);
    }

    @Override
    public Optional<Trace> findByTraceId(String traceId) {
        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<Trace> query = cb.createQuery(Trace.class);
        Root<Trace> root = query.from(Trace.class);
        query.select(root).where(cb.equal(root.get("traceId"), traceId));
        return entityManager.createQuery(query).setMaxResults(1).getResultList().stream()
                .findFirst();
    }

    @Override
    public Trace findOrCreateLocked(String traceId, Instant now, Instant expiresAt) {
        // One statement that waits for a parallel insert, update or delete of the row, and then locks it.
        entityManager
                .createNativeQuery("""
                        INSERT INTO traces (id, trace_id, span_count, created_at, expires_at)
                        VALUES (:id, :traceId, 0, :now, :expiresAt)
                        ON CONFLICT (trace_id) DO UPDATE SET expires_at = EXCLUDED.expires_at
                        """)
                .setParameter("id", UUID.randomUUID())
                .setParameter("traceId", traceId)
                .setParameter("now", now)
                .setParameter("expiresAt", expiresAt)
                .executeUpdate();
        return findByTraceId(traceId).orElseThrow();
    }

    @Override
    public Page<Trace> findAllOrdered(Pageable pageable, TenantScope scope) {
        return finder().findPage(scope, null, (cb, root) -> List.of(cb.desc(root.get("createdAt"))), pageable);
    }

    @Override
    public Page<Trace> findByProjectId(UUID projectId, Pageable pageable, TenantScope scope) {
        return finder().findPage(
                        scope,
                        (cb, root) -> cb.equal(root.get("projectId"), projectId),
                        (cb, root) -> List.of(cb.desc(root.get("createdAt"))),
                        pageable);
    }

    @Override
    public int deleteExpired(Instant cutoff) {
        // Flush then delete then clear, so managed spans are not flushed again after the cascade has
        // removed their rows. Skipping locked rows means the sweep never waits for an ingest request,
        // which could otherwise end in a deadlock.
        entityManager.flush();
        int removed = entityManager
                .createNativeQuery("""
                        DELETE FROM traces WHERE id IN (
                            SELECT id FROM traces WHERE expires_at <= :cutoff FOR UPDATE SKIP LOCKED)
                        """)
                .setParameter("cutoff", cutoff)
                .executeUpdate();
        entityManager.clear();
        return removed;
    }
}
