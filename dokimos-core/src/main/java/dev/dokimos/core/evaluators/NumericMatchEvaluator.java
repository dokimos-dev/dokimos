package dev.dokimos.core.evaluators;

import dev.dokimos.core.BaseEvaluator;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.EvalTestCaseParam;
import java.math.BigDecimal;
import java.util.List;

/**
 * Evaluator that checks whether the actual and expected outputs are the same number, allowing a
 * tolerance instead of exact equality. Use it for scores, prices and other numeric outputs where
 * {@code 9.99} and {@code 10.0} should count as a match.
 *
 * <p>Both outputs are parsed as {@link BigDecimal} after trimming surrounding whitespace, so the
 * comparison is by value: {@code 5} equals {@code 5.0}, and scientific notation such as {@code 1e3}
 * is accepted. An actual output that is not a number scores {@code 0.0} rather than failing the run. So
 * does a number of extreme size, such as {@code 1e1000000000}, because comparing it could use up the
 * memory. If the expected output is one of these, the dataset is wrong, and the evaluator throws an
 * {@link EvaluationException}.
 *
 * <p>The allowed difference is the larger of the absolute tolerance
 * ({@link Builder#absoluteTolerance(double)}) and the relative tolerance
 * ({@link Builder#relativeTolerance(double)}) times the magnitude of the expected value. Both
 * default to {@code 0}, which requires the numbers to be exactly equal by value.
 */
public class NumericMatchEvaluator extends BaseEvaluator {

    /** The most characters, and the largest scale, of a number that is compared. */
    private static final int MAX_SIZE = 1000;

    private static final int MAX_TEXT_IN_REASON = 200;

    private final BigDecimal absoluteTolerance;
    private final BigDecimal relativeTolerance;

    private NumericMatchEvaluator(Builder builder) {
        super(builder.name, builder.threshold, builder.evaluationParams);
        this.absoluteTolerance = BigDecimal.valueOf(builder.absoluteTolerance);
        this.relativeTolerance = BigDecimal.valueOf(builder.relativeTolerance);
    }

    /**
     * Creates a new builder for constructing numeric match evaluators.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    protected EvalResult runEvaluation(EvalTestCase testCase) {
        BigDecimal expected = parse(testCase.expectedOutput());
        if (expected == null) {
            // A mistake in the dataset, not a wrong answer
            throw new EvaluationException(notANumber("expected", testCase.expectedOutput()));
        }
        BigDecimal actual = parse(testCase.actualOutput());

        double score;
        String reason;
        if (actual == null) {
            score = 0.0;
            reason = notANumber("actual", testCase.actualOutput());
        } else {
            BigDecimal difference = actual.subtract(expected).abs();
            BigDecimal allowed = absoluteTolerance.max(relativeTolerance.multiply(expected.abs()));
            if (difference.compareTo(allowed) <= 0) {
                score = 1.0;
                reason = "The actual output %s is within %s of the expected output %s."
                        .formatted(actual.toPlainString(), allowed.toPlainString(), expected.toPlainString());
            } else {
                score = 0.0;
                reason = "The actual output %s differs from the expected output %s by %s, more than the allowed %s."
                        .formatted(
                                actual.toPlainString(),
                                expected.toPlainString(),
                                difference.toPlainString(),
                                allowed.toPlainString());
            }
        }

        return EvalResult.builder()
                .name(name)
                .score(score)
                .threshold(threshold)
                .reason(reason)
                .build();
    }

    private static String notANumber(String side, String output) {
        String text = output;
        if (text != null && text.codePointCount(0, text.length()) > MAX_TEXT_IN_REASON) {
            text = text.substring(0, text.offsetByCodePoints(0, MAX_TEXT_IN_REASON)) + "...";
        }
        return "The %s output is not a number, or is too large or too precise to compare: %s.".formatted(side, text);
    }

    /** Parses an output as a number, or returns {@code null} if it is not one or its size is extreme. */
    private static BigDecimal parse(String output) {
        if (output == null) {
            return null;
        }
        String text = output.strip();
        if (text.length() > MAX_SIZE) {
            return null;
        }
        try {
            BigDecimal number = new BigDecimal(text);
            return number.scale() > MAX_SIZE || number.scale() < -MAX_SIZE ? null : number;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Builder for {@link NumericMatchEvaluator}.
     */
    public static class Builder {
        private String name = "Numeric Match";
        private double threshold = 1.0;
        private List<EvalTestCaseParam> evaluationParams =
                List.of(EvalTestCaseParam.ACTUAL_OUTPUT, EvalTestCaseParam.EXPECTED_OUTPUT);
        private double absoluteTolerance = 0.0;
        private double relativeTolerance = 0.0;

        /**
         * Sets the evaluator name.
         *
         * @param name the evaluator name
         * @return this builder
         */
        public Builder name(String name) {
            this.name = name;
            return this;
        }

        /**
         * Sets which test case parameters to use for the evaluation.
         *
         * @param params the parameters to use for the evaluation
         * @return this builder
         */
        public Builder evaluationParams(List<EvalTestCaseParam> params) {
            this.evaluationParams = List.copyOf(params);
            return this;
        }

        /**
         * Sets the minimum score threshold for success.
         *
         * @param threshold the threshold value
         * @return this builder
         */
        public Builder threshold(double threshold) {
            this.threshold = threshold;
            return this;
        }

        /**
         * Sets the largest absolute difference between the actual and expected numbers that still
         * counts as a match. Defaults to {@code 0}.
         *
         * @param absoluteTolerance the absolute tolerance, not negative
         * @return this builder
         */
        public Builder absoluteTolerance(double absoluteTolerance) {
            this.absoluteTolerance = absoluteTolerance;
            return this;
        }

        /**
         * Sets the largest difference, as a fraction of the magnitude of the expected number, that
         * still counts as a match: {@code 0.01} allows a difference of one percent of the expected
         * value. Defaults to {@code 0}. When the expected value is {@code 0}, only the absolute
         * tolerance applies.
         *
         * @param relativeTolerance the relative tolerance, not negative
         * @return this builder
         */
        public Builder relativeTolerance(double relativeTolerance) {
            this.relativeTolerance = relativeTolerance;
            return this;
        }

        /**
         * Builds the evaluator.
         *
         * @return a new {@link NumericMatchEvaluator}
         * @throws IllegalStateException if a tolerance is negative or not finite
         */
        public NumericMatchEvaluator build() {
            if (!Double.isFinite(absoluteTolerance) || absoluteTolerance < 0) {
                throw new IllegalStateException(
                        "absoluteTolerance must be a finite number that is not negative, got " + absoluteTolerance);
            }
            if (!Double.isFinite(relativeTolerance) || relativeTolerance < 0) {
                throw new IllegalStateException(
                        "relativeTolerance must be a finite number that is not negative, got " + relativeTolerance);
            }
            return new NumericMatchEvaluator(this);
        }
    }
}
