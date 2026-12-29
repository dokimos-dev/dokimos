package dev.dokimos.core.evaluators;

import dev.dokimos.core.BaseEvaluator;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.EvalTestCaseParam;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Evaluator that checks if the actual output matches a regular expression pattern, or, with
 * {@link Builder#mustNotMatch(boolean)}, that it does not.
 */
public class RegexEvaluator extends BaseEvaluator {
    private final String pattern;
    private final boolean ignoreCase;
    private final boolean mustNotMatch;

    private RegexEvaluator(Builder builder) {
        super(builder.name, builder.threshold, builder.evaluationParams);
        this.pattern = builder.pattern;
        this.ignoreCase = builder.ignoreCase;
        this.mustNotMatch = builder.mustNotMatch;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    protected EvalResult runEvaluation(EvalTestCase testCase) {
        String actualOutput = Objects.requireNonNull(testCase.actualOutput(), "`actualOutput` cannot be null");

        int flags = ignoreCase ? Pattern.CASE_INSENSITIVE : 0;
        Pattern compiledPattern = Pattern.compile(pattern, flags);
        Matcher matcher = compiledPattern.matcher(actualOutput);

        boolean matches = matcher.find();
        double score = matches != mustNotMatch ? 1.0 : 0.0;
        String reason = "The actual output does not match the pattern.";
        if (matches) {
            reason = mustNotMatch
                    ? "The actual output matches the pattern, but it must not match."
                    : "The actual output matches the pattern.";
        }

        return EvalResult.builder()
                .name(name)
                .score(score)
                .threshold(threshold)
                .reason(reason)
                .build();
    }

    public static class Builder {
        private String name = "Regex Match";
        private String pattern;
        private boolean ignoreCase = false;
        private boolean mustNotMatch = false;
        private double threshold = 1.0;
        private List<EvalTestCaseParam> evaluationParams = List.of(EvalTestCaseParam.ACTUAL_OUTPUT);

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
         * Sets the regular expression pattern.
         *
         * @param pattern the regex pattern
         * @return this builder
         */
        public Builder pattern(String pattern) {
            this.pattern = pattern;
            return this;
        }

        /**
         * Sets whether to ignore case when matching.
         *
         * @param ignoreCase true to ignore case
         * @return this builder
         */
        public Builder ignoreCase(boolean ignoreCase) {
            this.ignoreCase = ignoreCase;
            return this;
        }

        /**
         * Sets whether the output must not match the pattern, for example to fail on a banned phrase.
         *
         * @param mustNotMatch true to score 1.0 when the pattern is not found and 0.0 when it is
         * @return this builder
         */
        public Builder mustNotMatch(boolean mustNotMatch) {
            this.mustNotMatch = mustNotMatch;
            return this;
        }

        /**
         * Sets which test case parameters to evaluate.
         *
         * @param params the parameters to evaluate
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
         * Builds the evaluator.
         *
         * @return a new regex evaluator
         */
        public RegexEvaluator build() {
            if (pattern == null || pattern.isBlank()) {
                throw new IllegalStateException("A regex pattern is required; call .pattern(...) before build()");
            }
            return new RegexEvaluator(this);
        }
    }
}
