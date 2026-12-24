package dev.dokimos.core.internal.gate;

import static org.assertj.core.api.Assertions.assertThat;

import dev.dokimos.core.Dataset;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Evaluator;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.evaluators.TypedEvaluator;
import dev.dokimos.core.gate.GateConfig;
import java.util.List;
import java.util.Map;
import java.util.function.ToDoubleFunction;
import org.junit.jupiter.api.Test;

/** An evaluator for which a lower score is better, such as HallucinationEvaluator. */
class RegressionGateDirectionTest {

    private static final int ITEMS = 10;

    private record LowerIsBetter(ToDoubleFunction<String> score) implements Evaluator {

        @Override
        public EvalResult evaluate(EvalTestCase testCase) {
            return EvalResult.builder()
                    .name(name())
                    .score(score.applyAsDouble(testCase.input()))
                    .threshold(threshold())
                    .reason("")
                    .lowerIsBetter(lowerIsBetter())
                    .build();
        }

        @Override
        public String name() {
            return "Hallucination";
        }

        @Override
        public double threshold() {
            return 0.5;
        }

        @Override
        public boolean lowerIsBetter() {
            return true;
        }
    }

    private static Experiment experiment(ToDoubleFunction<String> score, int runs) {
        Dataset.Builder dataset = Dataset.builder().name("d");
        for (int i = 0; i < ITEMS; i++) {
            dataset.addExample(Example.of("q" + i, "a"));
        }
        return Experiment.builder()
                .name("e")
                .dataset(dataset.build())
                .task(example -> Map.of("output", "x"))
                .evaluators(List.of(new LowerIsBetter(score)))
                .runs(runs)
                .build();
    }

    private static ToDoubleFunction<String> onlyQ3(double score) {
        return input -> input.equals("q3") ? score : 0.0;
    }

    private static GateVerdict gate(
            ToDoubleFunction<String> before, ToDoubleFunction<String> after, int baselineRuns, boolean recheck) {
        GateConfig config = GateConfig.defaults();
        BaselineFile baseline =
                BaselineStore.project(experiment(before, baselineRuns).run(), config);
        Experiment changed = experiment(after, 1);
        return RegressionGate.evaluate(changed.run(), baseline, config, recheck ? changed : null);
    }

    @Test
    void failsWhenAllScoresRiseBelowTheThreshold() {
        GateVerdict verdict = gate(q -> 0.0, q -> 0.4, 1, false);

        assertThat(verdict.status()).isEqualTo("FAIL");
        assertThat(verdict.regressedEvaluators()).singleElement().satisfies(e -> {
            assertThat(e.baselineMean()).isEqualTo(0.0);
            assertThat(e.candidateMean()).isEqualTo(0.4);
        });
        assertThat(verdict.toMarkdown()).contains("| Hallucination | 0 | 0.4 |");
    }

    @Test
    void passesWhenAllScoresFall() {
        GateVerdict verdict = gate(q -> 0.4, q -> 0.0, 1, false);

        assertThat(verdict.status()).isEqualTo("PASS");
        assertThat(verdict.improvedCount()).isEqualTo(ITEMS);
    }

    @Test
    void failsWhenOneScoreRisesAndStaysHighInTheRecheck() {
        for (int baselineRuns : List.of(1, 10)) {
            GateVerdict verdict = gate(q -> 0.0, onlyQ3(0.9), baselineRuns, true);

            assertThat(verdict.status()).isEqualTo("FAIL");
            assertThat(verdict.cases()).singleElement().satisfies(c -> assertThat(c.index())
                    .isEqualTo("item-3"));
        }
    }

    @Test
    void passesWhenOneScoreFalls() {
        for (int baselineRuns : List.of(1, 10)) {
            assertThat(gate(onlyQ3(0.9), q -> 0.0, baselineRuns, true).status()).isEqualTo("PASS");
        }
    }

    @Test
    void reportsASmallRiseAsInconclusive() {
        GateVerdict verdict = gate(q -> 0.0, q -> q.compareTo("q4") < 0 ? 0.14 : 0.0, 1, false);

        assertThat(verdict.status()).isEqualTo("INCONCLUSIVE");
        assertThat(verdict.inconclusiveDrops()).singleElement().satisfies(d -> {
            assertThat(d.baselineMean()).isEqualTo(0.0);
            assertThat(d.itemsNeeded()).isGreaterThan(ITEMS);
        });
    }

    @Test
    void doesNotReportASmallFallAsInconclusive() {
        assertThat(gate(q -> q.compareTo("q4") < 0 ? 0.14 : 0.0, q -> 0.0, 1, false)
                        .status())
                .isEqualTo("PASS");
    }

    @Test
    void failsWhenATypedEvaluatorCannotConvertAnOutputAnymore() {
        GateConfig config = GateConfig.defaults();
        BaselineFile baseline = BaselineStore.project(
                typedExperiment(Map.of("text", "x", "source", "y"), 10).run(), config);
        assertThat(baseline.items())
                .allSatisfy(item -> assertThat(item.evaluators().get(0).score()).isEqualTo(0.4));
        Experiment broken = typedExperiment("not an object", 1);

        GateVerdict verdict = RegressionGate.evaluate(broken.run(), baseline, config, broken);

        assertThat(verdict.status()).isEqualTo("FAIL");
        assertThat(verdict.cases()).singleElement().satisfies(c -> assertThat(c.index())
                .isEqualTo("item-3"));
    }

    private record Answer(String text, String source) {}

    /** Every example scores 0.4. Only q3 gets the given output. */
    private static Experiment typedExperiment(Object outputOfQ3, int runs) {
        Evaluator evaluator =
                TypedEvaluator.of(Answer.class).extracting(Answer::text).evaluateWith(new LowerIsBetter(q -> 0.4));
        Dataset.Builder dataset = Dataset.builder().name("d");
        for (int i = 0; i < ITEMS; i++) {
            dataset.addExample(Example.builder().input("input", "q" + i).build());
        }
        return Experiment.builder()
                .name("e")
                .dataset(dataset.build())
                .task(example -> Map.of(
                        "output", example.input().equals("q3") ? outputOfQ3 : Map.of("text", "x", "source", "y")))
                .evaluators(List.of(evaluator))
                .runs(runs)
                .build();
    }
}
