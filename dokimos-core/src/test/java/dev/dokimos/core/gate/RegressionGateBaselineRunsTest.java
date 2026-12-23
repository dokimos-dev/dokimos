package dev.dokimos.core.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.dokimos.core.Dataset;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Evaluator;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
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
    void aNewBaselineHoldsFiveRunsAndNamesUnstableItems() throws Exception {
        Path path = baseline((q, run) -> "q3".equals(q) && run % 2 == 0 ? 0.0 : 1.0, GateConfig.defaults());

        BaselineFile file = BaselineStore.read(path);
        assertThat(taskCalls).isEqualTo(50);
        assertThat(file.runsPerItem()).isEqualTo(5);
        assertThat(file.items().get(3).evaluators().get(0).scores()).containsExactly(1.0, 0.0, 1.0, 0.0, 1.0);
        assertThat(logs)
                .filteredOn(log -> log.startsWith("Unstable"))
                .containsExactly("Unstable item 'item-3' (q3): Judge passed 3 of 5 runs without a change.");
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

        // Low in the first run and in every recheck but the last.
        gate(path, (q, run) -> "q3".equals(q) && run < 6 ? 0.0 : 1.0);

        assertThat(taskCalls).isEqualTo(15);
        assertThat(logs).anySatisfy(log -> assertThat(log).contains("item-3").contains("not a regression"));
    }

    @Test
    void aStableItemThatBreaksFails() {
        Path path = baseline((q, run) -> 1.0, GateConfig.defaults());

        assertThatThrownBy(() -> gate(path, (q, run) -> "q3".equals(q) ? 0.0 : 1.0))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("item-3 Judge 1->0");
        assertThat(taskCalls).isEqualTo(15);
    }

    @Test
    void aStableItemThatSlipsOnceInFiveRechecksStillFails() {
        Path path = baseline((q, run) -> 1.0, GateConfig.defaults());

        assertThatThrownBy(() -> gate(path, (q, run) -> "q3".equals(q) && run != 4 ? 0.0 : 1.0))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void aCrashWhileWritingTheBaselineWritesNothing() {
        Path path = dir.resolve("d.json");
        Experiment crashesLater = experiment((q, run) -> {
            if (run == 4) {
                throw new IllegalStateException("judge is down");
            }
            return 1.0;
        });

        assertThatThrownBy(() -> RegressionGateRunner.run(crashesLater, path, GateConfig.defaults(), env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot write a baseline");
        assertThat(path).doesNotExist();
    }
}
