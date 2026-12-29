package dev.dokimos.server.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.dokimos.core.EvalResult;
import dev.dokimos.core.Example;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.RunResult;
import dev.dokimos.core.internal.comparison.RunComparison;
import dev.dokimos.core.internal.comparison.RunComparisonResult;
import dev.dokimos.core.internal.comparison.SignificanceResult;
import dev.dokimos.server.dto.v1.RegressionAlertPayload;
import dev.dokimos.server.entity.Experiment;
import dev.dokimos.server.entity.ExperimentRun;
import dev.dokimos.server.entity.Project;
import dev.dokimos.server.entity.RunStatus;
import dev.dokimos.server.repository.ExperimentRunRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Pageable;

@ExtendWith(MockitoExtension.class)
class RegressionAlertServiceTest {

    @Mock
    private ExperimentRunRepository runRepository;

    @Mock
    private ComparisonSupport comparisonSupport;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private RegressionAlertService service;

    @BeforeEach
    void setUp() {
        service = new RegressionAlertService(runRepository, comparisonSupport, eventPublisher);
    }

    @Test
    void shouldPublishEventOnSignificantRegression() {
        Project project = project("acme");
        Experiment experiment = experiment(project, "qa-suite");
        ExperimentRun candidate = run(experiment, RunStatus.SUCCESS);
        ExperimentRun baseline = run(experiment, RunStatus.SUCCESS);

        when(runRepository.findBaselineCandidates(
                        eq(experiment), eq(candidate.getId()), any(), any(), any(Pageable.class), any()))
                .thenReturn(List.of(baseline));
        RunComparisonResult comparison = comparison(0.9, 0.6, true);
        when(comparisonSupport.compare(baseline, candidate))
                .thenReturn(new ComparisonSupport.ComparisonOutcome(comparison, "positional", List.of(), List.of()));

        service.evaluateOnCompletion(candidate);

        ArgumentCaptor<RegressionAlertEvent> captor = ArgumentCaptor.forClass(RegressionAlertEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        RegressionAlertEvent event = captor.getValue();
        org.assertj.core.api.Assertions.assertThat(event.projectId()).isEqualTo(project.getId());
        org.assertj.core.api.Assertions.assertThat(event.payload().projectName())
                .isEqualTo("acme");
        org.assertj.core.api.Assertions.assertThat(event.payload().runId()).isEqualTo(candidate.getId());
        org.assertj.core.api.Assertions.assertThat(event.payload().baselineRunId())
                .isEqualTo(baseline.getId());
        org.assertj.core.api.Assertions.assertThat(event.payload().baselinePassRate())
                .isEqualTo(0.9);
        org.assertj.core.api.Assertions.assertThat(event.payload().candidatePassRate())
                .isEqualTo(0.6);
    }

    @Test
    void shouldFollowTheSharedItemsWhenItemsWereAdded() {
        Experiment experiment = experiment(project("acme"), "qa-suite");
        ExperimentRun baseline = run(experiment, RunStatus.SUCCESS);
        ExperimentRun worse = run(experiment, RunStatus.SUCCESS);
        ExperimentRun better = run(experiment, RunStatus.SUCCESS);
        when(runRepository.findBaselineCandidates(any(), any(), any(), any(), any(Pageable.class), any()))
                .thenReturn(List.of(baseline));

        // 10 of 20 items pass in the baseline.
        // Worse: 2 of these 20 pass and 38 of 40 new ones, so the overall rate rises to 40/60.
        // Better: 18 of these 20 pass and none of 20 new ones, so the overall rate falls to 18/40.
        RunResult before = passing(20, i -> i < 10);
        when(comparisonSupport.compare(baseline, worse))
                .thenReturn(outcome(before, passing(60, i -> i < 2 || (i >= 20 && i < 58))));
        when(comparisonSupport.compare(baseline, better)).thenReturn(outcome(before, passing(40, i -> i < 18)));

        service.evaluateOnCompletion(worse);
        service.evaluateOnCompletion(better);

        ArgumentCaptor<RegressionAlertEvent> captor = ArgumentCaptor.forClass(RegressionAlertEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        RegressionAlertPayload payload = captor.getValue().payload();
        org.assertj.core.api.Assertions.assertThat(payload.runId()).isEqualTo(worse.getId());
        org.assertj.core.api.Assertions.assertThat(payload.regressedCaseCount()).isEqualTo(8);
    }

    private static RunResult passing(int items, IntPredicate passes) {
        List<ItemResult> results = new ArrayList<>();
        for (int i = 0; i < items; i++) {
            EvalResult eval = passes.test(i)
                    ? EvalResult.success("correctness", 1.0, "")
                    : EvalResult.failure("correctness", 0.0, "");
            results.add(new ItemResult(Example.of("q" + i, "a"), Map.of(), List.of(eval)));
        }
        return new RunResult(0, results);
    }

    private static ComparisonSupport.ComparisonOutcome outcome(RunResult baseline, RunResult candidate) {
        return new ComparisonSupport.ComparisonOutcome(
                RunComparison.create().compare(List.of(baseline), List.of(candidate)),
                "positional",
                List.of(),
                List.of());
    }

    @Test
    void shouldNotPublishWhenRegressionNotSignificant() {
        Project project = project("acme");
        Experiment experiment = experiment(project, "qa-suite");
        ExperimentRun candidate = run(experiment, RunStatus.SUCCESS);
        ExperimentRun baseline = run(experiment, RunStatus.SUCCESS);

        when(runRepository.findBaselineCandidates(
                        eq(experiment), eq(candidate.getId()), any(), any(), any(Pageable.class), any()))
                .thenReturn(List.of(baseline));
        when(comparisonSupport.compare(baseline, candidate))
                .thenReturn(new ComparisonSupport.ComparisonOutcome(
                        comparison(0.9, 0.88, false), "positional", List.of(), List.of()));

        service.evaluateOnCompletion(candidate);

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void shouldNotPublishWhenNoBaseline() {
        Project project = project("acme");
        Experiment experiment = experiment(project, "qa-suite");
        ExperimentRun candidate = run(experiment, RunStatus.SUCCESS);

        when(runRepository.findBaselineCandidates(
                        eq(experiment), eq(candidate.getId()), any(), any(), any(Pageable.class), any()))
                .thenReturn(List.of());

        service.evaluateOnCompletion(candidate);

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void shouldSwallowFailuresAndNeverThrow() {
        Project project = project("acme");
        Experiment experiment = experiment(project, "qa-suite");
        ExperimentRun candidate = run(experiment, RunStatus.SUCCESS);

        when(runRepository.findBaselineCandidates(any(), any(), any(), any(), any(Pageable.class), any()))
                .thenThrow(new RuntimeException("db down"));

        // Must not propagate: run completion has already committed materialized counts.
        service.evaluateOnCompletion(candidate);

        verify(eventPublisher, never()).publishEvent(any());
    }

    private RunComparisonResult comparison(double baselineRate, double candidateRate, boolean significant) {
        SignificanceResult sig =
                new SignificanceResult("two-proportion", significant ? 0.01 : 0.4, significant, null, null);
        boolean regressed = candidateRate < baselineRate;
        return new RunComparisonResult(
                baselineRate,
                candidateRate,
                candidateRate - baselineRate,
                sig,
                regressed,
                false,
                0,
                3,
                7,
                0,
                0,
                0,
                0,
                List.of(),
                List.of());
    }

    private Project project(String name) {
        Project project = new Project(name);
        setField(project, "id", UUID.randomUUID());
        return project;
    }

    private Experiment experiment(Project project, String name) {
        Experiment experiment = new Experiment(project, name);
        setField(experiment, "id", UUID.randomUUID());
        return experiment;
    }

    private ExperimentRun run(Experiment experiment, RunStatus status) {
        ExperimentRun run = new ExperimentRun(experiment, Map.of());
        setField(run, "id", UUID.randomUUID());
        setField(run, "status", status);
        setField(run, "startedAt", Instant.now());
        return run;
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
