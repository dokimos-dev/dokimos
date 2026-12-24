package dev.dokimos.core.internal.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.dokimos.core.Dataset;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Evaluator;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.gate.GateConfig;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegressionGateBaselineRunsTest {

    @TempDir
    Path dir;

    private final List<String> logs = new ArrayList<>();
    private int taskCalls;

    private final RegressionGateRunner.Environment env = new RegressionGateRunner.Environment() {
        @Override
        public boolean ci() {
            return false;
        }

        @Override
        public boolean updateRequested() {
            return false;
        }

        @Override
        public Path verdictDir() {
            return dir.resolve("out");
        }

        @Override
        public Consumer<String> log() {
            return logs::add;
        }
    };

    /** An experiment with ten examples. The score depends on the example and on how often it ran. */
    private Experiment experiment(BiFunction<String, Integer, Double> score) {
        Map<String, Integer> runs = new HashMap<>();
        Dataset.Builder dataset = Dataset.builder().name("d");
        for (int i = 0; i < 10; i++) {
            dataset.addExample(Example.of("q" + i, "a"));
        }
        return Experiment.builder()
                .name("d")
                .dataset(dataset.build())
                .task(example -> {
                    taskCalls++;
                    return Map.of("output", "a");
                })
                .evaluator(new Evaluator() {
                    @Override
                    public EvalResult evaluate(EvalTestCase testCase) {
                        int run = runs.merge(testCase.input(), 1, Integer::sum);
                        return EvalResult.of("Judge", score.apply(testCase.input(), run), 0.7, "");
                    }

                    @Override
                    public String name() {
                        return "Judge";
                    }

                    @Override
                    public double threshold() {
                        return 0.7;
                    }
                })
                .build();
    }

    private Path baseline(BiFunction<String, Integer, Double> score, GateConfig config) {
        Path path = dir.resolve("d.json");
        RegressionGateRunner.run(experiment(score), path, config, env);
        return path;
    }

    private void gate(Path baseline, BiFunction<String, Integer, Double> score) {
        taskCalls = 0;
        RegressionGateRunner.run(experiment(score), baseline, GateConfig.defaults(), env);
    }

    @Test
    void aNewBaselineHoldsTenRunsAndNamesUnstableItems() throws Exception {
        Path path = baseline((q, run) -> "q3".equals(q) && run % 2 == 0 ? 0.0 : 1.0, GateConfig.defaults());

        BaselineFile file = BaselineStore.read(path);
        assertThat(taskCalls).isEqualTo(100);
        assertThat(file.runsPerItem()).isEqualTo(10);
        assertThat(file.items().get(3).evaluators().get(0).scores())
                .startsWith(1.0, 0.0, 1.0)
                .hasSize(10);
        assertThat(logs)
                .filteredOn(log -> log.startsWith("Unstable"))
                .containsExactly("Unstable item 'item-3' (q3): Judge passed 5 of 10 runs without a change.");
    }

    @Test
    void theNumberOfBaselineRunsCanBeSet() throws Exception {
        Path path =
                baseline((q, run) -> 1.0, GateConfig.builder().baselineRuns(1).build());

        assertThat(taskCalls).isEqualTo(10);
        assertThat(BaselineStore.read(path).formatVersion()).isEqualTo(1);
    }

    @Test
    void anUnstableItemThatIsLowSeveralTimesInARowPasses() {
        Path path = baseline((q, run) -> "q3".equals(q) && run % 2 == 0 ? 0.0 : 1.0, GateConfig.defaults());

        // Low in the first six runs, then as often as in the baseline.
        gate(path, (q, run) -> "q3".equals(q) && (run < 7 || run % 2 == 0) ? 0.0 : 1.0);

        assertThat(taskCalls).isEqualTo(20);
        assertThat(logs).anySatisfy(log -> assertThat(log).contains("item-3").contains("not a regression"));
    }

    @Test
    void aStableItemThatBreaksFails() {
        Path path = baseline((q, run) -> 1.0, GateConfig.defaults());

        assertThatThrownBy(() -> gate(path, (q, run) -> "q3".equals(q) ? 0.0 : 1.0))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("item-3 Judge 1->0 (q3)");
        assertThat(taskCalls).isEqualTo(20);
    }

    @Test
    void aStableItemThatIsWrongHalfTheTimeFails() {
        Path path = baseline((q, run) -> 1.0, GateConfig.defaults());

        assertThatThrownBy(() -> gate(path, (q, run) -> "q3".equals(q) && run % 2 == 1 ? 0.0 : 1.0))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("item-3");
    }

    @Test
    void theRecheckCanBeTurnedOff() {
        Path path = baseline((q, run) -> 1.0, GateConfig.defaults());
        GateConfig strict = GateConfig.builder().recheckRuns(0).build();
        taskCalls = 0;

        assertThatThrownBy(() -> RegressionGateRunner.run(
                        experiment((q, run) -> "q3".equals(q) && run == 1 ? 0.0 : 1.0), path, strict, env))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("item-3");
        assertThat(taskCalls).isEqualTo(10);
    }

    @Test
    void theNumberOfRecheckRunsCanBeSet() {
        Path path = baseline((q, run) -> 1.0, GateConfig.defaults());
        GateConfig three = GateConfig.builder().recheckRuns(3).build();
        taskCalls = 0;

        RegressionGateRunner.run(experiment((q, run) -> "q3".equals(q) && run == 1 ? 0.0 : 1.0), path, three, env);

        assertThat(taskCalls).isEqualTo(13);
    }

    @Test
    void aNegativeNumberOfRecheckRunsIsRejected() {
        assertThatThrownBy(() -> GateConfig.builder().recheckRuns(-1).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aBrokenItemThatPassesOnceStillFails() {
        Path path = baseline((q, run) -> 1.0, GateConfig.defaults());

        assertThatThrownBy(() -> gate(path, (q, run) -> "q3".equals(q) && run != 4 ? 0.0 : 1.0))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void anUnstableItemThatBreaksCompletelyFails() {
        Path path = baseline((q, run) -> "q3".equals(q) && run == 2 ? 0.0 : 1.0, GateConfig.defaults());

        assertThatThrownBy(() -> gate(path, (q, run) -> "q3".equals(q) ? 0.0 : 1.0))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("item-3 Judge 0.9->0");
    }

    @Test
    void aSingleCrashDuringTheRecheckIsIgnored() {
        Path path = baseline((q, run) -> 1.0, GateConfig.defaults());

        gate(path, (q, run) -> {
            if ("q3".equals(q) && run == 5) {
                throw new IllegalStateException("429");
            }
            return "q3".equals(q) && run == 1 ? 0.0 : 1.0;
        });

        assertThat(logs).anySatisfy(log -> assertThat(log).contains("item-3").contains("not a regression"));
    }

    @Test
    void cleanDropsCountEvenIfTheyAreTooManyForTheSignificanceLevel() throws Exception {
        // Nine items break and nine improve, so the average does not move. With two runs in the baseline,
        // the test cannot reach this significance level.
        GateConfig twoRuns = GateConfig.builder().baselineRuns(2).alpha(0.001).build();
        Path path = dir.resolve("many.json");
        Dataset.Builder dataset = Dataset.builder().name("d");
        for (int i = 0; i < 18; i++) {
            dataset.addExample(Example.of("q" + i, "a"));
        }
        BaselineStore.write(path, repeated(dataset.build(), false).run(), twoRuns);

        assertThatThrownBy(() -> RegressionGateRunner.run(repeated(dataset.build(), true), path, twoRuns, env))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Regressed cases");
    }

    /** Two runs in which the first nine items pass and the others fail, or the other way round. */
    private static Experiment repeated(Dataset dataset, boolean swapped) {
        return Experiment.builder()
                .name("d")
                .dataset(dataset)
                .runs(2)
                .task(example -> Map.of("output", "a"))
                .evaluator(new Evaluator() {
                    @Override
                    public EvalResult evaluate(EvalTestCase testCase) {
                        boolean firstHalf = Integer.parseInt(testCase.input().substring(1)) < 9;
                        return EvalResult.of("Judge", firstHalf != swapped ? 1.0 : 0.0, 0.7, "");
                    }

                    @Override
                    public String name() {
                        return "Judge";
                    }

                    @Override
                    public double threshold() {
                        return 0.7;
                    }
                })
                .build();
    }

    @Test
    void aSingleCrashWhileWritingTheBaselineRunsAgain() throws Exception {
        Path path = baseline(
                (q, run) -> {
                    if ("q3".equals(q) && run == 4) {
                        throw new IllegalStateException("429");
                    }
                    return 1.0;
                },
                GateConfig.defaults());

        assertThat(taskCalls).isEqualTo(101);
        assertThat(BaselineStore.read(path).items().get(3).evaluators().get(0).scores())
                .hasSize(10);
    }

    @Test
    void anOutageWhileWritingTheBaselineStopsAfterTheFirstRun() {
        Path path = dir.resolve("d.json");
        Experiment down = experiment((q, run) -> {
            throw new IllegalStateException("judge is down");
        });

        assertThatThrownBy(() -> RegressionGateRunner.run(down, path, GateConfig.defaults(), env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot write a baseline");
        assertThat(taskCalls).isEqualTo(10);
        assertThat(path).doesNotExist();
    }
}
