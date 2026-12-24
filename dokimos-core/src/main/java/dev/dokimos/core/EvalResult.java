package dev.dokimos.core;

import java.util.Map;

/**
 * The result of an evaluation.
 *
 * @param name      the evaluator name
 * @param score     the numeric score
 * @param threshold the threshold used to determine success (may be null if not applicable)
 * @param success   whether the evaluation succeeded or not
 * @param reason    explanation for the returned score
 * @param metadata  additional result metadata
 * @param lowerIsBetter whether a lower score is better, as for {@code HallucinationEvaluator}. The regression
 *                  gate and the run comparisons need this to tell a regression from an improvement
 */
public record EvalResult(
        String name,
        double score,
        Double threshold,
        boolean success,
        String reason,
        Map<String, Object> metadata,
        boolean lowerIsBetter) {
    public EvalResult {
        metadata = metadata != null ? Map.copyOf(metadata) : Map.of();
    }

    /**
     * Creates a result for which a higher score is better.
     *
     * @param name      the evaluator name
     * @param score     the numeric score
     * @param threshold the threshold used to determine success, or null
     * @param success   whether the evaluation succeeded
     * @param reason    explanation for the score
     * @param metadata  additional result metadata
     */
    public EvalResult(
            String name, double score, Double threshold, boolean success, String reason, Map<String, Object> metadata) {
        this(name, score, threshold, success, reason, metadata, false);
    }

    /**
     * Creates an EvalResult without a threshold (for backwards compatibility).
     */
    public EvalResult(String name, double score, boolean success, String reason, Map<String, Object> metadata) {
        this(name, score, null, success, reason, metadata);
    }

    /**
     * Creates a result by comparing the score against a threshold.
     *
     * @param name      the evaluator name
     * @param score     the numeric score
     * @param threshold the success threshold
     * @param reason    explanation for the score
     * @return a new result
     */
    public static EvalResult of(String name, double score, double threshold, String reason) {
        boolean success = score >= threshold;
        return new EvalResult(name, score, threshold, success, reason, Map.of());
    }

    /**
     * Creates a successful result.
     *
     * @param name   the evaluator name
     * @param score  the numeric score
     * @param reason explanation for the score
     * @return a new successful result
     */
    public static EvalResult success(String name, double score, String reason) {
        return new EvalResult(name, score, true, reason, Map.of());
    }

    /**
     * Creates a failed result.
     *
     * @param name   the evaluator name
     * @param score  the numeric score
     * @param reason explanation for the failure
     * @return a new failed result
     */
    public static EvalResult failure(String name, double score, String reason) {
        return new EvalResult(name, score, false, reason, Map.of());
    }

    /**
     * Creates a new builder for constructing results.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for constructing evaluation results.
     */
    public static class Builder {
        private String name;
        private double score;
        private Double threshold;
        private String reason;
        private Map<String, Object> metadata;
        private boolean lowerIsBetter;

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
         * Sets the numeric score.
         *
         * @param score the score value
         * @return this builder
         */
        public Builder score(double score) {
            this.score = score;
            return this;
        }

        /**
         * Sets the success threshold.
         *
         * @param threshold the threshold value
         * @return this builder
         */
        public Builder threshold(double threshold) {
            this.threshold = threshold;
            return this;
        }

        /**
         * Sets the reason or explanation.
         *
         * @param reason the reason text
         * @return this builder
         */
        public Builder reason(String reason) {
            this.reason = reason;
            return this;
        }

        /**
         * Sets the metadata.
         *
         * @param metadata the metadata map
         * @return this builder
         */
        public Builder metadata(Map<String, Object> metadata) {
            this.metadata = metadata;
            return this;
        }

        /**
         * Sets whether a lower score is better. If so, the result is a success when the score is at most
         * the threshold.
         *
         * @param lowerIsBetter true if a lower score is better, false (the default) if a higher one is
         * @return this builder
         */
        public Builder lowerIsBetter(boolean lowerIsBetter) {
            this.lowerIsBetter = lowerIsBetter;
            return this;
        }

        /**
         * Builds the result. Without a threshold, it uses 0.5 to decide on success.
         *
         * @return a new evaluation result
         */
        public EvalResult build() {
            double limit = threshold != null ? threshold : 0.5;
            boolean success = lowerIsBetter ? score <= limit : score >= limit;
            return new EvalResult(name, score, threshold, success, reason, metadata, lowerIsBetter);
        }
    }
}
