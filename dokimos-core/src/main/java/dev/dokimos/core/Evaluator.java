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
     * Returns the score threshold for success: the minimum score, or the maximum one if a lower score is
     * better. An evaluator for which lower is better must also say so in its results, see {@link
     * EvalResult#lowerIsBetter()}.
     *
     * @return the threshold value
     */
    double threshold();
}
