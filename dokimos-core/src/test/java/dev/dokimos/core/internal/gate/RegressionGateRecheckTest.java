package dev.dokimos.core.internal.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import dev.dokimos.core.AsyncTask;
import dev.dokimos.core.Dataset;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Evaluator;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.TaskResult;
import dev.dokimos.core.evaluators.ExactMatchEvaluator;
import dev.dokimos.core.gate.GateConfig;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The baseline of these tests holds one run per item. See RegressionGateBaselineRunsTest for several. */
class RegressionGateRecheckTest {

    @TempDir
    Path dir;

    private Path baseline;
    private final List<String> taskCalls = new ArrayList<>();
    private final List<String> logs = new ArrayList<>();

    /** A judge that passes everything except q3, whose score depends on how often it has seen it. */
    private static final class Judge implements Evaluator {
        private final Function<Integer, Double> scoreOfQ3;
        private int seenQ3;

        Judge(Function<Integer, Double> scoreOfQ3) {
            this.scoreOfQ3 = scoreOfQ3;
        }

        @Override
        public EvalResult evaluate(EvalTestCase testCase) {
            double score = "q3".equals(testCase.input()) ? scoreOfQ3.apply(++seenQ3) : 1.0;
            return EvalResult.of("Judge", score, 0.5, "");
        }

        @Override
        public String name() {
            return "Judge";
        }

        @Override
        public double threshold() {
            return 0.5;
        }
    }

