package dev.dokimos.core;

import dev.dokimos.core.gate.GateConfig;
import dev.dokimos.core.internal.gate.RegressionGateRunner;
import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Assertion utilities for evaluation-based testing.
 *
 * <p>{@link #assertEval} checks a single test case against its evaluators and throws {@link
 * AssertionError} when a score falls below its threshold. {@link #assertNoRegression} compares an
 * experiment result against a committed baseline and throws on a regression on every runner (CI and
 * local alike), so a failing test is the gate without CI-specific wiring.
 */
public class Assertions {

    /** Longer inputs and outputs are cut in failure messages. */
    private static final int MAX_VALUE_LENGTH = 500;

    private Assertions() {}

    /**
     * Asserts that the test case passes all evaluators.
     *
     * @param testCase   the test case to evaluate
     * @param evaluators the evaluators to run
     * @throws AssertionError if any evaluator score falls below its threshold
     */
    public static void assertEval(EvalTestCase testCase, List<Evaluator> evaluators) {
        for (var evaluator : evaluators) {
            var result = evaluator.evaluate(testCase);
            if (!result.success()) {
                throw new AssertionError("Evaluation '%s' failed: score=%.2f (threshold=%.2f), reason=%s"
                                .formatted(
                                        result.name(), result.score(), evaluator.threshold(), withBars(result.reason()))
                        + line("Input:   ", testCase.inputs(), "input")
                        + line("Expected:", testCase.expectedOutputs(), "output")
                        + line("Actual:  ", testCase.actualOutputs(), "output"));
            }
        }
    }

    /**
     * One entry of a failure message: the primary value, or all values if there is none under the primary
     * key. Further lines start with a bar, so that text from a model cannot pose as our own output or as a
     * command to the CI system.
     */
    private static String line(String label, Map<String, Object> values, String primaryKey) {
        if (values.isEmpty()) {
            return "";
        }
        Object primary = values.get(primaryKey);
        String value = primary != null ? primary.toString() : values.toString();
        if (value.length() > MAX_VALUE_LENGTH) {
            int end = Character.isHighSurrogate(value.charAt(MAX_VALUE_LENGTH - 1))
                    ? MAX_VALUE_LENGTH - 1
                    : MAX_VALUE_LENGTH;
            value = value.substring(0, end) + "...";
        }
        return "\n  " + label + " " + withBars(value);
    }

    private static String withBars(String text) {
        if (text == null) {
            return null;
        }
        // GitHub Actions and Azure Pipelines read ##[command] and ##vso[command] anywhere in a line
        return text.replaceAll("\\R", "\n            | ").replaceAll("##(?=\\[|vso\\[)", "# #");
    }

    /**
     * Asserts that the test case passes all evaluators.
     *
     * @param testCase   the test case to evaluate
     * @param evaluators the evaluators to run
     * @throws AssertionError if any evaluator score falls below its threshold
     */
    public static void assertEval(EvalTestCase testCase, Evaluator... evaluators) {
        assertEval(testCase, List.of(evaluators));
    }

    /**
     * Asserts that the candidate has not regressed against its committed baseline, resolving the
     * baseline from the experiment name.
     *
     * <p>The baseline lives at {@code src/test/resources/dokimos/baselines/<name>.json}, resolved
     * relative to the module directory. With no baseline yet, the first local run writes one and
     * passes, so the new file can be reviewed and committed; set {@link
     * GateConfig.Builder#bootstrapPasses(boolean)} to {@code false} to fail that first run instead,
     * until the baseline is committed. A CI run never writes a baseline (the checkout is ephemeral)
     * and reports {@code NO_BASELINE}. To accept an intended change, re-run with {@code
     * DOKIMOS_UPDATE_BASELINE=true} (or {@code -Ddokimos.updateBaseline}) to overwrite the baseline.
     *
     * @param candidate the candidate experiment result
     * @throws IllegalArgumentException if the experiment name is blank or the default {@code "unnamed"}
     *     (two unnamed experiments would collide on one baseline); name the experiment or pass a Path
     * @throws AssertionError on a regression, or on the first local baseline write when {@code
     *     bootstrapPasses} is false
     */
    public static void assertNoRegression(ExperimentResult candidate) {
        assertNoRegression(candidate, candidate.name());
    }

    /**
     * Asserts that the candidate has not regressed against the baseline named {@code baselineName}.
     *
     * @param candidate the candidate experiment result
     * @param baselineName the logical baseline name (resolved to {@code
     *     src/test/resources/dokimos/baselines/<name>.json})
     * @throws IllegalArgumentException if {@code baselineName} is blank or {@code "unnamed"}
     * @throws AssertionError on a regression, or on the first local baseline write when {@code
     *     bootstrapPasses} is false
     */
    public static void assertNoRegression(ExperimentResult candidate, String baselineName) {
        assertNoRegression(candidate, baselinePathFor(baselineName), GateConfig.defaults());
    }

    /**
     * Asserts that the candidate has not regressed against the baseline named {@code baselineName},
     * using the supplied configuration.
     *
     * @param candidate the candidate experiment result
     * @param baselineName the logical baseline name (resolved to {@code
     *     src/test/resources/dokimos/baselines/<name>.json})
     * @param config the gate configuration
     * @throws IllegalArgumentException if {@code baselineName} is blank or {@code "unnamed"}
     * @throws AssertionError on a regression, or on the first local baseline write when {@code
     *     bootstrapPasses} is false
     */
    public static void assertNoRegression(ExperimentResult candidate, String baselineName, GateConfig config) {
        assertNoRegression(candidate, baselinePathFor(baselineName), config);
    }

    /**
     * Asserts that the candidate has not regressed against the baseline at the given path.
     *
     * @param candidate the candidate experiment result
     * @param baseline the baseline file path
     * @throws AssertionError on a regression, or on the first local baseline write when {@code
     *     bootstrapPasses} is false
     */
    public static void assertNoRegression(ExperimentResult candidate, Path baseline) {
        assertNoRegression(candidate, baseline, GateConfig.defaults());
    }

    /**
     * Asserts that the candidate has not regressed against the baseline at the given path, using the
     * supplied configuration.
     *
     * @param candidate the candidate experiment result
     * @param baseline the baseline file path
     * @param config the gate configuration
     * @throws AssertionError on a regression, or on the first local baseline write when {@code
     *     bootstrapPasses} is false
     */
    public static void assertNoRegression(ExperimentResult candidate, Path baseline, GateConfig config) {
        RegressionGateRunner.run(candidate, baseline, config, RegressionGateRunner.systemEnvironment());
    }

    /**
     * Runs the experiment and asserts that it has not regressed against its committed baseline,
     * resolving the baseline from the experiment name.
     *
     * <p>If a single example scores much lower, the gate runs it again and fails only if the drop repeats,
     * because a model can score or answer the same example differently. To fail on the first drop, pass the
     * {@link ExperimentResult} instead. The baseline works as in the other overloads.
     *
     * @param experiment the experiment to run
     * @return the result of the experiment
     * @throws IllegalArgumentException if the experiment name is blank or {@code "unnamed"}
     * @throws AssertionError on a regression, on an errored item, or on the first local baseline write
     *     when {@code bootstrapPasses} is false
     */
    public static ExperimentResult assertNoRegression(Experiment experiment) {
        return assertNoRegression(experiment, experiment.name());
    }

    /**
     * Runs the experiment and asserts that it has not regressed against the baseline named {@code
     * baselineName}. See {@link #assertNoRegression(Experiment)}.
     *
     * @param experiment the experiment to run
     * @param baselineName the logical baseline name
     * @return the result of the experiment
     * @throws IllegalArgumentException if {@code baselineName} is blank or {@code "unnamed"}
     * @throws AssertionError as in {@link #assertNoRegression(Experiment)}
     */
    public static ExperimentResult assertNoRegression(Experiment experiment, String baselineName) {
        return assertNoRegression(experiment, baselineName, GateConfig.defaults());
    }

    /**
     * Runs the experiment and asserts that it has not regressed against the baseline named {@code
     * baselineName}, using the supplied configuration. See {@link #assertNoRegression(Experiment)}.
     *
     * @param experiment the experiment to run
     * @param baselineName the logical baseline name
     * @param config the gate configuration
     * @return the result of the experiment
     * @throws IllegalArgumentException if {@code baselineName} is blank or {@code "unnamed"}
     * @throws AssertionError as in {@link #assertNoRegression(Experiment)}
     */
    public static ExperimentResult assertNoRegression(Experiment experiment, String baselineName, GateConfig config) {
        return assertNoRegression(experiment, baselinePathFor(baselineName), config);
    }

    /**
     * Runs the experiment and asserts that it has not regressed against the baseline at the given path.
     * See {@link #assertNoRegression(Experiment)}.
     *
     * @param experiment the experiment to run
     * @param baseline the baseline file path
     * @return the result of the experiment
     * @throws AssertionError as in {@link #assertNoRegression(Experiment)}
     */
    public static ExperimentResult assertNoRegression(Experiment experiment, Path baseline) {
        return assertNoRegression(experiment, baseline, GateConfig.defaults());
    }

    /**
     * Runs the experiment and asserts that it has not regressed against the baseline at the given path,
     * using the supplied configuration. See {@link #assertNoRegression(Experiment)}.
     *
     * @param experiment the experiment to run
     * @param baseline the baseline file path
     * @param config the gate configuration
     * @return the result of the experiment
     * @throws AssertionError as in {@link #assertNoRegression(Experiment)}
     */
    public static ExperimentResult assertNoRegression(Experiment experiment, Path baseline, GateConfig config) {
        return RegressionGateRunner.run(experiment, baseline, config, RegressionGateRunner.systemEnvironment());
    }

    /**
     * Resolves a logical baseline name to its module-relative source path, guarding the names that
     * cannot map to a stable file. A logical name must be a single filename segment so it stays inside
     * {@code src/test/resources/dokimos/baselines/}; a name with a separator, {@code .}/{@code ..}, or
     * an absolute path is rejected. The explicit-Path overloads bypass this guard for nested or
     * absolute locations.
     */
    private static Path baselinePathFor(String name) {
        if (name == null || name.isBlank() || "unnamed".equals(name)) {
            throw new IllegalArgumentException("Cannot resolve a baseline path for a blank or default ('unnamed')"
                    + " experiment name; name the experiment (Experiment.builder().name(...)) or pass an explicit"
                    + " Path to assertNoRegression. Two unnamed experiments would collide on one baseline.");
        }
        if (".".equals(name)
                || "..".equals(name)
                || name.indexOf('/') >= 0
                || name.indexOf('\\') >= 0
                || name.indexOf(File.separatorChar) >= 0
                || new File(name).isAbsolute()) {
            throw new IllegalArgumentException("A baseline name must be a single filename segment (got '" + name
                    + "'); it cannot contain a path separator, be '.'/'..', or be absolute. Pass an explicit Path"
                    + " to assertNoRegression for a nested or absolute baseline location.");
        }
        return Path.of("src", "test", "resources", "dokimos", "baselines", name + ".json");
    }
}
