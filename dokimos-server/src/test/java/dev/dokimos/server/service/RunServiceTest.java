package dev.dokimos.server.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.dokimos.server.dto.v1.AddItemsRequest;
import dev.dokimos.server.dto.v1.RunDetails;
import dev.dokimos.server.dto.v1.RunSummary;
import dev.dokimos.server.dto.v1.UpdateRunRequest;
import dev.dokimos.server.entity.DatasetItem;
import dev.dokimos.server.entity.Experiment;
import dev.dokimos.server.entity.ExperimentRun;
import dev.dokimos.server.entity.IngestedBatch;
import dev.dokimos.server.entity.ItemResult;
import dev.dokimos.server.entity.Project;
import dev.dokimos.server.entity.RunStatus;
import dev.dokimos.server.repository.DatasetItemRepository;
import dev.dokimos.server.repository.ExperimentRunRepository;
import dev.dokimos.server.repository.IngestedBatchRepository;
import dev.dokimos.server.repository.ItemResultRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

@SuppressWarnings("null")
@ExtendWith(MockitoExtension.class)
class RunServiceTest {

    @Mock
    private ExperimentRunRepository runRepository;

    @Mock
    private ItemResultRepository itemResultRepository;

    @Mock
    private IngestedBatchRepository ingestedBatchRepository;

    @Mock
    private DatasetService datasetService;

    @Mock
    private DatasetItemRepository datasetItemRepository;

    @Mock
    private dev.dokimos.server.repository.AnnotationRepository annotationRepository;

    @Mock
    private RegressionAlertService regressionAlertService;

    private RunService runService;

    @BeforeEach
    void setUp() {
        runService = new RunService(
                runRepository,
                itemResultRepository,
                ingestedBatchRepository,
                datasetService,
                datasetItemRepository,
                annotationRepository,
                regressionAlertService);
    }

    @Test
    void createRun_shouldSaveAndReturnRun() {
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        Map<String, Object> config = Map.of("key", "value");

        when(runRepository.save(any(ExperimentRun.class))).thenAnswer(inv -> {
            ExperimentRun run = inv.getArgument(0);
            setField(run, "id", UUID.randomUUID());
            return run;
        });

        ExperimentRun result = runService.createRun(experiment, config);

        assertThat(result.getExperiment()).isEqualTo(experiment);
        assertThat(result.getConfig()).isEqualTo(config);
        assertThat(result.getStatus()).isEqualTo(RunStatus.RUNNING);
        verify(runRepository).save(any(ExperimentRun.class));
    }