    private final RegressionGateRunner.Environment env = new RegressionGateRunner.Environment() {
        @Override
        public boolean ci() {
            return true;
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

    private static Dataset dataset() {
        Dataset.Builder dataset = Dataset.builder().name("d");
        for (int i = 0; i < 10; i++) {
            dataset.addExample(Example.of("q" + i, "a"));
        }
        return dataset.build();
    }

    private Experiment experiment(Function<String, String> answer, Evaluator... evaluators) {
        return Experiment.builder()
                .name("d")
                .dataset(dataset())
                .task(example -> {
                    taskCalls.add(example.input());
                    return Map.of("output", answer.apply(example.input()));
                })
                .evaluators(List.of(evaluators))
                .build();
    }

    private static Evaluator exactMatch() {
        return ExactMatchEvaluator.builder().name("Exact").threshold(1.0).build();
    }

    @BeforeEach
    void writeBaseline() throws Exception {
        baseline = dir.resolve("d.json");
        BaselineStore.write(
                baseline,
                experiment(q -> "a", exactMatch(), new Judge(n -> 1.0)).run(),
                GateConfig.defaults());
        taskCalls.clear();
    }

    private ExperimentResult gate(Experiment experiment) {
        return RegressionGateRunner.run(experiment, baseline, GateConfig.defaults(), env);
    }

    private GateVerdict verdictOf(Experiment experiment) throws Exception {
        return RegressionGate.evaluate(
                experiment.run(), BaselineStore.read(baseline), GateConfig.defaults(), experiment);
    }

    @Test
    void aJudgeThatFlipsOncePassesAfterRunningOnlyThatExampleAgain() throws Exception {
        ExperimentResult result = gate(experiment(q -> "a", exactMatch(), new Judge(n -> n == 1 ? 0.0 : 1.0)));

        assertThat(taskCalls).hasSize(13).endsWith("q3", "q3", "q3");
        assertThat(result.passRate())
                .as("the result keeps the scores of the first run")
                .isEqualTo(0.9);
        assertThat(logs)
                .anySatisfy(log -> assertThat(log).contains("item-3").contains("not when the gate ran it again"));
    }

    @Test
    void anUnconfirmedDropIsListedButNotCounted() throws Exception {
        GateVerdict verdict = verdictOf(experiment(q -> "a", exactMatch(), new Judge(n -> n == 1 ? 0.0 : 1.0)));

        assertThat(verdict.status()).isEqualTo("PASS");
        assertThat(verdict.regressedCount()).isZero();
        assertThat(verdict.cases()).isEmpty();
        assertThat(verdict.unconfirmedCases())
                .extracting(GateVerdict.RegressedCase::index)
                .containsExactly("item-3");
    }

    @Test
    void aDropThatShowsUpAgainFails() {
        assertThatThrownBy(() -> gate(experiment(q -> "a", exactMatch(), new Judge(n -> 0.0))))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Eval gate FAILED")
                .hasMessageContaining("item-3");
        assertThat(taskCalls).hasSize(13);
    }

    @Test
    void anAgentThatSlipsOncePassesAnExactMatch() {
        gate(experiment(
                q -> "q5".equals(q) && taskCalls.size() <= 10 ? "wrong" : "a", exactMatch(), new Judge(n -> 1.0)));

        assertThat(taskCalls).hasSize(13).endsWith("q5", "q5", "q5");
    }

    @Test
    void anExactMatchThatIsReallyBrokenFails() {
        assertThatThrownBy(
                        () -> gate(experiment(q -> "q5".equals(q) ? "wrong" : "a", exactMatch(), new Judge(n -> 1.0))))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("item-5 Exact 1->0");
    }

    @Test
    void onlyTheEvaluatorThatDropsAgainIsBlamed() throws Exception {
        // q3 is wrong both times. The judge rejects it only the first time.
        GateVerdict verdict = verdictOf(
                experiment(q -> "q3".equals(q) ? "wrong" : "a", exactMatch(), new Judge(n -> n == 1 ? 0.0 : 1.0)));

        assertThat(verdict.status()).isEqualTo("FAIL");
        assertThat(verdict.cases().get(0).evaluatorDrops())
                .extracting(GateVerdict.EvaluatorDrop::evaluator)
                .containsExactly("Exact");
        assertThat(verdict.unconfirmedCases().get(0).evaluatorDrops())
                .extracting(GateVerdict.EvaluatorDrop::evaluator)
                .containsExactly("Judge");
    }

    @Test
    void aBreakIsNotHiddenByAnotherEvaluatorWithTheSameName() {
        assertThatThrownBy(() -> gate(experiment(q -> "a", exactMatch(), new Judge(n -> 0.0), new Judge(n -> 1.0))))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("item-3");
    }

    @Test
    void aParallelExperimentRechecksInParallel() {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger mostRunning = new AtomicInteger();
        Set<String> seen = ConcurrentHashMap.newKeySet();
        // Three examples fail once. Their nine rechecks wait until three run at the same time.
        CyclicBarrier together = new CyclicBarrier(3);
        Experiment experiment = Experiment.builder()
                .name("d")
                .dataset(dataset())
                .task(example -> {
                    boolean slips = Set.of("q1", "q2", "q3").contains(example.input());
                    if (!slips) {
                        return Map.of("output", "a");
                    }
                    if (seen.add(example.input())) {
                        return Map.of("output", "wrong");
                    }
                    mostRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
                    try {
                        together.await(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    } finally {
                        running.decrementAndGet();
                    }
                    return Map.of("output", "a");
                })
                .evaluators(List.of(exactMatch(), new Judge(n -> 1.0)))
                .parallelism(4)
                .build();

        gate(experiment);

        assertThat(mostRunning.get()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void aBroadRegressionFailsAtOnce() {
        Evaluator failing = new Evaluator() {
            @Override
            public EvalResult evaluate(EvalTestCase testCase) {
                return EvalResult.of("Judge", 0.0, 0.5, "");
            }

            @Override
            public String name() {
                return "Judge";
            }

            @Override
            public double threshold() {
                return 0.5;
            }
        };

        assertThatThrownBy(() -> gate(experiment(q -> "a", exactMatch(), failing)))
                .isInstanceOf(AssertionError.class);
        assertThat(taskCalls).hasSize(10);
    }

    @Test
    void aRecheckThatMostlyCrashesIsAnErrorAndNotARegression() throws Exception {
        GateVerdict verdict = verdictOf(experiment(q -> "a", exactMatch(), new Judge(n -> {
            if (n == 2 || n == 3) {
                throw new IllegalStateException("judge is down");
            }
            return 0.0;
        })));

        assertThat(verdict.status()).isEqualTo("ERROR");
        assertThat(verdict.cases()).isEmpty();
        assertThat(verdict.erroredItems())
                .containsExactly(
                        new GateVerdict.ErroredItem(null, "item-3", "Judge", "java.lang.IllegalStateException"));
    }

    @Test
    void theFailureMessageAsksToWriteABaselineWithOneRunAgain() {
        assertThatThrownBy(() -> gate(experiment(q -> "a", exactMatch(), new Judge(n -> 0.0))))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("holds one run per item")
                .hasMessageContaining("Write it again");
    }

    @Test
    void aResultWithoutItsExperimentIsStillStrict() {
        ExperimentResult result = experiment(q -> "a", exactMatch(), new Judge(n -> n == 1 ? 0.0 : 1.0))
                .run();

        assertThatThrownBy(() -> RegressionGateRunner.run(result, baseline, GateConfig.defaults(), env))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void anAsyncTaskCanRunAnExampleAgain() {
        AsyncTask task = example -> {
            taskCalls.add(example.input());
            return CompletableFuture.completedFuture(TaskResult.of(Map.of("output", "a")));
        };
        Experiment experiment = Experiment.builder()
                .name("d")
                .dataset(dataset())
                .asyncTask(task)
                .evaluators(List.of(exactMatch(), new Judge(n -> n == 1 ? 0.0 : 1.0)))
                .build();

        gate(experiment);

        assertThat(taskCalls).hasSize(13);
    }

    @Test
    void oneUnconfirmedDropDoesNotHideAnInconclusiveOne() throws Exception {
        // Quality really drops on three of five items. The judge also slips once on one of them.
        Dataset.Builder small = Dataset.builder().name("d");
        for (int i = 1; i <= 5; i++) {
            small.addExample(Example.of("q" + i, "a"));
        }
        Function<Boolean, Experiment> app = changed -> Experiment.builder()
                .name("d")
                .dataset(small.build())
                .task(example -> Map.of("output", "a"))
                .evaluators(List.of(quality(changed), new Judge(n -> changed && n == 1 ? 0.0 : 1.0)))
                .build();
        BaselineStore.write(baseline, app.apply(false).run(), GateConfig.defaults());

        GateVerdict verdict = verdictOf(app.apply(true));

        assertThat(verdict.status()).isEqualTo("INCONCLUSIVE");
        assertThat(verdict.inconclusiveDrops())
                .extracting(GateVerdict.InconclusiveDrop::evaluator, GateVerdict.InconclusiveDrop::comparedItems)
                .containsExactly(tuple("Quality", 5));
        assertThat(verdict.unconfirmedCases()).hasSize(1);
    }

    /** Scores 1.0, or 0.86 on q1, q2 and q3 when the app changed. */
    private static Evaluator quality(boolean changed) {
        return new Evaluator() {
            @Override
            public EvalResult evaluate(EvalTestCase testCase) {
                boolean worse = changed && Set.of("q1", "q2", "q3").contains(testCase.input());
                return EvalResult.of("Quality", worse ? 0.86 : 1.0, 0.5, "");
            }

            @Override
            public String name() {
                return "Quality";
            }

            @Override
            public double threshold() {
                return 0.5;
            }
        };
    }
}
