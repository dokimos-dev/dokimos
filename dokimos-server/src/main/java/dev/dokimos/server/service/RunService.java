package dev.dokimos.server.service;

import dev.dokimos.server.dto.v1.AddItemsRequest;
import dev.dokimos.server.dto.v1.AnnotationView;
import dev.dokimos.server.dto.v1.CreateRunRequest;
import dev.dokimos.server.dto.v1.RunDetails;
import dev.dokimos.server.dto.v1.RunSummary;
import dev.dokimos.server.dto.v1.UpdateRunRequest;
import dev.dokimos.server.entity.Annotation;
import dev.dokimos.server.entity.DatasetItem;
import dev.dokimos.server.entity.DatasetVersion;
import dev.dokimos.server.entity.EvalResult;
import dev.dokimos.server.entity.Experiment;
import dev.dokimos.server.entity.ExperimentRun;
import dev.dokimos.server.entity.IngestedBatch;
import dev.dokimos.server.entity.ItemResult;
import dev.dokimos.server.entity.RunStatus;
import dev.dokimos.server.repository.AnnotationRepository;
import dev.dokimos.server.repository.DatasetItemRepository;
import dev.dokimos.server.repository.ExperimentRunRepository;
import dev.dokimos.server.repository.IngestedBatchRepository;
import dev.dokimos.server.repository.ItemResultRepository;
import dev.dokimos.server.tenant.TenantScope;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RunService {

    private static final Logger LOGGER = LoggerFactory.getLogger(RunService.class);

    private final ExperimentRunRepository runRepository;
    private final ItemResultRepository itemResultRepository;
    private final IngestedBatchRepository ingestedBatchRepository;
    private final DatasetService datasetService;
    private final DatasetItemRepository datasetItemRepository;
    private final AnnotationRepository annotationRepository;
    private final RegressionAlertService regressionAlertService;

    public RunService(
            ExperimentRunRepository runRepository,
            ItemResultRepository itemResultRepository,
            IngestedBatchRepository ingestedBatchRepository,
            DatasetService datasetService,
            DatasetItemRepository datasetItemRepository,
            AnnotationRepository annotationRepository,
            RegressionAlertService regressionAlertService) {
        this.runRepository = runRepository;
        this.itemResultRepository = itemResultRepository;
        this.ingestedBatchRepository = ingestedBatchRepository;
        this.datasetService = datasetService;
        this.datasetItemRepository = datasetItemRepository;
        this.annotationRepository = annotationRepository;
        this.regressionAlertService = regressionAlertService;
    }

    @Transactional
    public ExperimentRun createRun(Experiment experiment, Map<String, Object> config) {
        ExperimentRun run = new ExperimentRun(experiment, config);
        run.setTenantId(experiment.getTenantId());
        return runRepository.save(run);
    }

    /**
     * Creates a run and persists its provenance fields (name, git SHA, branch, triggered_by) plus an
     * optional link to the dataset version it executed against. The dataset linkage is the foundation
     * for the per-case diff and CI gate: runs paired by {@code (datasetVersionId, ordinal)} share
     * stable item identities across executions.
     *
     * @throws IllegalArgumentException if only one of {@code datasetName} / {@code datasetVersion} is
     *     supplied, or if the referenced dataset version does not exist
     */
    @Transactional
    public ExperimentRun createRun(Experiment experiment, CreateRunRequest request, TenantScope scope) {
        ExperimentRun run = new ExperimentRun(experiment, request.metadata());
        run.setName(request.name());
        run.setGitSha(request.gitSha());
        run.setGitBranch(request.gitBranch());
        run.setTriggeredBy(request.triggeredBy());
        run.setTenantId(experiment.getTenantId());

        DatasetVersion datasetVersion = resolveDatasetVersion(request, scope);
        if (datasetVersion != null) {
            run.setDatasetVersion(datasetVersion);
        }

        return runRepository.save(run);
    }

    private DatasetVersion resolveDatasetVersion(CreateRunRequest request, TenantScope scope) {
        boolean hasName =
                request.datasetName() != null && !request.datasetName().isBlank();
        boolean hasVersion = request.datasetVersion() != null;
        if (hasName != hasVersion) {
            throw new IllegalArgumentException("datasetName and datasetVersion must be set together");
        }
        if (!hasName) {
            return null;
        }
        return datasetService.getVersion(request.datasetName(), request.datasetVersion(), scope);
    }

    /**
     * Adds item results to a run; only allowed while the run is RUNNING. A pessimistic lock on the
     * run row serializes ingestion against {@link #updateRun} so materialized counts stay consistent.
     * When {@code idempotencyKey} is non-null, a previously committed batch with the same
     * {@code (runId, idempotencyKey)} returns a no-op; the composite PK on {@code ingested_batches}
     * is the backstop.
     *
     * @throws IllegalStateException if the run is not RUNNING
     */
    @Transactional
    public void addItems(UUID runId, AddItemsRequest request, String idempotencyKey, TenantScope scope) {
        ExperimentRun run = getRunForUpdate(runId, scope);
        if (run.getStatus() != RunStatus.RUNNING) {
            throw new IllegalStateException("Cannot add items to a run that is not RUNNING: " + runId);
        }

        if (idempotencyKey != null && ingestedBatchRepository.existsByRunIdAndIdempotencyKey(runId, idempotencyKey)) {
            return;
        }

        // A stale id (version deleted between resolve and report) or a foreign-tenant id is simply absent
        // from the map: the FK is SET NULL, so an unlinked result is a valid point-in-time record and the
        // batch is not failed, and a caller cannot link to a dataset item it cannot see.
        Map<UUID, DatasetItem> datasetItemsById = loadDatasetItems(request.items(), scope);

        List<ItemResult> items = new ArrayList<>(request.items().size());
        for (AddItemsRequest.ItemData itemData : request.items()) {
            ItemResult item = new ItemResult(
                    run, itemData.inputs(), itemData.expectedOutputs(), itemData.actualOutputs(), itemData.metadata());
            item.setTenantId(run.getTenantId());

            item.setTokensIn(itemData.tokensIn());
            item.setTokensOut(itemData.tokensOut());
            item.setCostUsd(itemData.costUsd());
            item.setLatencyMs(itemData.latencyMs());

            if (itemData.datasetItemId() != null) {
                DatasetItem datasetItem = datasetItemsById.get(itemData.datasetItemId());
                if (datasetItem != null) {
                    item.setDatasetItem(datasetItem);
                } else {
                    LOGGER.warn(
                            "Dataset item {} not found for run {}; storing item result without linkage",
                            itemData.datasetItemId(),
                            runId);
                }
            }

            if (itemData.evalResults() != null) {
                for (AddItemsRequest.EvalData evalData : itemData.evalResults()) {
                    EvalResult eval = new EvalResult(
                            evalData.name(),
                            evalData.score(),
                            evalData.threshold(),
                            evalData.success(),
                            evalData.reason());
                    eval.setMetadata(evalData.metadata());
                    eval.setLowerIsBetter(evalData.lowerIsBetter());
                    eval.setTenantId(run.getTenantId());
                    item.addEvalResult(eval);
                }
            }

            items.add(item);
        }

        itemResultRepository.saveAll(items);

        if (idempotencyKey != null) {
            ingestedBatchRepository.save(new IngestedBatch(runId, idempotencyKey, Instant.now()));
        }
    }

    /** Deletes a run visible under the scope; FKs cascade to its item and eval results. */
    @Transactional
    public void deleteRun(UUID runId, TenantScope scope) {
        ExperimentRun run = getRun(runId, scope);
        runRepository.delete(run);
    }

    /**
     * Updates a run's status. On a terminal status this method is the sole writer of the
     * materialized pass-rate fields; the pessimistic lock on the run row blocks until any in-flight
     * {@link #addItems} batch commits.
     */
    @Transactional
    public void updateRun(UUID runId, UpdateRunRequest request, TenantScope scope) {
        ExperimentRun run = getRunForUpdate(runId, scope);
        if (run.getStatus() == RunStatus.EVALUATING) {
            throw new IllegalStateException(
                    "Run " + runId + " is evaluating; its status is managed by the judge worker");
        }
        run.setStatus(request.status());
        if (request.status() != RunStatus.RUNNING) {
            complete(run);
        } else {
            runRepository.save(run);
        }
    }

    /**
     * Finalizes a run whose judge job has finished scoring: re-computes the materialized pass-rate
     * fields and moves the run to SUCCESS. The run row is locked so the finalization serializes against
     * any concurrent ingestion or status update.
     *
     * @param runId the run to finalize
     * @throws IllegalArgumentException if the run does not exist
     */
    @Transactional
    public void finalizeEvaluatedRun(UUID runId) {
        ExperimentRun run = getRunForUpdate(runId, TenantScope.unrestricted());
        if (run.getStatus() != RunStatus.EVALUATING) {
            return;
        }
        run.setStatus(RunStatus.SUCCESS);
        complete(run);
    }

    /**
     * Moves an evaluating run to FAILED when its judge job has terminally failed, so the run does not
     * stay stuck in EVALUATING. No-op if the run is no longer EVALUATING.
     *
     * @param runId the run to fail
     * @throws IllegalArgumentException if the run does not exist
     */
    @Transactional
    public void failEvaluatedRun(UUID runId) {
        ExperimentRun run = getRunForUpdate(runId, TenantScope.unrestricted());
        if (run.getStatus() != RunStatus.EVALUATING) {
            return;
        }
        run.setStatus(RunStatus.FAILED);
        complete(run);
    }

    /**
     * Stores the results of a run that reached a terminal status. A run can get here more than once, for
     * example when a judge job adds scores to it. The alert check runs again only if that changed the pass
     * rate, so that the same regression is not reported twice.
     */
    private void complete(ExperimentRun run) {
        Double previousPassRate = run.getPassRate();
        materializeCounts(run);
        run.setCompletedAt(Instant.now());
        runRepository.save(run);
        if (!Objects.equals(previousPassRate, run.getPassRate())) {
            regressionAlertService.evaluateOnCompletion(run);
        }
    }

    private void materializeCounts(ExperimentRun run) {
        long totalItems = itemResultRepository.countByRun(run);
        long passedItems = itemResultRepository.countItemsWithAllEvalsPassed(run);
        run.setItemCount((int) totalItems);
        run.setPassedCount((int) passedItems);
        run.setPassRate(totalItems > 0 ? (double) passedItems / totalItems : null);
        run.setTotalTokensIn(itemResultRepository.sumTokensInByRun(run));
        run.setTotalTokensOut(itemResultRepository.sumTokensOutByRun(run));
        run.setTotalCostUsd(itemResultRepository.sumCostByRun(run));
        run.setAvgLatencyMs(itemResultRepository.avgLatencyByRun(run));
    }

    @Transactional(readOnly = true)
    public List<RunSummary> listRuns(Experiment experiment, TenantScope scope) {
        List<ExperimentRun> runs = runRepository.findByExperiment(experiment, scope);
        return runs.stream().map(this::toRunSummary).toList();
    }

    @Transactional(readOnly = true)
    public RunDetails getRunDetails(UUID runId, Pageable pageable, TenantScope scope) {
        ExperimentRun run = getRun(runId, scope);
        Experiment experiment = run.getExperiment();
        RunMetrics metrics = computeMetrics(run);
        CoverageCounts coverage = computeCoverage(run);

        Page<ItemResult> itemPage = itemResultRepository.findByRunOrderByCreatedAtAsc(run, pageable);
        Map<UUID, AnnotationView> annotationsByItemId = loadAnnotations(itemPage.getContent());
        Page<RunDetails.ItemSummary> itemSummaries =
                itemPage.map(item -> toItemSummary(item, annotationsByItemId.get(item.getId())));

        DatasetVersion datasetVersion = run.getDatasetVersion();
        UUID datasetVersionId = datasetVersion != null ? datasetVersion.getId() : null;
        Integer datasetVersionNumber = datasetVersion != null ? datasetVersion.getVersion() : null;

        return new RunDetails(
                run.getId(),
                experiment.getId(),
                experiment.getName(),
                experiment.getProject().getName(),
                run.getStatus(),
                run.getConfig(),
                metrics.totalItems(),
                metrics.passedItems(),
                metrics.passRate(),
                run.getStartedAt(),
                run.getCompletedAt(),
                datasetVersionId,
                datasetVersionNumber,
                metrics.totalTokensIn(),
                metrics.totalTokensOut(),
                metrics.totalCostUsd(),
                metrics.avgLatencyMs(),
                coverage.pricedItemCount(),
                coverage.tokenizedItemCount(),
                itemSummaries);
    }

    private ExperimentRun getRun(UUID runId, TenantScope scope) {
        if (runId == null) {
            throw new IllegalArgumentException("Run ID cannot be null");
        }
        return runRepository
                .findById(runId, scope)
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));
    }

    private ExperimentRun getRunForUpdate(UUID runId, TenantScope scope) {
        if (runId == null) {
            throw new IllegalArgumentException("Run ID cannot be null");
        }
        return runRepository
                .findByIdForUpdate(runId, scope)
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));
    }

    private RunSummary toRunSummary(ExperimentRun run) {
        RunMetrics metrics = computeMetrics(run);

        DatasetVersion datasetVersion = run.getDatasetVersion();
        UUID datasetVersionId = datasetVersion != null ? datasetVersion.getId() : null;
        Integer datasetVersionNumber = datasetVersion != null ? datasetVersion.getVersion() : null;

        return new RunSummary(
                run.getId(),
                run.getStatus(),
                run.getConfig(),
                metrics.totalItems(),
                metrics.passedItems(),
                metrics.passRate(),
                run.getStartedAt(),
                run.getCompletedAt(),
                datasetVersionId,
                datasetVersionNumber,
                metrics.totalTokensIn(),
                metrics.totalTokensOut(),
                metrics.totalCostUsd(),
                metrics.avgLatencyMs());
    }

    /**
     * Run-level rollups read live from the item results while a run is still RUNNING or EVALUATING, and
     * from the materialized columns once the run has reached a terminal status. Pass-rate and the
     * token/cost/latency totals move together so an in-progress run shows accruing cost, not a value
     * that only appears at completion.
     */
    private record RunMetrics(
            long totalItems,
            long passedItems,
            Double passRate,
            Long totalTokensIn,
            Long totalTokensOut,
            Double totalCostUsd,
            Double avgLatencyMs) {}

    private RunMetrics computeMetrics(ExperimentRun run) {
        if (run.getStatus() == RunStatus.RUNNING || run.getStatus() == RunStatus.EVALUATING) {
            long totalItems = itemResultRepository.countByRun(run);
            long passedItems = itemResultRepository.countItemsWithAllEvalsPassed(run);
            return new RunMetrics(
                    totalItems,
                    passedItems,
                    totalItems > 0 ? (double) passedItems / totalItems : null,
                    itemResultRepository.sumTokensInByRun(run),
                    itemResultRepository.sumTokensOutByRun(run),
                    itemResultRepository.sumCostByRun(run),
                    itemResultRepository.avgLatencyByRun(run));
        }
        return new RunMetrics(
                run.getItemCount(),
                run.getPassedCount(),
                run.getPassRate(),
                run.getTotalTokensIn(),
                run.getTotalTokensOut(),
                run.getTotalCostUsd(),
                run.getAvgLatencyMs());
    }

    /**
     * Priced/tokenized coverage for the single-run DETAIL view. Read live in every status: no
     * materialized column backs it (no migration), item rows are frozen once a run is terminal so the
     * COUNT is exact, and the LIST path deliberately does not compute it (the run list renders no
     * coverage signal), which is why this is not part of {@link RunMetrics}.
     */
    private record CoverageCounts(long pricedItemCount, long tokenizedItemCount) {}

    private CoverageCounts computeCoverage(ExperimentRun run) {
        return new CoverageCounts(
                itemResultRepository.countPricedItemsByRun(run), itemResultRepository.countTokenizedItemsByRun(run));
    }

    private Map<UUID, DatasetItem> loadDatasetItems(List<AddItemsRequest.ItemData> items, TenantScope scope) {
        List<UUID> ids = items.stream()
                .map(AddItemsRequest.ItemData::datasetItemId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<UUID, DatasetItem> byId = new java.util.HashMap<>();
        for (DatasetItem datasetItem : datasetItemRepository.findAllById(ids)) {
            if (visibleUnder(datasetItem, scope)) {
                byId.put(datasetItem.getId(), datasetItem);
            }
        }
        return byId;
    }

    /** Applies the own-plus-shared rule to a dataset item id from the request body, before it is linked. */
    private static boolean visibleUnder(DatasetItem datasetItem, TenantScope scope) {
        if (!scope.restricted()) {
            return true;
        }
        String tenant = datasetItem.getTenantId();
        return tenant == null || tenant.equals(scope.tenantId());
    }

    private RunDetails.ItemSummary toItemSummary(ItemResult item, AnnotationView annotation) {
        List<RunDetails.EvalSummary> evalSummaries = item.getEvalResults().stream()
                .map(e -> new RunDetails.EvalSummary(
                        e.getId(), e.getEvaluatorName(), e.getScore(), e.getThreshold(), e.isSuccess(), e.getReason()))
                .toList();

        DatasetItem datasetItem = item.getDatasetItem();
        UUID datasetItemId = datasetItem != null ? datasetItem.getId() : null;

        return new RunDetails.ItemSummary(
                item.getId(),
                item.getInput(),
                item.getExpectedOutput(),
                item.getActualOutput(),
                item.getMetadata(),
                evalSummaries,
                item.getCreatedAt(),
                datasetItemId,
                annotation,
                item.getTokensIn(),
                item.getTokensOut(),
                item.getCostUsd(),
                item.getLatencyMs());
    }

    /**
     * Batch-loads the annotations for a page of item results in one query and keys them by item
     * result id, so surfacing the annotation per item never fans out into a query per row.
     */
    private Map<UUID, AnnotationView> loadAnnotations(List<ItemResult> items) {
        if (items.isEmpty()) {
            return Map.of();
        }
        List<UUID> ids = items.stream().map(ItemResult::getId).toList();
        Map<UUID, AnnotationView> byItemId = new HashMap<>();
        for (Annotation annotation : annotationRepository.findByItemResultIdIn(ids)) {
            byItemId.put(annotation.getItemResult().getId(), AnnotationView.from(annotation));
        }
        return byItemId;
    }
}
