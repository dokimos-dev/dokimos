package dev.dokimos.core;

/**
 * Evaluates test cases and produces scored results.
 */
public interface Evaluator {
    /**
     * Evaluates the test case and returns a scored result.
     *
     * @param testCase the test case to evaluate
     * @return the evaluation result
     */
    EvalResult evaluate(EvalTestCase testCase);

    /**
     * Returns the evaluator name.
     *
     * @return the evaluator name
     */
    String name();

    /**
     * Returns the minimum score threshold for success.
     *
     * @return the threshold value
     */
    double threshold();

    /**
     * Returns whether the same test case always gets the same score, so a lower score cannot be noise.
     * True for evaluators that compute their score, such as an exact match. False for evaluators that
     * ask a model, and by default for custom evaluators.
     *
     * <p>The regression gate runs an example again before it fails on a drop from an evaluator that is
     * not deterministic. See {@link Assertions#assertNoRegression(Experiment)}.
     *
     * @return true if the score depends only on the test case
     */
    default boolean deterministic() {
        return false;
    }
}
