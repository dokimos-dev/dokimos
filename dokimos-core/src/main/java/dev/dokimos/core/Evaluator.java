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
     * Returns the score threshold for success: the minimum score, or the maximum one if {@link
     * #lowerIsBetter()} is true.
     *
     * @return the threshold value
     */
    double threshold();

    /**
     * Whether a lower score is better. An evaluator that returns true must also set {@link
     * EvalResult#lowerIsBetter()} on its results.
     *
     * @return true if a lower score is better, false by default
     */
    default boolean lowerIsBetter() {
        return false;
    }
}