    @Test
    void updateRun_shouldUpdateStatusToSuccess() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));
        when(runRepository.save(any(ExperimentRun.class))).thenAnswer(inv -> inv.getArgument(0));

        runService.updateRun(
                runId, new UpdateRunRequest(RunStatus.SUCCESS), dev.dokimos.server.tenant.TenantScope.unrestricted());

        ArgumentCaptor<ExperimentRun> captor = ArgumentCaptor.forClass(ExperimentRun.class);
        verify(runRepository).save(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo(RunStatus.SUCCESS);
        assertThat(captor.getValue().getCompletedAt()).isNotNull();
    }

    @Test
    void updateRun_shouldMaterializeCountsMatchingLiveComputation() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));
        when(runRepository.save(any(ExperimentRun.class))).thenAnswer(inv -> inv.getArgument(0));
        when(itemResultRepository.countByRun(run)).thenReturn(10L);
        when(itemResultRepository.countItemsWithAllEvalsPassed(run)).thenReturn(7L);

        runService.updateRun(
                runId, new UpdateRunRequest(RunStatus.SUCCESS), dev.dokimos.server.tenant.TenantScope.unrestricted());

        ArgumentCaptor<ExperimentRun> captor = ArgumentCaptor.forClass(ExperimentRun.class);
        verify(runRepository).save(captor.capture());
        ExperimentRun saved = captor.getValue();

        // Materialized fields must hold the computed counts (10 items, 7 passing, 0.7 pass rate).
        assertThat(saved.getItemCount()).isEqualTo(10);
        assertThat(saved.getPassedCount()).isEqualTo(7);
        assertThat(saved.getPassRate()).isEqualTo(0.7);
    }

    @Test
    void repeatsTheAlertCheckOnlyWhenThePassRateChanges() {
        UUID runId = UUID.randomUUID();
        ExperimentRun run =
                createRun(createExperiment(createProject("my-project"), "my-experiment"), RunStatus.RUNNING);
        setField(run, "id", runId);
        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));
        when(itemResultRepository.countByRun(run)).thenReturn(10L);
        when(itemResultRepository.countItemsWithAllEvalsPassed(run)).thenReturn(7L);

        runService.updateRun(
                runId, new UpdateRunRequest(RunStatus.SUCCESS), dev.dokimos.server.tenant.TenantScope.unrestricted());
        verify(regressionAlertService, times(1)).evaluateOnCompletion(run);

        // A judge job that passes every item leaves the pass rate as it was.
        run.setStatus(RunStatus.EVALUATING);
        runService.finalizeEvaluatedRun(runId);
        verify(regressionAlertService, times(1)).evaluateOnCompletion(run);

        when(itemResultRepository.countItemsWithAllEvalsPassed(run)).thenReturn(4L);
        run.setStatus(RunStatus.EVALUATING);
        runService.finalizeEvaluatedRun(runId);
        verify(regressionAlertService, times(2)).evaluateOnCompletion(run);
    }

    @Test
    void updateRun_shouldMaterializeNullPassRateForZeroItems() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));
        when(runRepository.save(any(ExperimentRun.class))).thenAnswer(inv -> inv.getArgument(0));
        when(itemResultRepository.countByRun(run)).thenReturn(0L);

        runService.updateRun(
                runId, new UpdateRunRequest(RunStatus.SUCCESS), dev.dokimos.server.tenant.TenantScope.unrestricted());

        ArgumentCaptor<ExperimentRun> captor = ArgumentCaptor.forClass(ExperimentRun.class);
        verify(runRepository).save(captor.capture());
        assertThat(captor.getValue().getItemCount()).isZero();
        assertThat(captor.getValue().getPassRate()).isNull();
    }

    @Test
    void addItems_shouldPersistEvalMetadata() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));

        Map<String, Object> evalMetadata = Map.of("model", "gpt-4", "tokens", 42);
        AddItemsRequest request = new AddItemsRequest(List.of(new AddItemsRequest.ItemData(
                Map.of("input", "q"),
                Map.of("output", "a"),
                Map.of("output", "a"),
                List.of(new AddItemsRequest.EvalData("hallucination", 0.1, 0.5, true, "Correct", evalMetadata, true)),
                true)));

        runService.addItems(runId, request, null, dev.dokimos.server.tenant.TenantScope.unrestricted());

        List<ItemResult> saved = captureSavedItems();
        assertThat(saved.get(0).getEvalResults().get(0).getMetadata()).isEqualTo(evalMetadata);
        assertThat(saved.get(0).getEvalResults().get(0).isLowerIsBetter()).isTrue();
    }

    @Test
    void addItems_shouldLinkDatasetItemWhenIdResolves() {
        UUID runId = UUID.randomUUID();
        UUID datasetItemId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));
        DatasetItem datasetItem = new DatasetItem(null, 0, Map.of("input", "q"), Map.of("output", "a"), null);
        setField(datasetItem, "id", datasetItemId);
        when(datasetItemRepository.findAllById(List.of(datasetItemId))).thenReturn(List.of(datasetItem));

        AddItemsRequest request = new AddItemsRequest(List.of(new AddItemsRequest.ItemData(
                Map.of("input", "q"),
                Map.of("output", "a"),
                Map.of("output", "a"),
                null,
                List.of(new AddItemsRequest.EvalData("exact-match", 1.0, 0.9, true, "ok", Map.of())),
                true,
                datasetItemId)));

        runService.addItems(runId, request, null, dev.dokimos.server.tenant.TenantScope.unrestricted());

        List<ItemResult> saved = captureSavedItems();
        assertThat(saved.get(0).getDatasetItem()).isSameAs(datasetItem);
    }

    @Test
    void addItems_shouldStoreWithoutLinkageWhenDatasetItemIdUnknown() {
        UUID runId = UUID.randomUUID();
        UUID staleId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));
        when(datasetItemRepository.findAllById(List.of(staleId))).thenReturn(List.of());

        AddItemsRequest request = new AddItemsRequest(List.of(new AddItemsRequest.ItemData(
                Map.of("input", "q"), Map.of("output", "a"), Map.of("output", "a"), null, null, true, staleId)));

        // A stale id must not fail the batch; the item is stored unlinked.
        runService.addItems(runId, request, null, dev.dokimos.server.tenant.TenantScope.unrestricted());

        List<ItemResult> saved = captureSavedItems();
        assertThat(saved).hasSize(1);
        assertThat(saved.get(0).getDatasetItem()).isNull();
    }

    @Test
    void addItems_shouldPersistMetrics() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));

        AddItemsRequest request = new AddItemsRequest(List.of(new AddItemsRequest.ItemData(
                Map.of("input", "q"),
                Map.of("output", "a"),
                Map.of("output", "a"),
                null,
                List.of(new AddItemsRequest.EvalData("exact-match", 1.0, 0.9, true, "ok", Map.of())),
                true,
                null,
                100,
                50,
                0.002,
                430L)));

        runService.addItems(runId, request, null, dev.dokimos.server.tenant.TenantScope.unrestricted());

        List<ItemResult> saved = captureSavedItems();
        assertThat(saved).hasSize(1);
        assertThat(saved.get(0).getTokensIn()).isEqualTo(100);
        assertThat(saved.get(0).getTokensOut()).isEqualTo(50);
        assertThat(saved.get(0).getCostUsd()).isEqualTo(0.002);
        assertThat(saved.get(0).getLatencyMs()).isEqualTo(430L);
    }

    @Test
    void materializeCounts_shouldAggregateTokensAndLatency() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));
        when(runRepository.save(any(ExperimentRun.class))).thenAnswer(inv -> inv.getArgument(0));
        when(itemResultRepository.countByRun(run)).thenReturn(3L);
        when(itemResultRepository.countItemsWithAllEvalsPassed(run)).thenReturn(2L);
        when(itemResultRepository.sumTokensInByRun(run)).thenReturn(300L);
        when(itemResultRepository.sumTokensOutByRun(run)).thenReturn(150L);
        when(itemResultRepository.sumCostByRun(run)).thenReturn(0.006);
        when(itemResultRepository.avgLatencyByRun(run)).thenReturn(412.5);

        runService.updateRun(
                runId, new UpdateRunRequest(RunStatus.SUCCESS), dev.dokimos.server.tenant.TenantScope.unrestricted());

        ArgumentCaptor<ExperimentRun> captor = ArgumentCaptor.forClass(ExperimentRun.class);
        verify(runRepository).save(captor.capture());
        ExperimentRun saved = captor.getValue();
        assertThat(saved.getTotalTokensIn()).isEqualTo(300L);
        assertThat(saved.getTotalTokensOut()).isEqualTo(150L);
        assertThat(saved.getTotalCostUsd()).isEqualTo(0.006);
        assertThat(saved.getAvgLatencyMs()).isEqualTo(412.5);
    }

    @Test
    void materializeCounts_shouldLeaveMetricsNullWhenNoItemsCarryThem() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));
        when(runRepository.save(any(ExperimentRun.class))).thenAnswer(inv -> inv.getArgument(0));
        when(itemResultRepository.countByRun(run)).thenReturn(2L);
        when(itemResultRepository.countItemsWithAllEvalsPassed(run)).thenReturn(1L);
        when(itemResultRepository.sumTokensInByRun(run)).thenReturn(null);
        when(itemResultRepository.sumTokensOutByRun(run)).thenReturn(null);
        when(itemResultRepository.sumCostByRun(run)).thenReturn(null);
        when(itemResultRepository.avgLatencyByRun(run)).thenReturn(null);

        runService.updateRun(
                runId, new UpdateRunRequest(RunStatus.SUCCESS), dev.dokimos.server.tenant.TenantScope.unrestricted());

        ArgumentCaptor<ExperimentRun> captor = ArgumentCaptor.forClass(ExperimentRun.class);
        verify(runRepository).save(captor.capture());
        ExperimentRun saved = captor.getValue();
        assertThat(saved.getTotalTokensIn()).isNull();
        assertThat(saved.getTotalCostUsd()).isNull();
        assertThat(saved.getAvgLatencyMs()).isNull();
    }

    @Test
    void updateRun_shouldNotSetCompletedAtForRunningStatus() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));
        when(runRepository.save(any(ExperimentRun.class))).thenAnswer(inv -> inv.getArgument(0));

        runService.updateRun(
                runId, new UpdateRunRequest(RunStatus.RUNNING), dev.dokimos.server.tenant.TenantScope.unrestricted());

        ArgumentCaptor<ExperimentRun> captor = ArgumentCaptor.forClass(ExperimentRun.class);
        verify(runRepository).save(captor.capture());
        assertThat(captor.getValue().getCompletedAt()).isNull();
    }

    @Test
    void updateRun_shouldThrowWhenRunNotFound() {
        UUID runId = UUID.randomUUID();
        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> runService.updateRun(
                        runId,
                        new UpdateRunRequest(RunStatus.SUCCESS),
                        dev.dokimos.server.tenant.TenantScope.unrestricted()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Run not found");
    }

    @Test
    void updateRun_shouldRejectClientTransitionWhileEvaluating() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.EVALUATING);
        setField(run, "id", runId);
        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));

        assertThatThrownBy(() -> runService.updateRun(
                        runId,
                        new UpdateRunRequest(RunStatus.SUCCESS),
                        dev.dokimos.server.tenant.TenantScope.unrestricted()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("evaluating");

        verify(runRepository, never()).save(any(ExperimentRun.class));
    }

    @Test
    void updateRun_shouldThrowWhenIdIsNull() {
        assertThatThrownBy(() -> runService.updateRun(
                        null,
                        new UpdateRunRequest(RunStatus.SUCCESS),
                        dev.dokimos.server.tenant.TenantScope.unrestricted()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Run ID cannot be null");
    }

    @Test
    void addItems_shouldSaveItemResults() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));

        AddItemsRequest request = new AddItemsRequest(List.of(new AddItemsRequest.ItemData(
                Map.of("input", "What is 2+2?"),
                Map.of("output", "4"),
                Map.of("output", "4"),
                List.of(new AddItemsRequest.EvalData("exact-match", 1.0, 0.9, true, "Correct", Map.of())),
                true)));

        runService.addItems(runId, request, null, dev.dokimos.server.tenant.TenantScope.unrestricted());

        List<ItemResult> saved = captureSavedItems();
        assertThat(saved).hasSize(1);
        assertThat(saved.get(0).getInput()).isEqualTo(Map.of("input", "What is 2+2?"));
        assertThat(saved.get(0).getExpectedOutput()).isEqualTo(Map.of("output", "4"));
        assertThat(saved.get(0).getActualOutput()).isEqualTo(Map.of("output", "4"));
        assertThat(saved.get(0).getMetadata()).isNull();
        assertThat(saved.get(0).getEvalResults()).hasSize(1);
    }

    @Test
    void addItems_shouldPersistAllItemsAndEvalsInOneCall() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));

        AddItemsRequest request = new AddItemsRequest(List.of(
                new AddItemsRequest.ItemData(
                        Map.of("input", "q1"),
                        Map.of("output", "a1"),
                        Map.of("output", "a1"),
                        List.of(new AddItemsRequest.EvalData("exact-match", 1.0, 0.9, true, "ok", Map.of())),
                        true),
                new AddItemsRequest.ItemData(
                        Map.of("input", "q2"),
                        Map.of("output", "a2"),
                        Map.of("output", "wrong"),
                        List.of(
                                new AddItemsRequest.EvalData("exact-match", 0.0, 0.9, false, "no", Map.of()),
                                new AddItemsRequest.EvalData("relevance", 0.5, 0.9, false, "weak", Map.of())),
                        false)));

        runService.addItems(runId, request, null, dev.dokimos.server.tenant.TenantScope.unrestricted());

        List<ItemResult> saved = captureSavedItems();
        assertThat(saved).hasSize(2);
        assertThat(saved.get(0).getEvalResults()).hasSize(1);
        assertThat(saved.get(1).getEvalResults()).hasSize(2);
        // saveAll is the single persistence call (no per-item save loop).
        verify(itemResultRepository).saveAll(any());
    }

    @Test
    void addItems_shouldHandleItemsWithoutEvalResults() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));

        AddItemsRequest request = new AddItemsRequest(List.of(new AddItemsRequest.ItemData(
                Map.of("input", "test"), Map.of("output", "expected"), Map.of("output", "actual"), null, false)));

        runService.addItems(runId, request, null, dev.dokimos.server.tenant.TenantScope.unrestricted());

        List<ItemResult> saved = captureSavedItems();
        assertThat(saved.get(0).getEvalResults()).isEmpty();
    }

    @Test
    void addItems_shouldThrowWhenRunIsTerminal() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.SUCCESS);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));

        AddItemsRequest request = new AddItemsRequest(List.of(new AddItemsRequest.ItemData(
                Map.of("input", "q"), Map.of("output", "a"), Map.of("output", "a"), null, true)));

        assertThatThrownBy(() ->
                        runService.addItems(runId, request, null, dev.dokimos.server.tenant.TenantScope.unrestricted()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot add items to a run that is not RUNNING");
    }

    @Test
    void addItems_shouldInsertOnceWhenSameIdempotencyKeyUsedTwice() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));
        // First call sees no recorded key, second call sees the key recorded by the first.
        when(ingestedBatchRepository.existsByRunIdAndIdempotencyKey(runId, "key-1"))
                .thenReturn(false)
                .thenReturn(true);

        AddItemsRequest request = singleItemRequest();

        runService.addItems(runId, request, "key-1", dev.dokimos.server.tenant.TenantScope.unrestricted());
        runService.addItems(runId, request, "key-1", dev.dokimos.server.tenant.TenantScope.unrestricted());

        // Items are inserted only on the first call; the retry is a no-op.
        verify(itemResultRepository, times(1)).saveAll(any());
        // The dedup record is written exactly once, in the same call that inserted the items.
        verify(ingestedBatchRepository, times(1)).save(any(IngestedBatch.class));
    }

    @Test
    void addItems_shouldInsertTwiceForDifferentIdempotencyKeys() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));
        when(ingestedBatchRepository.existsByRunIdAndIdempotencyKey(eq(runId), any()))
                .thenReturn(false);

        AddItemsRequest request = singleItemRequest();

        runService.addItems(runId, request, "key-1", dev.dokimos.server.tenant.TenantScope.unrestricted());
        runService.addItems(runId, request, "key-2", dev.dokimos.server.tenant.TenantScope.unrestricted());

        verify(itemResultRepository, times(2)).saveAll(any());
        verify(ingestedBatchRepository, times(2)).save(any(IngestedBatch.class));
    }

    @Test
    void addItems_shouldInsertWithoutDedupRecordForNullKey() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        when(runRepository.findByIdForUpdate(eq(runId), any())).thenReturn(Optional.of(run));

        runService.addItems(runId, singleItemRequest(), null, dev.dokimos.server.tenant.TenantScope.unrestricted());

        // Backward compatible path: items are inserted, no dedup lookup or record happens.
        verify(itemResultRepository, times(1)).saveAll(any());
        verify(ingestedBatchRepository, never()).existsByRunIdAndIdempotencyKey(any(), any());
        verify(ingestedBatchRepository, never()).save(any(IngestedBatch.class));
    }

    private AddItemsRequest singleItemRequest() {
        return new AddItemsRequest(List.of(new AddItemsRequest.ItemData(
                Map.of("input", "q"),
                Map.of("output", "a"),
                Map.of("output", "a"),
                List.of(new AddItemsRequest.EvalData("exact-match", 1.0, 0.9, true, "ok", Map.of())),
                true)));
    }

    @Test
    void listRuns_shouldReturnRunSummaries() {
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run1 = createRun(experiment, RunStatus.SUCCESS);
        ExperimentRun run2 = createRun(experiment, RunStatus.FAILED);
        setMaterializedCounts(run1, 10, 8);
        setMaterializedCounts(run2, 5, 2);

        when(runRepository.findByExperiment(eq(experiment), any())).thenReturn(List.of(run1, run2));

        List<RunSummary> result = runService.listRuns(experiment, dev.dokimos.server.tenant.TenantScope.unrestricted());

        assertThat(result).hasSize(2);
        assertThat(result.get(0).status()).isEqualTo(RunStatus.SUCCESS);
        assertThat(result.get(0).passRate()).isEqualTo(0.8);
        assertThat(result.get(1).status()).isEqualTo(RunStatus.FAILED);
        assertThat(result.get(1).passRate()).isEqualTo(0.4);
    }

    @Test
    void listRuns_shouldReturnNullPassRateForEmptyRuns() {
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.SUCCESS);
        setMaterializedCounts(run, 0, 0);

        when(runRepository.findByExperiment(eq(experiment), any())).thenReturn(List.of(run));

        List<RunSummary> result = runService.listRuns(experiment, dev.dokimos.server.tenant.TenantScope.unrestricted());

        assertThat(result.get(0).passRate()).isNull();
    }

    @Test
    void getRunDetails_shouldReturnDetails() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.SUCCESS);
        setField(run, "id", runId);
        setMaterializedCounts(run, 10, 8);

        Pageable pageable = PageRequest.of(0, 50);
        Page<ItemResult> emptyPage = new PageImpl<>(List.of());

        when(runRepository.findById(eq(runId), any())).thenReturn(Optional.of(run));
        when(itemResultRepository.findByRunOrderByCreatedAtAsc(run, pageable)).thenReturn(emptyPage);

        RunDetails result =
                runService.getRunDetails(runId, pageable, dev.dokimos.server.tenant.TenantScope.unrestricted());

        assertThat(result.id()).isEqualTo(runId);
        assertThat(result.experimentName()).isEqualTo("my-experiment");
        assertThat(result.projectName()).isEqualTo("my-project");
        assertThat(result.totalItems()).isEqualTo(10);
        assertThat(result.passedItems()).isEqualTo(8);
        assertThat(result.passRate()).isEqualTo(0.8);
    }

    @Test
    void getRunDetails_shouldReadCostTotalsLiveWhileRunning() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        Pageable pageable = PageRequest.of(0, 50);
        when(runRepository.findById(eq(runId), any())).thenReturn(Optional.of(run));
        when(itemResultRepository.findByRunOrderByCreatedAtAsc(run, pageable)).thenReturn(new PageImpl<>(List.of()));
        when(itemResultRepository.countByRun(run)).thenReturn(3L);
        when(itemResultRepository.countItemsWithAllEvalsPassed(run)).thenReturn(2L);
        when(itemResultRepository.sumTokensInByRun(run)).thenReturn(300L);
        when(itemResultRepository.sumTokensOutByRun(run)).thenReturn(150L);
        when(itemResultRepository.sumCostByRun(run)).thenReturn(0.006);
        when(itemResultRepository.avgLatencyByRun(run)).thenReturn(412.5);

        RunDetails result =
                runService.getRunDetails(runId, pageable, dev.dokimos.server.tenant.TenantScope.unrestricted());

        assertThat(result.totalItems()).isEqualTo(3);
        assertThat(result.passedItems()).isEqualTo(2);
        assertThat(result.totalTokensIn()).isEqualTo(300L);
        assertThat(result.totalTokensOut()).isEqualTo(150L);
        assertThat(result.totalCostUsd()).isEqualTo(0.006);
        assertThat(result.avgLatencyMs()).isEqualTo(412.5);
    }

    @Test
    void getRunDetails_shouldSurfacePartialCostCoverageWhileRunning() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        Pageable pageable = PageRequest.of(0, 50);
        when(runRepository.findById(eq(runId), any())).thenReturn(Optional.of(run));
        when(itemResultRepository.findByRunOrderByCreatedAtAsc(run, pageable)).thenReturn(new PageImpl<>(List.of()));
        when(itemResultRepository.countByRun(run)).thenReturn(5L);
        when(itemResultRepository.countItemsWithAllEvalsPassed(run)).thenReturn(4L);
        when(itemResultRepository.sumCostByRun(run)).thenReturn(0.003);
        // 5 items tokenized, only 2 priced: a partially-priced run.
        when(itemResultRepository.countPricedItemsByRun(run)).thenReturn(2L);
        when(itemResultRepository.countTokenizedItemsByRun(run)).thenReturn(5L);

        RunDetails result =
                runService.getRunDetails(runId, pageable, dev.dokimos.server.tenant.TenantScope.unrestricted());

        assertThat(result.pricedItemCount()).isEqualTo(2L);
        assertThat(result.tokenizedItemCount()).isEqualTo(5L);
        assertThat(result.pricedItemCount()).isLessThan(result.tokenizedItemCount());
        // The labelled total still reflects only the priced rows (the bug we surface, not hide).
        assertThat(result.totalCostUsd()).isEqualTo(0.003);
    }

    @Test
    void getRunDetails_shouldReportEqualCoverageWhenAllItemsPricedWhileRunning() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.RUNNING);
        setField(run, "id", runId);

        Pageable pageable = PageRequest.of(0, 50);
        when(runRepository.findById(eq(runId), any())).thenReturn(Optional.of(run));
        when(itemResultRepository.findByRunOrderByCreatedAtAsc(run, pageable)).thenReturn(new PageImpl<>(List.of()));
        when(itemResultRepository.countByRun(run)).thenReturn(3L);
        when(itemResultRepository.countItemsWithAllEvalsPassed(run)).thenReturn(3L);
        when(itemResultRepository.countPricedItemsByRun(run)).thenReturn(3L);
        when(itemResultRepository.countTokenizedItemsByRun(run)).thenReturn(3L);

        RunDetails result =
                runService.getRunDetails(runId, pageable, dev.dokimos.server.tenant.TenantScope.unrestricted());

        assertThat(result.pricedItemCount())
                .isEqualTo(result.tokenizedItemCount())
                .isEqualTo(3L);
    }

    @Test
    void getRunDetails_shouldComputeCoverageLiveEvenForCompletedRun() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.SUCCESS);
        setField(run, "id", runId);
        setMaterializedCounts(run, 10, 8);
        setField(run, "totalCostUsd", 0.05); // materialized total omits the unpriced items

        Pageable pageable = PageRequest.of(0, 50);
        when(runRepository.findById(eq(runId), any())).thenReturn(Optional.of(run));
        when(itemResultRepository.findByRunOrderByCreatedAtAsc(run, pageable)).thenReturn(new PageImpl<>(List.of()));
        // Terminal run: totals come from materialized columns, coverage counts from a live COUNT.
        when(itemResultRepository.countPricedItemsByRun(run)).thenReturn(6L);
        when(itemResultRepository.countTokenizedItemsByRun(run)).thenReturn(10L);

        RunDetails result =
                runService.getRunDetails(runId, pageable, dev.dokimos.server.tenant.TenantScope.unrestricted());

        assertThat(result.totalCostUsd()).isEqualTo(0.05); // still from the materialized column
        assertThat(result.pricedItemCount()).isEqualTo(6L);
        assertThat(result.tokenizedItemCount()).isEqualTo(10L);
        // The terminal branch must NOT call the live total aggregates.
        verify(itemResultRepository, never()).sumCostByRun(run);
        verify(itemResultRepository, never()).countByRun(run);
    }

    @Test
    void getRunDetails_shouldThrowWhenRunNotFound() {
        UUID runId = UUID.randomUUID();
        when(runRepository.findById(eq(runId), any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> runService.getRunDetails(
                        runId, PageRequest.of(0, 50), dev.dokimos.server.tenant.TenantScope.unrestricted()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Run not found");
    }

    @Test
    void deleteRun_shouldDeleteWhenFound() {
        UUID runId = UUID.randomUUID();
        Project project = createProject("my-project");
        Experiment experiment = createExperiment(project, "my-experiment");
        ExperimentRun run = createRun(experiment, RunStatus.SUCCESS);
        setField(run, "id", runId);

        when(runRepository.findById(eq(runId), any())).thenReturn(Optional.of(run));

        runService.deleteRun(runId, dev.dokimos.server.tenant.TenantScope.unrestricted());

        verify(runRepository).delete(run);
    }

    @Test
    void deleteRun_shouldThrowWhenNotFound() {
        UUID runId = UUID.randomUUID();
        when(runRepository.findById(eq(runId), any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> runService.deleteRun(runId, dev.dokimos.server.tenant.TenantScope.unrestricted()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Run not found");
    }

    @SuppressWarnings("unchecked")
    private List<ItemResult> captureSavedItems() {
        ArgumentCaptor<List<ItemResult>> captor = ArgumentCaptor.forClass(List.class);
        verify(itemResultRepository).saveAll(captor.capture());
        return captor.getValue();
    }

    private Project createProject(String name) {
        Project project = new Project(name);
        setField(project, "id", UUID.randomUUID());
        setField(project, "createdAt", Instant.now());
        return project;
    }

    private Experiment createExperiment(Project project, String name) {
        Experiment experiment = new Experiment(project, name);
        setField(experiment, "id", UUID.randomUUID());
        setField(experiment, "createdAt", Instant.now());
        return experiment;
    }

    private ExperimentRun createRun(Experiment experiment, RunStatus status) {
        ExperimentRun run = new ExperimentRun(experiment, Map.of());
        setField(run, "id", UUID.randomUUID());
        setField(run, "status", status);
        setField(run, "startedAt", Instant.now());
        return run;
    }

    private void setMaterializedCounts(ExperimentRun run, int itemCount, int passedCount) {
        setField(run, "itemCount", itemCount);
        setField(run, "passedCount", passedCount);
        setField(run, "passRate", itemCount > 0 ? (double) passedCount / itemCount : null);
    }

    private void setField(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
